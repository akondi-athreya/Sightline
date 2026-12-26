package app.sightline.coach.guidance

import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The yellow box must not move while the phone is still, and must still move when the hand
 * moves. This suite is the measurement of the second half of that sentence, on the jitter the
 * vivo I2217 actually showed rather than the one 0.9.8 assumed.
 *
 * ## Where the numbers in this file come from
 *
 * The 0.9.8 trace is the only measurement there is, and it does not record the detector's box,
 * so the jitter has to be read off the box the solver DREW:
 *
 * - `coach.target.drawn` fired 93 times in 79 seconds with the phone held still.
 * - `from target=` (the drawn frame, which 0.9.8 was driving at alpha 1.0 whenever it thought
 *   the hand was moving) moved by up to 6.5% of the frame between two publishes: from
 *   `0.30,0.23,0.81,0.52` at 28.906 s to `0.30,0.19,0.81,0.47` at 29.143 s is 5% vertically,
 *   and from `0.30,0.31,0.58,0.66` at 17.876 s to `0.23,0.27,0.52,0.65` at 28.906 s is 6.5%
 *   horizontally (the frame is 0.29 x 0.36 throughout, so every change is pure translation).
 * - Those publishes are 0.24 s apart at the shortest, which is 7 frames at 30 fps. A 6.5%
 *   difference between two samples of the raw detector box is therefore a peak-to-peak swing,
 *   i.e. a per-frame jitter amplitude of about +/-3.3% of the frame - several times the +/-1%
 *   that 0.9.8's thresholds were pinned to.
 *
 * So the input these tests drive is +/-3% of the frame, and the four claims they pin are:
 *
 * 1. **A still phone draws a still box.** Over 60 frames of +/-3% jitter the drawn centre moves
 *    by less than [JITTER_EPSILON]. Measured: exactly 0.0, because the position filter holds
 *    rather than blends - see the "Position filter" section of [GuidanceSolver].
 * 2. **The box never oscillates.** Not one direction reversal in the same 60 frames.
 * 3. **A deliberate move is followed at once.** A 5% pan is drawn on the frame it arrives, and
 *    stays there bit-exact; a pan at 2% per frame under the same +/-3% jitter is followed with
 *    a lag under [PAN_LAG_BOUND].
 * 4. **The detector's own box is on the trace.** The next report must be able to MEASURE the
 *    jitter instead of inferring it from the drawn box, which is what went wrong here.
 */
class FrameStabilityTest {

    // ------------------------------------------- 1. a still phone draws a still box

    /**
     * A still subject whose detector box jitters by +/-3% of the frame must not move the drawn
     * box by more than [JITTER_EPSILON] over [JITTER_FRAMES] frames, and must not move it at
     * all.
     *
     * WHY two patterns: alternating is the worst case for a filter that averages (every frame
     * reverses) and the pseudo-random one is what a detector actually does. A filter tuned to
     * one of them is tuned to the test.
     *
     * WHY [JITTER_EPSILON] is 0.0005 and the second assertion is exact: the filter HOLDS the
     * drawn position while the measurement is inside its dead band, so the honest expectation
     * is that the float does not change at all. 0.0005 (0.05% of the frame, half a pixel on a
     * 1080-wide preview) is the slack allowed for a different but equally correct
     * implementation; the 0.9.8 filter moved the box by 2.19% on this same input, and a raw
     * feed-through by the full 3%.
     */
    @Test
    fun aStillSubjectWithThreePercentJitterDoesNotMoveTheDrawnBox() {
        val alternating = floatArrayOf(JITTER, -JITTER)
        val random = pseudoRandomJitter(JITTER_FRAMES)

        for (pattern in listOf(alternating, random)) {
            val solver = seededSolver()
            val rest = drawnCx(solver)
            var worstDeviation = 0f
            var framesThatMoved = 0
            var previous = rest
            for (frameIndex in 0 until JITTER_FRAMES) {
                advance()
                solver.next(frameAt(STILL_CX + pattern[frameIndex % pattern.size]))
                val drawn = drawnCx(solver)
                worstDeviation = maxOf(worstDeviation, abs(drawn - rest))
                if (drawn != previous) framesThatMoved += 1
                previous = drawn
            }
            assertTrue(
                "a still subject with 3% jitter moved the drawn box by $worstDeviation, more " +
                    "than the $JITTER_EPSILON allowed over $JITTER_FRAMES frames",
                worstDeviation < JITTER_EPSILON,
            )
            assertEquals(
                "the drawn box must hold still, not creep, on a still phone",
                0,
                framesThatMoved,
            )
        }
    }

    // ------------------------------------------------------- 2. it never oscillates

    /**
     * The drawn box must never change direction under jitter: a reversal is the visible
     * "flicker" in the owner's report, and a box that moves by a fraction of a percent but
     * reverses every frame reads as a shiver even when its total travel is tiny.
     *
     * WHY this is a test of its own next to the deviation bound: an implementation that passed
     * the deviation bound by damping the movement could still reverse direction on every
     * frame, and that is the one thing the owner described.
     */
    @Test
    fun theDrawnBoxNeverReversesDirectionUnderJitter() {
        val solver = seededSolver()
        val pattern = pseudoRandomJitter(JITTER_FRAMES)
        var previous = drawnCx(solver)
        var lastDirection = 0
        var reversals = 0
        for (frameIndex in 0 until JITTER_FRAMES) {
            advance()
            solver.next(frameAt(STILL_CX + pattern[frameIndex]))
            val drawn = drawnCx(solver)
            val direction = when {
                drawn > previous -> 1
                drawn < previous -> -1
                else -> 0
            }
            if (direction != 0 && lastDirection != 0 && direction != lastDirection) reversals += 1
            if (direction != 0) lastDirection = direction
            previous = drawn
        }
        assertEquals(
            "the drawn box reversed direction $reversals times under a still subject",
            0,
            reversals,
        )
    }

    // ------------------------------------------- 3. a deliberate move is followed at once

    /**
     * A deliberate 5% pan must be drawn at its destination within [PAN_SETTLE_FRAMES] frames
     * and must then hold, bit-exact.
     *
     * WHY 5%: it is the smallest move that reads as the user moving the phone, it is the step
     * the frame-tracking suite already uses, and it is just above the dead band
     * ([GuidanceSolver.POSITION_DEADBAND] is 4%) - so this is the test that says the band is
     * not so wide that it eats a real move.
     */
    @Test
    fun aDeliberateFivePercentPanIsFollowedWithinTwoFrames() {
        val solver = seededSolver()
        var settledOnFrame = -1
        var worstAfterSettling = 0f
        for (frameIndex in 1..SETTLE_WATCH_FRAMES) {
            advance()
            solver.next(frameAt(STILL_CX + PAN_STEP))
            val error = abs(drawnCx(solver) - (STILL_CX + PAN_STEP))
            if (settledOnFrame < 0 && error <= SETTLE_TOLERANCE) settledOnFrame = frameIndex
            if (settledOnFrame > 0) worstAfterSettling = maxOf(worstAfterSettling, error)
        }
        assertTrue(
            "a 5% pan must be followed within $PAN_SETTLE_FRAMES frames, took $settledOnFrame",
            settledOnFrame in 1..PAN_SETTLE_FRAMES,
        )
        assertEquals(
            "the frame must then hold, not creep the last percent out",
            0f,
            worstAfterSettling,
            EXACT,
        )
    }

    /**
     * A pan at 2% of the frame per frame, with the detector's +/-3% jitter on top, must still
     * be followed: the box may trail the subject by up to [PAN_LAG_BOUND] but must not lose
     * the hand.
     *
     * WHY this exists next to the clean pan in the frame-tracking suite: that test pans a
     * noiseless subject, which is the case no phone produces. This is the case the owner
     * reported on - "the panning is not working" - where the hand and the jitter are on the
     * signal at the same time, and a filter that is too frightened of the noise stops moving
     * altogether.
     *
     * WHY [PAN_LAG_BOUND] is 5%: while the latch is open the box IS the measurement, so the
     * residual is the jitter itself (up to 3%); while it is closing, the box holds and the
     * measurement can be up to the 4% dead band away. Measured on this input: 2.91%.
     */
    @Test
    fun aPanUnderThreePercentJitterIsStillFollowed() {
        val solver = seededSolver()
        val jitter = pseudoRandomJitter(PAN_FRAMES)
        var subjectCx = STILL_CX
        var worstLag = 0f
        for (frameIndex in 0 until PAN_FRAMES) {
            subjectCx += PAN_SPEED
            advance()
            solver.next(frameAt(subjectCx + jitter[frameIndex]))
            if (frameIndex >= PAN_ONSET_FRAMES) {
                worstLag = maxOf(worstLag, abs(drawnCx(solver) - subjectCx))
            }
        }
        assertTrue(
            "a pan at $PAN_SPEED of the frame per frame under 3% jitter trailed by $worstLag, " +
                "more than the $PAN_LAG_BOUND allowed",
            worstLag <= PAN_LAG_BOUND,
        )
    }

    /**
     * When the hand stops, the box must come to rest: the last frame on which the drawn centre
     * changes must be within [REST_FRAMES] of the pan stopping, and it must then be
     * bit-identical for the rest of the run.
     *
     * WHY this is worth pinning: the follow latch is held open by the subject covering ground,
     * and after a pan the baseline still contains pan samples. That residual is what decides
     * how long the box keeps following the detector's jitter after the hand stops; this test
     * fixes the answer at a few frames rather than "for ever", which is what the 0.9.8 filter
     * did once its speed estimate had been dragged over the threshold.
     */
    @Test
    fun theBoxComesToRestWhenThePanStops() {
        val solver = seededSolver()
        var subjectCx = STILL_CX
        for (frameIndex in 0 until PAN_FRAMES) {
            subjectCx += PAN_SPEED
            advance()
            solver.next(frameAt(subjectCx))
        }

        val jitter = pseudoRandomJitter(REST_FRAMES)
        var previous = drawnCx(solver)
        var lastMovedOnFrame = -1
        var quietFrames = 0
        var settled = false
        var movedAfterSettling = 0
        for (frameIndex in 0 until REST_FRAMES) {
            advance()
            solver.next(frameAt(subjectCx + jitter[frameIndex]))
            val drawn = drawnCx(solver)
            if (drawn != previous) {
                lastMovedOnFrame = frameIndex
                quietFrames = 0
                if (settled) movedAfterSettling += 1
            } else {
                quietFrames += 1
                // Two consecutive frames without movement is the box at rest.
                if (quietFrames >= 2) settled = true
            }
            previous = drawn
        }
        assertTrue(
            "the drawn box was still moving $lastMovedOnFrame frames after the pan stopped, " +
                "more than the $REST_FRAMES allowed",
            lastMovedOnFrame < REST_FRAMES,
        )
        assertEquals(
            "the box must not start moving again once it has come to rest",
            0,
            movedAfterSettling,
        )
        assertTrue(
            "the box must come to rest inside the $REST_FRAMES frames watched, last moved on " +
                "frame $lastMovedOnFrame",
            settled && lastMovedOnFrame < REST_FRAMES - 2,
        )
    }

    // ------------------------------------------- 4. the detector's box is on the trace

    /**
     * The solver must report the detector's own subject box through its trace sink, at most
     * once per [GuidanceSolver.SUBJECT_TRACE_INTERVAL_MS].
     *
     * WHY this is a test and not just a feature: the 0.9.8 report could not answer "how much
     * does the detector wobble" at all, because the only box it recorded was the drawn frame -
     * already through the position filter. The whole of this change rests on a jitter number
     * that had to be inferred from the wrong signal, and this is the assertion that says the
     * next report will not have to.
     */
    @Test
    fun theSubjectBoxIsTracedAtMostOncePer200Ms() {
        val emittedAtMs = mutableListOf<Long>()
        val details = mutableListOf<String>()
        val solver = GuidanceSolver(
            zoomAvailable = true,
            clock = { clockMs },
            onTrace = { event, detail ->
                assertEquals(
                    "the subject box must be written under its own event name",
                    GuidanceSolver.SUBJECT_TRACE_EVENT,
                    event,
                )
                emittedAtMs.add(clockMs)
                details.add(detail)
            },
        )
        val jitter = pseudoRandomJitter(JITTER_FRAMES)
        for (frameIndex in 0 until JITTER_FRAMES) {
            advance()
            solver.next(frameAt(STILL_CX + jitter[frameIndex]))
        }

        assertTrue("the subject box was never traced", details.isNotEmpty())
        val expectedAtMost = JITTER_FRAMES * FRAME_MS / GuidanceSolver.SUBJECT_TRACE_INTERVAL_MS
        assertTrue(
            "the subject box was traced ${details.size} times in " +
                "${JITTER_FRAMES * FRAME_MS} ms, more than once per " +
                "${GuidanceSolver.SUBJECT_TRACE_INTERVAL_MS} ms",
            details.size <= expectedAtMost + 1,
        )
        for (index in 1 until emittedAtMs.size) {
            val gap = emittedAtMs[index] - emittedAtMs[index - 1]
            assertTrue(
                "two subject-box trace lines were $gap ms apart, closer than the " +
                    "${GuidanceSolver.SUBJECT_TRACE_INTERVAL_MS} ms limit",
                gap >= GuidanceSolver.SUBJECT_TRACE_INTERVAL_MS,
            )
        }
        for (detail in details) {
            val numbers = subjectFromDetail(detail)
            assertEquals(
                "the detail must carry the four corners of the subject box",
                4,
                numbers.size,
            )
        }
    }

    /**
     * The traced box must be the DETECTOR's box, not the drawn one: with a still subject and
     * +/-3% jitter the drawn box does not move at all, so a trace that followed the drawn box
     * would show a perfectly flat line and the next report would conclude the detector is
     * clean - which is exactly the wrong answer.
     *
     * The assertion is therefore the two halves of the same 60 frames: the drawn box's travel
     * is zero, and the traced centres span at least the jitter that was fed in.
     */
    @Test
    fun theTraceCarriesTheDetectorJitterThatTheDrawnBoxNoLongerFollows() {
        val tracedCentres = mutableListOf<Float>()
        val solver = GuidanceSolver(
            zoomAvailable = true,
            clock = { clockMs },
            onTrace = { _, detail ->
                val numbers = subjectFromDetail(detail)
                tracedCentres.add((numbers[0] + numbers[2]) / 2f)
            },
        )
        repeat(SEED_FRAMES) {
            advance()
            solver.next(frameAt(STILL_CX))
        }
        val jitter = pseudoRandomJitter(JITTER_FRAMES)
        val rest = drawnCx(solver)
        var worstDrawnTravel = 0f
        for (frameIndex in 0 until JITTER_FRAMES) {
            advance()
            solver.next(frameAt(STILL_CX + jitter[frameIndex]))
            worstDrawnTravel = maxOf(worstDrawnTravel, abs(drawnCx(solver) - rest))
        }

        assertTrue("the drawn box must not move at all", worstDrawnTravel < JITTER_EPSILON)
        assertTrue(
            "at least two subject boxes must be traced for the jitter to be measurable",
            tracedCentres.size >= 2,
        )
        val spread = tracedCentres.max() - tracedCentres.min()
        assertTrue(
            "the traced subject centres spanned only $spread of the frame; the jitter fed in " +
                "was +/-$JITTER, so the trace is not carrying the detector's own box",
            spread > JITTER,
        )
    }

    // ---------------------------------------------------------------- fixtures

    /** The fake clock, advanced one frame at a time; see [FRAME_MS]. */
    private var clockMs: Long = 0L

    /**
     * A solver fed [SEED_FRAMES] identical frames, so its anchor is the still subject at
     * [STILL_CX] and the drawn box has settled onto it.
     *
     * WHY identical frames: any jitter in the seed would leave a residual and make the
     * measurement of "how far did the box move" ambiguous. The seed is "the hand has not moved
     * yet".
     */
    private fun seededSolver(): GuidanceSolver {
        clockMs = 0L
        val solver = GuidanceSolver(zoomAvailable = true, clock = { clockMs })
        repeat(SEED_FRAMES) {
            advance()
            solver.next(frameAt(STILL_CX))
        }
        return solver
    }

    /** One preview frame at 30 fps, the rate every frame count in this file is quoted at. */
    private fun advance() {
        clockMs += FRAME_MS
    }

    /** A frame whose subject is centred on [subjectCx], with the frame's target at the centre. */
    private fun frameAt(subjectCx: Float): GuidanceFrame =
        GuidanceFrame(
            subject = boxAt(subjectCx, CENTRE),
            target = boxAt(CENTRE, CENTRE),
            rollDegrees = 0f,
            clippedHighlights = 0f,
            clippedShadows = 0f,
            timestampMs = clockMs,
        )

    private fun boxAt(cx: Float, cy: Float): NormRect = NormRect(
        left = cx - BOX_WIDTH / 2f,
        top = cy - BOX_HEIGHT / 2f,
        right = cx + BOX_WIDTH / 2f,
        bottom = cy + BOX_HEIGHT / 2f,
    )

    /**
     * Where the solver would draw the yellow frame right now, read from the solver and not
     * from the published state: the state carries the measurements of the verb it is holding,
     * which can be 250 ms old, and this suite is about the live position.
     */
    private fun drawnCx(solver: GuidanceSolver): Float {
        val centre = solver.frameCentre
        assertTrue("the solver must have measured a frame by now", centre != null)
        return requireNotNull(centre).first
    }

    /**
     * The four corners out of a `subject=0.281,0.277,0.571,0.637 ...` trace detail, in the
     * order the solver writes them.
     */
    private fun subjectFromDetail(detail: String): List<Float> {
        val field = detail.substringAfter("subject=").substringBefore(" ").trim()
        return field.split(",").map { it.trim().toFloat() }
    }

    /**
     * A deterministic +/-[JITTER] sequence, so a failure is reproducible to the frame.
     *
     * The same linear congruential generator as the frame-tracking suite, for the same reason:
     * the same numbers on every JVM and every Kotlin version, which is what makes this a
     * regression test rather than a flake.
     */
    private fun pseudoRandomJitter(count: Int): FloatArray {
        var state = LCG_SEED
        return FloatArray(count) {
            state = state * LCG_MULTIPLIER + LCG_INCREMENT
            val unit = ((state ushr 16) and 0x7FFF) / 0x7FFE.toFloat()
            (unit * 2f - 1f) * JITTER
        }
    }

    private companion object {

        /** Vertical centre, and the target's centre: the viewfinder. */
        const val CENTRE = 0.5f

        /** Where the subject sits while the hand is still. */
        const val STILL_CX = 0.5f

        /** Box extents: any valid size works, the frame only translates. */
        const val BOX_WIDTH = 0.20f
        const val BOX_HEIGHT = 0.24f

        /** Frames fed before a measurement, so the drawn box has settled onto the subject. */
        const val SEED_FRAMES = 12

        /** 30 fps, the preview rate every frame count here is quoted at. */
        const val FRAME_MS = 33L

        /**
         * The detector's measured wander on a still phone: +/-3% of the frame.
         *
         * WHY 3% and not the 1% 0.9.8 assumed: see the class KDoc. The trace's `from target=`
         * moved by up to 6.5% between publishes 7 frames apart, and a peak-to-peak swing of
         * that size is a per-frame amplitude of about +/-3.3%.
         */
        const val JITTER = 0.03f

        /** How long the still-phone test runs: two seconds at 30 fps. */
        const val JITTER_FRAMES = 60

        /**
         * No visible shiver: 0.05% of the frame, half a pixel on a 1080-wide preview.
         *
         * WHY this tight: the filter holds the drawn position outright rather than damping it,
         * so the expected movement is exactly zero. The slack exists for a correct
         * implementation that holds differently, not for a filter that averages - the 0.9.8
         * filter moved the box by 2.19% on this input.
         */
        const val JITTER_EPSILON = 0.0005f

        /** A deliberate repositioning of the phone, just above the 4% dead band. */
        const val PAN_STEP = 0.05f

        /** At most two frames for a deliberate move to be drawn. */
        const val PAN_SETTLE_FRAMES = 2

        /** Frames watched after the pan, to prove it then holds. */
        const val SETTLE_WATCH_FRAMES = 12

        /** Within 0.5% of the destination is "there": the eye cannot see the difference. */
        const val SETTLE_TOLERANCE = 0.005f

        /** A continuous pan: 2% of the frame per frame, 60% per second. */
        const val PAN_SPEED = 0.02f

        /** Frames the pan runs for: two seconds at 30 fps. */
        const val PAN_FRAMES = 60

        /** Frames skipped before the pan's lag is measured, so the dead band filling is not it. */
        const val PAN_ONSET_FRAMES = 12

        /** A pan may trail by at most 5% of the frame while it is under way. */
        const val PAN_LAG_BOUND = 0.05f

        /** Frames watched after the hand stops, with the jitter still running. */
        const val REST_FRAMES = 30

        /** Exact comparison for quantities that are arithmetic on the same floats. */
        const val EXACT = 0f

        const val LCG_SEED = 0x2545F491L
        const val LCG_MULTIPLIER = 6364136223846793005L
        const val LCG_INCREMENT = 1442695040888963407L
    }
}
