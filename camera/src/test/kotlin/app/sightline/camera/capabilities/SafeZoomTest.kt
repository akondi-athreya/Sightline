package app.sightline.camera.capabilities

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The derived zoom ceiling: `min(sensorW / outW, sensorH / outH)`.
 *
 * WHY these numbers and not invented ones: they are the two sensors the product owner's report is
 * about - a common mid-range 4000x3000 and a 50 MP flagship 8160x6120 - both saving the same
 * 1080x1440 portrait crop. The point of the suite is that ONE formula produces 2.08x on the cheap
 * phone and 4.25x on the expensive one, so the ceiling can never be a typed constant that is wrong
 * on one of them.
 *
 * The last group covers the stop ladder's half of the rule: a chip row must not offer a ratio the
 * sensor cannot fill. [isZoomStopSafe] is the predicate `visibleStops` filters with, so asserting it
 * here is asserting the filter `:feature-camera` applies.
 */
class SafeZoomTest {

    // ------------------------------------------------ the two devices from the report

    /** A mid-range 12 MP sensor delivering a 1080x1440 portrait crop: `min(3.70, 2.08) = 2.08x`. */
    @Test
    fun aMidRangeSensorGivesTwoPointZeroEight() {
        val ceiling = maxSafeZoom(
            sensorWidth = 4000,
            sensorHeight = 3000,
            outputWidth = 1080,
            outputHeight = 1440,
        )

        // 3000 / 1440 = 2.08333, and it is the SHORT axis that decides: 4000 / 1080 = 3.70.
        assertEquals(2.0833f, ceiling, 0.0001f)
        assertEquals("the owner's '1x or 2x' is 2.08x here", 2.08f, ceiling, 0.005f)
        assertTrue("a 3x request must be refused on this device, was $ceiling", ceiling < 3f)
    }

    /** A 50 MP flagship sensor, same crop: `min(7.55, 4.25) = 4.25x`. */
    @Test
    fun aFlagshipSensorGivesFourPointTwoFive() {
        val ceiling = maxSafeZoom(
            sensorWidth = 8160,
            sensorHeight = 6120,
            outputWidth = 1080,
            outputHeight = 1440,
        )

        assertEquals(4.25f, ceiling, 0.0001f)
        // The same 3x frame the mid-range phone cannot deliver is fine here: the ceiling is a
        // property of the device, not of the app.
        assertTrue("a 3x request must be allowed on this device, was $ceiling", ceiling > 3f)
    }

    /** The axes are compared independently, so a landscape output is judged on its own terms. */
    @Test
    fun aLandscapeOutputIsComparedPerAxis() {
        val ceiling = maxSafeZoom(
            sensorWidth = 4000,
            sensorHeight = 3000,
            outputWidth = 1440,
            outputHeight = 1080,
        )

        // min(4000/1440, 3000/1080) = min(2.778, 2.778).
        assertEquals(2.7778f, ceiling, 0.0001f)
    }

    /** An output the size of the sensor has exactly no headroom, and that is not an error. */
    @Test
    fun anOutputTheSizeOfTheSensorGivesExactlyOne() {
        assertEquals(
            1.0f,
            maxSafeZoom(1080, 1440, 1080, 1440),
            0.0001f,
        )
    }

    // ------------------------------------------------ never a fraction, never a NaN

    /** A sensor smaller than the output cannot zoom out to compensate: it is floored at 1.0. */
    @Test
    fun aSensorSmallerThanTheOutputReturnsOneNotAFraction() {
        val ceiling = maxSafeZoom(
            sensorWidth = 800,
            sensorHeight = 600,
            outputWidth = 1080,
            outputHeight = 1440,
        )

        assertEquals("0.42 is not a zoom ceiling", 1.0f, ceiling, 0.0f)
        assertTrue("the ceiling must never fall below 1x, was $ceiling", ceiling >= 1f)
    }

    /** Zero and negative dimensions are a broken probe, not a measurement: 1.0, and no throw. */
    @Test
    fun zeroOrNegativeDimensionsReturnOneAndDoNotThrow() {
        val broken = listOf(
            intArrayOf(0, 3000, 1080, 1440),
            intArrayOf(4000, 0, 1080, 1440),
            intArrayOf(4000, 3000, 0, 1440),
            intArrayOf(4000, 3000, 1080, 0),
            intArrayOf(-4000, 3000, 1080, 1440),
            intArrayOf(4000, -3000, 1080, 1440),
            intArrayOf(4000, 3000, -1080, 1440),
            intArrayOf(4000, 3000, 1080, -1440),
            intArrayOf(0, 0, 0, 0),
        )

        for (input in broken) {
            val ceiling = maxSafeZoom(input[0], input[1], input[2], input[3])
            assertEquals(
                "a broken probe (${input.joinToString("x")}) must degrade to 1x, was $ceiling",
                1.0f,
                ceiling,
                0.0f,
            )
        }
    }

    /** Whatever it is given, the answer is a usable number at or above 1x. */
    @Test
    fun theCeilingIsAlwaysAFiniteRatioAtLeastOne() {
        val cases = listOf(
            intArrayOf(4000, 3000, 1080, 1440),
            intArrayOf(8160, 6120, 1080, 1440),
            intArrayOf(1, 1, 1080, 1440),
            intArrayOf(Int.MAX_VALUE, Int.MAX_VALUE, 1, 1),
            intArrayOf(1, Int.MAX_VALUE, 1, 1),
            intArrayOf(0, -1, 5, 5),
        )

        for (input in cases) {
            val ceiling = maxSafeZoom(input[0], input[1], input[2], input[3])
            assertTrue(
                "ceiling for ${input.joinToString("x")} must be finite, was $ceiling",
                ceiling.isFinite(),
            )
            assertTrue(
                "ceiling for ${input.joinToString("x")} must be at least 1x, was $ceiling",
                ceiling >= 1f,
            )
        }
    }

    // ------------------------------------------------ the probe convenience

    /** The member reads the sensor size out of the probe, so callers cannot pick the wrong pair. */
    @Test
    fun theProbeReportsTheCeilingForItsOwnSensor() {
        val capabilities = capabilitiesOf(sensorWidth = 4000, sensorHeight = 3000)

        assertEquals(2.0833f, capabilities.safeZoomFor(outputWidth = 1080, outputHeight = 1440), 0.0001f)
    }

    /** A probe that measured nothing yields 1x rather than a guess. */
    @Test
    fun aProbeWithNoSensorGeometryReportsNoHeadroom() {
        val capabilities = capabilitiesOf(sensorWidth = 0, sensorHeight = 0)

        assertEquals(1.0f, capabilities.safeZoomFor(outputWidth = 1080, outputHeight = 1440), 0.0f)
    }

    // ------------------------------------------------ the stop ladder

    /**
     * 5x disappears when the ceiling is 2.08x; 2x stays.
     *
     * This is the filter `visibleStops` applies in `:feature-camera`, asserted on the predicate it
     * calls, over the same ladder the chip row draws.
     */
    @Test
    fun aStopAboveTheCeilingIsNotOffered() {
        val ladder = listOf(0.5f, 1f, 2f, 5f)
        val offered = ladder.filter { stop -> isZoomStopSafe(stop, maxSafeZoom = 2.0833f) }

        assertEquals(listOf(0.5f, 1f, 2f), offered)
        assertFalse("a 5x chip must not be drawn at a 2.08x ceiling", isZoomStopSafe(5f, 2.0833f))
        assertTrue("a 2x chip is inside the ceiling", isZoomStopSafe(2f, 2.0833f))
    }

    /** A flagship keeps its 5x chip, because its ceiling is 4.25x. */
    @Test
    fun aHigherCeilingKeepsTheStopsItCanDeliver() {
        assertFalse(isZoomStopSafe(5f, 4.25f))
        assertTrue(isZoomStopSafe(2f, 4.25f))
        assertTrue(
            "a stop exactly at the ceiling is the last one worth taking",
            isZoomStopSafe(4.25f, 4.25f),
        )
    }

    /** An unknown ceiling (the pre-ceiling default) must not empty the row. */
    @Test
    fun anUnknownCeilingAllowsEveryStop() {
        assertTrue(isZoomStopSafe(5f, Float.POSITIVE_INFINITY))
        assertTrue(isZoomStopSafe(5f, Float.NaN))
        assertFalse("a nonsense stop is still nonsense", isZoomStopSafe(0f, Float.POSITIVE_INFINITY))
        assertFalse(isZoomStopSafe(Float.NaN, Float.POSITIVE_INFINITY))
    }

    private fun capabilitiesOf(sensorWidth: Int, sensorHeight: Int): CameraCapabilities =
        CameraCapabilities(
            hardwareLevel = "INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED",
            supportsRawCapture = false,
            supportsManualSensor = true,
            manualControlsHonest = true,
            isoRange = 100..1600,
            shutterRangeNs = 100_000L..500_000_000L,
            maxZoomRatio = 10f,
            flashAvailable = true,
            sensorJpegWidth = sensorWidth,
            sensorJpegHeight = sensorHeight,
        )
}
