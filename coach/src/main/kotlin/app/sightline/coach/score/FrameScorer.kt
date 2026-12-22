package app.sightline.coach.score

import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * The seven term scores for one candidate crop, kept separate from the total.
 *
 * WHY keep them: when the one-tap frame looks wrong the only way to find out why is to see
 * which term dragged it down, and the UI wants to explain itself ("cropped in to clear the
 * edge"). A bare float total would make every such investigation a rebuild-and-log loop.
 */
data class TermScores(
    val subjectPlacement: Float,
    val headroom: Float,
    val negativeSpaceBalance: Float,
    val edgeTangency: Float,
    val horizon: Float,
    val clipping: Float,
    val saliencyCoverage: Float
) {
    /** All seven terms, in a fixed order, for tests and for table-driven UI. */
    fun asList(): List<Float> = listOf(
        subjectPlacement,
        headroom,
        negativeSpaceBalance,
        edgeTangency,
        horizon,
        clipping,
        saliencyCoverage
    )
}

/** One candidate with its total score and the terms that produced it. */
data class ScoredCandidate(
    val candidate: Candidate,
    val score: Float,
    val terms: TermScores
) {
    /** Convenience: the crop the guidance solver would receive. */
    val crop: NormRect get() = candidate.crop
}

/**
 * The scorer's answer: the winning candidate plus every candidate's score.
 *
 * The full list is part of the answer, not a debugging extra - the guidance solver needs to
 * know how close the runner-up was (a near-tie means the scene is ambiguous and the UI should
 * not say "got it" with confidence), and the tests need to inspect the losers to prove the
 * winner was chosen for the right reason.
 */
data class ScoredFrame(
    val winner: ScoredCandidate,
    val candidates: List<ScoredCandidate>
) {
    /** Total score of the winner, 0..1. */
    val winnerScore: Float get() = winner.score

    /** The crop the guidance solver should be pointed at. */
    val winnerCrop: NormRect get() = winner.crop

    /** Score of the best candidate that is not the winner; equal to [winnerScore] if tied. */
    val runnerUpScore: Float
        get() = candidates.filter { it !== winner }.maxOfOrNull { it.score } ?: winnerScore

    /** How clearly the winner beat the field, 0 when tied. */
    val margin: Float get() = winnerScore - runnerUpScore
}

/**
 * Picks the best crop for a scene.
 *
 * The contract, in order:
 *  1. No subject and no saliency box -> null. The scorer never invents a frame.
 *  2. Every candidate the generator offers is scored on the seven terms in [CompositionTerms]
 *     and combined with their fixed weights.
 *  3. **Reachability, before scoring.** Every candidate is passed through [reachable] first: a
 *     crop that does not contain the detected subject is expanded until it does, or, when no
 *     usable expansion exists, dropped. If no candidate survives, the answer is null - "no
 *     scoreable scene" - and never a target the subject cannot occupy. See [reachable] for the
 *     tolerance and why the invariant exists.
 *  4. The highest total wins. Ties within [TIE_EPSILON] are broken by, first, the candidate
 *     whose crop centre is closest to the subject (or to the saliency centroid when there is
 *     no subject) and, second, the lower candidate index.
 *
 * ## WHY reachability outranks composition (the root cause this rule fixes)
 *
 * A 92-second device session chose the target `(0.31, 0.00)-(0.66, 0.84)` for a subject at
 * `(0.000, 0.380)-(0.483, 1.000)`: the subject was 1.38x wider than the box it was supposed to
 * fit into, and its bottom edge was 0.16 below the target's. No phone movement can put a subject
 * into a box that is smaller than the subject - only distance and focal length change how much
 * of the frame a subject covers - so the solver was asked for something geometrically
 * impossible, `ARMED` could never be reached, and the auto-capture could never fire. The
 * composition terms cannot see this: every one of them scores a crop against the subject, and a
 * crop that has cut the subject in half still scores well on placement and headroom. The
 * invariant therefore cannot be a term; it has to be a precondition on the field of candidates.
 *
 * WHY the tie-break is stated and tested rather than left to "whatever sort does": this
 * feature must give the same answer twice in a row, and two crops can legitimately score the
 * same - a symmetric scene produces mirror-image candidates with identical terms. Without an
 * explicit rule the winner would depend on list order that a refactor could silently change,
 * and the user would see the frame jump between taps. "Closer to the subject" is the right
 * first key because when two crops are equally good compositionally, the one that keeps more
 * of the subject's surroundings is the safer shot.
 */
object FrameScorer {

    /**
     * Two totals closer than this are treated as a tie.
     *
     * WHY 1e-4: the terms are floats built from a handful of operations, so identical
     * compositions computed via different routes agree to about 1e-7; 1e-4 is comfortably
     * above float noise and far below any difference a viewer could see. Without a band, a
     * mirror-image pair differing by one ULP would be "decided" by arithmetic noise instead of
     * by the stated rule.
     */
    const val TIE_EPSILON = 1e-4f

    /**
     * How far a subject may sit outside a crop and still count as contained by it.
     *
     * WHY 1% of the frame: see [reachable]. It absorbs float noise between two independent
     * routes to the same edge, the detector's own per-frame jitter, and the frame boundary a
     * crop is not allowed to cross when the subject is clipped by it - while staying well
     * inside the guidance solver's 7% dead band, so the scorer cannot hand the solver a target
     * it will then refuse to call aligned.
     */
    const val CONTAINMENT_TOLERANCE = 0.01f

    /**
     * The best frame for [scene], or null when there is nothing to frame.
     *
     * Deterministic and side-effect free: the same [SceneFeatures] always produces the same
     * winner, the same scores and the same candidate order.
     */
    fun best(scene: SceneFeatures): ScoredFrame? {
        val framed = framedScene(scene)
        if (!framed.hasAnythingToFrame) return null
        val candidates = reachableCandidates(framed)
        if (candidates.isEmpty()) return null
        val scored = scoreCandidates(framed, candidates)
        if (scored.isEmpty()) return null
        val winner = pickWinner(scored, framed) ?: return null
        return ScoredFrame(winner, scored)
    }

    /**
     * Every candidate the subject can actually occupy, with its score, in the generator's
     * fixed order.
     *
     * Reachability is applied here for the same reason it is applied in [best]: a caller that
     * scored the raw field would be looking at crops the product will never offer, and the
     * numbers it read would not describe the target the user is being guided into.
     */
    fun scoreAll(scene: SceneFeatures): List<ScoredCandidate> {
        val framed = framedScene(scene)
        return scoreCandidates(framed, reachableCandidates(framed))
    }

    /**
     * The candidates of [scene] that the detected subject can occupy, after expansion.
     *
     * Empty when there is nothing to frame, and empty when the subject is not in the frame at
     * all - in which case the honest answer is that there is no scoreable scene, not a target
     * the user can never satisfy.
     */
    fun reachableCandidates(scene: SceneFeatures): List<Candidate> {
        val framed = framedScene(scene)
        if (!framed.hasAnythingToFrame) return emptyList()
        return CandidateGenerator.generate(framed).mapNotNull { reachable(framed, it) }
    }

    /**
     * [candidate] made reachable, or null when it cannot be.
     *
     * ## The invariant
     *
     * A crop offered to the user must be able to contain the subject the detector found. If it
     * already does, it is returned unchanged. If it does not, it is grown - only ever outward,
     * edge by edge - to the smallest box that contains both the crop and the subject. If that
     * growth leaves a box that is not a usable crop (non-finite, degenerate, or below
     * [CandidateGenerator.MIN_AREA_FRACTION]) the candidate is dropped.
     *
     * ## The tolerance, and why it is 1% of the frame
     *
     * Containment is tested against [CONTAINMENT_TOLERANCE], not exactly. Three things make an
     * exact test wrong: the crop and the subject box are both floats derived from the same
     * 960x720 buffer by two independent routes (the generator's arithmetic and the detector's
     * mask), so an edge that is mathematically flush can compare a few ULPs apart; the detector
     * box jitters by about a percent of the frame between runs, so a crop chosen on one frame is
     * routinely a hair short on the next; and the frame edge is a hard boundary - the scorer
     * clips a clipped subject INTO the unit square ([framedScene]), and a crop can never reach
     * past that edge to meet it. One percent of the frame is about nine pixels at 960 wide:
     * above all of that noise, and far below the 7% dead band the guidance solver aligns with,
     * so a target this accepts as contained cannot be one the solver then refuses to call
     * aligned.
     *
     * ## The clipped edge
     *
     * A subject pinned to a frame edge has no measurable extent beyond it - the detector's box
     * stops at the boundary because the pixels do. The tolerance above is what absorbs that: the
     * visible box is clipped into the frame first, so containment is judged on the part of the
     * subject the camera can actually see, and a crop flush with that edge counts as containing
     * it rather than being rejected for a boundary it is not permitted to cross.
     *
     * ## Why expansion rather than a wider generator
     *
     * Growing the crop keeps the composition the candidate was proposing (its centre, and the
     * side of the frame it chose to keep) and only makes it as big as it must be to hold the
     * subject. The alternative - dropping every candidate that misses - answers "no scoreable
     * scene" on a scene that is perfectly photographable, which is the failure the session trace
     * recorded six times. Expansion changes the delivered crop's aspect ratio, and that is the
     * intended trade: the four product aspects are a preference for the photo that comes out, and
     * a target the subject cannot occupy is not a photograph at all.
     *
     * @param scene the framed scene, i.e. the output of [framedScene].
     * @param candidate a crop the generator proposed.
     * @return the same candidate with a reachable crop, or null when it cannot be made one.
     */
    fun reachable(scene: SceneFeatures, candidate: Candidate): Candidate? {
        val subject = scene.usableSubject ?: return candidate
        val crop = candidate.crop
        if (containsSubject(crop, subject)) return candidate
        val expanded = crop.expandedToContain(subject) ?: return null
        if (!CandidateGenerator.accepts(expanded)) return null
        return candidate.copy(crop = expanded)
    }

    /**
     * True when [crop] can hold [subject], within [CONTAINMENT_TOLERANCE].
     *
     * Public because it is the invariant, and the one thing a caller - or a test - most needs to
     * be able to ask of a target before promising the user they can reach it.
     */
    fun containsSubject(crop: NormRect, subject: NormRect): Boolean =
        subject.left >= crop.left - CONTAINMENT_TOLERANCE &&
            subject.top >= crop.top - CONTAINMENT_TOLERANCE &&
            subject.right <= crop.right + CONTAINMENT_TOLERANCE &&
            subject.bottom <= crop.bottom + CONTAINMENT_TOLERANCE

    /**
     * The smallest box, inside the frame, that contains both this crop and [subject].
     *
     * Only ever grows, and only ever to a corner of one of the two rects, so the result is still
     * anchored on the crop the candidate chose. Null when this rect is not a number, because a
     * non-finite union is not a crop.
     */
    private fun NormRect.expandedToContain(subject: NormRect): NormRect? {
        if (!left.isFinite() || !top.isFinite() || !right.isFinite() || !bottom.isFinite()) {
            return null
        }
        val union = NormRect(
            left = min(left, subject.left).coerceIn(0f, 1f),
            top = min(top, subject.top).coerceIn(0f, 1f),
            right = max(right, subject.right).coerceIn(0f, 1f),
            bottom = max(bottom, subject.bottom).coerceIn(0f, 1f)
        )
        return union.takeIf { it.isValid() }
    }

    /**
     * [scene] with a subject that runs off the frame edge pulled back into it, so
     * that a clipped subject is scoreable instead of unframeable.
     *
     * WHY THIS EXISTS: [SceneFeatures.hasSubject] asks whether the subject box is a
     * valid rectangle, and [NormRect.isValid] answers "no" to a box that leaves the
     * unit square at all. A subject clipped by the frame edge is exactly that: the
     * detector's box for a person walking out of the bottom of the frame ends ON
     * the edge, and one that also overhangs it - which the mapping layer's own KDoc
     * says detectors emit, "boxes that overhang the buffer they were run on" - ends
     * slightly past it. The box was then discarded, `hasAnythingToFrame` went
     * false, [CandidateGenerator.generate] returned nothing, [best] returned null
     * and `CoachController.scan` reported "no scoreable scene" on a frame where a
     * person filled half of it. Six of the eight scans in the recorded session died
     * that way.
     *
     * WHY clipping rather than rejecting: the rest of the coach already treats a
     * partly-outside subject as a real framing state and not as corrupt data - the
     * guidance solver's `NormRect.isValid` says so explicitly ("a subject partially
     * outside the frame is a real, correctable framing state"), `DetectRect.clamped`
     * exists for the same reason, and [CoachController.usableDetection] tracks such
     * a box without complaint. Only the scorer disagreed, and it was wrong: the part
     * of the subject the camera can see is the part the crop has to be judged
     * against. The visible extent is what a photographer composes with.
     *
     * A box that is not even a rectangle - non-finite corners, or no visible area
     * once clipped - is still not a subject, and the scene is returned unchanged so
     * the "nothing to frame" answer stays honest.
     *
     * @param scene the scene as measured.
     * @return the same scene with a frame-clipped subject box, or [scene] when the
     *   subject is already usable or is not a usable subject at all.
     */
    fun framedScene(scene: SceneFeatures): SceneFeatures {
        if (scene.hasSubject) return scene
        val subject = scene.subjectBounds ?: return scene
        val visible = subject.clippedToFrame() ?: return scene
        return scene.copy(subjectBounds = visible)
    }

    /**
     * This box intersected with the unit square, or null when nothing of it is left.
     *
     * The counterpart of [DetectRect.clamped] for the scorer's own rect type: the
     * scorer may not import the detector's, and the two are kept field-for-field
     * identical for exactly this kind of one-line bridge.
     */
    private fun NormRect.clippedToFrame(): NormRect? {
        if (!left.isFinite() || !top.isFinite() || !right.isFinite() || !bottom.isFinite()) {
            return null
        }
        val clippedLeft = left.coerceIn(0f, 1f)
        val clippedTop = top.coerceIn(0f, 1f)
        val clippedRight = right.coerceIn(0f, 1f)
        val clippedBottom = bottom.coerceIn(0f, 1f)
        if (clippedRight - clippedLeft <= 0f || clippedBottom - clippedTop <= 0f) return null
        return NormRect(clippedLeft, clippedTop, clippedRight, clippedBottom)
    }

    /**
     * Applies the tie-break rule to an already-scored list.
     *
     * Exposed so the rule can be tested directly with hand-built candidates whose scores are
     * exactly equal - a scene that produces an exact tie is fiddly to construct through the
     * generator, and a rule that is only tested through scenes it happens to arise in is not
     * really tested.
     */
    fun pickWinner(scored: List<ScoredCandidate>, scene: SceneFeatures): ScoredCandidate? {
        if (scored.isEmpty()) return null
        val top = scored.maxOf { it.score }
        val contenders = scored.filter { it.score >= top - TIE_EPSILON }
        return contenders.minWithOrNull(
            compareBy<ScoredCandidate>(
                { anchorDistance(scene, it.candidate.crop) },
                { it.candidate.index }
            )
        )
    }

    /**
     * Distance from a crop's centre to the thing being framed.
     *
     * Used only to break ties. Zero when the scene has neither anchor, which reduces the
     * tie-break to the index rule.
     */
    fun anchorDistance(scene: SceneFeatures, crop: NormRect): Float {
        val anchor = scene.usableSubject ?: scene.usableSaliency ?: return 0f
        val dx = crop.cx - anchor.cx
        val dy = crop.cy - anchor.cy
        val d = sqrt(dx * dx + dy * dy)
        return if (d.isFinite()) d else Float.MAX_VALUE
    }

    /** Scores one candidate on all seven terms and combines them. */
    fun scoreCandidate(scene: SceneFeatures, candidate: Candidate): ScoredCandidate {
        val crop = candidate.crop
        val subject = scene.usableSubject
        val terms = TermScores(
            subjectPlacement = CompositionTerms.subjectPlacement(crop, subject),
            headroom = CompositionTerms.headroom(crop, scene.topOfHead),
            negativeSpaceBalance = CompositionTerms.negativeSpaceBalance(crop, subject),
            edgeTangency = CompositionTerms.edgeTangency(crop, subject),
            horizon = CompositionTerms.horizon(scene.horizonDegrees),
            clipping = CompositionTerms.clipping(scene.clippedHighlights, scene.clippedShadows),
            saliencyCoverage = CompositionTerms.saliencyCoverage(crop, scene.usableSaliency)
        )
        return ScoredCandidate(candidate, CompositionTerms.combine(terms), terms)
    }

    private fun scoreCandidates(
        scene: SceneFeatures,
        candidates: List<Candidate>
    ): List<ScoredCandidate> = candidates.map { scoreCandidate(scene, it) }
}
