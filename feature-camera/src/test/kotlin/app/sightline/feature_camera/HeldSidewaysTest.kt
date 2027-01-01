package app.sightline.feature_camera

import app.sightline.coach.detect.DetectRect
import app.sightline.coach.loop.Cue
import app.sightline.coach.scene.GrayImage
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class HeldSidewaysTest {

    @Test
    fun `the hold follows the phone and doesn't flicker halfway`() {
        assertEquals(1, PhoneHold.next(0, 90))
        assertEquals(3, PhoneHold.next(0, 270))
        assertEquals(0, PhoneHold.next(0, 350))
        assertEquals("halfway keeps the old way", 0, PhoneHold.next(0, 50))
        assertEquals("halfway keeps the old way", 1, PhoneHold.next(1, 40))
        assertEquals("flat says nothing", 1, PhoneHold.next(1, -1))
        assertEquals(0, PhoneHold.next(1, 10))
        assertEquals(0, PhoneHold.next(3, 359))
    }

    @Test
    fun `directions are named by the person holding it`() {
        // The phone's left side is up: what is left on the screen is up in the world.
        assertEquals(Cue.UP, Cue.LEFT.heldAt(1))
        assertEquals(Cue.DOWN, Cue.LEFT.heldAt(3))
        assertEquals(Cue.RIGHT, Cue.LEFT.heldAt(2))
        assertEquals(Cue.HOLD, Cue.HOLD.heldAt(1))
    }

    @Test
    fun `grey, colour and boxes turn the same way`() {
        val side = 8
        val at = 2 * side + 1
        val spot = DetectRect(1f / side, 2f / side, 2f / side, 3f / side)
        val gray = GrayImage(side, side, FloatArray(side * side) { if (it == at) 255f else 0f })
        val colour = IntArray(side * side) { if (it == at) 255 else 0 }
        for (turns in 0..3) {
            val moved = spot.rotatedQuarterTurns(turns)
            val expected = IntArray(side * side)
            expected[(moved.top * side + 0.5f).toInt() * side + (moved.left * side + 0.5f).toInt()] = 255
            assertArrayEquals("colour $turns", expected, LoopDriver.turnedSquare(colour, side, turns))
            assertArrayEquals("grey $turns", expected, gray.turned(turns).pixels.map { it.toInt() }.toIntArray())
        }
        val wide = GrayImage(3, 2, floatArrayOf(1f, 2f, 3f, 4f, 5f, 6f)).turned(1)
        assertEquals(2 to 3, wide.width to wide.height)
        assertArrayEquals(floatArrayOf(4f, 1f, 5f, 2f, 6f, 3f), wide.pixels, 0f)
    }
}
