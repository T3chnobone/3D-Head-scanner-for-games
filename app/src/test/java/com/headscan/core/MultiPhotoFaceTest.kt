package com.headscan.core

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class MultiPhotoFaceTest {
    private fun canonical(): Pair<FloatArray, IntArray> {
        val text = javaClass.classLoader.getResourceAsStream("canonical_face_model.obj")!!.bufferedReader().readText()
        val v = ArrayList<Float>(); val f = ArrayList<Int>()
        for (line in text.lineSequence()) {
            val p = line.trim().split(Regex("\\s+"))
            if (p[0] == "v") for (k in 1..3) v.add(p[k].toFloat() * 0.01f)
            if (p[0] == "f") for (k in 1..3) f.add(p[k].substringBefore('/').toInt() - 1)
        }
        return v.toFloatArray() to f.toIntArray()
    }

    /** What a face mesh detector would report for the face turned by [yawDeg] (+ = to the person's left) and tilted [pitchDeg] (+ = chin up). */
    private fun view(w: FloatArray, yawDeg: Float, pitchDeg: Float, name: String): MultiPhotoFace.View {
        val W = 1200; val H = 1600; val f = 1.1f * H; val dist = 0.4f
        val n = w.size / 3
        val px = FloatArray(n); val py = FloatArray(n); val pz = FloatArray(n)
        val ya = Math.toRadians(yawDeg.toDouble()).toFloat(); val pa = Math.toRadians(pitchDeg.toDouble()).toFloat()
        for (i in 0 until n) {
            var x = w[3 * i]; var y = w[3 * i + 1]; var z = w[3 * i + 2]
            // pitch: rotate about X so +Z goes up for chin up
            val y1 = y * cos(pa) + z * sin(pa); val z1 = -y * sin(pa) + z * cos(pa)
            y = y1; z = z1
            // yaw: +Z goes toward camera +X
            val x2 = x * cos(ya) + z * sin(ya); val z2 = -x * sin(ya) + z * cos(ya)
            x = x2; z = z2
            val depth = dist - z
            px[i] = W / 2f + f * x / depth; py[i] = H / 2f - f * y / depth; pz[i] = -z * f / dist
        }
        return MultiPhotoFace.View(px, py, pz, W, H, name)
    }

    @Test
    fun placesTurnedAndTiltedPhotos() {
        val (w, t) = canonical()
        val poses = listOf(0f to 0f, 35f to 0f, -35f to 0f, 0f to 28f, 0f to -28f)
        val r = MultiPhotoFace.build(poses.mapIndexed { i, (y, p) -> view(w, y, p, "v$i") }, t)
        for ((i, pose) in poses.withIndex()) {
            val a = r.angles[i]
            assertNotNull(a)
            println("pose $pose -> yaw ${"%.1f".format(a[0])}, pitch ${"%.1f".format(a[1])}")
            assertTrue(abs(a[0] - pose.first) < 6f && abs(a[1] - pose.second) < 6f, "pose $pose recovered as ${a.toList()}")
        }
        assertTrue(r.keyframes.size == 5)
        // Each camera sees the face points where the detector found them (within a few pixels).
        for ((i, kf) in r.keyframes.withIndex()) {
            val v = view(w, poses[i].first, poses[i].second, "x")
            var err = 0f
            val m = kf.worldToCam; val ci = kf.colorIntrinsics
            for (j in 0 until 468) {
                val x = r.vertices[3 * j]; val y = r.vertices[3 * j + 1]; val z = r.vertices[3 * j + 2]
                val cx = m[0] * x + m[4] * y + m[8] * z + m[12]; val cy = m[1] * x + m[5] * y + m[9] * z + m[13]; val cz = m[2] * x + m[6] * y + m[10] * z + m[14]
                val u = ci.fx * cx / -cz + ci.cx; val vv = ci.cy - ci.fy * cy / -cz
                err += kotlin.math.hypot(u - v.px[j], vv - v.py[j])
            }
            err /= 468
            println("view $i mean reprojection error ${"%.1f".format(err)} px")
            assertTrue(err < 25f, "view $i lines up")
        }
    }

    @Test
    fun threePhotosBuildAHead() {
        // "3 guided photos": front, left and right only.
        val (w, t) = canonical()
        val poses = listOf(0f to 0f, 35f to 0f, -35f to 0f)
        val r = MultiPhotoFace.build(poses.mapIndexed { i, (y, p) -> view(w, y, p, "v$i") }, t)
        assertTrue(r.keyframes.size == 3, "all three photos placed")
        val skin = RgbImage(1200, 1600, IntArray(1200 * 1600) { 0xFFC89F86.toInt() })
        val head = HeadScanPipeline(ScanSettings(targetTriangles = 1500, hairStyle = HairStyle.NONE))
            .runSelfie(r.keyframes, r.vertices, r.triangles, { skin })
        println("3 photos: ${head.triangleCount} triangles, ${head.textureSize}px texture")
        assertTrue(head.triangleCount in 1000..2000)
        assertNotNull(head.skinUnder)
    }
}
