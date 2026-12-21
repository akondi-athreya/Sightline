package app.sightline.feature_camera.zoom

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Compiles and asserts the gesture maths in [ZoomGesture].
 *
 * WHY these tests and not a UI test: the rules that decide whether manual zoom feels like a camera
 * or like a fight are pure arithmetic - accumulate from the gesture's start, clamp to the lens,
 * never invent a stop, and stand down when the user has taken over. A Compose gesture test would
 * need an emulator and would still not assert the numbers; this asserts the numbers.
 */
class ZoomGestureTest {

    private val wideRange = 1.0f..8.0f
    private val epsilon = 0.0001f

    // ---- pinchToRatio: accumulation -------------------------------------------

    /**
     * Two identical steps from the same start must give the same answer.
     *
     * This is the whole point of anchoring to the start ratio: the second step is NOT applied on
     * top of the first one's result, because a gesture that read back its own output would
     * compound - 1.5x twice would be 2.25x - and, with a lagging camera, run away entirely.
     */
    @Test
    fun `identical steps from the same start are not compounded`() {
        val start = 2.0f
        val scale = 1.5f

        val first = pinchToRatio(start, scale, wideRange)
        val second = pinchToRatio(start, scale, wideRange)

        assertEquals(3.0f, first, epsilon)
        assertEquals(first, second, epsilon)
    }

    /** A single step is exactly the start ratio times the gesture's cumulative scale. */
    @Test
    fun `result is the start ratio multiplied by the cumulative scale`() {
        assertEquals(1.0f, pinchToRatio(1.0f, 1.0f, wideRange), epsilon)
        assertEquals(2.0f, pinchToRatio(1.0f, 2.0f, wideRange), epsilon)
        assertEquals(3.0f, pinchToRatio(2.0f, 1.5f, wideRange), epsilon)
        assertEquals(1.5f, pinchToRatio(3.0f, 0.5f, wideRange), epsilon)
    }

    /** Pinching back in returns to the ratio the gesture started from, not past it. */
    @Test
    fun `zooming out returns to the start ratio`() {
        val start = 2.5f
        // Out to 5x and back in again: the cumulative scale is 1.0, so the answer is the start.
        assertEquals(start, pinchToRatio(start, 1.0f, wideRange), epsilon)
        assertEquals(5.0f, pinchToRatio(start, 2.0f, wideRange), epsilon)
        assertEquals(1.25f, pinchToRatio(start, 0.5f, wideRange), epsilon)
    }

    // ---- pinchToRatio: clamping ----------------------------------------------

    @Test
    fun `clamps at the lens maximum`() {
        assertEquals(4.0f, pinchToRatio(3.0f, 10f, 1.0f..4.0f), epsilon)
        assertEquals(8.0f, pinchToRatio(1.0f, 100f, wideRange), epsilon)
    }

    @Test
    fun `clamps at the lens minimum`() {
        assertEquals(1.0f, pinchToRatio(2.0f, 0.1f, wideRange), epsilon)
        assertEquals(0.5f, pinchToRatio(1.0f, 0.01f, 0.5f..2.0f), epsilon)
    }

    /** A fixed-zoom lens is a point, and asking it for anything lands on the point. */
    @Test
    fun `a single-ratio range always yields that ratio`() {
        assertEquals(1.0f, pinchToRatio(1.0f, 3.0f, 1.0f..1.0f), epsilon)
        assertEquals(1.0f, pinchToRatio(1.0f, 0.2f, 1.0f..1.0f), epsilon)
    }

    // ---- pinchToRatio: degenerate input --------------------------------------

    @Test
    fun `a scale of zero returns the start ratio`() {
        assertEquals(2.0f, pinchToRatio(2.0f, 0f, wideRange), epsilon)
    }

    @Test
    fun `a negative scale returns the start ratio`() {
        assertEquals(2.0f, pinchToRatio(2.0f, -1.5f, wideRange), epsilon)
    }

    @Test
    fun `a NaN scale returns the start ratio`() {
        assertEquals(2.0f, pinchToRatio(2.0f, Float.NaN, wideRange), epsilon)
    }

    @Test
    fun `an infinite scale returns the start ratio rather than the maximum`() {
        assertEquals(2.0f, pinchToRatio(2.0f, Float.POSITIVE_INFINITY, wideRange), epsilon)
    }

    @Test
    fun `an inverted range returns the start ratio instead of throwing`() {
        assertEquals(2.0f, pinchToRatio(2.0f, 1.5f, 8.0f..1.0f), epsilon)
    }

    // ---- visibleStops --------------------------------------------------------

    @Test
    fun `a fixed lens offers exactly 1x`() {
        assertEquals(listOf(1.0f), visibleStops(1.0f..1.0f))
    }

    @Test
    fun `a wide lens offers the full ladder`() {
        assertEquals(listOf(0.5f, 1.0f, 2.0f, 5.0f), visibleStops(0.5f..8.0f))
    }

    @Test
    fun `a two-times lens offers only the stops it can reach`() {
        assertEquals(listOf(1.0f, 2.0f), visibleStops(1.0f..2.0f))
    }

    /** A lens that cannot reach 1x must not be given a chip that silently clamps to its minimum. */
    @Test
    fun `a range without 1x does not invent one`() {
        assertEquals(listOf(2.0f, 5.0f), visibleStops(2.0f..8.0f))
        assertFalse(visibleStops(2.0f..8.0f).contains(1.0f))
    }

    /** Nothing on the ladder is reachable: the row is empty and the screen draws no chips. */
    @Test
    fun `a range between stops offers nothing`() {
        assertTrue(visibleStops(0.6f..0.9f).isEmpty())
    }

    @Test
    fun `an inverted range offers nothing`() {
        assertTrue(visibleStops(4.0f..1.0f).isEmpty())
    }

    @Test
    fun `stops are ascending`() {
        val stops = visibleStops(0.5f..8.0f)
        assertEquals(stops.sorted(), stops)
    }

    // ---- autoZoomAllowed -----------------------------------------------------

    @Test
    fun `auto zoom is allowed until the user takes over`() {
        assertTrue(autoZoomAllowed(userOverrode = false))
        assertFalse(autoZoomAllowed(userOverrode = true))
    }

    // ---- active stop marking -------------------------------------------------

    @Test
    fun `a ratio on a stop marks it active`() {
        assertTrue(isStopActive(1.0f, 1.0f))
        assertTrue(isStopActive(2.0f, 2.0f))
        assertTrue(isStopActive(2.05f, 2.0f))
        assertFalse(isStopActive(1.4f, 1.0f))
    }

    @Test
    fun `a ratio between stops marks no chip`() {
        assertNull(activeStop(1.7f, listOf(1.0f, 2.0f)))
        assertEquals(2.0f, activeStop(2.0f, listOf(1.0f, 2.0f)))
        assertNull(activeStop(Float.NaN, listOf(1.0f, 2.0f)))
    }
}
