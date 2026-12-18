package app.sightline.coach.track

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * Behavioural tests for [TargetTracker].
 *
 * Every test drives the tracker with an explicit timestamp and asserts on exact
 * or tightly bounded values, so results are deterministic and do not depend on
 * wall-clock time, frame rate or detector noise.
 *
 * A note on what the anti-swap test can and cannot prove: the tracker's API
 * accepts one detection per frame, so "identity" here means continuity of
 * [TrackedTarget.ageFrames] and the rect staying with the subject we were
 * already following, not multi-hypothesis assignment. The test is written to
 * fail if the tracker ever restarts on, or snaps its rect onto, the neighbour.
 */
class TargetTrackerTest {

    private val config = TrackerConfig()

    /** Builds a rect from a centre and a size, which is how the sequences below are authored. */
    private fun rectAt(cx: Float, cy: Float, width: Float, height: Float): TrackRect =
        TrackRect(
            left = cx - width / 2f,
            top = cy - height / 2f,
            right = cx + width / 2f,
            bottom = cy + height / 2f,
        )

    /** Subject A of the crossing scenario: 0.10 x 0.12, centred at (0.30, 0.50). */
    private fun subjectA(): TrackRect = rectAt(0.30f, 0.50f, 0.10f, 0.12f)

    /** Runs [count] identical detections and returns the final target. */
    private fun settle(
        tracker: TargetTracker,
        detection: TrackRect,
        count: Int,
        startTimestampMs: Long = 0L,
    ): TrackedTarget {
        var last: TrackedTarget? = null
        for (i in 0 until count) {
            last = tracker.update(detection, startTimestampMs + i * FRAME_MS)
        }
        return requireNotNull(last) { "expected a target after $count detections" }
    }

    // ---------------------------------------------------------------- geometry

    @Test
    fun iouIsSymmetricAndOneForIdenticalRects() {
        val a = rectAt(0.30f, 0.50f, 0.10f, 0.12f)
        val b = rectAt(0.34f, 0.52f, 0.10f, 0.12f)

        assertEquals(1f, a.iou(a), 1e-6f)
        assertEquals(a.iou(b), b.iou(a), 1e-6f)
        assertEquals(0f, a.iou(rectAt(0.90f, 0.10f, 0.05f, 0.05f)), 1e-6f)
    }

    @Test
    fun iouMatchesHandComputedOverlap() {
        // Two 0.10 x 0.10 boxes offset by 0.05 horizontally: intersection 0.005,
        // union 0.015, so IoU is exactly 1/3.
        val a = rectAt(0.30f, 0.50f, 0.10f, 0.10f)
        val b = rectAt(0.35f, 0.50f, 0.10f, 0.10f)

        assertEquals(1f / 3f, a.iou(b), 1e-5f)
    }

    @Test
    fun zeroAreaRectIsInvalid() {
        assertFalse(TrackRect(0.4f, 0.4f, 0.4f, 0.4f).isValid())
        assertFalse(TrackRect(0.4f, 0.4f, 0.3f, 0.5f).isValid())
        assertFalse(TrackRect(Float.NaN, 0.4f, 0.6f, 0.5f).isValid())
        assertTrue(subjectA().isValid())
    }

    @Test
    fun expandedGrowsEveryEdge() {
        val base = TrackRect(0.30f, 0.40f, 0.40f, 0.60f)
        val grown = base.expanded(0.02f)

        assertEquals(0.28f, grown.left, 1e-6f)
        assertEquals(0.38f, grown.top, 1e-6f)
        assertEquals(0.42f, grown.right, 1e-6f)
        assertEquals(0.62f, grown.bottom, 1e-6f)
        // Negative expansion is clamped, never a silent shrink.
        assertEquals(base, base.expanded(-0.5f))
    }

    // ------------------------------------------------------------- smoothing

    @Test
    fun steadyDetectionProducesSteadyTarget() {
        val tracker = TargetTracker(config)
        val detection = TrackRect(0.30f, 0.40f, 0.40f, 0.60f)
        var previousCx = Float.NaN
        var last: TrackedTarget? = null

        for (i in 0 until 12) {
            val target = tracker.update(detection, i * FRAME_MS)
            assertNotNull(target)
            val current = requireNotNull(target)
            assertEquals(TrackSource.DETECTED, current.source)
            assertEquals(0, current.missingFrames)
            assertEquals(detection, current.rect)
            assertEquals(1f, current.confidence, 1e-6f)
            if (!previousCx.isNaN()) {
                assertEquals("cx must not oscillate on a static detection", previousCx, current.cx(), 1e-6f)
            }
            previousCx = current.cx()
            last = current
        }

        val finalTarget = requireNotNull(last)
        // The establishing frame is age 0, so 12 updates leave age 11.
        assertEquals(11, finalTarget.ageFrames)
    }

    @Test
    fun jitterIsAttenuatedBySmoothing() {
        val tracker = TargetTracker(config)
        val baseCx = 0.35f
        val jitter = 0.01f
        val outputCx = ArrayList<Float>()

        for (i in 0 until 40) {
            // Alternating +/- jitter is the worst case a detector produces on a
            // stationary subject; smoothing must shrink it, not just average it.
            val offset = if (i % 2 == 0) jitter else -jitter
            val detection = rectAt(baseCx + offset, 0.50f, 0.10f, 0.12f)
            val target = requireNotNull(tracker.update(detection, i * FRAME_MS))
            outputCx.add(target.cx())
        }

        val tail = outputCx.subList(30, 40)
        val outputAmplitude = (tail.maxOrNull() ?: 0f) - (tail.minOrNull() ?: 0f)
        val inputAmplitude = 2f * jitter

        assertTrue("output jitter must be smaller than input jitter", outputAmplitude < inputAmplitude)
        // Steady-state gain for alternating noise is alpha / (2 - alpha) ~ 0.29.
        assertTrue(
            "output jitter should be well under half the input, was $outputAmplitude",
            outputAmplitude < inputAmplitude * 0.5f,
        )
        assertTrue("smoothing must not freeze the rect entirely", outputAmplitude > 0f)
    }

    // -------------------------------------------------------------- coasting

    @Test
    fun singleDroppedFrameCoastsWithPreviousRect() {
        val tracker = TargetTracker(config)
        val detection = subjectA()
        val before = settle(tracker, detection, 6)

        val coasted = tracker.update(null, 6 * FRAME_MS)
        assertNotNull(coasted)
        val target = requireNotNull(coasted)

        assertEquals(TrackSource.COASTED, target.source)
        assertEquals("a coast holds the last rect, it does not invent motion", before.rect, target.rect)
        assertEquals(1, target.missingFrames)
        assertEquals(before.ageFrames + 1, target.ageFrames)
        assertEquals(config.confidenceDecay, target.confidence, 1e-6f)
    }

    @Test
    fun coastingIsBoundedAndThenAdmitsLoss() {
        val tracker = TargetTracker(config)
        val detection = subjectA()
        settle(tracker, detection, 5)

        for (frame in 1..config.maxCoastFrames) {
            val target = tracker.update(null, (5 + frame) * FRAME_MS)
            assertNotNull("frame $frame of ${config.maxCoastFrames} is still within the coast budget", target)
            assertEquals(TrackSource.COASTED, requireNotNull(target).source)
        }

        // maxCoastFrames + 1 consecutive drops: the tracker must admit the loss.
        val lost = tracker.update(null, (6 + config.maxCoastFrames) * FRAME_MS)
        assertNull("the tracker must report loss rather than hold a stale box forever", lost)

        // And it is genuinely reset: the next detection is a brand new subject.
        val fresh = requireNotNull(tracker.update(detection, (7 + config.maxCoastFrames) * FRAME_MS))
        assertEquals(0, fresh.ageFrames)
        assertEquals(0, fresh.missingFrames)
        assertEquals(1f, fresh.confidence, 1e-6f)
        assertEquals(TrackSource.DETECTED, fresh.source)
    }

    @Test
    fun confidenceDecaysMonotonicallyWhileCoasting() {
        val tracker = TargetTracker(config)
        settle(tracker, subjectA(), 5)

        var previous = 1f
        var observations = 0
        for (frame in 1..config.maxCoastFrames) {
            val target = requireNotNull(tracker.update(null, (5 + frame) * FRAME_MS))
            assertEquals(TrackSource.COASTED, target.source)
            assertTrue(
                "confidence must fall every coasted frame, was $previous then ${target.confidence}",
                target.confidence < previous,
            )
            assertTrue("confidence must stay in 0..1", target.confidence in 0f..1f)
            previous = target.confidence
            observations++
        }

        assertEquals(config.maxCoastFrames, observations)
        // 0.7 ^ 5 ~= 0.168, i.e. the decay and the frame budget agree on when
        // the target stops being usable.
        assertTrue("confidence should be low by the end of the budget, was $previous", previous < 0.2f)
    }

    // -------------------------------------------------------- re-acquisition

    @Test
    fun detectionWithinReacquireRadiusReanchors() {
        val tracker = TargetTracker(config)
        val detection = subjectA()
        val beforeCoast = settle(tracker, detection, 6)

        tracker.update(null, 6 * FRAME_MS)
        tracker.update(null, 7 * FRAME_MS)

        // The subject kept walking during the dropout: 0.05 right, well inside
        // the 0.15 reacquire radius.
        val reappeared = rectAt(0.35f, 0.50f, 0.10f, 0.12f)
        val target = requireNotNull(tracker.update(reappeared, 8 * FRAME_MS))

        assertEquals(TrackSource.DETECTED, target.source)
        assertEquals("re-acquisition re-anchors hard on the fresh measurement", reappeared, target.rect)
        assertEquals(0, target.missingFrames)
        assertEquals(1f, target.confidence, 1e-6f)
        assertEquals("the same subject continues, it is not a new target", beforeCoast.ageFrames + 3, target.ageFrames)
    }

    @Test
    fun detectionFarAwayStartsNewTarget() {
        val tracker = TargetTracker(config)
        val detection = subjectA()
        val beforeCoast = settle(tracker, detection, 6)

        tracker.update(null, 6 * FRAME_MS)
        tracker.update(null, 7 * FRAME_MS)

        // 0.45 away: far outside the 0.15 reacquire radius, so this is somebody else.
        val stranger = rectAt(0.75f, 0.50f, 0.10f, 0.12f)
        val target = requireNotNull(tracker.update(stranger, 8 * FRAME_MS))

        assertEquals(stranger, target.rect)
        assertEquals(TrackSource.DETECTED, target.source)
        assertEquals("a distant detection must not inherit the old subject's identity", 0, target.ageFrames)
        assertEquals(0, target.missingFrames)
        assertTrue(
            "age must reset, not continue from ${beforeCoast.ageFrames}",
            target.ageFrames != beforeCoast.ageFrames + 3,
        )
    }

    // ------------------------------------------------------------ hysteresis

    @Test
    fun ambiguousOverlapKeepsIdentityAndIsMarkedPredicted() {
        val tracker = TargetTracker(config)
        val locked = settle(tracker, subjectA(), 8)

        // A 0.10 x 0.10 box 0.06 to the right of the tracked box scores 0.25
        // IoU: inside the 0.2..0.5 hysteresis band.
        val neighbour = rectAt(0.36f, 0.50f, 0.10f, 0.10f)
        val iou = locked.rect.iou(neighbour)
        assertTrue("fixture must land inside the band, was $iou", iou in config.lowIou..config.highIou)

        val target = requireNotNull(tracker.update(neighbour, 8 * FRAME_MS))

        assertEquals(TrackSource.PREDICTED, target.source)
        assertEquals("an ambiguous frame is not a restart", locked.ageFrames + 1, target.ageFrames)
        assertEquals(0, target.missingFrames)
        assertTrue("band confidence must be below a confident match", target.confidence < 1f)
        assertTrue("band confidence must stay usable", target.confidence >= 0.5f)
        // Blended with the reduced alpha, the rect must not travel the whole way
        // to the neighbour's box.
        val travelled = abs(target.cx() - locked.cx())
        val gap = abs(neighbour.cx - locked.cx())
        assertTrue("rect travelled $travelled of a $gap gap; it should lag", travelled < gap * config.alpha)
    }

    @Test
    fun twoNearbySubjectsDoNotSwapIdentity() {
        val tracker = TargetTracker(config)
        var previous = settle(tracker, subjectA(), 8)
        val ageBeforeCrossing = previous.ageFrames

        // Subject B walks past A. While they overlap, the detector's single box
        // for A is dragged toward B and scores only 0.25..0.46 IoU against the
        // track: every one of these frames is below highIou, so a tracker with a
        // single 0.5 threshold would abandon A and restart on the neighbour on
        // the first of them - the identity swap this test exists to catch.
        val crossing = listOf(0.36f, 0.355f, 0.36f)
        var bandFrames = 0
        var timestamp = 8L

        for (cx in crossing) {
            val detection = rectAt(cx, 0.50f, 0.10f, 0.12f)
            val expectedIou = previous.rect.iou(detection)
            assertTrue(
                "crossing frame at cx=$cx fell outside the association band (IoU $expectedIou); " +
                    "the fixture no longer exercises hysteresis",
                expectedIou >= config.lowIou,
            )
            assertTrue(
                "crossing frame at cx=$cx is no longer ambiguous (IoU $expectedIou); " +
                    "it would take the confident branch and prove nothing",
                expectedIou < config.highIou,
            )

            val target = requireNotNull(tracker.update(detection, timestamp * FRAME_MS))

            // Identity is age continuity: a restart would set this to 0.
            assertEquals(
                "identity must survive the crossing: age must advance by one",
                previous.ageFrames + 1,
                target.ageFrames,
            )
            assertEquals(0, target.missingFrames)
            assertEquals(TrackSource.PREDICTED, target.source)
            bandFrames++

            // The rect lags the ambiguous measurement instead of snapping to it,
            // which is what stops the box visibly jumping onto the neighbour.
            val moved = abs(target.cx() - previous.cx())
            val pull = abs(detection.cx - previous.cx())
            assertTrue(
                "rect moved $moved toward a $pull pull; the band must damp it below alpha",
                moved <= pull * config.alpha + 1e-6f,
            )
            assertTrue(
                "rect adopted the neighbour's box wholesale",
                abs(target.cx() - detection.cx) > 0.01f,
            )
            assertTrue("rect must not wander off the subject", abs(target.cx() - subjectA().cx) < 0.05f)
            previous = target
            timestamp++
        }

        assertTrue("fixture must include ambiguous frames, saw $bandFrames", bandFrames > 0)
        assertEquals("exactly the crossing frames were ambiguous", crossing.size, bandFrames)
        assertEquals(ageBeforeCrossing + crossing.size, previous.ageFrames)

        // B passes and A is detected again: the track converges back onto A with
        // the same identity, not a fresh one.
        for (i in 0 until 6) {
            previous = requireNotNull(tracker.update(subjectA(), timestamp * FRAME_MS))
            timestamp++
        }
        assertEquals(TrackSource.DETECTED, previous.source)
        assertEquals(subjectA().cx, previous.cx(), 0.005f)
        assertTrue("track should have re-converged on the subject", previous.rect.iou(subjectA()) > 0.95f)
        assertEquals(
            "the whole crossing plus recovery must stay one continuous track",
            ageBeforeCrossing + crossing.size + 6,
            previous.ageFrames,
        )
    }

    @Test
    fun clearlyDifferentSubjectRestartsRatherThanBlending() {
        val tracker = TargetTracker(config)
        val locked = settle(tracker, subjectA(), 8)

        // IoU with the tracked rect is 0 here: nothing about this detection says
        // "same subject", so the tracker must start over rather than smear the
        // two boxes into an average that matches neither.
        val elsewhere = rectAt(0.70f, 0.30f, 0.10f, 0.12f)
        assertEquals(0f, locked.rect.iou(elsewhere), 1e-6f)

        val target = requireNotNull(tracker.update(elsewhere, 8 * FRAME_MS))
        assertEquals(elsewhere, target.rect)
        assertEquals(0, target.ageFrames)
        assertEquals(TrackSource.DETECTED, target.source)
    }

    // -------------------------------------------------------- invalid input

    @Test
    fun invalidRectIsTreatedAsMissedDetection() {
        val tracker = TargetTracker(config)
        val before = settle(tracker, subjectA(), 5)

        val degenerate = TrackRect(0.40f, 0.40f, 0.40f, 0.40f)
        assertFalse(degenerate.isValid())

        val target = requireNotNull(tracker.update(degenerate, 5 * FRAME_MS))
        assertEquals("a zero-area box is a detector failure, not a target", TrackSource.COASTED, target.source)
        assertEquals(before.rect, target.rect)
        assertEquals(1, target.missingFrames)
        assertEquals(before.confidence * config.confidenceDecay, target.confidence, 1e-6f)

        // With no target at all, an invalid rect yields nothing at all.
        val fresh = TargetTracker(config)
        assertNull(fresh.update(degenerate, 0L))
        assertNull(fresh.update(null, FRAME_MS))
    }

    // ---------------------------------------------------------------- reset

    @Test
    fun resetReturnsTrackerToInitialState() {
        val tracker = TargetTracker(config)
        settle(tracker, subjectA(), 4)
        tracker.update(null, 4 * FRAME_MS)
        assertNotNull(tracker.lastUpdateTimestampMs)

        tracker.reset()
        assertNull("reset must clear the clock too", tracker.lastUpdateTimestampMs)

        // No state: a dropped frame has nothing to coast.
        assertNull(tracker.update(null, 100 * FRAME_MS))

        val target = requireNotNull(tracker.update(subjectA(), 101 * FRAME_MS))
        assertEquals(0, target.ageFrames)
        assertEquals(0, target.missingFrames)
        assertEquals(1f, target.confidence, 1e-6f)
        assertEquals(TrackSource.DETECTED, target.source)
        assertEquals(subjectA(), target.rect)
    }

    @Test
    fun resetDuringCoastDiscardsTheHeldRect() {
        val tracker = TargetTracker(config)
        settle(tracker, subjectA(), 4)
        tracker.update(null, 4 * FRAME_MS)

        tracker.reset()
        val afterReset = tracker.update(null, 5 * FRAME_MS)
        assertNull("the coasted rect must not survive a reset", afterReset)
    }

    // ------------------------------------------------------------ config guard

    @Test
    fun configRejectsInvertedThresholds() {
        val error = runCatching { TrackerConfig(highIou = 0.1f, lowIou = 0.6f) }.exceptionOrNull()
        assertNotNull("inverted IoU thresholds must be rejected at construction", error)
        assertTrue(error is IllegalArgumentException)
    }

    @Test
    fun configDefaultsAreTheDocumentedOnes() {
        val defaults = TrackerConfig()
        assertEquals(0.5f, defaults.highIou, 0f)
        assertEquals(0.2f, defaults.lowIou, 0f)
        assertEquals(0.45f, defaults.alpha, 0f)
        assertEquals(5, defaults.maxCoastFrames)
        assertEquals(0.7f, defaults.confidenceDecay, 0f)
        assertEquals(0.15f, defaults.reacquireRadius, 0f)
    }

    private fun TrackedTarget.cx(): Float = rect.cx

    private companion object {
        /** 30fps frame interval, used only to make timestamps realistic. */
        const val FRAME_MS = 33L
    }
}
