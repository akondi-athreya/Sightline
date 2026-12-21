package app.sightline.feature_camera

import app.sightline.camera.aspect.ShotAspect
import app.sightline.camera.capabilities.CameraCapabilities
import app.sightline.coach.CoachMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The viewfinder's UI-state decisions: what the mode strip says, what the aspect chip claims, what
 * the zoom readout reports, and which controls may be drawn at all.
 *
 * WHY these live in their own file: [ViewfinderStateTest] pins the capability mapping and the lens
 * flip; these pin the seven controls that were drawn with a state the screen did not actually
 * have - a strip that read "Photo" over a live bracket, a "Scan" that was never disabled, a zoom
 * readout showing the lens's ceiling, an aspect chip identical in all four states, and a flip
 * button thrown away with a null capability report. Every one of them is a pure function in
 * `ViewfinderState.kt`, so every one of them is asserted here without a device, a camera or Compose.
 */
class ViewfinderModeTest {

    // ---- The mode strip ----------------------------------------------------

    /**
     * The strip reads Scan for every mode in which the coach has anything on screen.
     *
     * This is the fix for the strip lying about the active mode: it used to be derived from
     * `isGuiding`, which excludes WATCHING, so it read "Photo" while a target bracket was up - which
     * is exactly the state after a scan and after every capture.
     */
    @Test
    fun theStripShowsScanForEveryModeThatIsNotOff() {
        val nonOff = CoachMode.entries.filter { mode -> mode != CoachMode.OFF }

        // Guard the guard: if the enum ever loses a mode, the loop below would silently shrink.
        assertEquals(4, nonOff.size)
        nonOff.forEach { mode ->
            assertEquals(
                "mode $mode has guidance on screen, so the strip must say Scan",
                StripSelection.Scan,
                stripSelection(mode),
            )
        }
    }

    /** OFF is the one mode that means "no guidance", so OFF is the one mode that reads Photo. */
    @Test
    fun theStripShowsPhotoOnlyWhenTheCoachIsOff() {
        assertEquals(StripSelection.Photo, stripSelection(CoachMode.OFF))
    }

    /**
     * WATCHING is the case the old derivation got wrong, so it is asserted on its own terms.
     *
     * `isGuiding` is false here - correctly, it means "the solver is emitting an instruction" - and
     * that is precisely why the strip must not be derived from it. The two facts are both true and
     * are not the same question.
     */
    @Test
    fun watchingIsNotGuidingButIsStillScan() {
        val watching = CoachUiState(
            mode = CoachMode.WATCHING,
            targetRect = null,
            instruction = null,
            armed = false,
            zoomRatio = 1f,
            canCapture = false,
            analysisAvailable = true,
        )

        assertFalse("WATCHING is not active guidance", watching.isGuiding)
        assertEquals("but a bracket is on screen", StripSelection.Scan, stripSelection(watching.mode))
    }

    /**
     * Photo leaves guidance from every mode, with or without a scan available.
     *
     * The bug: `onPhoto` only called `exitGuidance()` when `guidanceActive`, and `guidanceActive`
     * excludes WATCHING, so the label was inert in the two states the user most wants out of - right
     * after a scan, and right after every capture. `exitGuidance` is idempotent, so there is no
     * mode, and no scan availability, for which the answer may differ.
     */
    @Test
    fun photoExitsGuidanceFromEveryMode() {
        CoachMode.entries.forEach { mode ->
            listOf(true, false).forEach { canScan ->
                assertEquals(
                    "Photo must exit from $mode (canScan=$canScan)",
                    StripAction.ExitGuidance,
                    stripActionOf(StripSelection.Photo, mode, canScan),
                )
            }
        }
    }

    /**
     * Scan is inert when a scan cannot run - the same gate the sparkle has.
     *
     * One action, two affordances: the sparkle was gated on `analysisAvailable` and the strip was
     * gated on nothing, so a device without analysis frames offered a tappable "Scan" next to a
     * dimmed sparkle.
     */
    @Test
    fun scanIsInertWhenScanningIsImpossible() {
        assertEquals(StripAction.Noop, stripActionOf(StripSelection.Scan, CoachMode.OFF, false))
        assertEquals(StripAction.Scan, stripActionOf(StripSelection.Scan, CoachMode.OFF, true))
    }

    /** A scan needs analysis frames AND a live camera: either missing means no scan. */
    @Test
    fun scanIsDisabledWithoutAnalysisFramesOrWithoutACamera() {
        assertFalse("no frames means the queue never drains", scanEnabled(controlsEnabled = true, analysisAvailable = false))
        assertFalse("no camera means nothing to queue onto", scanEnabled(controlsEnabled = false, analysisAvailable = true))
        assertFalse(scanEnabled(controlsEnabled = false, analysisAvailable = false))
        assertTrue(scanEnabled(controlsEnabled = true, analysisAvailable = true))
    }

    // ---- The zoom readout --------------------------------------------------

    /**
     * The readout describes the ratio the lens is at, never the ratio it could reach.
     *
     * The defect: at rest the readout was `zoomLabel(maxZoomRatio)`, so a 1x lens displayed "8x"
     * before the user touched anything, and the number did not move as the coach drove the zoom.
     */
    @Test
    fun theZoomReadoutIsTheAppliedRatioAndNeverTheCeiling() {
        val range = 1f..8f

        assertEquals("at rest on a 1x-8x lens", "1x", zoomReadout(appliedRatio = 1f, range = range))
        assertEquals("before the lens has reported anything", "1x", zoomReadout(appliedRatio = null, range = range))
        assertEquals("while the coach drives it", "2.5x", zoomReadout(appliedRatio = 2.5f, range = range))
        assertNotEquals("8x is the ceiling, not the state", "8x", zoomReadout(appliedRatio = 1f, range = range))
    }

    /** The ceiling appears only when the lens really is there, because then it is the truth. */
    @Test
    fun theCeilingIsShownOnlyWhenTheLensIsAtIt() {
        assertEquals("8x", zoomReadout(appliedRatio = 8f, range = 1f..8f))
    }

    /** With no applied ratio the fallback is 1x when reachable, else the lens's minimum. */
    @Test
    fun theFallbackRatioIsNeverAboveWhatTheLensCanReach() {
        assertEquals("1x is where a freshly bound lens sits", "1x", zoomReadout(null, 1f..8f))
        assertEquals("a lens that cannot reach 1x falls back to its minimum", "2x", zoomReadout(null, 2f..8f))
        assertEquals("nothing bound", "1x", zoomReadout(null, null))
    }

    /** A malformed range must not throw out of `coerceIn` and must not invent a ceiling. */
    @Test
    fun aMalformedRangeStillProducesTheAppliedRatio() {
        assertEquals("3x", zoomReadout(appliedRatio = 3f, range = 8f..1f))
        assertEquals("1x", zoomReadout(appliedRatio = null, range = 8f..1f))
    }

    /** The readout and the zoom chips describe the same ratio, from the same derivation. */
    @Test
    fun theReadoutAndTheChipRowShareOneRatio() {
        val zoom = zoomUiStateOf(range = 1f..8f, appliedRatio = 2f, userOverride = false)

        assertEquals("2x", zoom.readout)
        assertEquals(zoom.readout, zoomReadout(appliedRatio = 2f, range = 1f..8f))
        assertTrue("2x is one of the lens's stops", zoom.isActive(2f))
    }

    // ---- The aspect control ------------------------------------------------

    /**
     * Every shape has its own label, which is what makes the four states distinguishable.
     *
     * The chip was a bare icon with no label and no `active`, so 3:4, 4:5, 1:1 and 9:16 rendered
     * identically and the only feedback for a tap was a haptic.
     */
    @Test
    fun everyShotShapeHasItsOwnLabel() {
        val labels = ShotAspect.entries.map { aspect -> aspectChipOf(ALL_ASPECTS, aspect).label }

        assertEquals(listOf("3:4", "4:5", "1:1", "9:16"), labels)
        assertEquals("four shapes, four labels", 4, labels.toSet().size)
    }

    /** The chip says the choice is not applied yet rather than pretending it is. */
    @Test
    fun theChipAdmitsAChoiceTheCapturePathCannotApply() {
        val pending = aspectChipOf(ALL_ASPECTS, ShotAspect.RATIO_4_5, appliesToCapture = false)
        val applied = aspectChipOf(ALL_ASPECTS, ShotAspect.RATIO_4_5, appliesToCapture = true)

        assertEquals("4:5", pending.label)
        assertTrue(pending.pendingApplication)
        assertTrue(
            "the accessible name must state it: " + pending.description,
            pending.description.contains("full frame"),
        )
        assertFalse(applied.pendingApplication)
        assertFalse(
            "no caveat once the capture path honours it: " + applied.description,
            applied.description.contains("full frame"),
        )
    }

    /**
     * Only a deliberate, honoured choice is tinted.
     *
     * The default shape is not a choice, so it is drawn plain. A deliberate choice is tinted - but
     * only once the capture path honours it, because in this app the accent means "in effect": a
     * tinted chip beside a photo that is the whole sensor frame would be the same lie as an
     * unlabelled chip, in colour instead of in silence.
     */
    @Test
    fun onlyADeliberateChoiceThatIsHonouredIsHighlighted() {
        assertFalse(
            "the default is not a choice",
            aspectChipOf(ALL_ASPECTS, ShotAspect.RATIO_3_4, appliesToCapture = true).highlighted,
        )
        assertTrue(
            "a deliberate choice, honoured",
            aspectChipOf(ALL_ASPECTS, ShotAspect.RATIO_1_1, appliesToCapture = true).highlighted,
        )
        assertFalse(
            "a deliberate choice the capture cannot honour is not claimed as in effect",
            aspectChipOf(ALL_ASPECTS, ShotAspect.RATIO_1_1, appliesToCapture = false).highlighted,
        )
    }

    /** One shape is not a choice, so the control is not drawn at all. */
    @Test
    fun aLensWithOneShapeShowsNoAspectControl() {
        val squareOnly = listOf(ShotAspect.RATIO_1_1)

        assertFalse(aspectChipOf(squareOnly, ShotAspect.RATIO_1_1).visible)
        assertTrue(aspectChipOf(ALL_ASPECTS, ShotAspect.RATIO_3_4).visible)
    }

    /** Nothing known means no label, and a name that still says what the control is. */
    @Test
    fun anUnknownShapeHasNoLabelButStillAName() {
        val unknown = aspectChipOf(emptyList(), null)

        assertEquals(null, unknown.label)
        assertEquals("Aspect ratio", unknown.description)
    }

    // ---- Capabilities ------------------------------------------------------

    /**
     * A null capability report means "unknown", not "no second lens".
     *
     * `viewfinderCapabilitiesOf` returned the hardcoded `NothingKnown` for a null report, which
     * discards the caller's `canFlipLens` argument: a device whose probe failed lost the flip button
     * entirely - no selfie camera and no explanation. The lens count is the session's fact, and a
     * failed probe says nothing about it.
     */
    @Test
    fun aNullCapabilityReportStillCarriesTheSessionsLensCount() {
        assertTrue(
            "the session enumerated a second lens, so the button stays",
            viewfinderCapabilitiesOf(report = null, canFlipLens = true).canFlipLens,
        )
        assertFalse(
            "one lens stays one lens",
            viewfinderCapabilitiesOf(report = null, canFlipLens = false).canFlipLens,
        )
    }

    /** Everything the REPORT would have decided is still off when there is no report. */
    @Test
    fun aNullCapabilityReportStillDrawsNoUngatedControls() {
        val unknown = viewfinderCapabilitiesOf(report = null, canFlipLens = true)

        assertFalse("no flash toggle over a lens we know nothing about", unknown.hasFlash)
        assertTrue("no aspect chips", unknown.shotAspects.isEmpty())
        assertFalse("no pro panel", unknown.proAvailable)
        assertFalse("no zoom chips", unknown.canZoom)
        assertEquals(null, unknown.zoomLabel)
    }

    /** A real report still decides every other control, flip included. */
    @Test
    fun aRealReportKeepsItsOwnAnswersAndTheSessionsFlip() {
        val report = CameraCapabilities(
            hardwareLevel = "FULL",
            supportsRawCapture = true,
            supportsManualSensor = true,
            manualControlsHonest = true,
            isoRange = 50..6400,
            shutterRangeNs = 1_000L..500_000_000L,
            maxZoomRatio = 8f,
            flashAvailable = true,
            sensorJpegWidth = 4000,
            sensorJpegHeight = 3000,
        )

        val mapped = viewfinderCapabilitiesOf(report = report, canFlipLens = true)

        assertTrue(mapped.canFlipLens)
        assertTrue(mapped.hasFlash)
        assertTrue(mapped.shotAspects.isNotEmpty())
        assertEquals("8x", mapped.zoomLabel)
        assertEquals(
            "the ceiling is not the readout",
            "1x",
            zoomReadout(appliedRatio = 1f, range = 1f..8f),
        )
    }

    // ---- Failure copy ------------------------------------------------------

    /**
     * A failed lens flip says something different from a camera that would not open.
     *
     * The old panel said "Another app may be using it" for both, which is false after a flip: the
     * camera the user was looking through a second ago is still there, and it is the OTHER lens that
     * failed to bind.
     */
    @Test
    fun aFailedLensSwitchHasItsOwnCopy() {
        val flip = failureCopyOf(ViewfinderFailure.LensSwitchFailed, attempts = 0)
        val unavailable = failureCopyOf(ViewfinderFailure.CameraUnavailable, attempts = 0)

        assertNotEquals(flip.title, unavailable.title)
        assertNotEquals(flip.body, unavailable.body)
        assertFalse(
            "a flip failure is not another app holding the camera: " + flip.body,
            flip.body.contains("Another app may be using it"),
        )
        assertTrue("and it offers a way back: " + flip.body, flip.body.contains("Try again"))
    }

    /** Retrying is offered while it can plausibly help, and withdrawn once it cannot. */
    @Test
    fun retryIsWithdrawnAfterTheLimit() {
        assertTrue(failureCopyOf(ViewfinderFailure.CameraUnavailable, attempts = 0).retryOffered)
        assertTrue(
            failureCopyOf(ViewfinderFailure.CameraUnavailable, attempts = MaxCameraRetries - 1).retryOffered,
        )
        assertFalse(
            "the button that loops forever is gone",
            failureCopyOf(ViewfinderFailure.CameraUnavailable, attempts = MaxCameraRetries).retryOffered,
        )
        assertFalse(
            failureCopyOf(ViewfinderFailure.CameraUnavailable, attempts = MaxCameraRetries + 5).retryOffered,
        )
    }

    /**
     * A failed capture never puts a raw exception on screen.
     *
     * The old path was `throwable.message`, which showed `ImageCapture is not bound` to a user who
     * had just pressed the shutter.
     */
    @Test
    fun aFailedCaptureShowsCopyRatherThanTheException() {
        val thrown = IllegalStateException("ImageCapture is not bound")
        val message = captureFailureMessage(thrown)

        assertFalse("no internal type names: $message", message.contains("ImageCapture"))
        assertFalse("no class names: $message", message.contains("IllegalStateException"))
        assertTrue("it says what happened to the photo: $message", message.contains("photo"))
        assertTrue(message.isNotEmpty())
        assertEquals(
            "and the null case (a CaptureResult.Failure) has copy too",
            message,
            captureFailureMessage(null),
        )
    }

    private companion object {
        /** The four shapes in the order the chip row draws them. */
        val ALL_ASPECTS: List<ShotAspect> = listOf(
            ShotAspect.RATIO_3_4,
            ShotAspect.RATIO_4_5,
            ShotAspect.RATIO_1_1,
            ShotAspect.RATIO_9_16,
        )
    }
}
