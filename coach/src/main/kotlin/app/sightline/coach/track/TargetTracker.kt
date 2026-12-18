package app.sightline.coach.track

import kotlin.math.max
import kotlin.math.min

/**
 * Single-subject tracker for the Sightline coaching loop.
 *
 * The guidance solver needs a subject rectangle on *every* frame. A detector
 * alone cannot supply that: it drops the subject for a frame or two during
 * motion blur or a brief occlusion, and its box jitters by a percent or so even
 * on a stationary subject. Either artefact makes the on-screen instruction
 * flicker or jump, which reads to the user as the app being broken. This class
 * turns a lossy, noisy per-frame detection stream into a continuous, smooth
 * track, and - importantly - tells the truth when it has lost the subject
 * instead of holding a stale box forever.
 *
 * One instance per capture session. The tracker is not thread-safe; drive it
 * from the analysis thread that also owns the detector.
 *
 * All state advances on the timestamp the caller injects. Nothing in here reads
 * the system clock, so a test can step the tracker frame by frame and assert on
 * exact values.
 *
 * ## Association, and why there are two thresholds
 *
 * Each detection is scored by IoU against **both** of these anchors, and the
 * better score wins:
 *
 *  - the current smoothed rect, which carries the track's identity, and
 *  - the last **raw** measurement, which carries no smoothing error at all.
 *
 * Using the maximum of the two is the rule that makes the smoothing free of
 * consequence for association. Scoring against the smoothed rect alone was the
 * shipped behaviour and it is self-defeating: the EMA trails a moving subject by
 * `v(1 - alpha)/alpha`, which at 2 % of frame width per frame and the default
 * alpha is 0.0244 - half a box half-width. The lag therefore lands inside the
 * IoU of a *neighbouring* subject, and association degenerates into a coin flip
 * exactly when two subjects pass each other. The raw measurement has no such
 * lag, so a subject moving at a steady 3 % per frame still scores
 * `(w - v)/(w + v) = 0.54` against its own previous box and is recognised
 * cleanly, however far the smoothed estimate trails behind.
 *
 * The bands then mean:
 *
 *  - `iou >= highIou`: same subject. Smooth and continue.
 *  - `lowIou <= iou < highIou`: ambiguous. Same subject - keep the identity -
 *    but report reduced confidence as [TrackSource.PREDICTED].
 *  - `iou < lowIou`: a different subject. Restart on it.
 *
 * The band is the hysteresis. With a single IoU threshold in the middle of that
 * range, two subjects standing close together push each other across the line
 * every few frames as they shuffle, and the tracker's identity flips between
 * them - the box visibly snaps from one person to the other and back. Two
 * thresholds give the ambiguous region memory: once associated, a subject has
 * to move *clearly* away (below [TrackerConfig.lowIou]) before the tracker
 * abandons it.
 *
 * **The band does not slow the estimate down.** It used to: inside the band the
 * blend weight was halved, on the theory that a cautious step keeps the rect on
 * the subject we already own. That is backwards, and it is a positive-feedback
 * loop - a smaller weight means a *larger* steady-state lag `v(1 - alpha)/alpha`,
 * a larger lag means a *lower* IoU, and a lower IoU keeps the estimate inside
 * the band that caused it. Measured on a single subject with no second subject
 * anywhere: at 3 % of frame width per frame the shipped tracker restarted every
 * 4 frames and `ageFrames` never exceeded 3, and at 2 % every 7. Every restart
 * snaps the box to the raw measurement, which is the flicker this class exists
 * to remove. The band now changes only the reported confidence; the blend weight
 * is `alpha` in both bands.
 *
 * @param config thresholds and smoothing constants; see [TrackerConfig] for why
 *   each default has the value it does.
 */
class TargetTracker(
    private val config: TrackerConfig = TrackerConfig(),
) {
    private var rect: TrackRect? = null

    /**
     * The most recent measurement this tracker accepted, un-smoothed.
     *
     * This is the association anchor that has no lag: [rect] trails a moving
     * subject, so scoring a detection against [rect] alone makes the decision
     * depend on the smoothing constant. It is null only before the first
     * detection of a subject.
     */
    private var lastMeasured: TrackRect? = null

    private var confidence: Float = 0f
    private var ageFrames: Int = 0
    private var missingFrames: Int = 0
    private var lastTimestampMs: Long? = null

    /**
     * Timestamp of the most recent [update] call, or null when the tracker holds
     * no state.
     *
     * The clock is injected, never read. It is surfaced here so the caller can
     * tell a live track from a stale one (the analysis pipeline can stall while
     * the tracker still holds a rect), and so a later velocity model can
     * extrapolate from real inter-frame deltas without changing this API.
     */
    val lastUpdateTimestampMs: Long?
        get() = lastTimestampMs

    /**
     * Feed one frame to the tracker.
     *
     * @param detection the subject rect reported by the detector this frame, or
     *   null if it reported nothing. A rect that fails [TrackRect.isValid] is
     *   treated exactly as null: a zero-area box is a detector failure, not a
     *   subject, and letting it into the association maths would either divide
     *   by a zero union or anchor the track to a degenerate rect.
     * @param timestampMs capture timestamp of this frame, in milliseconds. Used
     *   only as the injected clock; coasting is bounded in frames because the
     *   solver consumes one rect per frame and a dropped detection costs frames,
     *   not milliseconds.
     * @return the current target, or null when there is nothing to report - no
     *   target yet, or the coast budget is exhausted and the subject is lost.
     */
    fun update(detection: TrackRect?, timestampMs: Long): TrackedTarget? {
        lastTimestampMs = timestampMs
        val measured = if (detection != null && detection.isValid()) detection else null
        val current = rect

        if (current == null) {
            return if (measured == null) null else startNew(measured)
        }
        if (measured == null) {
            return coast()
        }
        return if (missingFrames > 0) reacquire(current, measured) else associate(current, measured)
    }

    /** Drop all state. The next detection starts a fresh target at age zero. */
    fun reset() {
        rect = null
        lastMeasured = null
        confidence = 0f
        ageFrames = 0
        missingFrames = 0
        lastTimestampMs = null
    }

    /**
     * Same-subject path: smooth toward the measurement, with confidence by band
     * position.
     *
     * Both bands blend with the full [TrackerConfig.alpha]. Only the reported
     * confidence differs - see the class KDoc for why a reduced weight inside
     * the band is a positive-feedback trap rather than a stabiliser.
     */
    private fun associate(current: TrackRect, measured: TrackRect): TrackedTarget? {
        val iou = associationIou(current, measured)
        return when {
            iou >= config.highIou -> {
                rect = blend(current, measured, config.alpha)
                confidence = 1f
                missingFrames = 0
                ageFrames++
                lastMeasured = measured
                snapshot(TrackSource.DETECTED)
            }

            iou >= config.lowIou -> {
                // Ambiguous overlap. Keep the identity - the measurement is still
                // closer to us than lowIou allows a stranger to be - but say so in
                // the confidence, and move at the normal rate. Slowing down here
                // would raise the lag, lower the IoU and pin us in this band.
                rect = blend(current, measured, config.alpha)
                confidence = bandConfidence(iou)
                missingFrames = 0
                ageFrames++
                lastMeasured = measured
                snapshot(TrackSource.PREDICTED)
            }

            else -> startNew(measured)
        }
    }

    /**
     * The IoU a detection is associated on: the better of the current smoothed
     * rect and the last raw measurement.
     *
     * The maximum, not the minimum: the two anchors answer different questions
     * and either one is sufficient evidence of "same subject". The smoothed rect
     * is the right anchor for a subject that has stopped or turned, the raw
     * measurement is the right one for a subject in steady motion - the case the
     * smoothing itself distorts.
     */
    private fun associationIou(current: TrackRect, measured: TrackRect): Float {
        val smoothed = current.iou(measured)
        val raw = lastMeasured?.iou(measured) ?: 0f
        return max(smoothed, raw)
    }

    /**
     * Path taken when a measurement arrives after one or more coasted frames.
     *
     * Re-acquisition is gated on centre distance rather than IoU, because the
     * held rect is stale: after a few frames the subject may have walked out
     * from under it, so a correct re-sighting can score a low IoU even though it
     * is plainly the same person. Inside the radius the track re-anchors hard to
     * the measurement - blending here would drag the stale offset along with it,
     * and a fresh detection is strictly better information than a coasted
     * guess. Outside the radius the subject we were following is gone and this
     * is somebody else, so it starts a new target.
     */
    private fun reacquire(current: TrackRect, measured: TrackRect): TrackedTarget? {
        val near = current.centerDistance(measured) <= config.reacquireRadius ||
            current.iou(measured) >= config.lowIou
        if (!near) {
            return startNew(measured)
        }
        rect = measured
        lastMeasured = measured
        confidence = 1f
        missingFrames = 0
        ageFrames++
        return snapshot(TrackSource.DETECTED)
    }

    /**
     * No usable measurement this frame: hold the last rect for a bounded number
     * of frames, decaying confidence as we go.
     *
     * The rect is held rather than extrapolated. Velocity prediction would look
     * better for one or two frames but invents motion the sensor never saw, and
     * a wrong-but-confident box is worse for the solver than an honest stale one
     * - it can trigger a "move left" that sends the user the wrong way. Past
     * [TrackerConfig.maxCoastFrames] the tracker returns null and forgets the
     * subject, because continuing to report a target it can no longer see is the
     * failure mode this whole class is supposed to avoid.
     */
    private fun coast(): TrackedTarget? {
        missingFrames++
        if (missingFrames > config.maxCoastFrames) {
            reset()
            return null
        }
        ageFrames++
        confidence = max(0f, confidence * config.confidenceDecay)
        return snapshot(TrackSource.COASTED)
    }

    /** First sighting of a subject, or a replacement after one was abandoned. */
    private fun startNew(measured: TrackRect): TrackedTarget? {
        rect = measured
        lastMeasured = measured
        confidence = 1f
        ageFrames = 0
        missingFrames = 0
        return snapshot(TrackSource.DETECTED)
    }

    /** Per-edge exponential moving average; [weight] is the share given to [next]. */
    private fun blend(previous: TrackRect, next: TrackRect, weight: Float): TrackRect {
        val w = weight.coerceIn(0f, 1f)
        return TrackRect(
            left = lerp(previous.left, next.left, w),
            top = lerp(previous.top, next.top, w),
            right = lerp(previous.right, next.right, w),
            bottom = lerp(previous.bottom, next.bottom, w),
        )
    }

    private fun lerp(from: Float, to: Float, weight: Float): Float =
        from + (to - from) * weight

    /**
     * Confidence for an ambiguous association: 1.0 at [TrackerConfig.highIou]
     * falling linearly to 0.5 at [TrackerConfig.lowIou]. Reporting a full 1.0
     * for a box we only half believe would defeat the point of having a band.
     */
    private fun bandConfidence(iou: Float): Float {
        val span = config.highIou - config.lowIou
        if (span <= 0f) return 1f
        val position = ((config.highIou - iou) / span).coerceIn(0f, 1f)
        return 1f - BAND_CONFIDENCE_DROP * position
    }

    private fun snapshot(source: TrackSource): TrackedTarget? {
        val current = rect ?: return null
        return TrackedTarget(
            rect = current,
            confidence = min(1f, confidence),
            ageFrames = ageFrames,
            missingFrames = missingFrames,
            source = source,
        )
    }

    private companion object {
        /**
         * Confidence lost at the low end of the hysteresis band.
         *
         * This is the only thing the band changes. It used to halve the blend
         * weight as well; that constant is gone, and it must not come back - a
         * lower gain inside the band increases lag, which lowers IoU, which keeps
         * the estimate in the band.
         */
        const val BAND_CONFIDENCE_DROP = 0.5f
    }
}
