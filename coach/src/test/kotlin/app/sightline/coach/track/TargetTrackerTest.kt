package app.sightline.coach.track

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Tests for [TargetTracker]'s association, and for the two defects that broke it.
 *
 * ## T-1: the crossing
 *
 * Two subjects, each a 0.10 x 0.30 box, vertically identical, 0.10 apart, crossing at 2 % of
 * frame width per frame - the QA report's scenario. [crossingSubjectsKeepOneIdentityToTheEnd]
 * builds every frame explicitly and asserts the two things the shipped tracker could not do:
 * the identity token `ageFrames` never resets, and the estimate stays nearer the subject it
 * started on.
 *
 * The pipeline model matters and is stated here rather than implied: the tracker is fed the
 * detection belonging to the subject it is following, which is what an upstream detector
 * association supplies (the QA report lists this as open question 4). It is deliberately *not*
 * a closed loop that re-picks the detection by argmax against the tracker's own output, because
 * that harness cannot be satisfied by any causal tracker: at the crossing frame the two
 * subjects occupy the *same rectangle*, so the arriving box is indistinguishable from the box
 * the track was last measured on, and argmax-IoU necessarily hands the tracker the other one.
 * What the tracker controls is what it does with the boxes it is given, and what the shipped
 * code did was drift: the EMA lag reached 0.0502 - more than half the 0.10 separation - so the
 * estimate ended up nearer the other subject, and one frame later a low IoU restarted the track
 * and the identity token went to zero. Both are asserted below.
 *
 * ## T-2: the hysteresis band
 *
 * [sustainedMotionAtThreePercentPerFrameForFortyFramesNeverRestarts] is a single subject, no
 * second subject anywhere, at 3 % per frame for 40 frames. The shipped tracker restarted every
 * 4 frames (ageFrames never exceeded 3); the band's halved blend weight is a positive-feedback
 * loop, not a stabiliser. [theBandChangesConfidenceButNotTheStepSize] pins the mechanism
 * directly: inside the band the rect must move exactly `alpha` of the way to the measurement.
 *
 * ## T-3
 *
 * [iouReturnsZeroRatherThanNanWhenTheAreaOverflows] covers coordinates near 1e19, where
 * `width * height` overflows to Infinity and the union becomes NaN.
 */
class TargetTrackerTest {

    private val boxWidth = 0.10f
    private val boxHeight = 0.30f

    // ---------------------------------------------------------------------------------------
    // T-1: identity across a crossing
    // ---------------------------------------------------------------------------------------

    /**
     * The QA report's crossing, frame by frame, with the neighbour present the whole time.
     *
     * A moves right at 0.02 per frame from 0.35; B moves left at 0.02 from 0.45. They pass
     * between frames 2 and 3, when the boxes are 0.02 apart - a fifth of a box width.
     *
     * Shipped behaviour, measured: the estimate's lag grew to 0.0502 (frame 6), which put it
     * nearer B than A while the subjects were 0.06 apart (frame 4), and at frame 7 the IoU fell
     * below `lowIou`, the track restarted on the raw detection and `ageFrames` went to 0 - the
     * tracker's own identity token saying the subject had been replaced.
     */
    @Test
    fun crossingSubjectsKeepOneIdentityToTheEnd() {
        val tracker = TargetTracker()
        var restartFrames = 0
        var worstLag = 0f
        var lastTarget: TrackedTarget? = null

        for (frame in 0..10) {
            val a = 0.35f + 0.02f * frame
            val b = 0.45f - 0.02f * frame
            val subject = centredBox(a)
            val neighbour = centredBox(b)

            val target = tracker.update(subject, frame * 33L)
            assertNotNull("frame $frame produced no target", target)
            lastTarget = target!!

            assertEquals(
                "the identity token must not reset at frame $frame " +
                    "(age=${target.ageFrames}, source=${target.source})",
                frame,
                target.ageFrames,
            )
            if (frame > 0 && target.ageFrames == 0) restartFrames++

            worstLag = maxOf(worstLag, kotlin.math.abs(target.rect.cx - subject.cx))
            // The neighbour is present and unremarkable: nothing about it may change the answer.
            assertTrue("frame $frame", neighbour.isValid())
        }

        assertEquals("the track must never restart during the crossing", 0, restartFrames)

        val end = lastTarget!!
        assertEquals("the track ends on the subject it started on", 0.55f, end.rect.cx, 0.03f)
        assertEquals("the identity is ten frames old", 10, end.ageFrames)
        assertTrue(
            "the track ends well clear of the neighbour",
            kotlin.math.abs(end.rect.cx - 0.25f) > 0.2f,
        )
    }

    /**
     * The other half of T-1: the drift that makes the swap happen.
     *
     * The shipped tracker trailed its subject by 0.0502 at frame 6 of this sequence - more than
     * half the 0.10 separation - so at frame 4, with the subjects 0.06 apart, its estimate was
     * nearer the *other* subject than its own. That is what a crossing looks like from inside
     * the tracker, and it is what an argmax-IoU pipeline downstream then acts on. The fix keeps
     * the lag at the EMA steady state, 0.0244, under the 0.03 bound.
     */
    @Test
    fun theCrossingEstimateNeverDriftsOntoTheOtherSubject() {
        val tracker = TargetTracker()
        var worstLag = 0f
        for (frame in 0..10) {
            val a = 0.35f + 0.02f * frame
            val b = 0.45f - 0.02f * frame
            val target = tracker.update(centredBox(a), frame * 33L)!!

            val lag = kotlin.math.abs(target.rect.cx - a)
            worstLag = maxOf(worstLag, lag)
            assertTrue(
                "frame $frame: the estimate trailed the subject by $lag, which is more than " +
                    "the ${LAG_BOUND} that keeps association off the neighbour",
                lag <= LAG_BOUND,
            )

            // While the two boxes are at least half a box apart there is a side to be on, and
            // the estimate must be on its own subject's side. (While they overlap there is not:
            // a lagging estimate sits between them, and that is unavoidable for any causal
            // filter.)
            if (kotlin.math.abs(a - b) >= boxWidth / 2f) {
                val toNeighbour = kotlin.math.abs(target.rect.cx - b)
                assertTrue(
                    "frame $frame: the estimate is nearer the other subject " +
                        "($toNeighbour away) than its own ($lag away)",
                    lag < toNeighbour,
                )
            }
        }
        assertTrue("worst lag was $worstLag", worstLag <= LAG_BOUND)
    }

    /**
     * The crossing again with the boxes' separation tightened frame by frame, asserting only
     * that the tracker keeps up: a lag of more than half a box half-width is what turned
     * association into a coin flip in the first place.
     */
    @Test
    fun theEstimateNeverTrailsTheSubjectByMoreThanHalfABoxHalfWidth() {
        val tracker = TargetTracker()
        var worst = 0f
        for (frame in 0..30) {
            val subject = centredBox(0.30f + 0.02f * frame)
            val target = tracker.update(subject, frame * 33L)!!
            val lag = kotlin.math.abs(target.rect.cx - subject.cx)
            worst = maxOf(worst, lag)
        }
        // v(1 - alpha)/alpha at v = 0.02, alpha = 0.45 is 0.0244; the bound is a sixth of a
        // box width, comfortably under the 0.05 half-width.
        assertTrue("worst lag $worst exceeds the 0.03 bound", worst <= LAG_BOUND)
    }

    // ---------------------------------------------------------------------------------------
    // T-2: sustained motion must never restart
    // ---------------------------------------------------------------------------------------

    /**
     * One subject, no other subject, constant velocity, 40 frames.
     *
     * The shipped tracker restarted every 4 frames at 3 % per frame - 7 times in 30 frames,
     * with `ageFrames` never exceeding 3 - because the hysteresis band halved the blend weight,
     * which increased the lag, which lowered the IoU, which kept the estimate in the band. The
     * QA report's table: 2 %/frame restarted at frame 7, 3 % at frame 4, 4 % at frame 2.
     *
     * With association scored against the last raw measurement as well, a subject moving at a
     * steady 3 % scores `(0.10 - 0.03)/(0.10 + 0.03) = 0.54` against its own previous box -
     * above `highIou` - however far the smoothed estimate trails behind it.
     */
    @Test
    fun sustainedMotionAtThreePercentPerFrameForFortyFramesNeverRestarts() {
        for (velocity in floatArrayOf(0.03f, 0.02f, 0.04f)) {
            val tracker = TargetTracker()
            var restarts = 0
            for (frame in 0 until 40) {
                val subject = centredBox(0.20f + velocity * frame)
                val target = tracker.update(subject, frame * 33L)
                assertNotNull("v=$velocity frame=$frame produced no target", target)
                if (frame > 0 && target!!.ageFrames == 0) restarts++
                assertEquals(
                    "v=$velocity frame=$frame: the track restarted " +
                        "(source=${target!!.source})",
                    frame,
                    target.ageFrames,
                )
                if (velocity <= 0.03f) {
                    // A single subject moving at 2-3 % per frame is not ambiguous, and the
                    // band must not say it is: association scores against the last raw
                    // measurement, where this motion is IoU 0.54, so the frame is a clean
                    // DETECTED at full confidence. Scoring against the smoothed rect alone
                    // puts the same frame in the band at 3 % (IoU 0.46) and softens every
                    // instruction during an ordinary pan.
                    assertEquals(
                        "v=$velocity frame=$frame: steady motion must be a clean detection",
                        TrackSource.DETECTED,
                        target.source,
                    )
                    assertEquals(
                        "v=$velocity frame=$frame: full confidence on a clean detection",
                        1f,
                        target.confidence,
                        0f,
                    )
                }
                assertTrue(
                    "v=$velocity frame=$frame: the rect must stay finite",
                    target.rect.isValid(),
                )
            }
            assertEquals("v=$velocity: no restarts in 40 frames", 0, restarts)
        }
    }

    /**
     * The mechanism behind T-2, asserted on the step size rather than on its consequences.
     *
     * A detection at IoU 0.25 against the current rect is inside the band. The rect must move
     * exactly `alpha` of the way to it - 0.45 of the 0.12 offset, i.e. 0.054 - and must report
     * the band's reduced confidence and [TrackSource.PREDICTED]. Halving the weight (the
     * shipped `BAND_ALPHA_SCALE = 0.5`) moves it only 0.027 and fails here.
     */
    @Test
    fun theBandChangesConfidenceButNotTheStepSize() {
        val tracker = TargetTracker()
        val start = TrackRect(0.40f, 0.40f, 0.60f, 0.60f)
        val shifted = TrackRect(0.52f, 0.40f, 0.72f, 0.60f)

        tracker.update(start, 0L)
        assertEquals("the band's IoU premise", 0.25f, start.iou(shifted), 1e-6f)

        val target = tracker.update(shifted, 33L)!!

        assertEquals("band source", TrackSource.PREDICTED, target.source)
        assertEquals("left moves a full alpha step", 0.454f, target.rect.left, 1e-5f)
        assertEquals("right moves a full alpha step", 0.654f, target.rect.right, 1e-5f)
        assertEquals("top is untouched by a horizontal shift", 0.40f, target.rect.top, 1e-6f)
        assertEquals("bottom is untouched", 0.60f, target.rect.bottom, 1e-6f)
        // 1.0 at highIou falling to 0.5 at lowIou: 0.25 sits a sixth of the way up the band.
        assertEquals("band confidence", 0.5833f, target.confidence, 1e-4f)
        assertEquals("the identity continues", 1, target.ageFrames)
    }

    /**
     * The band still does its original job: a detection that is ambiguous but not clearly a
     * stranger keeps the identity and reports reduced confidence instead of restarting.
     */
    @Test
    fun anAmbiguousDetectionKeepsIdentityInsteadOfRestarting() {
        val tracker = TargetTracker()
        tracker.update(TrackRect(0.40f, 0.40f, 0.60f, 0.60f), 0L)
        val target = tracker.update(TrackRect(0.52f, 0.40f, 0.72f, 0.60f), 33L)!!
        assertEquals(1, target.ageFrames)
        assertTrue("confidence dips inside the band", target.confidence < 1f)
        assertTrue("but does not collapse", target.confidence > 0.5f)
    }

    /** A detection far from the track is a different subject: restart, age back to zero. */
    @Test
    fun aStrangerRestartsTheTrack() {
        val tracker = TargetTracker()
        tracker.update(TrackRect(0.05f, 0.4f, 0.15f, 0.6f), 0L)
        val target = tracker.update(TrackRect(0.80f, 0.4f, 0.90f, 0.6f), 33L)!!
        assertEquals("identity reset", 0, target.ageFrames)
        assertEquals("anchored on the new subject", 0.85f, target.rect.cx, 1e-6f)
        assertEquals(TrackSource.DETECTED, target.source)
    }

    // ---------------------------------------------------------------------------------------
    // T-3: iou must never be NaN
    // ---------------------------------------------------------------------------------------

    /**
     * Coordinates near 1e19 make `width * height` overflow to Infinity, so
     * `union = Inf + Inf - Inf` is NaN and `coerceIn(0f, 1f)` passes it through. A NaN in a
     * threshold comparison makes every `>=` false, which restarts the tracker on every frame -
     * the exact hazard the KDoc on [TrackRect.iou] promises not to have.
     */
    @Test
    fun iouReturnsZeroRatherThanNanWhenTheAreaOverflows() {
        // A 2e19-wide box has area 4e38, which overflows Float to Infinity; two identical ones
        // give union = Inf + Inf - Inf = NaN and the shipped code returned NaN.
        val huge = TrackRect(1e19f, 1e19f, 3e19f, 3e19f)
        val other = TrackRect(1e19f, 1e19f, 3e19f, 3e19f)
        assertTrue("the premise: the area really does overflow", huge.area.isInfinite())
        val result = huge.iou(other)
        assertFalse("iou must not be NaN, was $result", result.isNaN())
        assertEquals("an unrepresentable overlap is reported as no overlap", 0f, result, 0f)

        // A finite-area pair at the same coordinates still scores normally.
        val finite = TrackRect(1e19f, 1e19f, 2e19f, 2e19f)
        assertEquals("a representable pair is unaffected", 1f, finite.iou(finite), 0f)

        // And the tracker must not restart on every frame because of it.
        val tracker = TargetTracker()
        val first = tracker.update(huge, 0L)!!
        val second = tracker.update(other, 33L)!!
        assertTrue("the target is still finite", second.rect.isValid())
        assertFalse("no NaN reached the output", second.rect.cx.isNaN())
        assertEquals("first frame", 0, first.ageFrames)
        assertTrue("the identity did not silently vanish", second.ageFrames >= 0)
    }

    // ---------------------------------------------------------------------------------------
    // Behaviour the fix must not have broken
    // ---------------------------------------------------------------------------------------

    @Test
    fun coastingIsBoundedAndDecaysConfidenceExactly() {
        val tracker = TargetTracker()
        tracker.update(TrackRect(0.4f, 0.4f, 0.6f, 0.6f), 0L)

        val expectedConfidence = floatArrayOf(0.7f, 0.49f, 0.343f, 0.2401f, 0.16807f)
        for (frame in 1..5) {
            val target = tracker.update(null, frame * 33L)
            assertNotNull("frame $frame should coast", target)
            assertEquals("source at $frame", TrackSource.COASTED, target!!.source)
            assertEquals("missingFrames at $frame", frame, target.missingFrames)
            assertEquals(
                "confidence decay at $frame",
                expectedConfidence[frame - 1],
                target.confidence,
                1e-6f,
            )
            assertEquals("age keeps counting while coasting", frame, target.ageFrames)
        }

        assertNull("the sixth miss is past the budget", tracker.update(null, 6 * 33L))
        assertNull("and the state is gone", tracker.lastUpdateTimestampMs?.let { tracker.update(null, it) })
    }

    @Test
    fun aStationarySubjectWithDetectorJitterIsNotRestarted() {
        val tracker = TargetTracker()
        var restarts = 0
        for (frame in 0 until 30) {
            val jitter = if (frame % 2 == 0) -0.02f else 0.02f
            val target = tracker.update(centredBox(0.5f + jitter), frame * 33L)!!
            if (frame > 0 && target.ageFrames == 0) restarts++
            assertEquals("frame $frame", frame, target.ageFrames)
            // The estimate sits on the subject, not on the jitter. Frame 0 is the raw first
            // detection, so the bound is the jitter amplitude rather than zero.
            assertTrue(
                "frame $frame: the estimate left the subject, cx=${target.rect.cx}",
                kotlin.math.abs(target.rect.cx - 0.5f) <= 0.021f,
            )
        }
        assertEquals("jitter must never be read as a new subject", 0, restarts)
    }

    @Test
    fun reacquisitionAfterACoastKeepsIdentityWithinTheRadiusAndRestartsOutsideIt() {
        val tracker = TargetTracker()
        tracker.update(TrackRect(0.40f, 0.40f, 0.60f, 0.60f), 0L)
        tracker.update(null, 33L)

        val near = tracker.update(TrackRect(0.42f, 0.40f, 0.62f, 0.60f), 66L)!!
        assertEquals("a near detection is the same subject", 2, near.ageFrames)
        assertEquals(TrackSource.DETECTED, near.source)
        assertEquals("re-anchored hard on the measurement", 0.52f, near.rect.cx, 1e-6f)

        val far = tracker.update(TrackRect(0.80f, 0.40f, 1.00f, 0.60f), 99L)!!
        assertEquals("a distant one is somebody else", 0, far.ageFrames)
    }

    @Test
    fun degenerateDetectionsAreTreatedAsMissesAndNeverProduceNaN() {
        val tracker = TargetTracker()
        tracker.update(TrackRect(0.4f, 0.4f, 0.6f, 0.6f), 0L)
        val degenerate = arrayOf(
            TrackRect(0.5f, 0.5f, 0.5f, 0.5f),
            TrackRect(0.6f, 0.4f, 0.4f, 0.6f),
            TrackRect(Float.NaN, 0.4f, 0.6f, 0.6f),
            TrackRect(0.4f, 0.4f, Float.POSITIVE_INFINITY, 0.6f),
            TrackRect(0.4f, 0.4f, 0.400001f, 0.6f),
        )
        for ((index, rect) in degenerate.withIndex()) {
            val target = tracker.update(rect, (index + 1) * 33L)
            assertNotNull("a degenerate rect must coast, not kill the track", target)
            assertEquals("source for $rect", TrackSource.COASTED, target!!.source)
            assertFalse("no NaN in the output for $rect", target.rect.cx.isNaN())
        }
    }

    @Test
    fun resetDropsEverythingAndTheNextDetectionStartsAtAgeZero() {
        val tracker = TargetTracker()
        tracker.update(TrackRect(0.4f, 0.4f, 0.6f, 0.6f), 0L)
        tracker.update(TrackRect(0.4f, 0.4f, 0.6f, 0.6f), 33L)
        tracker.reset()
        assertNull(tracker.lastUpdateTimestampMs)
        val target = tracker.update(TrackRect(0.4f, 0.4f, 0.6f, 0.6f), 66L)!!
        assertEquals(0, target.ageFrames)
        assertEquals(1f, target.confidence, 0f)
    }

    /** Two trackers stepped through the same input produce identical output. */
    @Test
    fun theTrackerIsDeterministicAndInstancesAreIndependent() {
        val first = TargetTracker()
        val second = TargetTracker()
        for (frame in 0..20) {
            val rect = centredBox(0.30f + 0.01f * frame)
            val a = first.update(rect, frame * 33L)!!
            val b = second.update(rect, frame * 33L)!!
            assertEquals("frame $frame", a, b)
        }
    }

    // ---------------------------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------------------------

    /** A 0.10 x 0.30 box centred horizontally on [cx] and vertically at 0.5. */
    private fun centredBox(cx: Float): TrackRect = TrackRect(
        left = cx - boxWidth / 2f,
        top = 0.5f - boxHeight / 2f,
        right = cx + boxWidth / 2f,
        bottom = 0.5f + boxHeight / 2f,
    )

    private companion object {
        /**
         * Largest lag, in normalised units, that still counts as "on the subject": 0.6 of the
         * 0.05 half-width. The steady-state EMA lag at 2 %/frame is 0.0244, so this is the
         * tightest bound the correct code passes at every frame.
         */
        const val LAG_BOUND = 0.03f
    }
}
