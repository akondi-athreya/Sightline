package app.sightline.camera.analysis

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FrameClockTest {
    private val ms = 1_000_000L
    private val clock = FrameClock()

    @Test
    fun `a good stamp is kept`() = assertEquals(99_950 * ms, clock.timeNs(99_950 * ms, 100_000 * ms, 40_000 * ms))

    @Test
    fun `a stamp that skips sleep is moved to time since boot`() =
        assertEquals(99_950 * ms, clock.timeNs(39_950 * ms, 100_000 * ms, 40_000 * ms))

    @Test
    fun `a stamp that is no clock gives the time the frame came`() {
        assertEquals(100_000 * ms, clock.timeNs(-538 * ms, 100_000 * ms, 40_000 * ms))
        assertEquals(100_033 * ms, clock.timeNs(-538 * ms, 100_033 * ms, 40_033 * ms))
    }

    @Test
    fun `time never goes back`() {
        val first = clock.timeNs(0, 100_000 * ms, 40_000 * ms)
        assertTrue(clock.timeNs(99_900 * ms, 100_010 * ms, 40_010 * ms) > first)
    }
}
