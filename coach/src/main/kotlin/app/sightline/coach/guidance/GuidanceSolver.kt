package app.sightline.coach.guidance

import kotlin.math.abs

/**
 * Turns a stream of [GuidanceFrame]s into ONE stabilised [GuidanceVerb].
 *
 * This is the product wedge: the user points the camera, and the app says one
 * decisive thing until it is fixed. Three properties matter more than raw
 * accuracy, and each one is bought with an explicit rule:
 *
 * 1. **Decisive, never jittery.** The subject box is smoothed with an
 *    exponential moving average (alpha 0.35) before any decision is taken, and
 *    a new verb has to hold for 250 ms before it is shown. A single
 *    noisy detector frame therefore cannot flip the instruction.
 * 2. **Never lies.** Nothing is emitted that the geometry does not support, and
 *    the only verb allowed to arrive late is a new correction: the very first
 *    instruction of a session is emitted immediately, because there is no
 *    earlier instruction to protect and staying silent would look broken.
 * 3. **Deterministic.** All time comes from the injected [clock]; this class
 *    never calls `System.currentTimeMillis()` itself, so tests drive it with a
 *    fake clock.
 *
 * The solver is stateful and not thread safe. Create one per capture session
 * and call [reset] when the session ends or the target changes.
 *
 * ## Priority order (first match wins)
 *
 * 1. `clippedHighlights > 0.05` -> [GuidanceVerb.REDUCE_EXPOSURE]
 * 2. `clippedShadows > 0.20` -> [GuidanceVerb.INCREASE_EXPOSURE]
 * 3. `abs(rollDegrees) > 1.5` -> [GuidanceVerb.LEVEL_HORIZON]
 * 4. `scaleRatio > 1.25` -> [GuidanceVerb.ZOOM_IN] if a zoom lens is available,
 *    else [GuidanceVerb.STEP_CLOSER]
 * 5. `scaleRatio < 0.80` -> [GuidanceVerb.ZOOM_OUT] if a zoom lens is available,
 *    else [GuidanceVerb.STEP_BACK]
 * 6. `deltaCx > 0.07` -> [GuidanceVerb.MOVE_RIGHT], `deltaCx < -0.07` ->
 *    [GuidanceVerb.MOVE_LEFT]
 * 7. `deltaCy > 0.07` -> [GuidanceVerb.MOVE_DOWN], `deltaCy < -0.07` ->
 *    [GuidanceVerb.MOVE_UP]
 * 8. otherwise [GuidanceVerb.HOLD_STILL], promoted to [GuidanceVerb.ALIGNED]
 *    after five consecutive correct frames, and dropped after three bad ones.
 *
 * ## Direction convention (the sign question)
 *
 * Moving the phone RIGHT makes the subject drift LEFT in the frame, because the
 * camera sweeps past the subject. That inversion is real and is resolved here
 * as follows:
 *
 * `deltaCx = target.cx - subject.cx`. A subject to the LEFT of its target gives
 * a POSITIVE `deltaCx`, and the subject must travel RIGHT inside the frame to
 * reach the target. The emitted verb names the direction of that travel, i.e.
 * the direction the framing has to shift, so `deltaCx > 0` emits
 * [GuidanceVerb.MOVE_RIGHT]. Vertically the same rule applies: a subject ABOVE
 * its target gives a positive `deltaCy` and emits [GuidanceVerb.MOVE_DOWN],
 * because the subject has to move down in frame.
 *
 * The physical action behind [GuidanceVerb.MOVE_RIGHT] is therefore "pan the
 * phone LEFT", and behind [GuidanceVerb.MOVE_DOWN] it is "tilt the phone UP".
 * That translation belongs to the UI layer, which renders the arrow as a
 * framing shift, not as a phone movement. The solver emits one vocabulary
 * (framing/subject travel) consistently for both axes so a renderer never has
 * to remember an inversion; it is documented here because the inversion is the
 * single easiest thing to get backwards.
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

    /** Last verb actually emitted, or null when nothing has been emitted yet. */
    private var lastEmitted: GuidanceVerb? = null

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
     * The current smoothed subject box, or null before the first frame.
     *
     * Exposed for diagnostics and overlays: this is the rectangle the decisions
     * are actually made from, not the raw detector output.
     */
    val smoothedSubject: NormRect?
        get() = smoothed

    /**
     * Feeds one frame and returns the stabilised instruction for it.
     *
     * Safe to call for every preview frame; a degenerate subject box does not
     * throw and does not corrupt the history.
     */
    fun next(frame: GuidanceFrame): GuidanceState {
        val nowMs = clock()

        // Smoothing happens before any decision, so no rule ever sees the raw
        // detector box. The first frame seeds the average outright; there is
        // nothing to average against yet.
        val previous = smoothed
        val blended = if (previous == null) {
            frame.subject
        } else {
            previous.lerpTowards(frame.subject, EMA_ALPHA)
        }

        // A degenerate box has no centre and no height, so no honest ratio or
        // delta can be computed from it. Drop the smoothing history instead of
        // averaging a later good frame against a zero-area ghost, and report a
        // neutral state rather than dividing by zero.
        if (!blended.isValid()) {
            smoothed = null
            pendingVerb = null
            alignedStreak = 0
            badStreak = 0
            aligned = false
            return emit(
                verb = GuidanceVerb.HOLD_STILL,
                subject = blended,
                deltaCx = 0f,
                deltaCy = 0f,
                scaleRatio = NEUTRAL_SCALE_RATIO
            )
        }

        smoothed = blended

        val deltaCx = frame.target.cx - blended.cx
        val deltaCy = frame.target.cy - blended.cy
        val scaleRatio = frame.target.height / blended.height

        val candidate = rawVerb(frame, deltaCx, deltaCy, scaleRatio)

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
            // Asymmetric hysteresis: it takes ALIGNED_ENTER_FRAMES good frames
            // to earn "aligned" but only ALIGNED_EXIT_FRAMES bad ones to lose
            // it, so the badge does not flicker at the edge of tolerance.
            if (badStreak < ALIGNED_EXIT_FRAMES) {
                return emit(GuidanceVerb.ALIGNED, blended, deltaCx, deltaCy, scaleRatio)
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
        // the chattering correction verbs.
        if (alignedStreak >= ALIGNED_ENTER_FRAMES) {
            aligned = true
            pendingVerb = null
            return emit(GuidanceVerb.ALIGNED, blended, deltaCx, deltaCy, scaleRatio)
        }

        return emitGated(candidate, nowMs, blended, deltaCx, deltaCy, scaleRatio)
    }

    /**
     * Forgets every piece of history: the smoothing average, the emitted verb,
     * the pending candidate and both alignment streaks.
     *
     * WHY: the target box changes when the user picks a different composition,
     * and leftover smoothing from the previous shot would drag the new
     * instruction in the wrong direction for a few frames.
     */
    fun reset() {
        smoothed = null
        lastEmitted = null
        pendingVerb = null
        pendingSinceMs = 0L
        alignedStreak = 0
        badStreak = 0
        aligned = false
    }

    /**
     * Applies the millisecond persistence gate to a non-aligned candidate.
     *
     * A candidate replaces the current verb only after it has been observed
     * continuously for the 250 ms persistence window. Until then the previous verb keeps
     * being emitted, which is what makes a one-frame detector glitch invisible.
     */
    private fun emitGated(
        candidate: GuidanceVerb,
        nowMs: Long,
        subject: NormRect,
        deltaCx: Float,
        deltaCy: Float,
        scaleRatio: Float
    ): GuidanceState {
        val last = lastEmitted

        // Nothing emitted yet: say the true thing immediately. There is no
        // previous instruction to protect, and delaying the first hint would
        // make a working solver look broken.
        if (last == null) {
            pendingVerb = null
            return emit(candidate, subject, deltaCx, deltaCy, scaleRatio)
        }

        if (candidate == last) {
            pendingVerb = null
            return emit(last, subject, deltaCx, deltaCy, scaleRatio)
        }

        if (pendingVerb != candidate) {
            // A different candidate arrived: the old one never persisted and its
            // window restarts from now.
            pendingVerb = candidate
            pendingSinceMs = nowMs
            return emit(last, subject, deltaCx, deltaCy, scaleRatio)
        }

        if (nowMs - pendingSinceMs >= VERB_PERSIST_MS) {
            pendingVerb = null
            return emit(candidate, subject, deltaCx, deltaCy, scaleRatio)
        }

        return emit(last, subject, deltaCx, deltaCy, scaleRatio)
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
        scaleRatio: Float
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
        if (scaleRatio > SCALE_IN_LIMIT) {
            return if (zoomAvailable) GuidanceVerb.ZOOM_IN else GuidanceVerb.STEP_CLOSER
        }
        if (scaleRatio < SCALE_OUT_LIMIT) {
            return if (zoomAvailable) GuidanceVerb.ZOOM_OUT else GuidanceVerb.STEP_BACK
        }
        // Positive deltaCx means the subject is left of its target and must
        // travel right, so the framing shifts right: MOVE_RIGHT. See the class
        // KDoc for why the phone itself moves the other way.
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
        val changed = verb != lastEmitted
        lastEmitted = verb
        return GuidanceState(
            verb = verb,
            smoothedSubject = subject,
            deltaCx = deltaCx,
            deltaCy = deltaCy,
            scaleRatio = scaleRatio,
            isAligned = verb == GuidanceVerb.ALIGNED,
            changedThisFrame = changed
        )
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

        /** Reported when no honest zoom ratio exists (degenerate subject box). */
        const val NEUTRAL_SCALE_RATIO = 1f
    }
}
