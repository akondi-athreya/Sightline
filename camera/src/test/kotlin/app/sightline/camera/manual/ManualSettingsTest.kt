package app.sightline.camera.manual

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for the pure range and clamping logic that gates every manual camera control.
 *
 * Scope: [ManualRange] and [ManualSettings] only. The Android-facing bridge in `ManualControls` needs
 * the Android SDK and a camera2 stack and is not covered here; what is covered is the part that
 * decides whether a value may be sent at all, which is where the out-of-range bugs live.
 *
 * The ranges used are the real ones read off two phones, because the trap this suite exists for is
 * device-specific: ISO 50 is in range on the vivo and out of range on the realme, so a hardcoded
 * default cannot be correct on both.
 */
class ManualSettingsTest {

    // Real probe data. vivo I2203 and realme RMX3461 respectively.
    private val vivoIsoRange: ManualRange = ManualRange.fromIntBounds(50, 3200)
    private val vivoShutterRange: ManualRange = ManualRange.fromNanosBounds(78_000L, 10_500_000_000L)
    private val realmeIsoRange: ManualRange = ManualRange.fromIntBounds(100, 1600)
    private val realmeShutterRange: ManualRange = ManualRange.fromNanosBounds(10_000L, 32_000_000_000L)

    // A 1/3 EV device with +/- 2 EV of travel: 6 thirds either side of zero.
    private val evRange: ManualRange = ManualRange.fromIntBounds(-6, 6)

    // A lens that can focus from infinity (0 dioptres) down to 1/0.1 m, i.e. 10 dioptres.
    private val focusRange: ManualRange = ManualRange.fromBounds(0f, 10f)

    private val unsupported: ManualRange = ManualRange.UNSUPPORTED

    // ---------------------------------------------------------------- ManualRange: bounds

    @Test
    fun clampBelowMinReturnsMin() {
        assertEquals(50f, vivoIsoRange.clamp(1f), 0f)
        assertEquals(78_000f, vivoShutterRange.clamp(1_000f), 0f)
    }

    @Test
    fun clampAboveMaxReturnsMax() {
        assertEquals(3_200f, vivoIsoRange.clamp(25_600f), 0f)
        assertEquals(10f, focusRange.clamp(99f), 0f)
    }

    @Test
    fun clampAtBoundsIsUnchanged() {
        assertEquals(50f, vivoIsoRange.clamp(50f), 0f)
        assertEquals(3_200f, vivoIsoRange.clamp(3_200f), 0f)
        assertEquals(5f, focusRange.clamp(5f), 0f)
    }

    @Test
    fun clampInsideRangeIsUnchanged() {
        assertEquals(800f, vivoIsoRange.clamp(800f), 0f)
    }

    @Test
    fun clampOfNullIsNotInvolvedButClampOrNullPreservesNull() {
        // The whole point: an unset control must not become 0, which for focus would mean infinity
        // and for ISO would mean an impossible sensitivity.
        assertNull(vivoIsoRange.clampOrNull(null))
        assertNull(focusRange.clampOrNull(null))
        assertNull(vivoShutterRange.clampNanosOrNull(null))
    }

    // ---------------------------------------------------------------- ManualRange: support

    @Test
    fun equalBoundsAreUnsupported() {
        val fixedFocus: ManualRange = ManualRange.fromBounds(0f, 0f)
        assertFalse(fixedFocus.isSupported)
        assertNull(fixedFocus.clampOrNull(0f))
        assertNull(fixedFocus.clampIntOrNull(0))
    }

    @Test
    fun reversedBoundsAreUnsupported() {
        val reversed: ManualRange = ManualRange.fromBounds(3_200f, 50f)
        assertFalse(reversed.isSupported)
        assertNull(reversed.clampOrNull(100f))
        // Normalised, not merely rejected: the factory must not hand back a reversed pair whose
        // bounds a UI could still read and render.
        assertTrue("reversed bounds must be normalised away", reversed.min.isNaN())
        assertTrue("reversed bounds must be normalised away", reversed.max.isNaN())
    }

    @Test
    fun nullBoundsProduceUnsupported() {
        assertFalse(ManualRange.fromBounds(null, 10f).isSupported)
        assertFalse(ManualRange.fromBounds(0f, null).isSupported)
        assertFalse(ManualRange.fromIntBounds(null, null).isSupported)
        assertFalse(ManualRange.fromNanosBounds(78_000L, null).isSupported)
    }

    @Test
    fun unsupportedRangeNullsValuesInsteadOfClampingToGarbage() {
        // A value that looks perfectly reasonable must not survive an unsupported range: there is no
        // bound to clamp it to, and returning the value unchanged would claim a control exists.
        assertNull(unsupported.clampOrNull(400f))
        assertNull(unsupported.clampIntOrNull(400))
        assertNull(unsupported.clampNanosOrNull(20_000_000L))
        assertTrue(unsupported.clamp(400f).isNaN())
    }

    @Test
    fun unsupportedRangeHasNoSpan() {
        assertTrue(unsupported.span.isNaN())
        assertEquals(3_150f, vivoIsoRange.span, 0f)
    }

    // ---------------------------------------------------------------- ManualRange: non-finite

    @Test
    fun nanIsRejectedToNullNotPropagated() {
        assertNull(focusRange.clampOrNull(Float.NaN))
        assertNull(focusRange.clampOrNull(Float.NEGATIVE_INFINITY))
        assertNull(focusRange.clampOrNull(Float.POSITIVE_INFINITY))
        assertTrue(focusRange.clamp(Float.NaN).isNaN())
    }

    @Test
    fun infiniteBoundsAreUnsupported() {
        assertFalse(ManualRange.fromBounds(0f, Float.POSITIVE_INFINITY).isSupported)
        assertFalse(ManualRange.fromBounds(Float.NaN, 10f).isSupported)
    }

    // ---------------------------------------------------------------- ManualSettings: isManual

    @Test
    fun isManualIsFalseWhenIsoAndShutterAreNull() {
        assertFalse(ManualSettings.AUTO.isManual)
        assertFalse(ManualSettings(exposureCompensation = 3).isManual)
        assertFalse(ManualSettings(focusDioptres = 2f).isManual)
        assertFalse(ManualSettings(exposureCompensation = 3, focusDioptres = 2f).isManual)
    }

    @Test
    fun isManualIsTrueWhenEitherIsoOrShutterIsSet() {
        assertTrue(ManualSettings(iso = 400).isManual)
        assertTrue(ManualSettings(shutterNanos = 8_000_000L).isManual)
        assertTrue(ManualSettings(iso = 400, shutterNanos = 8_000_000L).isManual)
    }

    // ---------------------------------------------------------------- ManualSettings: ISO

    @Test
    fun isoIsClampedPerDevice() {
        val requested: ManualSettings = ManualSettings(iso = 50)
        assertEquals(50, requested.clampedTo(vivoIsoRange, unsupported, evRange, focusRange).iso)
        // The trap: the same hardcoded default is out of range on the realme and must move up.
        assertEquals(100, requested.clampedTo(realmeIsoRange, unsupported, evRange, focusRange).iso)
    }

    @Test
    fun isoAboveMaxIsClampedDown() {
        val requested: ManualSettings = ManualSettings(iso = 12_800)
        assertEquals(3_200, requested.clampedTo(vivoIsoRange, unsupported, evRange, focusRange).iso)
        assertEquals(1_600, requested.clampedTo(realmeIsoRange, unsupported, evRange, focusRange).iso)
    }

    @Test
    fun isoExactlyAtBoundsIsKept() {
        assertEquals(
            100,
            ManualSettings(iso = 100).clampedTo(realmeIsoRange, unsupported, evRange, focusRange).iso,
        )
        assertEquals(
            1_600,
            ManualSettings(iso = 1_600).clampedTo(realmeIsoRange, unsupported, evRange, focusRange).iso,
        )
    }

    @Test
    fun nullIsoStaysNullAfterClamping() {
        val clamped: ManualSettings =
            ManualSettings(shutterNanos = 8_000_000L).clampedTo(vivoIsoRange, vivoShutterRange, evRange, focusRange)
        assertNull(clamped.iso)
        assertNotNull(clamped.shutterNanos)
    }

    @Test
    fun isoIsNulledWhenTheDeviceHasNoIsoRange() {
        val clamped: ManualSettings =
            ManualSettings(iso = 400).clampedTo(unsupported, unsupported, evRange, focusRange)
        assertNull(clamped.iso)
        assertFalse(clamped.isManual)
    }

    // ---------------------------------------------------------------- ManualSettings: shutter

    @Test
    fun shutterIsClampedToEachDeviceRange() {
        // 32 s is legal on the realme and far past the vivo's 10.5 s ceiling.
        val slow: ManualSettings = ManualSettings(shutterNanos = 32_000_000_000L)
        assertEquals(
            32_000_000_000L,
            slow.clampedTo(unsupported, realmeShutterRange, evRange, focusRange).shutterNanos,
        )
        assertNanosNear(
            10_500_000_000L,
            slow.clampedTo(unsupported, vivoShutterRange, evRange, focusRange).shutterNanos,
        )
    }

    @Test
    fun shutterBelowMinIsClampedUp() {
        val veryFast: ManualSettings = ManualSettings(shutterNanos = 1_000L)
        assertNanosNear(
            78_000L,
            veryFast.clampedTo(unsupported, vivoShutterRange, evRange, focusRange).shutterNanos,
        )
        assertNanosNear(
            10_000L,
            veryFast.clampedTo(unsupported, realmeShutterRange, evRange, focusRange).shutterNanos,
        )
    }

    @Test
    fun shutterInsideRangeIsPreservedExactly() {
        val mid: ManualSettings = ManualSettings(shutterNanos = 20_000_000L)
        assertEquals(
            20_000_000L,
            mid.clampedTo(unsupported, vivoShutterRange, evRange, focusRange).shutterNanos,
        )
    }

    // ---------------------------------------------------------------- ManualSettings: EV

    @Test
    fun evIsClampedToTheDeviceStepRange() {
        // Thirds of a stop: -6 is -2.0 EV, +6 is +2.0 EV on a 1/3 EV device.
        assertEquals(
            -6,
            ManualSettings(exposureCompensation = -20).clampedTo(unsupported, unsupported, evRange, focusRange)
                .exposureCompensation,
        )
        assertEquals(
            6,
            ManualSettings(exposureCompensation = 20).clampedTo(unsupported, unsupported, evRange, focusRange)
                .exposureCompensation,
        )
    }

    @Test
    fun evAtBoundsAndInsideRangeIsKept() {
        assertEquals(
            -6,
            ManualSettings(exposureCompensation = -6).clampedTo(unsupported, unsupported, evRange, focusRange)
                .exposureCompensation,
        )
        assertEquals(
            2,
            ManualSettings(exposureCompensation = 2).clampedTo(unsupported, unsupported, evRange, focusRange)
                .exposureCompensation,
        )
    }

    @Test
    fun evIsNulledWhenCompensationIsUnsupported() {
        assertNull(
            ManualSettings(exposureCompensation = 3).clampedTo(unsupported, unsupported, unsupported, focusRange)
                .exposureCompensation,
        )
    }

    @Test
    fun evDoesNotMakeAStateManual() {
        val evOnly: ManualSettings =
            ManualSettings(exposureCompensation = 6).clampedTo(vivoIsoRange, vivoShutterRange, evRange, focusRange)
        assertFalse(evOnly.isManual)
        assertEquals(6, evOnly.exposureCompensation)
    }

    // ---------------------------------------------------------------- ManualSettings: focus

    @Test
    fun focusInfinityIsAValidValueAndSurvives() {
        // 0 dioptres is infinity. It must not be treated as "unset" or clamped away from zero.
        val atInfinity: ManualSettings = ManualSettings(focusDioptres = 0f)
        val clamped: ManualSettings = atInfinity.clampedTo(unsupported, unsupported, evRange, focusRange)
        assertNotNull(clamped.focusDioptres)
        assertEquals(0f, clamped.focusDioptres ?: Float.NaN, 0f)
    }

    @Test
    fun focusIsClampedWithinDioptreRange() {
        // Larger dioptres are CLOSER. 20 dioptres (5 cm) exceeds this lens's 10 (10 cm).
        assertEquals(
            10f,
            ManualSettings(focusDioptres = 20f).clampedTo(unsupported, unsupported, evRange, focusRange)
                .focusDioptres
                ?: Float.NaN,
            0f,
        )
        assertEquals(
            0f,
            ManualSettings(focusDioptres = -1f).clampedTo(unsupported, unsupported, evRange, focusRange)
                .focusDioptres
                ?: Float.NaN,
            0f,
        )
        assertEquals(
            4.5f,
            ManualSettings(focusDioptres = 4.5f).clampedTo(unsupported, unsupported, evRange, focusRange)
                .focusDioptres
                ?: Float.NaN,
            0f,
        )
    }

    @Test
    fun focusIsNulledForAFixedFocusLens() {
        val fixedFocus: ManualRange = ManualRange.fromBounds(0f, 0f)
        assertNull(
            ManualSettings(focusDioptres = 2f).clampedTo(unsupported, unsupported, evRange, fixedFocus)
                .focusDioptres,
        )
    }

    @Test
    fun nonFiniteFocusIsRejectedToNull() {
        assertNull(
            ManualSettings(focusDioptres = Float.NaN).clampedTo(unsupported, unsupported, evRange, focusRange)
                .focusDioptres,
        )
        assertNull(
            ManualSettings(focusDioptres = Float.POSITIVE_INFINITY)
                .clampedTo(unsupported, unsupported, evRange, focusRange)
                .focusDioptres,
        )
    }

    // ---------------------------------------------------------------- ManualSettings: whole state

    @Test
    fun aFullManualStateIsClampedFieldByField() {
        val requested: ManualSettings = ManualSettings(
            iso = 25_600,
            shutterNanos = 40_000_000_000L,
            exposureCompensation = 12,
            focusDioptres = 33f,
        )
        val clamped: ManualSettings = requested.clampedTo(
            realmeIsoRange,
            realmeShutterRange,
            evRange,
            focusRange,
        )
        assertEquals(1_600, clamped.iso)
        assertEquals(32_000_000_000L, clamped.shutterNanos)
        assertEquals(6, clamped.exposureCompensation)
        assertEquals(10f, clamped.focusDioptres ?: Float.NaN, 0f)
        assertTrue(clamped.isManual)
    }

    @Test
    fun clampingAnAutoStateChangesNothing() {
        val clamped: ManualSettings =
            ManualSettings.AUTO.clampedTo(vivoIsoRange, vivoShutterRange, evRange, focusRange)
        assertEquals(ManualSettings.AUTO, clamped)
        assertFalse(clamped.isManual)
    }

    @Test
    fun clampingIsIdempotent() {
        val requested: ManualSettings = ManualSettings(iso = 25_600, shutterNanos = 40_000_000_000L)
        val once: ManualSettings = requested.clampedTo(realmeIsoRange, realmeShutterRange, evRange, focusRange)
        val twice: ManualSettings = once.clampedTo(realmeIsoRange, realmeShutterRange, evRange, focusRange)
        assertEquals(once, twice)
    }

    /**
     * Asserts a nanosecond value is within the precision the float-backed range can carry.
     *
     * [ManualRange] stores bounds as floats, so at 10.5 s the representable spacing is about 1 us.
     * Asserting exact equality here would be testing float rounding, not clamping.
     */
    private fun assertNanosNear(expected: Long, actual: Long?) {
        assertNotNull(actual)
        val value = actual ?: return
        val tolerance = 4_096L
        assertTrue(
            "expected $expected ns +/- $tolerance ns but was $value ns",
            value >= expected - tolerance && value <= expected + tolerance,
        )
    }
}
