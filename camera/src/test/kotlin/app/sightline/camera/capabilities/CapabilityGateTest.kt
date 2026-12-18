package app.sightline.camera.capabilities

import app.sightline.camera.aspect.ShotAspect
import app.sightline.camera.probe.LensCapabilities
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regression tests for the QA findings on capability gating: hardware-level parsing (findings 11
 * and 12), range validation (13), EV (10), the aspect mapping (14) and the 16:9 overflow (21).
 */
class CapabilityGateTest {

    private fun lens(
        hardwareLevel: String,
        supportsRaw: Boolean = true,
        supportsManualSensor: Boolean = true,
        manualControlsHonest: Boolean = true,
        isoMin: Int? = 50,
        isoMax: Int? = 3200,
        exposureMinNs: Long? = 78_000L,
        exposureMaxNs: Long? = 10_500_000_000L,
        maxZoomRatio: Float? = 4f,
        maxJpegWidth: Int = 4080,
        maxJpegHeight: Int = 3060,
    ): LensCapabilities = LensCapabilities(
        cameraId = "0",
        lensFacing = "BACK",
        hardwareLevel = hardwareLevel,
        supportsRaw = supportsRaw,
        supportsManualSensor = supportsManualSensor,
        supportsManualPostProcessing = true,
        focalLengthsMm = listOf(4.0f),
        isoMin = isoMin,
        isoMax = isoMax,
        exposureMinNs = exposureMinNs,
        exposureMaxNs = exposureMaxNs,
        maxZoomRatio = maxZoomRatio,
        flashAvailable = true,
        jpegWidth = maxJpegWidth,
        jpegHeight = maxJpegHeight,
        sensorOrientation = 90,
    )

    private fun caps(level: String): CameraCapabilities = CameraCapabilities.from(lens(level))

    // ---------------------------------------------------------------- finding 12: enum parse

    @Test
    fun parsesEveryDocumentedSpellingOfTheSixLevels() {
        assertEquals(HardwareLevel.LEGACY, HardwareLevel.parse("LEGACY"))
        assertEquals(HardwareLevel.LIMITED, HardwareLevel.parse("LIMITED"))
        assertEquals(HardwareLevel.FULL, HardwareLevel.parse("FULL"))
        assertEquals(HardwareLevel.LEVEL_3, HardwareLevel.parse("LEVEL_3"))
        assertEquals(HardwareLevel.LEVEL_3, HardwareLevel.parse("LEVEL3"))
        assertEquals(HardwareLevel.EXTERNAL, HardwareLevel.parse("EXTERNAL"))
        assertEquals(HardwareLevel.FULL, HardwareLevel.parse("INFO_SUPPORTED_HARDWARE_LEVEL_FULL"))
        assertEquals(HardwareLevel.LEVEL_3, HardwareLevel.parse("INFO_SUPPORTED_HARDWARE_LEVEL_3"))
        assertEquals(HardwareLevel.LEGACY, HardwareLevel.parse("INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY"))
        assertEquals(HardwareLevel.LIMITED, HardwareLevel.parse("  limited  "))
        assertEquals(HardwareLevel.LEVEL_3, HardwareLevel.parse("LEVEL-3"))
    }

    @Test
    fun unrecognisedLevelStringsFailClosedToUnknown() {
        val attacks = listOf(
            "",
            "   ",
            "UNKNOWN",
            "NOT_FULL",
            "FULLY_UNSUPPORTED",
            "LEVEL3_NOT_REALLY",
            "LEVEL_3_LEGACY",
            "LIMITED_HARDWARE",
            "FULLISH",
            "PREVIEW",
        )
        for (raw in attacks) {
            assertEquals("expected UNKNOWN for '$raw'", HardwareLevel.UNKNOWN, HardwareLevel.parse(raw))
        }
        assertEquals(HardwareLevel.UNKNOWN, HardwareLevel.parse(null))
    }

    @Test
    fun manualControlsRequireFullOrLevel3() {
        assertTrue(caps("FULL").canUseManualControls)
        assertTrue(caps("LEVEL_3").canUseManualControls)
        assertFalse("LIMITED is not guaranteed to honour manual control", caps("LIMITED").canUseManualControls)
        assertFalse(caps("LEGACY").canUseManualControls)
        assertFalse(caps("EXTERNAL").canUseManualControls)
    }

    @Test
    fun levelStringContainingBothMarkersIsRefused() {
        // QA B1: 'LEVEL_3_LEGACY' used to report isLegacy=true AND canUseManualControls=true.
        val value = caps("LEVEL_3_LEGACY")
        assertFalse("LEVEL_3_LEGACY must not be read as LEGACY", value.isLegacyHardware)
        assertFalse(value.canUseManualControls)
        assertFalse(value.canSetIso)
        assertFalse(value.canSetShutter)
    }

    @Test
    fun substringMarkersNoLongerUnGateIso() {
        // QA B2: NOT_FULL / FULLY_UNSUPPORTED / LEVEL3_NOT_REALLY all un-gated ISO before.
        for (raw in listOf("NOT_FULL", "FULLY_UNSUPPORTED", "LEVEL3_NOT_REALLY", "")) {
            val value = caps(raw)
            assertFalse("'$raw' must not enable manual controls", value.canUseManualControls)
            assertFalse("'$raw' must not enable ISO", value.canSetIso)
            assertFalse("'$raw' must not enable shutter", value.canSetShutter)
            assertFalse("'$raw' must not enable manual focus", value.canSetManualFocus)
            assertFalse("'$raw' must not enable RAW", value.canShootRaw)
        }
    }

    @Test
    fun legacyIsRefusedEvenWhenTheHardwareClaimsManualSensor() {
        val value = caps("LEGACY")
        assertTrue(value.isLegacyHardware)
        assertFalse(value.canUseManualControls)
        assertFalse(value.supportsAnyManualControl)
    }

    // ---------------------------------------------------------------- finding 11: RAW

    @Test
    fun rawIsOfferedOnlyFromLimitedUpwards() {
        assertTrue("RAW is part of the LIMITED capability set", caps("LIMITED").canShootRaw)
        assertTrue(caps("FULL").canShootRaw)
        assertTrue(caps("LEVEL_3").canShootRaw)
        assertFalse(caps("LEGACY").canShootRaw)
        assertFalse("an external capture device cannot emit DNG", caps("EXTERNAL").canShootRaw)
        assertFalse(caps("UNKNOWN").canShootRaw)
        assertFalse(caps("").canShootRaw)
        assertFalse(caps("NOT_FULL").canShootRaw)
    }

    @Test
    fun rawStillRequiresTheProbeToReportTheCapability() {
        assertFalse(CameraCapabilities.from(lens("LEVEL_3", supportsRaw = false)).canShootRaw)
        assertFalse(CameraCapabilities.from(lens("FULL", supportsRaw = false)).canShootRaw)
    }

    // ---------------------------------------------------------------- finding 13: ranges

    @Test
    fun nonPhysicalAndDegenerateIsoRangesAreRefused() {
        // QA B4 / B6: each of these used to enable the ISO slider.
        assertFalse(CameraCapabilities.isUsable(-100..-50))
        assertFalse(CameraCapabilities.isUsable(0..0))
        assertFalse(CameraCapabilities.isUsable(0..6400))
        assertFalse(CameraCapabilities.isUsable(800..800))
        assertFalse(CameraCapabilities.isUsable(800..801))
        assertFalse(CameraCapabilities.isUsable(3200..50))
        assertFalse(CameraCapabilities.isUsable(null as IntRange?))
    }

    @Test
    fun realIsoRangesAreOffered() {
        assertTrue(CameraCapabilities.isUsable(50..3200))
        assertTrue(CameraCapabilities.isUsable(100..1600))
        assertTrue(CameraCapabilities.isUsable(1..100))
    }

    @Test
    fun degenerateShutterRangesAreRefused() {
        // QA B5 / B6.
        assertFalse(CameraCapabilities.isUsable(0L..0L))
        assertFalse(CameraCapabilities.isUsable(-1000L..1000L))
        assertFalse(CameraCapabilities.isUsable(1000L..1000L))
        assertFalse(CameraCapabilities.isUsable(null as LongRange?))
    }

    @Test
    fun realShutterRangesAreOffered() {
        assertTrue(CameraCapabilities.isUsable(78_000L..10_500_000_000L))
        assertTrue(CameraCapabilities.isUsable(10_000L..32_000_000_000L))
    }

    @Test
    fun gateUsesTheRangeNotJustItsPresence() {
        val broken = CameraCapabilities.from(lens("FULL", isoMin = 0, isoMax = 6400, exposureMinNs = 0L, exposureMaxNs = 0L))
        assertFalse(broken.canSetIso)
        assertFalse(broken.canSetShutter)
        // The reported facts are still visible to diagnostics.
        assertEquals(0..6400, broken.isoRange)
        assertEquals(0L..0L, broken.shutterRangeNs)
    }

    @Test
    fun nullRangesDoNotThrowAndDoNotEnableControls() {
        val value = CameraCapabilities.from(lens("FULL", isoMin = null, isoMax = null, exposureMinNs = null, exposureMaxNs = null))
        assertFalse(value.canSetIso)
        assertFalse(value.canSetShutter)
        // Manual focus is gated by the hardware level only, so it survives missing ranges.
        assertTrue(value.canSetManualFocus)
    }

    // ---------------------------------------------------------------- finding 10: EV

    @Test
    fun evIsOffUntilTheSessionRefinesIt() {
        // QA finding 10: canSetEv was unconditionally true.
        assertFalse(CameraCapabilities.from(lens("FULL")).canSetEv)
        assertFalse(CameraCapabilities.from(lens("LEGACY")).canSetEv)
    }

    @Test
    fun evFollowsTheRefinedExposureState() {
        val base = CameraCapabilities.from(lens("FULL"))
        assertTrue(base.withExposureCompensation(-6..6).canSetEv)
        assertTrue(base.withExposureCompensation(-2..2).canSetEv)
        assertFalse("a single-step range is not a slider", base.withExposureCompensation(3..3).canSetEv)
        assertFalse("no exposure state means no EV", base.withExposureCompensation(null).canSetEv)
    }

    // ---------------------------------------------------------------- finding 14: aspect mapping

    @Test
    fun everyShotAspectMapsToTheSensorRatioItIsCutFrom() {
        assertEquals(CaptureAspectRatio.RATIO_4_3, AspectMapping.captureRatioFor(ShotAspect.RATIO_3_4))
        assertEquals(CaptureAspectRatio.RATIO_4_3, AspectMapping.captureRatioFor(ShotAspect.RATIO_4_5))
        assertEquals(CaptureAspectRatio.RATIO_1_1, AspectMapping.captureRatioFor(ShotAspect.RATIO_1_1))
        assertEquals(CaptureAspectRatio.RATIO_16_9, AspectMapping.captureRatioFor(ShotAspect.RATIO_9_16))
    }

    @Test
    fun everySensorRatioOffersTheShotAspectsItCanProduce() {
        assertEquals(
            listOf(ShotAspect.RATIO_3_4, ShotAspect.RATIO_4_5),
            AspectMapping.shotAspectsFor(CaptureAspectRatio.RATIO_4_3),
        )
        assertEquals(listOf(ShotAspect.RATIO_9_16), AspectMapping.shotAspectsFor(CaptureAspectRatio.RATIO_16_9))
        assertEquals(listOf(ShotAspect.RATIO_1_1), AspectMapping.shotAspectsFor(CaptureAspectRatio.RATIO_1_1))
    }

    @Test
    fun theMappingIsRoundTripConsistent() {
        for (aspect in ShotAspect.values()) {
            val ratio = AspectMapping.captureRatioFor(aspect)
            assertTrue(
                "$aspect must be offered by the sensor ratio it is cut from",
                AspectMapping.shotAspectsFor(ratio).contains(aspect),
            )
        }
    }

    @Test
    fun aFourByThreeSensorOffersAllFourProductShapes() {
        // QA finding 14: 4:5 and 9:16 could never be offered before.
        val offered = caps("FULL").availableShotAspects
        assertEquals(
            listOf(ShotAspect.RATIO_3_4, ShotAspect.RATIO_4_5, ShotAspect.RATIO_9_16, ShotAspect.RATIO_1_1),
            offered,
        )
    }

    @Test
    fun aSensorTooSmallForAModeDoesNotOfferIt() {
        // 640x480 cannot give a 480-px-tall 16:9 crop (360 px), so 9:16 is absent.
        val offered = CameraCapabilities.from(lens("FULL", maxJpegWidth = 640, maxJpegHeight = 480)).availableShotAspects
        assertFalse(offered.contains(ShotAspect.RATIO_9_16))
        assertTrue(offered.contains(ShotAspect.RATIO_3_4))
    }

    // ---------------------------------------------------------------- finding 21: overflow

    @Test
    fun sixteenByNineSurvivesAHugeSensorWithoutIntOverflow() {
        // QA finding 21: longEdge * 9 / 16 overflowed Int and silently dropped 16:9.
        val value = CameraCapabilities.from(lens("FULL", maxJpegWidth = 300_000_000, maxJpegHeight = 2_000))
        assertTrue(value.aspectRatios.contains(CaptureAspectRatio.RATIO_16_9))
    }

    @Test
    fun unknownSensorGeometryOffersNothing() {
        assertTrue(CameraCapabilities.from(lens("FULL", maxJpegWidth = 0, maxJpegHeight = 0)).aspectRatios.isEmpty())
        assertTrue(CameraCapabilities.from(lens("FULL", maxJpegWidth = 0, maxJpegHeight = 0)).availableShotAspects.isEmpty())
    }

    // ---------------------------------------------------------------- zoom, unchanged behaviour

    @Test
    fun zoomNeedsARangeWiderThanOne() {
        assertTrue(CameraCapabilities.from(lens("FULL", maxZoomRatio = 4f)).canZoom)
        assertFalse(CameraCapabilities.from(lens("FULL", maxZoomRatio = 1f)).canZoom)
        assertFalse(CameraCapabilities.from(lens("FULL", maxZoomRatio = null)).canZoom)
    }
}
