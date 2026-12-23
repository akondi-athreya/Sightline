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
 *    therefore cannot flip the instruction. The window is applied to the correction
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
 * frameCentre = targetCentre + (smoothedSubjectCentre - anchorCentre)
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
 * ## Priority order (first match wins)
 *
 * 1. `clippedHighlights > 0.05` -> [GuidanceVerb.REDUCE_EXPOSURE]
 * 2. `clippedShadows > 0.20` -> [GuidanceVerb.INCREASE_EXPOSURE]
 * 3. `abs(rollDegrees) > 1.5` -> [GuidanceVerb.LEVEL_HORIZON]
 * 4. `deltaCx > 0.07` -> [GuidanceVerb.MOVE_RIGHT], `deltaCx < -0.07` ->
 *    [GuidanceVerb.MOVE_LEFT]
 * 5. `deltaCy > 0.07` -> [GuidanceVerb.MOVE_DOWN], `deltaCy < -0.07` ->
 *    [GuidanceVerb.MOVE_UP]
 * 6. otherwise [GuidanceVerb.HOLD_STILL], promoted to [GuidanceVerb.ALIGNED] after
 *    five consecutive correct frames, and dropped after three bad ones.
 *
 * Rule 0, before all of the above: an unusable frame is [GuidanceVerb.SUBJECT_LOST].
 *
 * ## What ALIGNED means: THE FRAME'S CENTRE IS THE VIEWFINDER'S CENTRE
 *
 * Precisely, on the smoothed subject and the learned anchor:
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
     * This is the target translated by the scene's own movement since it was chosen.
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

        // The frame rides the scene, so its displacement is the subject's displacement.
        val frameCx = frame.target.cx + (blended.cx - scene.cx)
        val frameCy = frame.target.cy + (blended.cy - scene.cy)
        frameCentre = frameCx to frameCy

        // The same displacement applied to the rect, so the UI can draw where the frame is now
        // rather than where it was chosen.
        val shiftX = blended.cx - scene.cx
        val shiftY = blended.cy - scene.cy
        liveFrame = NormRect(
            left = frame.target.left + shiftX,
            top = frame.target.top + shiftY,
            right = frame.target.right + shiftX,
            bottom = frame.target.bottom + shiftY,
        )

        // How far the frame still has to travel to be the centre of the viewfinder.
        val deltaCx = CENTRE - frameCx
        val deltaCy = CENTRE - frameCy
        val scaleRatio = publishedZoomRatio(frame.target)

        val candidate = rawVerb(frame, deltaCx, deltaCy)

        // An "aligned" frame is simply a frame that matched no correction rule.
        // Both streaks are maintained every frame so that the aligned latch can be
        // entered and left on consecutive-frame counts alone.
        if (candidate == GuidanceVerb.HOLD_STILL) {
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
            // who has visibly drifted would be a lie.
            aligned = false
            pendingVerb = null
            return emit(candidate, blended, deltaCx, deltaCy, scaleRatio)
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

        return emitGated(candidate, nowMs, blended, deltaCx, deltaCy, scaleRatio)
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
    }

    /**
     * The raw, un-stabilised decision for one frame, in priority order.
     *
     * Exposure is checked first because a blown or crushed shot is unrecoverable
     * whatever the framing; horizon levelling comes next because a tilted frame ruins a
     * technically perfect composition. Framing follows: the only thing the user still
     * has to do is walk the frame to the centre.
     */
    private fun rawVerb(
        frame: GuidanceFrame,
        deltaCx: Float,
        deltaCy: Float
    ): GuidanceVerb {
        if (frame.clippedHighlights > CLIP_HIGHLIGHT_LIMIT) {
            return GuidanceVerb.REDUCE_EXPOSURE
        }
        if (frame.clippedShadows > CLIP_SHADOW_LIMIT) {
            return GuidanceVerb.INCREASE_EXPOSURE
        }
        if (abs(frame.rollDegrees) > ROLL_LIMIT_DEGREES) {
            return GuidanceVerb.LEVEL_HORIZON
        }
        // Positive deltaCx means the frame is left of the viewfinder centre and the
        // scene must travel right, so the verb names rightward scene travel:
        // MOVE_RIGHT. The phone itself moves the other way; see the class KDoc.
        if (deltaCx > POSITION_TOLERANCE) {
            return GuidanceVerb.MOVE_RIGHT
        }
        if (deltaCx < -POSITION_TOLERANCE) {
            return GuidanceVerb.MOVE_LEFT
        }
        // Positive deltaCy means the frame is above the centre and the scene must
        // travel down: MOVE_DOWN.
        if (deltaCy > POSITION_TOLERANCE) {
            return GuidanceVerb.MOVE_DOWN
        }
        if (deltaCy < -POSITION_TOLERANCE) {
            return GuidanceVerb.MOVE_UP
        }
        return GuidanceVerb.HOLD_STILL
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
        return state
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

        /** Weight given to the newest frame by the EMA. 0.35 damps without lagging badly. */
        private const val EMA_ALPHA = 0.35f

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
