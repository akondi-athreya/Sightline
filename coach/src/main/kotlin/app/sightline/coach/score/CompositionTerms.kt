package app.sightline.coach.score

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * The seven photographic composition terms, each a pure function of a candidate crop and the
 * scene, each returning a score in 0..1 where 1 is "a good photograph" and 0 is "reject".
 *
 * WHY these seven and why these weights: a crop can fail in a small number of ways that a
 * photographer fixes by moving, and each of those ways maps to one term. The weights encode
 * two different jobs, and it is worth being explicit about the split because it is easy to
 * misread a weighted sum:
 *
 *  - Terms that discriminate BETWEEN crops (0.80 in total): [subjectPlacement] 0.26,
 *    [edgeTangency] 0.20, [headroom] 0.12, [negativeSpaceBalance] 0.12,
 *    [saliencyCoverage] 0.10. These change as the crop moves, so they are what actually
 *    decides which candidate wins.
 *  - Terms that describe the SCENE, not the crop (0.20 in total): [horizon] 0.10,
 *    [clipping] 0.10. A tilt and a blown sky are identical for every candidate - tightening
 *    the crop does not straighten the horizon - so these add a constant to every candidate's
 *    score. They do not change the ranking; they lower the reported confidence and tell the
 *    app to say "straighten" or "change exposure" before firing. That is deliberate: a
 *    scorer that let an un-croppable defect decide the crop would be picking a bad crop for
 *    a reason cropping cannot fix.
 *
 * The weights sum to 1.0, so a total score reads directly as "percent of a good photograph",
 * which is what the UI copy needs ("good frame, tap to shoot" vs "tilted - straighten first").
 *
 * Every function here is total: no exceptions, no null dereferences, defined on any input the
 * analyser can hand over, including degenerate boxes. A scorer that throws mid-scan would
 * take the camera down with it.
 */
object CompositionTerms {

    // ---- weights ------------------------------------------------------------------------

    /**
     * Heaviest weight by design.
     *
     * Subject placement is the entire product thesis: a subject parked dead centre is the
     * shot everyone already takes, and it is why the app exists. If this term were not the
     * largest, the "find the shot" button would routinely return the frame the user is
     * already looking at.
     */
    const val WEIGHT_SUBJECT_PLACEMENT = 0.26f

    /**
     * Second heaviest, because its failure is fatal rather than merely dull.
     *
     * A subject that touches or crosses the crop edge does not read as "slightly worse" - it
     * reads as a mistake, and the user rejects the frame instantly. It needs enough weight to
     * veto an otherwise perfect placement.
     */
    const val WEIGHT_EDGE_TANGENCY = 0.20f

    /** Cheap to fix by cropping, and the classic phone-portrait failure. */
    const val WEIGHT_HEADROOM = 0.12f

    /** A guard rail: catches the subject jammed into a corner or adrift in a void. */
    const val WEIGHT_NEGATIVE_SPACE = 0.12f

    /** Real, but global: see the class KDoc on why it cannot reorder candidates. */
    const val WEIGHT_HORIZON = 0.10f

    /** Same reasoning as [WEIGHT_HORIZON] - a scene property, not a crop property. */
    const val WEIGHT_CLIPPING = 0.10f

    /**
     * The weakest term, deliberately.
     *
     * Saliency is the least reliable signal in the record (it fires on bright edges, on
     * reflected sky, on a red anorak in the background) so it is allowed to tip a close
     * decision, never to make one.
     */
    const val WEIGHT_SALIENCY = 0.10f

    /** Score returned when a term has nothing to say about this scene. */
    const val NEUTRAL = 0.5f

    // ---- constants ----------------------------------------------------------------------

    /** A horizon within this many degrees counts as level; see [horizon]. */
    const val HORIZON_LEVEL_EPSILON_DEGREES = 0.15f

    /** Score a non-level horizon decays toward as the tilt becomes obviously deliberate. */
    const val HORIZON_FLOOR = 0.10f

    /** How far above [HORIZON_FLOOR] a strong tilt recovers. */
    const val HORIZON_RECOVERY = 0.75f

    /** Degrees of tilt over which the recovery is ~63% complete. */
    const val HORIZON_RECOVERY_SCALE_DEGREES = 3.0f

    /** Space above the head, as a fraction of crop height, below which the crop reads cramped. */
    const val HEADROOM_MIN = 0.06f

    /** Space above the head above which the subject starts to sink in the frame. */
    const val HEADROOM_MAX = 0.20f

    /** Additional headroom, beyond [HEADROOM_MAX], that drives the score to zero. */
    const val HEADROOM_DECAY = 0.40f

    /** Side space, as a fraction of crop width, below which the subject looks jammed. */
    const val SIDE_SPACE_MIN = 0.04f

    /** Side space above which that side becomes a dead void. */
    const val SIDE_SPACE_MAX = 0.55f

    /**
     * Clearance, as a fraction of the crop dimension, at or below which a subject edge reads
     * as "touching" the frame. 4% of a 1000px crop is 40px - about the width of a thumb, and
     * reliably perceived as touching.
     */
    const val TANGENCY_MARGIN = 0.04f

    /** Clearance that earns full marks on [edgeTangency]. */
    const val CLEARANCE_FOR_FULL_SCORE = 0.08f

    /**
     * Crushed shadows are discounted relative to blown highlights.
     *
     * On a phone sensor a blown highlight is unrecoverable - the channel is saturated and no
     * data exists - whereas a crushed shadow is noisy but usually still liftable, and deep
     * black is a legitimate part of a high-contrast scene. Punishing them equally would push
     * the scorer away from the moody frames that are worth keeping.
     */
    const val SHADOW_CLIP_WEIGHT = 0.8f

    /**
     * Saliency fill of the crop at which the "is the subject big enough" factor saturates.
     *
     * Set low (8%) on purpose: this factor exists only to catch a salient speck marooned in a
     * huge crop, not to reward tightening the crop. An earlier version saturated at 25% and
     * systematically preferred the narrowest candidate, which meant a scene whose subject was
     * already perfectly placed got cropped in anyway - the opposite of what the user asked for.
     */
    const val SALIENCY_FILL_FOR_FULL_CREDIT = 0.08f

    /**
     * Share of the saliency term that is not frame retention; see [saliencyCoverage].
     *
     * A crop of the whole frame scores 1.0 on retention, a tiny crop scores 0.85, so keeping
     * more of the scene is worth at most 1.5% of the total score - enough to settle a tie
     * between two aspects that are compositionally identical, never enough to override a real
     * compositional defect.
     */
    const val FRAME_RETENTION_FLOOR = 0.85f

    /** Spread of the placement Gaussian, in frame units; see [subjectPlacement]. */
    const val PLACEMENT_SIGMA = 0.15f

    private const val THIRD_ONE = 1f / 3f
    private const val THIRD_TWO = 2f / 3f
    private const val PHI_LOW = 0.382f
    private const val PHI_HIGH = 0.618f

    /**
     * The eight points a subject centre can sit on and still be "on the grid": the four
     * thirds intersections and the four phi (golden-section) intersections.
     *
     * WHY both: the rule of thirds is the folk rule everyone has heard; the 1:1.618 division
     * is the one landscape painters actually used. They differ by about 5% of the frame, far
     * less than the eye can distinguish, so a subject on either reads as deliberately placed.
     * Scoring only one of them would punish a crop for being on the *other* grid, which is
     * exactly the kind of arbitrary verdict that makes an auto-crop feel wrong.
     */
    private val GRID_INTERSECTIONS: List<Pair<Float, Float>> = listOf(
        THIRD_ONE to THIRD_ONE,
        THIRD_TWO to THIRD_ONE,
        THIRD_ONE to THIRD_TWO,
        THIRD_TWO to THIRD_TWO,
        PHI_LOW to PHI_LOW,
        PHI_HIGH to PHI_LOW,
        PHI_LOW to PHI_HIGH,
        PHI_HIGH to PHI_HIGH
    )

    // ---- 1. subject placement -----------------------------------------------------------

    /**
     * How close the subject's centre sits to a thirds or phi intersection, inside the crop.
     *
     * PHOTOGRAPHIC REASON: the eye does not rest in the middle of a frame; it travels, and a
     * subject on a grid intersection stops that travel with a small, satisfying tension. A
     * subject dead centre is static - it divides the frame into two equal, inert halves and
     * the picture stops moving. That is the amateur default this product exists to correct,
     * and it is why this term carries the largest weight.
     *
     * The falloff is Gaussian rather than linear so that being *nearly* on the point is
     * genuinely rewarded and being a tenth of a frame away is not: a subject 3% of the frame
     * off the grid still scores 0.96, while the dead centre - 0.167 from the nearest phi
     * intersection and 0.236 from the nearest thirds one - scores about 0.29. A linear falloff
     * would have scored dead centre at 0.53, generous enough to let it win on the other terms,
     * which is the exact bug this test suite guards against. The sigma is tight because the
     * whole product premise is that dead centre must lose.
     *
     * Distance is measured in the crop's own normalised space, which is isotropic on purpose:
     * a photographer judges "is it on the third line" by looking at the grid drawn on screen,
     * and that grid is drawn at a third of each side, not at equal physical distances.
     */
    fun subjectPlacement(crop: NormRect, subject: NormRect?): Float {
        if (subject == null) return NEUTRAL
        if (!crop.isUpright) return 0f
        val px = crop.relativeX(subject.cx)
        val py = crop.relativeY(subject.cy)
        if (!px.isFinite() || !py.isFinite()) return 0f
        var nearest = Float.MAX_VALUE
        for (point in GRID_INTERSECTIONS) {
            val dx = px - point.first
            val dy = py - point.second
            val d = sqrt(dx * dx + dy * dy)
            if (d < nearest) nearest = d
        }
        val t = nearest / PLACEMENT_SIGMA
        return clamp01(exp(-t * t))
    }

    // ---- 2. headroom --------------------------------------------------------------------

    /**
     * Space above the top of the head, as a fraction of the crop height.
     *
     * PHOTOGRAPHIC REASON: headroom is the single most-failed thing in a phone portrait. With
     * none, the crown is jammed against the top edge and the subject reads as trapped and
     * claustrophobic - and if the top edge cuts the head, the subject is decapitated. With
     * far too much, the subject sinks to the bottom of the frame and the picture becomes a
     * picture of a ceiling. Somewhere between roughly 6% and 20% of the crop height the
     * subject sits in the frame and the space above reads as air rather than as error.
     *
     * Asymmetric on purpose: too little is worse than too much, so the cramped side rises
     * steeply from zero and the excessive side decays gently to zero at 60% headroom.
     *
     * @param topOfHead frame y of the top of the head (or of the subject when no face was
     *   found), or null when neither exists, in which case the term abstains.
     */
    fun headroom(crop: NormRect, topOfHead: Float?): Float {
        if (topOfHead == null || !crop.isUpright) return NEUTRAL
        if (!topOfHead.isFinite()) return NEUTRAL
        val gap = (topOfHead - crop.top) / crop.height
        return when {
            gap <= 0f -> 0f
            gap < HEADROOM_MIN -> gap / HEADROOM_MIN
            gap <= HEADROOM_MAX -> 1f
            else -> max(0f, 1f - (gap - HEADROOM_MAX) / HEADROOM_DECAY)
        }
    }

    // ---- 3. negative-space balance ------------------------------------------------------

    /**
     * Whether the empty space either side of the subject is sane.
     *
     * PHOTOGRAPHIC REASON: "not lopsided" is easy to get wrong. A subject on the left third
     * with two thirds of the frame open to its right is *balanced* - that is leading space,
     * and it is the point of the thirds rule. A term that punished asymmetry would fight the
     * placement term and cancel the product. What is genuinely unbalanced is the two extremes:
     * a subject jammed so close to one edge that it has no air (starved), or a small subject
     * marooned in a wide empty field with more than half the crop dead on one side (a void).
     * So this term is a guard rail against those two failures and abstains in between.
     *
     * Vertical space is deliberately not measured here: headroom owns the top, and the bottom
     * edge is the ground the subject stands on, which cropping rarely improves.
     */
    fun negativeSpaceBalance(crop: NormRect, subject: NormRect?): Float {
        if (subject == null || !crop.isUpright) return NEUTRAL
        val leftSpace = crop.relativeX(subject.left)
        val rightSpace = 1f - crop.relativeX(subject.right)
        if (!leftSpace.isFinite() || !rightSpace.isFinite()) return 0f
        if (leftSpace + rightSpace <= 0f) return NEUTRAL
        val starved = max(0f, SIDE_SPACE_MIN - min(leftSpace, rightSpace)) / SIDE_SPACE_MIN
        val void = max(
            max(0f, leftSpace - SIDE_SPACE_MAX),
            max(0f, rightSpace - SIDE_SPACE_MAX)
        ) / (1f - SIDE_SPACE_MAX)
        return clamp01(1f - (starved * 0.7f + void * 0.9f))
    }

    // ---- 4. edge tangency ---------------------------------------------------------------

    /**
     * Clearance between the subject and each edge of the crop.
     *
     * PHOTOGRAPHIC REASON: this is the term that decides whether the one-tap frame is usable
     * at all. When a subject touches or crosses the frame edge the eye cannot resolve where
     * it ends, the picture feels sliced rather than composed, and the shot reads as an
     * accident. A sliver of background a few pixels wide is the worst case of all - too small
     * to be space, too large to be a clean cut - which is why anything inside
     * [TANGENCY_MARGIN] is heavily penalised rather than mildly.
     *
     * A crop that does not even contain the subject returns 0: cutting the subject out of its
     * own photograph is not a lesser error than clipping it.
     *
     * Deliberately linear from 0 at the edge to 1 at [CLEARANCE_FOR_FULL_SCORE], so that the
     * gradient is usable: the search can tell "two percent better clearance" from "one percent
     * better", which a step function would hide.
     */
    fun edgeTangency(crop: NormRect, subject: NormRect?): Float {
        if (subject == null) return NEUTRAL
        if (!crop.isUpright) return 0f
        val clearanceLeft = crop.relativeX(subject.left)
        val clearanceRight = 1f - crop.relativeX(subject.right)
        val clearanceTop = crop.relativeY(subject.top)
        val clearanceBottom = 1f - crop.relativeY(subject.bottom)
        val worst = min(
            min(clearanceLeft, clearanceRight),
            min(clearanceTop, clearanceBottom)
        )
        if (!worst.isFinite() || worst <= 0f) return 0f
        return clamp01(worst / CLEARANCE_FOR_FULL_SCORE)
    }

    // ---- 5. horizon ---------------------------------------------------------------------

    /**
     * Horizon tilt, with a deliberately non-monotone response: the worst place to be is
     * *nearly* level.
     *
     * PHOTOGRAPHIC REASON: the eye uses gravity as a reference and is brutally sensitive to a
     * horizon that is almost but not quite level - 0.5 degrees reads as sloppy, as a photo
     * taken in a hurry, and the viewer feels the error without being able to name it. A
     * strongly tilted horizon is different in kind: at 5 degrees and beyond it reads as a
     * choice (a Dutch angle, or a hillside where no level horizon exists), and the eye stops
     * looking for a horizontal that was never there. So the penalty is deepest just above
     * level and recovers as the tilt becomes unmistakably intentional. Exactly level is
     * perfect, because there is nothing to correct.
     *
     * The curve: 1.0 within [HORIZON_LEVEL_EPSILON_DEGREES], then
     * `FLOOR + RECOVERY * (1 - exp(-|tilt| / RECOVERY_SCALE))`. That gives about 0.22 at
     * 0.5 degrees and about 0.71 at 5 degrees - the near-level-but-not-level case is punished
     * three times as hard as the obvious tilt. The step at the epsilon is intentional and
     * documented: below sensor noise a horizon is level, and a smooth ramp through it would
     * reward a horizon that is 0.1 degrees off.
     */
    fun horizon(degrees: Float): Float {
        if (!degrees.isFinite()) return NEUTRAL
        val tilt = abs(degrees)
        if (tilt <= HORIZON_LEVEL_EPSILON_DEGREES) return 1f
        return clamp01(HORIZON_FLOOR + HORIZON_RECOVERY * (1f - exp(-tilt / HORIZON_RECOVERY_SCALE_DEGREES)))
    }

    // ---- 6. clipping --------------------------------------------------------------------

    /**
     * Blown highlights and crushed shadows, as fractions of the frame.
     *
     * PHOTOGRAPHIC REASON: clipping is the one photographic error that cannot be fixed later.
     * A blown highlight has no data left in it - the sky is a white shape, not a sky - and a
     * crushed shadow has lost whatever was in it. Both are additive failures: 10% blown plus
     * 10% crushed is twice the damage of either alone, so they are summed rather than
     * averaged. Shadows are discounted by [SHADOW_CLIP_WEIGHT] for the reason given there.
     *
     * This term is a property of the scene, identical for every candidate, so it lowers the
     * reported score and tells the app to fix exposure - it never reorders the crops.
     */
    fun clipping(clippedHighlights: Float, clippedShadows: Float): Float {
        val highlights = clamp01(clippedHighlights)
        val shadows = clamp01(clippedShadows)
        return clamp01(1f - (highlights + shadows * SHADOW_CLIP_WEIGHT))
    }

    // ---- 7. saliency coverage -----------------------------------------------------------

    /**
     * How much of the salient region the crop keeps, and whether it is a sensible share of the
     * crop.
     *
     * PHOTOGRAPHIC REASON: the salient region is what the eye goes to first, so a crop that
     * throws part of it away truncates the reason the picture exists - the classic auto-crop
     * failure of centring on a bright patch and slicing the subject out of the corner.
     *
     * Three factors, in decreasing order of size:
     *  - retention: what fraction of the salient region survives the crop.
     *  - fill: a small salient blob marooned in a huge crop is a picture of nothing in
     *    particular, so a crop where the salient region is a speck is discounted. This factor
     *    is deliberately weak (floor 0.6, full credit at [SALIENCY_FILL_FOR_FULL_CREDIT]).
     *  - frame retention: keep more of the scene when you can. A crop that throws away half
     *    the frame has to earn it - the reason a photographer moves their feet instead of
     *    zooming. Worth at most 15% of this term, so it settles ties between aspects that are
     *    compositionally identical (the subject already on a third) in favour of the wider
     *    crop, without ever overriding a real defect.
     *
     * Weakest weight in the set - see [WEIGHT_SALIENCY] - because saliency maps are the least
     * trustworthy signal the analyser produces.
     */
    fun saliencyCoverage(crop: NormRect, saliency: NormRect?): Float {
        if (saliency == null || !crop.isUpright) return NEUTRAL
        val salientArea = saliency.area
        if (salientArea <= 0f) return NEUTRAL
        val kept = crop.intersectionArea(saliency) / salientArea
        val fill = salientArea / crop.area
        val fillFactor = 0.6f + 0.4f * min(1f, fill / SALIENCY_FILL_FOR_FULL_CREDIT)
        val retention = FRAME_RETENTION_FLOOR + (1f - FRAME_RETENTION_FLOOR) * clamp01(crop.area)
        return clamp01(kept * fillFactor * retention)
    }

    // ---- combination --------------------------------------------------------------------

    /** The weighted sum of the seven terms, in 0..1. */
    fun combine(terms: TermScores): Float = clamp01(
        terms.subjectPlacement * WEIGHT_SUBJECT_PLACEMENT +
            terms.headroom * WEIGHT_HEADROOM +
            terms.negativeSpaceBalance * WEIGHT_NEGATIVE_SPACE +
            terms.edgeTangency * WEIGHT_EDGE_TANGENCY +
            terms.horizon * WEIGHT_HORIZON +
            terms.clipping * WEIGHT_CLIPPING +
            terms.saliencyCoverage * WEIGHT_SALIENCY
    )

    /** Sum of all seven weights; 1.0 by construction, asserted in the tests. */
    fun totalWeight(): Float = WEIGHT_SUBJECT_PLACEMENT + WEIGHT_HEADROOM +
        WEIGHT_NEGATIVE_SPACE + WEIGHT_EDGE_TANGENCY + WEIGHT_HORIZON +
        WEIGHT_CLIPPING + WEIGHT_SALIENCY

    private fun clamp01(value: Float): Float = when {
        !value.isFinite() -> 0f
        value < 0f -> 0f
        value > 1f -> 1f
        else -> value
    }
}
