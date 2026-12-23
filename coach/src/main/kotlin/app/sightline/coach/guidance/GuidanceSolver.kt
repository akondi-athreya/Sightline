package app.sightline.coach.guidance

import kotlin.math.abs
import kotlin.math.max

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
 *    It is answered by [advanceFramePosition]: a one-pole filter whose alpha is a
 *    function of the measured speed, so it follows a deliberate move in a single frame
 *    and absorbs the detector's jitter on a still phone.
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
     * different alphas from the same measurement.
     */
    private var positionCx: Float = 0f

    /** Vertical twin of [positionCx]. */
    private var positionCy: Float = 0f

    /** False before the first frame and after every history drop; then the next measurement seeds it. */
    private var hasPosition: Boolean = false

    /**
     * Raw subject centres of the last [POSITION_VELOCITY_BASELINE_FRAMES] frames, oldest
     * overwritten in a ring.
     *
     * WHY a ring of raw measurements rather than the previous filtered value: the speed
     * has to be measured against where the subject WAS, not against where the filter
     * thinks it is, or a filter that is already lagging would report its own lag as
     * speed and never be told to catch up. Fixed-size [FloatArray]s and not a queue of
     * boxes, because this runs on every preview frame and must not allocate.
     */
    private val baselineCx: FloatArray = FloatArray(POSITION_VELOCITY_BASELINE_FRAMES)

    /** Vertical twin of [baselineCx]. */
    private val baselineCy: FloatArray = FloatArray(POSITION_VELOCITY_BASELINE_FRAMES)

    /** Next slot of the [baselineCx] ring to write, i.e. the oldest sample once the ring is full. */
    private var baselineWrite: Int = 0

    /** Samples currently held in the ring, saturating at [POSITION_VELOCITY_BASELINE_FRAMES]. */
    private var baselineCount: Int = 0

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
        // Velocity-aware and driven by the RAW measurement, so a deliberate move is followed
        // within a frame while detector jitter on a still phone is absorbed. The threshold and
        // both alphas are documented on [POSITION_STILL_SPEED], [POSITION_MOVING_SPEED],
        // [POSITION_STILL_ALPHA] and [POSITION_MOVING_ALPHA].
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
     * This is a one-pole filter on the subject's centre whose alpha is a function of the
     * measured speed, and it is the whole answer to "the yellow frame is being moved very
     * slowly": at a deliberate speed the alpha reaches [POSITION_MOVING_ALPHA] and the box
     * lands on the measurement in one frame, while at rest it drops to
     * [POSITION_STILL_ALPHA] and the detector's jitter is absorbed instead of drawn.
     *
     * WHY a one-pole filter rather than a Kalman filter or a fixed-lag smoother: the input is
     * one scalar per axis from a detector that reports at a fixed frame rate, the thing that
     * has to change is only how much of each new measurement is believed, and a one-pole
     * filter exposes exactly that as one alpha. A Kalman filter would need a process and a
     * measurement variance that nobody has measured for this detector, and it would still
     * have to decide how fast to trust a step - which is the decision encoded here, in a form
     * a test can read.
     *
     * WHY the speed is measured over a baseline of several frames rather than between two
     * consecutive frames: a single pair of frames cannot tell a 1% detector wobble from a 1%
     * real move, so the two hypotheses have to be separated over time. Real motion accumulates
     * linearly with the baseline length; zero-mean jitter does not. See
     * [POSITION_STILL_SPEED] for the resulting guarantee.
     *
     * WHY only the centre and not the whole box: the frame only ever TRANSLATES - its size is
     * the scorer's choice and the solver never resizes it - so the only quantity that can
     * move it is the subject's centre. Filtering the four corners independently would make the
     * box's size wobble with the detector's box-size jitter, which reads as the box breathing.
     */
    private fun advanceFramePosition(measured: NormRect) {
        val speed = measuredSubjectSpeed(measured.cx, measured.cy)
        if (hasPosition) {
            val alpha = positionAlpha(speed)
            positionCx += (measured.cx - positionCx) * alpha
            positionCy += (measured.cy - positionCy) * alpha
        } else {
            // First measurement of a session: there is nothing to filter against, and seeding
            // from the raw box is what keeps the frame exactly on the anchor the first frame.
            positionCx = measured.cx
            positionCy = measured.cy
            hasPosition = true
        }
        baselineCx[baselineWrite] = measured.cx
        baselineCy[baselineWrite] = measured.cy
        baselineWrite = (baselineWrite + 1) % POSITION_VELOCITY_BASELINE_FRAMES
        if (baselineCount < POSITION_VELOCITY_BASELINE_FRAMES) baselineCount += 1
    }

    /**
     * The subject's speed in frame-widths per frame, measured across the velocity baseline.
     *
     * The displacement is taken between the newest measurement and the OLDEST one held in the
     * baseline ring, then divided by the full [POSITION_VELOCITY_BASELINE_FRAMES] even while
     * the ring is still filling. Dividing by the full window is deliberate: a short history
     * then UNDERSTATES the speed, so a session's first frames smooth rather than follow, which
     * is the safe direction to be wrong in (following too early costs a shiver, smoothing too
     * early costs one frame of lag on a move that has only just begun).
     *
     * The larger of the two axes is used for both, so the box cannot follow on one axis and
     * smooth on the other during a diagonal move.
     */
    private fun measuredSubjectSpeed(cx: Float, cy: Float): Float {
        if (baselineCount == 0) return 0f
        val oldest = if (baselineCount == POSITION_VELOCITY_BASELINE_FRAMES) baselineWrite else 0
        val dx = abs(cx - baselineCx[oldest])
        val dy = abs(cy - baselineCy[oldest])
        return max(dx, dy) / POSITION_VELOCITY_BASELINE_FRAMES
    }

    /**
     * Maps a measured speed onto the position filter's alpha: [POSITION_STILL_ALPHA] at or
     * below [POSITION_STILL_SPEED], [POSITION_MOVING_ALPHA] at or above
     * [POSITION_MOVING_SPEED], and a straight line in between.
     *
     * WHY a ramp rather than a switch: the alpha is a continuous function of a continuous
     * measurement, so the drawn box never changes behaviour discontinuously as the hand speeds
     * up or slows down. See [POSITION_MOVING_SPEED].
     */
    private fun positionAlpha(speed: Float): Float {
        val ramp = ((speed - POSITION_STILL_SPEED) / (POSITION_MOVING_SPEED - POSITION_STILL_SPEED))
            .coerceIn(0f, 1f)
        return POSITION_STILL_ALPHA + (POSITION_MOVING_ALPHA - POSITION_STILL_ALPHA) * ramp
    }

    /**
     * Forgets the position filter and its velocity baseline.
     *
     * WHY every history drop clears it: after a lost subject or a new target the baseline
     * describes a box in a scene that is no longer being measured, and a velocity computed
     * across that discontinuity would read as a large move and snap the drawn box to the new
     * measurement. The next usable frame seeds the filter instead.
     */
    private fun clearFramePosition() {
        hasPosition = false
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
        // filter and the baseline behind its speed estimate go too: the next real box seeds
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
         * seconds after the hand stopped. So this alpha keeps the decision, and
         * [POSITION_MOVING_ALPHA] / [POSITION_STILL_ALPHA] drive the drawing.
         *
         * Do not raise this to remove the drawn box's lag: the four dead-band tests and the
         * ALIGNED hysteresis are all calibrated against it.
         */
        private const val EMA_ALPHA = 0.35f

        /**
         * Alpha of the POSITION filter while the subject is nearly stationary: 0.08.
         *
         * WHY this low: at 30 fps a still hand produces a detector box that wanders by a percent
         * or two of the frame between frames. An alpha of 1.0 (the reverted attempt) tracks that
         * wander and the box shivers; 0.08 leaves at most an eighth of any one measurement in the
         * drawn position. Measured over 60 frames of +/-1% jitter that is 0.31% of the frame on a
         * pseudo-random pattern and 0.08% on a strictly alternating one — about 3 px and 1 px on
         * a 1080-wide preview, against 0.54% for the old 0.35 average and 1.0% for raw tracking.
         *
         * WHY not 0.0: a dead-stopped filter can never correct the small bias between the
         * detector's idea of the subject and the frame it was anchored on, and it would sit still
         * through a genuinely slow drift. A small non-zero alpha keeps it converging without
         * being able to shiver.
         */
        private const val POSITION_STILL_ALPHA = 0.08f

        /**
         * Alpha of the POSITION filter once the subject is moving meaningfully: 1.0.
         *
         * WHY exactly 1.0: the whole point of the split is that a deliberate move must not
         * trail. At the top of the speed band the drawn position IS the measurement, so a step
         * is on screen on the very next frame (one frame, ~33 ms, instead of the seven frames
         * ~230 ms the single EMA took) and there is no residue left to creep out afterwards.
         * Nothing is lost by following exactly here, because the jitter this filter exists to
         * absorb is by definition slower than [POSITION_MOVING_SPEED].
         */
        private const val POSITION_MOVING_ALPHA = 1f

        /**
         * Speed, in frame-widths per frame, at or below which the subject counts as STILL:
         * 0.005, i.e. half a percent of the frame per frame, 15% of the frame per second at
         * 30 fps.
         *
         * WHY this is the threshold and how it was chosen. The filter has to separate two
         * things that look alike in a single pair of frames: detector jitter (the box wanders
         * 1-2% of the frame in a random direction on a phone that is not moving) and a slow, real
         * pan. One frame cannot tell them apart, so the speed is measured over a
         * [POSITION_VELOCITY_BASELINE_FRAMES]-frame baseline: real motion accumulates linearly
         * with the baseline while zero-mean jitter does not. The worst net displacement a
         * +/-1% jitter can produce across that baseline is 2% of the frame (the peak-to-peak
         * swing), i.e. 2%/5 = 0.4% per frame, which sits BELOW this threshold — so jitter of that
         * size can never lift the filter out of its still alpha, by construction and not by luck.
         * A hand repositioning a phone moves the box by 2-10% of the frame per frame, an order of
         * magnitude above the threshold, so it is never mistaken for jitter.
         *
         * The deliberate cost of this line, stated plainly: a move of at most
         * [POSITION_MOVING_SPEED] x [POSITION_VELOCITY_BASELINE_FRAMES] = 5% of the frame,
         * delivered in ONE frame, is numerically indistinguishable from a jitter spike of the
         * same size, so it is smoothed rather than followed and closes with the still alpha's
         * time constant (measured: a 2% step is within 0.5% of its destination in 17 frames,
         * ~570 ms). Anything at or above 5% of the frame - every move a hand actually makes
         * when it means to move the phone - settles in one frame. Trading a fraction of a
         * second on sub-5% nudges for a box that cannot shiver on a still phone is the right
         * side of that trade, and it is the side the owner's report asks for.
         */
        private const val POSITION_STILL_SPEED = 0.005f

        /**
         * Speed, in frame-widths per frame, at or above which the position filter follows the
         * measurement exactly: 0.01, i.e. 1% of the frame per frame, 30% of the frame per
         * second at 30 fps.
         *
         * WHY 0.01 and not something safer: it is what makes a realistic step settle in ONE
         * frame rather than three. A step of S frame-widths measures S/5 per frame across the
         * baseline, so this ceiling is reached by any step of 5% of the frame or more — and a
         * deliberate repositioning of the phone is 5-20% of the frame. Anything slower than
         * that is, by construction, inside the band where the alpha ramps, and the band's
         * lower end is pinned by the jitter bound on [POSITION_STILL_SPEED] (0.4% per frame),
         * so this is as narrow as the two hypotheses allow.
         *
         * WHY a band and not a single switch point: a binary threshold chatters when the speed
         * hovers on it, and the drawn box would alternate between following and smoothing on
         * consecutive frames — a visible stutter. Ramping the alpha linearly from
         * [POSITION_STILL_SPEED] to this value makes the response continuous, so the box moves
         * smoothly whether the hand is fast, slow or in between. Everything at or above this
         * speed is followed with alpha 1.0.
         */
        private const val POSITION_MOVING_SPEED = 0.01f

        /**
         * Number of frames the position filter's speed estimate averages over: 5.
         *
         * WHY 5: it sets how much jitter rejection the estimate gets (a factor of 5, see
         * [POSITION_STILL_SPEED]) and how long a genuinely slow move takes to be recognised (at
         * most five frames, ~165 ms, before the alpha has ramped up; a large step is recognised
         * on the first frame because the whole step is already inside the baseline). Five is the
         * shortest window whose jitter bound (2%/5) sits strictly under the still threshold.
         */
        private const val POSITION_VELOCITY_BASELINE_FRAMES = 5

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
