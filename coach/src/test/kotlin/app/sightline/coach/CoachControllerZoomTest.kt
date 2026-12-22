package app.sightline.coach

import app.sightline.coach.guidance.GuidanceVerb
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * BLOCKER 1 and finding 8: what the coach believes about the lens.
 *
 * Blocker 1 is that the config was built from constants instead of from the
 * bound lens, so on a selfie camera - whose zoom range is 1.0..1.0 - every
 * `SetZoom` was clamped away, the subject never grew, the dwell never elapsed
 * and `Capture` could never fire. Finding 8 is the mirror image: the ratio the
 * lens GRANTED was never read back, so the readout described the request.
 *
 * Both are about the same rule: the lens is the authority on the lens.
 *
 * ## What the redesign changed here
 *
 * The zoom is no longer the mechanism that makes alignment possible, so blocker 1
 * cannot recur by the same route: the frame is a crop of the live view, alignment is
 * the frame's centre reaching the viewfinder's centre, and the one zoom that realises
 * the frame is fired on the edge into `ARMED`. Nothing waits for the lens to answer.
 * The tests below keep both subjects - "a fixed lens still takes the photo" and "the
 * readout is the lens's, not the request's" - and state them on the new rule.
 */
class CoachControllerZoomTest {

    /**
     * The config for a bound selfie lens must not claim a zoom range the lens
     * does not have.
     */
    @Test
    fun theConfigForASelfieLensClaimsNoZoomItDoesNotHave() {
        val config = CoachConfig.forBoundLens(
            canZoom = false,
            zoomRange = 1.0f..1.0f,
            isFrontFacing = true,
            viewAspect = 3f / 4f,
        )

        assertFalse("a 1.0..1.0 lens cannot zoom", config.zoomAvailable)
        assertEquals(1.0f, config.minZoom, 0.0001f)
        assertEquals(1.0f, config.maxZoom, 0.0001f)
        assertEquals(1.0f, config.initialZoom, 0.0001f)
        assertTrue(config.isFrontFacing)
    }

    /** A lens that reports a real range keeps it. */
    @Test
    fun theConfigForAZoomingLensKeepsItsRealRange() {
        val config = CoachConfig.forBoundLens(
            canZoom = true,
            zoomRange = 1.0f..4.0f,
            isFrontFacing = false,
            viewAspect = 3f / 4f,
        )

        assertTrue(config.zoomAvailable)
        assertEquals(1.0f, config.minZoom, 0.0001f)
        assertEquals(4.0f, config.maxZoom, 0.0001f)
    }

    /** No zoom state at all is not a licence to invent 1.0..8.0. */
    @Test
    fun aMissingZoomRangeIsTreatedAsNoZoom() {
        val config = CoachConfig.forBoundLens(
            canZoom = true,
            zoomRange = null,
            isFrontFacing = false,
            viewAspect = 3f / 4f,
        )

        assertFalse(config.zoomAvailable)
        assertEquals(1.0f, config.maxZoom, 0.0001f)
    }

    /**
     * BLOCKER 1, end to end: on a selfie lens the coach asks the user to PAN, not to
     * change distance, and the shutter does fire.
     *
     * WHAT IT PROVES NOW: the loop completes on a lens whose zoom range is 1.0..1.0.
     * The user pans until the recommended frame's centre is the viewfinder's centre,
     * the coach arms, asks for no zoom at all (there is no lens to realise the frame,
     * and the frame is realised in post instead), and takes exactly one photo.
     *
     * WHY THE OLD PREMISE WAS WRONG: the simulated user used to obey `STEP_CLOSER` and
     * walk until the subject filled the target box. Neither half exists any more: the
     * product never asks for distance, and "filling the box" is not what alignment
     * means. The failure the test was written for - a fixed lens whose every SetZoom was
     * clamped away, so the subject never grew, the dwell never elapsed and the shutter
     * could never fire - is now structurally impossible, because the shutter does not
     * depend on the lens moving at all. That is what this test pins.
     *
     * BUG IT WOULD CATCH: any regression that makes the shot wait on the lens, and a
     * `SetZoom` issued to a lens that cannot zoom.
     */
    @Test
    fun autoCaptureFiresOnALensThatCannotZoom() {
        val config = CoachConfig.forBoundLens(
            canZoom = false,
            zoomRange = 1.0f..1.0f,
            isFrontFacing = true,
            viewAspect = 3f / 4f,
        )
        val controller = CoachController(config)

        val scanScene = centredBox(SUBJECT_HEIGHT)
        controller.onFrame(frameAt(0L), scanScene)
        // The target in FRAME space, and the pose the user has to walk to: the frame
        // is a crop of the live view, so it is reached by panning, not by closing in.
        val target = scannedTarget(controller)
        controller.anchorOnScanScene(scanScene, 1L)
        val walked = walkedToCentre(target, scanScene)

        var photos = 0
        var zoomCommands = 0
        var timestamp = 10L

        repeat(90) {
            for (command in controller.onFrame(frameAt(timestamp), walked)) {
                when (command) {
                    is CoachCommand.SetZoom -> zoomCommands++
                    CoachCommand.Capture -> photos++
                    CoachCommand.ClearGuidance,
                    CoachCommand.HapticTick,
                    is CoachCommand.Instruction,
                    is CoachCommand.ShowTarget -> Unit
                }
            }
            timestamp += FRAME_MS
        }

        assertEquals(
            "a lens that cannot zoom must never be asked for a ratio",
            0,
            zoomCommands,
        )
        assertEquals(
            "auto-capture must fire exactly once on the selfie lens",
            1,
            photos,
        )
        assertEquals(1.0f, controller.snapshot().zoomRatio, 0.0001f)
    }

    /**
     * THE ZOOM GATE ITSELF, PROVEN - the mutant the audit found alive.
     *
     * Replacing `if (!config.zoomAvailable) return null` in
     * [CoachController.frameRealisingZoom] with `if (false) return null` left all 188
     * coach tests green, because the only test that covered the gate was the
     * `@Ignore`-without-`@Test` method above.
     *
     * WHY THIS TEST AND NOT THAT ONE: on a lens built by
     * [CoachConfig.forBoundLens] with `canZoom = false`, the range is 1.0..1.0, so a
     * request that slipped past the gate would be clamped back to the ratio the lens is
     * already at and the controller would return null for a second, wrong reason - the
     * mutant survives even a fixed end-to-end test. This config keeps a real 1.0..8.0
     * range (what a device's CameraCharacteristics reports) while saying the lens cannot
     * zoom (what its own canZoom flag reports), so the gate is the ONLY thing standing
     * between the frame's realising ratio and a [CoachCommand.SetZoom] the lens will
     * ignore.
     *
     * WHAT IT PROVES NOW: the scene is walked to the centre, so it really does arm and
     * really would be realised by a zoom - and the gate is what stops it. The advice the
     * user gets is a walk instruction, never a distance one.
     *
     * BUG IT WOULD CATCH: deleting the `zoomAvailable` gate. The coach would ask a
     * fixed-focus lens for a ratio the lens clamps away, and the readout would claim a
     * zoom the picture does not have.
     */
    @Test
    fun aLensThatCannotZoomIsNeverAskedForARatioEvenWithAUsableRange() {
        val config = CoachConfig(zoomAvailable = false, minZoom = 1f, maxZoom = 8f)
        val controller = CoachController(config)

        val scanScene = centredBox(SUBJECT_HEIGHT)
        controller.onFrame(frameAt(0L), scanScene)
        val target = scannedTarget(controller)
        controller.anchorOnScanScene(scanScene, 1L)
        // The pose that centres the frame, so the scene arms and the zoom rule is
        // reached rather than never being asked.
        val walked = walkedToCentre(target, scanScene)

        var zoomCommands = 0
        var walkInstructions = 0
        var distanceInstructions = 0
        var armedFrames = 0
        var timestamp = 10L
        repeat(60) {
            for (command in controller.onFrame(frameAt(timestamp), walked)) {
                when (command) {
                    is CoachCommand.SetZoom -> zoomCommands++
                    is CoachCommand.Instruction -> {
                        if (command.verb in WALK_VERBS) walkInstructions++
                        if (command.verb in DISTANCE_VERBS) distanceInstructions++
                    }
                    CoachCommand.Capture,
                    CoachCommand.ClearGuidance,
                    CoachCommand.HapticTick,
                    is CoachCommand.ShowTarget -> Unit
                }
            }
            if (controller.mode == CoachMode.ARMED) armedFrames++
            timestamp += FRAME_MS
        }

        assertEquals(
            "a lens whose canZoom is false must never be asked for a ratio",
            0,
            zoomCommands,
        )
        assertEquals(
            "and no distance advice may be offered instead",
            0,
            distanceInstructions,
        )
        assertTrue("the scene must be coached, saw $walkInstructions", walkInstructions >= 1)
        assertTrue("the fixture must reach the zoom rule, or it proves nothing", armedFrames >= 1)
        assertEquals("the reported zoom must not move", 1.0f, controller.snapshot().zoomRatio, 0.0001f)
    }

    /**
     * The blocker-1 reproduction, inverted: the hardcoded config DOES capture on a lens
     * that clamps every ratio to 1.0.
     *
     * WHAT IT PROVES NOW: the shutter does not wait on the lens. The frame-realising
     * zoom is requested once, the lens clamps it to 1.0, the readout honestly reports
     * 1.0 - and the photo is still taken. The frame that could not be realised optically
     * is realised in post instead, which is the product's answer for a lens that cannot
     * move.
     *
     * WHY THE OLD PREMISE WAS WRONG: this test pinned the OLD bug as a reproduction -
     * "the config the old `newController()` built for every lens never produces a photo
     * on a lens that clamps every ratio to 1.0", with the assertion `zoomCommands > 0`
     * and `photos == 0`. The redesign removes the mechanism that caused it: the dwell no
     * longer depends on the subject growing, because the subject's size is not part of
     * alignment at all. Keeping the old assertion would now pin a defect that no longer
     * exists and would fail the moment someone fixed it - so the test is re-pointed at
     * the behaviour that replaced it.
     *
     * BUG IT WOULD CATCH: a capture path that gates the shutter on the lens having moved
     * (blocker 1 returning), and a readout that reports the request rather than the
     * granted ratio.
     */
    @Test
    fun theHardcodedConfigStillCapturesOnALensThatClampsEveryRatio() {
        val hardcoded = CoachConfig(
            enableAutoZoom = true,
            enableAutoCapture = true,
            zoomAvailable = true,
            isFrontFacing = true,
            viewAspect = 3f / 4f,
            sensorAspect = 3f / 4f,
            sensorOrientationDegrees = 0,
            displayRotationDegrees = 0,
        )
        val controller = CoachController(hardcoded)

        val scanScene = centredBox(SUBJECT_HEIGHT)
        controller.onFrame(frameAt(0L), scanScene)
        val target = scannedTarget(controller)
        controller.anchorOnScanScene(scanScene, 1L)
        val walked = walkedToCentre(target, scanScene)

        val lens = FakeLens(min = 1.0f, max = 1.0f)
        var photos = 0
        var zoomCommands = 0
        var timestamp = 10L

        repeat(90) {
            for (command in controller.onFrame(frameAt(timestamp), walked)) {
                when (command) {
                    is CoachCommand.SetZoom -> {
                        zoomCommands++
                        controller.onZoomApplied(lens.apply(command.ratio))
                    }

                    CoachCommand.Capture -> photos++
                    CoachCommand.ClearGuidance,
                    CoachCommand.HapticTick,
                    is CoachCommand.Instruction,
                    is CoachCommand.ShowTarget -> Unit
                }
            }
            timestamp += FRAME_MS
        }

        assertEquals("the frame is realised by one request, not a ladder", 1, zoomCommands)
        assertEquals("a lens that grants nothing must not stop the shot", 1, photos)
        assertEquals(
            "the readout reports what the lens granted, not what was asked",
            lens.ratio,
            controller.snapshot().zoomRatio,
            0.0001f,
        )
    }

    /**
     * FINDING 8. The ratio the lens GRANTED is the one the coach reports, and the frame
     * is asked for exactly once, so a lens that refuses is never asked again.
     *
     * The lens here over-promised: the config says 1..4 and the device grants 1.0 for
     * every request, which is exactly what a hardcoded range produces on real hardware.
     *
     * WHY THIS TEST NEEDED REPAIR TWICE: its last assertion used to compare the snapshot
     * against the literal 1.0f, one line after comparing the same snapshot against
     * `lens.ratio`, which [FakeLens] initialises to its own minimum - a constant asserted
     * against a constant it had just been equated to. And its fixture made the subject
     * "3.75x too small", which under this contract is not an error at all: the scene never
     * armed, so the zoom rule was never reached and the count was zero for the wrong
     * reason. Both are fixed: the user walks the frame to the centre so the rule really
     * fires, and the two assertions pin the request and the report apart.
     *
     * WHAT IT PROVES NOW: exactly one request, at a ratio above 1.0, and a report that is
     * the lens's answer rather than the request.
     *
     * BUG IT WOULD CATCH: reporting the requested ratio instead of the applied one (the
     * pre-fix readout), which shows "2.0x" for a lens that is still at 1.0x; and a
     * second request to a lens that has already refused.
     */
    @Test
    fun aLensThatRefusesTheStepStopsBeingAskedAndTheReadoutTellsTheTruth() {
        val config = CoachConfig.forBoundLens(
            canZoom = true,
            zoomRange = 1.0f..4.0f,
            isFrontFacing = false,
            viewAspect = 3f / 4f,
        )
        val controller = CoachController(config)
        val lens = FakeLens(min = 1.0f, max = 1.0f)

        val scanScene = centredBox(SUBJECT_HEIGHT)
        controller.onFrame(frameAt(0L), scanScene)
        val target = scannedTarget(controller)
        controller.anchorOnScanScene(scanScene, 1L)
        val walked = walkedToCentre(target, scanScene)

        var zoomCommands = 0
        var requested = 0f
        var reportedBeforeTheLensAnswered = 0f
        var timestamp = 10L
        repeat(90) {
            for (command in controller.onFrame(frameAt(timestamp), walked)) {
                if (command is CoachCommand.SetZoom) {
                    zoomCommands++
                    requested = command.ratio
                    // The readout at the instant of the request. The lens has not
                    // answered yet, so the honest number is still the one it is at.
                    reportedBeforeTheLensAnswered = controller.snapshot().zoomRatio
                    controller.onZoomApplied(lens.apply(command.ratio))
                }
            }
            timestamp += FRAME_MS
        }

        assertEquals(
            "a lens that grants nothing must stop being asked",
            1,
            zoomCommands,
        )
        assertTrue(
            "the controller must have asked for a real step, not a no-op, was $requested",
            requested > 1f,
        )
        assertEquals(
            "the readout must not claim the request before the lens has answered",
            1.0f,
            reportedBeforeTheLensAnswered,
            0.0001f,
        )
        assertNotEquals(
            "reporting the request would claim a zoom the picture does not have",
            requested,
            controller.snapshot().zoomRatio,
            0.0001f,
        )
        assertEquals(
            "the reported zoom is the lens's, not the request's",
            lens.ratio,
            controller.snapshot().zoomRatio,
            0.0001f,
        )
    }

    /** A lens with a real range is reported at the ratio it actually reached. */
    @Test
    fun theReportedZoomIsTheAppliedRatio() {
        val controller = CoachController(CoachConfig(zoomAvailable = true, minZoom = 1f, maxZoom = 8f))
        controller.onZoomApplied(2.5f)

        assertEquals(2.5f, controller.snapshot().zoomRatio, 0.0001f)
    }

    /** A meaningless measurement must not move the bookkeeping. */
    @Test
    fun anInvalidAppliedRatioIsIgnored() {
        val controller = CoachController(CoachConfig())
        controller.onZoomApplied(Float.NaN)
        controller.onZoomApplied(0f)
        controller.onZoomApplied(-2f)

        assertEquals(1f, controller.snapshot().zoomRatio, 0.0001f)
    }

    /** A device lens that clamps every request to its own range. */
    private class FakeLens(private val min: Float, private val max: Float) {

        var ratio: Float = min
            private set

        fun apply(requested: Float): Float {
            ratio = requested.coerceIn(min, max)
            return ratio
        }
    }

    private companion object {
        /** Height of the synthetic subject. */
        const val SUBJECT_HEIGHT = 0.2f

        /** One frame interval at 30 fps. */
        const val FRAME_MS = 33L

        /**
         * The verbs that move the phone, which are the only advice the product gives.
         *
         * `STEP_CLOSER` and `STEP_BACK` are unreachable now, so "the coach is still
         * helping" has to be asserted on the verbs that remain.
         */
        val WALK_VERBS: Set<GuidanceVerb> = setOf(
            GuidanceVerb.MOVE_LEFT,
            GuidanceVerb.MOVE_RIGHT,
            GuidanceVerb.MOVE_UP,
            GuidanceVerb.MOVE_DOWN,
            GuidanceVerb.HOLD_STILL,
            GuidanceVerb.ALIGNED,
        )

        /**
         * The distance and lens verbs, which nothing may emit any more.
         *
         * The enum cases stay so an exhaustive `when` still compiles; the user can be
         * against a wall or on a cliff edge, so the app does not ask them to move.
         */
        val DISTANCE_VERBS: Set<GuidanceVerb> = setOf(
            GuidanceVerb.ZOOM_IN,
            GuidanceVerb.ZOOM_OUT,
            GuidanceVerb.STEP_CLOSER,
            GuidanceVerb.STEP_BACK,
        )
    }
}
