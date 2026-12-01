package com.headscan.core

import java.util.stream.IntStream
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * UV layout: 6 floats per face = pixel-space (x,y) of its 3 corners, image origin top-left.
 * Without [uv], triangles are packed in pairs into a grid (every triangle gets the same texel budget);
 * [ChartAtlas] builds a game-style layout of large continuous islands instead.
 */
class UvAtlas(val faceCount: Int, val size: Int, uv: FloatArray? = null) {
    val pixelUv = uv ?: FloatArray(faceCount * 6)

    init {
        if (uv == null) {
            val pairs = (faceCount + 1) / 2
            val grid = max(1, ceil(sqrt(pairs.toDouble())).toInt())
            val cell = size.toFloat() / grid
            val m = 1.0f          // margin to the cell border (px)
            val g = 1.5f          // half-gap across the diagonal (px)
            for (f in 0 until faceCount) {
                val pair = f / 2
                val x0 = (pair % grid) * cell
                val y0 = (pair / grid) * cell
                val o = f * 6
                if (f % 2 == 0) {
                    set(o, x0 + m, y0 + m, x0 + cell - m - 2 * g, y0 + m, x0 + m, y0 + cell - m - 2 * g)
                } else {
                    set(o, x0 + cell - m, y0 + cell - m, x0 + m + 2 * g, y0 + cell - m, x0 + cell - m, y0 + m + 2 * g)
                }
            }
        }
    }

    private fun set(o: Int, ax: Float, ay: Float, bx: Float, by: Float, cx: Float, cy: Float) {
        pixelUv[o] = ax; pixelUv[o + 1] = ay; pixelUv[o + 2] = bx; pixelUv[o + 3] = by; pixelUv[o + 4] = cx; pixelUv[o + 5] = cy
    }

    /** OBJ texture coordinate (u, v) with v pointing up. */
    fun objU(face: Int, corner: Int) = pixelUv[face * 6 + corner * 2] / size
    fun objV(face: Int, corner: Int) = 1f - pixelUv[face * 6 + corner * 2 + 1] / size
}

/**
 * Projects the captured photos onto the mesh surface and writes an ARGB texture.
 * Each texel is coloured by a visibility-tested, view-angle-weighted blend of the keyframes that saw it.
 */
class TextureBaker(private val mesh: Mesh, private val normals: FloatArray, private val atlas: UvAtlas) {
    private val size = atlas.size

    // Texel samples: image index + world position + normal.
    private val texelIndex: IntArray
    private val texelPos: FloatArray
    private val texelNrm: FloatArray
    private val texelFace: IntArray
    private val texelBary: FloatArray

    init {
        val idx = IntList(size * size)
        val faceOf = IntList(size * size)
        val bary = FloatList(size * size * 2)
        val p = FloatList(size * size * 3)
        val n = FloatList(size * size * 3)
        val pos = mesh.positions
        for (f in 0 until mesh.faceCount) {
            val o = f * 6
            val ax = atlas.pixelUv[o]; val ay = atlas.pixelUv[o + 1]
            val bx = atlas.pixelUv[o + 2]; val by = atlas.pixelUv[o + 3]
            val cx = atlas.pixelUv[o + 4]; val cy = atlas.pixelUv[o + 5]
            val den = (by - cy) * (ax - cx) + (cx - bx) * (ay - cy)
            if (kotlin.math.abs(den) < 1e-9f) continue
            val minX = max(0, kotlin.math.floor(min(ax, min(bx, cx))).toInt())
            val maxX = min(size - 1, ceil(max(ax, max(bx, cx))).toInt())
            val minY = max(0, kotlin.math.floor(min(ay, min(by, cy))).toInt())
            val maxY = min(size - 1, ceil(max(ay, max(by, cy))).toInt())
            val va = mesh.faces[3 * f]; val vb = mesh.faces[3 * f + 1]; val vc = mesh.faces[3 * f + 2]
            for (y in minY..maxY) for (x in minX..maxX) {
                val px = x + 0.5f; val py = y + 0.5f
                val w0 = ((by - cy) * (px - cx) + (cx - bx) * (py - cy)) / den
                val w1 = ((cy - ay) * (px - cx) + (ax - cx) * (py - cy)) / den
                val w2 = 1f - w0 - w1
                if (w0 < -1e-4f || w1 < -1e-4f || w2 < -1e-4f) continue
                idx.add(y * size + x)
                faceOf.add(f); bary.add(w0); bary.add(w1)
                for (k in 0 until 3) {
                    p.add(w0 * pos[3 * va + k] + w1 * pos[3 * vb + k] + w2 * pos[3 * vc + k])
                }
                var nx = w0 * normals[3 * va] + w1 * normals[3 * vb] + w2 * normals[3 * vc]
                var ny = w0 * normals[3 * va + 1] + w1 * normals[3 * vb + 1] + w2 * normals[3 * vc + 1]
                var nz = w0 * normals[3 * va + 2] + w1 * normals[3 * vb + 2] + w2 * normals[3 * vc + 2]
                val l = len3(nx, ny, nz).coerceAtLeast(1e-9f)
                nx /= l; ny /= l; nz /= l
                n.add(nx); n.add(ny); n.add(nz)
            }
        }
        texelIndex = idx.toArray()
        texelFace = faceOf.toArray()
        texelBary = bary.toArray()
        texelPos = p.toArray()
        texelNrm = n.toArray()
    }

    private val accR = FloatArray(texelIndex.size)
    private val accG = FloatArray(texelIndex.size)
    private val accB = FloatArray(texelIndex.size)
    private val accW = FloatArray(texelIndex.size)
    /** Best view score (front-on x resolution x sharpness) each texel got, 0 if unseen. */
    private val bestScore = FloatArray(texelIndex.size)

    val texelCount get() = texelIndex.size

    /**
     * Multi-view shine removal: when > 0, the best [shineSamples] views of each texel are kept (weight and colour)
     * so [rejectShine] can drop a view where the spot was shiny. Set before the first [addView].
     */
    var shineSamples = 0
        set(v) {
            field = v
            sampW = if (v > 0) FloatArray(texelIndex.size * v) else null
            sampC = if (v > 0) IntArray(texelIndex.size * v) else null
            sampV = if (v > 0) ShortArray(texelIndex.size * v) else null
        }
    private var sampW: FloatArray? = null
    private var sampC: IntArray? = null
    private var sampV: ShortArray? = null
    /** Number of views added so far (the index of the next one). */
    private var viewCount = 0

    /** Segmenter class of each texel from its best photo (see [SkinLabels]); -1 = none. */
    private val bestLabel = ByteArray(texelIndex.size) { -1 }

    /** The segmenter classes the photos gave the surface, as a 3D grid; null if no labelled photo was added. */
    fun labelGrid(): LabelGrid? = LabelGrid.build(texelPos, bestLabel)

    private val scratch = object : ThreadLocal<FloatArray>() { override fun initialValue() = FloatArray(3) }

    /**
     * Adds one keyframe's contribution.
     *
     * Each texel ends up dominated by the single best photo for it: the score combines how front-on the view is,
     * how many image pixels land on the surface there, the photo's relative sharpness ([quality], 0..1) and its
     * [Keyframe.priority]. The score is raised to a high power, so the best view wins outright and photos only
     * blend where their scores are close (a narrow, soft seam) instead of averaging everything into a blur.
     *
     * @param occlusionTolerance metres a point may lie behind the measured depth and still count as visible.
     */
    fun addView(kf: Keyframe, image: RgbImage, occlusionTolerance: Float = 0.03f, minCos: Float = 0.2f, quality: Float = 1f,
                labels: SkinLabels? = null) {
        val viewIndex = viewCount++
        val m = kf.worldToCam
        val ci = kf.colorIntrinsics.scaledTo(image.width, image.height)
        val di = kf.depthIntrinsics
        val camX = kf.camX; val camY = kf.camY; val camZ = kf.camZ
        val w = image.width; val h = image.height
        val border = 0.04f * min(w, h)
        val focal = 0.5f * (kotlin.math.abs(ci.fx) + kotlin.math.abs(ci.fy))
        val viewScore = quality.coerceIn(0.02f, 1f) * kf.priority
        IntStream.range(0, texelIndex.size).parallel().forEach { t ->
            val px = texelPos[3 * t]; val py = texelPos[3 * t + 1]; val pz = texelPos[3 * t + 2]
            var vx = camX - px; var vy = camY - py; var vz = camZ - pz
            val l = len3(vx, vy, vz)
            if (l < 1e-6f) return@forEach
            vx /= l; vy /= l; vz /= l
            val cos = vx * texelNrm[3 * t] + vy * texelNrm[3 * t + 1] + vz * texelNrm[3 * t + 2]
            if (cos < minCos) return@forEach
            val cx = m[0] * px + m[4] * py + m[8] * pz + m[12]
            val cy = m[1] * px + m[5] * py + m[9] * pz + m[13]
            val cz = m[2] * px + m[6] * py + m[10] * pz + m[14]
            val z = -cz
            if (z < 0.05f) return@forEach
            // Occlusion test against this view's depth map.
            val du = (di.fx * cx / z + di.cx).toInt()
            val dv = (di.cy - di.fy * cy / z).toInt()
            val d = kf.depthAt(du, dv)
            if (d > 0f && z - d > occlusionTolerance) return@forEach
            val u = ci.fx * cx / z + ci.cx
            val v = ci.cy - ci.fy * cy / z
            val rgb = scratch.get()!!
            if (!image.sample(u, v, rgb)) return@forEach
            // Prefer pixels away from the image border.
            val edge = min(min(u, w - u), min(v, h - v))
            val edgeW = if (edge < border) max(0.05f, edge / border) else 1f
            // Image pixels per metre of surface here; beyond the texture's own density it no longer helps.
            val density = min(1f, focal * cos / z / TEXEL_DENSITY)
            val score = cos * sqrt(density) * viewScore
            if (score > bestScore[t]) {
                bestScore[t] = score
                if (labels != null) bestLabel[t] = labels.at(u, v).toByte()
            }
            val s2 = score * score
            val s4 = s2 * s2
            var wt = s4 * s4 * s4 * edgeW      // score^12
            if (d == 0f && kf.depthWidth > 1) wt *= 0.3f
            wt = max(wt, 1e-30f)
            accR[t] += rgb[0] * wt; accG[t] += rgb[1] * wt; accB[t] += rgb[2] * wt; accW[t] += wt
            val sw = sampW
            if (sw != null) {
                val k = shineSamples; val o = t * k
                var lo = o
                for (j in o + 1 until o + k) if (sw[j] < sw[lo]) lo = j
                if (wt > sw[lo]) {
                    sw[lo] = wt; sampV!![lo] = viewIndex.toShort()
                    sampC!![lo] = (0xFF shl 24) or (rgb[0].toInt().coerceIn(0, 255) shl 16) or (rgb[1].toInt().coerceIn(0, 255) shl 8) or rgb[2].toInt().coerceIn(0, 255)
                }
            }
        }
    }

    /**
     * Robust colour (ARGB) of seen texels matching [where]: the middle half by brightness is averaged,
     * so shadows, highlights, eyes and eyebrows don't skew it. Null if fewer than [minCount] texels.
     */
    fun robustSeenColor(minCount: Int = 50, where: (Float, Float, Float) -> Boolean): Int? {
        val cols = IntList()
        for (t in texelIndex.indices) {
            if (accW[t] <= 0f || !where(texelPos[3 * t], texelPos[3 * t + 1], texelPos[3 * t + 2])) continue
            val r = (accR[t] / accW[t]).toInt().coerceIn(0, 255)
            val g = (accG[t] / accW[t]).toInt().coerceIn(0, 255)
            val b = (accB[t] / accW[t]).toInt().coerceIn(0, 255)
            cols.add((r shl 16) or (g shl 8) or b)
        }
        if (cols.size < minCount) return null
        val arr = cols.toArray().sortedBy { c -> 299 * ((c shr 16) and 255) + 587 * ((c shr 8) and 255) + 114 * (c and 255) }
        val lo = arr.size / 4; val hi = arr.size * 3 / 4
        var r = 0L; var g = 0L; var b = 0L
        for (k in lo until hi) { val c = arr[k]; r += (c shr 16) and 255; g += (c shr 8) and 255; b += c and 255 }
        val n = (hi - lo).coerceAtLeast(1)
        return (0xFF shl 24) or ((r / n).toInt() shl 16) or ((g / n).toInt() shl 8) or (b / n).toInt()
    }

    /** Average colour (ARGB) of the texels seen in photos whose position matches [where], or null if fewer than [minCount]. */
    fun meanSeenColor(minCount: Int = 50, where: (Float, Float, Float) -> Boolean): Int? {
        var r = 0.0; var g = 0.0; var b = 0.0; var n = 0
        for (t in texelIndex.indices) {
            if (accW[t] <= 0f || !where(texelPos[3 * t], texelPos[3 * t + 1], texelPos[3 * t + 2])) continue
            r += accR[t] / accW[t]; g += accG[t] / accW[t]; b += accB[t] / accW[t]; n++
        }
        if (n < minCount) return null
        return (0xFF shl 24) or ((r / n).toInt().coerceIn(0, 255) shl 16) or ((g / n).toInt().coerceIn(0, 255) shl 8) or (b / n).toInt().coerceIn(0, 255)
    }

    /**
     * Produces the final ARGB texture (row 0 = top). Unseen texels get [fillColor] at their position
     * (or the mean seen colour), gaps are dilated.
     */
    /**
     * Evens out brightness and colour between the photos: each photo (camera exposure, white balance, the sharp
     * still photo's different processing) gets one gain per colour channel, solved so that where two photos see the
     * same spot they agree. The texture is then rebuilt from the corrected photos, so the patches where one photo
     * hands over to the next no longer show. Needs [shineSamples] > 0 before the views were added. Returns the gains
     * (3 per view) or null.
     */
    fun matchViews(): FloatArray? {
        val sw = sampW ?: return null; val sc = sampC ?: return null; val sv = sampV ?: return null
        val k = shineSamples; val nv = viewCount
        if (nv < 2) return null
        val logG = Array(3) { DoubleArray(nv) }
        // Pairs: (view a, view b, per-channel log(colour a / colour b), weight), from texels two good views share.
        val pa = IntList(); val pb = IntList(); val pr = ArrayList<FloatArray>(); val pw = ArrayList<Float>()
        val stride = max(1, texelIndex.size / 60000)
        for (t in texelIndex.indices step stride) {
            val o = t * k
            var maxW = 0f
            for (j in 0 until k) if (sw[o + j] > maxW) maxW = sw[o + j]
            if (maxW <= 1e-30f) continue
            for (a in 0 until k) for (b in a + 1 until k) {
                val wa = sw[o + a]; val wb = sw[o + b]
                if (wa < maxW * 1e-3f || wb < maxW * 1e-3f || sv[o + a] == sv[o + b]) continue
                val ca = sc[o + a]; val cb = sc[o + b]
                val r = FloatArray(3); var ok = true
                for (ch in 0 until 3) {
                    val sh = 16 - 8 * ch
                    val x = (ca shr sh) and 255; val y = (cb shr sh) and 255
                    if (x < 20 || y < 20 || x > 240 || y > 240) { ok = false; break }
                    r[ch] = kotlin.math.ln(x.toFloat() / y)
                }
                if (!ok) continue
                pa.add(sv[o + a].toInt()); pb.add(sv[o + b].toInt()); pr.add(r)
                pw.add(kotlin.math.sqrt(min(wa, wb) / maxW))
            }
        }
        if (pa.size < 500) return null
        // Solve log gains by repeated averaging (Gauss-Seidel), with the average gain held at 1. Big disagreements
        // (shine, a misaligned photo) count less.
        val sum = DoubleArray(nv); val wsum = DoubleArray(nv)
        repeat(30) {
            for (ch in 0 until 3) {
                java.util.Arrays.fill(sum, 0.0); java.util.Arrays.fill(wsum, 0.0)
                val g = logG[ch]
                for (i in 0 until pa.size) {
                    val a = pa.data[i]; val b = pb.data[i]
                    // Want g[a] + log ca = g[b] + log cb.
                    val res = pr[i][ch] + g[a] - g[b]
                    val w = pw[i] / (1.0 + (res / 0.15) * (res / 0.15))
                    sum[a] += w * (g[b] - pr[i][ch]); wsum[a] += w
                    sum[b] += w * (g[a] + pr[i][ch]); wsum[b] += w
                }
                for (v in 0 until nv) if (wsum[v] > 0) g[v] = 0.5 * g[v] + 0.5 * sum[v] / wsum[v]
                val mean = (0 until nv).filter { wsum[it] > 0 }.map { g[it] }.average()
                for (v in 0 until nv) g[v] = (g[v] - mean).coerceIn(-0.4, 0.4)
            }
        }
        val gains = FloatArray(nv * 3) { kotlin.math.exp(logG[it % 3][it / 3]).toFloat() }
        // Correct the kept samples and rebuild each texel's colour from them.
        for (t in texelIndex.indices) {
            val o = t * k
            var r = 0.0; var gg = 0.0; var b = 0.0; var ws = 0.0
            for (j in 0 until k) {
                val w = sw[o + j]; if (w <= 0f) continue
                val v = sv[o + j].toInt(); val c = sc[o + j]
                val nr = (((c shr 16) and 255) * gains[3 * v]).toInt().coerceIn(0, 255)
                val ng = (((c shr 8) and 255) * gains[3 * v + 1]).toInt().coerceIn(0, 255)
                val nb = ((c and 255) * gains[3 * v + 2]).toInt().coerceIn(0, 255)
                sc[o + j] = (0xFF shl 24) or (nr shl 16) or (ng shl 8) or nb
                r += nr * w; gg += ng * w; b += nb * w; ws += w
            }
            if (ws <= 1e-30) continue
            val wt = accW[t]
            accR[t] = (r / ws).toFloat() * wt; accG[t] = (gg / ws).toFloat() * wt; accB[t] = (b / ws).toFloat() * wt
        }
        return gains
    }

    /**
     * Multi-view shine removal. Shine (specular reflection) moves with the camera; skin colour doesn't. For each
     * texel, among the views that count (weight within 1e-4 of the best, i.e. similar view quality), a view much
     * brighter than the others is a highlight: it is faded out and the colour comes from the views without it.
     * Returns how many texels changed. Needs [shineSamples] > 0 before the views were added.
     */
    fun rejectShine(where: (Float, Float, Float) -> Boolean = { _, _, _ -> true }): Int {
        val sw = sampW ?: return 0; val sc = sampC ?: return 0
        val k = shineSamples
        var changed = 0
        val lum = FloatArray(k); val sorted = FloatArray(k)
        for (t in texelIndex.indices) {
            val o = t * k
            var maxW = 0f
            for (j in 0 until k) if (sw[o + j] > maxW) maxW = sw[o + j]
            if (maxW <= 1e-30f) continue
            var m = 0
            for (j in 0 until k) {
                val w = sw[o + j]
                if (w >= maxW * 1e-4f && w > 0f) {
                    val c = sc[o + j]
                    lum[j] = 0.299f * ((c shr 16) and 255) + 0.587f * ((c shr 8) and 255) + 0.114f * (c and 255)
                    sorted[m++] = lum[j]
                } else lum[j] = -1f
            }
            if (m < 2) continue
            if (!where(texelPos[3 * t], texelPos[3 * t + 1], texelPos[3 * t + 2])) continue
            java.util.Arrays.sort(sorted, 0, m)
            val ref = max(8f, sorted[(m - 1) / 2])     // lower median: robust to one shiny view
            var r = 0.0; var g = 0.0; var b = 0.0; var wsum = 0.0; var penalised = false
            for (j in 0 until k) {
                if (lum[j] < 0f) continue
                val over = lum[j] / ref - 1.15f
                val pen = if (over > 0f) { penalised = true; kotlin.math.exp(-(over / 0.12f) * (over / 0.12f)) } else 1f
                val w = (sw[o + j] * pen).toDouble()
                val c = sc[o + j]
                r += ((c shr 16) and 255) * w; g += ((c shr 8) and 255) * w; b += (c and 255) * w; wsum += w
            }
            if (!penalised || wsum <= 1e-30) continue
            // Replace the blend with the shine-free one, keeping the texel's overall weight.
            val wt = accW[t]
            accR[t] = (r / wsum).toFloat() * wt; accG[t] = (g / wsum).toFloat() * wt; accB[t] = (b / wsum).toFloat() * wt
            changed++
        }
        return changed
    }

    fun finish(fillColor: ((Float, Float, Float) -> Int)? = null, overrideColor: ((Float, Float, Float, Int?, Int) -> Int?)? = null): IntArray {
        val out = IntArray(size * size)
        val filled = BooleanArray(size * size)
        var sr = 0.0; var sg = 0.0; var sb = 0.0; var sn = 0
        for (t in texelIndex.indices) if (accW[t] > 0f) {
            sr += accR[t] / accW[t]; sg += accG[t] / accW[t]; sb += accB[t] / accW[t]; sn++
        }
        val meanR = if (sn > 0) (sr / sn).toInt() else 180
        val meanG = if (sn > 0) (sg / sn).toInt() else 150
        val meanB = if (sn > 0) (sb / sn).toInt() else 130
        for (t in texelIndex.indices) {
            val i = texelIndex[t]
            val r: Int; val g: Int; val b: Int
            val seen = if (accW[t] > 0f) (0xFF shl 24) or
                ((accR[t] / accW[t]).toInt().coerceIn(0, 255) shl 16) or
                ((accG[t] / accW[t]).toInt().coerceIn(0, 255) shl 8) or
                (accB[t] / accW[t]).toInt().coerceIn(0, 255) else null
            val forced = overrideColor?.invoke(texelPos[3 * t], texelPos[3 * t + 1], texelPos[3 * t + 2], seen, t)
            if (forced != null) {
                r = (forced shr 16) and 255; g = (forced shr 8) and 255; b = forced and 255
            } else if (accW[t] > 0f) {
                r = (accR[t] / accW[t]).toInt().coerceIn(0, 255)
                g = (accG[t] / accW[t]).toInt().coerceIn(0, 255)
                b = (accB[t] / accW[t]).toInt().coerceIn(0, 255)
            } else if (fillColor != null) {
                val c = fillColor(texelPos[3 * t], texelPos[3 * t + 1], texelPos[3 * t + 2])
                r = (c shr 16) and 255; g = (c shr 8) and 255; b = c and 255
            } else { r = meanR; g = meanG; b = meanB }
            out[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            filled[i] = true
        }
        dilate(out, filled, 6)
        // Anything left (unused atlas cells) gets the mean colour.
        val bg = (0xFF shl 24) or (meanR shl 16) or (meanG shl 8) or meanB
        for (i in out.indices) if (!filled[i]) out[i] = bg
        return out
    }

    /**
     * Multiplies each texel of [texture] by [shade](normalY, scalar), where scalar is [vertexScalar]
     * interpolated across the triangle. Used to bake soft lighting / ambient occlusion into the texture.
     */
    fun bakeShading(texture: IntArray, vertexScalar: FloatArray, shade: (Float, Float) -> Float) {
        for (t in texelIndex.indices) {
            val f = texelFace[t]
            val w0 = texelBary[2 * t]; val w1 = texelBary[2 * t + 1]; val w2 = 1f - w0 - w1
            val sc = w0 * vertexScalar[mesh.faces[3 * f]] + w1 * vertexScalar[mesh.faces[3 * f + 1]] + w2 * vertexScalar[mesh.faces[3 * f + 2]]
            val k = shade(texelNrm[3 * t + 1], sc)
            val i = texelIndex[t]
            val c = texture[i]
            val r = (((c shr 16) and 255) * k).toInt().coerceIn(0, 255)
            val g = (((c shr 8) and 255) * k).toInt().coerceIn(0, 255)
            val b = ((c and 255) * k).toInt().coerceIn(0, 255)
            texture[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
    }

    /** Evaluates [f] at every texel's surface point into a size x size map, padded outward like the texture. */
    fun texelMap(f: (Float, Float, Float) -> Float): FloatArray {
        val out = FloatArray(size * size)
        val has = BooleanArray(size * size)
        for (t in texelIndex.indices) {
            out[texelIndex[t]] = f(texelPos[3 * t], texelPos[3 * t + 1], texelPos[3 * t + 2])
            has[texelIndex[t]] = true
        }
        repeat(6) {
            val next = has.copyOf()
            for (y in 0 until size) for (x in 0 until size) {
                val i = y * size + x
                if (has[i]) continue
                var sum = 0f; var n = 0
                for (dy in -1..1) for (dx in -1..1) {
                    val xx = x + dx; val yy = y + dy
                    if (xx < 0 || yy < 0 || xx >= size || yy >= size) continue
                    val j = yy * size + xx
                    if (has[j]) { sum += out[j]; n++ }
                }
                if (n > 0) { out[i] = sum / n; next[i] = true }
            }
            System.arraycopy(next, 0, has, 0, has.size)
        }
        return out
    }

    /**
     * Mirrors the face across x = [mirrorX]: texels (matching [where]) that were only seen badly take the colour
     * of their mirror-image point when that was seen at least twice as well. Fixes a weak side of the face.
     * Works on the finished [texture] in place.
     */
    fun mirrorWeakSide(texture: IntArray, mirrorX: Float, where: (Float, Float, Float) -> Float) {
        val cell = 0.002f
        val grid = HashMap<Long, Int>()
        fun key(x: Float, y: Float, z: Float): Long {
            val i = kotlin.math.floor(x / cell).toLong(); val j = kotlin.math.floor(y / cell).toLong(); val k = kotlin.math.floor(z / cell).toLong()
            return (i and 0x1FFFFF) or ((j and 0x1FFFFF) shl 21) or ((k and 0x1FFFFF) shl 42)
        }
        for (t in texelIndex.indices) {
            if (bestScore[t] <= 0f) continue
            val kk = key(texelPos[3 * t], texelPos[3 * t + 1], texelPos[3 * t + 2])
            val prev = grid[kk]
            if (prev == null || bestScore[t] > bestScore[prev]) grid[kk] = t
        }
        val src = texture.copyOf()
        val n = size * size
        // 1. For each texel: the mirror-side colour, and how much to use it (by how much better that side was seen).
        val mirrorCol = IntArray(n); val kRaw = FloatArray(n); val has = FloatArray(n)
        for (t in texelIndex.indices) {
            val i = texelIndex[t]
            has[i] = 1f
            val x = texelPos[3 * t]; val y = texelPos[3 * t + 1]; val z = texelPos[3 * t + 2]
            val w = where(x, y, z)
            if (w <= 0f) continue
            val mx = 2 * mirrorX - x
            var best = -1; var bs = 0f
            // search the mirror point's cell and its neighbours
            for (dz in -1..1) for (dy in -1..1) for (dx in -1..1) {
                val m = grid[key(mx + dx * cell, y + dy * cell, z + dz * cell)] ?: continue
                if (bestScore[m] > bs) { bs = bestScore[m]; best = m }
            }
            if (best < 0 || bs < 0.25f) continue
            mirrorCol[i] = src[texelIndex[best]]
            // Ramps in from 1.5x to 4x better, so there's no hard edge where the mirror side starts to win.
            kRaw[i] = w * ((bs / max(bestScore[t], 1e-3f) - 1.5f) / 2.5f).coerceIn(0f, 1f)
        }
        if (kRaw.none { it > 0f }) return
        // 2. Soften the amount over about a centimetre and a half of skin, so the copy fades in.
        val r = max(4, size / 64)
        val kb = blur(kRaw, r); val hb = blur(has, r)
        val k = FloatArray(n) { if (has[it] > 0f && hb[it] > 1e-3f) (kb[it] / hb[it]) else 0f }
        // 3. Match the copy's broad colour and brightness to the skin it replaces (it comes from another photo).
        val rr = max(8, size / 32)
        val useM = FloatArray(n) { if (kRaw[it] > 0f) 1f else 0f }
        val bu = blur(useM, rr)
        val gain = Array(3) { ch ->
            val sh = 16 - 8 * ch
            val own = blur(FloatArray(n) { ((src[it] shr sh) and 255) * useM[it] }, rr)
            val mir = blur(FloatArray(n) { ((mirrorCol[it] shr sh) and 255) * useM[it] }, rr)
            FloatArray(n) { if (bu[it] > 1e-3f && mir[it] > 1e-3f) (own[it] / mir[it]).coerceIn(0.7f, 1.4f) else 1f }
        }
        for (t in texelIndex.indices) {
            val i = texelIndex[t]
            val kk = k[i].coerceIn(0f, 1f)
            if (kk <= 0.005f || kRaw[i] <= 0f && mirrorCol[i] == 0) continue
            val a = src[i]; val b = mirrorCol[i]
            if (b == 0) continue
            fun ch(c: Int): Int { val sh = 16 - 8 * c; return (((a shr sh) and 255) * (1 - kk) + ((b shr sh) and 255) * gain[c][i] * kk).toInt().coerceIn(0, 255) }
            texture[i] = (0xFF shl 24) or (ch(0) shl 16) or (ch(1) shl 8) or ch(2)
        }
    }

    /**
     * Re-pads the gaps around the texture islands from the finished surface colours. Without this, later passes
     * (de-lighting, mirroring...) change the surface but not the padding, and the old colours show as thin lines
     * along the island edges when the texture is filtered.
     */
    fun refreshPadding(texture: IntArray, passes: Int = 6) {
        val filled = BooleanArray(size * size)
        for (t in texelIndex.indices) filled[texelIndex[t]] = true
        dilate(texture, filled, passes)
    }

    /**
     * Removes uneven lighting (a shadowed side, a bright spot) from the photo part of [texture]: each texel is
     * divided by its blurred brightness relative to [targetLuma], over texels where [amount] (per texel map) > 0.
     */
    fun delight(texture: IntArray, amount: FloatArray, targetLuma: Float, strength: Float = 0.75f) {
        val n = size * size
        val lum = FloatArray(n); val w = FloatArray(n)
        for (i in 0 until n) if (amount[i] > 0.05f) {
            val c = texture[i]
            lum[i] = (0.299f * ((c shr 16) and 255) + 0.587f * ((c shr 8) and 255) + 0.114f * (c and 255)) * amount[i]
            w[i] = amount[i]
        }
        val r = max(4, size / 64)
        val bl = blur(lum, r); val bw = blur(w, r)
        for (i in 0 until n) {
            if (amount[i] <= 0.05f || bw[i] < 0.2f) continue
            val local = bl[i] / bw[i]
            if (local < 1f) continue
            val gain = Math.pow((targetLuma / local).toDouble(), strength.toDouble()).toFloat().coerceIn(0.7f, 1.6f)
            val k = 1f + (gain - 1f) * amount[i]
            val c = texture[i]
            fun ch(sh: Int) = (((c shr sh) and 255) * k).toInt().coerceIn(0, 255)
            texture[i] = (0xFF shl 24) or (ch(16) shl 16) or (ch(8) shl 8) or ch(0)
        }
    }

    /**
     * Takes the lighting out of the photo on the face (where [amount] > 0), leaving flat, even skin colour:
     *  1. Fits how each colour channel's brightness follows the surface direction (a soft light from one side and
     *     its colour, first-order spherical harmonics; with [secondOrder] the full 9-term model, which also takes
     *     a light from above plus fill, or two lights) over plain skin ([use]) and divides it out.
     *  2. Evens out the large shadows left over that direction can't explain (e.g. under the brows and nose).
     *  3. Tones down shiny highlights; with [shineColour] their washed-out colour is also given back the colour of
     *     the skin around them (shine is the light's colour, not the skin's).
     */
    fun removeLighting(texture: IntArray, amount: FloatArray, targetLuma: Float, secondOrder: Boolean = false, shineColour: Boolean = false,
                       use: (Float, Float, Float) -> Boolean) {
        val nb = if (secondOrder) 9 else 4
        fun basis(nx: Float, ny: Float, nz: Float, out: DoubleArray) {
            out[0] = 1.0; out[1] = nx.toDouble(); out[2] = ny.toDouble(); out[3] = nz.toDouble()
            if (nb > 4) {
                out[4] = (nx * ny).toDouble(); out[5] = (nx * nz).toDouble(); out[6] = (ny * nz).toDouble()
                out[7] = (nx * nx - ny * ny).toDouble(); out[8] = (3f * nz * nz - 1f).toDouble()
            }
        }
        val ata = Array(nb) { DoubleArray(nb) }
        val atb = Array(3) { DoubleArray(nb) }
        val bv = DoubleArray(9)
        var count = 0
        for (t in texelIndex.indices) {
            val i = texelIndex[t]
            if (amount[i] < 0.8f) continue
            val x = texelPos[3 * t]; val y = texelPos[3 * t + 1]; val z = texelPos[3 * t + 2]
            if (!use(x, y, z)) continue
            basis(texelNrm[3 * t], texelNrm[3 * t + 1], texelNrm[3 * t + 2], bv)
            val c = texture[i]
            val rgb = doubleArrayOf(((c shr 16) and 255).toDouble(), ((c shr 8) and 255).toDouble(), (c and 255).toDouble())
            for (r in 0 until nb) { for (k in 0 until nb) ata[r][k] += bv[r] * bv[k]; for (ch in 0 until 3) atb[ch][r] += bv[r] * rgb[ch] }
            count++
        }
        if (count >= 200) {
            // A little damping; more on the second-order terms, so they only take real lighting (a face only covers
            // half the directions, and they could otherwise soak up real colour such as rosy cheeks).
            for (r in 0 until nb) ata[r][r] += count * (if (r < 4) 1e-3 else 2e-2)
            val coef = Array(3) { ch -> solveN(ata, atb[ch]) }
            fun shadeOf(cf: DoubleArray, nx: Float, ny: Float, nz: Float): Double {
                basis(nx, ny, nz, bv); var v = 0.0; for (r in 0 until nb) v += cf[r] * bv[r]; return v
            }
            // Average shading per channel over the fitted skin, so the overall brightness and colour are kept.
            val mean = DoubleArray(3)
            for (t in texelIndex.indices) {
                val i = texelIndex[t]
                if (amount[i] < 0.8f || !use(texelPos[3 * t], texelPos[3 * t + 1], texelPos[3 * t + 2])) continue
                for (ch in 0 until 3) mean[ch] += shadeOf(coef[ch], texelNrm[3 * t], texelNrm[3 * t + 1], texelNrm[3 * t + 2])
            }
            for (ch in 0 until 3) mean[ch] /= count
            // Correction per texel, smoothed a little so small misfits at sharp edges (nose, face outline) don't
            // leave thin rings.
            val n0 = size * size
            val ratio = Array(3) { FloatArray(n0) }
            val has = FloatArray(n0)
            for (t in texelIndex.indices) {
                val i = texelIndex[t]
                if (amount[i] <= 0.05f) continue
                val nx = texelNrm[3 * t]; val ny = texelNrm[3 * t + 1]; val nz = texelNrm[3 * t + 2]
                for (ch in 0 until 3) {
                    val shade = shadeOf(coef[ch], nx, ny, nz)
                    ratio[ch][i] = (mean[ch] / max(shade, 0.25 * mean[ch])).toFloat().coerceIn(0.6f, 1.8f)
                }
                has[i] = 1f
            }
            val rr = max(2, size / 256)
            val bh = blur(has, rr)
            val smooth = Array(3) { ch -> blur(FloatArray(n0) { ratio[ch][it] * has[it] }, rr) }
            for (i in 0 until n0) {
                val a = amount[i]
                if (a <= 0.05f || has[i] == 0f || bh[i] < 1e-3f) continue
                val c = texture[i]
                var out = 0xFF shl 24
                for (ch in 0 until 3) {
                    val k = 1f + (smooth[ch][i] / bh[i] - 1f) * a
                    val sh = 16 - 8 * ch
                    out = out or ((((c shr sh) and 255) * k).toInt().coerceIn(0, 255) shl sh)
                }
                texture[i] = out
            }
        }
        // 2. Large leftover shadows.
        delight(texture, amount, targetLuma, strength = 1f)
        // 3. Highlights: brightness well above the surrounding skin is pulled back towards it.
        val n = size * size
        val lum = FloatArray(n); val wt = FloatArray(n)
        for (i in 0 until n) if (amount[i] > 0.05f) {
            val c = texture[i]
            lum[i] = 0.299f * ((c shr 16) and 255) + 0.587f * ((c shr 8) and 255) + 0.114f * (c and 255)
            wt[i] = 1f
        }
        // With [shineColour], a wider neighbourhood too, so broad shine (a whole shiny forehead) is caught.
        val r = if (shineColour) max(6, size / 48) else max(3, size / 128)
        val bl = blur(FloatArray(n) { lum[it] * wt[it] }, r); val bw = blur(wt, r)
        // Local skin colour (chromaticity) around each texel, for giving shine its colour back.
        val chroma = if (shineColour) Array(3) { ch ->
            val sh = 16 - 8 * ch
            blur(FloatArray(n) { if (wt[it] > 0f) ((texture[it] shr sh) and 255).toFloat() else 0f }, r)
        } else null
        for (i in 0 until n) {
            if (amount[i] <= 0.05f || bw[i] < 0.3f || lum[i] <= 0f) continue
            val local = bl[i] / bw[i]
            val cap = local * (if (shineColour) 1.06f else 1.1f)
            if (lum[i] <= cap) continue
            val target = cap + (lum[i] - cap) * (if (shineColour) 0.2f else 0.3f)
            val k = 1f + (target / lum[i] - 1f) * amount[i]
            val c = texture[i]
            if (chroma != null) {
                // Shine amount 0..1: how far above the surrounding skin it is.
                val spec = ((lum[i] / local - 1.06f) / 0.2f).coerceIn(0f, 1f) * amount[i]
                val lr = chroma[0][i]; val lg = chroma[1][i]; val lb = chroma[2][i]
                val ll = max(1f, 0.299f * lr + 0.587f * lg + 0.114f * lb)
                var out = 0xFF shl 24
                for (ch in 0 until 3) {
                    val sh = 16 - 8 * ch
                    val own = ((c shr sh) and 255) * k
                    val skin = (if (ch == 0) lr else if (ch == 1) lg else lb) / ll * target
                    out = out or ((own + (skin - own) * spec).toInt().coerceIn(0, 255) shl sh)
                }
                texture[i] = out
                continue
            }
            fun ch(sh: Int) = (((c shr sh) and 255) * k).toInt().coerceIn(0, 255)
            texture[i] = (0xFF shl 24) or (ch(16) shl 16) or (ch(8) shl 8) or ch(0)
        }
    }

    private fun solveN(a0: Array<DoubleArray>, b0: DoubleArray): DoubleArray {
        val n = b0.size
        val a = Array(n) { a0[it].copyOf() }; val b = b0.copyOf()
        for (col in 0 until n) {
            var piv = col
            for (r in col + 1 until n) if (kotlin.math.abs(a[r][col]) > kotlin.math.abs(a[piv][col])) piv = r
            val tr = a[col]; a[col] = a[piv]; a[piv] = tr
            val tb = b[col]; b[col] = b[piv]; b[piv] = tb
            if (kotlin.math.abs(a[col][col]) < 1e-12) continue
            for (r in 0 until n) if (r != col) {
                val f = a[r][col] / a[col][col]
                for (k in col until n) a[r][k] -= f * a[col][k]
                b[r] -= f * b[col]
            }
        }
        return DoubleArray(n) { if (kotlin.math.abs(a[it][it]) < 1e-12) 0.0 else b[it] / a[it][it] }
    }

    private fun solve4(a0: Array<DoubleArray>, b0: DoubleArray): DoubleArray {
        val a = Array(4) { a0[it].copyOf() }; val b = b0.copyOf()
        for (col in 0 until 4) {
            var piv = col
            for (r in col + 1 until 4) if (kotlin.math.abs(a[r][col]) > kotlin.math.abs(a[piv][col])) piv = r
            val tr = a[col]; a[col] = a[piv]; a[piv] = tr
            val tb = b[col]; b[col] = b[piv]; b[piv] = tb
            if (kotlin.math.abs(a[col][col]) < 1e-12) continue
            for (r in 0 until 4) if (r != col) {
                val f = a[r][col] / a[col][col]
                for (k in col until 4) a[r][k] -= f * a[col][k]
                b[r] -= f * b[col]
            }
        }
        return DoubleArray(4) { if (kotlin.math.abs(a[it][it]) < 1e-12) 0.0 else b[it] / a[it][it] }
    }

    private fun blur(src: FloatArray, r: Int): FloatArray {
        val tmp = FloatArray(src.size); val out = FloatArray(src.size)
        for (y in 0 until size) {
            var sum = 0f
            for (x in -r..r) sum += src[y * size + x.coerceIn(0, size - 1)]
            for (x in 0 until size) {
                tmp[y * size + x] = sum
                sum += src[y * size + (x + r + 1).coerceAtMost(size - 1)] - src[y * size + (x - r).coerceAtLeast(0)]
            }
        }
        for (x in 0 until size) {
            var sum = 0f
            for (y in -r..r) sum += tmp[y.coerceIn(0, size - 1) * size + x]
            for (y in 0 until size) {
                out[y * size + x] = sum / ((2 * r + 1) * (2 * r + 1))
                sum += tmp[(y + r + 1).coerceAtMost(size - 1) * size + x] - tmp[(y - r).coerceAtLeast(0) * size + x]
            }
        }
        return out
    }

    /**
     * A small square of fine skin detail (high-pass luminance, around 0) cut from the photo where [where] holds,
     * for painting real-looking skin onto parts the camera never saw. Null if no clean patch was found.
     */
    fun skinDetailPatch(texture: IntArray, where: (Float, Float, Float) -> Boolean, patch: Int = 40): FloatArray? {
        val ok = BooleanArray(size * size)
        for (t in texelIndex.indices) if (bestScore[t] > 0.3f && where(texelPos[3 * t], texelPos[3 * t + 1], texelPos[3 * t + 2])) ok[texelIndex[t]] = true
        fun lum(x: Int, y: Int): Float {
            val c = texture[y * size + x]
            return 0.299f * ((c shr 16) and 255) + 0.587f * ((c shr 8) and 255) + 0.114f * (c and 255)
        }
        // Every fully-covered candidate patch; keep the plainest one. A patch with a crease, a shadow edge or a
        // stray hair in it repeats all over the head as the same mark (it looked like worms on the scalp).
        var bx = -1; var by = -1; var best = Float.MAX_VALUE
        val step = 6
        for (y in 0 until size - patch step step) for (x in 0 until size - patch step step) {
            if (!ok[(y + patch / 2) * size + x + patch / 2]) continue
            var full = true
            for (yy in y until y + patch step 2) { for (xx in x until x + patch step 2) if (!ok[yy * size + xx]) { full = false; break }; if (!full) break }
            if (!full) continue
            // Structure: how much 4x4-block averages vary (pores average out, creases and edges don't).
            var s1 = 0f; var s2 = 0f; var cnt = 0
            for (by4 in y until y + patch - 3 step 4) for (bx4 in x until x + patch - 3 step 4) {
                var m = 0f
                for (dy in 0 until 4) for (dx in 0 until 4) m += lum(bx4 + dx, by4 + dy)
                m /= 16f; s1 += m; s2 += m * m; cnt++
            }
            val v = s2 / cnt - (s1 / cnt) * (s1 / cnt)
            if (v < best) { best = v; bx = x; by = y }
        }
        if (bx < 0) return null
        val l = FloatArray(patch * patch)
        for (j in 0 until patch) for (i in 0 until patch) l[j * patch + i] = lum(bx + i, by + j)
        // Fine high-pass only (minus a 5x5 local mean, wrapping so the patch tiles): pores and grain, no larger shapes.
        val out = FloatArray(patch * patch)
        for (j in 0 until patch) for (i in 0 until patch) {
            var sum = 0f
            for (dj in -2..2) for (di in -2..2) sum += l[((j + dj + patch) % patch) * patch + (i + di + patch) % patch]
            out[j * patch + i] = (l[j * patch + i] - sum / 25f).coerceIn(-18f, 18f)
        }
        return out
    }

    /** Best view score of texel [t] (0 = never seen; about 1 = seen front-on, sharp, close). */
    fun seenScore(t: Int) = bestScore[t]

    /** Segmenter class of texel [t] from its best photo, or -1. */
    fun texelLabel(t: Int) = bestLabel[t].toInt()

    /** Position of texel [t] in the build frame. */
    fun texelX(t: Int) = texelPos[3 * t]
    /** Up component of texel [t]'s surface normal. */
    fun texelNormalY(t: Int) = texelNrm[3 * t + 1]
    fun texelY(t: Int) = texelPos[3 * t + 1]
    fun texelZ(t: Int) = texelPos[3 * t + 2]

    /**
     * Per-texel values ([f] of texel index) softened in texture space by [blurRadius] texels; returns one value per
     * texel, plus the same as a size x size map (for [removeLighting]).
     */
    fun texelField(blurRadius: Int, f: (Int) -> Float): Pair<FloatArray, FloatArray> {
        val map = FloatArray(size * size); val has = FloatArray(size * size)
        for (t in texelIndex.indices) { map[texelIndex[t]] = f(t); has[texelIndex[t]] = 1f }
        val outMap = if (blurRadius > 0) {
            val bm = blur(FloatArray(size * size) { map[it] * has[it] }, blurRadius); val bh = blur(has, blurRadius)
            FloatArray(size * size) { if (has[it] > 0f && bh[it] > 1e-4f) bm[it] / bh[it] else 0f }
        } else map
        return FloatArray(texelIndex.size) { outMap[texelIndex[it]] } to outMap
    }

    /** Like [mapTexels], also giving the texel index t: [f](t, x, y, z, nx, ny, nz, argb) -> argb. */
    fun mapTexelsT(texture: IntArray, f: (Int, Float, Float, Float, Float, Float, Float, Int) -> Int) {
        for (t in texelIndex.indices) {
            val i = texelIndex[t]
            texture[i] = f(t, texelPos[3 * t], texelPos[3 * t + 1], texelPos[3 * t + 2], texelNrm[3 * t], texelNrm[3 * t + 1], texelNrm[3 * t + 2], texture[i])
        }
    }

    /**
     * A large square of real skin cut from the photo where [where] holds, as colour detail (RGB around 0, per channel,
     * after taking out the local average), for covering parts no photo saw. Tries [sizes] largest first.
     * Returns the patch (3 floats per texel), its side in texels and the metres it covers on the head.
     */
    fun skinColourPatch(texture: IntArray, where: (Float, Float, Float) -> Boolean, sizes: IntArray = intArrayOf(112, 80, 56, 40)): Triple<FloatArray, Int, Float>? {
        val ok = BooleanArray(size * size)
        val tAt = IntArray(size * size) { -1 }
        for (t in texelIndex.indices) {
            tAt[texelIndex[t]] = t
            if (bestScore[t] > 0.3f && where(texelPos[3 * t], texelPos[3 * t + 1], texelPos[3 * t + 2])) ok[texelIndex[t]] = true
        }
        for (patch in sizes) {
            if (patch >= size) continue
            var bx = -1; var by = -1
            loop@ for (y in 0 until size - patch step 4) for (x in 0 until size - patch step 4) {
                if (!ok[(y + patch / 2) * size + x + patch / 2]) continue
                var full = true
                for (yy in y until y + patch step 2) { for (xx in x until x + patch step 2) if (!ok[yy * size + xx]) { full = false; break }; if (!full) break }
                if (full) { bx = x; by = y; break@loop }
            }
            if (bx < 0) continue
            // Metres covered: distance between the patch's corner texels on the surface.
            val a = tAt[by * size + bx]; val b = tAt[by * size + bx + patch - 1]; val c = tAt[(by + patch - 1) * size + bx]
            if (a < 0 || b < 0 || c < 0) continue
            fun dist(p: Int, q: Int) = len3(texelPos[3 * p] - texelPos[3 * q], texelPos[3 * p + 1] - texelPos[3 * q + 1], texelPos[3 * p + 2] - texelPos[3 * q + 2])
            val metres = (dist(a, b) + dist(a, c)) / 2 * patch / (patch - 1)
            if (metres < 0.005f) continue
            val n = patch * patch
            val ch = Array(3) { k -> FloatArray(n) { val p = texture[(by + it / patch) * size + bx + it % patch]; ((p shr (16 - 8 * k)) and 255).toFloat() } }
            val out = FloatArray(3 * n)
            val r = 7
            for (k in 0 until 3) {
                val src = ch[k]
                // Local mean with mirrored edges, so the patch also repeats seamlessly when mirrored.
                fun at(i: Int, j: Int): Float {
                    val ii = if (i < 0) -i - 1 else if (i >= patch) 2 * patch - i - 1 else i
                    val jj = if (j < 0) -j - 1 else if (j >= patch) 2 * patch - j - 1 else j
                    return src[jj * patch + ii]
                }
                for (j in 0 until patch) for (i in 0 until patch) {
                    var sum = 0f
                    for (dj in -r..r step 2) for (di in -r..r step 2) sum += at(i + di, j + dj)
                    out[3 * (j * patch + i) + k] = (src[j * patch + i] - sum / 64f).coerceIn(-45f, 45f)
                }
            }
            return Triple(out, patch, metres)
        }
        return null
    }

    /** Rewrites every surface texel of [texture]: [f](x, y, z, nx, ny, nz, argb) -> argb. */
    fun mapTexels(texture: IntArray, f: (Float, Float, Float, Float, Float, Float, Int) -> Int) {
        for (t in texelIndex.indices) {
            val i = texelIndex[t]
            texture[i] = f(texelPos[3 * t], texelPos[3 * t + 1], texelPos[3 * t + 2], texelNrm[3 * t], texelNrm[3 * t + 1], texelNrm[3 * t + 2], texture[i])
        }
    }

    companion object {
        /** Image pixels per metre of surface at which a photo stops getting extra credit for resolution. */
        const val TEXEL_DENSITY = 2600f

        /** Relative quality (0..1] of each keyframe from its blur score, for [addView]. */
        fun qualities(keyframes: List<Keyframe>): FloatArray {
            val best = keyframes.maxOfOrNull { it.sharpness } ?: 0f
            return FloatArray(keyframes.size) { i ->
                val s = keyframes[i].sharpness
                if (best <= 0f || s <= 0f) 1f else sqrt(s / best).coerceIn(0.05f, 1f)
            }
        }
    }

    private fun dilate(img: IntArray, filled: BooleanArray, passes: Int) {
        val next = BooleanArray(filled.size)
        repeat(passes) {
            System.arraycopy(filled, 0, next, 0, filled.size)
            for (y in 0 until size) for (x in 0 until size) {
                val i = y * size + x
                if (filled[i]) continue
                var r = 0; var g = 0; var b = 0; var n = 0
                for (dy in -1..1) for (dx in -1..1) {
                    val xx = x + dx; val yy = y + dy
                    if (xx < 0 || yy < 0 || xx >= size || yy >= size) continue
                    val j = yy * size + xx
                    if (!filled[j]) continue
                    val c = img[j]
                    r += (c shr 16) and 255; g += (c shr 8) and 255; b += c and 255; n++
                }
                if (n > 0) {
                    img[i] = (0xFF shl 24) or ((r / n) shl 16) or ((g / n) shl 8) or (b / n)
                    next[i] = true
                }
            }
            System.arraycopy(next, 0, filled, 0, filled.size)
        }
    }
}
