package app.sightline.feature_camera

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNull
import org.junit.Test

class TouchTest {
    private val box = Rect(200f, 300f, 500f, 700f)

    @Test
    fun `a pulled corner keeps the opposite corner and the shape`() {
        for (corner in Corner.entries) {
            val from = corner.of(box)
            val out = from + Offset(if (corner.right) 60f else -60f, if (corner.bottom) 10f else -10f)
            val pulled = corner.pulled(box, out, 100f, 900f)
            val opposite = Corner.entries.first { it.right != corner.right && it.bottom != corner.bottom }
            assertEquals(opposite.of(box), opposite.of(pulled))
            assertEquals(box.width / box.height, pulled.width / pulled.height, 1e-3f)
            assertEquals(360f, pulled.width, 0.01f)
        }
    }

    @Test
    fun `a box can't be pulled inside out or off the screen`() {
        assertEquals(100f, Corner.BOTTOM_RIGHT.pulled(box, Offset(-900f, -900f), 100f, 900f).width, 0.01f)
        assertEquals(900f, Corner.BOTTOM_RIGHT.pulled(box, Offset(9000f, 9000f), 100f, 900f).width, 0.01f)
    }

    @Test
    fun `only a touch near a corner grabs it`() {
        assertEquals(Corner.TOP_LEFT, Corner.near(box, Offset(210f, 290f), 40f))
        assertEquals(Corner.BOTTOM_RIGHT, Corner.near(box, Offset(520f, 715f), 40f))
        assertNull(Corner.near(box, box.center, 40f))
    }

    @Test
    fun `a tap brings 1x back from anywhere`() {
        assertEquals(2f, ZoomSteps.tapped(1f, 10f))
        assertEquals(1f, ZoomSteps.tapped(2f, 10f))
        assertEquals(1f, ZoomSteps.tapped(0.6f, 10f))
        assertEquals(1.5f, ZoomSteps.tapped(1f, 1.5f))
        assertEquals("1×", ZoomSteps.label(1.0f))
        assertEquals("2.4×", ZoomSteps.label(2.42f))
    }

    @Test
    fun `one short swipe goes from 10x to 1x and back`() {
        val swipe = ZoomSwipe(10f, 1f, 10f, ZoomSwipe.PLENTY, ZoomSwipe.PLENTY)
        assertEquals(1f, swipe.move(-95f), 0f)
        assertEquals("what went too far is forgotten", 1f, swipe.move(-500f), 0f)
        assertEquals(10f, swipe.move(95f), 0f)
    }

    @Test
    fun `with little room below, all of it is still within reach`() {
        assertEquals(1f, ZoomSwipe(10f, 1f, 10f, 400f, 40f).move(-40f), 0f)
        assertEquals(0.6f, ZoomSwipe(10f, 0.6f, 10f, 400f, 40f).move(-40f), 0f)
        assertEquals("but it never jumps at a touch", 1f, ZoomSwipe(10f, 1f, 10f, 400f, 0f).move(-24f), 0f)
    }

    @Test
    fun `small steps stay possible, and 1x is easy to hit`() {
        val swipe = ZoomSwipe(1f, 1f, 10f, 400f, 100f)
        val small = swipe.move(6f)
        assertTrue("$small", small in 1.1f..1.25f)
        assertEquals(1f, ZoomSwipe(2f, 0.6f, 10f, 400f, 100f).move(-26f), 0f)
        assertEquals("can't zoom", 1f, ZoomSwipe(1f, 1f, 1f, 400f, 100f).move(50f), 0f)
    }

    @Test
    fun `the light follows the finger up, however the phone is held`() {
        assertEquals(30f, Offset(0f, -30f).upAsSeen(0))
        assertEquals(30f, Offset(-30f, 0f).upAsSeen(1))
        assertEquals(30f, Offset(0f, 30f).upAsSeen(2))
        assertEquals(30f, Offset(30f, 0f).upAsSeen(3))
        val spot = LightSpot { 2f }
        spot.drag(1f)
        assertEquals("nothing tapped yet", 0f, spot.stops)
        spot.tap(Offset(100f, 100f), 40f)
        spot.drag(-0.5f)
        assertEquals(-1f, spot.stops)
        spot.tap(Offset(110f, 100f), 40f)
        assertEquals("the same spot keeps it", -1f, spot.stops)
        spot.drag(-9f)
        assertEquals(-2f, spot.stops)
        spot.tap(Offset(400f, 100f), 40f)
        assertEquals("a new spot starts afresh", 0f, spot.stops)
    }
}
