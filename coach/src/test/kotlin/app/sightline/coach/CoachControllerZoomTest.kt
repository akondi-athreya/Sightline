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
     * BLOCKER 1, end to end: on a selfie lens the coach asks the user to walk,
     * not to zoom, and the shutter does fire.
     *
     * WHY THIS TEST COULD NOT FAIL BEFORE: it carried `@org.junit.Ignore` with no
     * `@Test`, so JUnit 4 never collected it - the audit found the class reported
     * seven tests, not eight, and the blocker-1 proof simply did not exist. Two
     * fixture bugs hid behind the quarantine note. First, the detection fed back
     * in was the rect from `scan()`, which is SCREEN space, not the FRAME space `onFrame`
     * reads. Second, the fixture's TARGET_HEIGHT was the guessed constant 0.30, but the
     * scorer's crop for a centred 0.2-tall subject in a 4:3 buffer is about 0.75
     * tall (a 9:16 thirds crop), so the simulated user "walked closer" to a size
     * the solver still read as 2.5x too small and the loop could never align.
     * Both are fixed here: the target is read from the controller's own snapshot
     * and the simulated subject is sized and centred from it.
     *
     * BUG IT WOULD CATCH: any regression that stops the shutter firing on a lens
     * that cannot zoom - the exact symptom of blocker 1, where every SetZoom was
     * clamped away by a fixed lens, the subject never grew and the dwell never
     * elapsed.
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

        controller.onFrame(frameAt(0L), centredBox(SUBJECT_HEIGHT))
        // The target in FRAME space, and the size the user has to fill. Reading it
        // from the controller instead of guessing a margin is what makes the
        // simulated user converge on the crop the solver is actually aligning to.
        val target = scannedTarget(controller)

        var photos = 0
        var zoomCommands = 0
        var subjectHeight = SUBJECT_HEIGHT
        var lastVerb: GuidanceVerb? = null
        var timestamp = 10L

        repeat(60) {
            val commands = controller.onFrame(frameAt(timestamp), subjectOfSize(target, subjectHeight))
            timestamp += FRAME_MS
            for (command in commands) {
                when (command) {
                    is CoachCommand.SetZoom -> zoomCommands++
                    CoachCommand.Capture -> photos++
                    is CoachCommand.Instruction -> lastVerb = command.verb
                    CoachCommand.ClearGuidance,
                    CoachCommand.HapticTick,
                    is CoachCommand.ShowTarget -> Unit
                }
            }
            // The user acts on the one instruction a fixed lens can give.
            if (lastVerb == GuidanceVerb.STEP_CLOSER && subjectHeight < target.height) {
                // The user obeys the instruction fully: they close the distance in one move
                // rather than by a fixed increment, so the test proves the LENS constraint and
                // not the size of the simulated step.
                subjectHeight = target.height
            }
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
     * [CoachController.nextZoomCommand] with `if (false) return null` left all 188
     * coach tests green, because the only test that covered the gate was the
     * `@Ignore`-without-`@Test` method above.
     *
     * WHY THIS TEST AND NOT THAT ONE: on a lens built by
     * [CoachConfig.forBoundLens] with `canZoom = false`, the range is 1.0..1.0, so
     * a request that slipped past the gate would be clamped back to the ratio the
     * lens is already at and the controller would return null for a second, wrong
     * reason - the mutant survives even a fixed end-to-end test. This config keeps
     * a real 1.0..8.0 range (what a device's CameraCharacteristics reports) while
     * saying the lens cannot zoom (what its own canZoom flag reports), so the gate
     * is the ONLY thing standing between the solver's "too small" and a
     * [CoachCommand.SetZoom] the lens will ignore.
     *
     * BUG IT WOULD CATCH: deleting the `zoomAvailable` gate. The coach would ask a
     * fixed-focus lens for a ratio on every rate-limit window, the lens would clamp
     * it away, the subject would never grow and the dwell would never elapse -
     * auto-capture dead on the selfie lens, with the readout claiming a zoom the
     * picture does not have.
     */
    @Test
    fun aLensThatCannotZoomIsNeverAskedForARatioEvenWithAUsableRange() {
        val config = CoachConfig(zoomAvailable = false, minZoom = 1f, maxZoom = 8f)
        val controller = CoachController(config)

        controller.onFrame(frameAt(0L), centredBox(SUBJECT_HEIGHT))
        val target = scannedTarget(controller)
        // 3x too small, forever: the solver wants a zoom on every frame.
        val subject = subjectOfSize(target, target.height / 3f)

        var zoomCommands = 0
        var stepCloser = 0
        var timestamp = 10L
        repeat(40) {
            for (command in controller.onFrame(frameAt(timestamp), subject)) {
                when (command) {
                    is CoachCommand.SetZoom -> zoomCommands++
                    is CoachCommand.Instruction -> {
                        if (command.verb == GuidanceVerb.STEP_CLOSER) stepCloser++
                    }

                    CoachCommand.Capture,
                    CoachCommand.ClearGuidance,
                    CoachCommand.HapticTick,
                    is CoachCommand.ShowTarget -> Unit
                }
            }
            timestamp += FRAME_MS
        }

        assertEquals(
            "a lens whose canZoom is false must never be asked for a ratio",
            0,
            zoomCommands,
        )
        assertTrue(
            "the walk instruction must be the advice instead of a zoom",
            stepCloser >= 1,
        )
        assertEquals("the reported zoom must not move", 1.0f, controller.snapshot().zoomRatio, 0.0001f)
    }

    /**
     * The bug this fix removes, kept as a reproduction: the config the old
     * `newController()` built for EVERY lens never produces a photo on a lens
     * that clamps every ratio to 1.0.
     */
    @Test
    fun theHardcodedConfigNeverCapturesOnALensThatCannotZoom() {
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

        controller.onFrame(frameAt(0L), centredBox(SUBJECT_HEIGHT))
        // The target in FRAME space, and a subject centred on it: the only thing
        // keeping this scene from aligning is its size, which is the point.
        val target = scannedTarget(controller)
        val subject = subjectOfSize(target, SUBJECT_HEIGHT)

        val lens = FakeLens(min = 1.0f, max = 1.0f)
        var photos = 0
        var zoomCommands = 0
        var timestamp = 10L

        repeat(60) {
            val commands = controller.onFrame(frameAt(timestamp), subject)
            timestamp += FRAME_MS
            for (command in commands) {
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
        }

        assertTrue("the old config does ask for a zoom", zoomCommands > 0)
        assertEquals("the old config never takes the photo", 0, photos)
        assertEquals(1.0f, controller.snapshot().zoomRatio, 0.0001f)
    }

    /**
     * FINDING 8. The ratio the lens GRANTED is the one the coach reports, and a
     * lens that refuses a step stops being asked for it.
     *
     * The lens here over-promised: the config says 1..4 and the device grants
     * 1.0 for every request, which is exactly what a hardcoded range produces on
     * real hardware.
     *
     * WHY THIS TEST NEEDED REPAIR: its last assertion compared the snapshot against
     * the literal 1.0f, one line after comparing the same snapshot against
     * `lens.ratio`, which [FakeLens] initialises to its own minimum - a constant
     * asserted against a constant it had just been equated to. It could not fail,
     * and in particular it could not tell the lens's ratio from the requested one,
     * which is the whole of finding 8. The assertions now pin the two apart: the
     * request must be a real step above 1.0 and the report must NOT be that
     * request.
     *
     * BUG IT WOULD CATCH: reporting the requested ratio instead of the applied one
     * (the pre-fix readout), which shows "2.0x" for a lens that is still at 1.0x and
     * makes the next step be computed from a zoom the picture does not have.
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

        controller.onFrame(frameAt(0L), centredBox(SUBJECT_HEIGHT))
        val target = scannedTarget(controller)
        // 3.75x too small on every frame: the solver keeps asking for a zoom the
        // lens cannot grant.
        val subject = subjectOfSize(target, SUBJECT_HEIGHT)

        var zoomCommands = 0
        var requested = 0f
        var timestamp = 10L
        repeat(60) {
            val commands = controller.onFrame(frameAt(timestamp), subject)
            timestamp += FRAME_MS
            for (command in commands) {
                if (command is CoachCommand.SetZoom) {
                    zoomCommands++
                    requested = command.ratio
                    controller.onZoomApplied(lens.apply(command.ratio))
                }
            }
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
    }
}
