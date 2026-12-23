package app.sightline.coach

import app.sightline.coach.detect.DetectRect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The escape hatches and the two bounded waits, proved against the real
 * [CoachController], the real [CoachConfig] and the real
 * [app.sightline.coach.guidance.GuidanceSolver].
 *
 * Three properties are under test, and they are the three the audit found broken:
 *
 * 1. **The armed ring can always fire, or is taken away from the user.** A scene
 *    held at the edge of tolerance must either capture, or hand the shutter to
 *    the user - never ring forever.
 * 2. **Guidance can always be left.** [CoachController.exitGuidance] and
 *    [CoachController.reset] work from every mode, and leave a machine a fresh
 *    scan can use immediately.
 * 3. **A failed capture is not a completed one.**
 *    [CoachController.onCaptureFailed] re-arms the latch instead of ending
 *    guidance silently.
 *
 * ## The oscillating scene, and why it is built this way
 *
 * [oscillatingFrame] alternates three unaligned frames with nine aligned ones.
 * The duty cycle is not a choice - it is measured from the solver. ALIGNED needs
 * five consecutive good frames AND a released 250 ms persistence gate (about
 * eight frames at 30 fps) before it is entered, and only three consecutive bad
 * frames to be dropped, so a scene held at the boundary produces aligned bursts
 * of about three frames separated by about nine unaligned ones. With the old
 * strict rule this scene tops out at seven consecutive ARMED frames - one short
 * of the default dwell of eight - which is exactly the strobe the audit
 * describes: the ring lights, goes out, lights again, and the shutter never
 * fires.
 *
 * The scene is driven through the exposure channel (a tenth of the luma buffer
 * blown to 255 makes the solver say REDUCE_EXPOSURE) rather than through the
 * subject box, because the solver smooths the box with an EMA and the transition
 * would then take several frames to cross the position tolerance. The exposure
 * path is unsmoothed, so the scene's phase is exactly the phase the solver sees
 * and the frame budgets below are exact rather than approximate.
 *
 * Frame budgets are stated in frames of this 33 ms (30 fps) stream, and are
 * measured, not guessed: the tolerant rule captures at frame 21, the strict rule
 * never captures and gives up at frame 68 with a 30-frame budget.
 */
/**
 * RUNNING AGAIN — 2026-12-22.
 *
 * These seven tests were written against stand-in implementations of the guidance solver and
 * frame scorer, and were skipped on 2026-12-21 because against the real solver the synthetic
 * scenes never reached ALIGNED: the old contract compared the SUBJECT with the target box, and
 * this fixture feeds the box back in as the subject, which aligned only when the crop was the
 * subject's own size.
 *
 * They run again, unchanged in substance, because the redesigned contract makes the fixture
 * valid on its own terms: the recommended frame is a crop of the live view and alignment is
 * the frame's centre reaching the viewfinder's centre. The scene below - three blown-out
 * frames then nine clean ones - is exactly the oscillating alignment these tests are about.
 * The subject's size is no longer part of any rule they exercise.
 *
 * WHAT THE FIXTURE HAD TO LEARN: the pose that puts the frame at the viewfinder's centre is
 * the finder's answer, not the test's. The old fixture fed one fixed box forever, which was
 * aligned only because the old scorer's crop for it happened to be centred; the finder places
 * the frame on the composition instead, so a subject that never moves holds the frame wherever
 * the scan put it. [Coach.scan] therefore reads the committed target and walks the frame to the
 * centre with [walkedToCentre], and every frame after that is fed at that pose. The scene's
 * oscillation is still carried entirely by the exposure channel, so the frame budgets below
 * are unchanged.
 *
 * WHY THEY ARE WORTH RUNNING: the near-miss tolerance, the bounded attempt and the give-up
 * hand-over are the difference between a coach that takes the photo and one that quietly
 * never does. A skipped class proves none of that.
 *
 * The scene is driven through the exposure channel (a tenth of the luma buffer blown to 255
 * makes the solver say REDUCE_EXPOSURE) rather than through the subject box, because the
 * solver smooths the box with an EMA and the transition would take several frames to cross
 * the position tolerance. The exposure path is unsmoothed, so the scene's phase is exactly the
 * phase the solver sees and the frame budgets below are exact rather than approximate.
 */
class CoachEscapeTest {

    // ------------------------------------------------------------------ fix 1

    /**
     * The near-miss tolerance is what makes the oscillating scene capture.
     *
     * Budget: 60 frames (two seconds at 30 fps) for a capture that the measured
     * run produces at frame 21. The margin is deliberate - the assertion is about
     * the dwell completing at all, not about the exact frame - but it is well
     * under the point at which a 90-frame attempt budget would hand over, so the
     * capture here cannot be confused with the give-up path.
     */
    @Test
    fun oscillatingSceneCapturesWithinBudgetWithNearMissTolerance() {
        val coach = Coach(CoachConfig())
        assertTrue("the scene must yield a target to coach toward", coach.scan())

        var capturedAt = -1
        for (frame in 0 until CAPTURE_BUDGET_FRAMES) {
            coach.feed(unaligned = isUnaligned(frame))
            if (coach.captures > 0) {
                capturedAt = frame
                break
            }
        }

        assertTrue(
            "an oscillating scene must capture within $CAPTURE_BUDGET_FRAMES frames " +
                "given the near-miss tolerance; the dwell never completed",
            capturedAt >= 0,
        )
        assertEquals("the shot must be taken exactly once", 1, coach.captures)
        assertTrue(
            "the scene must genuinely oscillate, or this test proves nothing: the " +
                "longest ARMED run was ${coach.longestArmedRun}",
            coach.longestArmedRun < CoachConfig().autoCaptureDwellFrames,
        )
    }

    /**
     * The same scene with the tolerance switched off never captures, and the
     * bounded attempt converts that into exactly one instruction to press the
     * shutter.
     *
     * Budget: 200 frames for a give-up the measured run produces at frame 68 with
     * the 30-frame attempt budget used here (the default 90 would take about 168
     * frames, which is also inside this budget). The assertion is that it fires
     * exactly once and that no photo is ever taken behind the user's back.
     */
    @Test
    fun oscillatingSceneNeverCapturesWithZeroToleranceAndGivesUpExactlyOnce() {
        val coach = Coach(
            CoachConfig(
                autoCaptureNearMissFrames = 0,
                autoCaptureGiveUpFrames = STRICT_GIVE_UP_FRAMES,
            ),
        )
        assertTrue("the scene must yield a target to coach toward", coach.scan())

        for (frame in 0 until STRICT_BUDGET_FRAMES) {
            coach.feed(unaligned = isUnaligned(frame))
        }

        assertTrue(
            "the strict consecutive-run dwell must never complete on this scene, or " +
                "the oscillation is not being reproduced: longest ARMED run was " +
                "${coach.longestArmedRun}",
            coach.longestArmedRun < CoachConfig().autoCaptureDwellFrames,
        )
        assertEquals("a dwell that never completes must never fire", 0, coach.captures)
        assertEquals(
            "the user must be told to press the shutter exactly once, not repeatedly",
            1,
            coach.shutterInstructions,
        )
    }

    /**
     * Once the hand-over has been said, the ring is never armed again - the
     * promise "the shutter will fire by itself" has been withdrawn, so a glowing
     * ring would be a lie - and a manual press is still possible.
     */
    @Test
    fun ringIsNeverArmedAgainAfterTheGiveUpInstruction() {
        val coach = Coach(
            CoachConfig(
                autoCaptureNearMissFrames = 0,
                autoCaptureGiveUpFrames = STRICT_GIVE_UP_FRAMES,
            ),
        )
        assertTrue("the scene must yield a target to coach toward", coach.scan())

        var gaveUpAt = -1
        for (frame in 0 until STRICT_BUDGET_FRAMES) {
            coach.feed(unaligned = isUnaligned(frame))
            if (gaveUpAt < 0 && coach.shutterInstructions > 0) {
                gaveUpAt = frame
            }
            if (gaveUpAt >= 0) {
                assertNotEquals(
                    "the ring must stay dark after the hand-over; it was lit at frame $frame",
                    CoachMode.ARMED,
                    coach.controller.mode,
                )
            }
        }

        assertTrue("the attempt budget must expire on this scene", gaveUpAt >= 0)
        assertEquals("the hand-over is a change of mode, not a per-frame status", 1, coach.shutterInstructions)
        assertEquals("no automatic capture after the hand-over", 0, coach.captures)
        assertTrue(
            "the latch must stay open so the user's own press produces a photo",
            coach.controller.snapshot().canCapture,
        )
    }

    // ------------------------------------------------------------------ fix 2

    /**
     * Every mode can be left, and the machine is immediately usable afterwards.
     *
     * The mode is reached first, then [CoachController.exitGuidance] is called;
     * the assertion is not only that the mode is OFF but that a fresh scan
     * succeeds AND that the fresh guidance can still capture - i.e. the latch,
     * the dwell window, the attempt budget, the caption verb and the zoom
     * bookkeeping were all cleared, not just the mode.
     */
    @Test
    fun exitGuidanceFromEveryModeReturnsToOffAndAllowsAFreshScan() {
        val modes = listOf(
            CoachMode.OFF,
            CoachMode.WATCHING,
            CoachMode.GUIDING,
            CoachMode.ARMED,
            CoachMode.CAPTURING,
        )

        for (mode in modes) {
            val coach = coachInMode(mode)
            assertEquals("precondition for $mode", mode, coach.controller.mode)
            // CAPTURING is reached by letting the dwell fire, so that mode starts
            // with one capture already on the counter; every mode is measured
            // against its own baseline.
            val capturesBeforeExit = coach.captures

            coach.controller.exitGuidance()

            assertEquals("exitGuidance() from $mode must land in OFF", CoachMode.OFF, coach.controller.mode)
            val snapshot = coach.controller.snapshot()
            assertNull("exitGuidance() from $mode must drop the target", snapshot.targetFrame)
            assertNull("exitGuidance() from $mode must drop the drawn box", snapshot.targetScreen)
            assertNull("exitGuidance() from $mode must drop the caption verb", snapshot.verb)

            assertTrue(
                "a scan immediately after exitGuidance() from $mode must succeed",
                coach.scan(),
            )
            assertEquals(
                "the scan after exitGuidance() from $mode must start coaching",
                CoachMode.WATCHING,
                coach.controller.mode,
            )

            coach.feedAlignedUntilCapture(FRESH_ATTEMPT_BUDGET_FRAMES)
            assertEquals(
                "guidance after exitGuidance() from $mode must still be able to capture",
                capturesBeforeExit + 1,
                coach.captures,
            )
        }
    }

    /**
     * [CoachController.reset] from ARMED clears the latch and the dwell, so a
     * later scan can capture - and the same holds for a second round, which is
     * the case that matters: a reset that only cleared the mode would leave the
     * latch spent and the next scan unable to take a photo at all.
     */
    @Test
    fun resetFromArmedClearsTheLatchSoALaterScanCanCaptureAgain() {
        val coach = Coach(CoachConfig())
        assertTrue(coach.scan())
        coach.driveToArmed()
        assertEquals(CoachMode.ARMED, coach.controller.mode)

        coach.controller.reset()
        assertEquals(CoachMode.OFF, coach.controller.mode)
        assertNull("reset must drop the target", coach.controller.snapshot().targetFrame)
        assertFalse("reset must drop the latch", coach.controller.snapshot().captureEmitted)

        assertTrue("a scan after reset from ARMED must succeed", coach.scan())
        coach.feedAlignedUntilCapture(FRESH_ATTEMPT_BUDGET_FRAMES)
        assertEquals("the first shot after reset", 1, coach.captures)

        // The latch was spent by that capture, and the mode is CAPTURING: a reset
        // has to clear both for the next scan to be able to shoot at all.
        assertEquals(CoachMode.CAPTURING, coach.controller.mode)
        coach.controller.reset()
        assertEquals(CoachMode.OFF, coach.controller.mode)
        assertTrue("a scan after reset from CAPTURING must succeed", coach.scan())
        coach.feedAlignedUntilCapture(FRESH_ATTEMPT_BUDGET_FRAMES)
        assertEquals("the shot after a reset of a spent latch", 2, coach.captures)
    }

    // ------------------------------------------------------------------ fix 3

    /**
     * A capture that throws must not end guidance: the latch comes back, the mode
     * returns to GUIDING rather than the post-capture pause, and the retry can
     * actually fire.
     */
    @Test
    fun failedCaptureRestoresTheLatchSoTheShotCanBeRetried() {
        val coach = Coach(CoachConfig())
        assertTrue(coach.scan())
        coach.feedAlignedUntilCapture(FRESH_ATTEMPT_BUDGET_FRAMES)

        assertEquals(1, coach.captures)
        assertEquals(CoachMode.CAPTURING, coach.controller.mode)
        assertFalse("a capture in flight is not capturable", coach.controller.snapshot().canCapture)

        coach.controller.onCaptureFailed()

        assertEquals("a failed capture must resume guidance", CoachMode.GUIDING, coach.controller.mode)
        coach.reanchor()
        assertTrue(
            "a failed capture must not spend the latch - nothing was photographed",
            coach.controller.snapshot().canCapture,
        )
        assertFalse(
            "a failed capture is not a completed one, so it must not pause",
            coach.controller.snapshot().captureEmitted,
        )
        assertNotNull("the target must survive the failure", coach.controller.snapshot().targetFrame)

        coach.feedAlignedUntilCapture(RETRY_BUDGET_FRAMES)
        assertEquals("the retry must be able to capture", 2, coach.captures)
    }

    /**
     * A failure report that arrives when nothing was being captured must not
     * touch the machine - a stale platform callback would otherwise reopen a
     * paused session or drop the controller out of OFF.
     */
    @Test
    fun failedCaptureWhileWatchingIsANoOp() {
        val coach = Coach(CoachConfig())
        assertTrue(coach.scan())
        assertEquals(CoachMode.WATCHING, coach.controller.mode)
        val before = coach.controller.snapshot()

        coach.controller.onCaptureFailed()

        assertEquals(CoachMode.WATCHING, coach.controller.mode)
        assertEquals("a no-op must not change any part of the state", before, coach.controller.snapshot())

        coach.feedAlignedUntilCapture(FRESH_ATTEMPT_BUDGET_FRAMES)
        assertEquals("the machine must still work after the stray callback", 1, coach.captures)
    }

    // ------------------------------------------------------------------ helpers

    /**
     * Drives a fresh controller into [mode], using only the public API.
     *
     * CAPTURING is reached by letting the real dwell fire, so the mode is
     * entered the same way it is in the app rather than by a test-only setter.
     */
    private fun coachInMode(mode: CoachMode): Coach {
        val coach = Coach(CoachConfig())
        if (mode == CoachMode.OFF) {
            // A frame is still delivered, because the analyser runs before the
            // sparkle is tapped and OFF has to keep the scene measurable.
            coach.feed(unaligned = false)
            return coach
        }
        assertTrue(coach.scan())
        if (mode == CoachMode.WATCHING) return coach
        if (mode == CoachMode.GUIDING) {
            coach.feed(unaligned = true)
            return coach
        }
        if (mode == CoachMode.ARMED) {
            coach.driveToArmed()
            return coach
        }
        coach.feedAlignedUntilCapture(FRESH_ATTEMPT_BUDGET_FRAMES)
        return coach
    }

    /** True for the three unaligned frames at the head of each scene cycle. */
    private fun isUnaligned(frame: Int): Boolean =
        frame % SCENE_CYCLE_FRAMES < SCENE_UNALIGNED_FRAMES

    /**
     * One controller plus the bookkeeping the assertions need: how many captures
     * were asked for, how many times the user was told to press the shutter, and
     * the longest run of ARMED frames seen.
     *
     * The run is tracked here rather than read from the snapshot because the
     * snapshot publishes the CONSECUTIVE ALIGNED count, which is no longer what
     * gates the shutter - the test needs the ring's own history.
     */
    private class Coach(private val config: CoachConfig) {

        val controller = CoachController(config)

        var captures: Int = 0
            private set

        var shutterInstructions: Int = 0
            private set

        var longestArmedRun: Int = 0
            private set

        private var armedRun: Int = 0
        private var frameIndex: Int = 0

        /**
         * The pose that puts the recommended frame at the viewfinder's centre.
         *
         * Null until [scan] has committed a target: it is derived from the target the
         * controller chose, so this driver follows whichever finder is wired rather than
         * assuming a box.
         */
        private var aligned: DetectRect? = null

        /** True until the anchor frame after a scan has been fed. */
        private var anchorPending: Boolean = false

        /**
         * Feeds the frame the scan will score, scans, then seats the anchor.
         *
         * The frame after a scan is the scene the target was chosen from - the solver's
         * anchor - and every frame after that is fed at [aligned], the pose the coach is
         * asking the user to reach.
         */
        fun scan(): Boolean {
            controller.onFrame(frame(unaligned = false), TARGET)
            val shown = controller.scan() ?: return false
            val target = requireNotNull(controller.snapshot().targetFrame) {
                "a successful scan must commit a frame-space target"
            }
            aligned = walkedToCentre(target, TARGET)
            anchorPending = true
            return shown.rect.isValid()
        }

        /**
         * Feeds one scene frame and records what the controller asked for.
         *
         * The first frame after a scan is fed at the SCAN scene rather than at [aligned]:
         * that is the pose the solver takes its anchor from, and the recommended frame's
         * position is measured relative to it. Feeding the walked pose first would make
         * the walked pose the anchor, and the frame would then sit wherever the scan put
         * it - unreachable by construction.
         */
        fun feed(unaligned: Boolean) {
            val subject = if (anchorPending) {
                anchorPending = false
                TARGET
            } else {
                aligned ?: TARGET
            }
            val commands = controller.onFrame(frame(unaligned), subject)
            for (command in commands) {
                when (command) {
                    is CoachCommand.Capture -> captures++
                    is CoachCommand.Instruction -> {
                        if (command.text.contains(SHUTTER_WORD)) shutterInstructions++
                    }
                    is CoachCommand.SetZoom -> Unit
                    is CoachCommand.ShowTarget -> Unit
                    CoachCommand.ClearGuidance -> Unit
                    CoachCommand.HapticTick -> Unit
                }
            }
            if (controller.mode == CoachMode.ARMED) {
                armedRun++
                if (armedRun > longestArmedRun) longestArmedRun = armedRun
            } else {
                armedRun = 0
            }
        }

        /**
         * Re-establishes the anchor after the controller has reset the solver.
         *
         * [CoachController.onCaptureFailed] resets the solver on purpose - "re-earning both
         * from the frames after the failure is what makes the retry a measurement rather
         * than a memory" - and a reset solver takes its anchor from the next frame it sees.
         * So the retry needs the scan scene once, exactly as a fresh scan does; without it
         * the walked pose would BE the anchor and the frame would be measured as sitting
         * where the scan put it, which is not a pose the fixture ever holds.
         */
        fun reanchor() {
            controller.onFrame(frame(unaligned = false), TARGET)
        }

        fun driveToArmed() {
            for (frame in 0 until FRESH_ATTEMPT_BUDGET_FRAMES) {
                if (controller.mode == CoachMode.ARMED) return
                feed(unaligned = false)
            }
        }

        /**
         * Feeds aligned frames until one MORE capture has been asked for than at
         * entry, so a retry is measured against its own attempt rather than
         * against the captures already on the counter.
         */
        fun feedAlignedUntilCapture(budgetFrames: Int) {
            val baseline = captures
            for (frame in 0 until budgetFrames) {
                if (captures > baseline) return
                feed(unaligned = false)
            }
        }

        /**
         * A 30 fps frame whose exposure channel carries the scene's alignment.
         *
         * An unaligned frame has a tenth of its luma buffer blown to 255, which
         * is twice the solver's 5% highlight limit, so the solver reports
         * REDUCE_EXPOSURE immediately and without smoothing. An aligned frame is
         * uniformly mid-grey: no clipped highlights, no crushed shadows.
         */
        private fun frame(unaligned: Boolean): CoachFrame {
            val luma = ByteArray(PIXEL_COUNT) { index ->
                if (unaligned && index < CLIPPED_PIXEL_COUNT) LUMA_CLIPPED else LUMA_MID
            }
            val timestampMs = frameIndex.toLong() * FRAME_INTERVAL_MS
            frameIndex++
            return CoachFrame(
                width = FRAME_WIDTH,
                height = FRAME_HEIGHT,
                luma = luma,
                rotationDegrees = 0,
                sensorOrientation = 90,
                timestampMs = timestampMs,
            )
        }
    }

    private companion object {
        /** 30 fps: the stream every frame budget in this file is stated for. */
        const val FRAME_INTERVAL_MS = 33L

        const val FRAME_WIDTH = 64
        const val FRAME_HEIGHT = 48
        const val PIXEL_COUNT = FRAME_WIDTH * FRAME_HEIGHT

        /** One luma value in ten is blown out on an unaligned frame (twice the 5% limit). */
        const val CLIPPED_PIXEL_COUNT = PIXEL_COUNT / 10

        val LUMA_MID: Byte = 128.toByte()
        val LUMA_CLIPPED: Byte = 255.toByte()

        /** The subject the scan picks, and the box every frame reports. */
        val TARGET = DetectRect(left = 0.30f, top = 0.30f, right = 0.70f, bottom = 0.70f)

        /** The scene: three unaligned frames, then nine aligned ones, repeating. */
        const val SCENE_CYCLE_FRAMES = 12
        const val SCENE_UNALIGNED_FRAMES = 3

        /** 60 frames = 2 s at 30 fps; the measured capture lands at frame 21. */
        const val CAPTURE_BUDGET_FRAMES = 60

        /** A short attempt budget, so the give-up is reached inside a test. */
        const val STRICT_GIVE_UP_FRAMES = 30

        /** 200 frames = 6.6 s; the measured give-up lands at frame 68. */
        const val STRICT_BUDGET_FRAMES = 200

        /** Enough frames for a fresh attempt to arm, dwell and fire (8 is enough). */
        const val FRESH_ATTEMPT_BUDGET_FRAMES = 24

        /** A retry re-earns the solver's latch from scratch, so it needs a full dwell again. */
        const val RETRY_BUDGET_FRAMES = 24

        /** The word every hand-over caption must contain, for the assertions above. */
        const val SHUTTER_WORD = "shutter"
    }
}
