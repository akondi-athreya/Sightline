package app.sightline.feature_camera

import org.junit.Assert.assertEquals
import org.junit.Test

class PaceMeterTest {
    /** Plays [ms] of pictures, one every [gap]; the last line logged. */
    private fun PaceMeter.play(from: Long, ms: Int, gap: Int, box: Boolean): String? {
        var line: String? = null
        for (t in gap..ms step gap) frame(from + t, box)?.let { line = it }
        return line
    }

    @Test
    fun `looking for a box doesn't count against the box`() {
        val meter = PaceMeter()
        meter.frame(1_000, false)
        // Three seconds of slow looking, then the box at full speed.
        meter.play(1_000, 3_000, 100, box = false)
        assertEquals("24.2 a second, with the box 30.3 over 7.0 s, longest gap 33 ms", meter.play(4_000, 7_100, 33, box = true))
    }

    @Test
    fun `the box's own pace is right, and so is its longest gap`() {
        val meter = PaceMeter()
        meter.frame(1_000, true)
        meter.play(1_000, 5_000, 50, box = true)
        assertEquals("15.0 a second, with the box 15.0 over 10.0 s, longest gap 100 ms", meter.play(6_000, 5_000, 100, box = true))
    }

    @Test
    fun `time away from the camera is not a slow camera`() {
        val meter = PaceMeter()
        meter.frame(1_000, true)
        meter.play(1_000, 5_000, 50, box = true)
        // A minute in the photo list, then back.
        assertEquals("no pictures for 60.0 s; 20.0 a second before, with the box 20.0 over 5.0 s, longest gap 50 ms", meter.frame(66_000, true))
        assertEquals("20.0 a second, with the box 20.0 over 10.0 s, longest gap 50 ms", meter.play(66_000, 10_000, 50, box = true))
    }
}
