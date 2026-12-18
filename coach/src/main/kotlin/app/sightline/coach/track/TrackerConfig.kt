package app.sightline.coach.track

/**
 * Tunables for [TargetTracker], with the defaults used in the Sightline app.
 *
 * Every value here exists because a specific failure mode was observed or
 * anticipated while wiring the tracker to the guidance solver; the KDoc on each
 * field records that reason, because the numbers are otherwise indistinguishable
 * from arbitrary magic and the next person to tune them needs to know which
 * behaviour they are trading away.
 *
 * @param highIou at or above this IoU the detection is unambiguously the same
 *   subject. 0.5 is the conventional detection/association threshold. For two
 *   equal boxes offset by `d`, `iou = (w - d)/(w + d)`, so 0.5 corresponds to
 *   `d = w/3`: it tolerates a third of a box width of motion between frames -
 *   10 % of frame width per frame for a 0.30-wide subject, i.e. 3 frame widths
 *   per second at 30fps, which covers a fast pan without restarting. (An earlier
 *   version of this comment said "half a box"; the arithmetic above is the
 *   correct figure and the tests assert against it.) The threshold is only
 *   meaningful because association scores against the last raw measurement as
 *   well as the smoothed rect - see [TargetTracker].
 * @param lowIou below this IoU the detection is a different subject and the
 *   tracker restarts on it. 0.2 is far enough under [highIou] to give the
 *   hysteresis band real width: two people standing shoulder to shoulder
 *   produce per-frame IoUs that swing inside 0.2..0.5 as they move, and a
 *   single threshold in that region makes the tracker flicker between them.
 * @param alpha EMA weight on the new measurement, in (0, 1]. 0.45 keeps the
 *   effective time constant near two frames: enough smoothing to halve the
 *   amplitude of detector jitter (steady-state gain is alpha / (2 - alpha) ~
 *   0.29 for alternating noise) while keeping the positional lag small. On a
 *   subject moving at a constant `v` per frame the lag is `v(1 - alpha)/alpha`,
 *   which at 0.45 is 1.22 v - about 2.4 % of frame width at a 2 %/frame pan,
 *   under half the half-width of a typical subject box. The lag is why
 *   association also scores against the raw measurement; it is not small enough
 *   to ignore on its own.
 * @param maxCoastFrames how many consecutive frames the last rect may be held
 *   before the tracker admits loss. 5 frames is ~165ms at 30fps: long enough to
 *   cover the one-to-three frame dropouts a detector produces during motion
 *   blur or a brief occlusion, short enough that a genuinely gone subject stops
 *   driving on-screen instructions within a sixth of a second.
 * @param confidenceDecay multiplier applied to confidence on each coasted
 *   frame, in (0, 1]. 0.7 takes confidence from 1.0 to ~0.17 across the five
 *   coasted frames, so the reported confidence and the hard cutoff agree
 *   instead of one contradicting the other; the solver can gate on confidence
 *   alone and get the same answer as the frame budget.
 * @param reacquireRadius largest centre-to-centre distance, in normalised
 *   units, at which a detection after a coast is accepted as the same subject.
 *   0.15 is roughly one and a half subject widths for a typical framed person:
 *   generous enough to catch a subject that kept walking while the detector
 *   blinked, tight enough that a different person elsewhere in frame (usually
 *   well over 0.3 away) cannot be mistaken for the one we lost.
 */
data class TrackerConfig(
    val highIou: Float = 0.5f,
    val lowIou: Float = 0.2f,
    val alpha: Float = 0.45f,
    val maxCoastFrames: Int = 5,
    val confidenceDecay: Float = 0.7f,
    val reacquireRadius: Float = 0.15f,
) {
    init {
        require(highIou > lowIou) {
            "highIou ($highIou) must exceed lowIou ($lowIou) or the hysteresis band is empty"
        }
        require(lowIou >= 0f && highIou <= 1f) {
            "IoU thresholds must lie in 0..1, got lowIou=$lowIou highIou=$highIou"
        }
        require(alpha > 0f && alpha <= 1f) {
            "alpha must be in (0, 1]; alpha=0 would freeze the rect, got $alpha"
        }
        require(maxCoastFrames >= 0) {
            "maxCoastFrames must not be negative, got $maxCoastFrames"
        }
        require(confidenceDecay > 0f && confidenceDecay <= 1f) {
            "confidenceDecay must be in (0, 1]; a decay above 1 would grow confidence while lost, got $confidenceDecay"
        }
        require(reacquireRadius >= 0f) {
            "reacquireRadius must not be negative, got $reacquireRadius"
        }
    }
}
