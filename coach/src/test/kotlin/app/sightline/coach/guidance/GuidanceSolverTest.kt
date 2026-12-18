package app.sightline.coach.guidance

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Behavioural tests for [GuidanceSolver].
 *
 * Every test drives the solver through an injected fake clock, so the
 * 250 ms persistence window and the frame-count hysteresis are exercised
 * deterministically instead of depending on wall time.
 *
 * WHY this suite is shaped the way it is: the first version of it was green
 * while the solver was wrong in six separate ways. Every threshold is now
 * pinned by a case just inside AND just outside its boundary, every rejection
 * path is driven from the middle of a healthy stream (the only place a real
 * detector loses a subject), and every invariant that a mutation could silently
 * break - the validation point, the history reset, the streak reset, the
 * verb/delta pairing - has a test that fails when the rule is removed.
 */
class GuidanceSolverTest {

    /** Fake time in milliseconds, advanced by the tests themselves. */
    private var nowMs: Long = 0L

    /** The injected clock. Deliberately a property so every solver sees the same time. */
    private val clock: () -> Long = { nowMs }

    @Before
    fun setUp() {
        nowMs = 0L
    }

    // ---------------------------------------------------------------- helpers

    private fun rect(centerX: Float, centerY: Float, width: Float, height: Float): NormRect =
        NormRect(
            left = centerX - width / 2f,
            top = centerY - height / 2f,
            right = centerX + width / 2f,
            bottom = centerY + height / 2f
        )

    /** Target box: dead centre, 0.4 of the frame tall. Scale ratio is relative to this height. */
    private val target: NormRect = rect(0.5f, 0.5f, 0.5f, 0.4f)

    /** Subject box that exactly matches [target]. */
    private val centred: NormRect = rect(0.5f, 0.5f, 0.5f, 0.4f)

    private fun frame(
        subject: NormRect,
        roll: Float = 0f,
        highlights: Float = 0f,
        shadows: Float = 0f,
        targetBox: NormRect = target
    ): GuidanceFrame = GuidanceFrame(
        subject = subject,
        target = targetBox,
        rollDegrees = roll,
        clippedHighlights = highlights,
        clippedShadows = shadows,
        timestampMs = nowMs
    )

    private fun advance(byMs: Long) {
        nowMs += byMs
    }

    /** Float comparison without relying on a float overload that JUnit 4 does not have. */
    private fun assertNear(expected: Float, actual: Float, delta: Float = 1e-4f) {
        assertEquals(expected.toDouble(), actual.toDouble(), delta.toDouble())
    }

    private fun solverWithZoom(): GuidanceSolver = GuidanceSolver(zoomAvailable = true, clock = clock)

    private fun solverWithoutZoom(): GuidanceSolver = GuidanceSolver(zoomAvailable = false, clock = clock)

    /** The live smoothed box, which is not necessarily the one published in the state. */
    private fun liveSubject(solver: GuidanceSolver): NormRect =
        checkNotNull(solver.smoothedSubject) { "the solver must have a smoothed subject by now" }

    /**
     * Asserts the invariant that a state never contradicts itself: the sign of
     * the published measurement agrees with the verb published beside it.
     *
     * This is what a closed-loop controller and an arrow-drawing UI both rely
     * on, so it is checked on every state the consistency tests produce.
     */
    private fun assertVerbAgreesWithDeltas(state: GuidanceState) {
        when (state.verb) {
            GuidanceVerb.MOVE_RIGHT -> assertTrue(
                "MOVE_RIGHT must carry a positive deltaCx, was ${state.deltaCx}",
                state.deltaCx > 0f
            )
            GuidanceVerb.MOVE_LEFT -> assertTrue(
                "MOVE_LEFT must carry a negative deltaCx, was ${state.deltaCx}",
                state.deltaCx < 0f
            )
            GuidanceVerb.MOVE_DOWN -> assertTrue(
                "MOVE_DOWN must carry a positive deltaCy, was ${state.deltaCy}",
                state.deltaCy > 0f
            )
            GuidanceVerb.MOVE_UP -> assertTrue(
                "MOVE_UP must carry a negative deltaCy, was ${state.deltaCy}",
                state.deltaCy < 0f
            )
            GuidanceVerb.ZOOM_IN, GuidanceVerb.STEP_CLOSER -> assertTrue(
                "a too-small subject must carry a ratio above 1, was ${state.scaleRatio}",
                state.scaleRatio > 1f
            )
            GuidanceVerb.ZOOM_OUT, GuidanceVerb.STEP_BACK -> assertTrue(
                "a too-large subject must carry a ratio below 1, was ${state.scaleRatio}",
                state.scaleRatio < 1f
            )
            else -> Unit
        }
    }

    /** Asserts a state carries no non-finite number anywhere a consumer divides by it. */
    private fun assertMeasurementsAreFinite(state: GuidanceState) {
        assertTrue("deltaCx must be finite", state.deltaCx.isFinite())
        assertTrue("deltaCy must be finite", state.deltaCy.isFinite())
        assertTrue("scaleRatio must be finite", state.scaleRatio.isFinite())
        assertTrue("published box must be finite", state.smoothedSubject.hasFiniteCorners())
    }

    // ------------------------------------------------------- geometry basics

    @Test
    fun scaledAboutCenterKeepsTheCentreAndScalesTheExtent() {
        val original = rect(0.4f, 0.6f, 0.2f, 0.1f)
        val doubled = original.scaledAboutCenter(2f, 3f)

        assertNear(0.4f, doubled.cx)
        assertNear(0.6f, doubled.cy)
        assertNear(0.4f, doubled.width)
        assertNear(0.3f, doubled.height)
    }

    @Test
    fun isValidRejectsNonFiniteAndOutOfEnvelopeBoxes() {
        // A real box, including one that hangs off the frame, is valid: that is
        // a correctable framing state, not a broken measurement.
        assertTrue(centred.isValid())
        assertTrue(NormRect(left = -0.2f, top = 0.1f, right = 1.4f, bottom = 0.9f).isValid())

        // Infinities used to satisfy `width > 0` and let an infinite delta out.
        assertFalse(NormRect(0f, 0f, Float.POSITIVE_INFINITY, 1f).isValid())
        assertFalse(NormRect(0f, 0f, 1f, Float.POSITIVE_INFINITY).isValid())
        assertFalse(NormRect(Float.NEGATIVE_INFINITY, 0f, 1f, 1f).isValid())

        // NaN used to make every rule comparison false, i.e. look perfect.
        assertFalse(NormRect(Float.NaN, 0f, 1f, 1f).isValid())
        assertFalse(NormRect(0f, Float.NaN, 1f, 1f).isValid())

        // Numerically degenerate extents cannot produce an honest ratio. The
        // width here is about 1.2e-7 of the frame: positive, finite, inside the
        // envelope, and still not a measurable box.
        assertFalse(NormRect(0.5f, 0.5f, 0.5f, 0.5f).isValid())
        assertFalse(NormRect(0.5f, 0.5f, 0.5000001f, 0.9f).isValid())

        // A corner far outside any plausible detection is a corrupted value.
        assertFalse(NormRect(0f, 0f, NormRect.MAX_COORDINATE_MAGNITUDE + 1f, 1f).isValid())
    }

    // -------------------------------------------- test 1: aligned after exactly 5

    @Test
    fun alignedArrivesOnTheFifthFrameAndNotBefore() {
        val solver = solverWithZoom()
        val seen = mutableListOf<GuidanceState>()

        repeat(5) {
            seen.add(solver.next(frame(centred)))
            advance(100L)
        }

        // Frames 1-4 are steady but not yet proven aligned.
        for (index in 0 until 4) {
            assertEquals(
                "frame ${index + 1} must not be aligned yet",
                GuidanceVerb.HOLD_STILL,
                seen[index].verb
            )
            assertFalse("frame ${index + 1} must not report alignment", seen[index].isAligned)
        }

        // The fifth consecutive correct frame is the one that earns it.
        assertEquals(GuidanceVerb.ALIGNED, seen[4].verb)
        assertTrue(seen[4].isAligned)
        assertTrue(seen[4].changedThisFrame)
    }

    @Test
    fun alignedStreakRestartsWhenASingleBadFrameInterruptsIt() {
        val solver = solverWithZoom()

        // Four correct frames, one short of the latch.
        repeat(4) {
            solver.next(frame(centred))
            advance(100L)
        }

        // A drifted frame wipes the streak.
        val interrupt = solver.next(frame(rect(0.9f, 0.5f, 0.5f, 0.4f)))
        assertFalse("a bad frame must break the aligned streak", interrupt.isAligned)
        advance(100L)

        // Four correct frames are not enough again: the count restarted at zero.
        repeat(4) {
            val state = solver.next(frame(centred))
            assertFalse("alignment must not latch on a restarted streak", state.isAligned)
            advance(100L)
        }
    }

    // ------------------------------------- test 2: horizontal sign convention

    @Test
    fun subjectLeftOfTargetEmitsMoveRight() {
        val solver = solverWithZoom()
        // Subject centre at 0.2, target centre at 0.5 -> deltaCx = +0.3, far past tolerance.
        val subjectLeftOfTarget = rect(0.2f, 0.5f, 0.2f, 0.4f)

        val state = solver.next(frame(subjectLeftOfTarget))

        assertTrue("deltaCx must be positive when the subject is left of target", state.deltaCx > 0.07f)
        assertEquals(GuidanceVerb.MOVE_RIGHT, state.verb)
    }

    @Test
    fun subjectRightOfTargetEmitsMoveLeft() {
        val solver = solverWithZoom()
        val subjectRightOfTarget = rect(0.8f, 0.5f, 0.2f, 0.4f)

        val state = solver.next(frame(subjectRightOfTarget))

        assertTrue("deltaCx must be negative when the subject is right of target", state.deltaCx < -0.07f)
        assertEquals(GuidanceVerb.MOVE_LEFT, state.verb)
    }

    @Test
    fun subjectAboveTargetEmitsMoveDownAndBelowEmitsMoveUp() {
        // Same sign convention on the vertical axis: a subject above its target
        // (deltaCy > 0) has to travel down inside the frame.
        val above = solverWithZoom().next(frame(rect(0.5f, 0.2f, 0.5f, 0.4f)))
        assertTrue(above.deltaCy > 0.07f)
        assertEquals(GuidanceVerb.MOVE_DOWN, above.verb)

        val below = solverWithZoom().next(frame(rect(0.5f, 0.8f, 0.5f, 0.4f)))
        assertTrue(below.deltaCy < -0.07f)
        assertEquals(GuidanceVerb.MOVE_UP, below.verb)
    }

    // --------------------------------------------- test 3: distance correction

    @Test
    fun smallSubjectZoomsInOrStepsCloser() {
        // Height 0.2 against a 0.4 target -> scale ratio 2.0, subject far too small.
        val tooSmall = rect(0.5f, 0.5f, 0.2f, 0.2f)

        val withZoom = solverWithZoom().next(frame(tooSmall))
        assertEquals(GuidanceVerb.ZOOM_IN, withZoom.verb)
        assertNear(2f, withZoom.scaleRatio)

        val withoutZoom = solverWithoutZoom().next(frame(tooSmall))
        assertEquals(GuidanceVerb.STEP_CLOSER, withoutZoom.verb)
    }

    @Test
    fun largeSubjectZoomsOutOrStepsBack() {
        // Height 0.7 against a 0.4 target -> scale ratio 0.571, subject too large.
        val tooLarge = rect(0.5f, 0.5f, 0.7f, 0.7f)

        val withZoom = solverWithZoom().next(frame(tooLarge))
        assertEquals(GuidanceVerb.ZOOM_OUT, withZoom.verb)

        val withoutZoom = solverWithoutZoom().next(frame(tooLarge))
        assertEquals(GuidanceVerb.STEP_BACK, withoutZoom.verb)
    }

    // ------------------------------------------- test 4: horizon beats framing

    @Test
    fun rollWinsOverAPositionError() {
        val offCentre = rect(0.2f, 0.5f, 0.2f, 0.4f)

        assertEquals(GuidanceVerb.LEVEL_HORIZON, solverWithZoom().next(frame(offCentre, roll = 5f)).verb)
        assertEquals(GuidanceVerb.LEVEL_HORIZON, solverWithZoom().next(frame(offCentre, roll = -5f)).verb)

        // Just inside tolerance: the framing error must win instead.
        assertEquals(GuidanceVerb.MOVE_RIGHT, solverWithZoom().next(frame(offCentre, roll = 1.4f)).verb)
    }

    // ---------------------------------------- test 5: exposure beats everything

    @Test
    fun clippedHighlightsWinsOverEverythingElse() {
        // Wrong in every possible way at once: tiny, off-centre, tilted, and both clipped.
        val everythingWrong = rect(0.1f, 0.9f, 0.1f, 0.1f)

        val state = solverWithZoom().next(
            frame(everythingWrong, roll = 20f, highlights = 0.06f, shadows = 0.5f)
        )

        assertEquals(GuidanceVerb.REDUCE_EXPOSURE, state.verb)
    }

    @Test
    fun clippedShadowsWinsOverRollAndFraming() {
        val offCentre = rect(0.2f, 0.5f, 0.2f, 0.4f)

        val state = solverWithZoom().next(frame(offCentre, roll = 20f, shadows = 0.25f))

        assertEquals(GuidanceVerb.INCREASE_EXPOSURE, state.verb)
    }

    @Test
    fun exposureAtTheThresholdIsNotACorrection() {
        // The rules use a strict greater-than, so exactly 0.05 is still acceptable.
        val state = solverWithZoom().next(frame(centred, highlights = 0.05f))
        assertEquals(GuidanceVerb.HOLD_STILL, state.verb)
    }

    // ------------------------------- test 5b: every threshold, both sides of it

    @Test
    fun positionToleranceIsPinnedOnBothSides() {
        // 0.06 off centre: inside the 0.07 tolerance, so no correction. This is
        // the case that catches a tolerance narrowed to 0.05.
        val justInside = solverWithZoom().next(frame(rect(0.44f, 0.5f, 0.5f, 0.4f)))
        assertNear(0.06f, justInside.deltaCx, 1e-4f)
        assertEquals(GuidanceVerb.HOLD_STILL, justInside.verb)

        // 0.08 off centre: outside, so the correction fires. This is the case
        // that catches a tolerance widened past 0.07.
        val justOutside = solverWithZoom().next(frame(rect(0.42f, 0.5f, 0.5f, 0.4f)))
        assertNear(0.08f, justOutside.deltaCx, 1e-4f)
        assertEquals(GuidanceVerb.MOVE_RIGHT, justOutside.verb)

        // The same boundary on the vertical axis.
        assertEquals(
            GuidanceVerb.HOLD_STILL,
            solverWithZoom().next(frame(rect(0.5f, 0.44f, 0.5f, 0.4f))).verb
        )
        assertEquals(
            GuidanceVerb.MOVE_DOWN,
            solverWithZoom().next(frame(rect(0.5f, 0.42f, 0.5f, 0.4f))).verb
        )
    }

    @Test
    fun rollLimitIsPinnedOnBothSides() {
        // 1.7 degrees: past the 1.5 limit, so the horizon wins.
        assertEquals(
            GuidanceVerb.LEVEL_HORIZON,
            solverWithZoom().next(frame(centred, roll = 1.7f)).verb
        )
        // 1.3 degrees: inside the limit, so it is not a correction.
        assertEquals(GuidanceVerb.HOLD_STILL, solverWithZoom().next(frame(centred, roll = 1.3f)).verb)
        // Negative roll is the same magnitude of error.
        assertEquals(
            GuidanceVerb.LEVEL_HORIZON,
            solverWithZoom().next(frame(centred, roll = -1.7f)).verb
        )
    }

    @Test
    fun shadowClipLimitIsPinnedOnBothSides() {
        // 0.18 crushed: below the 0.20 limit, so nothing to do. This is the case
        // that catches the limit being lowered to 0.15.
        assertEquals(GuidanceVerb.HOLD_STILL, solverWithZoom().next(frame(centred, shadows = 0.18f)).verb)
        // 0.22 crushed: past the limit, so the exposure correction fires.
        assertEquals(
            GuidanceVerb.INCREASE_EXPOSURE,
            solverWithZoom().next(frame(centred, shadows = 0.22f)).verb
        )
    }

    @Test
    fun scaleInLimitIsPinnedOnBothSides() {
        // Ratio 0.4 / 0.31 = 1.29: past the 1.25 limit but short of 1.30, so it
        // must zoom in. This is the case that catches the limit being raised.
        val slightlySmall = solverWithZoom().next(frame(rect(0.5f, 0.5f, 0.5f, 0.31f)))
        assertTrue("ratio must be above the limit", slightlySmall.scaleRatio > 1.25f)
        assertTrue("ratio must be below the raised limit", slightlySmall.scaleRatio < 1.30f)
        assertEquals(GuidanceVerb.ZOOM_IN, slightlySmall.verb)

        // Ratio 0.4 / 0.34 = 1.18: inside the limit, so no zoom. This is the
        // case that catches the limit being lowered.
        val nearlyRightSize = solverWithZoom().next(frame(rect(0.5f, 0.5f, 0.5f, 0.34f)))
        assertEquals(GuidanceVerb.HOLD_STILL, nearlyRightSize.verb)
    }

    // --------------------------------------- test 6: one jittery frame is ignored

    @Test
    fun aSingleJitteryFrameDoesNotChangeTheEmittedVerb() {
        val solver = solverWithZoom()
        val leftOfTarget = rect(0.2f, 0.5f, 0.2f, 0.4f)

        var state = solver.next(frame(leftOfTarget))
        repeat(2) {
            advance(100L)
            state = solver.next(frame(leftOfTarget))
        }
        assertEquals(GuidanceVerb.MOVE_RIGHT, state.verb)

        // One wild detector frame: the box jumps across the frame and collapses.
        advance(100L)
        val jittered = solver.next(frame(rect(1.4f, 0.5f, 0.2f, 0.05f)))

        assertEquals(GuidanceVerb.MOVE_RIGHT, jittered.verb)
        assertFalse(jittered.changedThisFrame)
    }

    @Test
    fun aPersistentChangeDoesEventuallyReplaceTheVerb() {
        val solver = solverWithZoom()
        val leftOfTarget = rect(0.2f, 0.5f, 0.2f, 0.4f)
        solver.next(frame(leftOfTarget))

        // A real, sustained problem: highlights stay clipped from t = 100 ms.
        advance(100L)
        assertEquals(GuidanceVerb.MOVE_RIGHT, solver.next(frame(leftOfTarget, highlights = 0.4f)).verb)
        advance(100L)
        assertEquals(GuidanceVerb.MOVE_RIGHT, solver.next(frame(leftOfTarget, highlights = 0.4f)).verb)
        advance(149L)
        assertEquals(GuidanceVerb.MOVE_RIGHT, solver.next(frame(leftOfTarget, highlights = 0.4f)).verb)

        // 250 ms after it was first seen, the new verb is allowed through.
        advance(1L)
        val settled = solver.next(frame(leftOfTarget, highlights = 0.4f))
        assertEquals(GuidanceVerb.REDUCE_EXPOSURE, settled.verb)
        assertTrue(settled.changedThisFrame)
    }

    // ------------------------------------- test 7: asymmetric aligned hysteresis

    @Test
    fun alignedExitsOnlyAfterThreeBadFrames() {
        val solver = solverWithZoom()
        repeat(5) {
            solver.next(frame(centred))
            advance(100L)
        }
        assertEquals(GuidanceVerb.ALIGNED, solver.next(frame(centred)).verb)

        val drifted = rect(0.9f, 0.5f, 0.2f, 0.4f)

        advance(100L)
        val badFrameOne = solver.next(frame(drifted))
        assertEquals(GuidanceVerb.ALIGNED, badFrameOne.verb)
        assertTrue(badFrameOne.isAligned)

        advance(100L)
        val badFrameTwo = solver.next(frame(drifted))
        assertEquals(GuidanceVerb.ALIGNED, badFrameTwo.verb)
        assertTrue(badFrameTwo.isAligned)

        advance(100L)
        val badFrameThree = solver.next(frame(drifted))
        assertEquals(GuidanceVerb.MOVE_LEFT, badFrameThree.verb)
        assertFalse(badFrameThree.isAligned)
        assertTrue(badFrameThree.changedThisFrame)
    }

    @Test
    fun aGoodFrameInsideTheAlignedLatchResetsTheBadStreak() {
        // The latch tolerates ALIGNED_EXIT_FRAMES consecutive bad frames. A good
        // frame in the middle must restart that count, otherwise two isolated
        // bad frames either side of a correct one drop a latch the user has
        // already earned.
        val solver = solverWithZoom()
        repeat(5) {
            solver.next(frame(centred))
            advance(100L)
        }
        assertEquals(GuidanceVerb.ALIGNED, solver.next(frame(centred)).verb)

        // A drift big enough that the SMOOTHED box is past tolerance, but small
        // enough that one correct frame pulls the average back inside it: the
        // first bad frame leaves the average 0.0875 out, and a correct frame
        // then brings it back to 0.057 out.
        val drifting = rect(0.75f, 0.5f, 0.5f, 0.4f)

        advance(100L)
        assertEquals("first bad frame", GuidanceVerb.ALIGNED, solver.next(frame(drifting)).verb)
        advance(100L)
        assertEquals("the good frame", GuidanceVerb.ALIGNED, solver.next(frame(centred)).verb)
        advance(100L)
        assertEquals("bad frame after the reset", GuidanceVerb.ALIGNED, solver.next(frame(drifting)).verb)
        advance(100L)
        assertEquals(
            "two bad frames either side of a good one must not drop the latch",
            GuidanceVerb.ALIGNED,
            solver.next(frame(drifting)).verb
        )
    }

    // ------------------------------------------------------ test 8: the EMA

    @Test
    fun smoothingHoldsAConstantRectExactlyAndOnlyPartWayOnAStep() {
        // A constant box stays exactly where it is: no drift, therefore no jitter.
        val steadySolver = solverWithZoom()
        val constant = rect(0.3f, 0.5f, 0.2f, 0.4f)
        var steadyState = steadySolver.next(frame(constant))
        repeat(4) {
            advance(100L)
            steadyState = steadySolver.next(frame(constant))
        }
        assertNear(constant.left, steadyState.smoothedSubject.left, 1e-6f)
        assertNear(constant.cx, steadyState.smoothedSubject.cx, 1e-6f)
        assertNear(constant.right, steadyState.smoothedSubject.right, 1e-6f)
        assertEquals(steadyState.smoothedSubject, steadySolver.smoothedSubject)

        // A single step moves the average 35% of the way, not all of it. The
        // live average is read from the solver, because the published state
        // keeps the measurements of the verb it is holding.
        val stepSolver = solverWithZoom()
        stepSolver.next(frame(constant))
        advance(100L)
        stepSolver.next(frame(rect(0.7f, 0.5f, 0.2f, 0.4f)))

        val afterStep = liveSubject(stepSolver)
        assertNear(0.3f + 0.35f * 0.4f, afterStep.cx)
        assertTrue(afterStep.cx > 0.3f)
        assertTrue(afterStep.cx < 0.7f)
    }

    // --------------------------------------------------- test 9: reset()

    @Test
    fun resetRestoresTheInitialState() {
        val solver = solverWithZoom()

        // Build up history: four aligned frames, one short of latching.
        repeat(4) {
            solver.next(frame(centred))
            advance(100L)
        }
        // The fifth frame latches ALIGNED, which is exactly what reset must undo.
        assertEquals(GuidanceVerb.ALIGNED, solver.next(frame(centred)).verb)
        solver.reset()

        // History is gone: no smoothing average left over.
        assertNull(solver.smoothedSubject)

        // The alignment streak restarted, so five more correct frames are needed.
        repeat(4) {
            val state = solver.next(frame(centred))
            assertEquals(GuidanceVerb.HOLD_STILL, state.verb)
            assertFalse(state.isAligned)
            advance(100L)
        }
        assertEquals(GuidanceVerb.ALIGNED, solver.next(frame(centred)).verb)

        // And the first frame after a reset is a fresh start, not a continuation.
        solver.reset()
        val firstFrameAfterReset = solver.next(frame(rect(0.2f, 0.5f, 0.2f, 0.4f)))
        assertEquals(GuidanceVerb.MOVE_RIGHT, firstFrameAfterReset.verb)
        assertTrue(firstFrameAfterReset.changedThisFrame)
        assertNear(0.2f, firstFrameAfterReset.smoothedSubject.cx, 1e-6f)
    }

    // ------------------------------------- test 10: a lost subject, mid-stream

    @Test
    fun zeroAreaSubjectEmitsSubjectLostAndNeverDividesByZero() {
        val solver = solverWithZoom()
        val zeroArea = NormRect(left = 0.5f, top = 0.5f, right = 0.5f, bottom = 0.5f)
        assertFalse(zeroArea.isValid())

        val state = solver.next(frame(zeroArea))

        // "Nothing to correct" would be a lie about a subject that is not there.
        assertEquals(GuidanceVerb.SUBJECT_LOST, state.verb)
        assertFalse(state.isAligned)
        assertNear(0f, state.deltaCx, 0f)
        assertNear(0f, state.deltaCy, 0f)
        assertFalse("scale ratio must not be NaN", state.scaleRatio.isNaN())
        assertFalse("scale ratio must not be infinite", state.scaleRatio.isInfinite())
        assertNear(1f, state.scaleRatio, 0f)

        // A zero-height box with real width is just as degenerate.
        val zeroHeight = NormRect(left = 0.1f, top = 0.5f, right = 0.9f, bottom = 0.5f)
        val second = solver.next(frame(zeroHeight))
        assertEquals(GuidanceVerb.SUBJECT_LOST, second.verb)
        assertMeasurementsAreFinite(second)
    }

    @Test
    fun aSubjectLostMidStreamIsDetectedOnTheVeryNextFrame() {
        // The blocker: three good frames, then the detector hands back a
        // zero-area box at the subject's own centre. The EMA of a good box and
        // a zero-area box is a perfectly valid rectangle, so validating the
        // SMOOTHED box never sees the loss; the raw box is the only witness.
        val solver = solverWithZoom()
        repeat(3) {
            assertEquals(GuidanceVerb.MOVE_RIGHT, solver.next(frame(rect(0.2f, 0.5f, 0.2f, 0.4f))).verb)
            advance(100L)
        }

        val lost = solver.next(frame(NormRect(0.2f, 0.5f, 0.2f, 0.5f)))

        assertEquals(GuidanceVerb.SUBJECT_LOST, lost.verb)
        assertTrue("the loss is a real transition", lost.changedThisFrame)
        assertNear(1f, lost.scaleRatio, 0f)
        assertMeasurementsAreFinite(lost)
    }

    @Test
    fun aSubjectLostAtADifferentCentreIsDetectedOnTheVeryNextFrame() {
        // Same loss, but the ghost box sits somewhere else. The old guard fired
        // 1.3 seconds later, after emitting MOVE_RIGHT and a zoom request with a
        // ratio in the thousands.
        val solver = solverWithZoom()
        repeat(3) {
            solver.next(frame(rect(0.2f, 0.5f, 0.2f, 0.4f)))
            advance(100L)
        }

        val lost = solver.next(frame(NormRect(0.5f, 0.5f, 0.5f, 0.5f)))

        assertEquals(GuidanceVerb.SUBJECT_LOST, lost.verb)
        assertNear(1f, lost.scaleRatio, 0f)
    }

    @Test
    fun aLostSubjectNeverProducesAGhostCorrection() {
        // 400 frames of a lost subject: the whole stream must stay lost, with no
        // correction and no runaway zoom ratio at any point.
        val solver = solverWithZoom()
        repeat(3) {
            solver.next(frame(rect(0.2f, 0.5f, 0.2f, 0.4f)))
            advance(100L)
        }

        val ghost = NormRect(0.5f, 0.5f, 0.5f, 0.5f)
        repeat(400) {
            advance(33L)
            val state = solver.next(frame(ghost))
            assertEquals(GuidanceVerb.SUBJECT_LOST, state.verb)
            assertNear(1f, state.scaleRatio, 0f)
            assertMeasurementsAreFinite(state)
        }
    }

    @Test
    fun losingTheSubjectDropsTheSmoothingHistory() {
        // Recovery must not be diluted by the ghost: the first usable frame
        // after a loss seeds the average outright instead of being blended with
        // the box the subject used to occupy.
        val solver = solverWithZoom()
        repeat(3) {
            solver.next(frame(rect(0.2f, 0.5f, 0.2f, 0.4f)))
            advance(100L)
        }
        assertEquals(GuidanceVerb.SUBJECT_LOST, solver.next(frame(NormRect(0.5f, 0.5f, 0.5f, 0.5f))).verb)

        advance(100L)
        solver.next(frame(centred))

        // 0.5 exactly, not 0.2 blended 35% towards 0.5.
        assertNear(0.5f, liveSubject(solver).cx, 1e-6f)
    }

    @Test
    fun aSubjectLostMidStreamRecoversToASaneVerb() {
        val solver = solverWithZoom()
        repeat(3) {
            solver.next(frame(rect(0.2f, 0.5f, 0.2f, 0.4f)))
            advance(100L)
        }
        assertEquals(GuidanceVerb.SUBJECT_LOST, solver.next(frame(NormRect(0.5f, 0.5f, 0.5f, 0.5f))).verb)

        // The subject comes back, centred. The stream must return to a real
        // instruction and then settle, never to a zoom request derived from the
        // ghost box.
        val seen = mutableListOf<GuidanceVerb>()
        repeat(12) {
            advance(100L)
            seen.add(solver.next(frame(centred)).verb)
        }

        assertTrue("the stream must leave SUBJECT_LOST", seen.contains(GuidanceVerb.HOLD_STILL))
        assertEquals("the stream must settle on ALIGNED", GuidanceVerb.ALIGNED, seen.last())
        assertFalse("no ghost correction may survive recovery", seen.contains(GuidanceVerb.ZOOM_IN))
        assertFalse(seen.contains(GuidanceVerb.ZOOM_OUT))
    }

    // ------------------------------------------ test 11: non-finite input

    @Test
    fun aNumericallyDegenerateSubjectIsRejectedInsteadOfZoomingInForever() {
        // A subject a ten-millionth of the frame tall is a lost subject, not a
        // subject to zoom in on: dividing the target height by it used to give a
        // ratio in the millions and an instruction to zoom in forever.
        val sliver = NormRect(left = 0.4f, top = 0.5f, right = 0.6f, bottom = 0.5000001f)
        assertFalse(sliver.isValid())

        val state = solverWithZoom().next(frame(sliver))

        assertEquals(GuidanceVerb.SUBJECT_LOST, state.verb)
        assertNear(1f, state.scaleRatio, 0f)
        assertMeasurementsAreFinite(state)
    }

    @Test
    fun nonFiniteSubjectBoxesAreRejected() {
        val solver = solverWithZoom()
        val infiniteWidth = NormRect(left = 0.3f, top = 0.3f, right = Float.POSITIVE_INFINITY, bottom = 0.7f)
        // This used to pass isValid() and emit deltaCx = -Infinity with a
        // confident MOVE_LEFT.
        assertFalse(infiniteWidth.isValid())

        val state = solver.next(frame(infiniteWidth))
        assertEquals(GuidanceVerb.SUBJECT_LOST, state.verb)
        assertMeasurementsAreFinite(state)
        assertNear(0f, state.deltaCx, 0f)

        val nanSubject = NormRect(Float.NaN, Float.NaN, Float.NaN, Float.NaN)
        val second = solver.next(frame(nanSubject))
        assertEquals(GuidanceVerb.SUBJECT_LOST, second.verb)
        assertMeasurementsAreFinite(second)
        // The published box is a finite placeholder, not a NaN rectangle.
        assertNear(0f, second.smoothedSubject.left, 0f)
        assertNear(0f, second.smoothedSubject.bottom, 0f)
    }

    @Test
    fun nonFiniteRollIsRejected() {
        // NaN made every `>` comparison false, so the frame looked perfect.
        val solver = solverWithZoom()
        val state = solver.next(frame(rect(0.2f, 0.5f, 0.2f, 0.4f), roll = Float.NaN))

        assertEquals(GuidanceVerb.SUBJECT_LOST, state.verb)
        assertMeasurementsAreFinite(state)

        val infinite = solverWithZoom().next(frame(centred, roll = Float.POSITIVE_INFINITY))
        assertEquals(GuidanceVerb.SUBJECT_LOST, infinite.verb)
    }

    @Test
    fun nonFiniteHighlightFractionIsRejected() {
        val solver = solverWithZoom()
        val state = solver.next(frame(rect(0.2f, 0.5f, 0.2f, 0.4f), highlights = Float.NaN))

        assertEquals(GuidanceVerb.SUBJECT_LOST, state.verb)
        assertMeasurementsAreFinite(state)
        assertEquals(
            GuidanceVerb.SUBJECT_LOST,
            solverWithZoom().next(frame(centred, highlights = Float.NEGATIVE_INFINITY)).verb
        )
    }

    @Test
    fun nonFiniteShadowFractionIsRejected() {
        val solver = solverWithZoom()
        val state = solver.next(frame(rect(0.2f, 0.5f, 0.2f, 0.4f), shadows = Float.NaN))

        assertEquals(GuidanceVerb.SUBJECT_LOST, state.verb)
        assertMeasurementsAreFinite(state)
        assertEquals(
            GuidanceVerb.SUBJECT_LOST,
            solverWithZoom().next(frame(centred, shadows = Float.POSITIVE_INFINITY)).verb
        )
    }

    @Test
    fun nonFiniteTargetIsRejectedInsteadOfLeakingNaNIntoTheState() {
        // Every one of these used to be emitted as HOLD_STILL with a NaN or
        // infinite delta or ratio riding along.
        val nanCx = NormRect(Float.NaN, 0.3f, 0.75f, 0.7f)
        val nanCy = NormRect(0.25f, Float.NaN, 0.75f, 0.7f)
        val nanHeight = NormRect(0.25f, 0.3f, 0.75f, Float.NaN)
        val infiniteTarget = NormRect(0.25f, 0.3f, Float.POSITIVE_INFINITY, 0.7f)

        for (brokenTarget in listOf(nanCx, nanCy, nanHeight, infiniteTarget)) {
            val state = solverWithZoom().next(frame(rect(0.2f, 0.5f, 0.2f, 0.4f), targetBox = brokenTarget))
            assertEquals("a non-finite target must be rejected", GuidanceVerb.SUBJECT_LOST, state.verb)
            assertMeasurementsAreFinite(state)
        }
    }

    // --------------------------------------------- test 12: target validation

    @Test
    fun aZeroHeightTargetIsRejectedInsteadOfZoomingOut() {
        // A target with no height used to give scaleRatio = 0.0 and a confident
        // ZOOM_OUT.
        val zeroHeight = NormRect(left = 0.25f, top = 0.5f, right = 0.75f, bottom = 0.5f)
        assertFalse(zeroHeight.isValid())

        val state = solverWithZoom().next(frame(centred, targetBox = zeroHeight))

        assertEquals(GuidanceVerb.SUBJECT_LOST, state.verb)
        assertMeasurementsAreFinite(state)
        assertNear(1f, state.scaleRatio, 0f)
    }

    @Test
    fun aZeroWidthTargetIsRejected() {
        val zeroWidth = NormRect(left = 0.5f, top = 0.3f, right = 0.5f, bottom = 0.7f)

        val state = solverWithZoom().next(frame(centred, targetBox = zeroWidth))

        assertEquals(GuidanceVerb.SUBJECT_LOST, state.verb)
        assertMeasurementsAreFinite(state)
    }

    @Test
    fun aFullyDegenerateTargetIsRejected() {
        val degenerate = NormRect(0f, 0f, 0f, 0f)

        val state = solverWithZoom().next(frame(centred, targetBox = degenerate))

        assertEquals(GuidanceVerb.SUBJECT_LOST, state.verb)
        assertNear(0f, state.deltaCx, 0f)
        assertMeasurementsAreFinite(state)
    }

    // -------------------------------------------------- test 13: the clock

    @Test
    fun aFrozenClockStillPromotesAPendingVerb() {
        // A clock that never moves used to stall the gate forever: the elapsed
        // time was always zero, so the correction never came out.
        nowMs = 5_000L
        val solver = solverWithZoom()
        val leftOfTarget = rect(0.2f, 0.5f, 0.2f, 0.4f)
        assertEquals(GuidanceVerb.MOVE_RIGHT, solver.next(frame(leftOfTarget)).verb)

        var promoted = false
        repeat(300) {
            val state = solver.next(frame(leftOfTarget, highlights = 0.4f))
            if (state.verb == GuidanceVerb.REDUCE_EXPOSURE) {
                promoted = true
            }
        }

        assertTrue("a frozen clock must not stall the persistence gate forever", promoted)
    }

    @Test
    fun aBackwardsClockDoesNotStallThePersistenceGate() {
        // NTP correction, a timezone change or the user editing the clock can
        // step the wall clock backwards. The elapsed time then went negative and
        // the pending verb was frozen until the wall clock caught up again.
        nowMs = 5_000L
        val solver = solverWithZoom()
        val leftOfTarget = rect(0.2f, 0.5f, 0.2f, 0.4f)
        assertEquals(GuidanceVerb.MOVE_RIGHT, solver.next(frame(leftOfTarget)).verb)

        // The clock jumps back to 100 and crawls forward one millisecond per
        // frame; it never climbs back past the pre-jump reading during the test.
        var wallClock = 100L
        var promoted = false
        repeat(300) {
            nowMs = wallClock
            wallClock += 1L
            val state = solver.next(frame(leftOfTarget, highlights = 0.4f))
            if (state.verb == GuidanceVerb.REDUCE_EXPOSURE) {
                promoted = true
            }
        }

        assertTrue("a backwards clock must not freeze the instruction", promoted)
        assertTrue("the test clock must stay behind the jump", wallClock < 5_000L)
    }

    // ------------------------------------- test 14: verb and deltas agree

    @Test
    fun aHeldVerbPublishesTheDeltasThatBelongToIt() {
        // Establish MOVE_RIGHT, then jump the subject to the far right. For the
        // whole persistence window the state must keep saying MOVE_RIGHT *and*
        // keep the positive deltaCx that produced it; publishing the new frame's
        // negative delta beside the old verb is two opposite instructions in one
        // object and makes a closed loop overshoot.
        val solver = solverWithZoom()
        val leftOfTarget = rect(0.2f, 0.5f, 0.2f, 0.4f)
        val rightOfTarget = rect(0.9f, 0.5f, 0.2f, 0.4f)

        val established = solver.next(frame(leftOfTarget))
        assertEquals(GuidanceVerb.MOVE_RIGHT, established.verb)
        val establishedDelta = established.deltaCx
        assertNear(0.3f, establishedDelta, 1e-4f)

        advance(100L)
        val firstHeld = solver.next(frame(rightOfTarget))
        assertEquals(GuidanceVerb.MOVE_RIGHT, firstHeld.verb)
        assertVerbAgreesWithDeltas(firstHeld)
        assertNear(establishedDelta, firstHeld.deltaCx, 1e-6f)

        // By now the live geometry has already crossed to the other side, so the
        // published delta can only still be positive because it belongs to the
        // verb being shown.
        advance(100L)
        val secondHeld = solver.next(frame(rightOfTarget))
        assertTrue("the live box must have crossed the target", liveSubject(solver).cx > 0.5f)
        assertEquals(GuidanceVerb.MOVE_RIGHT, secondHeld.verb)
        assertVerbAgreesWithDeltas(secondHeld)
        assertNear(establishedDelta, secondHeld.deltaCx, 1e-6f)
        assertFalse("a held verb is not a change", secondHeld.changedThisFrame)

        advance(100L)
        val thirdHeld = solver.next(frame(rightOfTarget))
        assertEquals(GuidanceVerb.MOVE_RIGHT, thirdHeld.verb)
        assertVerbAgreesWithDeltas(thirdHeld)

        advance(100L)
        val fourthHeld = solver.next(frame(rightOfTarget))
        assertEquals(GuidanceVerb.MOVE_RIGHT, fourthHeld.verb)
        assertVerbAgreesWithDeltas(fourthHeld)

        // Once the window expires the state switches verb and measurements
        // together, so there is never a frame that mixes the two.
        advance(100L)
        val flipped = solver.next(frame(rightOfTarget))
        assertEquals(GuidanceVerb.MOVE_LEFT, flipped.verb)
        assertVerbAgreesWithDeltas(flipped)
        assertTrue("the new delta must be negative", flipped.deltaCx < 0f)
        assertTrue(flipped.changedThisFrame)
    }

    @Test
    fun everyStateInALongStreamIsSelfConsistent() {
        // A mixed stream: framing errors, a tilt, clipped highlights and a lost
        // subject, with the clock advancing normally.
        val solver = solverWithZoom()
        val subjects = listOf(
            rect(0.2f, 0.5f, 0.2f, 0.4f),
            rect(0.8f, 0.5f, 0.2f, 0.4f),
            rect(0.5f, 0.2f, 0.4f, 0.4f),
            rect(0.5f, 0.8f, 0.4f, 0.4f),
            rect(0.5f, 0.5f, 0.2f, 0.2f),
            rect(0.5f, 0.5f, 0.7f, 0.7f),
            NormRect(0.5f, 0.5f, 0.5f, 0.5f),
            centred
        )

        for (index in 0 until 40) {
            advance(40L)
            val subject = subjects[index % subjects.size]
            val roll = if (index % 7 == 0) 4f else 0f
            val highlights = if (index % 11 == 0) 0.3f else 0f
            val state = solver.next(frame(subject, roll = roll, highlights = highlights))
            assertVerbAgreesWithDeltas(state)
            assertMeasurementsAreFinite(state)
        }
    }

    // ------------------------------------- test 15: HOLD_STILL before ALIGNED

    @Test
    fun holdStillIsShownBeforeAlignedOnTheNormalPath() {
        // An established MOVE_RIGHT followed by eight correct frames used to go
        // straight from MOVE_RIGHT to ALIGNED: the user never saw "steady", the
        // stale arrow was shown until the badge claimed the shot was perfect.
        //
        // The frames are 33 ms apart on purpose. At a realistic preview rate the
        // five-frame aligned streak (165 ms) arrives before the 250 ms
        // persistence window, so the gate alone cannot be relied on to show
        // HOLD_STILL first; the latch has to insist on it.
        val solver = solverWithZoom()
        val leftOfTarget = rect(0.2f, 0.5f, 0.2f, 0.4f)
        assertEquals(GuidanceVerb.MOVE_RIGHT, solver.next(frame(leftOfTarget)).verb)

        val seen = mutableListOf<GuidanceVerb>()
        repeat(16) {
            advance(33L)
            seen.add(solver.next(frame(centred)).verb)
        }

        assertTrue("HOLD_STILL must be shown at some point", seen.contains(GuidanceVerb.HOLD_STILL))
        assertTrue("the stream must reach ALIGNED", seen.contains(GuidanceVerb.ALIGNED))
        val steadyAt = seen.indexOf(GuidanceVerb.HOLD_STILL)
        val alignedAt = seen.indexOf(GuidanceVerb.ALIGNED)
        assertTrue(
            "HOLD_STILL must come before ALIGNED, saw $seen",
            steadyAt < alignedAt
        )
    }

    @Test
    fun alignedIsNeverClaimedWithoutASteadyFrameFirst() {
        // The same rule from the other side: on every path that reaches ALIGNED,
        // the previous emitted verb must have been HOLD_STILL.
        val solver = solverWithZoom()
        var previous: GuidanceVerb? = null

        // Start with a correction, then go correct for long enough to latch.
        // 33 ms frames, for the same reason as the test above: at a realistic
        // preview rate the aligned streak would otherwise outrun the gate.
        solver.next(frame(rect(0.15f, 0.5f, 0.2f, 0.4f)))
        for (index in 0 until 16) {
            advance(33L)
            val verb = solver.next(frame(centred)).verb
            if (verb == GuidanceVerb.ALIGNED && previous != GuidanceVerb.ALIGNED) {
                // Only the entry into the latch is constrained; re-stating
                // ALIGNED on the following frames is not a new claim.
                assertEquals(
                    "ALIGNED must be preceded by HOLD_STILL, saw $previous",
                    GuidanceVerb.HOLD_STILL,
                    previous
                )
            }
            previous = verb
        }
        assertEquals(GuidanceVerb.ALIGNED, previous)
    }

    // ----------------------------------------------------------- extra guards

    @Test
    fun errorsInsideToleranceHoldStill() {
        // dx = -0.04, dy = +0.04, scale = 0.4 / 0.42 = 0.952: all inside tolerance.
        val nearlyCentred = rect(0.54f, 0.46f, 0.5f, 0.42f)

        val state = solverWithZoom().next(frame(nearlyCentred))

        assertEquals(GuidanceVerb.HOLD_STILL, state.verb)
    }

    @Test
    fun changedThisFrameIsTrueOnlyOnARealTransition() {
        val solver = solverWithZoom()
        val leftOfTarget = rect(0.2f, 0.5f, 0.2f, 0.4f)

        val first = solver.next(frame(leftOfTarget))
        assertTrue(first.changedThisFrame)

        advance(100L)
        val second = solver.next(frame(leftOfTarget))
        assertEquals(GuidanceVerb.MOVE_RIGHT, second.verb)
        assertFalse(second.changedThisFrame)
    }

    @Test
    fun firstInstructionIsEmittedImmediatelyWithoutAPersistenceDelay() {
        // The 250 ms gate protects an existing instruction; there is none here.
        val solver = solverWithZoom()
        assertEquals(GuidanceVerb.LEVEL_HORIZON, solver.next(frame(centred, roll = 3f)).verb)
    }

    @Test
    fun aLostSubjectDoesNotReportAChangeOnEveryFrame() {
        // The lost state must settle like any other: firing haptics on every
        // frame of a lost subject would buzz continuously.
        val solver = solverWithZoom()
        solver.next(frame(rect(0.2f, 0.5f, 0.2f, 0.4f)))

        advance(100L)
        assertTrue(solver.next(frame(NormRect(0.5f, 0.5f, 0.5f, 0.5f))).changedThisFrame)

        advance(100L)
        assertFalse(solver.next(frame(NormRect(0.5f, 0.5f, 0.5f, 0.5f))).changedThisFrame)
    }
}
