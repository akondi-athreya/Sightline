package app.sightline.feature_camera

import androidx.compose.ui.geometry.Offset
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ZoomArcTest {
    private val vivo = ZoomArc(1f, 10f, 78f)
    private val wide = ZoomArc(0.6f, 10f, 78f)

    private fun on(degrees: Float, r: Float = 78f) = (degrees * ZoomArc.DEGREE).let { Offset(sin(it) * r, -cos(it) * r) }

    private fun ZoomArc.Slide.along(from: Float, to: Float, r: Float = 78f): Float {
        for (i in 1..40) move(on(from + (to - from) * (i - 1) / 40, r), on(from + (to - from) * i / 40, r))
        return zoom
    }

    private fun ZoomArc.Slide.aside(by: Float): Float {
        val start = on(0f)
        for (i in 0 until 40) move(start + Offset(by * i / 40, 0f), start + Offset(by * (i + 1) / 40, 0f))
        return zoom
    }

    @Test
    fun `right comes closer and left goes wider, round the arc or straight aside`() {
        assertEquals(10f, vivo.Slide(1f).along(0f, 80f), 0f)
        assertEquals(1f, vivo.Slide(10f).along(0f, -80f), 0f)
        assertEquals(10f, vivo.Slide(1f).aside(100f), 0f)
        assertEquals(1f, vivo.Slide(10f).aside(-100f), 0f)
        assertEquals(0.6f, wide.Slide(1f).aside(-70f), 0f)
        assertEquals("a finger that starts at the side and goes up", 1f, vivo.Slide(5f).along(70f, 0f), 0f)
    }

    @Test
    fun `a small way does a lot, but small steps stay possible`() {
        assertEquals(2f, vivo.Slide(1f).aside(28f), 0.01f)
        val step = vivo.Slide(1f).aside(10f)
        assertTrue("$step", step in 1.15f..1.5f)
    }

    @Test
    fun `what goes past the end is forgotten`() {
        val slide = vivo.Slide(1f)
        assertEquals(1f, slide.aside(-60f), 0f)
        assertTrue("it gives a little", slide.angle < 0f && slide.angle > -7 * ZoomArc.DEGREE)
        assertEquals(2f, slide.aside(28f), 0.01f)
    }

    @Test
    fun `there and back is the same zoom again`() {
        val slide = vivo.Slide(3f)
        slide.along(0f, 40f)
        assertEquals(3f, slide.along(40f, 0f), 0.05f)
    }

    @Test
    fun `a tap on a number goes there, and a tap on top to 1x`() {
        for (arc in listOf(vivo, wide)) for (now in listOf(1f, 2f, 3.3f, 5f, 10f)) for (mark in arc.marks) {
            val at = arc.angleOf(mark, now)
            if (ZoomSteps.same(mark, now) || abs(at) <= 12 * ZoomArc.DEGREE) continue
            assertEquals("$mark at $now", mark, arc.tapped(at, now))
        }
        assertEquals(1f, vivo.tapped(0f, 5f))
        assertEquals(2f, vivo.tapped(0f, 1f))
        assertNull("nothing wider than 1x here", vivo.tapped(-60 * ZoomArc.DEGREE, 1f))
    }

    @Test
    fun `every phone gets the numbers it can reach`() {
        assertEquals(listOf(1f, 2f, 5f, 10f), vivo.marks)
        assertEquals(listOf(0.6f, 1f, 2f, 5f, 10f), wide.marks)
        assertEquals(listOf(1f, 2f, 4f), ZoomArc(1f, 4f, 68f).marks)
        assertEquals("8 stands clear of 5", listOf(1f, 2f, 5f, 8f), ZoomArc(1f, 8f, 68f).marks)
        assertEquals("5.5 would lie on 5", listOf(1f, 2f, 5f), ZoomArc(1f, 5.5f, 68f).marks)
        assertEquals("a phone that can't zoom", listOf(1f), ZoomArc(1f, 1f, 78f).marks)
        assertEquals(1f, ZoomArc(1f, 1f, 78f).Slide(1f).aside(50f), 0f)
        assertEquals(".6", ZoomSteps.short(0.6f))
        assertEquals("10", ZoomSteps.short(10f))
    }

    @Test
    fun `numbers never leave the half circle`() {
        for (arc in listOf(vivo, wide, ZoomArc(0.5f, 8f, 68f))) for (top in listOf(0.6f, 1f, 2f, 7f, 8f)) for (mark in arc.marks) {
            assertTrue(abs(arc.angleOf(mark, top)) <= 78.1f * ZoomArc.DEGREE)
        }
    }
}
