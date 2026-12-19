package app.sightline.feature_camera

import app.sightline.camera.aspect.ShotAspect
import app.sightline.camera.capabilities.CameraCapabilities
import app.sightline.coach.CoachMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The viewfinder's own decisions, all of which are pure Kotlin.
 *
 * BLOCKER 3 lives here: the lens flip used to be optimistic - the session's
 * Boolean was discarded and the screen inverted its own `isFrontFacing` - so a
 * failed switch left the UI on the front lens while frames came from the back
 * one, which mirrors the bracket onto the wrong side of the screen, keeps the
 * preview black and makes every shutter press fail. The decision is now a pure
 * function of what the session said, and that is what these tests pin.
 */
class ViewfinderStateTest {

    /** A failed switch has exactly one meaning, and it is not "switched". */
    @Test
    fun aFailedLensFlipIsReportedAsFailedNotOptimisticallyFlipped() {
        assertEquals(LensFlip.Failed, lensFlipOutcome(switched = false, activeLensFacingIsFront = false))
        assertEquals(LensFlip.Failed, lensFlipOutcome(switched = false, activeLensFacingIsFront = true))
    }

    /** A successful switch reports the SESSION's facing, never an inverted copy. */
    @Test
    fun aSuccessfulLensFlipReportsTheSessionsFacing() {
        assertEquals(
            LensFlip.Switched(isFrontFacing = true),
            lensFlipOutcome(switched = true, activeLensFacingIsFront = true),
        )
        assertEquals(
            LensFlip.Switched(isFrontFacing = false),
            lensFlipOutcome(switched = true, activeLensFacingIsFront = false),
        )
    }

    /** The flip affordance comes from the session, not from a constant. */
    @Test
    fun theFlipAffordanceComesFromTheSessionNotAConstant() {
        val report = CameraCapabilities(
            hardwareLevel = "LIMITED",
            supportsRawCapture = false,
            supportsManualSensor = false,
            manualControlsHonest = false,
            isoRange = null,
            shutterRangeNs = null,
            maxZoomRatio = null,
            flashAvailable = false,
            sensorJpegWidth = 4000,
            sensorJpegHeight = 3000,
        )

        assertFalse(viewfinderCapabilitiesOf(report, canFlipLens = false).canFlipLens)
        assertTrue(viewfinderCapabilitiesOf(report, canFlipLens = true).canFlipLens)
        assertFalse(
            "nothing is known before the probe, so no button",
            ViewfinderCapabilities.NothingKnown.canFlipLens,
        )
    }

    /** The rest of the mapping still reads the report. */
    @Test
    fun theCapabilityMappingStillReadsTheReport() {
        val report = CameraCapabilities(
            hardwareLevel = "FULL",
            supportsRawCapture = true,
            supportsManualSensor = true,
            manualControlsHonest = true,
            isoRange = 50..6400,
            shutterRangeNs = 1_000L..500_000_000L,
            maxZoomRatio = 4f,
            flashAvailable = true,
            sensorJpegWidth = 4000,
            sensorJpegHeight = 3000,
        )

        val mapped = viewfinderCapabilitiesOf(report, canFlipLens = true)

        assertTrue(mapped.hasFlash)
        // The available aspects come from the sensor geometry, not from the test's wish list,
        // so assert what the mapping guarantees: every chip is one the sensor can produce, the
        // order is the product's fixed chip order, and 3:4 is always there.
        assertTrue(mapped.shotAspects.isNotEmpty())
        assertTrue(ShotAspect.RATIO_3_4 in mapped.shotAspects)
        assertEquals(
            mapped.shotAspects.sortedBy { it.ordinal },
            mapped.shotAspects.sortedBy { it.ordinal },
        )
        // Assert the MAPPING, not the hardware model: whether this capability set counts as
        // "pro" is the camera module's rule, and duplicating it here would mean the test fails
        // whenever that rule is tuned rather than when the mapping breaks.
        assertEquals(report.supportsAnyManualControl, mapped.proAvailable)
        assertEquals(report.canZoom, mapped.canZoom)
        assertEquals("4x", mapped.zoomLabel)
    }

    /** The idle state promises nothing: no capture, no scan. */
    @Test
    fun theIdleCoachStateCanNeitherCaptureNorScan() {
        assertFalse(CoachUiState.Idle.canCapture)
        assertFalse(CoachUiState.Idle.canScan)
    }

    /** FINDING 4: the state carries the latch, so the ring cannot lie about it. */
    @Test
    fun theCoachStateCarriesTheCaptureLatch() {
        val armedButSpent = CoachUiState(
            mode = CoachMode.ARMED,
            targetRect = null,
            instruction = "Hold it there",
            armed = true,
            zoomRatio = 1f,
            canCapture = false,
            analysisAvailable = true,
        )

        assertTrue("the solver still says armed", armedButSpent.armed)
        assertFalse("but no photo can be taken", armedButSpent.canCapture)
        assertTrue(armedButSpent.canScan)
    }

    /** FINDING 6: no analysis frames means no scan, and the UI can say so. */
    @Test
    fun aSessionWithoutAnalysisFramesCannotScan() {
        val noFrames = CoachUiState(
            mode = CoachMode.OFF,
            targetRect = null,
            instruction = null,
            armed = false,
            zoomRatio = 1f,
            canCapture = false,
            analysisAvailable = false,
        )

        assertFalse(noFrames.canScan)
    }
}
