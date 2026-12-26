package app.sightline.coach.guidance

import kotlin.math.abs
import kotlin.math.max
import java.util.Locale

/**
 * Turns a stream of [GuidanceFrame]s into ONE stabilised [GuidanceVerb].
 *
 * This is the product wedge: the user points the camera, the app draws the frame it
 * judges worth taking, and then says one decisive thing until that frame is where it
 * needs to be. Four properties matter more than raw accuracy, and each one is bought
 * with an explicit rule:
 *
 * 1. **Only measured, never guessed.** A frame is validated BEFORE anything is
 *    smoothed or computed. A subject box the detector no longer really has, a target
 *    box the solver cannot measure against, or any non-finite scalar makes the whole
 *    frame unusable: no measurement is taken from it, all history is dropped, and
 *    [GuidanceVerb.SUBJECT_LOST] is emitted so the UI can ask the user to re-aim.
 *    Nothing that is not a number is ever published.
 * 2. **Decisive, never jittery.** The subject box is smoothed with an exponential
 *    moving average (alpha 0.35) before any decision is taken, and a new correction
 *    verb has to hold for 250 ms before it is shown. A single noisy detector frame
 *    therefore cannot flip the instruction. That average feeds the DECISION only - the
 *    box the UI draws is filtered separately and much faster, see "Two filters" below.
 *    The window is applied to the correction
 *    verbs; [GuidanceVerb.ALIGNED] has its own frame-count hysteresis instead, and the
 *    paths that bypass the window entirely (first frame of a session, entering and
 *    leaving the aligned latch, a lost subject) are listed under "Persistence
 *    exceptions" below.
 * 3. **Consistent.** The verb and the deltas published with it always come from the
 *    same frame, even while a verb is held for its window. See the invariant on
 *    [GuidanceState].
 * 4. **Deterministic.** All time comes from the injected [clock]; this class never
 *    reads the wall clock itself, so tests drive it with a fake clock. Readings are
 *    forced monotonic (see [monotonicNowMs]) because the persistence gate is a
 *    difference of two timestamps and a clock that stands still or steps backwards
 *    would otherwise stall it.
 *
 * The solver is stateful and not thread safe. Create one per capture session and call
 * [reset] when the session ends or the target changes.
 *
 * ## The frame is a region of the SCENE, and the user walks it to the centre
 *
 * The interaction this solver serves is the one the iOS app ships: the app analyses the
 * live feed and marks the region it judges aesthetic — the frame — and draws it where
 * that region currently sits in the viewfinder. The region is a piece of the SCENE, so
 * as the user moves the phone the frame moves with it. The user's one job is to walk
 * the phone until the frame's centre is the viewfinder's centre. Then the app zooms
 * into the frame so that the saved photograph IS that frame, and takes exactly one
 * picture.
 *
 * That is why the frame's size is never a constant here: the scorer picks the region,
 * and whatever size that region is, is what gets drawn and later realised. A large
 * region on one scene and a small one on another are both correct answers, and this
 * solver is deliberately blind to which it has been handed.
 *
 * ## Where the frame is, given only a subject and a target
 *
 * The solver is handed the target (the frame, as the scorer chose it, in the
 * coordinates of the frame the scan was taken on) and the subject as it is measured
 * now. The frame is attached to the scene, and the subject is the one piece of the
 * scene that is tracked, so the frame's displacement is the subject's displacement:
 *
 * ```
 * frameCentre = targetCentre + (positionFilterCentre - anchorCentre)   // DRAWN
 * deltaCx     = 0.5 - (target.cx + (blended.cx - anchor.cx))           // JUDGED
 * ```
 *
 * where `anchorCentre` is the subject's centre on the FIRST frame after [reset], i.e.
 * the scene the frame was chosen from. The anchor is learned rather than passed because
 * [GuidanceFrame] carries no scan-time box and this module owns no camera state; the
 * controller calls [reset] inside `scan()`, so "the first frame after a reset" is
 * exactly "the scene the target was chosen on", one frame later.
 *
 * WHY the frame rides the scene at all, rather than the solver comparing the subject
 * with a box fixed to the viewfinder: a box fixed to the viewfinder is a crop the user
 * is asked to fill, which is the interaction this replaces. It also made alignment
 * impossible on the recorded device session — the subject was 1.38x wider than the box
 * it was told to fit into, and no phone movement can shrink a subject into a box
 * smaller than itself, so `ARMED` was never reached in 92 seconds.
 *
 * ## Two filters, because the frame is DRAWN and JUDGED for different reasons
 *
 * The same subject centre feeds two questions that pull in opposite directions, so the
 * solver runs two filters on it and keeps them apart on purpose.
 *
 * 1. **Position** — "where do I put the yellow box on screen?" This is a *display*
 *    question and the only thing that matters is that the box is where the hand is.
 *    It is answered by [advanceFramePosition]: a dead band of
 *    [POSITION_DEADBAND] that HOLDS the drawn position while the measurement stays
 *    inside it, plus a follow latch that tracks the measurement exactly once the
 *    subject has genuinely moved [POSITION_SUSTAINED_MOTION] across
 *    [POSITION_MOTION_BASELINE_FRAMES]. It is not a one-pole filter any more: see the
 *    "Position filter" section below for why an alpha, of any value, could not do this.
 * 2. **Instruction** — "which single verb do I say?" This is a *decision* question and
 *    the thing that matters is that the answer does not flip. It is answered by the
 *    plain exponential average in [EMA_ALPHA] on the same measurements, and it feeds
 *    the dead band, the hysteresis, the reversal window and the [GuidanceVerb.ALIGNED]
 *    latch exactly as before.
 *
 * WHY they must not be one filter. A fast position filter is what the product needs (the
 * 0.9.7 trace shows the box still creeping six seconds after the hand stopped, because
 * one alpha of 0.35 needs about seven frames to cover most of a step), but routing the
 * verb decision through that same fast signal makes the decision a function of one
 * frame: the dead band would be crossed by a percent of box jitter, the four dead-band
 * tests fail, and the user hears an instruction stream that contradicts itself. A slow
 * instruction filter is what the decision needs, but routing the DRAWN box through it is
 * precisely the lag the owner reported as "the yellow frame is being moved very slowly".
 * Neither alpha can serve both, so the two signals are separated here rather than
 * compromised into one.
 *
 * The cost is honest and visible: for the ~200 ms the instruction filter is still
 * catching up, the box can be drawn already centred while the verb still says "pan a
 * little". That is the correct trade — the box is a measurement of the scene, the verb is
 * a decision about it, and a decision that arrives a fifth of a second late is still a
 * decision the user can act on, whereas a box that trails the hand is a box that lies
 * about where the frame is.
 *
 * ## Position filter: a dead band that holds, and a latch that follows
 *
 * 0.9.8 answered "where do I draw the box" with a one-pole filter whose alpha ramped from
 * 0.08 to 1.0 with the measured speed. On the vivo I2217 that produced the flicker the
 * owner reported: 93 `coach.target.drawn` lines in 79 seconds while the phone was held
 * still, the target moving 1-7% of the frame each time. The cause is a wrong assumption,
 * not a wrong alpha. That filter's speed threshold was pinned to a jitter of +/-1% of the
 * frame; the trace says the real detector wanders about +/-3.3% (a 6.5% difference between
 * two raw samples 7 frames apart), so the speed estimate crossed
 * `POSITION_MOVING_SPEED` on a phone that was not moving and the box followed the noise at
 * alpha 1.0 - the full 1-7% jump, three times a second.
 *
 * No alpha fixes that. A one-pole filter's output moves by `alpha` of every measurement, so
 * a still box needs an alpha small enough to average the jitter away (measured: an alpha of
 * 0.08 alone still moves the box by 0.85% under a 3% wander, about 9 px on a 1080-wide
 * preview) while a pan of 1% of the frame per frame needs an alpha of nearly 1 or the box
 * trails by a tenth of the frame - and the
 * two cases look identical in a single pair of frames.
 *
 * What separates them is not size but CONSISTENCY over time. Jitter is zero-mean, so the
 * difference between its newest and oldest sample never exceeds twice its amplitude however
 * long you watch it; a pan accumulates linearly with the window. So the filter here is a
 * state machine with two states and one threshold each:
 *
 * - **HOLD** (the still state). The drawn position does not move at all until the
 *   measurement is more than [POSITION_DEADBAND] (4% of the frame) away from it. Inside
 *   that band the output is bit-for-bit constant, so a still phone draws a still box: the
 *   measured movement over 60 frames of +/-3% jitter is exactly 0.0%.
 * - **FOLLOW** (the panning state). The drawn position IS the measurement, so a deliberate
 *   move has no lag at all - a 5% or 10% step is drawn on the very frame it arrives, and a
 *   pan at 1-2% of the frame per frame trails by 0.0%. The latch stays open while the
 *   subject keeps covering ground: [POSITION_SUSTAINED_MOTION] (7%) across
 *   [POSITION_MOTION_BASELINE_FRAMES] (8) frames, which noise cannot reach and a pan
 *   clears.
 *
 * The deliberate cost, stated plainly: motion that never covers 4% of the frame is treated
 * as noise, so a drift slower than about 0.5% per frame is followed in 4% steps rather than
 * smoothly; and when a pan stops, the latch takes a few frames (measured: 4-5 at 30 fps) to
 * close while the last pan samples leave the baseline. Both are the right side of the
 * trade: a box that is sometimes a few percent late is the 0.9.7 complaint, a box that
 * shivers on a still phone is the 0.9.8 one, and the second is the one that made the app
 * look broken.
 *
 * ## Priority order (first match wins)
 *
 * 1. `clippedHighlights > 0.05` -> [GuidanceVerb.REDUCE_EXPOSURE]
 * 2. `clippedShadows > 0.20` -> [GuidanceVerb.INCREASE_EXPOSURE]
 * 3. `abs(rollDegrees) > 1.5` -> [GuidanceVerb.LEVEL_HORIZON]
 * 4. the committed framing direction, see "Enter and leave thresholds" below
 * 5. [GuidanceVerb.HOLD_STILL], promoted to [GuidanceVerb.ALIGNED] after five
 *    consecutive steady frames, and dropped after three bad ones.
 *
 * Rule 0, before all of the above: an unusable frame is [GuidanceVerb.SUBJECT_LOST].
 *
 * ## Enter and leave thresholds, and why a single one chattered
 *
 * A single dead band makes the instruction a step function of the measurement, so a
 * frame that hovers on the boundary - a still subject, a hand that trembles, a detector
 * box that moves by a percent between runs - crosses it repeatedly, and every crossing is
 * a new instruction. The recorded 0.9.6 session is exactly that: "hold still", "pan left
 * a little", "hold still", "pan right a little", at roughly one change a second, while
 * the user was doing nothing the app had not asked for. The user's verdict was "the
 * yellow box is not panning correctly", which is the honest reading of an instruction
 * stream that contradicts itself faster than a hand can follow it.
 *
 * So a framing direction is not a function of one frame. It is COMMITTED, and entering
 * and leaving it use different thresholds:
 *
 * | transition | threshold | why |
 * |---|---|---|
 * | hold still -> pan | `abs(delta) > 0.07` ([POSITION_TOLERANCE]) | unchanged: it is also the ALIGNED tolerance, so "hold still" is only ever said about a frame that can actually lock. Widening it would open a corridor where the app says "hold still" and the ring never closes - a dead end the user cannot leave by following the advice. |
 * | pan -> hold still | `abs(delta) <= 0.05` ([POSITION_RELEASE_TOLERANCE]) | a pan is released 0.02 INSIDE the band it was entered from, so it survives the whole wobble that straddles 0.07. The gap between the two thresholds is the hysteresis band: whichever instruction the app is in there, it stays in. |
 * | pan -> opposite pan | a swing of `0.12` ([OPPOSITE_SWING_TOLERANCE]) | the frame has to come back inside 0.05, cross the centre, and get 0.07 out the far side, so 0.12 is the DISTANCE it costs; the LEVEL it has to reach is the ordinary 0.07 past the centre. Being merely inside the band on the other side is not enough - that is the same wobble seen from the other side. |
 *
 * The two thresholds differ because the two mistakes are not equally costly. Releasing a
 * pan too early costs one extra nudge from a user who is already moving, so the release
 * is generous (0.05). Entering a pan too late would leave a frame off centre with
 * nothing to do about it, so entering stays at the full tolerance (0.07). The band
 * between them is where a still hand lives, and it is 1.7x the old dead band.
 *
 * ## Bounding the rate of change
 *
 * Hysteresis alone still lets a genuine reversal be re-announced as fast as a hand can
 * produce one, and a user cannot act on a new instruction every 800 ms. So a pan that
 * would REVERSE the last announced pan waits until [MIN_FRAMES_BETWEEN_REVERSALS]
 * frames have passed since the previous reversal, and while it waits the instruction on
 * screen is re-stated unchanged - which in practice means "hold still" stays up, because
 * the release rule has already put it there. The FIRST reversal of a session is never
 * delayed: it is a new measurement, not a repetition of one. The limit is a frame count
 * and not a duration because the preview rate is what produces the churn, and a frame
 * count is what a unit test can drive deterministically; 24 frames is the 30 fps preview
 * this was measured on.
 *
 * Only reversals are rate limited. Progress through the corridor (pan -> hold still ->
 * pan) is already bounded by the 0.12-wide hysteresis band and the 250 ms persistence
 * window, and delaying it further would slow the walk to ALIGNED for no gain. Exposure
 * and roll corrections are not rate limited at all: a blown or tilted shot is news the
 * user needs now, not an instruction to settle into.
 *
 * ## What ALIGNED means: THE FRAME'S CENTRE IS THE VIEWFINDER'S CENTRE
 *
 * Precisely, on the INSTRUCTION filter's smoothed subject and the learned anchor — the
 * latch is a decision, so it is taken on the filtered decision signal and never on the
 * faster position signal that draws the box:
 *
 * ```
 * frameCx = target.cx + (subject.cx - anchor.cx)
 * frameCy = target.cy + (subject.cy - anchor.cy)
 * ALIGNED  <=>  |frameCx - 0.5| <= 0.07  AND  |frameCy - 0.5| <= 0.07
 * ```
 *
 * Nothing else. In particular:
 *
 * - **The subject does not have to fill the frame.** Size is not part of the test and
 *   must never produce a zoom verb. The frame was chosen because the region is
 *   aesthetic as it stands; asking the user to change how much of it the subject covers
 *   would destroy the composition the app just proposed, and on a frame that is smaller
 *   than its subject it is geometrically impossible.
 * - **The subject does not have to be inside the frame in the sense of being contained
 *   by it.** Containment is the scorer's job when it chooses the frame
 *   (`FrameScorer.reachable`); once chosen, the frame is the thing that moves.
 * - **Being off-centre is not ALIGNED**, however well composed the frame is. A frame
 *   sitting a fifth of a preview to the left is still a frame the user has to walk in,
 *   because the zoom that realises it happens around the viewfinder's centre.
 *
 * The tolerance is the same 7% dead band the solver has always used for "close enough
 * to the position it should be in", and it is a measurement-noise allowance, not a
 * composition rule: the anchor is one frame of detector output, so the frame's inferred
 * position carries a frame's worth of box jitter.
 *
 * ## Why the deltas point the way they do
 *
 * `deltaCx = 0.5 - frameCx`. A frame to the LEFT of the viewfinder centre gives a
 * POSITIVE `deltaCx`, and the frame — and with it the scene — must travel RIGHT to be
 * centred, so the emitted verb names rightward SCENE travel: [GuidanceVerb.MOVE_RIGHT].
 * Vertically the same rule applies: a frame ABOVE the centre gives a positive `deltaCy`
 * and emits [GuidanceVerb.MOVE_DOWN], because the scene has to move down in the
 * viewfinder.
 *
 * The physical action behind [GuidanceVerb.MOVE_RIGHT] is therefore "pan the phone
 * LEFT", and behind [GuidanceVerb.MOVE_DOWN] it is "tilt the phone UP". The solver does
 * not emit phone motion, because one vocabulary on both axes means a renderer never has
 * to remember an inversion; the translation belongs to the UI layer (see the warning on
 * [GuidanceVerb]). A UI that draws the verb as phone motion drives the error up
 * monotonically, which is why the distinction is written down twice, here and on the
 * enum.
 *
 * ## Persistence exceptions (where the 250 ms window does not apply)
 *
 * The window protects an instruction that is already on screen. There is nothing to
 * protect in these four cases, so the solver speaks immediately: the first verb of a
 * session, entering [GuidanceVerb.ALIGNED], leaving it (the latch is already held by its
 * own frame counts), and a lost subject (there is no measurement worth delaying, and
 * history is dropped anyway).
 *
 * @param zoomAvailable whether the current capture session can change focal length.
 *   Used only to decide whether [realisingZoomRatio] is published as a real number:
 *   with no lens to realise the frame, the honest published ratio is the neutral 1.0,
 *   and the UI must not promise a zoom that cannot happen. The solver itself never
 *   emits a zoom verb — the zoom is the controller's, fired once on alignment, because
 *   only the controller knows the lens range it has to clamp the ratio into.
 * @param clock time source in milliseconds, injected for deterministic tests.
 * @param maxSafeZoom the sensor's derived ceiling for the capture size in use
 *   (`CameraCapabilities.safeZoomFor`, or [CoachConfig][app.sightline.coach.CoachConfig]
 *   `maxSafeZoom`), or [Float.POSITIVE_INFINITY] when none has been derived. The
 *   solver uses it to cap the ratio it PUBLISHES, so the number shown to the user is
 *   one the sensor can actually deliver: a frame a third of the preview wide wants
 *   3.0x, and on a mid-range sensor whose ceiling is 2.08x the honest published number
 *   is 2.08x, not 3.0x. Publishing 3.0x and letting the controller clamp it would put
 *   the caption and the saved photo on different numbers, which is the disagreement
 *   this ceiling exists to end. A non-finite or sub-1.0 value means "no ceiling known".
 */
class GuidanceSolver(
    private val zoomAvailable: Boolean,
    private val clock: () -> Long = { System.currentTimeMillis() },
    maxSafeZoom: Float = NO_CEILING,
    /**
     * Where the solver writes its trace lines, or null when nobody is listening.
     *
     * WHY a sink and not a call into the trace module: this module is pure guidance logic and
     * depends on nothing but the standard library, which is what lets it be proven on a plain
     * JVM. The app wires the sink to `Trace.info(Trace.AREA_COACH, event, detail)` at the point
     * the solver is built, so a report can carry the detector's own box
     * ([SUBJECT_TRACE_EVENT]) beside the box the overlay drew.
     */
    private val onTrace: ((event: String, detail: String) -> Unit)? = null,
) {

    /**
     * [maxSafeZoom], sanitised once: at least 1.0, or [NO_CEILING] when unknown.
     *
     * WHY sanitised in the constructor rather than at each use: [realisingCropRatio] is
     * called once per frame, and a NaN ceiling would otherwise have to be re-checked in
     * every arithmetic path that touches it.
     */
    private val safeCeiling: Float =
        if (maxSafeZoom.isFinite() && maxSafeZoom >= 1f) maxSafeZoom else NO_CEILING

    /** Smoothed subject box, or null before the first frame / after [reset]. */
    private var smoothed: NormRect? = null

    /**
     * Centre the POSITION filter currently reports for the subject: what the yellow frame
     * is drawn from.
     *
     * Deliberately not [smoothed]: see the class KDoc section "Two filters". [smoothed] is
     * the DECISION signal and this is the DISPLAY signal, and they are advanced by
     * different rules from the same measurement.
     */
    private var positionCx: Float = 0f

    /** Vertical twin of [positionCx]. */
    private var positionCy: Float = 0f

    /** False before the first frame and after every history drop; then the next measurement seeds it. */
    private var hasPosition: Boolean = false

    /**
     * True while the position filter is FOLLOWING the measurement, false while it is HOLDING.
     *
     * WHY this latch exists at all: the dead band alone answers "has the subject moved far
     * enough to be worth redrawing", which is the right question for a STEP and the wrong one
     * for a PAN. A pan at 1% of the frame per frame would cross the band, snap the box, fall
     * back inside it and snap again - the box would trail the hand by the whole band and
     * stutter. Once the band has been crossed the solver therefore stays in FOLLOW, tracking
     * the measurement with no lag, until the subject stops covering ground. See
     * [POSITION_SUSTAINED_MOTION].
     */
    private var positionFollowing: Boolean = false

    /**
     * Raw subject centres of the last [POSITION_MOTION_BASELINE_FRAMES] frames, oldest
     * overwritten in a ring.
     *
     * WHY a ring of raw measurements rather than the previous filtered value: the question the
     * baseline answers is "is the subject still covering ground, or is this the detector
     * wobbling", and that has to be asked of where the subject WAS, not of where the filter
     * thinks it is - a filter that is already holding would report its own hold as stillness
     * and never let go. Fixed-size [FloatArray]s and not a queue of boxes, because this runs
     * on every preview frame and must not allocate.
     */
    private val baselineCx: FloatArray = FloatArray(POSITION_MOTION_BASELINE_FRAMES)

    /** Vertical twin of [baselineCx]. */
    private val baselineCy: FloatArray = FloatArray(POSITION_MOTION_BASELINE_FRAMES)

    /** Next slot of the [baselineCx] ring to write, i.e. the oldest sample once the ring is full. */
    private var baselineWrite: Int = 0

    /** Samples currently held in the ring, saturating at [POSITION_MOTION_BASELINE_FRAMES]. */
    private var baselineCount: Int = 0

    /**
     * Clock reading of the last subject-box trace line, or null before the first one.
     *
     * WHY the solver rate-limits its own trace line: it is called once per preview frame, and
     * the point of the line is to let the NEXT report measure the detector's jitter, which
     * needs the box at a readable cadence rather than at 30 lines a second. See
     * [SUBJECT_TRACE_INTERVAL_MS].
     */
    private var lastSubjectTraceMs: Long? = null

    /**
     * The subject box on the first frame after [reset]: the scene the target was chosen
     * from.
     *
     * WHY it is learned here rather than supplied: see the class KDoc. It is cleared by
     * [reset] (a new target means a new anchor) and deliberately KEPT by
     * [forgetSubject], because a subject that was lost and found again is still in the
     * same scene, and re-anchoring on it would silently move the frame the user is
     * walking toward.
     */
    private var anchor: NormRect? = null

    /**
     * The last state actually emitted, or null before the first frame.
     *
     * WHY the whole state and not just the verb: a held verb has to republish the
     * measurements of the frame it came from (see the invariant on [GuidanceState]), so
     * the snapshot is kept whole.
     */
    private var lastState: GuidanceState? = null

    /** Candidate verb waiting out its persistence window, if any. */
    private var pendingVerb: GuidanceVerb? = null

    /** Clock time at which [pendingVerb] was first seen. */
    private var pendingSinceMs: Long = 0L

    /** Consecutive frames whose geometry is inside every tolerance. */
    private var alignedStreak: Int = 0

    /** Consecutive frames whose geometry is outside tolerance. */
    private var badStreak: Int = 0

    /** True while the solver is latched into the aligned state. */
    private var aligned: Boolean = false

    /**
     * One axis' framing commitment: no pan, or a pan in one direction.
     *
     * WHY an enum and not the [GuidanceVerb] itself: the two axes speak the same
     * vocabulary (subject travel), so storing a verb per axis would let a horizontal
     * field hold a vertical verb and the compiler would never say so. NONE is a real
     * state, not the absence of one - it is "this axis is inside its dead band", which is
     * what the release rule puts an axis into and what the entry rule reads it out of.
     */
    private enum class AxisHold {
        NONE,
        POSITIVE,
        NEGATIVE,
    }

    /**
     * What the solver is COMMITTED to on the horizontal axis: no pan, or a pan one way.
     *
     * WHY per axis and separate from [lastState]: [lastState] is what is on SCREEN, and
     * the 250 ms persistence window can hold it one instruction behind the measurement.
     * A commitment is what the measurements say, updated on every frame, and it is what
     * the hysteresis rules are applied to. It is kept per axis because a frame is
     * corrected one axis at a time: releasing a horizontal pan must not also release a
     * vertical one that is still a third of a preview out.
     */
    private var horizontalHold: AxisHold = AxisHold.NONE

    /** What the solver is COMMITTED to on the vertical axis. See [horizontalHold]. */
    private var verticalHold: AxisHold = AxisHold.NONE

    /**
     * The last pan actually announced, or null before the first one and after [reset],
     * [forgetSubject] or a lost subject.
     *
     * WHY the last PAN and not the last verb: a reversal usually has a "hold still" in
     * between, so the verb on screen at the moment of the reversal is not the direction
     * being reversed. The pan is.
     */
    private var lastEmittedPan: GuidanceVerb? = null

    /**
     * Frames since a reversal was last announced, saturating at
     * [MIN_FRAMES_BETWEEN_REVERSALS].
     */
    private var framesSinceReversal: Int = MIN_FRAMES_BETWEEN_REVERSALS

    /**
     * True once [GuidanceVerb.HOLD_STILL] has been shown since the last correction.
     *
     * WHY: entering [GuidanceVerb.ALIGNED] straight from a correction skipped the
     * "steady" state completely, so the user saw an arrow telling them to move until
     * the instant the badge claimed the frame was already perfect, with no frame in
     * between saying "that is it, hold there". The latch now requires that the solver
     * has said HOLD_STILL at least once on the way in, which costs one preview tick and
     * removes the unexplained jump.
     */
    private var holdStillShown: Boolean = false

    /**
     * Last timestamp returned by [monotonicNowMs], or null before the first frame /
     * after [reset].
     */
    private var lastNowMs: Long? = null

    /**
     * The current smoothed subject box, or null before the first frame.
     *
     * Exposed for diagnostics and overlays: this is the LIVE rectangle the decisions
     * are made from, not the raw detector output. It is deliberately not the same thing
     * as [GuidanceState.smoothedSubject], which describes the frame the emitted verb
     * came from and can therefore be older.
     */
    val smoothedSubject: NormRect?
        get() = smoothed

    /**
     * Where the frame the user is walking sits in the viewfinder right now, as the
     * centre of the rectangle the overlay should draw, or null before the first frame.
     *
     * This is the target translated by the scene's own movement since it was chosen, using
     * the POSITION filter - the same signal [GuidanceState.liveFrame] is built from, and not
     * the slower instruction filter that [GuidanceState.deltaCx] comes from. It therefore
     * moves with the hand within a frame, which is what an overlay has to do.
     *
     * Exposed so the presenter can draw the frame where it actually is, instead of
     * re-deriving an anchor it does not have.
     */
    var frameCentre: Pair<Float, Float>? = null

    /** The recommended frame translated onto the current scene. See [GuidanceState.liveFrame]. */
    private var liveFrame: NormRect? = null
        private set

    /**
     * Feeds one frame and returns the stabilised instruction for it.
     *
     * Safe to call for every preview frame; a degenerate, non-finite or out-of-range
     * subject box does not throw and does not corrupt the history.
     */
    fun next(frame: GuidanceFrame): GuidanceState {
        val nowMs = monotonicNowMs()

        // VALIDATION COMES BEFORE SMOOTHING. This ordering is the whole fix for the
        // lost-subject blocker: an exponential average of a previous good box and a
        // zero-area box is itself a perfectly valid rectangle, so validating the
        // average could never see that the subject was gone. The raw box is the only
        // place the loss is visible.
        if (!frame.isUsable()) {
            return dropHistoryAndReportLost(frame.subject)
        }

        // The detector's OWN box, on the trace, at most once per
        // [SUBJECT_TRACE_INTERVAL_MS]. WHY here and not in the UI: the 0.9.8 report could not
        // answer "how much does the detector wobble" from the trace at all, because the only
        // box it recorded was the DRAWN frame - a number that has already been through the
        // position filter - so the jitter had to be guessed from how far the box moved after
        // filtering. The raw measurement is the thing the next report needs to measure, and
        // this is the only place that sees it.
        traceSubjectBox(frame.subject, nowMs)

        // The first frame seeds the average outright; there is nothing to average
        // against yet. Both operands are valid here, and an EMA with alpha in (0, 1] of
        // two valid boxes is valid, so no second guard is needed downstream.
        val previous = smoothed
        val blended = if (previous == null) {
            frame.subject
        } else {
            previous.lerpTowards(frame.subject, EMA_ALPHA)
        }
        smoothed = blended

        // The scene the target was chosen on: the first subject after a reset. Seeding
        // it here rather than in reset() means it is always a MEASURED box.
        val scene = anchor ?: blended.also { anchor = it }

        // ---- FILTER 1, the DRAWN position of the yellow frame ----------------------
        //
        // Driven by the RAW measurement: a dead band that holds the box still while the
        // detector wobbles, and a latch that follows exactly once the subject has really
        // moved. The thresholds and the measurement they come from are documented on
        // [POSITION_DEADBAND], [POSITION_SUSTAINED_MOTION] and
        // [POSITION_MOTION_BASELINE_FRAMES].
        advanceFramePosition(frame.subject)

        // The frame rides the scene, so its displacement is the subject's displacement.
        val shiftX = positionCx - scene.cx
        val shiftY = positionCy - scene.cy
        val frameCx = frame.target.cx + shiftX
        val frameCy = frame.target.cy + shiftY
        frameCentre = frameCx to frameCy

        // The same displacement applied to the rect, so the UI can draw where the frame is now
        // rather than where it was chosen.
        liveFrame = NormRect(
            left = frame.target.left + shiftX,
            top = frame.target.top + shiftY,
            right = frame.target.right + shiftX,
            bottom = frame.target.bottom + shiftY,
        )

        // ---- FILTER 2, the JUDGED position the instruction is computed from ---------
        //
        // Deliberately the slow EMA on the same measurement, and deliberately NOT the drawn
        // position above. Everything from here on - the dead band, the hysteresis, the reversal
        // window, the ALIGNED latch - is a decision, and a decision taken on the fast signal
        // would be a decision taken on one frame of detector noise. See the class KDoc section
        // "Two filters".
        val judgedFrameCx = frame.target.cx + (blended.cx - scene.cx)
        val judgedFrameCy = frame.target.cy + (blended.cy - scene.cy)

        // How far the frame still has to travel to be the centre of the viewfinder.
        val deltaCx = CENTRE - judgedFrameCx
        val deltaCy = CENTRE - judgedFrameCy
        val scaleRatio = publishedZoomRatio(frame.target)

        // One frame of the reversal window has gone by. Saturating, because the counter is
        // only ever compared against MIN_FRAMES_BETWEEN_REVERSALS and a long session must
        // not be able to overflow it.
        if (framesSinceReversal < MIN_FRAMES_BETWEEN_REVERSALS) framesSinceReversal += 1

        // The framing machine is advanced on EVERY frame, including the ones an exposure
        // or a roll correction wins, so the direction it is committed to is never stale
        // while the app is talking about something else.
        val framing = advanceFraming(deltaCx, deltaCy)
        val correction = correctionVerb(frame)
        val decided = correction ?: framing

        // An "aligned" frame is a frame whose GEOMETRY is inside the dead band, not a
        // frame whose verb happens to be HOLD_STILL: with hysteresis the solver can still
        // be finishing a pan on a frame that is already inside the band, and throwing that
        // five-frame count away every time the pan had one more frame to run would make
        // ALIGNED slower to reach than it needs to be. An exposure or roll correction is
        // never steady, whatever the geometry says, because a blown or tilted shot is not
        // a shot to lock.
        val steady = correction == null &&
            abs(deltaCx) <= POSITION_TOLERANCE &&
            abs(deltaCy) <= POSITION_TOLERANCE

        // Both streaks are maintained every frame so that the aligned latch can be
        // entered and left on consecutive-frame counts alone.
        if (steady) {
            alignedStreak += 1
            badStreak = 0
        } else {
            alignedStreak = 0
            badStreak += 1
        }

        if (aligned) {
            if (badStreak == 0) {
                // Still good: refresh the measurements, the verb has not moved.
                return emit(GuidanceVerb.ALIGNED, blended, deltaCx, deltaCy, scaleRatio)
            }
            // Asymmetric hysteresis: it takes ALIGNED_ENTER_FRAMES good frames to earn
            // "aligned" but only ALIGNED_EXIT_FRAMES bad ones to lose it, so the badge
            // does not flicker at the edge of tolerance. While the latch tolerates a
            // bad frame or two it republishes the snapshot of the last good frame, so
            // the deltas never say "far off" next to a verb that says "aligned".
            if (badStreak < ALIGNED_EXIT_FRAMES) {
                return holdOver(GuidanceVerb.ALIGNED, blended, deltaCx, deltaCy, scaleRatio)
            }
            // Leaving the aligned state is decisive: the correction is shown on the same
            // frame the latch drops, because continuing to display "aligned" to a user
            // who has visibly drifted would be a lie. The reversal rate limit is not
            // applied here: the latch has already spent three bad frames, and holding a
            // stale "aligned" over a frame that is visibly off centre would be worse
            // than the churn the limit exists to prevent.
            aligned = false
            pendingVerb = null
            return emit(decided, blended, deltaCx, deltaCy, scaleRatio)
        }

        // ALIGNED has its own explicit frame-count hysteresis, so it is not also held
        // behind the millisecond persistence gate; that gate exists to damp the
        // chattering correction verbs. It does, however, have to be preceded by at
        // least one HOLD_STILL (see [holdStillShown]); until then the frame falls
        // through to the gate as the steady state.
        if (alignedStreak >= ALIGNED_ENTER_FRAMES && holdStillShown) {
            aligned = true
            pendingVerb = null
            return emit(GuidanceVerb.ALIGNED, blended, deltaCx, deltaCy, scaleRatio)
        }

        val shown = rateLimited(decided)
        if (shown == null) {
            // A reversal arrived inside its window: keep saying what is already on screen
            // rather than spend a new instruction on it. The numbers re-stated with it are
            // the ones that produced it, never this frame's (see [GuidanceState]).
            val current = lastState?.verb ?: decided
            return holdOver(current, blended, deltaCx, deltaCy, scaleRatio)
        }

        return emitGated(shown, nowMs, blended, deltaCx, deltaCy, scaleRatio)
    }

    /**
     * Advances the filter that decides where the yellow frame is DRAWN.
     *
     * Two states, and the switch between them is the whole design:
     *
     * - **HOLD.** The drawn centre does not move. It is left exactly as it was, not moved a
     *   fraction of the way, so a still phone draws a still box down to the last bit of the
     *   float - the measured movement over 60 frames of +/-3% jitter is 0.0%, against 2.19%
     *   for the 0.9.8 filter on the same input.
     * - **FOLLOW.** The drawn centre is set to the measurement. Not blended toward it: SET to
     *   it. That is what makes a 5% or 10% step land on the frame it arrives (the 0.9.8
     *   filter reached alpha 1.0 only for steps of 5% or more, and only after the speed
     *   estimate had been dragged by the baseline), and a pan at 1-2% of the frame per frame
     *   trail by 0.0% instead of the 9.3% the single-alpha filter used to.
     *
     * The transitions, in order:
     *
     * - HOLD -> FOLLOW when the measurement is at least [POSITION_DEADBAND] away from the
     *   drawn centre. A deliberate repositioning of the phone is 5% or more of the frame, so
     *   it crosses on the frame it happens; the detector's wander is ~+/-3.3%, so it never
     *   does.
     * - FOLLOW -> HOLD when the subject has stopped covering ground, i.e. the net travel
     *   across [POSITION_MOTION_BASELINE_FRAMES] frames has fallen under
     *   [POSITION_SUSTAINED_MOTION]. Jitter can never reach that figure, however long it
     *   runs, because it is zero-mean: the difference between its newest and oldest sample is
     *   bounded by twice its amplitude. A pan clears it by accumulating.
     *
     * WHY a dead band and not a Kalman filter or a one-euro filter: both of those ask "how
     * fast is the subject moving" and answer with an alpha, and the answer is wrong here for a
     * reason that can be stated in one line - a pan of 1% of the frame per frame moves the
     * subject LESS than the detector's own 3% wander, so any estimator that decides from the
     * size of the motion cannot tell them apart, and any alpha low enough to average the
     * wander away (0.08 still moves the box by 0.85% under it) trails the pan by a tenth of the
     * frame. What does separate them is not size but consistency over time, and a threshold on
     * consistency is a latch, not a filter.
     *
     * WHY only the centre and not the whole box: the frame only ever TRANSLATES - its size is
     * the scorer's choice and the solver never resizes it - so the only quantity that can
     * move it is the subject's centre. Filtering the four corners independently would make the
     * box's size wobble with the detector's box-size jitter, which reads as the box breathing.
     */
    private fun advanceFramePosition(measured: NormRect) {
        if (!hasPosition) {
            // First measurement of a session: there is nothing to filter against, and seeding
            // from the raw box is what keeps the frame exactly on the anchor the first frame.
            positionCx = measured.cx
            positionCy = measured.cy
            hasPosition = true
            positionFollowing = false
        } else {
            val excursion = max(abs(measured.cx - positionCx), abs(measured.cy - positionCy))
            if (positionFollowing) {
                if (stillCoveringGround(measured.cx, measured.cy)) {
                    positionCx = measured.cx
                    positionCy = measured.cy
                } else {
                    // The hand stopped: keep the box exactly where it is and wait for the next
                    // move that is large enough to be one.
                    positionFollowing = false
                }
            } else if (excursion >= POSITION_DEADBAND) {
                positionCx = measured.cx
                positionCy = measured.cy
                positionFollowing = true
            }
            // Otherwise the measurement is inside the dead band and the drawn centre is left
            // untouched - see the class KDoc, "Position filter".
        }
        baselineCx[baselineWrite] = measured.cx
        baselineCy[baselineWrite] = measured.cy
        baselineWrite = (baselineWrite + 1) % POSITION_MOTION_BASELINE_FRAMES
        if (baselineCount < POSITION_MOTION_BASELINE_FRAMES) baselineCount += 1
    }

    /**
     * True when the subject has covered at least [POSITION_SUSTAINED_MOTION] of ground
     * between the OLDEST sample in the baseline ring and this measurement.
     *
     * The travel is taken between the newest measurement and the oldest one held, never between
     * two consecutive frames: a single pair of frames cannot tell a 3% detector wobble from a
     * 3% real move, so the two hypotheses have to be separated over time. Real motion accumulates
     * linearly with the window; zero-mean jitter does not, because the difference between its
     * newest and oldest sample is bounded by twice its amplitude whatever the window length. See
     * [POSITION_SUSTAINED_MOTION] for the resulting guarantee.
     *
     * A short history (a session's first frames) simply holds fewer samples, so it reports less
     * travel and is slower to open the latch - the safe direction to be wrong in, because
     * following too early costs a shiver while holding too early costs one frame on a move that
     * has only just begun.
     *
     * The larger of the two axes is used for both, so the box cannot follow on one axis and
     * hold on the other during a diagonal move.
     */
    private fun stillCoveringGround(cx: Float, cy: Float): Boolean {
        if (baselineCount == 0) return false
        val oldest = if (baselineCount == POSITION_MOTION_BASELINE_FRAMES) baselineWrite else 0
        val dx = abs(cx - baselineCx[oldest])
        val dy = abs(cy - baselineCy[oldest])
        return max(dx, dy) >= POSITION_SUSTAINED_MOTION
    }

    /**
     * Writes the detector's own subject box to the trace, at most once per
     * [SUBJECT_TRACE_INTERVAL_MS].
     *
     * WHY this line exists: the 0.9.8 trace recorded only `coach.target.drawn`, whose
     * `from target=` value is the DRAWN frame - a number that has already been through this
     * filter - so the question "how much does the detector actually wobble on a still phone"
     * could not be answered from the report at all, and had to be inferred from how far the
     * box moved after filtering. That inference is what produced the +/-1% assumption that
     * 0.9.8 was tuned on and that the phone then disproved. The raw box is the measurement, and
     * this method is the only place that sees it.
     *
     * The rate limit is a time rather than a frame count because the preview rate is not a
     * constant: 200 ms is roughly six frames at 30 fps and about the cadence of the existing
     * `coach.target.drawn` lines, so the two can be read side by side, and it keeps a minute of
     * tracking to a few hundred lines instead of eighteen hundred.
     *
     * @param subject the raw, validated detector box for this frame.
     * @param nowMs the solver's monotonic clock for this frame.
     */
    private fun traceSubjectBox(subject: NormRect, nowMs: Long) {
        val sink = onTrace ?: return
        val previous = lastSubjectTraceMs
        if (previous != null && nowMs - previous < SUBJECT_TRACE_INTERVAL_MS) return
        lastSubjectTraceMs = nowMs
        sink(
            SUBJECT_TRACE_EVENT,
            "subject=" + describeSubject(subject) + " centre=" + describeCentre(subject)
        )
    }

    /**
     * The subject box as three-decimal text, the format the trace's other rect lines use.
     *
     * WHY three decimals and not the two the `coach.target.drawn` lines use: the quantity this
     * line exists to measure is a jitter of 1-3% of the frame, and two decimals quantise that
     * to one or two distinguishable values - the measurement would be destroyed by the format.
     * Three decimals resolve 0.1% of the frame, which is a tenth of the smallest wobble worth
     * filtering.
     */
    private fun describeSubject(subject: NormRect): String = String.format(
        Locale.ROOT,
        "%.3f,%.3f,%.3f,%.3f",
        subject.left,
        subject.top,
        subject.right,
        subject.bottom
    )

    /** The subject's centre as three-decimal text, so a jitter can be read without arithmetic. */
    private fun describeCentre(subject: NormRect): String =
        String.format(Locale.ROOT, "%.3f,%.3f", subject.cx, subject.cy)

    /**
     * Forgets the position filter and its motion baseline.
     *
     * WHY every history drop clears it: after a lost subject or a new target the baseline
     * describes a box in a scene that is no longer being measured, and travel computed across
     * that discontinuity would read as a large move and snap the drawn box to the new
     * measurement - or leave the follow latch open on a scene it was never earned in. The next
     * usable frame seeds the filter instead.
     */
    private fun clearFramePosition() {
        hasPosition = false
        positionFollowing = false
        baselineCount = 0
        baselineWrite = 0
    }

    /**
     * Forgets every piece of history: the smoothing average, the anchor, the emitted
     * state, the pending candidate, both alignment streaks and the clock reference.
     *
     * WHY: the target box changes when the user picks a different frame, and leftover
     * smoothing or a stale anchor from the previous shot would drag the new instruction
     * in the wrong direction for a few frames - the frame's position is measured from
     * the anchor, so an anchor belonging to another scene would place the new frame
     * somewhere it has never been. The clock reference is dropped too, because a new
     * session must be free to start from any timestamp without being clamped forward to
     * the previous session's last reading.
     */
    fun reset() {
        smoothed = null
        anchor = null
        lastState = null
        pendingVerb = null
        pendingSinceMs = 0L
        alignedStreak = 0
        badStreak = 0
        aligned = false
        holdStillShown = false
        lastNowMs = null
        frameCentre = null
        // A new target is a new session: the first frame of it should reach the trace rather
        // than wait out the previous session's rate limit.
        lastSubjectTraceMs = null
        clearFramePosition()
        clearFramingCommitment()
    }

    /**
     * Forgets the subject but KEEPS the frame's anchor.
     *
     * WHY this exists next to [reset]: the two callers mean different things. A new
     * target ([reset]) has to re-anchor, because the frame is a different region of a
     * possibly different scene. A subject that the detector lost for a moment
     * ([forgetSubject]) has not moved the frame at all - it is the same region of the
     * same scene - so re-anchoring on the box the detector found on recovery would
     * teleport the frame by however far the user moved while the subject was missing,
     * and the user would have to walk back an error the app invented.
     */
    fun forgetSubject() {
        smoothed = null
        lastState = null
        pendingVerb = null
        pendingSinceMs = 0L
        alignedStreak = 0
        badStreak = 0
        aligned = false
        holdStillShown = false
        frameCentre = null
        clearFramePosition()
        clearFramingCommitment()
    }

    /**
     * Forgets the framing commitment and the reversal window, back to the state a solver
     * is born in.
     *
     * WHY a session start and not "keep the last direction": both pieces of state are
     * derived from measurements of a scene that has just been declared unmeasurable (or
     * replaced). A committed pan inherited across a reset would make the first frame of a
     * new target obey a hysteresis band earned on the previous one, and a reversal window
     * inherited across a reset would silence the first correction of the new session - the
     * one instruction the user is actually waiting for.
     */
    private fun clearFramingCommitment() {
        horizontalHold = AxisHold.NONE
        verticalHold = AxisHold.NONE
        lastEmittedPan = null
        framesSinceReversal = MIN_FRAMES_BETWEEN_REVERSALS
    }

    /**
     * The non-framing corrections for one frame, in priority order, or null when there
     * are none.
     *
     * Exposure is checked first because a blown or crushed shot is unrecoverable
     * whatever the framing; horizon levelling comes next because a tilted frame ruins a
     * technically perfect composition. These are absolute thresholds on this frame's own
     * meters, so they need no hysteresis: a highlight fraction does not hover on 0.05 the
     * way a frame's centre hovers on a dead band, and a shot that is blowing out has to
     * be said now.
     */
    private fun correctionVerb(frame: GuidanceFrame): GuidanceVerb? {
        if (frame.clippedHighlights > CLIP_HIGHLIGHT_LIMIT) {
            return GuidanceVerb.REDUCE_EXPOSURE
        }
        if (frame.clippedShadows > CLIP_SHADOW_LIMIT) {
            return GuidanceVerb.INCREASE_EXPOSURE
        }
        if (abs(frame.rollDegrees) > ROLL_LIMIT_DEGREES) {
            return GuidanceVerb.LEVEL_HORIZON
        }
        return null
    }

    /**
     * Advances both axis commitments for this frame and returns the framing verb they add
     * up to.
     *
     * The rules are the enter/leave table in the class KDoc, applied per axis by
     * [resolveAxis], and then combined in the priority order this solver has always used:
     * the horizontal axis is spoken about before the vertical one. That order is not
     * cosmetic. A frame that is being walked across the viewfinder is off BOTH axes for
     * part of the walk - the horizontal error passes through the dead band on its way to
     * the other side, while the vertical error has not moved at all - and without the
     * order the solver would spend those frames telling the user to tilt, then go back to
     * telling them to pan, which is the chatter this whole change exists to remove. The
     * vertical error is still there afterwards, and is picked up as soon as the
     * horizontal one is settled.
     */
    private fun advanceFraming(deltaCx: Float, deltaCy: Float): GuidanceVerb {
        horizontalHold = resolveAxis(deltaCx, horizontalHold)
        verticalHold = resolveAxis(deltaCy, verticalHold)
        return when {
            // Positive deltaCx means the frame is left of the viewfinder centre and the
            // scene must travel right: MOVE_RIGHT. The phone moves the other way; see the
            // class KDoc.
            horizontalHold == AxisHold.POSITIVE -> GuidanceVerb.MOVE_RIGHT
            horizontalHold == AxisHold.NEGATIVE -> GuidanceVerb.MOVE_LEFT
            // Positive deltaCy means the frame is above the centre and the scene must
            // travel down: MOVE_DOWN.
            verticalHold == AxisHold.POSITIVE -> GuidanceVerb.MOVE_DOWN
            verticalHold == AxisHold.NEGATIVE -> GuidanceVerb.MOVE_UP
            else -> GuidanceVerb.HOLD_STILL
        }
    }

    /**
     * One axis' commitment after this frame's error, given what it was committed to.
     *
     * The three transitions are the whole hysteresis argument, in one place:
     *
     * - **enter** ([AxisHold.NONE] to a pan): the error has to exceed
     *   [POSITION_TOLERANCE], the same 7% the ALIGNED latch uses, so a pan is never asked
     *   for on a frame that could have locked.
     * - **hold** (a pan to the same pan): the error only has to stay beyond
     *   [POSITION_RELEASE_TOLERANCE], which is 2% INSIDE the band the pan was entered
     *   from. That gap is the dead band a still hand lives in: on it, whatever the app is
     *   saying, it keeps saying.
     * - **reverse** (a pan to the opposite pan): the error has to swing
     *   [OPPOSITE_SWING_TOLERANCE] to the other side, i.e. come back inside the release
     *   threshold, cross the centre and get a full tolerance out the far side. Anything
     *   less is the same wobble seen from the other side.
     */
    private fun resolveAxis(error: Float, hold: AxisHold): AxisHold = when (hold) {
        AxisHold.POSITIVE -> when {
            error < -OPPOSITE_SWING_TOLERANCE -> AxisHold.NEGATIVE
            error > POSITION_RELEASE_TOLERANCE -> AxisHold.POSITIVE
            else -> AxisHold.NONE
        }
        AxisHold.NEGATIVE -> when {
            error > OPPOSITE_SWING_TOLERANCE -> AxisHold.POSITIVE
            error < -POSITION_RELEASE_TOLERANCE -> AxisHold.NEGATIVE
            else -> AxisHold.NONE
        }
        AxisHold.NONE -> when {
            error > POSITION_TOLERANCE -> AxisHold.POSITIVE
            error < -POSITION_TOLERANCE -> AxisHold.NEGATIVE
            else -> AxisHold.NONE
        }
    }

    /**
     * [candidate] unless it would reverse the last announced pan inside its window, in
     * which case null: "say nothing new this frame".
     *
     * WHY a reversal and not every change: see "Bounding the rate of change" in the class
     * KDoc. A reversal is the one change that asks the user to undo what they were just
     * told, and it is the change the recorded session is full of.
     */
    private fun rateLimited(candidate: GuidanceVerb): GuidanceVerb? {
        val previous = lastEmittedPan ?: return candidate
        if (!isOppositePan(previous, candidate)) return candidate
        if (framesSinceReversal >= MIN_FRAMES_BETWEEN_REVERSALS) return candidate
        return null
    }

    /** True when [a] and [b] are pans on the same axis pointing opposite ways. */
    private fun isOppositePan(a: GuidanceVerb, b: GuidanceVerb): Boolean = when (a) {
        GuidanceVerb.MOVE_RIGHT -> b == GuidanceVerb.MOVE_LEFT
        GuidanceVerb.MOVE_LEFT -> b == GuidanceVerb.MOVE_RIGHT
        GuidanceVerb.MOVE_DOWN -> b == GuidanceVerb.MOVE_UP
        GuidanceVerb.MOVE_UP -> b == GuidanceVerb.MOVE_DOWN
        else -> false
    }

    /**
     * The zoom ratio that would make the saved photograph BE [target], or the neutral
     * 1.0 when no lens is available to realise it.
     *
     * A lens ratio `r` shows `1 / r` of the viewfinder, so the smallest ratio that keeps
     * the whole frame inside the picture is `1 / max(width, height)` in normalised
     * coordinates - the frame fills the longer axis and the remaining margin is cropped
     * away when the photo is saved. Published rather than commanded: the controller owns
     * the lens, its range and its budget, and is the only place a [CoachCommand.SetZoom]
     * can be bounded.
     *
     * Capped by [safeCeiling] via [realisingCropRatio]: the published ratio is the crop
     * the capture will actually deliver, and on a device whose sensor stops giving real
     * detail at 2.08x that crop is 2.08x even when the frame asks for 3x. The user is
     * shown what the photo will be, not what the arithmetic would have liked.
     */
    private fun publishedZoomRatio(target: NormRect): Float {
        if (!zoomAvailable) return NEUTRAL_SCALE_RATIO
        return realisingCropRatio(target, safeCeiling)
    }

    /**
     * Records [verb] as the emitted verb and builds the state for this frame.
     *
     * `changedThisFrame` is derived from the previous emission, so a verb that is
     * merely re-stated never reports a change.
     */
    private fun emit(
        verb: GuidanceVerb,
        subject: NormRect,
        deltaCx: Float,
        deltaCy: Float,
        scaleRatio: Float
    ): GuidanceState {
        val changed = verb != lastState?.verb
        val state = GuidanceState(
            verb = verb,
            smoothedSubject = subject,
            deltaCx = deltaCx,
            deltaCy = deltaCy,
            scaleRatio = scaleRatio,
            isAligned = verb == GuidanceVerb.ALIGNED,
            changedThisFrame = changed,
            liveFrame = liveFrame,
        )
        lastState = state
        holdStillShown = verb == GuidanceVerb.HOLD_STILL
        // The window is restarted by a REVERSAL being announced, not by every pan: a pan
        // that stays up for ten seconds must not keep pushing its own window forward, and
        // the FIRST reversal of a session is a genuine new measurement that the user is
        // waiting for - it is the second one, inside the window, that is churn.
        val previousPan = lastEmittedPan
        if (verb.isFramingPan()) {
            if (previousPan != null && isOppositePan(previousPan, verb)) {
                framesSinceReversal = 0
            }
            lastEmittedPan = verb
        }
        return state
    }

    /** True for the four framing pans, false for HOLD_STILL, ALIGNED and every other verb. */
    private fun GuidanceVerb.isFramingPan(): Boolean = when (this) {
        GuidanceVerb.MOVE_LEFT, GuidanceVerb.MOVE_RIGHT, GuidanceVerb.MOVE_UP, GuidanceVerb.MOVE_DOWN -> true
        else -> false
    }

    /**
     * Re-states [verb] with the measurements it was originally emitted with.
     *
     * WHY not this frame's numbers: the verb being shown is a claim about a frame that
     * is up to 250 ms old, and the numbers published beside it have to be the ones that
     * support it. Pairing the held verb with fresh deltas produced states like
     * `MOVE_RIGHT` next to a negative `deltaCx`, which is two opposite instructions in
     * one object and makes a closed loop overshoot.
     *
     * The fallback covers the case where the held verb is not the one already on screen
     * (or nothing has been emitted yet): then there is no matching snapshot to re-state
     * and this frame's own numbers are the honest ones.
     */
    private fun holdOver(
        verb: GuidanceVerb,
        subject: NormRect,
        deltaCx: Float,
        deltaCy: Float,
        scaleRatio: Float
    ): GuidanceState {
        val held = lastState
        if (held == null || held.verb != verb) {
            return emit(verb, subject, deltaCx, deltaCy, scaleRatio)
        }
        return held.copy(changedThisFrame = false)
    }

    /**
     * Emits [candidate] unless it is a new instruction still inside its persistence
     * window, in which case the previous instruction is held over.
     */
    private fun emitGated(
        candidate: GuidanceVerb,
        nowMs: Long,
        subject: NormRect,
        deltaCx: Float,
        deltaCy: Float,
        scaleRatio: Float
    ): GuidanceState {
        val last = lastState

        // Nothing emitted yet: say the true thing immediately. There is no previous
        // instruction to protect, and delaying the first hint would make a working
        // solver look broken.
        if (last == null) {
            pendingVerb = null
            return emit(candidate, subject, deltaCx, deltaCy, scaleRatio)
        }

        if (candidate == last.verb) {
            // Same verb as before, so this frame's numbers describe it too.
            pendingVerb = null
            return emit(last.verb, subject, deltaCx, deltaCy, scaleRatio)
        }

        if (pendingVerb != candidate) {
            // A different candidate arrived: the old one never persisted and its window
            // restarts from now.
            pendingVerb = candidate
            pendingSinceMs = nowMs
            return holdOver(last.verb, subject, deltaCx, deltaCy, scaleRatio)
        }

        if (nowMs - pendingSinceMs >= VERB_PERSIST_MS) {
            pendingVerb = null
            return emit(candidate, subject, deltaCx, deltaCy, scaleRatio)
        }

        return holdOver(last.verb, subject, deltaCx, deltaCy, scaleRatio)
    }

    /**
     * Returns [nowMs] forced to be strictly greater than the previous reading.
     *
     * WHY the solver cannot trust the clock it is given: the persistence gate is a
     * subtraction of two readings, so it needs time to move forward. The default source
     * is a wall clock, and Android's wall clock is adjusted by the network, by the user
     * and by timezone changes, so it can stand still or step backwards. A frozen
     * reading left the pending candidate waiting forever, and a backwards step made the
     * elapsed time negative and froze whatever verb was already on screen for the whole
     * duration of the jump.
     *
     * A repeated reading therefore counts as one millisecond later, and a reading
     * earlier than the last one is treated as the same kind of stall (clamped forward,
     * never accepted). The effect is that time as the solver sees it never runs
     * backwards, so the worst case of a broken clock is a slow gate (one virtual
     * millisecond per frame) instead of a permanently stuck instruction.
     */
    private fun monotonicNowMs(): Long {
        val raw = clock()
        val previous = lastNowMs
        val now = if (previous == null || raw > previous) raw else previous + 1L
        lastNowMs = now
        return now
    }

    /**
     * Drops all history and reports [GuidanceVerb.SUBJECT_LOST].
     *
     * WHY history is cleared rather than kept: the average, the pending verb and both
     * streaks all describe a subject that is no longer in frame. Keeping them would
     * average the next real detection against a ghost box and drag the first correction
     * after recovery in a direction the user has already left behind. The anchor
     * survives, for the reason given on [forgetSubject].
     */
    private fun dropHistoryAndReportLost(rawSubject: NormRect): GuidanceState {
        smoothed = null
        pendingVerb = null
        pendingSinceMs = 0L
        alignedStreak = 0
        badStreak = 0
        aligned = false
        // The drawn box has no measurement to follow while the subject is missing, so its
        // filter and the baseline behind its travel estimate go too: the next real box seeds
        // both, instead of the box sliding toward a subject that is not there.
        clearFramePosition()
        clearFramingCommitment()
        return emit(
            verb = GuidanceVerb.SUBJECT_LOST,
            subject = publishableSubject(rawSubject),
            deltaCx = 0f,
            deltaCy = 0f,
            scaleRatio = NEUTRAL_SCALE_RATIO
        )
    }

    /**
     * The rectangle to publish for a frame whose subject box was rejected.
     *
     * A merely degenerate box is published as it arrived, because it is finite and tells
     * the caller the truth. A box with a `NaN` or infinite corner is replaced by a
     * zero-area placeholder: it carries no information either way, and a non-finite
     * rectangle would poison any consumer that builds a matrix or a layout from it.
     */
    private fun publishableSubject(rawSubject: NormRect): NormRect =
        if (rawSubject.hasFiniteCorners()) rawSubject else NO_SUBJECT_PLACEHOLDER

    /**
     * True when the frame carries a measurement the solver is willing to use.
     *
     * Every scalar is checked, not just the geometry, because the rules compare them
     * with `>`: a `NaN` roll, highlight or shadow fraction makes every one of those
     * comparisons false, which silently classified a broken frame as perfectly framed.
     * The target is validated as well as the subject: a target with no height cannot
     * place a frame, and dividing by it used to produce a ratio in the millions.
     */
    private fun GuidanceFrame.isUsable(): Boolean =
        subject.isValid() &&
            target.isValid() &&
            rollDegrees.isFinite() &&
            clippedHighlights.isFinite() &&
            clippedShadows.isFinite()

    companion object {
        /** The viewfinder's centre, on both axes. The one place the frame has to be. */
        const val CENTRE = 0.5f

        /**
         * How far the frame's centre may sit from the viewfinder's centre and still
         * count as aligned: 7% of the preview, on each axis.
         *
         * WHY 7%: it is a measurement-noise allowance, not a composition rule. The
         * frame's position is inferred from the subject's displacement since the scan,
         * and the subject box jitters by about a percent of the frame between detector
         * runs; the exponential average damps that but lags it, so a frame held still
         * reads a few percent off for a frame or two. Seven percent is comfortably above
         * that and far below the fifth-of-a-preview offset a user would call "not
         * centred" - it is the same dead band the solver has always used, kept because
         * it is the width at which "hold still" stops being a lie.
         */
        const val POSITION_TOLERANCE = 0.07f

        /**
         * How far inside [POSITION_TOLERANCE] the frame has to come before a committed pan
         * is released, i.e. before the app stops asking for it: 5% of the preview.
         *
         * WHY this is a separate, smaller number: it is the LEAVE half of the hysteresis.
         * With a single threshold the instruction changes state on every frame that
         * crosses it, and a still subject, a trembling hand or a detector box that moves a
         * percent between runs crosses it repeatedly. Releasing at 0.05 leaves a 0.02-wide
         * band around the old boundary in which the solver keeps whatever it was already
         * saying, which is what makes a still hand hold one instruction instead of two.
         *
         * WHY 0.05 and not something wider: a released pan becomes "hold still", and the
         * frame is then 0.02 short of the centre - close enough that the five-frame count
         * to ALIGNED is already running, and far enough that the user has visibly stopped
         * before the app stops asking. A release at 0.07 would restore the chattering this
         * exists to remove; a release at 0.02 would leave the user nudging a frame that
         * already looks centred.
         */
        const val POSITION_RELEASE_TOLERANCE = 0.05f

        /**
         * The swing, in normalised units, that switching between opposite pans costs: the
         * frame has to come back inside [POSITION_RELEASE_TOLERANCE], cross the centre, and
         * get [POSITION_TOLERANCE] out the other side.
         *
         * WHY the two are added rather than a third number invented: a reversal is not a
         * new measurement, it is the release rule followed by the entry rule with the sign
         * flipped, so the smallest honest reversal distance is exactly their sum. Being
         * merely inside the band on the other side is not a reversal - it is the same wobble
         * seen from the other side, and answering it is what produced "pan left. No, pan
         * right." in the recorded session.
         */
        const val OPPOSITE_SWING_TOLERANCE = POSITION_RELEASE_TOLERANCE + POSITION_TOLERANCE

        /**
         * Frames that must pass between announcing one reversal and the next: 24, which is
         * 800 ms on the 30 fps preview this was measured on.
         *
         * WHY 24: the trace that motivated the rule reverses direction every 0.6 to 5
         * seconds, and the shortest pair in it (23.009 s -> 23.636 s) is 627 ms. A user
         * cannot read, decide on and act on a new instruction faster than about 800 ms, so
         * that is the floor; below it the second instruction is only noise on top of the
         * first. The first reversal of a session is never delayed - it is a real new
         * measurement, not a repetition of one. The number is a frame count rather than a duration because the churn is
         * produced by the preview rate and a frame count is what a test can drive
         * deterministically, with no clock to fake.
         */
        const val MIN_FRAMES_BETWEEN_REVERSALS = 24

        /**
         * The zoom ratio that realises [frame] as the saved photograph: `1 / max(w, h)`.
         *
         * A lens ratio `r` shows `1 / r` of the viewfinder, so `r = 1 / max(w, h)` is
         * the smallest magnification that keeps the whole frame inside the picture; the
         * remaining margin on the shorter axis is what the saved crop removes. A frame
         * that already spans the preview on one axis therefore needs no zoom at all
         * (ratio 1.0), which is the honest answer and the common one for a maximal
         * aesthetic region.
         *
         * Public because the controller clamps and issues this number, and the UI shows
         * it; one definition keeps the caption, the lens and the solver's published
         * `scaleRatio` from disagreeing.
         *
         * @return a finite ratio at or above 1.0; 1.0 for a degenerate frame.
         */
        fun realisingZoomRatio(frame: NormRect): Float {
            val longest = max(frame.width, frame.height)
            if (!longest.isFinite() || longest <= 0f) return NEUTRAL_SCALE_RATIO
            val ratio = 1f / longest
            return if (ratio.isFinite() && ratio >= 1f) ratio else NEUTRAL_SCALE_RATIO
        }

        /**
         * The crop that realises [frame] without inventing a single pixel: the zoom the
         * frame wants, capped at the sensor's safe ceiling.
         *
         * ## WHY cropping comes first, and why the crop is the answer rather than the lens
         *
         * The frame is a region of the SCENE, and the sensor has already captured it. Saving
         * `1 / r` of the captured image at the output size costs nothing and loses nothing
         * while `r <= maxSafeZoom`: those pixels exist, so the crop is lossless. Moving the
         * lens instead spends the same detail to produce the same photograph, and it can go
         * wrong in ways a crop cannot - the lens takes frames to settle, it may clamp the
         * request, and it changes the scene the detector is measuring. So the crop is what
         * realises the frame, and the lens zoom exists only to show the user what the saved
         * photograph will be.
         *
         * ## Which path runs when
         *
         *  - `wanted <= ceiling`: this returns `wanted`. The frame is deliverable as a
         *    lossless crop, and the lens may be driven to the same ratio so the viewfinder
         *    matches the photo.
         *  - `wanted > ceiling`: this returns the ceiling. The frame is NOT deliverable -
         *    the remainder would be invented pixels - so the honest answer is the largest
         *    real crop, and the caller must not ask the lens for more. The saved photo is
         *    then framed slightly wider than the recommendation, which is the trade the
         *    product chose: a sharp photo framed a little wide beats a soft one framed
         *    exactly.
         *
         * @param frame the recommended frame, normalised in preview space.
         * @param maxSafeZoom the sensor's ceiling for the capture size in use. A non-finite
         *   or sub-1.0 value means "no ceiling known", and the uncapped ratio is returned.
         * @return a finite ratio at or above 1.0: never above the ceiling, never below 1x.
         */
        fun realisingCropRatio(frame: NormRect, maxSafeZoom: Float): Float {
            val wanted = realisingZoomRatio(frame)
            if (!maxSafeZoom.isFinite() || maxSafeZoom < 1f) return wanted
            return if (wanted <= maxSafeZoom) wanted else maxSafeZoom
        }

        /**
         * "No ceiling known": the lens range is the only limit on the realising zoom.
         *
         * The default for both the solver's constructor and [realisingCropRatio]'s callers
         * that have no probe, so behaviour is unchanged until a ceiling is derived. Not a
         * stand-in for a device fact: it says "nobody has measured this", which is exactly
         * what an absent ceiling means.
         */
        const val NO_CEILING: Float = Float.POSITIVE_INFINITY

        /**
         * Alpha of the INSTRUCTION filter: the exponential average of the subject box that the
         * verbs, the dead band, the hysteresis, the reversal window and the aligned latch are
         * all computed from.
         *
         * WHY 0.35, and why the drawn box does NOT use it: a decision has to be stable, so this
         * filter is slow on purpose — roughly seven frames (230 ms at 30 fps) to cover most of a
         * step, which is exactly what a verb wants and exactly what a DRAWN box must not have.
         * Measured on the 0.9.7 trace, the drawn box driven by this alpha was still creeping six
         * seconds after the hand stopped. So this alpha keeps the decision, and the position
         * filter described on [POSITION_DEADBAND] drives the drawing.
         *
         * Do not raise this to remove the drawn box's lag: the four dead-band tests and the
         * ALIGNED hysteresis are all calibrated against it.
         */
        private const val EMA_ALPHA = 0.35f

        /**
         * The dead band on the DRAWN position: 0.04, i.e. 4% of the frame.
         *
         * The drawn box does not move at all while the subject's centre stays within this
         * distance of it. The width is not a preference, it is the detector's measured wander,
         * and the measurement is the 0.9.8 vivo I2217 trace:
         *
         * - `coach.target.drawn` fired 93 times in 79 seconds on a phone being held still, with
         *   `from target=` (the drawn frame, which 0.9.8 was driving at alpha 1.0 whenever it
         *   thought the hand was moving) jumping by up to 6.5% of the frame between publishes.
         * - Those publishes are 0.24 s apart at the shortest - 7 frames at 30 fps - so a 6.5%
         *   difference between two samples of the raw detector box is a peak-to-peak swing of
         *   the jitter, i.e. an amplitude of about +/-3.3%.
         * - 4% is therefore wider than the wander the phone actually shows, with a margin for a
         *   noisier frame, and still narrower than the smallest move a hand makes when it means
         *   to move the phone (5% of the frame is the smallest step in the frame-tracking suite).
         *
         * WHY a dead band at all, when the previous design used a small alpha (0.08) instead: an
         * alpha multiplies every measurement into the output, so a still box wobbles by alpha
         * times the jitter for ever - 0.08 over the same 60 frames of +/-3% input moves the box
         * by 2.19% of the frame, which is what the owner saw. A dead band moves the box by
         * exactly 0.0%, because inside it the drawn position is not touched at all.
         */
        private const val POSITION_DEADBAND = 0.04f

        /**
         * Frames of raw subject centre the "is this motion or noise?" test spans: 8.
         *
         * WHY 8: it is the shortest window in which the two hypotheses separate. Over N frames a
         * pan of v per frame accumulates N x v of net travel, while zero-mean jitter can only
         * ever show the difference between its newest and oldest sample - at most twice its
         * amplitude, 2 x 3.3% = 6.6%, no matter how long the window is. Eight frames is where a
         * 1%-per-frame pan (8% of travel) first clears that 6.6% bound, and 1% per frame is a
         * slow pan for a hand: 30% of the frame per second. A shorter window would put the pan's
         * travel below the jitter bound and the box would let go of the pan mid-stroke.
         */
        private const val POSITION_MOTION_BASELINE_FRAMES = 8

        /**
         * Net travel across [POSITION_MOTION_BASELINE_FRAMES] at or above which the drawn box
         * keeps following the measurement: 0.07, i.e. 7% of the frame.
         *
         * WHY 7%: it has to sit between two numbers that are only 1.4% apart. Above the
         * peak-to-peak bound of the measured jitter (6.6%), or a still phone could hold the
         * follow latch open and the box would track the noise - the exact bug this change fixes.
         * Below the 8% a 1%-per-frame pan covers in the same eight frames, or a real pan would
         * drop out of follow on every other frame and the box would stutter. 7% is the midpoint,
         * and it is a frame-rate-independent statement of travel, not a speed.
         */
        private const val POSITION_SUSTAINED_MOTION = 0.07f

        /**
         * How often the subject box may be written to the trace: 200 ms.
         *
         * WHY 200 ms: the line exists so the next report can MEASURE the detector's jitter, which
         * needs the box at a cadence a reader can difference, and it should sit beside the
         * existing `coach.target.drawn` lines, which fire on movement of 2% of the frame - about
         * the same rate. A line per frame would be 30 a second, eighteen hundred in the minute
         * this trace covers, and would bury everything else.
         */
        const val SUBJECT_TRACE_INTERVAL_MS = 200L

        /**
         * The trace event that carries the detector's own subject box.
         *
         * Named beside the existing `coach.target.drawn` so a report can be read as one story:
         * `coach.subject.measured` is what the detector said, `coach.target.drawn` is what the
         * solver drew from it. The detail is `subject=left,top,right,bottom centre=cx,cy` in
         * normalised frame coordinates at three decimals.
         */
        const val SUBJECT_TRACE_EVENT = "coach.subject.measured"

        /** How long a new correction verb must hold before it is shown. */
        private const val VERB_PERSIST_MS = 250L

        /** Consecutive correct frames needed to enter the aligned latch. */
        private const val ALIGNED_ENTER_FRAMES = 5

        /** Consecutive bad frames needed to leave the aligned latch. */
        private const val ALIGNED_EXIT_FRAMES = 3

        private const val CLIP_HIGHLIGHT_LIMIT = 0.05f
        private const val CLIP_SHADOW_LIMIT = 0.20f
        private const val ROLL_LIMIT_DEGREES = 1.5f

        /** Published when no lens can realise the frame, or no measurement exists. */
        const val NEUTRAL_SCALE_RATIO = 1f

        /** Finite, zero-area stand-in published when the subject box is not a number. */
        private val NO_SUBJECT_PLACEHOLDER = NormRect(left = 0f, top = 0f, right = 0f, bottom = 0f)
    }
}
