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
 *   May be degenerate (zero area), non-finite or out of range when the detector
 *   loses the subject; the solver rejects such a frame before it is used for
 *   any measurement. See [NormRect.isValid].
 * @property target the box the subject should occupy. Same coordinate space,
 *   and validated exactly like [subject]: a target the solver cannot measure
 *   against is rejected rather than divided by.
 * @property rollDegrees camera roll from the horizon in degrees; negative and
 *   positive both mean tilted. Must be finite.
 * @property clippedHighlights fraction of the frame (0..1) at or near sensor
 *   saturation. Must be finite.
 * @property clippedShadows fraction of the frame (0..1) crushed to black. Must
 *   be finite.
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
 * needs to see what the solver actually looked at.
 *
 * ## INVARIANT: the verb and the measurements always come from the same frame
 *
 * Every field of one [GuidanceState] is a single coherent snapshot. In
 * particular [deltaCx], [deltaCy] and [scaleRatio] always belong to [verb]:
 * when a new verb is held back for its 250 ms persistence window, the state
 * republishes the snapshot that produced the verb being shown, NOT the numbers
 * of the frame that arrived just now.
 *
 * WHY that matters: a closed-loop controller (or a UI drawing an arrow from
 * [deltaCx] and a caption from [verb]) reads the two together. Publishing the
 * new frame's deltas next to the old verb showed `MOVE_RIGHT` beside a
 * `deltaCx` that had already turned negative for the whole persistence window,
 * so the controller kept correcting in the direction the geometry had just
 * stopped asking for and overshot the target. Two instructions that disagree
 * are worse than one instruction that is 250 ms old.
 *
 * Because the numbers describe the SMOOTHED subject rather than the raw
 * detector output, a caller that reads [deltaCx] and [scaleRatio] sees the same
 * damped numbers the decision used.
 *
 * @property verb the single instruction to show. Always the value that passed
 *   the stability gates, never the raw per-frame decision.
 * @property smoothedSubject the subject box the measurements here were
 *   computed from. For a [GuidanceVerb.SUBJECT_LOST] frame it is a placeholder
 *   rectangle, not a detection: the solver does not know where the subject is.
 * @property deltaCx `target.cx - smoothedSubject.cx`. Positive means the
 *   subject sits LEFT of where it should be. Guaranteed finite.
 * @property deltaCy `target.cy - smoothedSubject.cy`. Positive means the
 *   subject sits ABOVE where it should be. Guaranteed finite.
 * @property scaleRatio `target.height / smoothedSubject.height`. Greater than
 *   1 means the subject is smaller than the target box, i.e. it needs to be
 *   bigger in frame. Set to `1.0` (neutral) for a frame with no usable
 *   measurement, where no honest ratio exists. Guaranteed finite.
 * @property isAligned true exactly when [verb] is [GuidanceVerb.ALIGNED].
 * @property changedThisFrame true when [verb] differs from the verb emitted on
 *   the previous call (and true on the very first call after construction or
 *   [GuidanceSolver.reset]). Lets the UI fire haptics or a sound on a real
 *   change instead of on every frame. A re-stated verb is never a change, so a
 *   held verb reports false on every frame of its window.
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
