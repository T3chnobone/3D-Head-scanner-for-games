package com.headscan.core

import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/** One touch of the erase brush: a point on the head (head frame, metres) and the surface normal there. */
class EraseDab(val x: Float, val y: Float, val z: Float, val nx: Float, val ny: Float, val nz: Float)

/**
 * One finger stroke of the erase brush. Within a stroke the brush never goes past [strength] (going over the same
 * spot again in one stroke doesn't stack); each new stroke takes away that much more of what is left.
 */
class EraseStroke(val radius: Float, val strength: Float) {
    val dabs = ArrayList<EraseDab>()
}

/**
 * The preview's erase brush: blends parts of the photo texture back to the generic head under it (or, for a head
 * without one, makes them see-through). Strokes are kept in 3D, not as
 * texels, so they still land in the same place after the head is rebuilt with a different texture layout.
 */
object TextureEraser {

    /** Un-indexed triangle arrays, as [ScanResult.previewArrays]: xyz, outward normal, st (t = 0 at the top row). */
    class Tris(val pos: FloatArray, val nrm: FloatArray, val st: FloatArray) {
        val count get() = pos.size / 9
        companion object { fun of(r: ScanResult) = r.previewArrays().let { Tris(it.first, it.second, it.third) } }
    }

    /** Per texel: how much of the texture is kept (1 = untouched, 0 = fully erased). Null when nothing is erased. */
    fun keepMap(tris: Tris, size: Int, strokes: List<EraseStroke>, lock: FloatArray? = null): FloatArray? {
        if (strokes.all { it.dabs.isEmpty() || it.strength <= 0f }) return null
        val keep = FloatArray(size * size) { 1f }
        val stroke = FloatArray(size * size)
        val touched = IntList(4096)
        for (s in strokes) {
            touched.clear()
            for (d in s.dabs) stamp(tris, size, d, s.radius, stroke, touched)
            for (i in 0 until touched.size) {
                val t = touched[i]
                if (stroke[t] > 0f) keep[t] *= 1f - s.strength * stroke[t]
                stroke[t] = 0f
            }
        }
        if (lock != null) for (i in keep.indices) keep[i] = locked(keep[i], lock[i])
        return keep
    }

    /** Adds one dab to [stroke] (the brush amount 0..1 per texel, max over the stroke); new texels go in [touched]. */
    fun stamp(tris: Tris, size: Int, d: EraseDab, radius: Float, stroke: FloatArray, touched: IntList) {
        val p = tris.pos; val n = tris.nrm; val st = tris.st
        val r2 = radius * radius
        val gutter = 1.5f    // texels: also cover the seam padding just outside each triangle
        for (f in 0 until tris.count) {
            val o = 9 * f
            // Quick reject: triangle bounding box against the brush sphere.
            var lo = Float.MAX_VALUE; var hi = -Float.MAX_VALUE
            var skip = false
            for (k in 0 until 3) {
                lo = min(p[o + k], min(p[o + 3 + k], p[o + 6 + k])); hi = max(p[o + k], max(p[o + 3 + k], p[o + 6 + k]))
                val c = when (k) { 0 -> d.x; 1 -> d.y; else -> d.z }
                if (c < lo - radius || c > hi + radius) { skip = true; break }
            }
            if (skip) continue
            // Only the side of the head the finger is on (not the far side of an ear or the back of the head).
            val fnx = n[o] + n[o + 3] + n[o + 6]; val fny = n[o + 1] + n[o + 4] + n[o + 7]; val fnz = n[o + 2] + n[o + 5] + n[o + 8]
            val fl = sqrt(fnx * fnx + fny * fny + fnz * fnz)
            if (fl < 1e-6f || (fnx * d.nx + fny * d.ny + fnz * d.nz) / fl < 0.2f) continue
            val so = 6 * f
            val ax = st[so] * size; val ay = st[so + 1] * size
            val bx = st[so + 2] * size; val by = st[so + 3] * size
            val cx = st[so + 4] * size; val cy = st[so + 5] * size
            val den = (by - cy) * (ax - cx) + (cx - bx) * (ay - cy)
            if (kotlin.math.abs(den) < 1e-9f) continue
            val x0 = max(0, (min(ax, min(bx, cx)) - gutter).toInt()); val x1 = min(size - 1, (max(ax, max(bx, cx)) + gutter).toInt())
            val y0 = max(0, (min(ay, min(by, cy)) - gutter).toInt()); val y1 = min(size - 1, (max(ay, max(by, cy)) + gutter).toInt())
            for (ty in y0..y1) for (tx in x0..x1) {
                val px = tx + 0.5f; val py = ty + 0.5f
                var w0 = ((by - cy) * (px - cx) + (cx - bx) * (py - cy)) / den
                var w1 = ((cy - ay) * (px - cx) + (ax - cx) * (py - cy)) / den
                var w2 = 1f - w0 - w1
                if (w0 < 0f || w1 < 0f || w2 < 0f) {
                    // Outside: only the padding ring, measured in texels to the nearest edge.
                    if (segDist(px, py, ax, ay, bx, by) > gutter && segDist(px, py, bx, by, cx, cy) > gutter &&
                        segDist(px, py, cx, cy, ax, ay) > gutter) continue
                    w0 = max(0f, w0); w1 = max(0f, w1); w2 = max(0f, w2)
                    val s = w0 + w1 + w2; w0 /= s; w1 /= s; w2 /= s
                }
                val x = w0 * p[o] + w1 * p[o + 3] + w2 * p[o + 6]
                val y = w0 * p[o + 1] + w1 * p[o + 4] + w2 * p[o + 7]
                val z = w0 * p[o + 2] + w1 * p[o + 5] + w2 * p[o + 8]
                val dx = x - d.x; val dy = y - d.y; val dz = z - d.z
                val q = (dx * dx + dy * dy + dz * dz) / r2
                if (q >= 1f) continue
                // Soft-edged round brush: full in the middle, fading out over the outer part.
                val a = if (q < 0.25f) 1f else { val u = (1f - q) / 0.75f; u * u * (3 - 2 * u) }
                val t = ty * size + tx
                if (a > stroke[t]) {
                    if (stroke[t] == 0f) touched.add(t)
                    stroke[t] = a
                }
            }
        }
    }

    private fun segDist(px: Float, py: Float, ax: Float, ay: Float, bx: Float, by: Float): Float {
        val vx = bx - ax; val vy = by - ay
        val l = vx * vx + vy * vy
        val t = if (l < 1e-12f) 0f else (((px - ax) * vx + (py - ay) * vy) / l).coerceIn(0f, 1f)
        val dx = px - ax - t * vx; val dy = py - ay - t * vy
        return sqrt(dx * dx + dy * dy)
    }

    /**
     * [texture] with the erased amount (1 - [keep]) blended back to [under] (the generic head), or, with no [under],
     * with its alpha multiplied by [keep] (see-through).
     */
    fun applyKeep(texture: IntArray, keep: FloatArray, under: IntArray? = null): IntArray {
        val out = texture.copyOf()
        for (i in out.indices) out[i] = blend(texture[i], under?.get(i), keep[i])
        return out
    }

    /** [keep] with the protected amount [lock] (0..1) put back. */
    fun locked(keep: Float, lock: Float) = keep + (1f - keep) * lock

    /** One texel: [c] kept by [k] (0..1), over [u] if given, else fading out. */
    fun blend(c: Int, u: Int?, k: Float): Int {
        if (k >= 1f) return c
        if (u == null) {
            val a = (((c ushr 24) and 255) * k + 0.5f).toInt().coerceIn(0, 255)
            return (a shl 24) or (c and 0xFFFFFF)
        }
        fun ch(sh: Int) = (((u shr sh) and 255) + (((c shr sh) and 255) - ((u shr sh) and 255)) * k + 0.5f).toInt().coerceIn(0, 255)
        return (0xFF shl 24) or (ch(16) shl 16) or (ch(8) shl 8) or ch(0)
    }

    /** A copy of [r] with the strokes erased: the generic head shows through, or (without one) it turns see-through. */
    fun apply(r: ScanResult, strokes: List<EraseStroke>): ScanResult {
        val keep = keepMap(Tris.of(r), r.textureSize, strokes, r.eraseLock) ?: return r
        val under = r.skinUnder
        return r.withTexture(applyKeep(r.texture, keep, under), translucent = r.translucent || under == null)
    }

    /**
     * The nearest triangle hit by the ray from (ox,oy,oz) along (dx,dy,dz), in mesh space. Returns the hit point and
     * the (interpolated, outward) normal there, or null if the ray misses the head.
     */
    fun pick(tris: Tris, ox: Float, oy: Float, oz: Float, dx: Float, dy: Float, dz: Float): EraseDab? {
        val p = tris.pos
        var best = Float.MAX_VALUE; var bf = -1; var bu = 0f; var bv = 0f
        for (f in 0 until tris.count) {
            val o = 9 * f
            val e1x = p[o + 3] - p[o]; val e1y = p[o + 4] - p[o + 1]; val e1z = p[o + 5] - p[o + 2]
            val e2x = p[o + 6] - p[o]; val e2y = p[o + 7] - p[o + 1]; val e2z = p[o + 8] - p[o + 2]
            val hx = dy * e2z - dz * e2y; val hy = dz * e2x - dx * e2z; val hz = dx * e2y - dy * e2x
            val a = e1x * hx + e1y * hy + e1z * hz
            if (kotlin.math.abs(a) < 1e-12f) continue
            val inv = 1f / a
            val sx = ox - p[o]; val sy = oy - p[o + 1]; val sz = oz - p[o + 2]
            val u = inv * (sx * hx + sy * hy + sz * hz)
            if (u < 0f || u > 1f) continue
            val qx = sy * e1z - sz * e1y; val qy = sz * e1x - sx * e1z; val qz = sx * e1y - sy * e1x
            val v = inv * (dx * qx + dy * qy + dz * qz)
            if (v < 0f || u + v > 1f) continue
            val t = inv * (e2x * qx + e2y * qy + e2z * qz)
            if (t > 1e-6f && t < best) { best = t; bf = f; bu = u; bv = v }
        }
        if (bf < 0) return null
        val o = 9 * bf
        val w0 = 1f - bu - bv
        val n = tris.nrm
        var nx = w0 * n[o] + bu * n[o + 3] + bv * n[o + 6]
        var ny = w0 * n[o + 1] + bu * n[o + 4] + bv * n[o + 7]
        var nz = w0 * n[o + 2] + bu * n[o + 5] + bv * n[o + 8]
        val l = sqrt(nx * nx + ny * ny + nz * nz).coerceAtLeast(1e-6f)
        nx /= l; ny /= l; nz /= l
        return EraseDab(ox + dx * best, oy + dy * best, oz + dz * best, nx, ny, nz)
    }
}
