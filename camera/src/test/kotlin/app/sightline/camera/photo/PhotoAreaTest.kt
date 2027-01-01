package app.sightline.camera.photo

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PhotoAreaTest {

    /** Turns a stored picture upright pixel by pixel, straight from what the EXIF tag means. */
    private fun upright(stored: Array<IntArray>, turn: StoredTurn): Array<IntArray> {
        var picture = stored
        repeat(turn.turns) {
            val h = picture.size
            val w = picture[0].size
            picture = Array(w) { y -> IntArray(h) { x -> picture[h - 1 - x][y] } }
        }
        return if (turn.mirrored) Array(picture.size) { picture[it].reversedArray() } else picture
    }

    @Test
    fun `the kept part is the same pixels for all eight ways a phone can store a photo`() {
        val width = 13
        val height = 9
        val stored = Array(height) { y -> IntArray(width) { x -> y * 100 + x } }
        for (orientation in 1..8) {
            val turn = StoredTurn.ofExif(orientation)
            val whole = upright(stored, turn)
            val area = PixelRect(2, 3, 7, 8)
            val at = turn.toStored(area, width, height)
            val part = upright(Array(at.height) { y -> IntArray(at.width) { x -> stored[at.top + y][at.left + x] } }, turn)
            assertEquals("exif $orientation", area.width, part[0].size)
            assertEquals("exif $orientation", area.height, part.size)
            for (y in 0 until area.height) for (x in 0 until area.width) {
                assertEquals("exif $orientation at $x,$y", whole[area.top + y][area.left + x], part[y][x])
            }
        }
    }

    @Test
    fun `every shape comes out exact to one pixel`() {
        for ((w, h) in listOf(3 to 4, 4 to 5, 1 to 1, 9 to 16)) {
            val ratio = w.toFloat() / h
            for ((width, height) in listOf(3060 to 4080, 4080 to 3060, 2448 to 3264)) {
                val area = PhotoArea.middle(ratio, width, height).pixels(width, height)!!
                assertEquals("$w:$h of ${width}x$height", ratio * area.height, area.width.toFloat(), 1f)
                assertTrue(area.width == width || area.height == height)
                assertEquals(width, area.left + area.right, 1)
            }
        }
    }

    private fun assertEquals(wanted: Int, got: Int, within: Int) = assertTrue("$wanted vs $got", kotlin.math.abs(wanted - got) <= within)

    @Test
    fun `an area never leaves the photo`() {
        assertEquals(PixelRect(0, 0, 100, 50), PhotoArea(-0.01f, 0f, 1.2f, 1f).pixels(100, 50))
        assertEquals(PixelRect(60, 0, 100, 20), PhotoArea(0.7f, -0.2f, 1.1f, 0.2f).pixels(100, 50))
        assertNull(PhotoArea(0.5f, 0.5f, 0.5f, 0.9f).pixels(100, 50))
        assertNull(PhotoArea(Float.NaN, 0f, 1f, 1f).pixels(100, 50))
    }
}
