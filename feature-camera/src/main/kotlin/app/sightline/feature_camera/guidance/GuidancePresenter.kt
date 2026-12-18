package app.sightline.feature_camera.guidance

import app.sightline.coach.guidance.GuidanceState
import app.sightline.coach.guidance.GuidanceVerb
import app.sightline.coach.guidance.NormRect
import kotlin.math.abs

/**
 * Exactly what the overlay draws for one frame.
 *
 * WHY a separate type instead of passing [GuidanceState] straight to Compose: the state is the
 * solver's opinion, and this is the decision the UI has committed to showing. The two differ by the
 * presenter's hold rule, by the verb-to-copy translation, and by which elements are suppressed
 * (`SUBJECT_LOST` has no box, a non-directional verb has no arrow). Bundling them here means the
 * overlay never makes a decision — it only draws.
 *
 * @property instruction the single caption, already translated to phone motion by [VerbCopy].
 * @property arrow where the arrow points, in phone-motion terms, or [ArrowDirection.NONE].
 * @property isArmed true exactly when the shown instruction is [GuidanceVerb.ALIGNED]; drives the
 *   green shutter ring.
 * @property progressHint optional sub-caption saying how much further there is to go. Never a
 *   second instruction: it is a magnitude, not an action.
 * @property guideBox the subject box to bracket, in normalised coordinates, or null when no box
 *   should be drawn.
 * @property justArmed true only on the frame the shutter becomes armed, so the caller fires one
 *   haptic tick rather than one per frame.
 * @property instructionChanged true only on the frame the caption changes, for the same reason.
 */
data class GuidanceUiState(
    val instruction: String,
    val arrow: ArrowDirection,
    val isArmed: Boolean,
    val progressHint: String?,
    val guideBox: NormRect?,
    val justArmed: Boolean,
    val instructionChanged: Boolean
) {
    companion object {

        /**
         * The state before any solver frame has arrived.
         *
         * It shows the re-aim prompt rather than an empty bar: with no measurement yet, the user's
         * situation is exactly the one `SUBJECT_LOST` describes — point the camera at the subject —
         * and an empty bar looks like a broken app. It is not armed and draws no box.
         */
        fun idle(): GuidanceUiState = GuidanceUiState(
            instruction = VerbCopy.instruction(GuidanceVerb.SUBJECT_LOST),
            arrow = ArrowDirection.NONE,
            isArmed = false,
            progressHint = null,
            guideBox = null,
            justArmed = false,
            instructionChanged = false
        )
    }
}

/**
 * Turns the solver's stream of [GuidanceState] into the one thing the overlay shows.
 *
 * Pure logic: no Android types, no coroutines, no clock. Feed it frames in order and it returns
 * what to draw; call [reset] when the preview restarts.
 *
 * ## The three rules it enforces
 *
 * 1. **One instruction at a time.** The output carries a single caption, always produced by
 *    [VerbCopy] from one verb. There is no code path that can return two.
 * 2. **A one-frame blip must not flicker the bar.** The solver already smooths and holds a verb
 *    for its persistence window, but the presenter is the last line of defence: a verb the user can
 *    see must survive [holdFrames] consecutive frames before it replaces the one on screen. With
 *    the default of 2, a single frame of a different verb changes nothing and two consecutive
 *    frames change the caption. This is what stops the bar — and the haptic — strobing when a
 *    detector wobbles at a box edge for one frame.
 * 3. **The armed state must be unambiguous.** [GuidanceUiState.isArmed] is derived from the *shown*
 *    verb, never from the raw incoming one, so the caption and the ring can never disagree ("Ready"
 *    with a grey ring, or "Pan left" with a green one). Because of rule 2 that also means a
 *    one-frame `ALIGNED` blip does not arm the shutter, and a one-frame dropout does not disarm it.
 *
 * ## Why a held caption does not borrow the new frame's numbers
 *
 * `GuidanceState`'s KDoc guarantees that `deltaCx`, `deltaCy` and `scaleRatio` belong to `verb`.
 * While a new verb is being held back, the incoming numbers belong to the *new* verb, so using them
 * to compute the progress hint would print a magnitude for an action the bar is not asking for —
 * the same class of bug that made a closed-loop controller overshoot. The hint is therefore carried
 * over from the last committed frame, and only recomputed when the incoming verb is the shown one.
 * The box is different: it is the subject's actual position in this frame, not an instruction, so
 * it tracks the subject even while the caption is held.
 *
 * @param holdFrames how many consecutive frames a new verb must be seen for before it is shown.
 *   Must be at least 1; 1 means "show every frame" and is only useful in tests.
 */
class GuidancePresenter(private val holdFrames: Int = DEFAULT_HOLD_FRAMES) {

    init {
        require(holdFrames >= 1) { "holdFrames must be at least 1, was $holdFrames" }
    }

    /** The verb currently on screen, or null before the first frame. */
    private var shownVerb: GuidanceVerb? = null

    /** The verb waiting to be shown, and how many consecutive frames it has been waiting. */
    private var pendingVerb: GuidanceVerb? = null
    private var pendingCount: Int = 0

    /** The last state handed to the caller, and the last input instance processed. */
    private var lastUi: GuidanceUiState = GuidanceUiState.idle()
    private var lastInput: GuidanceState? = null
    private var hasInput: Boolean = false

    /** The caption currently on screen, kept so the UI state can be rebuilt without re-deriving it. */
    private var shownUi: GuidanceUiState = GuidanceUiState.idle()

    /**
     * Returns what to draw for [state].
     *
     * A null state (no solver output yet, or the solver was reset) returns
     * [GuidanceUiState.idle] and forgets everything.
     *
     * The same [GuidanceState] instance delivered twice is treated as one frame, not two: Compose
     * can re-evaluate a remembered value during recomposition, and counting a re-delivery would let
     * a single blip pass the hold rule. Two frames always arrive as two instances, because the
     * solver builds a new state per frame.
     */
    fun present(state: GuidanceState?): GuidanceUiState {
        if (state == null) {
            reset()
            return lastUi
        }
        if (hasInput && state === lastInput) {
            return lastUi
        }
        lastInput = state
        hasInput = true

        val incoming = state.verb
        val shown = shownVerb
        if (shown == null) {
            // Nothing on screen yet: the first frame is shown immediately, or the bar would be
            // empty for holdFrames frames every time the preview starts.
            shownVerb = incoming
        } else if (incoming != shown) {
            if (incoming == pendingVerb) {
                pendingCount += 1
            } else {
                pendingVerb = incoming
                pendingCount = 1
            }
            if (pendingCount >= holdFrames) {
                shownVerb = incoming
                pendingVerb = null
                pendingCount = 0
            }
        } else {
            // Back to the verb on screen: the blip is over, so nothing is waiting.
            pendingVerb = null
            pendingCount = 0
        }

        val committed = shownVerb ?: incoming
        val verbUnchanged = committed == incoming
        val previous = shownUi

        val instruction = VerbCopy.instruction(committed)
        val ui = GuidanceUiState(
            instruction = instruction,
            arrow = VerbCopy.arrowDirection(committed),
            isArmed = committed == GuidanceVerb.ALIGNED,
            progressHint = if (verbUnchanged) {
                progressHintFor(committed, state)
            } else {
                // The numbers in this frame belong to the verb being held back. See the class KDoc.
                previous.progressHint
            },
            // The box is always THIS frame's geometry, never the held caption's: a lost frame
            // carries a placeholder rectangle rather than a detection, so it brackets nothing even
            // while a previously shown caption is still on screen. Bracketing a subject that is not
            // there would point the user at a ghost.
            guideBox = if (incoming == GuidanceVerb.SUBJECT_LOST ||
                !state.smoothedSubject.hasFiniteCorners()
            ) {
                null
            } else {
                state.smoothedSubject
            },
            justArmed = committed == GuidanceVerb.ALIGNED && !previous.isArmed,
            // Compared as text rather than as verbs on purpose: the caption is a pure function of
            // the verb, and what the user (and TalkBack) can perceive change is the text. Two verbs
            // that ask for the same physical action ("Tilt up" from MOVE_DOWN and from TILT_UP)
            // therefore do not fire a change, because nothing on screen changed.
            instructionChanged = instruction != previous.instruction
        )
        shownUi = ui
        lastUi = ui
        return ui
    }

    /**
     * Forgets the shown and pending verbs.
     *
     * Called by [present] for a null frame and available directly for a host that tears the preview
     * down: without it, a verb held from the previous session would be shown as if it were current,
     * and the first instruction after a restart could be swallowed by the hold rule.
     */
    fun reset() {
        shownVerb = null
        pendingVerb = null
        pendingCount = 0
        shownUi = GuidanceUiState.idle()
        lastUi = shownUi
        lastInput = null
        hasInput = false
    }

    /**
     * How much further there is to go, in words, for the axes the verb is about.
     *
     * Null for every instruction that is not a magnitude: exposure, level, hold, aligned and lost
     * have nothing to measure against, and a percentage on them would be invented.
     */
    private fun progressHintFor(verb: GuidanceVerb, state: GuidanceState): String? = when (verb) {
        GuidanceVerb.MOVE_LEFT,
        GuidanceVerb.MOVE_RIGHT -> distanceHint(abs(state.deltaCx), FRAMING_NEAR, FRAMING_MID)

        GuidanceVerb.MOVE_UP,
        GuidanceVerb.MOVE_DOWN -> distanceHint(abs(state.deltaCy), FRAMING_NEAR, FRAMING_MID)

        GuidanceVerb.ZOOM_IN,
        GuidanceVerb.ZOOM_OUT,
        GuidanceVerb.STEP_CLOSER,
        GuidanceVerb.STEP_BACK -> distanceHint(abs(state.scaleRatio - 1f), SCALE_NEAR, SCALE_MID)

        GuidanceVerb.TILT_UP,
        GuidanceVerb.TILT_DOWN,
        GuidanceVerb.LEVEL_HORIZON,
        GuidanceVerb.REDUCE_EXPOSURE,
        GuidanceVerb.INCREASE_EXPOSURE,
        GuidanceVerb.HOLD_STILL,
        GuidanceVerb.ALIGNED,
        GuidanceVerb.SUBJECT_LOST -> null
    }

    private fun distanceHint(magnitude: Float, near: Float, mid: Float): String = when {
        !magnitude.isFinite() -> HINT_FAR
        magnitude <= near -> HINT_ALMOST
        magnitude <= mid -> HINT_CLOSER
        else -> HINT_FAR
    }

    companion object {

        /**
         * Two frames: one is a blip, two is a decision.
         *
         * At a 30 fps preview this is about 66 ms of delay before a genuine change is shown, which
         * is below the threshold at which a caption reads as laggy, while one bad frame — roughly
         * half the frames a detector produces at a box edge — cannot reach the screen at all.
         */
        const val DEFAULT_HOLD_FRAMES: Int = 2

        /** Horizontal/vertical error below this fraction of the frame reads as "almost there". */
        private const val FRAMING_NEAR: Float = 0.03f

        /** Error above this fraction of the frame is still a long way to go. */
        private const val FRAMING_MID: Float = 0.12f

        /** Zoom ratio within this of 1.0 reads as "almost there". */
        private const val SCALE_NEAR: Float = 0.06f

        /** Zoom ratio further than this from 1.0 is still a long way to go. */
        private const val SCALE_MID: Float = 0.25f

        private const val HINT_ALMOST = "Almost there"
        private const val HINT_CLOSER = "Getting closer"
        private const val HINT_FAR = "A way to go"
    }
}
