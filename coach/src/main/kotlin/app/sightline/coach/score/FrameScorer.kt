package app.sightline.coach.score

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
 *  3. The highest total wins. Ties within [TIE_EPSILON] are broken by, first, the candidate
 *     whose crop centre is closest to the subject (or to the saliency centroid when there is
 *     no subject) and, second, the lower candidate index.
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
     * The best frame for [scene], or null when there is nothing to frame.
     *
     * Deterministic and side-effect free: the same [SceneFeatures] always produces the same
     * winner, the same scores and the same candidate order.
     */
    fun best(scene: SceneFeatures): ScoredFrame? {
        if (!scene.hasAnythingToFrame) return null
        val candidates = CandidateGenerator.generate(scene)
        if (candidates.isEmpty()) return null
        val scored = scoreCandidates(scene, candidates)
        if (scored.isEmpty()) return null
        val winner = pickWinner(scored, scene) ?: return null
        return ScoredFrame(winner, scored)
    }

    /** Every candidate for [scene] with its score, in the generator's fixed order. */
    fun scoreAll(scene: SceneFeatures): List<ScoredCandidate> =
        scoreCandidates(scene, CandidateGenerator.generate(scene))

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
