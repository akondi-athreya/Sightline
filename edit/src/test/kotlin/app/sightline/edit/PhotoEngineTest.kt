package app.sightline.edit

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.sin

class PhotoEngineTest {

    private class Picture(override val width: Int, override val height: Int, val pixels: IntArray) : PixelRows {
        override fun read(top: Int, count: Int, into: IntArray) = pixels.copyInto(into, 0, top * width, (top + count) * width).let { }
        override fun write(top: Int, count: Int, from: IntArray) = from.copyInto(pixels, top * width, 0, count * width).let { }
    }

    private fun scene(width: Int, height: Int) = Picture(width, height, IntArray(width * height) {
        val x = (it % width + 0.5f) / width
        val y = (it / width + 0.5f) / height
        fun level(v: Float) = (v.coerceIn(0f, 1f) * 255).toInt()
        (255 shl 24) or (level(0.5f + 0.5f * sin(5 * x)) shl 16) or (level(y) shl 8) or level(0.5f + 0.4f * sin(7 * y + 3 * x))
    })

    private fun edited(edit: PhotoEdit, width: Int = 120, height: Int = 160) = scene(width, height).also { PhotoEngine.apply(edit, it) }

    private fun mean(p: Picture, shift: Int) = p.pixels.map { it shr shift and 255 }.average()

    @Test
    fun `no edit changes no pixel`() {
        assertArrayEquals(scene(120, 160).pixels, edited(PhotoEdit()).pixels)
    }

    @Test
    fun `every knob does something both ways`() {
        for (knob in Knob.entries) for (value in listOf(0.6f, -0.6f)) {
            if (value < 0 && !knob.signed) continue
            val moved = edited(PhotoEdit().with(knob, value)).pixels.zip(scene(120, 160).pixels).count { it.first != it.second }
            assertTrue("$knob at $value moved $moved pixels", moved > 120 * 160 / 50)
        }
    }

    @Test
    fun `knobs go the way their name says`() {
        val plain = scene(120, 160)
        assertTrue(mean(edited(PhotoEdit().with(Knob.BRIGHTNESS, 0.5f)), 8) > mean(plain, 8) + 10)
        assertTrue(mean(edited(PhotoEdit().with(Knob.BRIGHTNESS, -0.5f)), 8) < mean(plain, 8) - 10)
        val warm = edited(PhotoEdit().with(Knob.WARMTH, 0.5f))
        assertTrue(mean(warm, 16) > mean(plain, 16) && mean(warm, 0) < mean(plain, 0))
        for (pixel in edited(PhotoEdit().with(Knob.COLOUR, -1f)).pixels) {
            assertTrue(abs((pixel shr 16 and 255) - (pixel and 255)) <= 1)
        }
    }

    @Test
    fun `light never turns around and black and white hold`() {
        for (knob in listOf(Knob.BRIGHTNESS, Knob.CONTRAST, Knob.HIGHLIGHTS, Knob.SHADOWS, Knob.FADE)) {
            for (step in -4..4) for (other in listOf(0f, 0.7f, -0.7f)) {
                val edit = PhotoEdit().with(knob, step / 4f).with(Knob.CONTRAST, if (knob == Knob.CONTRAST) step / 4f else other)
                var last = -1f
                for (i in 0..255) {
                    val v = PhotoEngine.tone(edit, i / 255f, 1f)
                    assertTrue("$edit at $i: $v after $last", v >= last - 1e-4f)
                    last = v
                }
            }
        }
        val brighter = PhotoEdit().with(Knob.BRIGHTNESS, 1f)
        assertEquals(0f, PhotoEngine.tone(brighter, 0f, 1.2f), 1e-4f)
        assertEquals(1f, PhotoEngine.tone(brighter, 1f, 1.2f), 1e-4f)
    }

    @Test
    fun `the small picture on screen looks like the saved photo`() {
        for (look in Look.entries) {
            val edit = PhotoEdit(look).with(Knob.GRAIN, -1f)
            val small = edited(edit, 150, 200)
            val big = edited(edit, 900, 1200)
            var worst = 0
            for (y in 5 until 200 step 10) for (x in 5 until 150 step 10) for (shift in listOf(0, 8, 16)) {
                val a = small.pixels[y * 150 + x] shr shift and 255
                val b = big.pixels[(y * 6 + 3) * 900 + x * 6 + 3] shr shift and 255
                worst = maxOf(worst, abs(a - b))
            }
            assertTrue("$look differs by $worst", worst <= 6)
        }
    }

    @Test
    fun `an edit survives being written down`() {
        val edit = PhotoEdit(Look.FILM).with(Knob.WARMTH, -0.25f).with(Knob.GRAIN, 0.5f)
        assertEquals(edit, PhotoEdit.fromText(edit.toText()))
        assertEquals(PhotoEdit(), PhotoEdit.fromText(""))
        assertEquals(PhotoEdit(Look.BOLD), PhotoEdit.fromText("look=bold future=9 warmth=abc"))
    }

    @Test
    fun `a full size photo is quick`() {
        val photo = scene(3000, 4000)
        val start = System.nanoTime()
        PhotoEngine.apply(PhotoEdit(Look.FILM), photo)
        println("12 megapixels in ${(System.nanoTime() - start) / 1_000_000} ms")
    }
}
