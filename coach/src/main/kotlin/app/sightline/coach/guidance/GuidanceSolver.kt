package app.sightline.coach.guidance

import kotlin.math.abs

/**
 * Turns a stream of [GuidanceFrame]s into ONE stabilised [GuidanceVerb].
 *
 * This is the product wedge: the user points the camera, and the app says one
 * decisive thing until it is fixed. Four properties matter more than raw
 * accuracy, and each one is bought with an explicit rule:
 *
 * 1. **Only measured, never guessed.** A frame is validated BEFORE anything is
 *    smoothed or computed. A subject box the detector no longer really has, a
 *    target box the solver cannot measure against, or any non-finite scalar
 *    makes the whole frame unusable: no measurement is taken from it, all
 *    history is dropped, and [GuidanceVerb.SUBJECT_LOST] is emitted so the UI
 *    can ask the user to re-aim. Nothing that is not a number is ever
 *    published.
 * 2. **Decisive, never jittery.** The subject box is smoothed with an
 *    exponential moving average (alpha 0.35) before any decision is taken, and
 *    a new correction verb has to hold for 250 ms before it is shown. A single
 *    noisy detector frame therefore cannot flip the instruction. The window is
 *    applied to the correction verbs; [GuidanceVerb.ALIGNED] has its own
 *    frame-count hysteresis instead, and the paths that bypass the window
 *    entirely (first frame of a session, entering and leaving the aligned
 *    latch, a lost subject) are listed under "Persistence exceptions" below.
 * 3. **Consistent.** The verb and the deltas published with it always come from
 *    the same frame, even while a verb is held for its window. See the
 *    invariant on [GuidanceState].
 * 4. **Deterministic.** All time comes from the injected [clock]; this class
 *    never reads the wall clock itself, so tests drive it with a fake clock.
 *    Readings are forced monotonic (see [monotonicNowMs]) because the
 *    persistence gate is a difference of two timestamps and a clock that stands
 *    still or steps backwards would otherwise stall it.
 *
 * The solver is stateful and not thread safe. Create one per capture session
 * and call [reset] when the session ends or the target changes.
 *
 * ## Priority order (first match wins)
 *
 * 1. `clippedHighlights > 0.05` -> [GuidanceVerb.REDUCE_EXPOSURE]
 * 2. `clippedShadows > 0.20` -> [GuidanceVerb.INCREASE_EXPOSURE]
 * 3. `abs(rollDegrees) > 1.5` -> [GuidanceVerb.LEVEL_HORIZON]
 * 4. the subject is CLIPPED by a frame edge and its measured size is outside the
 *    dead band -> [GuidanceVerb.STEP_BACK]. No zoom verb is ever emitted for a
 *    clipped subject, in either direction; see [sizeVerdict] for why the lens
 *    cannot fix it and why the answer is the user's feet.
 * 5. `scaleRatio > 1.25` -> [GuidanceVerb.ZOOM_IN] if a zoom lens is available and
 *    has not been proven ineffective for this target, else [GuidanceVerb.STEP_CLOSER]
 * 6. `scaleRatio < 0.80` -> [GuidanceVerb.ZOOM_OUT] if a zoom lens is available and
 *    has not been proven ineffective for this target, else [GuidanceVerb.STEP_BACK]
 *
 * `scaleRatio` in rules 5 and 6 is NOT the height ratio on its own: see
 * [sizeVerdict]. A subject that already covers the target on the width axis, or a
 * zoom the lens has already failed to deliver, cannot produce a zoom verb at all,
 * and a subject clipped by a frame edge never can.
 * 7. `deltaCx > 0.07` -> [GuidanceVerb.MOVE_RIGHT], `deltaCx < -0.07` ->
 *    [GuidanceVerb.MOVE_LEFT]
 * 8. `deltaCy > 0.07` -> [GuidanceVerb.MOVE_DOWN], `deltaCy < -0.07` ->
 *    [GuidanceVerb.MOVE_UP]
 * 9. otherwise [GuidanceVerb.HOLD_STILL], promoted to [GuidanceVerb.ALIGNED]
 *    after five consecutive correct frames, and dropped after three bad ones.
 *
 * Rule 0, before all of the above: an unusable frame is
 * [GuidanceVerb.SUBJECT_LOST].
 *
 * ## What ALIGNED means (the answer to the question the bracket asks)
 *
 * [GuidanceVerb.ALIGNED] means THE SUBJECT'S BOX IS INSIDE THE TARGET'S BOX, and
 * never the other way round. Precisely, both of these must hold on the smoothed
 * box:
 *
 *  - `abs(target.cx - subject.cx) <= 0.07` and `abs(target.cy - subject.cy) <= 0.07`
 *    of the frame (the dead band, [POSITION_TOLERANCE]); and
 *  - `0.80 <= target.height / subject.height <= 1.25`, and the same on the width
 *    axis whenever the width is the axis that decides (see [sizeVerdict]).
 *
 * WHY "the subject inside the target" and not "the target inside the subject":
 * the target is the composition the scorer chose, and it is chosen only if it can
 * hold the subject - `FrameScorer` rejects or expands any crop that cannot, so
 * `target` is always at least as large as `subject` on the axis that matters. A
 * target that the subject overflows is a target the subject can never satisfy: it
 * would mean "become smaller than the box you are already larger than", which no
 * pan, tilt or zoom can do, and which is exactly the state the recorded session was
 * stuck in (a 0.48-wide subject against a 0.35-wide target) for its whole 92
 * seconds. Alignment is therefore defined as containment, and the dead band is how
 * much measurement noise - not how much geometry - containment tolerates.
 *
 * The size band is one-sided in practice: a subject up to 25% SMALLER than the
 * target is still aligned (the target is the composition, and a subject that does
 * not quite fill it is still composed inside it), while a subject more than 25%
 * LARGER is not, because that is a subject overflowing its target and the answer is
 * a step back, not a shrug. The two frame counts below are what turn "aligned" from
 * a per-frame reading into a state the shutter can trust.
 *
 * ## Persistence exceptions (where the 250 ms window does not apply)
 *
 * The window protects an instruction that is already on screen. There is
 * nothing to protect in these four cases, so the solver speaks immediately:
 * the first verb of a session, entering [GuidanceVerb.ALIGNED], leaving it
 * (the latch is already held by its own frame counts), and a lost subject
 * (there is no measurement worth delaying, and history is dropped anyway).
 *
 * ## Direction convention (the sign question)
 *
 * Moving the phone RIGHT makes the subject drift LEFT in the frame, because the
 * camera sweeps past the subject. That inversion is real and is resolved here
 * as follows:
 *
 * `deltaCx = target.cx - subject.cx`. A subject to the LEFT of its target gives
 * a POSITIVE `deltaCx`, and the subject must travel RIGHT inside the frame to
 * reach the target. The emitted verb names the direction of that SUBJECT
 * TRAVEL, so `deltaCx > 0` emits [GuidanceVerb.MOVE_RIGHT]. Vertically the same
 * rule applies: a subject ABOVE its target gives a positive `deltaCy` and emits
 * [GuidanceVerb.MOVE_DOWN], because the subject has to move down in frame.
 *
 * The physical action behind [GuidanceVerb.MOVE_RIGHT] is therefore "pan the
 * phone LEFT", and behind [GuidanceVerb.MOVE_DOWN] it is "tilt the phone UP".
 * The solver does not emit phone motion, because one vocabulary on both axes
 * means a renderer never has to remember an inversion; the translation belongs
 * to the UI layer (see the warning on [GuidanceVerb]). A UI that draws the verb
 * as phone motion drives the error up monotonically, which is why the
 * distinction is written down twice, here and on the enum.
 *
 * @param zoomAvailable whether the current capture session can actually change
 *   focal length. When it cannot, the solver never asks for a zoom it cannot
 *   perform and offers the physically honest alternative (walk closer/back).
 * @param clock time source in milliseconds, injected for deterministic tests.
 */
class GuidanceSolver(
    private val zoomAvailable: Boolean,
    private val clock: () -> Long = { System.currentTimeMillis() }
) {

    /** Smoothed subject box, or null before the first frame / after [reset]. */
    private var smoothed: NormRect? = null

    /**
     * The last state actually emitted, or null before the first frame.
     *
     * WHY the whole state and not just the verb: a held verb has to republish
     * the measurements of the frame it came from (see the invariant on
     * [GuidanceState]), so the snapshot is kept whole.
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
     * True once [GuidanceVerb.HOLD_STILL] has been shown since the last
     * correction.
     *
     * WHY: entering [GuidanceVerb.ALIGNED] straight from a correction skipped
     * the "steady" state completely, so the user saw an arrow telling them to
     * move until the instant the badge claimed the shot was already perfect,
     * with no frame in between saying "that is it, hold there". The latch now
     * requires that the solver has said HOLD_STILL at least once on the way in,
     * which costs one preview tick and removes the unexplained jump.
     */
    private var holdStillShown: Boolean = false

    /**
     * Last timestamp returned by [monotonicNowMs], or null before the first
     * frame / after [reset].
     */
    private var lastNowMs: Long? = null

    /**
     * The ratio the size rule measured on the most recent frame.
     *
     * Kept so that a lens confirmation arriving between two frames can be aged
     * against the measurement it was asked to change: without it the solver would
     * have no "before" to compare a post-zoom measurement against, and the
     * convergence rule in [trackZoomProgress] would have nothing to detect.
     */
    private var lastSizeRatio: Float = NEUTRAL_SCALE_RATIO

    /**
     * The zoom command the lens is believed to have carried out, and the ratio
     * that motivated it.
     *
     * WHY this exists: a zoom ratio is only a request. On a subject that is
     * clipped by the frame edge - or on any subject whose normalised box cannot
     * grow because the crop already ends where the frame does - the lens can move
     * all the way to its ceiling and leave the measurement exactly where it was.
     * The solver then asked for more zoom on the next frame, and again, until the
     * lens ran out of range and the instruction was abandoned: the observed
     * runaway. Comparing the ratio measured AFTER the lens reports a new ratio
     * against the ratio that motivated the command is the only way to tell "the
     * lens is working, give it time" from "zooming cannot fix this scene".
     */
    private var zoomProbe: ZoomProbe? = null

    /**
     * True once a zoom-in has been applied and the measurement did not move.
     *
     * WHY a latch and not a per-frame check: the conclusion is a property of the
     * scene and the lens, not of one frame. Once zooming has been proven not to
     * change the measured size, asking again is guaranteed to be futile for the
     * rest of this target, and re-asking is exactly what drove the lens to its
     * ceiling. [reset] clears it, because a new target is a new scene.
     */
    private var zoomInIneffective: Boolean = false

    /** The zoom-out counterpart of [zoomInIneffective]. */
    private var zoomOutIneffective: Boolean = false

    /**
     * The current smoothed subject box, or null before the first frame.
     *
     * Exposed for diagnostics and overlays: this is the LIVE rectangle the
     * decisions are made from, not the raw detector output. It is deliberately
     * not the same thing as [GuidanceState.smoothedSubject], which describes
     * the frame the emitted verb came from and can therefore be older.
     */
    val smoothedSubject: NormRect?
        get() = smoothed

    /**
     * Feeds one frame and returns the stabilised instruction for it.
     *
     * Safe to call for every preview frame; a degenerate, non-finite or
     * out-of-range subject box does not throw and does not corrupt the history.
     */
    fun next(frame: GuidanceFrame): GuidanceState {
        val nowMs = monotonicNowMs()

        // VALIDATION COMES BEFORE SMOOTHING. This ordering is the whole fix for
        // the lost-subject blocker: an exponential average of a previous good
        // box and a zero-area box is itself a perfectly valid rectangle, so
        // validating the average could never see that the subject was gone. The
        // raw box is the only place the loss is visible.
        if (!frame.isUsable()) {
            return dropHistoryAndReportLost(frame.subject)
        }

        // The first frame seeds the average outright; there is nothing to
        // average against yet. Both operands are valid here, and an EMA with
        // alpha in (0, 1] of two valid boxes is valid, so no second guard is
        // needed downstream.
        val previous = smoothed
        val blended = if (previous == null) {
            frame.subject
        } else {
            previous.lerpTowards(frame.subject, EMA_ALPHA)
        }
        smoothed = blended

        val deltaCx = frame.target.cx - blended.cx
        val deltaCy = frame.target.cy - blended.cy
        val size = sizeVerdict(blended, frame.target)
        val scaleRatio = size.ratio
        trackZoomProgress(size)

        val candidate = rawVerb(frame, deltaCx, deltaCy, size)

        // An "aligned" frame is simply a frame that matched no correction rule.
        // Both streaks are maintained every frame so that the aligned latch can
        // be entered and left on consecutive-frame counts alone.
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
            // Asymmetric hysteresis: it takes ALIGNED_ENTER_FRAMES good frames
            // to earn "aligned" but only ALIGNED_EXIT_FRAMES bad ones to lose
            // it, so the badge does not flicker at the edge of tolerance. While
            // the latch tolerates a bad frame or two it republishes the snapshot
            // of the last good frame, so the deltas never say "far off" next to
            // a verb that says "aligned".
            if (badStreak < ALIGNED_EXIT_FRAMES) {
                return holdOver(GuidanceVerb.ALIGNED, blended, deltaCx, deltaCy, scaleRatio)
            }
            // Leaving the aligned state is decisive: the correction is shown on
            // the same frame the latch drops, because continuing to display
            // "aligned" to a user who has visibly drifted would be a lie.
            aligned = false
            pendingVerb = null
            return emit(candidate, blended, deltaCx, deltaCy, scaleRatio)
        }

        // ALIGNED has its own explicit frame-count hysteresis, so it is not also
        // held behind the millisecond persistence gate; that gate exists to damp
        // the chattering correction verbs. It does, however, have to be preceded
        // by at least one HOLD_STILL (see [holdStillShown]); until then the
        // frame falls through to the gate as the steady state.
        if (alignedStreak >= ALIGNED_ENTER_FRAMES && holdStillShown) {
            aligned = true
            pendingVerb = null
            return emit(GuidanceVerb.ALIGNED, blended, deltaCx, deltaCy, scaleRatio)
        }

        return emitGated(candidate, nowMs, blended, deltaCx, deltaCy, scaleRatio)
    }

    /**
     * Forgets every piece of history: the smoothing average, the emitted state,
     * the pending candidate, both alignment streaks and the clock reference.
     *
     * WHY: the target box changes when the user picks a different composition,
     * and leftover smoothing from the previous shot would drag the new
     * instruction in the wrong direction for a few frames. The clock reference
     * is dropped too, because a new session must be free to start from any
     * timestamp without being clamped forward to the previous session's last
     * reading.
     */
    fun reset() {
        smoothed = null
        lastState = null
        pendingVerb = null
        pendingSinceMs = 0L
        alignedStreak = 0
        badStreak = 0
        aligned = false
        holdStillShown = false
        lastNowMs = null
        zoomProbe = null
        zoomInIneffective = false
        zoomOutIneffective = false
        lastSizeRatio = NEUTRAL_SCALE_RATIO
    }

    /**
     * Tells the solver that the lens has carried out a zoom command.
     *
     * Called by the owner of the lens (the controller) when the device reports the
     * ratio it actually applied, because only the controller sees that callback.
     * The solver needs it to start measuring whether the zoom changed anything:
     * see [trackZoomProgress]. A call with no zoom outstanding is ignored, so a
     * presenter that reports the ratio on every frame - which a real camera does,
     * since `zoomState` is polled - cannot fabricate a probe.
     */
    fun onZoomApplied() {
        val probe = zoomProbe ?: return
        probe.ratioAtApply = lastSizeRatio
        probe.framesSinceApply = 0
        probe.applied = true
    }

    /**
     * The size error for this frame, on both axes, as one ratio and one direction.
     *
     * WHY NOT `target.height / subject.height`, which is what this used to be: a
     * height-only comparison is blind to the width, and the case that exposed it is
     * a subject clipped by two frame edges. The detector reported
     * `(0.000, 0.380)-(0.483, 1.000)` against a target of `(0.31, 0.00, 0.66, 0.84)`
     * - 48% of the frame wide against a 35%-wide target, i.e. already wider than
     * the box it is being compared with - and 62% tall against 84%, because the
     * bottom of the box is the frame edge and not the subject. Height alone
     * therefore said "1.35x too small, zoom in" and the solver zoomed to the 10x
     * ceiling on a subject that already covered its target. Zooming in also cannot
     * ever fix a height clipped by the frame: the box stays pinned to the edge, so
     * the ratio never converges and every step asks for another.
     *
     * The rule now reads both axes, each against the tolerances the solver already
     * uses for "the right size":
     *
     * - zoom in only when the subject is too SHORT **and** not already too wide.
     *   A subject that is a quarter wider than its target is covering it; growing
     *   it further moves the width away from the target, and no single zoom ratio
     *   can satisfy both axes at once.
     * - zoom out only when the subject is too TALL **and** not already too narrow,
     *   by the same argument in the other direction.
     * - anything else is inside the dead band, and reports the height ratio it
     *   measured, so the verb rule cannot pre-empt a position or exposure
     *   instruction while the controller's own, separately configurable, zoom
     *   trigger still sees the honest size.
     * - the one exception is the aspect mismatch: a subject that is too short AND
     *   too wide (or too tall and too narrow) cannot be brought closer to the target
     *   by any single ratio - zooming in would fix the height and break the width,
     *   and zooming out the reverse - so no honest ratio exists and the neutral one
     *   is published. That is the case the recorded session hit, and it is what makes
     *   a subject that already covers its target report a size the zoom cannot act on
     *   instead of the 1.35x that drove the lens to its ceiling.
     *
     * The published ratio is therefore the height ratio whenever the height axis is
     * the one that decides the answer, which is every case except the aspect
     * mismatch.
     *
     * ## A clipped subject gets STEP_BACK, and never a zoom
     *
     * A subject whose box is pinned to a frame edge has been cut off by the frame,
     * so the number this function measures for it is a LOWER BOUND and not a
     * measurement: the part that continues past the edge was never in the buffer.
     * Two consequences, and this function is the only place that can act on either:
     *
     * - No honest ratio exists, so the neutral one is published. Reporting the
     *   height ratio of a clipped box is what asked a 10x lens for "more reach" on a
     *   subject that already filled the frame, four times in a row, in the recorded
     *   session: `0.84 / 0.62 = 1.35` from a box whose bottom was the frame edge and
     *   not the subject's bottom at all.
     * - Moving the phone cannot make a clipped subject smaller, and neither can
     *   zooming: zooming IN grows it further out of frame, and zooming OUT does
     *   shrink it, but the app cannot know by how much, because it does not know how
     *   much of the subject is off-frame. A ratio it cannot compute is not advice it
     *   may give. The only action that shrinks a clipped subject predictably is the
     *   user physically stepping back, which is [GuidanceVerb.STEP_BACK].
     *
     * So a clipped subject that is ALSO the wrong size produces
     * [STEP_BACK_DIRECTION], and `rawVerb` turns that into [GuidanceVerb.STEP_BACK]
     * ahead of every zoom rule. A clipped subject whose visible size is already
     * inside the dead band is not sent back - it is only misplaced, and panning or
     * tilting can put it where the target wants it.
     *
     * WHY an axis pinned at BOTH ends is not clipped: a box that spans the whole axis
     * (left `0.0` and right `1.0`) has the frame's own edge as its own edge - nothing
     * is cut off, the subject is simply larger than the frame - and there zooming out
     * does genuinely shrink it. Only an axis pinned at ONE end is cut off.
     *
     * @param subject the smoothed subject box for this frame.
     * @param target the box the subject should occupy.
     * @return the ratio to publish and the direction the lens would have to move,
     *   `0` when the size is inside the dead band or the subject is clipped,
     *   [STEP_BACK_DIRECTION] when a clipped subject must be walked away from.
     */
    private fun sizeVerdict(subject: NormRect, target: NormRect): SizeVerdict {
        if (subject.width < NormRect.MIN_EXTENT || subject.height < NormRect.MIN_EXTENT) {
            return SizeVerdict(NEUTRAL_SCALE_RATIO, NO_ZOOM_DIRECTION)
        }
        val widthRatio = target.width / subject.width
        val heightRatio = target.height / subject.height
        if (!widthRatio.isFinite() || !heightRatio.isFinite()) {
            return SizeVerdict(NEUTRAL_SCALE_RATIO, NO_ZOOM_DIRECTION)
        }
        val clippedVertically = isClippedAtOneEnd(subject.top, subject.bottom)
        val clippedHorizontally = isClippedAtOneEnd(subject.left, subject.right)
        if (clippedVertically || clippedHorizontally) {
            val verticalOff = heightRatio > SCALE_IN_LIMIT || heightRatio < SCALE_OUT_LIMIT
            val horizontalOff = widthRatio > SCALE_IN_LIMIT || widthRatio < SCALE_OUT_LIMIT
            val wantsStepBack =
                (clippedVertically && verticalOff) || (clippedHorizontally && horizontalOff)
            val direction = if (wantsStepBack) STEP_BACK_DIRECTION else NO_ZOOM_DIRECTION
            return SizeVerdict(NEUTRAL_SCALE_RATIO, direction)
        }
        val tooShort = heightRatio > SCALE_IN_LIMIT
        val tooTall = heightRatio < SCALE_OUT_LIMIT
        val tooWide = widthRatio < SCALE_OUT_LIMIT
        val tooNarrow = widthRatio > SCALE_IN_LIMIT
        if (tooShort && !tooWide) return SizeVerdict(heightRatio, ZOOM_IN_DIRECTION)
        if (tooTall && !tooNarrow) return SizeVerdict(heightRatio, ZOOM_OUT_DIRECTION)
        if (!tooShort && !tooTall) return SizeVerdict(heightRatio, NO_ZOOM_DIRECTION)
        // The height wants a zoom and the width wants the opposite one: an aspect
        // mismatch no lens setting can resolve.
        return SizeVerdict(NEUTRAL_SCALE_RATIO, NO_ZOOM_DIRECTION)
    }

    /**
     * True when the span [start]..[end] is pinned to a frame edge at exactly one end.
     *
     * Both ends pinned is a full axis, not a clipped one - see [sizeVerdict] - and
     * neither end pinned is an ordinary box.
     */
    private fun isClippedAtOneEnd(start: Float, end: Float): Boolean {
        val atStart = start <= CLIP_EDGE_TOLERANCE
        val atEnd = end >= 1f - CLIP_EDGE_TOLERANCE
        return atStart != atEnd
    }

    /**
     * Watches whether an applied zoom is actually changing the measured size, and
     * latches the direction off when it is not.
     *
     * HOW A NON-CONVERGING ZOOM IS DETECTED: the probe records the ratio that
     * motivated a zoom command. When the lens reports a new ratio
     * ([onZoomApplied]) the probe is marked applied and its frame counter restarts;
     * after [ZOOM_PROBE_FRAMES] frames - long enough for the exponential average to
     * catch up with a scene that really did change - the ratio measured now is
     * compared with the ratio recorded at apply time. A lens step of at least 1.25x
     * moves that ratio by 25% or more; a measurement that has moved by less than
     * [ZOOM_CONVERGENCE_EPSILON] means the lens moved and the picture did not, so
     * the direction is latched off for the rest of this target.
     *
     * WHY frames and not milliseconds: the average is per frame, so the number of
     * frames is what decides whether the measurement has caught up, whatever the
     * frame rate.
     *
     * @param verdict this frame's size verdict.
     */
    private fun trackZoomProgress(verdict: SizeVerdict) {
        lastSizeRatio = verdict.ratio
        val probe = zoomProbe
        if (verdict.direction == NO_ZOOM_DIRECTION || verdict.direction == STEP_BACK_DIRECTION) {
            // Nothing wants a zoom any more: whatever was outstanding is settled. A
            // step-back is included because no lens move was asked for, so there is
            // nothing to measure the lens against - see [sizeVerdict].
            zoomProbe = null
            return
        }
        if (probe == null || probe.direction != verdict.direction) {
            zoomProbe = ZoomProbe(direction = verdict.direction, ratioAtApply = verdict.ratio)
            return
        }
        if (!probe.applied) return
        probe.framesSinceApply += 1
        if (probe.framesSinceApply < ZOOM_PROBE_FRAMES) return
        val moved = if (probe.direction == ZOOM_IN_DIRECTION) {
            verdict.ratio <= probe.ratioAtApply - ZOOM_CONVERGENCE_EPSILON
        } else {
            verdict.ratio >= probe.ratioAtApply + ZOOM_CONVERGENCE_EPSILON
        }
        if (!moved) {
            if (probe.direction == ZOOM_IN_DIRECTION) {
                zoomInIneffective = true
            } else {
                zoomOutIneffective = true
            }
        }
        zoomProbe = null
    }

    /**
     * Returns [nowMs] forced to be strictly greater than the previous reading.
     *
     * WHY the solver cannot trust the clock it is given: the persistence gate is
     * a subtraction of two readings, so it needs time to move forward. The
     * default source is a wall clock, and Android's wall clock is adjusted by
     * the network, by the user and by timezone changes, so it can stand still
     * or step backwards. A frozen reading left the pending candidate waiting
     * forever, and a backwards step made the elapsed time negative and froze
     * whatever verb was already on screen for the whole duration of the jump.
     *
     * A repeated reading therefore counts as one millisecond later, and a
     * reading earlier than the last one is treated as the same kind of stall
     * (clamped forward, never accepted). The effect is that time as the solver
     * sees it never runs backwards, so the worst case of a broken clock is a
     * slow gate (one virtual millisecond per frame) instead of a permanently
     * stuck instruction.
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
     * WHY history is cleared rather than kept: the average, the pending verb and
     * both streaks all describe a subject that is no longer in frame. Keeping
     * them would average the next real detection against a ghost box and drag
     * the first correction after recovery in a direction the user has already
     * left behind.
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
     * A merely degenerate box is published as it arrived, because it is finite
     * and tells the caller the truth. A box with a `NaN` or infinite corner is
     * replaced by a zero-area placeholder: it carries no information either way,
     * and a non-finite rectangle would poison any consumer that builds a matrix
     * or a layout from it.
     */
    private fun publishableSubject(rawSubject: NormRect): NormRect =
        if (rawSubject.hasFiniteCorners()) rawSubject else NO_SUBJECT_PLACEHOLDER

    /**
     * True when the frame carries a measurement the solver is willing to use.
     *
     * Every scalar is checked, not just the geometry, because the rules compare
     * them with `>`: a `NaN` roll, highlight or shadow fraction makes every one
     * of those comparisons false, which silently classified a broken frame as
     * perfectly framed. A target box is validated exactly like the subject box,
     * because the solver divides by its height and subtracts its centre; a
     * zero-height target used to produce a ratio of `0.0` and a confident
     * [GuidanceVerb.ZOOM_OUT] on the strength of a box that has no height.
     */
    private fun GuidanceFrame.isUsable(): Boolean =
        subject.isValid() &&
            target.isValid() &&
            rollDegrees.isFinite() &&
            clippedHighlights.isFinite() &&
            clippedShadows.isFinite()

    /**
     * Applies the millisecond persistence gate to a non-aligned candidate.
     *
     * A candidate replaces the current verb only after it has been observed
     * continuously for the 250 ms persistence window. Until then the previous
     * verb keeps being emitted, which is what makes a one-frame detector glitch
     * invisible, and it keeps its own measurements while it does so.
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

        // Nothing emitted yet: say the true thing immediately. There is no
        // previous instruction to protect, and delaying the first hint would
        // make a working solver look broken.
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
            // A different candidate arrived: the old one never persisted and its
            // window restarts from now.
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
     * Re-states [verb] with the measurements it was originally emitted with.
     *
     * WHY not this frame's numbers: the verb being shown is a claim about a
     * frame that is up to 250 ms old, and the numbers published beside it have
     * to be the ones that support it. Pairing the held verb with fresh deltas
     * produced states like `MOVE_RIGHT` next to a negative `deltaCx`, which is
     * two opposite instructions in one object and makes a closed loop overshoot.
     *
     * The fallback covers the case where the held verb is not the one already on
     * screen (or nothing has been emitted yet): then there is no matching
     * snapshot to re-state and this frame's own numbers are the honest ones.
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
     * The raw, un-stabilised decision for one frame, in priority order.
     *
     * Exposure is checked first because a blown or crushed shot is unrecoverable
     * whatever the framing; horizon levelling comes next because a tilted frame
     * ruins a technically perfect composition. Framing and distance follow.
     */
    private fun rawVerb(
        frame: GuidanceFrame,
        deltaCx: Float,
        deltaCy: Float,
        size: SizeVerdict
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
        // A clipped subject is walked away from before any zoom rule is consulted:
        // the lens cannot change how much of the subject the frame cuts off, and the
        // user's distance is the only thing that can. See [sizeVerdict].
        if (size.direction == STEP_BACK_DIRECTION) {
            return GuidanceVerb.STEP_BACK
        }
        if (size.ratio > SCALE_IN_LIMIT) {
            return if (zoomAvailable && !zoomInIneffective) {
                GuidanceVerb.ZOOM_IN
            } else {
                GuidanceVerb.STEP_CLOSER
            }
        }
        if (size.ratio < SCALE_OUT_LIMIT) {
            return if (zoomAvailable && !zoomOutIneffective) {
                GuidanceVerb.ZOOM_OUT
            } else {
                GuidanceVerb.STEP_BACK
            }
        }
        // Positive deltaCx means the subject is left of its target and must
        // travel right, so the verb names rightward subject travel: MOVE_RIGHT.
        // The phone itself moves the other way; see the class KDoc.
        if (deltaCx > POSITION_TOLERANCE) {
            return GuidanceVerb.MOVE_RIGHT
        }
        if (deltaCx < -POSITION_TOLERANCE) {
            return GuidanceVerb.MOVE_LEFT
        }
        // Positive deltaCy means the subject is above its target and must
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
     * Records [verb] as the emitted verb and builds the state for this frame.
     *
     * `changedThisFrame` is derived from the previous emission, so a verb that
     * is merely re-stated never reports a change.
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
            changedThisFrame = changed
        )
        lastState = state
        holdStillShown = verb == GuidanceVerb.HOLD_STILL
        return state
    }

    private companion object {
        /** Weight given to the newest frame by the EMA. 0.35 damps without lagging badly. */
        const val EMA_ALPHA = 0.35f

        /** How long a new correction verb must hold before it is shown. */
        const val VERB_PERSIST_MS = 250L

        /** Consecutive correct frames needed to enter the aligned latch. */
        const val ALIGNED_ENTER_FRAMES = 5

        /** Consecutive bad frames needed to leave the aligned latch. */
        const val ALIGNED_EXIT_FRAMES = 3

        const val CLIP_HIGHLIGHT_LIMIT = 0.05f
        const val CLIP_SHADOW_LIMIT = 0.20f
        const val ROLL_LIMIT_DEGREES = 1.5f
        const val SCALE_IN_LIMIT = 1.25f
        const val SCALE_OUT_LIMIT = 0.80f
        const val POSITION_TOLERANCE = 0.07f

        /** Reported when no honest zoom ratio exists (no usable measurement). */
        const val NEUTRAL_SCALE_RATIO = 1f

        /**
         * Sign of a zoom-in request, as carried in [SizeVerdict.direction].
         *
         * The same signs the controller uses for its own refusal bookkeeping, so a
         * direction can be compared across the two without a translation table.
         */
        const val ZOOM_IN_DIRECTION = 1

        /** Sign of a zoom-out request, as carried in [SizeVerdict.direction]. */
        const val ZOOM_OUT_DIRECTION = -1

        /**
         * No direction: the size is inside the dead band and no lens move is wanted.
         *
         * WHY zero rather than a nullable direction: the verdict is read on every
         * frame and compared with `==`, and a nullable field would make the common
         * case - no zoom needed - the one that needs the extra branch everywhere.
         */
        const val NO_ZOOM_DIRECTION = 0

        /**
         * Sign of a step-back request, as carried in [SizeVerdict.direction].
         *
         * WHY a direction of its own rather than [ZOOM_OUT_DIRECTION]: the lens is not
         * being asked to move at all, and the two must stay distinguishable - a
         * step-back mistaken for a zoom-out would let [trackZoomProgress] judge a lens
         * that was never asked to do anything, and the controller's own refusal
         * bookkeeping keys on the zoom directions. A distinct value makes both
         * mistakes unrepresentable rather than merely unlikely.
         */
        const val STEP_BACK_DIRECTION = 2

        /**
         * How close to a frame edge a subject box must be to count as pinned to it.
         *
         * WHY 0.005: the detector's box for a subject leaving the frame ends exactly ON
         * the boundary - the recorded trace shows `0.000` and `1.000`, not `0.004` - and
         * the mapping layer clips anything that overhangs. Half a percent of the frame is
         * about five pixels at 960 wide: comfortably above float noise and a pixel or two
         * of box jitter, and far below any gap a user would call "not touching".
         */
        const val CLIP_EDGE_TOLERANCE = 0.005f

        /**
         * Frames to wait after the lens reports a new ratio before judging it.
         *
         * WHY ten: the subject box is an exponential average with alpha 0.35, so
         * after ten frames only `0.65^10` - about 1.3% - of the old box is left. A
         * scene that really did change has therefore fully arrived by then, and a
         * scene that did not change cannot look as though it had. Judging earlier
         * would mistake the average's own lag for a lens that failed.
         */
        const val ZOOM_PROBE_FRAMES = 10

        /**
         * Smallest change in the measured ratio that counts as "the zoom worked".
         *
         * WHY 0.02: the smallest step the controller issues is 1.25x, which moves a
         * ratio by at least 20%, and the tolerance has to sit far below that while
         * staying above float noise and above the residual lag of the average. Two
         * percent is two orders of magnitude above the noise and ten times below the
         * smallest real step.
         */
        const val ZOOM_CONVERGENCE_EPSILON = 0.02f

        /** Finite, zero-area stand-in published when the subject box is not a number. */
        val NO_SUBJECT_PLACEHOLDER = NormRect(left = 0f, top = 0f, right = 0f, bottom = 0f)
    }

    /**
     * This frame's size error: the ratio to publish, and the direction the lens
     * would have to move to fix it.
     *
     * @property ratio the height ratio this frame measured, or `1.0` when the two
     *   axes disagree, or when the subject is clipped by a frame edge and no ratio
     *   describes it.
     * @property direction [ZOOM_IN_DIRECTION], [ZOOM_OUT_DIRECTION],
     *   [STEP_BACK_DIRECTION] or [NO_ZOOM_DIRECTION].
     */
    private data class SizeVerdict(val ratio: Float, val direction: Int)

    /**
     * One zoom command the lens is believed to have carried out.
     *
     * Mutable on purpose: it is a short-lived record of one command, updated once
     * per frame, and allocating a new one per frame would put an object on the
     * analysis path for no benefit.
     *
     * @property direction which way the lens was asked to move.
     * @property ratioAtApply the measured ratio when the lens confirmed the move.
     * @property framesSinceApply frames measured since that confirmation.
     * @property applied true once the lens has reported the new ratio.
     */
    private class ZoomProbe(
        val direction: Int,
        var ratioAtApply: Float,
        var framesSinceApply: Int = 0,
        var applied: Boolean = false
    )
}
