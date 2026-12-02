package com.headscan.core

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class TextureEraserTest {
    private fun alpha(c: Int) = (c ushr 24) and 255

    @Test
    fun eraseBrush() {
        val r = SyntheticScanTest().selfie(1500, outName = "erase_base")
        val tris = TextureEraser.Tris.of(r)
        var minY = 1f; var maxY = -1f
        for (i in 0 until tris.pos.size / 3) { minY = minOf(minY, tris.pos[3 * i + 1]); maxY = maxOf(maxY, tris.pos[3 * i + 1]) }
        // A finger on the cheek, seen from the front, and one stroke across the forehead.
        val y = maxY - 0.13f
        val cheek = assertNotNull(TextureEraser.pick(tris, 0.04f, y - 0.03f, 1f, 0f, 0f, -1f))
        assertTrue(cheek.nz > 0.2f, "front of the head faces the camera: ${cheek.nz}")
        val strokeA = EraseStroke(0.015f, 1f).apply { dabs.add(cheek) }
        val strokeB = EraseStroke(0.012f, 0.5f)
        for (k in -4..4) TextureEraser.pick(tris, k * 0.01f, y + 0.05f, 1f, 0f, 0f, -1f)?.let { strokeB.dabs.add(it) }
        // The same forehead stroke again at half strength: a quarter is left.
        val strokeC = EraseStroke(0.012f, 0.5f).apply { dabs.addAll(strokeB.dabs) }
        val out = TextureEraser.apply(r, listOf(strokeA, strokeB, strokeC))
        val under = assertNotNull(r.skinUnder, "selfie heads carry the generic head under the face")
        assertTrue(!out.translucent, "erasing shows the generic skin, not holes")
        val size = r.textureSize
        val keepA = TextureEraser.keepMap(tris, size, listOf(strokeA))!!
        val keepBC = TextureEraser.keepMap(tris, size, listOf(strokeB, strokeC))!!
        val gone = keepA.count { it < 0.01f }
        val bc = keepBC.count { it in 0.2f..0.3f }
        println("cheek texels fully erased: $gone, forehead texels at 25%: $bc")
        assertTrue(gone > 100, "the brush should clear the middle of the dab")
        assertTrue(bc > 100, "two half-strength strokes leave a quarter")
        // Nothing on the back of the head.
        val back = assertNotNull(TextureEraser.pick(tris, 0.04f, y - 0.03f, -1f, 0f, 0f, 1f))
        val probe = IntList(); val m = FloatArray(size * size)
        TextureEraser.stamp(tris, size, EraseDab(back.x, back.y, back.z, back.nx, back.ny, back.nz), 0.003f, m, probe)
        assertTrue(probe.size > 0)
        for (i in 0 until probe.size) assertEquals(r.texture[probe[i]], out.texture[probe[i]], "back of the head untouched")
        // Fully erased texels are the generic skin; everything stays solid; untouched texels keep their colour.
        val keepAll = TextureEraser.keepMap(tris, size, listOf(strokeA, strokeB, strokeC))!!
        for (i in out.texture.indices) {
            assertEquals(255, alpha(out.texture[i]))
            if (keepAll[i] >= 1f) assertEquals(r.texture[i], out.texture[i])
            if (keepAll[i] <= 0f) assertEquals(under[i], out.texture[i])
        }
        val changed = out.texture.indices.count { out.texture[it] != r.texture[it] }
        assertTrue(changed in 100..size * size / 10, "changed $changed")
        // The generic head is plain skin where the face photo was: no eyes or brows (much less contrast).
        fun lumaSpread(tex: IntArray): Float {
            val l = keepA.indices.filter { keepA[it] < 0.01f }.map { 0.299f * ((tex[it] shr 16) and 255) + 0.587f * ((tex[it] shr 8) and 255) + 0.114f * (tex[it] and 255) }.sorted()
            return l[l.size * 95 / 100] - l[l.size * 5 / 100]
        }
        println("cheek spread: photo ${lumaSpread(r.texture)}, generic ${lumaSpread(under)}")
        // A big stroke over the side of the head and the nose: the ears and the nostrils are left as they were.
        val lock = assertNotNull(r.eraseLock)
        val big = EraseStroke(0.06f, 1f)
        for (dir in listOf(1f, -1f)) TextureEraser.pick(tris, dir, y, 0.0f, -dir, 0f, 0f)?.let { big.dabs.add(it) }
        TextureEraser.pick(tris, 0f, y - 0.04f, 1f, 0f, 0f, -1f)?.let { big.dabs.add(it) }
        val wiped = TextureEraser.apply(r, listOf(big))
        val locked = lock.indices.filter { lock[it] >= 0.999f }
        println("locked texels: ${locked.size}, changed by the big stroke: ${wiped.texture.indices.count { wiped.texture[it] != r.texture[it] }}")
        assertTrue(locked.size > 500)
        for (i in locked) assertEquals(r.texture[i], wiped.texture[i], "ears and nostrils are not erased")
        // Heads without a generic layer (rear scans) turn see-through instead.
        val seeThrough = TextureEraser.applyKeep(r.texture, keepA)
        assertTrue(keepA.indices.any { keepA[it] < 0.01f && alpha(seeThrough[it]) < 5 })
        val clear = r.withTexture(seeThrough, translucent = true)

        // Exports turn transparency on.
        assertTrue(clear.mtlText("t.png").contains("map_d t.png"))
        assertTrue(!r.mtlText("t.png").contains("map_d"))
        val glb = GameExport.glb(clear, ByteArray(8), "head")
        val jl0 = ByteBuffer.wrap(GameExport.glb(out, ByteArray(8), "head")).order(ByteOrder.LITTLE_ENDIAN).getInt(12)
        assertTrue(!String(GameExport.glb(out, ByteArray(8), "head"), 20, jl0).contains("alphaMode"))
        val jl = ByteBuffer.wrap(glb).order(ByteOrder.LITTLE_ENDIAN).getInt(12)
        assertTrue(String(glb, 20, jl).contains("\"alphaMode\":\"BLEND\""))
        assertTrue(GameExport.vmt("head", true).contains("\$translucent"))
        var mipBytes = 0; var s = size; while (s >= 1) { mipBytes += s * s * 4; s /= 2 }
        val vtf = GameExport.vtf(clear.texture, size, alpha = true)
        assertEquals(80 + mipBytes, vtf.size)
        assertEquals(12, ByteBuffer.wrap(vtf).order(ByteOrder.LITTLE_ENDIAN).getInt(52))
        assertEquals(18 + size * size * 4, GameExport.tga(clear.texture, size, alpha = true).size)

        // For a look: the texture with erased parts over a checkerboard, next to the head files.
        val dir = File("build/erase_after").apply { mkdirs() }
        File("build/erase_base/head.obj").copyTo(File(dir, "head.obj"), overwrite = true)
        File(dir, "head_texture.ppm").outputStream().buffered().use { o ->
            o.write("P6\n$size $size\n255\n".toByteArray())
            for (yy in 0 until size) for (xx in 0 until size) {
                val c = out.texture[yy * size + xx]
                val a = alpha(c) / 255f
                val chk = if (((xx / 16) + (yy / 16)) % 2 == 0) 235 else 160
                for (sh in intArrayOf(16, 8, 0)) o.write((((c shr sh) and 255) * a + chk * (1 - a)).toInt())
            }
        }
    }
}
