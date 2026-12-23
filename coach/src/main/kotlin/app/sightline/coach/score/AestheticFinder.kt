package app.sightline.coach.score

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * One frame the finder is willing to draw, with the score that decided it and the rule that
 * scored it highest.
 *
 * @property rect the frame, in normalised frame coordinates. Always a real photographic aspect
 *   and always strictly inside the picture - see [AestheticFinder.EDGE_MARGIN].
 * @property score composition quality in 0..1. Not a confidence and not an area: two frames of
 *   very different sizes are compared on how they place, space and clip what they contain.
 * @property reason the single rule that contributed most to [score], with the measurement that
 *   produced it. Written to be logged verbatim, because a frame the user disagrees with is only
 *   debuggable if the log says which rule won and by how much.
 */
data class AestheticCandidate(val rect: NormRect, val score: Float, val reason: String)

/**
 * The finder's answer.
 *
 * [NothingWorthFraming] is a first-class outcome rather than a null, because the product must
 * be able to say "nothing worth framing here" on the caption line: a box drawn around nothing
 * is a silent failure, and a caller cannot distinguish "no answer" from "not asked" if both
 * arrive as null.
 */
sealed interface AestheticResult {

    /**
     * A frame worth drawing.
     *
     * @property best the highest-scoring frame.
     * @property alternatives the next-best distinct frames, best first, at most
     *   [AestheticFinder.MAX_ALTERNATIVES] of them. Carried because the runner-up tells the
     *   caller how close the decision was, and because a scene that is nearly symmetric
     *   produces two frames a viewer would judge equally good - the caller may want the second
     *   one when the first leaves the screen.
     */
    data class Found(
        val best: AestheticCandidate,
        val alternatives: List<AestheticCandidate>
    ) : AestheticResult

    /** There is no region in this scene worth drawing a frame around. */
    data object NothingWorthFraming : AestheticResult
}

/**
 * Finds the aesthetic frame in a live scene: the region of *this* picture that would make a
 * good photograph, at the size the analysis asks for.
 *
 * ## Why this file exists, and what it supersedes
 *
 * This supersedes [CandidateGenerator] and [FrameScorer] for the frame-finding decision. It is
 * a new file rather than an edit because those two are being repaired in parallel, and because
 * the reason they produce bands is structural rather than a bug in one term:
 *
 * - [CandidateGenerator] only ever emits the LARGEST crop of each aspect that fits
 *   (`placedAt` computes `maxWidth`/`maxHeight` and never any smaller size), so the winning
 *   crop is pushed against the picture edges by construction. On the recorded vivo I2203
 *   session that produced `rect=0.13,0.00,0.88,1.00` - a 1:1 crop that is aspect-correct,
 *   contains the subject's centre, scores respectably, and is a band spanning the full height.
 *   Its vertical centre is not a place: there is nothing for the user to pan the frame onto, so
 *   the box crawls and the instruction never settles. `0.24,0.00,0.66,1.00` is the same failure
 *   at 9:16. Both are legal answers to every rule the old code had, which is the point: the
 *   missing rule is not in any of its terms.
 * - [FrameScorer] then picks the highest total, and no term in the set can object to a frame
 *   that touches two opposite edges, because tangency is measured against the SUBJECT and not
 *   against the picture.
 *
 * So the rules this file adds, and cannot be expressed as a tweak to the old pair:
 *
 * 1. **A real photographic aspect, in pixels.** 3:4, 4:5, 1:1 or 9:16, from [CropAspect], within
 *    [ASPECT_TOLERANCE] of the declared ratio. The preview is not square, so a normalised rect
 *    is not a pixel rect; the conversion happens once, in [normalisedAspectFor], so no candidate
 *    can drift off its aspect.
 * 2. **An edge margin of [EDGE_MARGIN] on every side.** A frame flush to two opposite edges has
 *    no composition - it divides the picture into one band and cannot be aimed at. This is a
 *    hard constraint on the candidate set, not a term: a term can be outvoted, and this one
 *    must not be.
 * 3. **Anchored.** Every frame contains its anchor point. The anchor is the subject's centre,
 *    or the salient region's centre when no subject exists, or - when the subject's centre lies
 *    inside the margin band, i.e. a subject cut by the picture edge - the nearest point of it
 *    that a legal frame can reach. No anchor at all, or a tonally dead scene with nothing but a
 *    salient smear in it, means [AestheticResult.NothingWorthFraming].
 * 4. **Deterministic.** Pure function of ([SceneFeatures], subject): no clock, no randomness, no
 *    hash iteration. Ties are broken by an explicit total order, so the same scene cannot give
 *    two answers on two taps.
 * 5. **Self-explaining.** Every candidate names the rule that scored it highest and the
 *    measurement behind it.
 * 6. **Ties go to the tighter frame.** Many candidates score identically, because the placement
 *    term saturates for every frame that puts the anchor on a grid point. The stated tie-break
 *    is aspect order, then tightest, then grid placement - never the widest crop, which is how
 *    the old generator drifted into bands.
 * 7. **Scored on the photograph, not only on its geometry.** Placement, headroom, tangency,
 *    negative space, saliency retention and clipping, reusing [CompositionTerms] - its
 *    functions and its weights, so this finder and the rest of the coach cannot drift apart on
 *    what "good" means - plus the three frame-quality terms added for the 0.9.7 session:
 *    [CompositionTerms.sceneShare], [CompositionTerms.subjectContainment] and
 *    [CompositionTerms.contentFill]. See [score] for why geometry alone was not enough.
 * 8. **Settled.** A frame, once chosen, does not drift while the scene is still: see
 *    [AestheticFrameStabilizer] and [findStable]. [find] stays a pure function of the scene;
 *    the state that "held still" needs lives in an object the caller owns.
 *
 * The finder is stateless and thread safe: it holds no caches and mutates nothing.
 */
object AestheticFinder {

    /**
     * The margin, as a fraction of the frame, that a recommended frame keeps from every edge of
     * the picture.
     *
     * WHY 4%, and why this exact constant: it is [CompositionTerms.TANGENCY_MARGIN], the same
     * 4% the tangency term already treats as "touching" (about a thumb's width on a 1000px
     * frame). Reusing it rather than typing a new number keeps one definition of "too close to
     * an edge" in the module. It is also enough to make a band impossible: with 4% on all four
     * sides a frame can be at most 92% of the width and 92% of the height, so it can never span
     * either axis and always has a centre a user can pan onto the viewfinder's centre.
     *
     * WHY a hard constraint and not a term: a term is a vote, and this rule must be able to
     * veto. The recorded session shows a frame that wins every term the old scorer had while
     * being unusable, so the margin has to be applied before scoring, to the candidate set.
     */
    const val EDGE_MARGIN: Float = CompositionTerms.TANGENCY_MARGIN

    /** A frame's aspect may differ from its declared ratio by this fraction, and no more. */
    const val ASPECT_TOLERANCE: Float = 0.01f

    /**
     * Shortest side a frame may have, in normalised units.
     *
     * WHY so small: the UX spec is explicit that any minimum size band is wrong - the iOS app's
     * measured frame was about 8% of the preview width - so this is a degeneracy guard, not a
     * design rule. It only stops the ladder from emitting a sliver that cannot be drawn.
     */
    const val MIN_FRAME_SIDE: Float = 0.02f

    /** Smallest area a frame may have; a degeneracy guard, for the reason on [MIN_FRAME_SIDE]. */
    const val MIN_FRAME_AREA: Float = 0.005f

    /**
     * Score below which no frame is offered at all.
     *
     * WHY a floor rather than always answering: the spec forbids a box drawn around nothing. A
     * scene where the best available frame still clips the subject into the margin on every
     * side, or is nearly all clipped highlights, is one where the honest answer is the caption
     * line. The value is low on purpose - it rejects only frames that lose on nearly every term
     * at once, so it cannot quietly become a second size band.
     */
    const val MIN_WORTH_SCORE: Float = 0.18f

    /** How many runner-up frames [AestheticResult.Found] carries. */
    const val MAX_ALTERNATIVES: Int = 6

    /**
     * Clipped fraction at which a scene with no subject is treated as having nothing in it.
     *
     * WHY: a frame of a blown white wall, or of pure black, contains no photograph - and
     * [CompositionTerms.clipping] already scores such a scene at roughly zero, weighted the same
     * as the shadows it discounts. When there is a subject, this veto does not apply: a person
     * against a blown sky is still a photograph.
     */
    const val DEAD_SCENE_CLIP: Float = 0.98f

    /** Two frames closer than this on every edge are the same photograph; one is kept. */
    private const val DUPLICATE_TOLERANCE: Float = 1e-3f

    /**
     * Where the anchor sits inside a candidate frame, as a fraction of the frame's own width and
     * height.
     *
     * The four thirds intersections are the placements the product exists to produce; the four
     * phi intersections are included because [CompositionTerms.subjectPlacement] credits them
     * too, and offering only thirds would mean the search could never find the phi placement the
     * scorer would rate highest. The centre is included because it must be *reachable* - a
     * centred frame has to be scoreable, or the finder could not be shown to prefer a thirds
     * frame over it.
     *
     * Order matters twice: it is the search order, and it is the last tie-break, so the grid
     * placements are listed before the centre. A tie must never be settled in favour of the dead
     * centre, which is the one composition the product exists to argue against.
     */
    private val PLACEMENTS: List<Placement> = listOf(
        Placement(1f / 3f, 1f / 3f),
        Placement(2f / 3f, 1f / 3f),
        Placement(1f / 3f, 2f / 3f),
        Placement(2f / 3f, 2f / 3f),
        Placement(0.382f, 0.382f),
        Placement(0.618f, 0.382f),
        Placement(0.382f, 0.618f),
        Placement(0.618f, 0.618f),
        Placement(0.5f, 0.5f)
    )

    /**
     * Frame sizes to try, expressed as the share of the frame the anchor box is asked to fill.
     *
     * A fill above 1 means the frame is SMALLER than the anchor box - a detail of the subject,
     * which is what the UX spec asks for when the subject is larger than any aesthetic frame
     * ("a face, a pair of hands, an architectural edge"). A fill below 1 means the frame is
     * larger than the anchor, i.e. the subject sits in its surroundings. The ladder spans both
     * because which one is right is a property of the scene, decided by the terms, not by a
     * constant.
     *
     * WHY these values: they are roughly geometric (each step about 1.4x the last), so no two
     * neighbours are so close that the winner is decided by float noise, and the ladder is dense
     * enough around 0.5-0.9, where most real frames land.
     */
    private val ANCHOR_FILLS: List<Float> = listOf(
        2.4f, 1.6f, 1.15f, 0.92f, 0.8f, 0.66f, 0.52f, 0.4f, 0.3f, 0.22f
    )

    /**
     * How far the anchor must move, in normalised picture units, before a published frame is
     * allowed to move at all. 1.5% of the picture.
     *
     * WHY 1.5%: on the recorded session's 720-pixel analysis buffer it is about 11 px, and on a
     * 1080-wide preview about 16 px - small enough that a movement below it reads as the box
     * being pinned rather than floating, and large enough that a deliberate pan clears it in a
     * single frame (a slow pan sweeps 2-3% of the frame per frame, a quick one far more). It is
     * also an order of magnitude above the per-frame wobble of a re-detected subject box, which
     * is a few tenths of a percent, so tremor cannot accumulate into a creep: 1.5% is the
     * distance at which the scene has genuinely changed, not merely been re-measured.
     */
    const val SETTLE_THRESHOLD: Float = 0.015f

    /**
     * The aesthetic frame for [features], anchored on [subject] when one is given.
     *
     * @param features the scene as the analyser measured it. Its [SceneFeatures.frameAspect] is
     *   what turns a normalised rect into a pixel aspect, so it is not optional.
     * @param subject the detector's box for the subject, or null when it found none. A box that
     *   overhangs the picture is clipped to the visible part rather than rejected: the part the
     *   camera can see is the part that can be composed. When null, [SceneFeatures.subjectBounds]
     *   is used if it is usable, and the salient region if not.
     */
    fun find(features: SceneFeatures, subject: NormRect?): AestheticResult =
        solve(features, subject).result

    /**
     * The aesthetic frame for [features], held still by [stabilizer].
     *
     * This is the entry point the live camera uses, and [find] is the one a single scan uses.
     * The difference is the drift: the finder re-solves from scratch on every frame, so a subject
     * whose detected box wobbles by a fraction of a percent produces a slightly different anchor
     * and therefore a slightly different frame - the frame follows the smoothed subject, the
     * smoothing never settles, and the box crawls across the screen after the user has stopped
     * moving ("it is being moved very slowly").
     *
     * WHY the state is here, in a caller-owned object, and not inside [AestheticFinder]: the
     * finder is a pure function of the scene, deliberately - it is shared, called from more than
     * one place and tested by equality of two calls - and a mutable "last published frame" field
     * inside it would make it neither thread safe nor deterministic. "Has the scene moved since
     * the last publish" is a property of the SESSION, not of the scene, so it belongs to
     * something the session owns. The rule itself is one line of [AestheticFrameStabilizer], and
     * the anchor it is measured on is the anchor the finder actually used - including the
     * projected one for a subject cut by the picture edge - which is why the wiring lives here
     * rather than in the caller.
     *
     * @param stabilizer one per scan; see [AestheticFrameStabilizer].
     */
    fun findStable(
        features: SceneFeatures,
        subject: NormRect?,
        stabilizer: AestheticFrameStabilizer
    ): AestheticResult {
        val solved = solve(features, subject)
        val found = solved.result
        val anchor = solved.anchor
        if (found !is AestheticResult.Found || anchor == null) {
            // A refusal clears the held frame: the next frame found is a new decision, not a
            // continuation of one the user has already stopped seeing.
            stabilizer.reset()
            return found
        }
        return AestheticResult.Found(
            best = stabilizer.stabilise(anchor.x, anchor.y, found.best),
            alternatives = found.alternatives
        )
    }

    /** The finder's answer together with the anchor it was anchored on, for [findStable]. */
    private data class Solved(val anchor: Anchor?, val result: AestheticResult)

    /** The body of [find]: anchor, search, score, decide. */
    private fun solve(features: SceneFeatures, subject: NormRect?): Solved {
        val anchor = anchorFor(features, subject)
            ?: return Solved(null, AestheticResult.NothingWorthFraming)
        val scored = candidates(features, anchor)
        if (scored.isEmpty()) return Solved(anchor, AestheticResult.NothingWorthFraming)
        val best = scored.first()
        if (best.score < MIN_WORTH_SCORE) return Solved(anchor, AestheticResult.NothingWorthFraming)
        return Solved(
            anchor = anchor,
            result = AestheticResult.Found(
                best = best,
                alternatives = scored.drop(1).take(MAX_ALTERNATIVES)
            )
        )
    }

    /**
     * Scores one frame the caller already has in mind - the frame the user drew, or a frame
     * another rule proposed - against the same rules [find] uses.
     *
     * WHY this is public: the Framed interaction lets the user size the frame by hand, so the
     * app must be able to say how good *that* frame is, and the alternative is a second scoring
     * path that would drift. It is also how the "thirds beats centred" property is tested: the
     * ordering of two scores is the claim, so the test has to be able to ask for a specific
     * frame's score.
     *
     * @return the scored frame, or null when [rect] is not a legal frame at all - not inside the
     *   edge margin, not a declared aspect, or degenerate. Null rather than a low score because
     *   a frame that is flush to two opposite edges is not a worse frame, it is not a frame.
     */
    fun evaluate(features: SceneFeatures, subject: NormRect?, rect: NormRect): AestheticCandidate? {
        val anchor = anchorFor(features, subject) ?: return null
        if (!isLegal(rect, features.safeFrameAspect)) return null
        return score(rect, anchor, features, 0, CALLER_SUPPLIED).candidate
    }

    /**
     * True when [rect] is a frame this finder would ever draw on a picture of [frameAspect]:
     * a declared aspect within [ASPECT_TOLERANCE], inside the unit square, and keeping
     * [EDGE_MARGIN] from all four edges.
     *
     * Exposed so the rule can be asserted directly on a frame that was produced somewhere else -
     * the recorded `0.13,0.00,0.88,1.00` band included - instead of only through scenes that
     * happen to produce one.
     */
    fun isLegal(rect: NormRect, frameAspect: Float): Boolean {
        if (!rect.isValid()) return false
        if (rect.width < MIN_FRAME_SIDE || rect.height < MIN_FRAME_SIDE) return false
        if (rect.area < MIN_FRAME_AREA) return false
        if (rect.left < EDGE_MARGIN - NormRect.EDGE_TOLERANCE) return false
        if (rect.top < EDGE_MARGIN - NormRect.EDGE_TOLERANCE) return false
        if (rect.right > 1f - EDGE_MARGIN + NormRect.EDGE_TOLERANCE) return false
        if (rect.bottom > 1f - EDGE_MARGIN + NormRect.EDGE_TOLERANCE) return false
        return onDeclaredAspect(rect, frameAspect)
    }

    /**
     * True when [rect]'s PIXEL aspect matches one of the four shipped ratios within
     * [ASPECT_TOLERANCE].
     *
     * The pixel aspect of a normalised rect is `(width * frameWidth) / (height * frameHeight)`,
     * i.e. `(width / height) * frameAspect`. Getting this wrong is how a "3:4" frame ends up
     * 0.5625 wide on a 4:3 preview, so the conversion lives in exactly one place.
     */
    fun onDeclaredAspect(rect: NormRect, frameAspect: Float): Boolean {
        if (!rect.isValid() || !frameAspect.isFinite() || frameAspect <= 0f) return false
        val pixelAspect = (rect.width / rect.height) * frameAspect
        if (!pixelAspect.isFinite()) return false
        return CropAspect.values().any { aspect ->
            abs(pixelAspect - aspect.ratio) <= aspect.ratio * ASPECT_TOLERANCE
        }
    }

    /**
     * Normalised width / height for [aspect] on a picture of [frameAspect].
     *
     * Delegates to [CandidateGenerator.normalisedAspectFor] rather than repeating the
     * arithmetic: it is the one conversion both finders share, and a second copy is a second
     * thing that can be wrong. The name is local so the aspect maths reads as a single concept.
     */
    private fun normalisedAspectFor(aspect: CropAspect, frameAspect: Float): Float =
        CandidateGenerator.normalisedAspectFor(aspect, frameAspect)

    // ---- anchoring ------------------------------------------------------------------------

    /**
     * What a frame is anchored on.
     *
     * @property box the visible extent of the thing being composed: the subject when there is
     *   one, otherwise the salient region. Clipped to the picture, so tangency and headroom are
     *   measured against what the camera can actually see.
     * @property x anchor x, inside the usable region - see [anchorFor].
     * @property y anchor y, inside the usable region.
     * @property projectedFrom the subject's centre when that centre could not be used because it
     *   lay inside the margin band, otherwise null. Kept so the reason string can say the frame
     *   is anchored on the visible edge of a cut-off subject instead of silently pretending the
     *   centre was honoured.
     */
    private data class Anchor(
        val box: NormRect,
        val x: Float,
        val y: Float,
        val projectedFrom: Pair<Float, Float>?
    )

    /**
     * The anchor for this scene, or null when there is nothing to anchor a frame on.
     *
     * ## Why the subject's centre, and why it is projected rather than obeyed blindly
     *
     * The frame has to be anchored on something the user can see and aim at, and the subject's
     * centre is the point the guidance solver later walks to the middle of the viewfinder. So
     * every candidate frame contains it.
     *
     * A subject cut by the picture edge - a person walking out of frame, a face at the margin -
     * has its centre inside the [EDGE_MARGIN] band, where no legal frame can reach it. The two
     * honest options are to refuse the scene or to anchor on the nearest part of the subject that
     * a legal frame CAN hold; refusing would mean the app says "nothing worth framing" about a
     * face half in shot, which is both wrong and unhelpful, because panning slightly is exactly
     * the action the user should take. So the anchor is the subject's centre projected onto the
     * usable region, and the reason string records that this happened.
     *
     * ## Why the salient region when there is no subject
     *
     * The subject detector answers "is there a person/pet/product"; a doorway, a branch or a
     * lit window can be the photograph. With no subject, the salient region is the only thing the
     * scene offers to anchor on. With neither, there is nothing - see [isFeatureless].
     *
     * @param subject the detector's box, possibly overhanging the picture.
     */
    private fun anchorFor(features: SceneFeatures, subject: NormRect?): Anchor? {
        val given = subject?.let { clippedToPicture(it) }
        val fromScene = features.usableSubject
        val subjectBox = given ?: fromScene
        val saliencyBox = features.usableSaliency
        val box = subjectBox ?: saliencyBox ?: return null
        if (subjectBox == null && isFeatureless(features)) return null
        val lo = EDGE_MARGIN
        val hi = 1f - EDGE_MARGIN
        val rawX = box.cx
        val rawY = box.cy
        if (!rawX.isFinite() || !rawY.isFinite()) return null
        val x = rawX.coerceIn(lo, hi)
        val y = rawY.coerceIn(lo, hi)
        val projected = if (abs(x - rawX) > NormRect.EDGE_TOLERANCE ||
            abs(y - rawY) > NormRect.EDGE_TOLERANCE
        ) {
            rawX to rawY
        } else {
            null
        }
        return Anchor(box, x, y, projected)
    }

    /**
     * True when a scene with no subject has no photograph in it at all.
     *
     * WHY clipped fraction is the test: [SceneFeatures] carries no contrast or edge-energy
     * measurement - a flat scene arrives as a null saliency box, which is already handled by
     * having no anchor. What it does carry is how much of the picture is at pure white or pure
     * black, and a picture that is 98% either has no tonal range left to frame. Shadow clipping
     * is discounted by [CompositionTerms.SHADOW_CLIP_WEIGHT] for the reason documented there:
     * deep black can be deliberate, a blown highlight cannot.
     */
    private fun isFeatureless(features: SceneFeatures): Boolean {
        val highlights = features.clippedHighlights.coerceIn(0f, 1f)
        val shadows = features.clippedShadows.coerceIn(0f, 1f)
        return highlights + shadows * CompositionTerms.SHADOW_CLIP_WEIGHT >= DEAD_SCENE_CLIP
    }

    // ---- candidate generation -------------------------------------------------------------

    /**
     * Every legal frame for this anchor, scored, deduplicated and in winner order.
     *
     * The search is a product of three deterministic ladders - aspect, size, anchor placement -
     * so its cost is fixed and its result reproducible. It is a search rather than a formula
     * because the size of a good frame is a property of the scene: a formula would have to
     * assume one, and the UX spec says any such assumption is wrong.
     */
    private fun candidates(features: SceneFeatures, anchor: Anchor): List<AestheticCandidate> {
        val frameAspect = features.safeFrameAspect
        val usable = 1f - 2f * EDGE_MARGIN
        val scored = ArrayList<Ranked>()
        for ((aspectIndex, aspect) in CropAspect.values().withIndex()) {
            val na = normalisedAspectFor(aspect, frameAspect)
            if (!na.isFinite() || na <= 0f) continue
            val maxWidth = min(usable, usable * na)
            if (maxWidth < MIN_FRAME_SIDE) continue
            val widths = widthsFor(anchor.box, na, maxWidth)
            for ((sizeIndex, width) in widths.withIndex()) {
                val height = width / na
                for ((placementIndex, placement) in PLACEMENTS.withIndex()) {
                    val rect = place(anchor, width, height, placement)
                    if (!isLegal(rect, frameAspect)) continue
                    if (!containsAnchor(rect, anchor)) continue
                    val order = aspectIndex * 10000 + sizeIndex * 100 + placementIndex
                    val origin = "aspect ${aspect.label} (${aspectIndex + 1}/" +
                        "${CropAspect.values().size}), size ${sizeIndex + 1}/${widths.size}, " +
                        "placement ${placementIndex + 1}/${PLACEMENTS.size}"
                    scored.add(score(rect, anchor, features, order, origin))
                }
            }
        }
        return deduplicate(scored)
    }

    /**
     * Frame widths to try for one aspect, tightest first.
     *
     * Two sources, because a frame's size has two plausible readings: what the anchor occupies
     * in the picture (so the frame is the anchor plus air, or a detail inside it) and what the
     * picture can hold (so the frame is a share of the usable region). Trying only the first
     * would produce no frame at all for a tiny salient speck; trying only the second would
     * ignore the subject, which is the failure the old generator had in reverse.
     *
     * Every width is clamped to [maxWidth] - the widest frame of this aspect that keeps
     * [EDGE_MARGIN] - so a large subject produces the largest legal frame rather than an
     * illegal one, and no candidate can ever reach the picture edge.
     */
    private fun widthsFor(box: NormRect, na: Float, maxWidth: Float): List<Float> {
        val raw = ArrayList<Float>(ANCHOR_FILLS.size * 2 + 4)
        for (fill in ANCHOR_FILLS) {
            if (fill <= 0f) continue
            // Fill by height: the frame's height is the anchor's height over the fill.
            raw.add((box.height / fill) * na)
            // Fill by width: the same reading on the other axis, which matters for a subject
            // that is much wider than it is tall - a group of people, a horizon line.
            raw.add(box.width / fill)
        }
        for (share in SHARES_OF_USABLE) {
            raw.add(maxWidth * share)
        }
        val out = ArrayList<Float>(raw.size)
        for (value in raw) {
            if (!value.isFinite() || value <= 0f) continue
            val clamped = min(value, maxWidth)
            if (clamped < MIN_FRAME_SIDE) continue
            if (out.any { abs(it - clamped) <= DUPLICATE_TOLERANCE }) continue
            out.add(clamped)
        }
        return out
    }

    /**
     * Places a frame of [width] x [height] so that the anchor lands on [placement] within it,
     * then slides it inside the margin band.
     *
     * The slide is a translation, never a resize: the frame keeps exactly the size the ladder
     * asked for, because that size is the analysis's answer. Sliding can move the anchor off the
     * requested placement, and when it does the placement term scores where the anchor actually
     * landed - so a frame that could not honour its placement is judged on the composition it
     * really has, not the one it was aiming for.
     */
    private fun place(anchor: Anchor, width: Float, height: Float, placement: Placement): NormRect {
        val lo = EDGE_MARGIN
        val left = clamp(anchor.x - placement.x * width, lo, 1f - lo - width)
        val top = clamp(anchor.y - placement.y * height, lo, 1f - lo - height)
        return NormRect(left, top, left + width, top + height)
    }

    /**
     * True when [rect] holds the anchor point.
     *
     * This is the anchoring invariant, checked rather than assumed: [place] is written so it
     * always holds, and a candidate that somehow broke it is dropped instead of being handed to
     * the guidance solver as a frame the subject is not in.
     */
    private fun containsAnchor(rect: NormRect, anchor: Anchor): Boolean =
        anchor.x >= rect.left - NormRect.EDGE_TOLERANCE &&
            anchor.x <= rect.right + NormRect.EDGE_TOLERANCE &&
            anchor.y >= rect.top - NormRect.EDGE_TOLERANCE &&
            anchor.y <= rect.bottom + NormRect.EDGE_TOLERANCE

    // ---- scoring --------------------------------------------------------------------------

    /**
     * Scores [rect] on the composition terms and writes the reason string.
     *
     * ## The terms and their weights
     *
     * Reused from [CompositionTerms], so this finder cannot disagree with the rest of the coach
     * about what a good composition is: [CompositionTerms.subjectPlacement] (0.26, the product
     * thesis: dead centre must lose), [CompositionTerms.edgeTangency] (0.20, a subject touching
     * the frame edge is a mistake, not a preference), [CompositionTerms.headroom] (0.12),
     * [CompositionTerms.negativeSpaceBalance] (0.12), [CompositionTerms.saliencyCoverage] (0.10)
     * and [CompositionTerms.clipping] (0.10).
     *
     * ## The three terms added for the 0.9.7 session
     *
     * The six above all judge the GEOMETRY of the crop: where the subject sits in it, how much
     * air surrounds it, whether an edge cuts it. On the owner's phone that set of judgements
     * converged, reliably, on a frame 0.55 x 0.73 of the picture - and every one of the six was
     * satisfied by it, because a crop that contains most of the scene has the subject well
     * inside its edges, generous headroom, balanced side space and full saliency retention. The
     * frame was geometrically impeccable and was not a photograph, which is what "the pictures
     * were not aesthetic as I see" means. So three terms judge the PICTURE:
     *
     *  - [CompositionTerms.sceneShare] (0.16) - how much of the scene the crop keeps. A frame is
     *    a decision about what to leave out; a crop that keeps most of the picture is the
     *    snapshot the user would have taken unaided.
     *  - [CompositionTerms.subjectContainment] (0.15) - whether the subject survived intact.
     *    Cutting through the body is the one failure a viewer reads instantly as a mistake.
     *  - [CompositionTerms.contentFill] (0.11) - whether the crop is about the subject or about
     *    the background around it.
     *
     * They are weighted to beat the drift toward the biggest legal crop (0.16 + 0.15 + 0.11 =
     * 0.42 of the renormalised sum, against 0.26 for placement) without being able to override a
     * real compositional defect on their own, and none of them is a rejection: a scene that
     * genuinely needs a wide frame still gets one, it just has to earn it.
     *
     * [CompositionTerms.horizon] is the one term deliberately left out. It is a property of the
     * scene, identical for every candidate, so it cannot change which frame wins - including it
     * would only scale every score by the same factor and make the reported number say more
     * about the horizon than about the frame. The tilt is reported to the user by the level
     * guidance verb, which is where a correction can actually be issued.
     *
     * The sum is renormalised by the weights actually used, so the score stays in 0..1 and
     * remains comparable across scenes with and without a saliency box.
     *
     * @param order position in the fixed generation order, used only as the final tie-break.
     * @param origin where this frame came from in the search, logged in the reason so a frame
     *   the user disagrees with can be traced back to the ladder step that proposed it.
     */
    private fun score(
        rect: NormRect,
        anchor: Anchor,
        features: SceneFeatures,
        order: Int,
        origin: String
    ): Ranked {
        val box = anchor.box
        val placement = CompositionTerms.subjectPlacement(rect, box)
        val tangency = CompositionTerms.edgeTangency(rect, box)
        val headroom = CompositionTerms.headroom(rect, topOfHead(features, box))
        val space = CompositionTerms.negativeSpaceBalance(rect, box)
        val saliency = CompositionTerms.saliencyCoverage(rect, features.usableSaliency)
        val clipping = CompositionTerms.clipping(
            features.clippedHighlights,
            features.clippedShadows
        )
        val share = CompositionTerms.sceneShare(rect, box)
        val containment = CompositionTerms.subjectContainment(rect, box)
        val fill = CompositionTerms.contentFill(rect, box, features.usableSaliency)

        val rules = listOf(
            Rule.PLACEMENT to placement,
            Rule.TANGENCY to tangency,
            Rule.HEADROOM to headroom,
            Rule.SPACE to space,
            Rule.SALIENCY to saliency,
            Rule.CLIPPING to clipping,
            Rule.SCENE_SHARE to share,
            Rule.CONTAINMENT to containment,
            Rule.CONTENT_FILL to fill
        )
        var total = 0f
        var weight = 0f
        var dominant = rules.first()
        var dominantContribution = -1f
        for (rule in rules) {
            val w = rule.first.weight
            val contribution = rule.second * w
            total += contribution
            weight += w
            // Strictly greater, so a tie keeps the earlier rule: the order of `rules` is the
            // documented tie-break, and it is a list literal rather than a map on purpose.
            if (contribution > dominantContribution) {
                dominantContribution = contribution
                dominant = rule
            }
        }
        val score = if (weight <= 0f) 0f else clamp01(total / weight)
        return Ranked(
            candidate = AestheticCandidate(
                rect = rect,
                score = score,
                reason = reason(dominant.first, dominant.second, rect, anchor, features, origin)
            ),
            order = order
        )
    }

    /**
     * The top of the subject's head in frame coordinates, or the top of its box when no face was
     * found.
     *
     * WHY the face box when there is one: headroom is the space above the CROWN, and on a
     * half-length portrait the subject box starts at the chest, so measuring from the box would
     * ask for headroom above the chest and over-crop the head. Falls back to the box because a
     * face detector that missed is not a reason to abstain.
     */
    private fun topOfHead(features: SceneFeatures, box: NormRect): Float? {
        val faces = features.faceBounds.filter { it.isValid() }
        if (faces.isNotEmpty()) return faces.minOf { it.top }
        return box.top
    }

    /**
     * The one-line explanation carried by every candidate.
     *
     * Names the rule with the largest weighted contribution - not the rule with the largest raw
     * value, because a 1.0 on a 0.10-weight term did not decide anything - and the measurement
     * behind it, plus the frame's aspect and its size as a share of the picture. That is what a
     * log needs to answer "why is the box there" without a rebuild.
     */
    private fun reason(
        rule: Rule,
        value: Float,
        rect: NormRect,
        anchor: Anchor,
        features: SceneFeatures,
        origin: String
    ): String {
        val detail = when (rule) {
            Rule.PLACEMENT -> {
                val px = rect.relativeX(anchor.box.cx)
                val py = rect.relativeY(anchor.box.cy)
                "anchor sits ${fmt(nearestGridDistance(px, py))} from the nearest grid " +
                    "intersection inside the frame"
            }
            Rule.TANGENCY -> {
                val clearance = min(
                    min(rect.relativeX(anchor.box.left), 1f - rect.relativeX(anchor.box.right)),
                    min(rect.relativeY(anchor.box.top), 1f - rect.relativeY(anchor.box.bottom))
                )
                "worst clearance to the frame edge is ${fmt(clearance)} of the frame"
            }
            Rule.HEADROOM -> {
                val top = topOfHead(features, anchor.box)
                val gap = if (top == null) Float.NaN else (top - rect.top) / rect.height
                "space above the subject is ${fmt(gap)} of the frame height"
            }
            Rule.SPACE -> {
                val left = rect.relativeX(anchor.box.left)
                val right = 1f - rect.relativeX(anchor.box.right)
                "side space is ${fmt(left)} left and ${fmt(right)} right"
            }
            Rule.SALIENCY -> {
                val salient = features.usableSaliency
                val kept = if (salient == null || salient.area <= 0f) {
                    Float.NaN
                } else {
                    rect.intersectionArea(salient) / salient.area
                }
                "keeps ${fmt(kept)} of the salient region"
            }
            Rule.CLIPPING ->
                "scene is ${fmt(features.clippedHighlights)} blown and " +
                    "${fmt(features.clippedShadows)} crushed"
            Rule.SCENE_SHARE ->
                "the frame is ${fmt(rect.area)} of the picture's area, against an ideal of " +
                    "${fmt(CompositionTerms.idealSceneShare(anchor.box))} for this subject"
            Rule.CONTAINMENT -> {
                val subjectArea = anchor.box.area
                val kept = if (subjectArea <= 0f) Float.NaN
                else rect.intersectionArea(anchor.box) / subjectArea
                "keeps ${fmt(kept)} of the subject whole"
            }
            Rule.CONTENT_FILL -> {
                val content = features.usableSubject ?: features.usableSaliency
                val cropArea = rect.area
                val subjectFill = if (content == null || cropArea <= 0f) Float.NaN
                else rect.intersectionArea(content) / cropArea
                "the subject fills ${fmt(subjectFill)} of the frame"
            }
        }
        val aspect = declaredAspectLabel(rect, features.safeFrameAspect)
        val size = "${fmt(rect.width)} x ${fmt(rect.height)} of the picture"
        val head = "${rule.label}: $detail (term ${fmt(value)} x weight ${fmt(rule.weight)})"
        val body = "$head; $aspect frame, $size; from $origin"
        val edge = anchor.projectedFrom
        if (edge == null) return body
        return "$body; anchored on the visible edge of a subject cut by the picture at " +
            "(${fmt(edge.first)}, ${fmt(edge.second)})"
    }

    /** Distance from ([px], [py]) to the nearest of the eight grid intersections. */
    private fun nearestGridDistance(px: Float, py: Float): Float {
        if (!px.isFinite() || !py.isFinite()) return Float.NaN
        var nearest = Float.MAX_VALUE
        for (placement in GRID_POINTS) {
            val dx = px - placement.x
            val dy = py - placement.y
            val d = sqrt(dx * dx + dy * dy)
            if (d < nearest) nearest = d
        }
        return nearest
    }

    /** The shipped ratio label whose pixel aspect [rect] matches, for the reason string. */
    private fun declaredAspectLabel(rect: NormRect, frameAspect: Float): String {
        if (!rect.isValid() || !frameAspect.isFinite() || frameAspect <= 0f) return "unknown"
        val pixelAspect = (rect.width / rect.height) * frameAspect
        val nearest = CropAspect.values().minByOrNull { abs(it.ratio - pixelAspect) }
        return nearest?.label ?: "unknown"
    }

    // ---- ordering and de-duplication ------------------------------------------------------

    /**
     * Sorted by score, then by generation order, with duplicate frames collapsed.
     *
     * WHY an explicit order: two frames can score identically - and on a real scene they often
     * do, because the placement term saturates at 1.0 for every frame that puts the anchor
     * exactly on a grid point, which is most of this candidate set. Without a stated tie-break
     * the winner would depend on list order that a refactor could change silently, and the user
     * would see the box jump between two taps on the same scene - the jitter the spec forbids.
     *
     * The order is: score descending, then aspect in declaration order (3:4 first, the sensor's
     * own portrait aspect), then the size ladder in the order it was generated, then the
     * placement ladder. The size ladder is generated TIGHTEST FIRST, so a tie goes to the
     * tighter frame - deliberately, and never to the widest one. A tight frame is a window with a
     * centre the user can aim at; a wide one is on its way to being the band this rewrite exists
     * to remove, and the recorded band was produced precisely by an algorithm that always chose
     * the largest crop of its aspect.
     */
    private fun deduplicate(scored: List<Ranked>): List<AestheticCandidate> {
        val sorted = scored.sortedWith(
            compareByDescending<Ranked> { it.candidate.score }.thenBy { it.order }
        )
        val out = ArrayList<AestheticCandidate>(sorted.size)
        for (entry in sorted) {
            if (out.any { sameFrame(it.rect, entry.candidate.rect) }) continue
            out.add(entry.candidate)
        }
        return out
    }

    private fun sameFrame(a: NormRect, b: NormRect): Boolean =
        abs(a.left - b.left) <= DUPLICATE_TOLERANCE &&
            abs(a.top - b.top) <= DUPLICATE_TOLERANCE &&
            abs(a.right - b.right) <= DUPLICATE_TOLERANCE &&
            abs(a.bottom - b.bottom) <= DUPLICATE_TOLERANCE

    // ---- geometry helpers -----------------------------------------------------------------

    /** [box] intersected with the picture, or null when nothing of it is on screen. */
    private fun clippedToPicture(box: NormRect): NormRect? {
        if (!box.left.isFinite() || !box.top.isFinite()) return null
        if (!box.right.isFinite() || !box.bottom.isFinite()) return null
        val left = box.left.coerceIn(0f, 1f)
        val top = box.top.coerceIn(0f, 1f)
        val right = box.right.coerceIn(0f, 1f)
        val bottom = box.bottom.coerceIn(0f, 1f)
        if (right - left <= 0f || bottom - top <= 0f) return null
        return NormRect(left, top, right, bottom)
    }

    private fun clamp(value: Float, lo: Float, hi: Float): Float = min(max(value, lo), max(lo, hi))

    private fun clamp01(value: Float): Float = when {
        !value.isFinite() -> 0f
        value < 0f -> 0f
        value > 1f -> 1f
        else -> value
    }

    /** A measurement, rounded to three decimals, for the reason string. Locale-independent. */
    private fun fmt(value: Float): String {
        if (!value.isFinite()) return "n/a"
        return ((value * 1000f).roundToInt() / 1000f).toString()
    }

    /**
     * A scored candidate with the position it was generated at.
     *
     * The order is carried beside the candidate rather than encoded in the reason string: the
     * reason is for humans and logs, so it must never be parsed back into a decision.
     */
    private data class Ranked(val candidate: AestheticCandidate, val order: Int)

    /** A point inside a frame, as a fraction of that frame's width and height. */
    private data class Placement(val x: Float, val y: Float)

    /** The eight grid intersections [CompositionTerms] scores against, for the reason string. */
    private val GRID_POINTS: List<Placement> = listOf(
        Placement(1f / 3f, 1f / 3f),
        Placement(2f / 3f, 1f / 3f),
        Placement(1f / 3f, 2f / 3f),
        Placement(2f / 3f, 2f / 3f),
        Placement(0.382f, 0.382f),
        Placement(0.618f, 0.382f),
        Placement(0.382f, 0.618f),
        Placement(0.618f, 0.618f)
    )

    /** Reason marker for a frame the caller supplied rather than the search: not from a ladder. */
    private const val CALLER_SUPPLIED: String = "a caller-supplied frame"

    /** Shares of the widest legal frame, so the ladder can also propose a frame nothing fills. */
    private val SHARES_OF_USABLE: List<Float> = listOf(0.88f, 0.72f, 0.56f, 0.42f, 0.3f, 0.2f)

    /**
     * The six composition rules, with the weight each carries.
     *
     * An enum rather than a list of pairs so the reason string and the scoring loop cannot
     * disagree about which rule is which, and so the weights are declared in one place next to
     * the name that will be logged.
     */
    private enum class Rule(val label: String, val weight: Float) {
        PLACEMENT("rule of thirds", CompositionTerms.WEIGHT_SUBJECT_PLACEMENT),
        TANGENCY("tangency margin", CompositionTerms.WEIGHT_EDGE_TANGENCY),
        HEADROOM("headroom", CompositionTerms.WEIGHT_HEADROOM),
        SPACE("negative-space balance", CompositionTerms.WEIGHT_NEGATIVE_SPACE),
        SALIENCY("saliency retention", CompositionTerms.WEIGHT_SALIENCY),
        CLIPPING("clipping", CompositionTerms.WEIGHT_CLIPPING),
        SCENE_SHARE("scene share", CompositionTerms.WEIGHT_SCENE_SHARE),
        CONTAINMENT("subject containment", CompositionTerms.WEIGHT_SUBJECT_CONTAINMENT),
        CONTENT_FILL("subject fill", CompositionTerms.WEIGHT_CONTENT_FILL)
    }
}

/**
 * Holds a published frame still while the scene is still.
 *
 * ## The fault this exists for
 *
 * On the owner's phone the drawn box crept: `from target=0.36,0.13,0.91,0.86`, then
 * `0.34,0.10,0.89,0.84`, then `0.31,0.05,0.86,0.79`, then `0.24,0.13,0.79,0.86` - a box sliding
 * slowly across the screen while the user held the phone as still as a hand can hold it. The
 * cause is structural, not a bug in one term: the finder re-solves on every frame from a
 * subject box that is re-detected every frame, so a detection that moves by a fifth of a
 * percent produces a different anchor, a different winning candidate and a frame that has
 * moved. Smoothed subject tracking does not fix it, because smoothing never converges - it
 * approaches the mean of a signal that keeps moving.
 *
 * ## The rule
 *
 * Once a frame has been published, a new frame is published only when the anchor has moved at
 * least [AestheticFinder.SETTLE_THRESHOLD] (1.5% of the picture) from the anchor the published
 * frame was chosen on. Below that, the SAME [AestheticCandidate] object is returned - not a
 * re-derived rect that happens to be close, the identical object - so the frame is byte-for-byte
 * still ("the same scene held still must produce the same box within a pixel or two, not a box
 * that crawls").
 *
 * WHY the held anchor is not updated while the frame is held: the threshold has to accumulate.
 * If every jittery frame re-recorded the anchor, a subject drifting steadily at half the
 * threshold per frame would never trip it and the box would crawl anyway - which is the original
 * bug, reached from the other side.
 *
 * WHY this does not break "the box travels with the scene": the threshold is smaller than any
 * pan the user makes on purpose, so the first frame of a real pan releases it, and the new
 * candidate is anchored on the new anchor - the frame then moves by exactly the scene's
 * displacement, as the spec requires. What it stops is the sub-threshold part, which is the part
 * that is noise.
 *
 * Not thread safe: one instance per scan, touched only from the frame loop. It holds no lock
 * because a lock here would be a lie - the state is per-session by construction.
 */
class AestheticFrameStabilizer(
    private val threshold: Float = AestheticFinder.SETTLE_THRESHOLD
) {

    /** The frame currently on screen, or null before the first publish. */
    var published: AestheticCandidate? = null
        private set

    private var publishedAnchorX: Float = 0f
    private var publishedAnchorY: Float = 0f

    /**
     * The frame to draw for this anchor: [candidate] if the scene has moved, otherwise the frame
     * already on screen.
     *
     * @param anchorX the anchor the finder used for this frame, in normalised picture units.
     * @param anchorY the same on the other axis.
     * @param candidate the frame the finder just chose.
     */
    fun stabilise(
        anchorX: Float,
        anchorY: Float,
        candidate: AestheticCandidate
    ): AestheticCandidate {
        val held = published
        if (held != null && !hasMoved(anchorX, anchorY)) return held
        published = candidate
        publishedAnchorX = anchorX
        publishedAnchorY = anchorY
        return candidate
    }

    /** Forgets the held frame, so the next one is a fresh decision. */
    fun reset() {
        published = null
        publishedAnchorX = 0f
        publishedAnchorY = 0f
    }

    /**
     * True when the anchor has moved at least [threshold] from the published one, on either
     * axis.
     *
     * The larger of the two axes rather than the Euclidean distance, because the two disagree in
     * exactly the case that matters: a box sliding sideways by 1.4% and down by 1.4% has moved
     * 2% on screen - clearly visible - while its Euclidean displacement from the published anchor
     * is only 1.98%, and a per-axis reading of either one alone is 1.4%. Taking the maximum is
     * the conservative reading: any axis that has moved further than the threshold has moved
     * enough to be seen.
     */
    private fun hasMoved(anchorX: Float, anchorY: Float): Boolean {
        val dx = abs(anchorX - publishedAnchorX)
        val dy = abs(anchorY - publishedAnchorY)
        if (!dx.isFinite() || !dy.isFinite()) return true
        return max(dx, dy) >= threshold
    }
}

/**
 * The aesthetic frame for this scene, as a pure function.
 *
 * The entry point the coach calls. See [AestheticFinder] for the rules it enforces and for why
 * it supersedes [CandidateGenerator] and [FrameScorer]; this is a top-level function so a caller
 * can treat frame-finding as a function of the scene rather than as a service it has to hold.
 *
 * Deterministic: the same [features] and [subject] always give the same frame, score and reason.
 */
fun findAestheticFrame(features: SceneFeatures, subject: NormRect?): AestheticResult =
    AestheticFinder.find(features, subject)
