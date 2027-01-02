package app.sightline.coach.scene

import app.sightline.coach.detect.DetectRect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.sin

class SceneTrackerTest {
    private val box = DetectRect(0.3f, 0.3f, 0.7f, 0.7f)

    @Test
    fun `the box stays on its place while the phone moves`() {
        repeat(5) { seed ->
            val wall = Wall(seed)
            val tracker = SceneTracker()
            tracker.begin(wall.look(450f, 450f, 400f), 1f)
            var x = 450f
            var y = 450f
            repeat(60) { i ->
                x += 2.2f * sin(i * 0.09f)
                y += 1.4f
                val picture = wall.look(x, y, 400f)
                val shift = tracker.update(picture, 1f)
                assertNotNull("wall $seed frame $i", shift)
                val now = shift!!.map(box, 96, 128)
                assertEquals("wall $seed frame $i", 0.5f + (450f - x) / 400f, now.cx, 0.012f)
                assertEquals("wall $seed frame $i", 0.5f + (450f - y) / (400f * 4 / 3), now.cy, 0.012f)
            }
        }
    }

    @Test
    fun `the box grows with the lens`() {
        val wall = Wall(7)
        val tracker = SceneTracker()
        tracker.begin(wall.look(450f, 450f, 400f), 1f)
        var zoom = 1f
        var shift: SceneShift? = null
        repeat(20) {
            zoom = minOf(1.5f, zoom + 0.05f)
            shift = tracker.update(wall.look(450f, 450f, 400f / zoom), zoom)
        }
        assertEquals(1.5f, shift!!.scale, 0.03f)
        assertEquals(0.5f, shift!!.map(box, 96, 128).cx, 0.01f)
    }

    @Test
    fun `a shift and its opposite cancel out`() {
        val shift = SceneShift(1.2f, 0.1f, 14f, -9f)
        val back = shift.inverse().map(shift.map(box, 96, 128), 96, 128)
        assertEquals(box.left, back.left, 1e-4f)
        assertEquals(box.bottom, back.bottom, 1e-4f)
        val none = shift.then(shift.inverse())
        assertTrue(kotlin.math.abs(none.tx) < 1e-3f && kotlin.math.abs(none.a - 1f) < 1e-4f)
    }

    @Test
    fun `camera buffers of every turn become the same upright picture`() {
        // Upright: 30 wide, 40 high, bright block in the top right corner.
        val upright = ByteArray(30 * 40) { if (it % 30 >= 20 && it / 30 < 10) -1 else 10 }
        for (degrees in listOf(0, 90, 180, 270)) {
            val turned = degrees % 180 == 90
            val w = if (turned) 40 else 30
            val h = if (turned) 30 else 40
            val buffer = ByteArray(w * h)
            for (y in 0 until 40) for (x in 0 until 30) {
                // Turning the buffer clockwise by `degrees` must give the upright picture.
                val at = when (degrees) {
                    0 -> y * w + x
                    90 -> (h - 1 - x) * w + y
                    180 -> (h - 1 - y) * w + (w - 1 - x)
                    else -> x * w + (w - 1 - y)
                }
                buffer[at] = upright[y * 30 + x]
            }
            val image = GrayImage.fromLuma(buffer, w, h, degrees, longSide = 40)!!
            assertEquals(30, image.width)
            assertEquals(40, image.height)
            assertEquals("$degrees", 255f, image.pixels[2 * 30 + 27], 0f)
            assertEquals("$degrees", 10f, image.pixels[2 * 30 + 2], 0f)
            assertEquals("$degrees", 10f, image.pixels[37 * 30 + 27], 0f)
        }
    }
}
