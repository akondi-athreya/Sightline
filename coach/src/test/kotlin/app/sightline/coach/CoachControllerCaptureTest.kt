package app.sightline.coach

import app.sightline.coach.detect.DetectRect
import app.sightline.coach.guidance.GuidanceVerb
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The capture lifecycle: who spends the exactly-once latch, and what the coach
 * does afterwards.
 *
 * These are the audit's blockers 2 and findings 4 and 14, plus the lost scan of
 * finding 5. Every one of them is a user-visible failure - a photo nobody asked
 * for, guidance toward a shutter that cannot fire, a caption that never comes
 * back, a tap that does nothing - so every one of them is pinned here.
 */
class CoachControllerCaptureTest {

    /**
     * BLOCKER 2. A manual press is a capture for this target and must spend the
     * latch, not just the mode.
     */
    @Test
    fun aManualShutterPressSpendsTheCaptureLatch() {
        val controller = CoachController(CoachConfig())
        controller.onFrame(frameAt(0L), centredBox(SUBJECT_HEIGHT))
        assertNotNull("the scan needs a measured scene to score", controller.scan())
        assertTrue("nothing is captured before the press", controller.snapshot().canCapture)

        controller.onCaptureStarted()

        assertTrue(
            "a manual press is a capture for this target, so the latch must be spent",
            controller.snapshot().captureEmitted,
        )
        assertFalse(
            "the ring must not claim the shot can still be taken",
            controller.snapshot().canCapture,
        )
    }

    /**
     * BLOCKER 2, end to end: one composition, one photo.
     *
     * The user presses the shutter while the framing is good but the dwell has
     * not expired. Afterwards the app must not take a second photo of the same
     * composition on its own.
     *
     * WHY THE FIXTURE CHANGED: "aligned" is no longer "the subject equals the target box".
     * The recommended frame is a crop of the live view and it rides the scene, so
     * alignment is the frame's centre reaching the viewfinder's centre - a pose the user
     * reaches by PANNING. The old fixture fed the scanned target back in as the detection,
     * which under this contract makes that box its own anchor and leaves the frame
     * wherever the crop was chosen, so `ARMED` was unreachable and the control run below
     * could not capture at all. [walkedToCentre] is the pose the coach actually asks for.
     *
     * A control run proves the same scene DOES capture when nobody presses the shutter -
     * so the zero below is the latch working, not an unreachable scene.
     *
     * BUG IT WOULD CATCH: dropping `captureEmitted = true` from
     * [CoachController.onCaptureStarted]. The manual press would stop spending the
     * latch, the dwell would expire a few frames later and the coach would take a
     * second photo of the composition the user had just shot.
     */
    @Test
    fun aManualPressThenThirtyAlignedFramesTakesExactlyOnePhoto() {
        val subject = centredBox(SUBJECT_HEIGHT)

        // Control: the same scene with nobody pressing the shutter captures once,
        // so the scene is known to be capable of reaching the shutter at all.
        val control = CoachController(CoachConfig())
        control.onFrame(frameAt(0L), subject)
        val controlTarget = scannedTarget(control)
        control.anchorOnScanScene(subject, 1L)
        val controlWalked = walkedToCentre(controlTarget, subject)
        var controlCaptures = 0
        repeat(30) { index ->
            controlCaptures += capturesOf(
                control.onFrame(frameAt(10L + index * FRAME_MS), controlWalked),
            )
        }
        assertEquals("the fixture must be able to reach the shutter at all", 1, controlCaptures)

        val controller = CoachController(CoachConfig())
        controller.onFrame(frameAt(0L), subject)
        // The target in FRAME space: the space a detection arrives in.
        val target = scannedTarget(controller)
        controller.anchorOnScanScene(subject, 1L)
        val walked = walkedToCentre(target, subject)

        // Three frames of the pose the coach asked for: the framing is inside
        // tolerance, the dwell is not spent.
        repeat(3) { index -> controller.onFrame(frameAt(10L + index * FRAME_MS), walked) }
        assertTrue("the framing must be good enough to press on", controller.snapshot().canCapture)
        assertFalse("the dwell must not have fired on its own yet", controller.snapshot().captureEmitted)

        // The user presses the shutter. That photo belongs to the presenter, not to
        // the coach, so it is counted here and never appears as a Capture command.
        controller.onCaptureStarted()
        controller.onCaptureFinished()
        assertTrue(
            "a manual press is a capture for this target, so the latch must be spent",
            controller.snapshot().captureEmitted,
        )

        var autoCaptures = 0
        repeat(30) { index ->
            autoCaptures += capturesOf(controller.onFrame(frameAt(1_000L + index * FRAME_MS), walked))
        }

        assertEquals("one composition, one photo", 0, autoCaptures)
    }

    /**
     * FINDING 4. After a capture the coach must go quiet, not guide the user
     * toward a shutter whose latch is already spent.
     *
     * WHY THE FIXTURE CHANGED: this used to feed the target box back in as the subject, which
     * under the anchor rule leaves the frame exactly where the crop was chosen - so the solver
     * never aligned and the shutter never fired, and the test could not reach the state it is
     * about. The user now pans to the pose that centres the frame ([walkedToCentre]), which is
     * the only way the loop arms at all.
     *
     * BUG IT WOULD CATCH: deleting `pausedAfterCapture = true` from
     * [CoachController.onCaptureFinished]. The controller would return to WATCHING
     * and then re-enter GUIDING on the next frame against a target whose latch is
     * spent: captions, zoom and re-arming would all resume and walk the user back
     * into alignment for a photo that can never be taken.
     */
    @Test
    fun guidanceDoesNotResumeAfterACapture() {
        val controller = CoachController(CoachConfig())
        val subject = centredBox(SUBJECT_HEIGHT)
        controller.onFrame(frameAt(0L), subject)
        // The target in FRAME space: the space a detection arrives in.
        val target = scannedTarget(controller)
        controller.anchorOnScanScene(subject, 1L)
        val walked = walkedToCentre(target, subject)

        var fired = 0
        var timestamp = 10L
        while (fired == 0 && timestamp < 5_000L) {
            fired += capturesOf(controller.onFrame(frameAt(timestamp), walked))
            timestamp += FRAME_MS
        }
        assertEquals("the automatic shutter fires once on a settled scene", 1, fired)
        assertEquals(CoachMode.CAPTURING, controller.mode)

        controller.onCaptureFinished()

        assertEquals(CoachMode.WATCHING, controller.mode)
        assertNotNull(
            "the bracket stays up as a record of where the shot was taken",
            controller.snapshot().targetFrame,
        )
        assertFalse(controller.snapshot().canCapture)

        val afterwards = ArrayList<CoachCommand>()
        repeat(30) { index ->
            afterwards.addAll(controller.onFrame(frameAt(6_000L + index * FRAME_MS), target))
        }

        assertTrue(
            "no caption may come back over a spent latch",
            afterwards.none { command -> command is CoachCommand.Instruction },
        )
        assertTrue(
            "the zoom must not resume",
            afterwards.none { command -> command is CoachCommand.SetZoom },
        )
        assertTrue(
            "the ring must not re-arm",
            afterwards.none { command -> command == CoachCommand.HapticTick },
        )
        assertTrue(
            "no second photo",
            afterwards.none { command -> command == CoachCommand.Capture },
        )
        assertEquals(CoachMode.WATCHING, controller.mode)
    }

    /**
     * FINDING 5. A scan that shares its frame with an exit must not be dropped:
     * the exit is applied first, and the scan still finds the scene the last
     * frame measured.
     */
    @Test
    fun aScanThatSharesItsFrameWithAnExitIsNotLost() {
        val controller = CoachController(CoachConfig())
        controller.onFrame(frameAt(0L), centredBox(SUBJECT_HEIGHT))

        // A fast double tap on the sparkle: exit, then scan, drained together.
        controller.reset()
        val shown = controller.scan()

        assertNotNull("the scan after an exit must not be swallowed", shown)
        assertEquals(CoachMode.WATCHING, controller.mode)
        assertNotNull(controller.snapshot().targetFrame)
    }

    /**
     * FINDING 14. A re-scan must re-announce its caption even when the verb has
     * not changed, or the user gets a bracket and silence.
     *
     * WHAT IT PROVES NOW, in two phases:
     *
     * 1. The coach is already saying "pan" when the user taps the sparkle again. The
     *    re-scan picks the same frame for the same scene, so the advice is the SAME
     *    verb - and it must be announced again, because the bracket has been redrawn
     *    and a caption that never changed is a caption that was never re-sent.
     * 2. Once the frame has been walked to the centre and the coach is claiming
     *    ALIGNED, a further re-scan must NOT start by claiming ALIGNED: the solver was
     *    reset, and nothing has measured the new framing yet.
     *
     * WHY THE OLD PREMISE WAS WRONG: the old fixture fed the target box back in as the
     * detection and expected ALIGNED within ten frames. Under the anchor rule that pose
     * holds the frame exactly where the crop was chosen - 0.553, 0.625 for this fixture -
     * so the coach was still saying MOVE_UP when the test asked for ALIGNED, and neither
     * phase was reachable.
     *
     * WHY THE SUBJECT IS OFF-CENTRE: phase 1 needs a scene the coach is stably unhappy
     * with, or "the verb has not changed" is not a state the scene ever holds. A subject
     * in the middle of the frame gets a frame whose centre is inside the solver's dead
     * band, so the caption moves on to ALIGNED within the first few frames and the second
     * instruction counted below would be a genuine change, not a re-send. A subject left
     * of centre puts the frame far enough off the viewfinder centre that MOVE_RIGHT is
     * the honest, unchanging advice - and the frame is still reached by panning, which is
     * what phase 2 needs.
     *
     * BUG IT WOULD CATCH: two separate regressions.
     * (a) A re-scan that does not reset the solver - the alignment latch would be
     * inherited from the previous composition, and the first caption after the tap would
     * claim ALIGNED for a framing nothing has measured yet.
     * (b) A re-scan that leaves `lastInstructionVerb` set - a caption for the verb
     * already on screen would never be sent, so the redrawn bracket sits over silence.
     */
    @Test
    fun aRescanShowsTheCaptionAgainEvenWhenTheVerbIsUnchanged() {
        val controller = CoachController(CoachConfig(enableAutoCapture = false))
        val scanScene = OFF_CENTRE_SCENE
        controller.onFrame(frameAt(0L), scanScene)
        val target = scannedTarget(controller)

        // Phase 1: the first frame of the session is the anchor, and the frame the scan
        // chose sits off the viewfinder centre, so the advice is about position.
        val beforeTap = ArrayList<CoachCommand>()
        beforeTap.addAll(controller.onFrame(frameAt(1L), scanScene))
        val firstVerb = beforeTap.filterIsInstance<CoachCommand.Instruction>().first().verb
        assertNotEquals(
            "the fixture must start with a positional instruction, or it proves nothing",
            GuidanceVerb.ALIGNED,
            firstVerb,
        )
        repeat(6) { index ->
            beforeTap.addAll(controller.onFrame(frameAt(10L + index * FRAME_MS), scanScene))
        }
        assertEquals(
            "the same verb must not be re-sent while nothing changes",
            1,
            beforeTap.filterIsInstance<CoachCommand.Instruction>().size,
        )

        // A second tap on the sparkle re-scans the same scene, so the same frame is
        // chosen and the advice is the same verb - which must still be re-announced.
        requireNotNull(controller.scan()) { "the re-scan must produce a target" }
        val afterTap = controller.onFrame(frameAt(2_000L), scanScene)
            .filterIsInstance<CoachCommand.Instruction>()
        assertEquals(
            "a re-scan must re-announce its caption even when the verb has not changed",
            1,
            afterTap.size,
        )
        assertEquals(firstVerb, afterTap.first().verb)

        // Phase 2: walk the frame to the centre, so the caption on screen is ALIGNED.
        val walked = walkedToCentre(target, scanScene)
        repeat(16) { index -> controller.onFrame(frameAt(3_000L + index * FRAME_MS), walked) }
        assertEquals(GuidanceVerb.ALIGNED, controller.snapshot().verb)

        // A further re-scan must re-earn that claim rather than inherit it.
        requireNotNull(controller.scan()) { "the second re-scan must produce a target" }
        val afterSecondTap = controller.onFrame(frameAt(4_000L), walked)
            .filterIsInstance<CoachCommand.Instruction>()
        assertEquals(
            "a re-scan must re-earn alignment, not inherit the latch",
            1,
            afterSecondTap.size,
        )
        assertNotEquals(
            "a re-scan must re-earn alignment, not inherit the latch",
            GuidanceVerb.ALIGNED,
            afterSecondTap.first().verb,
        )
    }

    private companion object {
        /** Height of the synthetic subject: far enough away to need framing. */
        const val SUBJECT_HEIGHT = 0.2f

        /**
         * A subject left of the frame's centre, so the recommended frame is left of the
         * viewfinder's centre by more than the solver's dead band.
         *
         * See the KDoc on [aRescanShowsTheCaptionAgainEvenWhenTheVerbIsUnchanged] for why
         * phase 1 needs a scene the coach is stably unhappy with.
         */
        val OFF_CENTRE_SCENE: DetectRect = DetectRect(0.10f, 0.30f, 0.30f, 0.55f)

        /** One frame interval at 30 fps. */
        const val FRAME_MS = 33L
    }
}
