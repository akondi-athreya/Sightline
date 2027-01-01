package app.sightline.feature_library

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class CloserLookTest {
    private val look = CloserLook().apply { area = Size(1000f, 2000f) }

    /** Where a place of the photo shows. */
    private fun shown(x: Float, y: Float) = Offset(500f + (x - 500f) * look.scale + look.moved.x, 1000f + (y - 1000f) * look.scale + look.moved.y)

    @Test
    fun `what was tapped stays under the finger`() {
        look.toggle(Offset(400f, 700f))
        assertEquals(400f, shown(400f, 700f).x, 0.1f)
        assertEquals(700f, shown(400f, 700f).y, 0.1f)
        look.toggle(Offset(10f, 10f))
        assertFalse(look.isClose)
        assertEquals(Offset.Zero, look.moved)
    }

    @Test
    fun `the photo can't be pushed out of its place`() {
        look.change(3f, Offset(500f, 1000f), Offset.Zero)
        look.change(1f, Offset(500f, 1000f), Offset(99_999f, -99_999f))
        assertEquals(0f, shown(0f, 0f).x, 0.1f)
        assertEquals(2000f, shown(1000f, 2000f).y, 0.1f)
        look.change(0.01f, Offset(0f, 0f), Offset.Zero)
        assertEquals(1f, look.scale, 0f)
        assertEquals(0f, look.moved.getDistance(), 0.01f)
    }
}
