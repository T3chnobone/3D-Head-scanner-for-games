package com.headscan.core

import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Guided-photo mode: several still photos of one face (front, each side, chin up, head down), each with the face
 * mesh found in it (468 points in pixels plus relative depth). The front photo sets the face shape and the face
 * frame, as in Image mode ([PhotoFace]); every other photo is placed by fitting its face points to the front ones
 * (rotation, size and position), which gives the camera that took it. All the photos then texture the head together.
 */
object MultiPhotoFace {
    /** The face mesh found in one photo: pixel x, y (down), relative depth (same scale as x), of a photo [width] x [height]. */
    class View(val px: FloatArray, val py: FloatArray, val pz: FloatArray, val width: Int, val height: Int, val colorRef: String)

    class Result(val vertices: FloatArray, val triangles: IntArray, val keyframes: List<Keyframe>,
                 /** Per view (same order as given; null = couldn't be placed): head turn (yaw, + = to the person's left) and tilt (pitch, + = chin up), degrees. */
                 val angles: List<FloatArray?>)

    private const val NOSE = 1

    /** [views][0] must be the front photo. Views that can't be placed are left out. */
    fun build(views: List<View>, triangles: IntArray): Result {
        require(views.isNotEmpty())
        val front = views[0]
        val pf = PhotoFace.build(front.px, front.py, front.pz, triangles, front.width, front.height, front.colorRef)
        val frames = ArrayList<Keyframe>(); frames.add(pf.keyframe)
        val angles = ArrayList<FloatArray?>(); angles.add(floatArrayOf(0f, 0f))
        // Which way ML Kit's depth grows, from the front photo (the nose tip is nearest the camera).
        val k = depthSign(front)
        for (i in 1 until views.size) {
            val pose = place(views[i], pf.vertices, k)
            if (pose == null) { angles.add(null); continue }
            frames.add(pose.first); angles.add(pose.second)
        }
        return Result(pf.vertices, pf.triangles, frames, angles)
    }

    private fun depthSign(v: View): Float {
        var mean = 0f; for (z in v.pz) mean += z; mean /= v.pz.size
        return if (v.pz[NOSE] < mean) 1f else -1f
    }

    /** The head's turn and tilt in a photo relative to the front face points [ref] (face frame), degrees; null if it can't be fitted. */
    fun angles(v: View, ref: FloatArray, k: Float): FloatArray? = place(v, ref, k)?.second

    /** Camera for [v]: fits its points to [ref] (face frame) with a similarity transform. */
    private fun place(v: View, ref: FloatArray, k: Float): Pair<Keyframe, FloatArray>? {
        val n = minOf(v.px.size, ref.size / 3)
        val cx = v.width / 2f; val cy = v.height / 2f
        val f = 1.1f * max(v.width, v.height)
        var mean = 0f; for (i in 0 until n) mean += v.pz[i]; mean /= n
        // Camera-like coordinates in pixels: x right, y up, z toward the camera.
        val p = FloatArray(n * 3)
        for (i in 0 until n) { p[3 * i] = v.px[i] - cx; p[3 * i + 1] = -(v.py[i] - cy); p[3 * i + 2] = -k * (v.pz[i] - mean) }
        val fit = similarity(ref, p, n) ?: return null
        val (s, r, t) = fit
        if (s <= 1e-6f) return null
        // Face -> camera (OpenGL camera: x right, y up, looking down -z). Pixels per metre s at the face, so the
        // face is f / s metres away.
        val d = f / s
        val faceToCam = floatArrayOf(
            r[0], r[3], r[6], 0f,
            r[1], r[4], r[7], 0f,
            r[2], r[5], r[8], 0f,
            t[0] / s, t[1] / s, -d + t[2] / s, 1f,
        )
        val camToFace = invertRigid(faceToCam)
        val intr = Intrinsics(f, f, cx, cy, v.width, v.height)
        val kf = Keyframe(camToFace, faceToCam, ShortArray(1), 1, 1, intr.scaledTo(1, 1), intr, v.colorRef, priority = 1.1f)
        // The face's outward direction (+Z of the face frame) in the camera: column 2 of R.
        val zx = r[2]; val zy = r[5]; val zz = r[8]
        val yaw = Math.toDegrees(atan2(zx.toDouble(), zz.toDouble())).toFloat()
        val pitch = Math.toDegrees(asin(zy.coerceIn(-1f, 1f).toDouble())).toFloat()
        return kf to floatArrayOf(yaw, pitch)
    }

    /**
     * Least-squares similarity b ≈ s·R·a + t over [n] points (Horn's quaternion method). R is row-major 3x3.
     */
    fun similarity(a: FloatArray, b: FloatArray, n: Int): Triple<Float, FloatArray, FloatArray>? {
        if (n < 3) return null
        val ca = DoubleArray(3); val cb = DoubleArray(3)
        for (i in 0 until n) for (j in 0 until 3) { ca[j] += a[3 * i + j].toDouble(); cb[j] += b[3 * i + j].toDouble() }
        for (j in 0 until 3) { ca[j] /= n; cb[j] /= n }
        val m = Array(3) { DoubleArray(3) }
        var sa = 0.0; var sb = 0.0
        for (i in 0 until n) {
            val ax = a[3 * i] - ca[0]; val ay = a[3 * i + 1] - ca[1]; val az = a[3 * i + 2] - ca[2]
            val bx = b[3 * i] - cb[0]; val by = b[3 * i + 1] - cb[1]; val bz = b[3 * i + 2] - cb[2]
            val av = doubleArrayOf(ax, ay, az); val bv = doubleArrayOf(bx, by, bz)
            for (r in 0 until 3) for (c in 0 until 3) m[r][c] += av[r] * bv[c]
            sa += ax * ax + ay * ay + az * az; sb += bx * bx + by * by + bz * bz
        }
        if (sa < 1e-18) return null
        val (sxx, sxy, sxz) = Triple(m[0][0], m[0][1], m[0][2])
        val (syx, syy, syz) = Triple(m[1][0], m[1][1], m[1][2])
        val (szx, szy, szz) = Triple(m[2][0], m[2][1], m[2][2])
        val nm = arrayOf(
            doubleArrayOf(sxx + syy + szz, syz - szy, szx - sxz, sxy - syx),
            doubleArrayOf(syz - szy, sxx - syy - szz, sxy + syx, szx + sxz),
            doubleArrayOf(szx - sxz, sxy + syx, -sxx + syy - szz, syz + szy),
            doubleArrayOf(sxy - syx, szx + sxz, syz + szy, -sxx - syy + szz),
        )
        val q = largestEigenvector(nm)
        val (w, x, y, z) = listOf(q[0], q[1], q[2], q[3])
        val r = doubleArrayOf(
            w * w + x * x - y * y - z * z, 2 * (x * y - w * z), 2 * (x * z + w * y),
            2 * (x * y + w * z), w * w - x * x + y * y - z * z, 2 * (y * z - w * x),
            2 * (x * z - w * y), 2 * (y * z + w * x), w * w - x * x - y * y + z * z,
        )
        // Scale: sum over points of b · (R a) / |a|².
        var dot = 0.0
        for (i in 0 until n) {
            val ax = a[3 * i] - ca[0]; val ay = a[3 * i + 1] - ca[1]; val az = a[3 * i + 2] - ca[2]
            val rx = r[0] * ax + r[1] * ay + r[2] * az; val ry = r[3] * ax + r[4] * ay + r[5] * az; val rz = r[6] * ax + r[7] * ay + r[8] * az
            dot += (b[3 * i] - cb[0]) * rx + (b[3 * i + 1] - cb[1]) * ry + (b[3 * i + 2] - cb[2]) * rz
        }
        val s = dot / sa
        val t = FloatArray(3) { j -> (cb[j] - s * (r[3 * j] * ca[0] + r[3 * j + 1] * ca[1] + r[3 * j + 2] * ca[2])).toFloat() }
        return Triple(s.toFloat(), FloatArray(9) { r[it].toFloat() }, t)
    }

    /** Eigenvector of the largest eigenvalue of a symmetric 4x4 matrix (Jacobi rotations). */
    private fun largestEigenvector(a0: Array<DoubleArray>): DoubleArray {
        val a = Array(4) { a0[it].copyOf() }
        val v = Array(4) { i -> DoubleArray(4) { j -> if (i == j) 1.0 else 0.0 } }
        repeat(50) {
            var off = 0.0
            for (p in 0 until 4) for (q in p + 1 until 4) off += a[p][q] * a[p][q]
            if (off < 1e-20) return@repeat
            for (p in 0 until 4) for (q in p + 1 until 4) {
                if (abs(a[p][q]) < 1e-30) continue
                val theta = (a[q][q] - a[p][p]) / (2 * a[p][q])
                val t = (if (theta >= 0) 1.0 else -1.0) / (abs(theta) + sqrt(theta * theta + 1))
                val c = 1 / sqrt(t * t + 1); val s = t * c
                for (k in 0 until 4) {
                    val akp = a[k][p]; val akq = a[k][q]
                    a[k][p] = c * akp - s * akq; a[k][q] = s * akp + c * akq
                }
                for (k in 0 until 4) {
                    val apk = a[p][k]; val aqk = a[q][k]
                    a[p][k] = c * apk - s * aqk; a[q][k] = s * apk + c * aqk
                }
                for (k in 0 until 4) {
                    val vkp = v[k][p]; val vkq = v[k][q]
                    v[k][p] = c * vkp - s * vkq; v[k][q] = s * vkp + c * vkq
                }
            }
        }
        var best = 0
        for (i in 1 until 4) if (a[i][i] > a[best][best]) best = i
        return DoubleArray(4) { v[it][best] }
    }

    private fun invertRigid(m: FloatArray): FloatArray {
        val r = FloatArray(16)
        for (i in 0 until 3) for (j in 0 until 3) r[j * 4 + i] = m[i * 4 + j]
        for (i in 0 until 3) r[12 + i] = -(r[i] * m[12] + r[4 + i] * m[13] + r[8 + i] * m[14])
        r[15] = 1f
        return r
    }
}
