package app.sightline.coach

import app.sightline.coach.detect.DetectRect
import app.sightline.coach.detect.PersonMask
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.FloatBuffer

/** From "the model saw a person here" to "the box is drawn here", on both cameras. */
class ViewMappingTest {

    @Test
    fun `a person in twenty places lands in the right place on screen`() {
        val mask = 256
        for (mirrored in listOf(false, true)) for (column in 0 until 4) for (row in 0 until 5) {
            val left = 20 + column * 50
            val top = 10 + row * 42
            val pixels = FloatArray(mask * mask)
            for (y in top until top + 60) for (x in left until left + 40) pixels[y * mask + x] = 0.9f
            // Stray pixels in a far corner, as the real model makes them.
            pixels[mask * mask - 1] = 0.9f
            pixels[0] = 0.9f

            val person = PersonMask.box(FloatBuffer.wrap(pixels), mask, mask)!!
            // A 3:4 picture on a tall screen, 1080 x 2050: the height fits, the sides are cut.
            val mapping = ViewMapping(3f / 4f, 1080f / 2050f, mirrored)
            val drawn = mapping.toView(person)

            val pictureWidth = 2050f * 3f / 4f
            val pictureLeft = (1080f - pictureWidth) / 2f
            val x = pictureLeft + pictureWidth * left / mask
            val wantedLeft = if (mirrored) 1080f - x - pictureWidth * 40 / mask else x
            assertEquals("m=$mirrored $column,$row", wantedLeft, drawn.left * 1080f, 1f)
            assertEquals("m=$mirrored $column,$row", 2050f * top / mask, drawn.top * 2050f, 1f)
            assertEquals(pictureWidth * 40 / mask, drawn.width * 1080f, 1f)
            assertEquals(2050f * 60 / mask, drawn.height * 2050f, 1f)

            val back = mapping.toPicture(drawn)
            assertEquals(person.left, back.left, 1e-4f)
            assertEquals(person.bottom, back.bottom, 1e-4f)
        }
    }

    @Test
    fun `the visible part is what the screen shows`() {
        val tall = ViewMapping(3f / 4f, 0.5f).visible
        assertEquals(2f / 3f, tall.width, 1e-4f)
        assertEquals(1f, tall.height, 1e-4f)
        val wide = ViewMapping(3f / 4f, 1f).visible
        assertEquals(1f, wide.width, 1e-4f)
        assertEquals(0.75f, wide.height, 1e-4f)
    }

    @Test
    fun `two people give one box and noise gives none`() {
        val pixels = FloatArray(100 * 100)
        fun fill(l: Int, t: Int, r: Int, b: Int) { for (y in t until b) for (x in l until r) pixels[y * 100 + x] = 1f }
        fill(10, 20, 30, 80)
        fill(60, 30, 80, 80)
        // A one pixel whisker out of the first person.
        fill(0, 50, 10, 51)
        val both = PersonMask.box(FloatBuffer.wrap(pixels), 100, 100)!!
        assertEquals(DetectRect(0.10f, 0.20f, 0.80f, 0.80f), both)

        val noise = FloatArray(100 * 100) { if (it % 997 == 0) 1f else 0.1f }
        assertNull(PersonMask.box(FloatBuffer.wrap(noise), 100, 100))
        assertTrue(PersonMask.box(FloatBuffer.wrap(FloatArray(4) { Float.NaN }), 2, 2) == null)
    }
}
