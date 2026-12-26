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
 * @property target the recommended frame: the crop of the live view the scorer
 *   judged aesthetic, in the coordinates of the frame the scan was taken on.
 *   It is NOT a box the subject has to fill or fit inside - the frame is a
 *   region of the scene, it rides the scene as the subject moves, and the user's
 *   job is to walk it to the viewfinder's centre. Same coordinate space as
 *   [subject], and validated exactly like it: a target the solver cannot measure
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
 * detector output, a caller that reads [deltaCx] sees the same damped numbers
 * the decision used.
 *
 * ## INVARIANT: [liveFrame] and [deltaCx] come from two DIFFERENT filters
 *
 * The two are not the same measurement and must not be expected to agree
 * instant by instant.
 *
 * - [liveFrame] is where the box is DRAWN. It is built from the position filter - a dead
 *   band that holds the box completely still while the detector wobbles, and a latch that
 *   follows the measurement exactly once the subject has really moved - so it follows a
 *   deliberate hand movement within one frame and does not move at all while the phone is
 *   still. See the "Position filter" section of [GuidanceSolver].
 * - [deltaCx], [deltaCy] and [verb] are what the solver DECIDES. They are built
 *   from the slower exponential average described above, because a decision has
 *   to be stable: a fast signal would let a percent of detector noise cross the
 *   dead band and flip the instruction.
 *
 * WHY they are deliberately different, and not one number published twice: a
 * box that trails the hand is the 0.9.7 complaint ("the yellow frame is being
 * moved very slowly"), and an instruction that follows jitter is the reason the
 * previous attempt at removing the smoothing was reverted. No single alpha can
 * be both fast enough to draw and slow enough to decide, so for the ~200 ms the
 * instruction filter needs to catch up the box may already be drawn centred
 * while the verb still asks for a small pan. That is the intended trade: the
 * box reports the scene, the verb reports the decision, and a decision that
 * arrives a fifth of a second late is still actionable.
 *
 * @property verb the single instruction to show. Always the value that passed
 *   the stability gates, never the raw per-frame decision.
 * @property smoothedSubject the subject box the measurements here were
 *   computed from. For a [GuidanceVerb.SUBJECT_LOST] frame it is a placeholder
 *   rectangle, not a detection: the solver does not know where the subject is.
 * @property deltaCx `0.5 - frameCx`, where
 *   `frameCx = target.cx + (smoothedSubject.cx - anchor.cx)` and `anchor` is the
 *   subject on the first frame after the last reset. In words: how far the
 *   recommended frame still has to travel, in the viewfinder, to reach the
 *   centre. Positive means the frame sits LEFT of centre and the scene must
 *   travel right. Guaranteed finite. Measured on the INSTRUCTION filter, so on a
 *   fast move it is a few frames behind [liveFrame]; see the invariant above.
 * @property deltaCy `0.5 - frameCy`, the same measurement on the vertical axis.
 *   Positive means the frame sits ABOVE the centre and the scene must travel
 *   down. Guaranteed finite.
 * @property scaleRatio the zoom that REALISES the frame as the saved photograph:
 *   `1 / max(target.width, target.height)`, i.e. the smallest magnification that
 *   keeps the whole recommended frame inside the picture, with the margin on the
 *   shorter axis cropped away afterwards. A lens ratio `r` shows `1 / r` of the
 *   viewfinder, which is why the two are inverses. It is a property of the FRAME,
 *   not of the subject: it does not say the subject is the wrong size, and no
 *   verb is ever derived from it - the controller issues it once, on the edge
 *   into `ARMED`, because only the controller knows the lens range to clamp it
 *   into. Never below `1.0`; set to the neutral `1.0` when no lens is available
 *   to realise the frame or no honest measurement exists. Guaranteed finite.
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
    val changedThisFrame: Boolean,
    /**
     * The recommended frame as it sits on the scene RIGHT NOW, in frame coordinates.
     *
     * WHY this exists: the frame rides the scene. As the user pans, the subject moves in the
     * buffer and the frame moves with it, so the box on screen must move too. Publishing only
     * the crop that was chosen at scan time left the UI drawing a rectangle pinned to the
     * buffer while the picture slid underneath it - which reads as "the box does not pan".
     *
     * This is the field an overlay draws, and it is the FAST one: it comes from the solver's
     * position filter, so it is where the subject is rather than where the decision filter has
     * caught up to. It is ALSO the stable one: while the phone is still it does not move at
     * all, because the filter holds the drawn position until the detector's measurement has
     * left a dead band wider than its own jitter. Do not substitute [deltaCx] for it when
     * drawing - see the invariant above for why the two disagree on purpose.
     */
    val liveFrame: NormRect? = null,
)
