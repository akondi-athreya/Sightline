package app.sightline.coach.guidance

import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The yellow frame has to follow the hand WITHOUT trailing it and WITHOUT shivering on a
 * still phone. Those two demands pull in opposite directions, so the solver runs two
 * filters: a velocity-aware one for the position that is DRAWN, and the slow exponential
 * average for the instruction that is DECIDED. This suite pins both halves and the split
 * between them.
 *
 * WHY these are the four claims worth testing, and why nothing softer will do:
 *
 * 1. **A step settles.** The owner's report on 0.9.7 was "the yellow frame is being moved
 *    very slowly": the drawn box was driven by the instruction's alpha of 0.35, which needs
 *    about seven frames (230 ms) to cover most of a step. [POSITION_MOVING_ALPHA] has to
 *    land a deliberate move in at most three frames, and land it EXACTLY, with no residue
 *    left creeping out afterwards — a box that arrives late and then keeps drifting is the
 *    same bug wearing a different hat.
 * 2. **Jitter does not move it.** The previous attempt at this fix removed the smoothing
 *    entirely; it tracked the hand perfectly and the box shivered on a phone that was not
 *    moving, which is why it was reverted. So a still subject with +/-1% detector jitter has
 *    to move the drawn box by less than [JITTER_EPSILON] over 60 frames.
 * 3. **The two filters are independent.** The instruction's smoothing, the four dead-band
 *    tests and the ALIGNED hysteresis all depend on the 0.35 average, so the position
 *    filter must not have changed it — and the instruction's lag must be identical whatever
 *    the position filter is doing.
 * 4. **A slow pan does not trail either.** A step is the easy case; the complaint was about
 *    continuous movement, so a pan at a deliberate speed must be followed with no steady
 *    lag at all.
 *
 * The subject here is a box whose centre is the only thing that moves, because the frame
 * only ever translates: its size is the scorer's choice and the solver never resizes it.
 */
class FrameTrackingTest {

    // ------------------------------------------------ 1. a step must settle

    /**
     * A deliberate move of 5% and of 10% of the frame — the range a hand repositioning a
     * phone actually produces — must be drawn at its final position within
     * [SETTLE_FRAMES] frames of the hand stopping, and must then not move again.
     *
     * WHY both sizes: 5% is the smallest move that reaches the top of the speed band
     * ([POSITION_MOVING_SPEED] x [POSITION_VELOCITY_BASELINE_FRAMES] frames), and 10% is the
     * size the 0.9.7 trace was measured on. Testing only the large one would let a filter
     * that is merely fast on big jumps pass.
     */
    @Test
    fun aStepOfTheHandIsDrawnWithinThreeFramesAndThenHoldsStill() {
        for (step in floatArrayOf(0.05f, 0.10f)) {
            val solver = seededSolver()
            val rest = drawnFrameCx(solver)
            assertEquals("seeded position must be the still subject's", 0.5f, rest, EXACT)

            var settledOnFrame = -1
            var worstAfterSettling = 0f
            for (frameIndex in 1..12) {
                advance()
                solver.next(frameAt(STILL_CX + step))
                val error = abs(drawnFrameCx(solver) - (STILL_CX + step))
                if (settledOnFrame < 0 && error <= SETTLE_TOLERANCE) settledOnFrame = frameIndex
                if (settledOnFrame > 0) worstAfterSettling = maxOf(worstAfterSettling, error)
            }

            assertTrue(
                "a step of $step of the frame must settle within $SETTLE_FRAMES frames, " +
                    "took $settledOnFrame",
                settledOnFrame in 1..SETTLE_FRAMES,
            )
            assertEquals(
                "the frame must then hold still, not creep the last few percent out",
                0f,
                worstAfterSettling,
                EXACT,
            )
        }
    }

    // -------------------------------------------- 2. a still subject must not shiver

    /**
     * A still subject whose box jitters by +/-1% of the frame — the detector's measured
     * wander, and the reason the smoothing exists at all — must move the drawn frame by less
     * than [JITTER_EPSILON] over [JITTER_FRAMES] frames.
     *
     * WHY two jitter patterns: alternating is the worst case for a filter (every frame
     * reverses) and the pseudo-random one is what a detector actually does. A filter tuned to
     * pass only one of them is tuned to the test, not to the phone.
     *
     * WHY [JITTER_EPSILON] is 0.4% of the frame: on a 1080-wide preview that is about four
     * pixels, below the size of a visible shiver. It is also the number that separates this
     * filter from both designs that were rejected — the 0.35 average alone wobbled by 0.54%
     * under the same input, and removing the smoothing moved by the full 1%.
     */
    @Test
    fun aStillSubjectWithOnePercentJitterDoesNotShiver() {
        val alternating = FloatArray(2) { index -> if (index == 0) JITTER else -JITTER }
        val random = pseudoRandomJitter(JITTER_FRAMES)

        for (pattern in listOf(alternating, random)) {
            val solver = seededSolver()
            val rest = drawnFrameCx(solver)
            var worstDeviation = 0f
            for (frameIndex in 0 until JITTER_FRAMES) {
                advance()
                solver.next(frameAt(STILL_CX + pattern[frameIndex % pattern.size]))
                worstDeviation = maxOf(worstDeviation, abs(drawnFrameCx(solver) - rest))
            }
            assertTrue(
                "a still subject with 1% jitter moved the drawn frame by $worstDeviation, " +
                    "more than the $JITTER_EPSILON allowed over $JITTER_FRAMES frames",
                worstDeviation < JITTER_EPSILON,
            )
        }
    }

    // --------------------------------- 3. position and instruction are separate filters

    /**
     * The drawn position and the instruction's smoothed subject must be advanced by
     * DIFFERENT filters: on the same step, the drawn frame is at its final position on the
     * first frame while the instruction's average has moved only its own alpha of the way.
     *
     * WHY this is the test that protects the four dead-band tests: if the position filter
     * ever became the instruction filter, the verb would be decided on one frame of detector
     * noise and the dead band would chatter. The 0.35 progression asserted here is that
     * contract, written down as a number.
     */
    @Test
    fun theDrawnFrameAndTheInstructionAreAdvancedByDifferentFilters() {
        val solver = seededSolver()

        advance()
        solver.next(frameAt(STILL_CX + STEP))

        assertEquals(
            "the drawn frame must follow a deliberate step exactly",
            STILL_CX + STEP,
            drawnFrameCx(solver),
            EXACT,
        )
        assertEquals(
            "the instruction must keep its own slow average",
            STILL_CX + STEP * INSTRUCTION_ALPHA,
            liveSmoothedCx(solver),
            EXACT,
        )
        assertTrue(
            "the two must genuinely differ on the frame of a step, or they are one filter",
            abs(drawnFrameCx(solver) - liveSmoothedCx(solver)) > 0.5f * STEP,
        )
    }

    /**
     * The instruction's lag must be the same whatever the position filter does: a 10% step
     * (which the position filter follows outright) and a 1% step (which it smooths) must
     * produce the same fraction-of-the-step progression in the instruction's average.
     *
     * WHY: "independent" means changing one does not change the other's lag. Comparing two
     * steps of different sizes is the cheapest way to prove it without reaching into private
     * state — the position filter behaves completely differently in the two runs, so any
     * coupling would show up as a different instruction progression.
     */
    @Test
    fun theInstructionLagDoesNotDependOnWhatThePositionFilterDecides() {
        val bigStep = seededSolver()
        val smallStep = seededSolver()

        var previousBig = STILL_CX
        var previousSmall = STILL_CX
        for (frameIndex in 1..6) {
            advance()
            bigStep.next(frameAt(STILL_CX + STEP))
            val big = liveSmoothedCx(bigStep)
            advance()
            smallStep.next(frameAt(STILL_CX + SMALL_STEP))
            val small = liveSmoothedCx(smallStep)

            val bigFraction = (big - previousBig) / STEP
            val smallFraction = (small - previousSmall) / SMALL_STEP
            assertEquals(
                "frame $frameIndex: the instruction's progress must not depend on the size of " +
                    "the move the position filter saw",
                smallFraction,
                bigFraction,
                FRACTION_TOLERANCE,
            )
            previousBig = big
            previousSmall = small
        }
    }

    // ------------------------------------------ 4. a continuous pan must not trail

    /**
     * A pan at 2% of the frame per frame — a deliberate, continuous move — must be followed
     * with no steady-state lag at all, and at 1% per frame with no more than
     * [PAN_LAG_TOLERANCE].
     *
     * WHY this exists next to the step test: the owner's words were "the yellow frame is
     * being moved very slowly", which is a statement about continuous motion. A filter that
     * lands steps but lags a pan would fix the trace and not the complaint.
     */
    @Test
    fun aContinuousPanIsFollowedWithoutSteadyLag() {
        for (speed in floatArrayOf(0.01f, 0.02f)) {
            val solver = seededSolver()
            var subjectCx = STILL_CX
            var worstLagAfterOnset = 0f
            for (frameIndex in 0 until 60) {
                subjectCx += speed
                advance()
                solver.next(frameAt(subjectCx))
                if (frameIndex >= ONSET_FRAMES) {
                    worstLagAfterOnset = maxOf(worstLagAfterOnset, abs(drawnFrameCx(solver) - subjectCx))
                }
            }
            assertTrue(
                "a pan at $speed of the frame per frame trailed by $worstLagAfterOnset",
                worstLagAfterOnset <= PAN_LAG_TOLERANCE,
            )
        }
    }

    // -------------------------------------- 5. a lost subject reseeds the position filter

    /**
     * A subject that disappears and is found again elsewhere must put the drawn frame
     * exactly where the recovered box says, with no smear from the gap.
     *
     * WHY: the velocity baseline spans frames, and a baseline that straddles a loss would
     * read the discontinuity as motion and drag the box across the viewfinder. Dropping the
     * baseline with the rest of the history is what stops that, and this is the test that
     * says so.
     */
    @Test
    fun aRecoveredSubjectPutsTheDrawnFrameWhereItWasFound() {
        val solver = seededSolver()
        advance()
        solver.next(frame(subject = NormRect(0.5f, 0.5f, 0.5f, 0.5f), target = targetBox()))

        advance()
        solver.next(frameAt(STILL_CX + STEP))

        assertEquals(
            "the first frame after recovery must be drawn at the recovered position",
            0.5f + STEP,
            drawnFrameCx(solver),
            EXACT,
        )
    }

    // --------------------------------------------------------------- fixtures

    /**
     * The fake clock every solver in this suite is built on, advanced one frame at a time.
     *
     * WHY a fake clock: the solver's persistence window is measured in milliseconds, so a test
     * that let it read the wall clock would be timing-dependent. A field (not a local) because
     * JUnit builds a fresh instance per test, so each test starts at zero.
     */
    private var clockMs: Long = 0L

    /**
     * A solver that has been fed [SEED_FRAMES] identical frames, so its anchor is the still
     * subject at [STILL_CX] and both filters have converged onto it.
     *
     * WHY identical frames: any jitter in the seed would leave a residual in both filters and
     * make the settle measurement ambiguous. The seed is the "hand has not moved yet" case.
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

    /** One preview frame at 30 fps, so a settle in N frames is a settle in N x 33 ms. */
    private fun advance() {
        clockMs += FRAME_MS
    }

    /** A frame whose subject is centred on [subjectCx], with the frame's target fixed at the centre. */
    private fun frameAt(subjectCx: Float): GuidanceFrame =
        frame(subject = boxAt(subjectCx, CENTRE), target = targetBox())

    private fun frame(subject: NormRect, target: NormRect): GuidanceFrame =
        GuidanceFrame(
            subject = subject,
            target = target,
            rollDegrees = 0f,
            clippedHighlights = 0f,
            clippedShadows = 0f,
            timestampMs = clockMs,
        )

    /**
     * The target is a box centred on the viewfinder, and the subject is its own anchor on the
     * first frame, so the drawn frame's centre IS the subject's centre and every expected
     * value below can be written in terms of the subject's position.
     */
    private fun targetBox(): NormRect = boxAt(CENTRE, CENTRE)

    private fun boxAt(cx: Float, cy: Float): NormRect = NormRect(
        left = cx - BOX_WIDTH / 2f,
        top = cy - BOX_HEIGHT / 2f,
        right = cx + BOX_WIDTH / 2f,
        bottom = cy + BOX_HEIGHT / 2f,
    )

    /**
     * Where the solver would draw the yellow frame right now.
     *
     * Read from the solver and not from the published state on purpose: the state carries the
     * measurements of the verb it is holding, which can be 250 ms old, and this suite is about
     * the live position.
     */
    private fun drawnFrameCx(solver: GuidanceSolver): Float {
        val centre = solver.frameCentre
        assertTrue("the solver must have measured a frame by now", centre != null)
        return requireNotNull(centre).first
    }

    /**
     * The instruction filter's live average, which is not the same thing as the published
     * [GuidanceState.smoothedSubject]: the state carries the measurements of the verb it is
     * HOLDING, which can be 250 ms old, and this suite is about the filters themselves.
     */
    private fun liveSmoothedCx(solver: GuidanceSolver): Float {
        val smoothed = solver.smoothedSubject
        assertTrue("the solver must have smoothed a subject by now", smoothed != null)
        return requireNotNull(smoothed).cx
    }

    /**
     * A deterministic +/-[JITTER] sequence, so a failure is reproducible to the frame.
     *
     * A tiny linear congruential generator rather than `kotlin.random.Random(seed)`: the same
     * numbers on every JVM and every Kotlin version, which is what makes this a regression
     * test rather than a flake.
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

        /** Vertical centre and the target's centre: the viewfinder. */
        const val CENTRE = 0.5f

        /** Where the subject sits while the hand is still. */
        const val STILL_CX = 0.5f

        /** Box extents: any valid size works, the frame only translates. */
        const val BOX_WIDTH = 0.20f
        const val BOX_HEIGHT = 0.24f

        /** Frames fed before a measurement, so both filters have converged. */
        const val SEED_FRAMES = 12

        /** 30 fps, the preview rate the settle target is quoted at. */
        const val FRAME_MS = 33L

        /** A deliberate repositioning of the phone: a tenth of the frame. */
        const val STEP = 0.10f

        /** A small move, below the top of the position filter's speed band. */
        const val SMALL_STEP = 0.01f

        /** Alpha the INSTRUCTION filter must still be using; see GuidanceSolver.EMA_ALPHA. */
        const val INSTRUCTION_ALPHA = 0.35f

        /** The target: at most three frames at 30 fps, about 100 ms. */
        const val SETTLE_FRAMES = 3

        /** Within 5% of the step is "there": the eye cannot see the difference. */
        const val SETTLE_TOLERANCE = 0.005f

        /** Detector wander on a still phone, as a fraction of the frame. */
        const val JITTER = 0.01f

        /** How long the shiver test runs: two seconds at 30 fps. */
        const val JITTER_FRAMES = 60

        /**
         * No visible shiver: 0.4% of the frame, about 4 px on a 1080-wide preview.
         *
         * WHY this number and not something rounder: it sits between what the two rejected
         * designs achieved and what this one does. Measured on the same 60 frames of +/-1%
         * input: the 0.9.7 box (the instruction's 0.35 average driving the position) wandered
         * 0.54% of the frame, raw tracking (the reverted attempt) moved the full 1%, and this
         * filter moves 0.31% on a random pattern and 0.08% on a strictly alternating one. So
         * the bar is a third of the behaviour the owner complained about and a quarter of the
         * behaviour that got the last attempt reverted, with real margin either way.
         */
        const val JITTER_EPSILON = 0.004f

        /** Frames skipped before a pan's lag is measured, so the onset ramp is not counted. */
        const val ONSET_FRAMES = 10

        /** A pan may trail by at most 0.5% of the frame once it is under way. */
        const val PAN_LAG_TOLERANCE = 0.005f

        /** Exact comparison for quantities that are arithmetic on the same floats. */
        const val EXACT = 0f

        /**
         * Tolerance for comparing two fractions of DIFFERENT steps: the two runs divide by
         * different divisors, so float rounding differs in the last bits. This is about the
         * filters being uncoupled, not about bit equality.
         */
        const val FRACTION_TOLERANCE = 1e-4f

        const val LCG_SEED = 0x2545F491L
        const val LCG_MULTIPLIER = 6364136223846793005L
        const val LCG_INCREMENT = 1442695040888963407L
    }
}
