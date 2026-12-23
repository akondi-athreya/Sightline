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
 *     crop that is not over the detected subject is SLID - never grown, never shrunk - until the
 *     subject's centre is inside it, or dropped when no such placement exists inside the preview.
 *     If no candidate survives, the answer is null - "no scoreable scene" - and never a frame the
 *     subject is not in. See [reachable] for why the frame moves and never resizes.
 *  4. The highest total wins. Ties within [TIE_EPSILON] are broken by, first, the candidate
 *     whose crop centre is closest to the subject (or to the saliency centroid when there is
 *     no subject) and, second, the lower candidate index.
 *
 * ## WHY the frame is a CROP OF WHAT IS ON SCREEN, and never a crop the user must back away from
 *
 * A 92-second device session chose the target `(0.31, 0.00)-(0.66, 0.84)` for a subject at
 * `(0.000, 0.380)-(0.483, 1.000)`: the subject was 1.38x wider than the box it was supposed to
 * fit into, and its bottom edge was 0.16 below the target's. The app then asked the user to
 * change their distance - the one instruction it cannot deliver on, because the user is often
 * against a wall, on a cliff edge or in a small room exactly when it is given.
 *
 * The product answer is the opposite one: the app looks at the live view and finds the
 * photograph INSIDE it. A frame is therefore always a sub-rectangle of the preview, chosen
 * because the region is aesthetic as it stands. When the subject is larger than any good frame -
 * a person filling the screen - the frame is a sub-region OF THE SUBJECT: their face, their
 * hands, the upper body, the detail that carries the picture. Nothing the scorer returns can
 * require the user to move closer or further away; the only move it asks for is a pan or tilt to
 * bring the frame to the centre of the viewfinder, and the only lens move is the zoom that
 * realises the frame optically.
 *
 * The composition terms cannot police this on their own: every one of them scores a crop against
 * the subject, and a crop that has cut the subject in half still scores well on placement and
 * headroom. So it is a precondition on the field of candidates, not a term.
 *
 * WHY the tie-break is stated and tested rather than left to "whatever sort does": this
 * feature must give the same answer twice in a row, and two crops can legitimately score the
 * same - a symmetric scene produces mirror-image candidates with identical terms. Without an
 * explicit rule the winner would depend on list order that a refactor could silently change,
 * and the user would see the frame jump between taps. "Closer to the subject" is the right
 * first key because when two crops are equally good compositionally, the one that keeps more
 * of the subject's surroundings is the safer shot.
 *
 * This object is no longer the live path for choosing the frame - [CoachController.scan] takes
 * its target from [findAestheticFrame], and the only thing the controller still asks of this
 * class is [framedScene], which is a subject-presence predicate rather than a choice of frame -
 * so the tests below pin this class's own contract and must not be read as pinning what the app
 * photographs.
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
     * A frame offered to the user must be a frame the subject is IN, and it must be a crop of
     * what is on screen RIGHT NOW. Concretely: the frame must contain the subject's centre, and
     * it must be a sub-rectangle of the preview. If the candidate already does, it is returned
     * unchanged. If it does not, it is SLID - the smallest translation that puts the subject's
     * centre inside it - and kept at exactly the size the generator proposed.
     *
     * ## WHY sliding, and never resizing
     *
     * The size of the frame is an OUTPUT of the analysis: the generator chose it because that
     * region is aesthetic, and a crop that is grown to swallow a subject, or shrunk to fit
     * inside one, is no longer the composition that was judged. Growing is what the shipped
     * build did, and it is what produced a frame the subject overflowed and a caption telling
     * the user to step back - an instruction they frequently cannot follow, and one the solver
     * no longer has in its vocabulary at all. Sliding keeps both promises: the frame stays the
     * size the analysis asked for, and the subject stays in it.
     *
     * ## WHY containment of the whole subject is NOT the test
     *
     * A subject larger than any good frame is the normal case, not an error: a person filling
     * the viewfinder should be framed as their face or their upper body, which is a sub-region
     * of the subject and a perfectly good photograph. Requiring the frame to contain the whole
     * subject would forbid exactly the crop the product wants, so the invariant is the subject's
     * CENTRE - the point the guidance solver then walks to the middle of the viewfinder - rather
     * than the subject's whole extent.
     *
     * ## The tolerance
     *
     * Judged against [CONTAINMENT_TOLERANCE], not exactly: the crop and the subject box are both
     * floats derived from the same buffer by two independent routes, the detector's box jitters
     * by about a percent of the frame between runs, and a subject pinned to the frame edge has
     * no measurable extent beyond it - the box is clipped into the unit square first, in
     * [framedScene], so the visible part is what the frame is judged against.
     *
     * @param scene the framed scene, i.e. the output of [framedScene].
     * @param candidate a crop the generator proposed.
     * @return the same candidate with a reachable crop, or null when it cannot be made one.
     */
    fun reachable(scene: SceneFeatures, candidate: Candidate): Candidate? {
        // Rule 1, the frame's shape: a rectangle of the aspect it declares, inset from the
        // preview edges so it touches no two opposite edges. Checked before and after the
        // slide, so a band can neither be let through nor be produced by moving a good crop.
        if (!isProperFrame(scene, candidate)) return null
        val subject = scene.usableSubject ?: return candidate
        val crop = candidate.crop
        if (containsPoint(crop, subject.cx, subject.cy)) return candidate
        val slid = crop.slidOver(subject.cx, subject.cy) ?: return null
        if (!isProperFrame(scene, candidate.copy(crop = slid))) return null
        return candidate.copy(crop = slid)
    }

    /**
     * True when [candidate] is a proper frame for [scene]: a declared aspect, inset from the
     * frame's edges. Rule 1 of the two rules in [reachable].
     *
     * WHY this is a separate, public predicate rather than an inline size check: the shape rule
     * and the reachability rule answer different questions - "is this a photograph's framing"
     * versus "can the subject be in it" - and the product needs to be able to say no to each
     * independently. A frame that fails the shape rule is not a frame at any size; a frame that
     * fails reachability is a real frame the subject happens not to be in. Both end in null, for
     * different and separately testable reasons.
     *
     * @param scene the framed scene, i.e. the output of [framedScene].
     * @param candidate the crop to judge.
     */
    fun isProperFrame(scene: SceneFeatures, candidate: Candidate): Boolean =
        CandidateGenerator.isProperFrame(candidate.crop, candidate.aspect, scene.safeFrameAspect)

    /**
     * True when ([x], [y]) lies inside [crop], within [CONTAINMENT_TOLERANCE].
     *
     * The point test the reachability invariant is stated on. Public so a caller - or a test -
     * can ask of any frame "is this a frame the subject is in?" without re-deriving the
     * tolerance.
     */
    fun containsPoint(crop: NormRect, x: Float, y: Float): Boolean {
        if (!x.isFinite() || !y.isFinite()) return false
        return x >= crop.left - CONTAINMENT_TOLERANCE &&
            x <= crop.right + CONTAINMENT_TOLERANCE &&
            y >= crop.top - CONTAINMENT_TOLERANCE &&
            y <= crop.bottom + CONTAINMENT_TOLERANCE
    }

    /**
     * This crop translated the shortest way that puts ([x], [y]) inside it, or null when it is
     * not a number.
     *
     * Only ever moves, never resizes: the width and height come out exactly as they went in.
     * The translation is clamped into the preview, so the result is always a sub-rectangle of
     * what is on screen - which is the one property a recommended frame may never lose.
     */
    private fun NormRect.slidOver(x: Float, y: Float): NormRect? {
        if (!left.isFinite() || !top.isFinite() || !right.isFinite() || !bottom.isFinite()) {
            return null
        }
        if (width <= 0f || height <= 0f) return null
        // The range of positions that keep the point inside this rect, then the range that
        // keeps the rect inside the preview; the nearest point of the intersection wins.
        val lowestLeft = max(0f, x - width)
        val highestLeft = min(1f - width, x)
        val lowestTop = max(0f, y - height)
        val highestTop = min(1f - height, y)
        if (lowestLeft > highestLeft || lowestTop > highestTop) return null
        val newLeft = left.coerceIn(lowestLeft, highestLeft)
        val newTop = top.coerceIn(lowestTop, highestTop)
        return NormRect(newLeft, newTop, newLeft + width, newTop + height)
    }

    /**
     * True when [crop] holds the WHOLE of [subject], within [CONTAINMENT_TOLERANCE].
     *
     * NOT the reachability invariant - see [reachable], which asks only that the subject's
     * centre be inside the frame, because a subject larger than a good frame should be framed as
     * a sub-region of itself rather than swallowed whole. This predicate is kept as a
     * measurement: "does this frame contain the subject entirely" is a question the UI asks to
     * decide whether to draw the frame around a subject or over a detail of one, and it is the
     * strictest form of the containment claim, so a caller that needs the strict version can
     * still ask for it.
     */
    fun containsSubject(crop: NormRect, subject: NormRect): Boolean =
        subject.left >= crop.left - CONTAINMENT_TOLERANCE &&
            subject.top >= crop.top - CONTAINMENT_TOLERANCE &&
            subject.right <= crop.right + CONTAINMENT_TOLERANCE &&
            subject.bottom <= crop.bottom + CONTAINMENT_TOLERANCE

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
