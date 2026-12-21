package app.sightline.coach

import app.sightline.coach.guidance.GuidanceVerb
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
     * WHY THIS TEST COULD NOT FAIL BEFORE: it fed the rect from `scan()` back in as the
     * detection. That rect is SCREEN space (it has been through
     * [app.sightline.coach.detect.FrameMapper.sensorToScreen]) while `onFrame`
     * reads FRAME space, so the solver saw a subject of the wrong size and the
     * dwell never filled: `autoCaptures` was zero by construction and the
     * assertion held no matter what the latch did. The fixture now feeds
     * [scannedTarget], and a control run proves the same scene DOES capture when
     * nobody presses the shutter - so the zero below is the latch working, not an
     * unreachable scene.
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
        var controlCaptures = 0
        repeat(30) { index ->
            controlCaptures += capturesOf(
                control.onFrame(frameAt(10L + index * FRAME_MS), controlTarget),
            )
        }
        assertEquals("the fixture must be able to reach the shutter at all", 1, controlCaptures)

        val controller = CoachController(CoachConfig())
        controller.onFrame(frameAt(0L), subject)
        // The target in FRAME space: the space a detection arrives in.
        val target = scannedTarget(controller)

        // Three aligned frames: the framing is inside tolerance, the dwell is not spent.
        repeat(3) { index -> controller.onFrame(frameAt(10L + index * FRAME_MS), target) }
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
            autoCaptures += capturesOf(controller.onFrame(frameAt(1_000L + index * FRAME_MS), target))
        }

        assertEquals("one composition, one photo", 0, autoCaptures)
    }

    /**
     * FINDING 4. After a capture the coach must go quiet, not guide the user
     * toward a shutter whose latch is already spent.
     *
     * WHY THIS TEST COULD NOT FAIL BEFORE: it was annotated
     * `@org.junit.Ignore` with no `@Test`, so JUnit 4 never collected it - it was
     * not skipped, it did not exist, and `CoachControllerCaptureTest` reported
     * three tests instead of five. The stated reason ("built against reconstructed
     * collaborators") was false as well: the real cause was that it fed
     * the rect from `scan()`, a SCREEN-space rect, back in as a FRAME-space detection, so
     * the solver never aligned and the shutter never fired. The fixture now feeds
     * [scannedTarget].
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

        var fired = 0
        var timestamp = 10L
        while (fired == 0 && timestamp < 5_000L) {
            fired += capturesOf(controller.onFrame(frameAt(timestamp), target))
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
     * WHY THIS TEST COULD NOT FAIL BEFORE: it carried `@org.junit.Ignore` with no
     * `@Test`, so JUnit never collected it, and the reason given for quarantining
     * it ("reconstructed collaborators") was false. It failed when enabled because
     * it fed the SCREEN-space rect from `scan()` back in as a FRAME-space detection:
     * the solver read a subject 3x too small and answered ZOOM_IN forever instead
     * of ALIGNED. The fixture now feeds [scannedTarget].
     *
     * BUG IT WOULD CATCH: two separate regressions.
     * (a) A re-scan that does not reset the solver - the alignment latch would be
     * inherited from the previous composition instead of re-earned from the frames
     * that follow, and the first caption after the tap would claim ALIGNED for a
     * framing nothing has measured yet. The first-instruction assertion below pins
     * the documented re-earn (HOLD_STILL first).
     * (b) A re-scan that leaves `lastInstructionVerb` set - the aligned caption of
     * the new target would match the one still on screen and never be re-announced.
     */
    @Test
    fun aRescanShowsTheCaptionAgainEvenWhenTheVerbIsUnchanged() {
        val controller = CoachController(CoachConfig(enableAutoCapture = false))
        controller.onFrame(frameAt(0L), centredBox(SUBJECT_HEIGHT))
        val target = scannedTarget(controller)

        // Align fully, so the caption on screen is the ALIGNED one.
        repeat(10) { index -> controller.onFrame(frameAt(10L + index * FRAME_MS), target) }
        assertEquals(GuidanceVerb.ALIGNED, controller.snapshot().verb)

        // A second tap on the sparkle re-scans the scene that is on screen. The
        // scene the controller last measured had the TARGET as its subject box (that
        // is what the aligned frames fed it), so the crop the re-scan picks can be a
        // larger one - which is why the fixture below follows the new target rather
        // than the old one.
        val rescanned = scannedTarget(controller)

        val afterRescan = ArrayList<CoachCommand>()
        repeat(8) { index ->
            afterRescan.addAll(controller.onFrame(frameAt(2_000L + index * FRAME_MS), rescanned))
        }

        val captions = afterRescan.filterIsInstance<CoachCommand.Instruction>()
        assertEquals(
            "a re-scan must re-earn alignment from the frames that follow, not inherit the latch",
            GuidanceVerb.HOLD_STILL,
            captions.first().verb,
        )
        assertEquals(
            "the re-scanned target must re-announce its aligned caption exactly once",
            1,
            captions.count { command -> command.verb == GuidanceVerb.ALIGNED },
        )
    }

    private companion object {
        /** Height of the synthetic subject: far enough away to need framing. */
        const val SUBJECT_HEIGHT = 0.2f

        /** One frame interval at 30 fps. */
        const val FRAME_MS = 33L
    }
}
