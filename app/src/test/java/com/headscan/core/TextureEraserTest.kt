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
        assertTrue(out.translucent)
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
        for (i in 0 until probe.size) assertEquals(255, alpha(out.texture[probe[i]]), "back of the head stays solid")
        // Whole head: only a small part erased; untouched texels keep their colour exactly.
        val erased = out.texture.indices.count { alpha(out.texture[it]) < 255 }
        assertTrue(erased in 100..size * size / 10, "erased $erased")
        for (i in out.texture.indices) assertEquals(r.texture[i] and 0xFFFFFF, out.texture[i] and 0xFFFFFF)

        // Exports turn transparency on.
        assertTrue(out.mtlText("t.png").contains("map_d t.png"))
        assertTrue(!r.mtlText("t.png").contains("map_d"))
        val glb = GameExport.glb(out, ByteArray(8), "head")
        val jl = ByteBuffer.wrap(glb).order(ByteOrder.LITTLE_ENDIAN).getInt(12)
        assertTrue(String(glb, 20, jl).contains("\"alphaMode\":\"BLEND\""))
        assertTrue(GameExport.vmt("head", true).contains("\$translucent"))
        var mipBytes = 0; var s = size; while (s >= 1) { mipBytes += s * s * 4; s /= 2 }
        val vtf = GameExport.vtf(out.texture, size, alpha = true)
        assertEquals(80 + mipBytes, vtf.size)
        assertEquals(12, ByteBuffer.wrap(vtf).order(ByteOrder.LITTLE_ENDIAN).getInt(52))
        assertEquals(18 + size * size * 4, GameExport.tga(out.texture, size, alpha = true).size)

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
