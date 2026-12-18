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
        shadows: Float = 0f
    ): GuidanceFrame = GuidanceFrame(
        subject = subject,
        target = target,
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

        // A single step moves the average 35% of the way, not all of it.
        val stepSolver = solverWithZoom()
        stepSolver.next(frame(constant))
        advance(100L)
        val afterStep = stepSolver.next(frame(rect(0.7f, 0.5f, 0.2f, 0.4f)))

        assertNear(0.3f + 0.35f * 0.4f, afterStep.smoothedSubject.cx)
        assertTrue(afterStep.smoothedSubject.cx > 0.3f)
        assertTrue(afterStep.smoothedSubject.cx < 0.7f)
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

    // ------------------------------------------- test 10: degenerate subject box

    @Test
    fun zeroAreaSubjectHoldsStillAndNeverDividesByZero() {
        val solver = solverWithZoom()
        val zeroArea = NormRect(left = 0.5f, top = 0.5f, right = 0.5f, bottom = 0.5f)
        assertFalse(zeroArea.isValid())

        val state = solver.next(frame(zeroArea))

        assertEquals(GuidanceVerb.HOLD_STILL, state.verb)
        assertFalse(state.isAligned)
        assertNear(0f, state.deltaCx, 0f)
        assertNear(0f, state.deltaCy, 0f)
        assertFalse("scale ratio must not be NaN", state.scaleRatio.isNaN())
        assertFalse("scale ratio must not be infinite", state.scaleRatio.isInfinite())
        assertNear(1f, state.scaleRatio, 0f)

        // A zero-height box with real width is just as degenerate.
        val zeroHeight = NormRect(left = 0.1f, top = 0.5f, right = 0.9f, bottom = 0.5f)
        val second = solver.next(frame(zeroHeight))
        assertEquals(GuidanceVerb.HOLD_STILL, second.verb)
        assertFalse(second.scaleRatio.isNaN())

        // The solver still recovers on the next healthy frame.
        advance(100L)
        val recovered = solver.next(frame(centred))
        assertEquals(GuidanceVerb.HOLD_STILL, recovered.verb)
        assertNear(0.5f, recovered.smoothedSubject.cx, 1e-6f)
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
}
