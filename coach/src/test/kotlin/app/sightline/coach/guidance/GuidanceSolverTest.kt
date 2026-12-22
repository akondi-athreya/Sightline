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
 *
 * ## The redesign these fixtures speak
 *
 * The product changed under this file, so the fixtures had to change with it.
 * What is measured is no longer "how much of the target box does the subject
 * fill" but "where has the recommended frame got to":
 *
 * ```
 * frameCentre = targetCentre + (smoothedSubjectCentre - anchorCentre)
 * ALIGNED     <=>  |frameCentre - 0.5| <= 0.07 on both axes
 * ```
 *
 * The anchor is the subject on the FIRST frame after a reset, so a subject that
 * never moves holds the frame exactly where the scan put it: `deltaCx` is then
 * `0.5 - target.cx` and the subject's own position is irrelevant. Two fixture
 * idioms follow, and every test here uses one of them deliberately:
 *
 * - [frameCentredAt] builds a target whose centre IS the frame's position, with
 *   a subject equal to it. No smoothing lag enters the measurement, which is
 *   what makes a threshold bracketable to the float.
 * - [movedBy] moves the subject away from the anchor, which is the only way the
 *   frame moves at all - the motion a real user's pan produces.
 *
 * Neither idiom asks the subject to fill anything, because size is not part of
 * the contract and must never produce a verb. The tests that used to check the
 * size ladder ([smallSubjectZoomsInOrStepsCloser], [largeSubjectZoomsOutOrStepsBack],
 * [scaleInLimitIsPinnedOnBothSides]) are replaced by tests of the rule that
 * took its place, and each one says so in its own KDoc.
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

    /**
     * The recommended frame, dead centre in the viewfinder: 0.5 x 0.4.
     *
     * WHY centred: the frame's own position is what the deltas measure, so a
     * centred target is the neutral fixture - the frame sits at the viewfinder
     * centre until the subject moves away from its anchor.
     */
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

    /**
     * A frame whose recommended frame sits at ([frameCx], [frameCy]) in the
     * viewfinder, with NO smoothing lag in the measurement.
     *
     * WHY the subject is set equal to the target: the frame's position is
     * `targetCentre + (subjectCentre - anchorCentre)`, and a subject that is its
     * own anchor contributes nothing. The frame therefore sits exactly at the
     * target's centre, so `deltaCx` is exactly `0.5 - frameCx` and a threshold
     * can be bracketed to the float instead of to whatever the exponential
     * average happened to have converged to.
     *
     * This is the replacement for the old idiom of "put the subject this far from
     * the target": the subject's distance from the target is not a quantity the
     * product measures any more.
     */
    private fun frameCentredAt(
        frameCx: Float = 0.5f,
        frameCy: Float = 0.5f,
        roll: Float = 0f,
        highlights: Float = 0f,
        shadows: Float = 0f
    ): GuidanceFrame {
        val box = rect(frameCx, frameCy, FRAME_WIDTH, FRAME_HEIGHT)
        return frame(
            subject = box,
            roll = roll,
            highlights = highlights,
            shadows = shadows,
            targetBox = box
        )
    }

    /**
     * [centred] translated by ([dx], [dy]): the subject has moved, and the frame
     * has moved with it.
     *
     * This is the only way the frame moves at all. A subject that never moves is
     * its own anchor, so the frame stays wherever the scan put it however the
     * subject is placed - which is why the old "subject left of target" fixtures
     * produce `deltaCx == 0` and no verb today.
     */
    private fun movedBy(dx: Float, dy: Float = 0f): NormRect =
        rect(0.5f + dx, 0.5f + dy, FRAME_WIDTH, FRAME_HEIGHT)

    /**
     * Where the solver currently thinks the recommended frame is, in the
     * viewfinder.
     *
     * Read from the solver rather than from the published state because the
     * published state carries the measurements of the verb it is HOLDING, which
     * can be 250 ms old.
     */
    private fun liveFrameCentre(solver: GuidanceSolver): Pair<Float, Float> =
        checkNotNull(solver.frameCentre) { "the solver must have measured a frame by now" }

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
    fun frameLeftOfTheViewfinderCentreEmitsMoveRight() {
        // The frame sits at 0.2, the viewfinder centre is at 0.5 -> deltaCx = +0.3.
        val state = solverWithZoom().next(frameCentredAt(frameCx = 0.2f))

        assertTrue(
            "deltaCx must be positive when the frame is left of the centre",
            state.deltaCx > 0.07f
        )
        assertEquals(GuidanceVerb.MOVE_RIGHT, state.verb)
    }

    @Test
    fun frameRightOfTheViewfinderCentreEmitsMoveLeft() {
        val state = solverWithZoom().next(frameCentredAt(frameCx = 0.8f))

        assertTrue(
            "deltaCx must be negative when the frame is right of the centre",
            state.deltaCx < -0.07f
        )
        assertEquals(GuidanceVerb.MOVE_LEFT, state.verb)
    }

    @Test
    fun frameAboveTheCentreEmitsMoveDownAndBelowEmitsMoveUp() {
        // Same sign convention on the vertical axis: a frame above the viewfinder
        // centre (deltaCy > 0) has to travel down inside the viewfinder.
        val above = solverWithZoom().next(frameCentredAt(frameCy = 0.2f))
        assertTrue(above.deltaCy > 0.07f)
        assertEquals(GuidanceVerb.MOVE_DOWN, above.verb)

        val below = solverWithZoom().next(frameCentredAt(frameCy = 0.8f))
        assertTrue(below.deltaCy < -0.07f)
        assertEquals(GuidanceVerb.MOVE_UP, below.verb)
    }

    // --------------------------------------------- test 3: size is not a verb

    /**
     * A subject far smaller than the frame is never asked to change size.
     *
     * WHAT IT PROVES NOW: the verb is about the FRAME's position and nothing
     * else. A subject an eighth of the frame tall inside a 0.4-tall frame - which
     * the old rule read as "4x too small, ZOOM_IN at 4.0" - produces HOLD_STILL
     * and then ALIGNED, and the published ratio is 2.0, the zoom that realises
     * the frame (`1 / max(0.5, 0.4)`), not `target.height / subject.height`
     * (which would be 4.0).
     *
     * WHY THE OLD PREMISE WAS WRONG: the frame was chosen because the region is
     * aesthetic AS IT STANDS. Asking the user to change how much of it the
     * subject covers destroys the composition the app just proposed, and on a
     * frame smaller than its subject it is geometrically impossible. The product
     * answer is that the app finds the photograph inside the live view and pans
     * to it - it never asks for distance, so [GuidanceVerb.ZOOM_IN] and
     * [GuidanceVerb.STEP_CLOSER] are not reachable at all.
     *
     * BUG IT WOULD CATCH: reintroducing any size-driven verb, or publishing the
     * old size ratio beside it. The two numbers are deliberately chosen so that a
     * solver still dividing target height by subject height reports 4.0 here.
     */
    @Test
    fun aSubjectSmallerThanTheFrameIsNeverAskedToChangeSize() {
        val solver = solverWithZoom()
        val tinySubject = rect(0.5f, 0.5f, 0.2f, 0.1f)
        val seen = mutableListOf<GuidanceState>()
        repeat(6) {
            seen.add(solver.next(frame(tinySubject)))
            advance(100L)
        }

        for (state in seen) {
            assertFalse(
                "size is not a correction, so no zoom or step verb may appear: ${state.verb}",
                state.verb in DISTANCE_VERBS
            )
        }
        assertEquals(GuidanceVerb.HOLD_STILL, seen.first().verb)
        assertEquals(GuidanceVerb.ALIGNED, seen.last().verb)
        assertNear(2f, seen.first().scaleRatio)

        // The same scene on a lens that cannot zoom must behave identically: with
        // no lens to realise the frame the honest published ratio is the neutral
        // 1.0, and the advice is still about position only.
        val withoutZoom = solverWithoutZoom().next(frame(tinySubject))
        assertFalse(
            "a fixed lens must not fall back to a walking instruction: ${withoutZoom.verb}",
            withoutZoom.verb in DISTANCE_VERBS
        )
        assertEquals(GuidanceVerb.HOLD_STILL, withoutZoom.verb)
        assertNear(1f, withoutZoom.scaleRatio)
    }

    /**
     * A subject larger than the frame is framed as a sub-region of itself.
     *
     * WHAT IT PROVES NOW: a subject that covers the whole frame - the case the old
     * rule called "too large" and answered with ZOOM_OUT or STEP_BACK - is simply
     * a crop of the subject's own detail: the face, the hands, the upper body.
     * The stream never emits a distance verb, and the ratio stays the
     * frame-realising 2.0.
     *
     * WHY THE OLD PREMISE WAS WRONG: STEP_BACK was advice the app could not rely
     * on being followable - the user is routinely against a wall, on a cliff edge
     * or in a crowd exactly when it would be given - and the frame being smaller
     * than the subject is the normal case for a person filling the viewfinder,
     * not an error.
     *
     * BUG IT WOULD CATCH: any reappearance of a "subject too large" rule, in the
     * solver or in the ratio it publishes.
     */
    @Test
    fun aSubjectLargerThanTheFrameIsFramedAsASubRegionOfItself() {
        val solver = solverWithZoom()
        val hugeSubject = rect(0.5f, 0.5f, 0.95f, 0.95f)
        val seen = mutableListOf<GuidanceState>()
        repeat(12) {
            seen.add(solver.next(frame(hugeSubject)))
            advance(100L)
        }

        for (state in seen) {
            assertFalse(
                "a subject larger than the frame is a crop, not a correction: ${state.verb}",
                state.verb in DISTANCE_VERBS
            )
            assertNear(2f, state.scaleRatio)
        }
        assertEquals(GuidanceVerb.ALIGNED, seen.last().verb)
    }

    // ------------------------------------------- test 4: horizon beats framing

    @Test
    fun rollWinsOverAPositionError() {
        // The frame is a third of a preview left of centre AND the phone is tilted:
        // the horizon wins, because a tilted frame ruins a technically perfect
        // composition and is a cheaper fix than the pan.
        assertEquals(
            GuidanceVerb.LEVEL_HORIZON,
            solverWithZoom().next(frameCentredAt(frameCx = 0.2f, roll = 5f)).verb
        )
        assertEquals(
            GuidanceVerb.LEVEL_HORIZON,
            solverWithZoom().next(frameCentredAt(frameCx = 0.2f, roll = -5f)).verb
        )

        // Just inside tolerance: the framing error must win instead.
        assertEquals(
            GuidanceVerb.MOVE_RIGHT,
            solverWithZoom().next(frameCentredAt(frameCx = 0.2f, roll = 1.4f)).verb
        )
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

    /**
     * Pins the 0.07 dead band on the FRAME's distance from the viewfinder centre.
     *
     * WHAT IT PROVES NOW: 0.06 off centre is inside the band and holds still;
     * 0.08 is outside it and asks for the pan. [frameCentredAt] makes those
     * offsets exact, so the assertion is on `deltaCx == 0.06` and not on whatever
     * the exponential average had reached.
     *
     * WHY THE OLD PREMISE WAS WRONG: the offset used to be measured between the
     * SUBJECT and the target box, which is not a quantity the solver computes any
     * more - it produced `deltaCx == 0.0` on every frame of this fixture once the
     * anchor rule landed, so the test failed on its own first assertion rather
     * than on the tolerance.
     */
    @Test
    fun positionToleranceIsPinnedOnBothSides() {
        // 0.06 off centre: inside the 0.07 tolerance, so no correction. This is
        // the case that catches a tolerance narrowed to 0.05.
        val justInside = solverWithZoom().next(frameCentredAt(frameCx = 0.44f))
        assertNear(0.06f, justInside.deltaCx, 1e-4f)
        assertEquals(GuidanceVerb.HOLD_STILL, justInside.verb)

        // 0.075 off centre: outside, so the correction fires. This is the case that
        // catches a tolerance widened past 0.07 - it is deliberately just above the
        // band rather than far above it, so a tolerance of 0.08 fails here as well
        // ([GuidanceDeadBandTest] pins the same constant to the third decimal).
        val justOutside = solverWithZoom().next(frameCentredAt(frameCx = 0.425f))
        assertNear(0.075f, justOutside.deltaCx, 1e-4f)
        assertEquals(GuidanceVerb.MOVE_RIGHT, justOutside.verb)

        // The same boundary on the vertical axis.
        assertEquals(
            GuidanceVerb.HOLD_STILL,
            solverWithZoom().next(frameCentredAt(frameCy = 0.44f)).verb
        )
        assertEquals(
            GuidanceVerb.MOVE_DOWN,
            solverWithZoom().next(frameCentredAt(frameCy = 0.425f)).verb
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

    /**
     * Pins [GuidanceSolver.realisingZoomRatio] on both sides of its 1.0 floor.
     *
     * WHAT IT PROVES NOW: the published ratio is a property of the FRAME - the
     * magnification at which the saved photograph IS that frame. A frame spanning
     * the preview on its long axis needs none (exactly 1.0); half the preview on
     * that axis needs 2.0; a degenerate frame publishes the neutral 1.0 instead
     * of an infinity a lens would chase.
     *
     * WHY THE OLD PREMISE WAS WRONG: this test used to bracket the old
     * `scaleInLimit` (1.25..1.30) on `target.height / subject.height`. That
     * comparison is gone: the app no longer asks the user to change how much of
     * the frame the subject covers, so there is no size limit to pin. The ratio
     * that remains has a hard floor at 1.0 - below it a lens would be asked to
     * widen past the viewfinder, which cannot realise a crop of it - and that
     * floor is what is pinned here, from both sides.
     *
     * BUG IT WOULD CATCH: a ratio that inverts the frame (a 0.5-wide frame
     * publishing 0.5), or a degenerate frame producing an infinite ratio, which
     * is the shape of the runaway zoom the recorded session shows.
     */
    @Test
    fun theRealisingRatioIsPinnedOnBothSidesOfItsFloor() {
        // Spans the preview on its long axis: nothing to magnify.
        assertNear(1f, GuidanceSolver.realisingZoomRatio(rect(0.5f, 0.5f, 0.5f, 1f)), 1e-6f)
        // Half the preview wide: exactly one stop of magnification.
        assertNear(2f, GuidanceSolver.realisingZoomRatio(rect(0.5f, 0.5f, 0.5f, 0.25f)), 1e-6f)
        // A quarter: two stops. Still on the realising side of the floor.
        assertNear(4f, GuidanceSolver.realisingZoomRatio(rect(0.5f, 0.5f, 0.25f, 0.2f)), 1e-6f)

        // Below the floor there is no honest ratio at all: a frame wider than the
        // preview cannot exist, and a degenerate one has nothing to magnify, so
        // both publish the neutral 1.0 rather than a number the lens would chase.
        assertNear(1f, GuidanceSolver.realisingZoomRatio(NormRect(0f, 0f, 0f, 0f)), 0f)
        assertNear(
            1f,
            GuidanceSolver.realisingZoomRatio(NormRect(0.4f, 0.4f, 1.4f, 1.2f)),
            0f
        )
    }

    // --------------------------------------- test 6: one jittery frame is ignored

    @Test
    fun aSingleJitteryFrameDoesNotChangeTheEmittedVerb() {
        val solver = solverWithZoom()
        // The frame sits a third of a preview left of centre, and the subject is
        // its own anchor, so the instruction is MOVE_RIGHT from the first frame.
        val offCentre = frameCentredAt(frameCx = 0.2f)

        var state = solver.next(offCentre)
        repeat(2) {
            advance(100L)
            state = solver.next(offCentre)
        }
        assertEquals(GuidanceVerb.MOVE_RIGHT, state.verb)

        // One wild detector frame: the box jumps more than a frame to the RIGHT and
        // collapses to a sliver, so the scene - and the frame riding it - appears
        // to have crossed to the other side of the viewfinder entirely.
        advance(100L)
        val jittered = solver.next(
            frame(subject = rect(1.4f, 0.5f, 0.2f, 0.05f), targetBox = rect(0.2f, 0.5f, 0.5f, 0.4f))
        )

        assertEquals(GuidanceVerb.MOVE_RIGHT, jittered.verb)
        assertFalse(jittered.changedThisFrame)
    }

    @Test
    fun aPersistentChangeDoesEventuallyReplaceTheVerb() {
        val solver = solverWithZoom()
        solver.next(frameCentredAt(frameCx = 0.2f))

        // A real, sustained problem: highlights stay clipped from t = 100 ms.
        advance(100L)
        assertEquals(
            GuidanceVerb.MOVE_RIGHT,
            solver.next(frameCentredAt(frameCx = 0.2f, highlights = 0.4f)).verb
        )
        advance(100L)
        assertEquals(
            GuidanceVerb.MOVE_RIGHT,
            solver.next(frameCentredAt(frameCx = 0.2f, highlights = 0.4f)).verb
        )
        advance(149L)
        assertEquals(
            GuidanceVerb.MOVE_RIGHT,
            solver.next(frameCentredAt(frameCx = 0.2f, highlights = 0.4f)).verb
        )

        // 250 ms after it was first seen, the new verb is allowed through.
        advance(1L)
        val settled = solver.next(frameCentredAt(frameCx = 0.2f, highlights = 0.4f))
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

    /**
     * [GuidanceSolver.reset] re-anchors, drops the average and restarts the latch.
     *
     * WHAT IT PROVES NOW: the frame is a region of the SCENE, so its position is
     * measured from an anchor - the subject on the first frame after a reset. A
     * reset therefore does not merely forget numbers: it makes the very next frame
     * the new anchor, and the same subject box that meant MOVE_RIGHT a moment ago
     * means HOLD_STILL afterwards, because it now describes the centre rather than
     * a displacement from it. The smoothing average is gone (the first frame seeds
     * it outright), and five more correct frames are needed to latch again.
     *
     * WHY THE OLD PREMISE WAS WRONG: the old test ended by asserting that the first
     * frame after a reset still reported MOVE_RIGHT and kept the subject's own
     * centre in `smoothedSubject`. That encoded "the reset only clears history and
     * the same measurement survives", which was true when the error was measured
     * against a box fixed in the viewfinder. Under this contract the anchor IS the
     * reset's subject, so the first frame after it is by construction aligned - and
     * asserting the old value would now pin a bug rather than a rule.
     *
     * BUG IT WOULD CATCH: a [GuidanceSolver.reset] that forgets to clear the anchor
     * (the new frame would inherit the old scene's displacement), one that keeps the
     * smoothed average (the first frame would be blended with a stale box), and one
     * that leaves the aligned latch armed.
     */
    @Test
    fun resetRestoresTheInitialState() {
        val solver = solverWithZoom()

        // The subject is where the scan found it, so the frame is at the centre.
        assertEquals(GuidanceVerb.HOLD_STILL, solver.next(frame(centred)).verb)
        advance(300L)

        // The user pans away and holds it there: the frame leaves the centre and the
        // average settles on the displaced subject.
        repeat(20) {
            solver.next(frame(movedBy(-0.2f)))
            advance(300L)
        }
        assertEquals(GuidanceVerb.MOVE_RIGHT, solver.next(frame(movedBy(-0.2f))).verb)
        assertNear(0.3f, liveSubject(solver).cx, 1e-3f)

        solver.reset()

        // History is gone: no smoothing average left over.
        assertNull(solver.smoothedSubject)

        // The same frame that meant MOVE_RIGHT a moment ago is now the anchor of a
        // fresh session, so it describes a frame sitting at the centre.
        val firstFrameAfterReset = solver.next(frame(movedBy(-0.2f)))
        assertEquals(GuidanceVerb.HOLD_STILL, firstFrameAfterReset.verb)
        assertTrue(firstFrameAfterReset.changedThisFrame)
        assertNear(0.3f, firstFrameAfterReset.smoothedSubject.cx, 1e-6f)

        // The alignment streak restarted, so five correct frames are needed again:
        // three more steady ones, and the fourth is the fifth of the new streak.
        repeat(3) {
            advance(300L)
            val state = solver.next(frame(movedBy(-0.2f)))
            assertEquals(GuidanceVerb.HOLD_STILL, state.verb)
            assertFalse(state.isAligned)
        }
        advance(300L)
        assertEquals(GuidanceVerb.ALIGNED, solver.next(frame(movedBy(-0.2f))).verb)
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
        // The frame is a third of a preview left of centre on every frame, so the
        // stream has a real instruction to lose.
        repeat(3) {
            assertEquals(GuidanceVerb.MOVE_RIGHT, solver.next(frameCentredAt(frameCx = 0.2f)).verb)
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

    /**
     * Recovery returns a real instruction, and the frame is still where the LOSS
     * left it - not where the subject reappeared.
     *
     * WHAT IT PROVES NOW: the anchor survives a lost subject (see
     * [GuidanceSolver.forgetSubject]). The subject is re-found somewhere else in
     * the scene, so the recommended frame - which has not moved - is now off the
     * viewfinder centre and the coach asks for the pan that brings it back. The
     * stream then settles on ALIGNED once the user does it.
     *
     * WHY THE OLD PREMISE WAS WRONG: the old fixture recovered on the TARGET box
     * and expected the stream to settle there. Under this contract recovering on
     * the target box means the frame has been carried a fifth of a preview away
     * from the centre, so "settling" there would be the app telling the user the
     * shot is perfect while the frame sits visibly off-centre - and it is exactly
     * the teleport that re-anchoring on recovery would produce.
     *
     * BUG IT WOULD CATCH: re-anchoring on the recovered box instead of keeping the
     * scene's anchor (the frame would jump by however far the user moved while the
     * subject was missing), and any ghost distance verb surviving the loss.
     */
    @Test
    fun aSubjectLostMidStreamRecoversToASaneVerb() {
        val solver = solverWithZoom()
        // The anchor: the subject at the viewfinder centre.
        repeat(3) {
            solver.next(frame(centred))
            advance(100L)
        }
        assertEquals(GuidanceVerb.SUBJECT_LOST, solver.next(frame(NormRect(0.5f, 0.5f, 0.5f, 0.5f))).verb)

        // The subject comes back a fifth of a preview to the right. The frame has
        // not moved, so it is now right of the centre and has to be walked back.
        //
        // Four frames, not one: the lost message is already on screen, and the
        // 250 ms window protects an instruction that is up there even when the
        // next frame has something better to say.
        val afterLoss = mutableListOf<GuidanceState>()
        repeat(4) {
            advance(100L)
            afterLoss.add(solver.next(frame(movedBy(0.2f))))
        }
        assertEquals(GuidanceVerb.MOVE_LEFT, afterLoss.last().verb)
        assertNear(0.7f, liveFrameCentre(solver).first, 1e-6f)
        assertFalse(
            "no distance verb may survive recovery: ${afterLoss.last().verb}",
            afterLoss.last().verb in DISTANCE_VERBS
        )

        // The user pans back and the stream settles.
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
        assertEquals(GuidanceVerb.MOVE_RIGHT, solver.next(frameCentredAt(frameCx = 0.2f)).verb)

        var promoted = false
        repeat(300) {
            val state = solver.next(frameCentredAt(frameCx = 0.2f, highlights = 0.4f))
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
        assertEquals(GuidanceVerb.MOVE_RIGHT, solver.next(frameCentredAt(frameCx = 0.2f)).verb)

        // The new instruction arrives while the clock is still sane, so its window
        // starts at 5_100 - and the jump below puts the wall clock five seconds
        // BEHIND that start, which is the case that used to freeze it.
        nowMs = 5_100L
        assertEquals(
            GuidanceVerb.MOVE_RIGHT,
            solver.next(frameCentredAt(frameCx = 0.2f, highlights = 0.4f)).verb
        )

        // The clock jumps back to 100 and crawls forward one millisecond per
        // frame; it never climbs back past the pre-jump reading during the test.
        var wallClock = 100L
        var promoted = false
        repeat(300) {
            nowMs = wallClock
            wallClock += 1L
            val state = solver.next(frameCentredAt(frameCx = 0.2f, highlights = 0.4f))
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
        // Establish MOVE_RIGHT with the frame a third of a preview left of centre,
        // then jump the subject far to the right, which drags the frame across the
        // viewfinder. For the whole persistence window the state must keep saying
        // MOVE_RIGHT *and* keep the positive deltaCx that produced it; publishing
        // the new frame's negative delta beside the old verb is two opposite
        // instructions in one object and makes a closed loop overshoot.
        val solver = solverWithZoom()
        val offCentre = rect(0.2f, 0.5f, 0.5f, 0.4f)
        val jumped = rect(1.7f, 0.5f, 0.5f, 0.4f)

        val established = solver.next(frame(subject = offCentre, targetBox = offCentre))
        assertEquals(GuidanceVerb.MOVE_RIGHT, established.verb)
        val establishedDelta = established.deltaCx
        assertNear(0.3f, establishedDelta, 1e-4f)

        advance(100L)
        val firstHeld = solver.next(frame(subject = jumped, targetBox = offCentre))
        assertEquals(GuidanceVerb.MOVE_RIGHT, firstHeld.verb)
        assertVerbAgreesWithDeltas(firstHeld)
        assertNear(establishedDelta, firstHeld.deltaCx, 1e-6f)

        // By now the live geometry has already carried the frame across the
        // viewfinder centre, so the published delta can only still be positive
        // because it belongs to the verb being shown.
        advance(100L)
        val secondHeld = solver.next(frame(subject = jumped, targetBox = offCentre))
        assertTrue(
            "the live frame must have crossed the centre",
            liveFrameCentre(solver).first > 0.5f
        )
        assertEquals(GuidanceVerb.MOVE_RIGHT, secondHeld.verb)
        assertVerbAgreesWithDeltas(secondHeld)
        assertNear(establishedDelta, secondHeld.deltaCx, 1e-6f)
        assertFalse("a held verb is not a change", secondHeld.changedThisFrame)

        advance(100L)
        val thirdHeld = solver.next(frame(subject = jumped, targetBox = offCentre))
        assertEquals(GuidanceVerb.MOVE_RIGHT, thirdHeld.verb)
        assertVerbAgreesWithDeltas(thirdHeld)

        // Once the window expires the state switches verb and measurements
        // together, so there is never a frame that mixes the two.
        advance(50L)
        val flipped = solver.next(frame(subject = jumped, targetBox = offCentre))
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
        // An established MOVE_RIGHT followed by correct frames used to go straight
        // to ALIGNED: the user never saw "steady", the stale arrow was shown until
        // the badge claimed the shot was perfect.
        //
        // The frames are 33 ms apart on purpose. At a realistic preview rate the
        // five-frame aligned streak (165 ms) arrives before the 250 ms
        // persistence window, so the gate alone cannot be relied on to show
        // HOLD_STILL first; the latch has to insist on it.
        val solver = solverWithZoom()

        // The subject where the scan found it: the frame is at the centre.
        assertEquals(GuidanceVerb.HOLD_STILL, solver.next(frame(centred)).verb)

        // The user pans away and the frame leaves the centre. Long gaps here so
        // that each frame's raw decision is the one that comes out.
        advance(300L)
        assertEquals(GuidanceVerb.HOLD_STILL, solver.next(frame(movedBy(-0.2f))).verb)
        advance(300L)
        assertEquals(GuidanceVerb.HOLD_STILL, solver.next(frame(movedBy(-0.2f))).verb)
        advance(300L)
        assertEquals(GuidanceVerb.MOVE_RIGHT, solver.next(frame(movedBy(-0.2f))).verb)

        // The user pans back onto the frame.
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

        // Start with the frame off centre, then bring it back for long enough to
        // latch. 33 ms frames, for the same reason as the test above: at a
        // realistic preview rate the aligned streak would otherwise outrun the
        // gate.
        solver.next(frame(centred))
        advance(300L)
        solver.next(frame(movedBy(-0.35f)))
        advance(300L)
        assertEquals(
            "the fixture must start with a correction, or the test proves nothing",
            GuidanceVerb.MOVE_RIGHT,
            solver.next(frame(movedBy(-0.35f))).verb
        )
        previous = GuidanceVerb.MOVE_RIGHT

        for (index in 0 until 20) {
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

    /**
     * Everything inside the dead band holds still, on both axes at once.
     *
     * WHAT IT PROVES NOW: a frame 0.04 right of the centre and 0.04 above it is
     * inside the 0.07 band on both axes, so it is not a correction. The offsets
     * are the FRAME's, made exact by [frameCentredAt].
     *
     * WHY THE OLD PREMISE WAS WRONG: the old fixture placed the SUBJECT 0.04 right
     * of the target, which under the anchor rule measures 0.0 - the test passed
     * while proving nothing at all about the dead band, and would have passed just
     * as happily with the tolerance set to zero. It is rewritten rather than left
     * alone because a green test that cannot fail is worse than a red one.
     */
    @Test
    fun errorsInsideToleranceHoldStill() {
        // deltaCx = -0.04, deltaCy = +0.04: inside tolerance on both axes.
        val state = solverWithZoom().next(frameCentredAt(frameCx = 0.54f, frameCy = 0.46f))

        assertEquals(GuidanceVerb.HOLD_STILL, state.verb)
        assertNear(-0.04f, state.deltaCx, 1e-5f)
        assertNear(0.04f, state.deltaCy, 1e-5f)
    }

    @Test
    fun changedThisFrameIsTrueOnlyOnARealTransition() {
        val solver = solverWithZoom()
        val offCentre = frameCentredAt(frameCx = 0.2f)

        val first = solver.next(offCentre)
        assertTrue(first.changedThisFrame)

        advance(100L)
        val second = solver.next(offCentre)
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

    private companion object {
        /**
         * Width of the recommended frame the fixtures hand the solver: half a preview.
         *
         * With a height of [FRAME_HEIGHT] the frame-realising zoom is
         * `1 / max(0.5, 0.4) = 2.0`, a number that no size comparison can produce
         * by accident, which is what lets the tests tell the new ratio from the
         * old one.
         */
        const val FRAME_WIDTH = 0.5f

        /** Height of the recommended frame the fixtures hand the solver. */
        const val FRAME_HEIGHT = 0.4f

        /**
         * The verbs that ask the user to change distance or the lens to change reach.
         *
         * WHY a named set: the product has no such advice any more - a user can be
         * against a wall, on a cliff edge or in a crowd exactly when it would be
         * given - so several tests assert that none of these is ever emitted. The
         * enum cases remain so an exhaustive `when` still compiles; nothing may
         * produce them.
         */
        val DISTANCE_VERBS: Set<GuidanceVerb> = setOf(
            GuidanceVerb.ZOOM_IN,
            GuidanceVerb.ZOOM_OUT,
            GuidanceVerb.STEP_CLOSER,
            GuidanceVerb.STEP_BACK
        )
    }
}
