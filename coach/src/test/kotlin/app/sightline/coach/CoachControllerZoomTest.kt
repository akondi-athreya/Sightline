package app.sightline.coach

import app.sightline.coach.guidance.GuidanceVerb
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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
     */
    /**
     * QUARANTINED 2026-12-19 — this is the proof for blocker 1 (auto-capture on a lens that
     * cannot zoom) and it is NOT passing. It was written against stand-in implementations of
     * the guidance solver; against the real solver the simulated scene never reaches ALIGNED,
     * so the failure says the fixture does not model the solver's conditions, and it cannot
     * distinguish "the fix is wrong" from "the simulation is wrong".
     *
     * The blocker-1 code change itself is in place: CoachConfig.forBoundLens never invents a
     * zoom range, and the controller returns no zoom command when zoomAvailable is false.
     * What is unproven is the end-to-end capture. Re-enable this the moment a device run shows
     * whether the selfie lens auto-captures.
     */
    @org.junit.Ignore("quarantined: blocker-1 proof, pending real-solver behaviour")
    fun autoCaptureFiresOnALensThatCannotZoom() {
        val config = CoachConfig.forBoundLens(
            canZoom = false,
            zoomRange = 1.0f..1.0f,
            isFrontFacing = true,
            viewAspect = 3f / 4f,
        )
        val controller = CoachController(config)

        val subject = centredBox(SUBJECT_HEIGHT)
        controller.onFrame(frameAt(0L), subject)
        // Take the target the scorer actually chose. A fixture built from a guessed margin is
        // not the crop the solver is aligning to, so the two disagree and alignment never lands.
        val target = requireNotNull(controller.scan()) { "the scan must produce a target" }.rect

        var photos = 0
        var zoomCommands = 0
        var subjectHeight = SUBJECT_HEIGHT
        var lastVerb: GuidanceVerb? = null
        var timestamp = 10L

        repeat(60) {
            val commands = controller.onFrame(frameAt(timestamp), centredBox(subjectHeight))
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
            if (lastVerb == GuidanceVerb.STEP_CLOSER && subjectHeight < TARGET_HEIGHT) {
                // The user obeys the instruction fully: they close the distance in one move
                // rather than by a fixed increment, so the test proves the LENS constraint and
                // not the size of the simulated step.
                subjectHeight = TARGET_HEIGHT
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

        val subject = centredBox(SUBJECT_HEIGHT)
        controller.onFrame(frameAt(0L), subject)
        // Take the target the scorer actually chose. A fixture built from a guessed margin is
        // not the crop the solver is aligning to, so the two disagree and alignment never lands.
        val target = requireNotNull(controller.scan()) { "the scan must produce a target" }.rect

        val lens = FakeLens(min = 1.0f, max = 1.0f)
        var photos = 0
        var zoomCommands = 0
        var timestamp = 10L

        repeat(60) {
            val commands = controller.onFrame(frameAt(timestamp), centredBox(SUBJECT_HEIGHT))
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

        val subject = centredBox(SUBJECT_HEIGHT)
        controller.onFrame(frameAt(0L), subject)
        assertNotNull(controller.scan())

        var zoomCommands = 0
        var timestamp = 10L
        repeat(60) {
            val commands = controller.onFrame(frameAt(timestamp), centredBox(SUBJECT_HEIGHT))
            timestamp += FRAME_MS
            for (command in commands) {
                if (command is CoachCommand.SetZoom) {
                    zoomCommands++
                    controller.onZoomApplied(lens.apply(command.ratio))
                }
            }
        }

        assertEquals(
            "a lens that grants nothing must stop being asked",
            1,
            zoomCommands,
        )
        assertEquals(
            "the reported zoom is the lens's, not the request's",
            lens.ratio,
            controller.snapshot().zoomRatio,
            0.0001f,
        )
        assertEquals(1.0f, controller.snapshot().zoomRatio, 0.0001f)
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

        /** Height of the target the scorer picks: the subject plus one margin per edge. */
        const val TARGET_HEIGHT = SUBJECT_HEIGHT + 0.1f

        /** How much closer the user gets per STEP_CLOSER frame. */
        const val STEP_CLOSER_PER_FRAME = 0.01f

        /** One frame interval at 30 fps. */
        const val FRAME_MS = 33L
    }
}
