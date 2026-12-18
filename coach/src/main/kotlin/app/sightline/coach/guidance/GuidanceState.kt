package app.sightline.coach.guidance

/**
 * Everything the solver knows about a single preview frame.
 *
 * WHY the raw detector and meter values are bundled together instead of being
 * passed as six arguments: they always arrive as one coherent snapshot of the
 * same instant, and pairing them in one value makes it impossible to feed a
 * rectangle from frame N with the exposure reading from frame N+1. It also
 * gives the test suite one obvious seam to construct inputs at.
 *
 * @property subject the detected subject box, normalised and top-left origin.
 *   May be degenerate (zero area) when the detector loses the subject; the
 *   solver handles that case without throwing.
 * @property target the box the subject should occupy. Same coordinate space.
 * @property rollDegrees camera roll from the horizon in degrees; negative and
 *   positive both mean tilted.
 * @property clippedHighlights fraction of the frame (0..1) at or near sensor
 *   saturation.
 * @property clippedShadows fraction of the frame (0..1) crushed to black.
 * @property timestampMs capture time of the frame. Carried for consumers such
 *   as logging; the solver's own persistence timing comes from its injected
 *   clock, because a frame can arrive long after it was captured and its
 *   capture time must not be able to fake a longer persistence window.
 */
data class GuidanceFrame(
    val subject: NormRect,
    val target: NormRect,
    val rollDegrees: Float,
    val clippedHighlights: Float,
    val clippedShadows: Float,
    val timestampMs: Long
)

/**
 * One stabilised instruction plus the numbers it was derived from.
 *
 * WHY the measurements ride along with the verb: the UI draws an arrow, a
 * progress ring and a debug overlay from the same object, and the test suite
 * needs to see what the solver actually looked at. Because the values describe
 * the SMOOTHED subject rather than the raw detector output, a caller that
 * reads [deltaCx] and [scaleRatio] sees the same damped numbers the decision
 * used, so nothing on screen contradicts the instruction.
 *
 * @property verb the single instruction to show. Always the value that passed
 *   the stability gates, never the raw per-frame decision.
 * @property smoothedSubject the subject box after exponential smoothing; the
 *   rectangle every measurement here was computed from.
 * @property deltaCx `target.cx - smoothedSubject.cx`. Positive means the
 *   subject sits LEFT of where it should be.
 * @property deltaCy `target.cy - smoothedSubject.cy`. Positive means the
 *   subject sits ABOVE where it should be.
 * @property scaleRatio `target.height / smoothedSubject.height`. Greater than
 *   1 means the subject is smaller than the target box, i.e. it needs to be
 *   bigger in frame. Set to `1.0` (neutral) for a degenerate subject box, where
 *   no honest ratio exists.
 * @property isAligned true exactly when [verb] is [GuidanceVerb.ALIGNED].
 * @property changedThisFrame true when [verb] differs from the verb emitted on
 *   the previous call (and true on the very first call after construction or
 *   [GuidanceSolver.reset]). Lets the UI fire haptics or a sound on a real
 *   change instead of on every frame.
 */
data class GuidanceState(
    val verb: GuidanceVerb,
    val smoothedSubject: NormRect,
    val deltaCx: Float,
    val deltaCy: Float,
    val scaleRatio: Float,
    val isAligned: Boolean,
    val changedThisFrame: Boolean
)
