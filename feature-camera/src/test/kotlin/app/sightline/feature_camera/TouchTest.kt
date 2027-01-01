package app.sightline.feature_camera

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import org.junit.Assert.assertEquals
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
    fun `the zoom button goes round the sharp steps`() {
        assertEquals(1f, ZoomSteps.next(0.6f, 0.6f, 10f, 3f))
        assertEquals(2f, ZoomSteps.next(1f, 0.6f, 10f, 3f))
        assertEquals(3f, ZoomSteps.next(2f, 0.6f, 10f, 3f))
        assertEquals(0.6f, ZoomSteps.next(3f, 0.6f, 10f, 3f))
        assertEquals(1f, ZoomSteps.next(2.4f, 1f, 8f, 2.4f))
        assertEquals("1×", ZoomSteps.label(1.0f))
        assertEquals("2.4×", ZoomSteps.label(2.42f))
    }
}
