package com.headscan.core

import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * The person's own hair, measured from the photos with the AI segmenter's hair labels instead of a preset style.
 *
 * Directions from the centre of the head are sampled on a grid (around the head and from below the ears up to the
 * crown). For each direction:
 *  - **coverage**: does hair grow on the scalp there? The scalp point is looked at in every photo that faces it, and
 *    counts as hair when the segmenter labelled it hair.
 *  - **thickness**: how far the hair stands out from the scalp. Where a photo sees that part of the head side-on (on
 *    the person's outline), stepping outwards from the scalp shows where the hair ends and the background begins.
 *    Each such photo limits the thickness; the smallest limit is kept (the hair has to fit every outline).
 * Directions no photo saw (the back of the head with one front photo) are filled in from the ones that were seen,
 * mostly from the same height round the head, then everything is smoothed so the hair has no steps.
 */
class AutoHair private constructor(
    private val cx: Float, private val cy: Float, private val cz: Float,
    private val thick: FloatArray, private val cover: FloatArray,
) {
    /** Hair thickness (metres) at the scalp point (x, y, z). */
    fun thickness(x: Float, y: Float, z: Float): Float = lookup(thick, x, y, z)

    /** 0..1 how much hair grows on the scalp at (x, y, z). */
    fun coverage(x: Float, y: Float, z: Float): Float = lookup(cover, x, y, z)

    private fun lookup(grid: FloatArray, x: Float, y: Float, z: Float): Float {
        val dx = x - cx; val dy = y - cy; val dz = z - cz
        val r = sqrt(dx * dx + dy * dy + dz * dz)
        if (r < 1e-5f) return 0f
        val el = asin((dy / r).coerceIn(-1f, 1f))
        if (el < EL_MIN) return 0f
        val az = atan2(dx, dz)
        val fi = (az + PI) / (2 * PI) * NA - 0.5f
        val fj = ((el - EL_MIN) / (EL_MAX - EL_MIN) * (NE - 1)).coerceIn(0f, (NE - 1).toFloat())
        val i0 = kotlin.math.floor(fi).toInt(); val tx = fi - i0
        val j0 = fj.toInt().coerceAtMost(NE - 2); val ty = fj - j0
        fun g(i: Int, j: Int) = grid[j * NA + ((i % NA) + NA) % NA]
        val v = (g(i0, j0) * (1 - tx) + g(i0 + 1, j0) * tx) * (1 - ty) + (g(i0, j0 + 1) * (1 - tx) + g(i0 + 1, j0 + 1) * tx) * ty
        // Fade out under the lowest row (round the nape and below the ears).
        val low = ((el - EL_MIN) / 0.12f).coerceIn(0f, 1f)
        return v * low
    }

    /** A photo and the segmenter's labels for it. */
    class View(val kf: Keyframe, val labels: SkinLabels)

    companion object {
        const val NA = 72            // around the head
        const val NE = 36            // bottom (below the ears) to the crown
        private const val PI = Math.PI.toFloat()
        private val EL_MIN = -55f * PI / 180f
        private val EL_MAX = PI / 2
        /** Longest hair measured from the outline (metres). */
        const val MAX_THICK = 0.06f
        private const val STEP = 0.002f

        /**
         * Measures the hair around the head [scalp] (a signed distance, negative inside, without any hair), centred at
         * (cx, cy, cz), from [views]. Null when the photos don't show enough hair or head to go on.
         */
        fun measure(scalp: (Float, Float, Float) -> Float, cx: Float, cy: Float, cz: Float, views: List<View>,
                    isFace: (Float, Float, Float) -> Float): AutoHair? {
            if (views.isEmpty()) return null
            val n = NA * NE
            val coverSum = FloatArray(n); val coverW = FloatArray(n)
            val thickMin = FloatArray(n) { Float.MAX_VALUE }
            val p = FloatArray(3)
            for (j in 0 until NE) for (i in 0 until NA) {
                val el = EL_MIN + (EL_MAX - EL_MIN) * j / (NE - 1)
                val az = (i + 0.5f) / NA * 2 * PI - PI
                val dx = cos(el) * sin(az); val dy = sin(el); val dz = cos(el) * cos(az)
                // Scalp along this direction: step out from the centre until outside the head.
                var r = 0.03f
                while (r < 0.2f && scalp(cx + dx * r, cy + dy * r, cz + dz * r) < 0f) r += 0.002f
                if (r >= 0.2f) continue
                // Refine to the surface.
                var lo = r - 0.002f; var hi = r
                repeat(6) { val m = (lo + hi) / 2; if (scalp(cx + dx * m, cy + dy * m, cz + dz * m) < 0f) lo = m else hi = m }
                r = (lo + hi) / 2
                val sx = cx + dx * r; val sy = cy + dy * r; val sz = cz + dz * r
                // The scanned face is never hair.
                if (isFace(sx, sy, sz) > 0.6f) { coverSum[j * NA + i] = 0f; coverW[j * NA + i] = 1f; thickMin[j * NA + i] = 0f; continue }
                // Surface normal from the scalp's gradient.
                val e = 0.002f
                var nx = scalp(sx + e, sy, sz) - scalp(sx - e, sy, sz)
                var ny = scalp(sx, sy + e, sz) - scalp(sx, sy - e, sz)
                var nz = scalp(sx, sy, sz + e) - scalp(sx, sy, sz - e)
                val nl = sqrt(nx * nx + ny * ny + nz * nz).coerceAtLeast(1e-6f); nx /= nl; ny /= nl; nz /= nl
                val k = j * NA + i
                for (v in views) {
                    val kf = v.kf
                    var vx = kf.camX - sx; var vy = kf.camY - sy; var vz = kf.camZ - sz
                    val vl = sqrt(vx * vx + vy * vy + vz * vz).coerceAtLeast(1e-6f); vx /= vl; vy /= vl; vz /= vl
                    val facing = nx * vx + ny * vy + nz * vz
                    // Coverage: photos that face this bit of scalp (not too obliquely).
                    if (facing > 0.35f && project(v, sx, sy, sz, p)) {
                        val l = v.labels.at(p[0], p[1])
                        if (l >= 0) {
                            val w = facing * facing
                            coverW[k] += w
                            if (l == SkinLabels.HAIR) coverSum[k] += w
                        }
                    }
                    // Thickness: photos that see this direction side-on, so it lies on the outline.
                    if (abs(facing) < 0.45f) {
                        if (!project(v, sx, sy, sz, p)) continue
                        if (v.labels.at(p[0], p[1]) != SkinLabels.HAIR) continue
                        var t = 0f
                        while (t < MAX_THICK) {
                            val q = t + STEP
                            if (!project(v, sx + nx * q, sy + ny * q, sz + nz * q, p)) break
                            val l = v.labels.at(p[0], p[1])
                            if (l == SkinLabels.BACKGROUND || l < 0) break
                            t = q
                        }
                        thickMin[k] = min(thickMin[k], t)
                    }
                }
            }
            // Anything to go on?
            var seen = 0; var hairSeen = 0
            for (k in 0 until n) if (coverW[k] > 0f) { seen++; if (coverSum[k] / coverW[k] > 0.5f) hairSeen++ }
            if (seen < n / 10 || hairSeen < 20) return null
            val cover = FloatArray(n) { if (coverW[it] > 0f) coverSum[it] / coverW[it] else Float.NaN }
            val thick = FloatArray(n) { if (thickMin[it] < Float.MAX_VALUE) thickMin[it] else Float.NaN }
            fillUnseen(cover); fillUnseen(thick)
            smooth(cover, 3); smooth(thick, 6)
            for (k in 0 until n) {
                cover[k] = smoothstep(0.3f, 0.7f, cover[k])
                thick[k] = thick[k].coerceIn(0f, MAX_THICK)
            }
            return AutoHair(cx, cy, cz, thick, cover)
        }

        /** Projects (x, y, z) into [v]'s photo; false if behind the camera or outside the photo. */
        private fun project(v: View, x: Float, y: Float, z: Float, out: FloatArray): Boolean {
            val m = v.kf.worldToCam
            val ccx = m[0] * x + m[4] * y + m[8] * z + m[12]
            val ccy = m[1] * x + m[5] * y + m[9] * z + m[13]
            val ccz = m[2] * x + m[6] * y + m[10] * z + m[14]
            val d = -ccz
            if (d < 0.05f) return false
            val ci = v.kf.colorIntrinsics.scaledTo(v.labels.width, v.labels.height)
            val u = ci.fx * ccx / d + ci.cx
            val w = ci.cy - ci.fy * ccy / d
            if (u < 0f || w < 0f || u >= v.labels.width || w >= v.labels.height) return false
            out[0] = u; out[1] = w
            return true
        }

        /**
         * Fills NaN cells: first from seen cells at the same height round the head (the back of the head is usually
         * like its sides), then from neighbouring heights.
         */
        private fun fillUnseen(g: FloatArray) {
            for (j in 0 until NE) {
                // Around the ring: each unseen cell takes the nearer seen neighbours either way round.
                val row = FloatArray(NA) { g[j * NA + it] }
                if (row.all { it.isNaN() }) continue
                for (i in 0 until NA) if (row[i].isNaN()) {
                    var a = 1; while (row[((i - a) % NA + NA) % NA].isNaN()) a++
                    var b = 1; while (row[(i + b) % NA].isNaN()) b++
                    val va = row[((i - a) % NA + NA) % NA]; val vb = row[(i + b) % NA]
                    g[j * NA + i] = (va * b + vb * a) / (a + b)
                }
            }
            // Whole rows unseen: from the nearest row that has values.
            for (j in 0 until NE) if (g[j * NA].isNaN()) {
                var d = 1
                while (d < NE) {
                    val up = j + d; val dn = j - d
                    if (up < NE && !g[up * NA].isNaN()) { for (i in 0 until NA) g[j * NA + i] = g[up * NA + i]; break }
                    if (dn >= 0 && !g[dn * NA].isNaN()) { for (i in 0 until NA) g[j * NA + i] = g[dn * NA + i]; break }
                    d++
                }
                if (d >= NE) for (i in 0 until NA) g[j * NA + i] = 0f
            }
        }

        private fun smooth(g: FloatArray, passes: Int) {
            repeat(passes) {
                val c = g.copyOf()
                for (j in 0 until NE) for (i in 0 until NA) {
                    var s = 0f; var w = 0f
                    for (dj in -1..1) for (di in -1..1) {
                        val jj = j + dj; if (jj < 0 || jj >= NE) continue
                        val ww = if (di == 0 && dj == 0) 4f else if (di == 0 || dj == 0) 2f else 1f
                        s += c[jj * NA + ((i + di) % NA + NA) % NA] * ww; w += ww
                    }
                    g[j * NA + i] = s / w
                }
            }
        }

        private fun smoothstep(e0: Float, e1: Float, x: Float): Float {
            val t = ((x - e0) / (e1 - e0)).coerceIn(0f, 1f)
            return t * t * (3f - 2f * t)
        }
    }
}
