package app.sightline.coach.score

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * The photographic composition terms, each a pure function of a candidate crop and the scene,
 * each returning a score in 0..1 where 1 is "a good photograph" and 0 is "reject".
 *
 * Ten terms in three groups. The first seven are the shared set: [combine] sums them, they
 * total 1.0, and both [FrameScorer] and [AestheticFinder] use them. The last three
 * ([sceneShare], [subjectContainment], [contentFill]) exist because the first seven judge a
 * crop's GEOMETRY - where the subject sits, how much air it has, whether an edge cuts it - and
 * geometry alone cannot tell a photograph from a snapshot: a crop that contains the whole
 * scene satisfies every one of them and is the snapshot the owner rejected ("the pictures were
 * not aesthetic as I see"). Those three judge the PICTURE: how much of the scene the crop
 * keeps, whether the subject survived intact, and whether the crop is about the subject or
 * about the background. They are finder-only, and [totalWeight] deliberately does not include
 * them, so [FrameScorer]'s arithmetic and its "sums to 1.0" contract are untouched.
 *
 * WHY these weights: a crop can fail in a small number of ways that a photographer fixes by
 * moving, and each of those ways maps to one term. The weights encode two different jobs, and
 * it is worth being explicit about the split because it is easy to misread a weighted sum:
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

    /**
     * The size preference: how much of the picture a deliberate frame should keep.
     *
     * WHY 0.16, and why a term rather than a rule: the recorded session settled on a frame
     * 0.55 x 0.73 of the picture - 40% of its area, most of its height - because no term in
     * the set had any opinion about size, so the largest crop that survived the other terms
     * won. A size BAND would be the wrong fix (the spec forbids one, and a fixed band is wrong
     * on some scene); a preference can be outvoted by a real defect, which is what a
     * preference should be able to be. 0.16 is heavy enough to beat the sum of what the older
     * terms leave between the recorded 40%-area frame and the frame the size preference wants
     * for that scene (30% of the picture), and light enough that a frame which cuts the subject
     * still loses on [WEIGHT_SUBJECT_CONTAINMENT] + [WEIGHT_EDGE_TANGENCY] rather than being
     * forced into a size it cannot have.
     */
    const val WEIGHT_SCENE_SHARE = 0.16f

    /**
     * The subject's survival: a crop that cuts through the body is not a slightly worse crop.
     *
     * WHY 0.15, just under [WEIGHT_EDGE_TANGENCY]: cutting the subject is the same class of
     * failure as clipping it against the edge, and the two must agree on how fatal it is -
     * tangency measures the CLEARANCE of a subject that is inside, this measures what happens
     * when it is not. It is a hair lower because [edgeTangency] already returns 0 for a crop
     * that loses part of the subject, so the two stack; 0.15 keeps the stack decisive without
     * letting a single term outvote the placement thesis on its own.
     */
    const val WEIGHT_SUBJECT_CONTAINMENT = 0.15f

    /**
     * Whether the picture is about the subject or about the background.
     *
     * WHY 0.11, below [WEIGHT_SALIENCY]: the two measure related things (this one uses the
     * subject box, [saliencyCoverage] uses the saliency box) and saliency maps are the less
     * trustworthy of the two signals, so the subject-based measure carries the larger share of
     * the pair while neither is allowed to decide a frame alone. It is above zero because a
     * crop that is 95% empty pavement around a distant figure is exactly the failure the owner
     * described, and no other term in the set notices it.
     */
    const val WEIGHT_CONTENT_FILL = 0.11f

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

    /**
     * How much bigger than the subject a deliberate frame is, in area.
     *
     * WHY 2.5: the frame is the subject plus air. A subject covering 40% of its frame has air on
     * all four sides without being marooned, and 40% is the share a portrait photographer
     * actually works with - the classic head-and-shoulders crop is roughly a face at 30-40% of
     * the frame. 2.5 is therefore the factor that turns "the subject" into "the photograph of
     * the subject", and it is the number that makes the size preference a property of the SCENE
     * rather than a constant: a person filling the picture asks for a big frame, a small figure
     * asks for a small one, and neither is forced into a size the other needs.
     *
     * WHY the ideal is clamped by [SCENE_SHARE_MIN] and [SCENE_SHARE_MAX] rather than used raw:
     * the owner's spec gives an absolute band - roughly a quarter to a half of the picture for a
     * scene with a clear subject - and a factor alone would ask for a 90%-area frame around a
     * subject that fills the picture, which is the snapshot the whole change exists to prevent.
     */
    const val SCENE_AIR_FACTOR = 2.5f

    /**
     * Smallest crop area, as a fraction of the picture, that [sceneShare] ever asks for.
     *
     * WHY 10%: a frame of a tenth of the picture is a face or a pair of hands - a real photograph,
     * and the point below which "a frame around the scene" stops being about the scene. A subject
     * small enough to want less than this still gets a frame of this size, because a smaller one
     * would be mostly air, which [contentFill] already punishes.
     */
    const val SCENE_SHARE_MIN = 0.10f

    /**
     * Largest crop area, as a fraction of the picture, that [sceneShare] ever asks for.
     *
     * WHY 50%: the owner's spec puts the upper end of "a fraction of the scene" at half the
     * picture. Past that the frame contains the scene instead of selecting from it - the 40%-area
     * frame that prompted this work was already reading as a snapshot to the person holding the
     * phone, and a frame at half the picture is the limit of what can still be aimed at.
     */
    const val SCENE_SHARE_MAX = 0.50f

    /**
     * How far a crop may fall below the ideal area before [sceneShare] reaches zero, as a ratio.
     *
     * WHY 0.6: at 60% of the ideal area a crop has become a detail of the subject - a face rather
     * than a portrait - which is a legitimate photograph but not the one being asked for, so the
     * preference fades out there rather than at the ideal itself. The low side is deliberately
     * more forgiving than the high side (which reaches zero at twice the ideal): over-cropping is
     * a compositional choice, under-cropping is the failure this term was added to fix.
     */
    const val SCENE_SHARE_UNDERSIZE_FLOOR = 0.6f

    /**
     * How far a crop may exceed the ideal area before [sceneShare] reaches zero, as a ratio.
     *
     * WHY 2.0: a crop twice the ideal area is twice as much scene as the subject needs - the
     * subject is down to 20% of the frame and the photograph has become a picture of the
     * surroundings. Beyond that the term has nothing more to say and the crop has to justify
     * itself on the composition terms alone.
     */
    const val SCENE_SHARE_OVERSIZE_CEILING = 2.0f

    /**
     * How far inside the subject box its "core" sits, as a fraction of the box.
     *
     * WHY 15%: on a person, 15% of the box on each side is inside the silhouette - it excludes
     * the space around the head and the gap under the arms, so the core is the head and torso.
     * That is the part whose loss reads as a mistake; losing the outer 15% is a crop that trims
     * the edge of a shoulder or a foot, which photographers do on purpose.
     */
    const val SUBJECT_CORE_INSET = 0.15f

    /**
     * Share of the subject box a crop keeps when [subjectContainment] stops distinguishing.
     *
     * WHY 0.15 and not 0: the term must be able to rank two bad crops (the one that keeps a
     * third of the body above the one that keeps a sliver) - a hard zero destroys that gradient
     * and, because the finder renormalises by the weights it used, a zero here would also
     * silently reweight every other term.
     */
    const val CORE_CUT_FLOOR = 0.15f

    /**
     * Share of the crop the subject must occupy before [contentFill] gives full credit.
     *
     * WHY 15%, and why this is a floor rather than a target: this term exists to catch a crop
     * that is mostly background, not to have an opinion about the size a frame should be - that
     * is [sceneShare]'s job, and giving both terms a size preference would be one rule counted
     * twice, letting the pair outvote the composition terms between them. 15% is where a crop
     * stops reading as "a picture of a place with someone in it": at the size [sceneShare] asks
     * for, the subject fills about 40% of its frame, so this floor only bites on a crop four or
     * five times bigger than the one being asked for - exactly the failure it is here to name.
     */
    const val CONTENT_FILL_IDEAL = 0.15f

    /**
     * Share of the crop the subject may occupy before [contentFill] reaches 0.
     *
     * WHY 5%: a subject covering a twentieth of the crop is the "distant figure in an empty
     * square" shot, and the score should be near zero there - but not exactly zero, because a
     * deliberate wide shot of a tiny figure in a landscape is a real photograph and the term
     * must not be able to veto it on its own.
     */
    const val CONTENT_FILL_MIN = 0.05f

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

    // ---- 8. scene share -----------------------------------------------------------------

    /**
     * The ideal crop area for [subject], in fractions of the picture; see [sceneShare].
     *
     * Exposed because it is the number a log or a review needs in order to say why a frame was
     * the size it was, and because the test that pins the size preference states it directly
     * rather than re-deriving the arithmetic.
     *
     * @return [subject]'s area times [SCENE_AIR_FACTOR], clamped to the owner's band
     *   ([SCENE_SHARE_MIN]..[SCENE_SHARE_MAX]), or [Float.NaN] when the subject is unusable.
     */
    fun idealSceneShare(subject: NormRect?): Float {
        if (subject == null) return Float.NaN
        val area = subject.area
        if (!area.isFinite() || area <= 0f) return Float.NaN
        return (area * SCENE_AIR_FACTOR).coerceIn(SCENE_SHARE_MIN, SCENE_SHARE_MAX)
    }

    /**
     * How much of the picture the crop keeps, scored as a preference for a deliberate size.
     *
     * PHOTOGRAPHIC REASON: a frame that contains most of the scene is not a composition - it is
     * the snapshot the user would have taken anyway, and the owner's verdict on exactly that
     * ("the pictures were not aesthetic as I see") is what this term answers. A frame is a
     * decision about what to LEAVE OUT, so a good frame is a fraction of the picture: for a
     * scene with a clear subject, roughly a quarter to a half of its area, and within that band
     * the size that leaves the subject with air around it - [idealSceneShare].
     *
     * The response is a triangle in the RATIO of the crop's area to that ideal: 1.0 at the
     * ideal, falling to 0 at [SCENE_SHARE_UNDERSIZE_FLOOR] of it (a detail of the subject) and
     * at [SCENE_SHARE_OVERSIZE_CEILING] times it (a picture of the surroundings). A ratio rather
     * than an absolute area because the same 30%-area frame is a portrait of a person filling a
     * third of the picture and a distant figure in a landscape: the size that is deliberate
     * depends on how big the subject is, and a fixed ideal either over-crops the big subject or
     * under-crops the small one. This is why the term is a preference and not a rule - it states
     * the size it wants and lets the composition terms argue.
     *
     * Abstains without a subject: "a fraction of the scene" is only meaningful relative to the
     * thing the scene is a picture of. With only a salient region, how much of the picture the
     * crop keeps is a question for [saliencyCoverage], which measures retention of that region
     * directly.
     */
    fun sceneShare(crop: NormRect, subject: NormRect?): Float {
        if (subject == null) return NEUTRAL
        if (!crop.isUpright) return 0f
        val area = crop.area
        if (!area.isFinite() || area <= 0f) return 0f
        val ideal = idealSceneShare(subject)
        if (!ideal.isFinite() || ideal <= 0f) return NEUTRAL
        val ratio = area / ideal
        if (!ratio.isFinite()) return 0f
        return when {
            ratio <= SCENE_SHARE_UNDERSIZE_FLOOR -> 0f
            ratio <= 1f -> clamp01(
                (ratio - SCENE_SHARE_UNDERSIZE_FLOOR) / (1f - SCENE_SHARE_UNDERSIZE_FLOOR)
            )
            else -> clamp01(
                (SCENE_SHARE_OVERSIZE_CEILING - ratio) / (SCENE_SHARE_OVERSIZE_CEILING - 1f)
            )
        }
    }

    // ---- 9. subject containment ---------------------------------------------------------

    /**
     * Whether the crop keeps the subject whole, and keeps its core.
     *
     * PHOTOGRAPHIC REASON: a crop that cuts through the subject's body is not a slightly worse
     * photograph, it is an unusable one - a person sliced at the waist reads as a mistake in a
     * way a person with tight headroom does not. The measure is therefore led by the subject's
     * CORE - the box inset by [SUBJECT_CORE_INSET] on each side, i.e. the head and torso - and
     * only secondarily by how much of the whole box survives:
     *
     *  - [coreKept], how much of the core the crop holds. A crop that cuts the body in half loses
     *    half the core; a crop that keeps the head and torso is legible whatever it does to the
     *    feet, and a detail crop of a face keeps the core entirely - which is why this, and not
     *    the raw area, has to lead: a face crop and a waist-up slice both keep about two thirds
     *    of the box, and only one of them is a photograph.
     *  - [kept], how much of the box survives, as a gentler secondary factor, so that a crop
     *    which keeps the core and also the whole body outranks one that keeps only the core.
     *
     * The secondary factor is floored at [CORE_CUT_FLOOR] rather than driven to zero so that two
     * bad crops can still be ranked against each other.
     */
    fun subjectContainment(crop: NormRect, subject: NormRect?): Float {
        if (subject == null) return NEUTRAL
        if (!crop.isUpright) return 0f
        val subjectArea = subject.area
        if (subjectArea <= 0f) return NEUTRAL
        val kept = clamp01(crop.intersectionArea(subject) / subjectArea)
        if (kept <= 0f) return 0f
        val core = inset(subject, SUBJECT_CORE_INSET)
        val coreKept = if (core.area <= 0f) kept else clamp01(crop.intersectionArea(core) / core.area)
        return clamp01(coreKept * (CORE_CUT_FLOOR + (1f - CORE_CUT_FLOOR) * kept))
    }

    // ---- 10. content fill ---------------------------------------------------------------

    /**
     * How much of the crop is the subject, rather than background.
     *
     * PHOTOGRAPHIC REASON: a frame whose content is mostly background is a photograph of a
     * place, not of the thing in it - the classic auto-crop failure of a small subject marooned
     * in a large frame. The measurement is the share of the CROP's area covered by the subject
     * box, or by the salient region when there is no subject (a lit doorway is the subject of
     * its own picture), ramped from [CONTENT_FILL_MIN] to [CONTENT_FILL_IDEAL] and then held at
     * 1.0 - see the constants for why it saturates instead of rewarding an ever-tighter crop.
     *
     * Deliberately not a size preference: a term that rewarded the subject filling ever more of
     * the crop would be [sceneShare] counted twice, and the two would then be able to outvote
     * the composition terms between them.
     *
     * Complements [sceneShare] rather than repeating it: [sceneShare] prefers a crop that is a
     * fraction of the picture, this prefers that fraction to be full of subject. Together they
     * are what turns "the biggest crop that scores well" into "a frame around the subject".
     */
    fun contentFill(crop: NormRect, subject: NormRect?, saliency: NormRect?): Float {
        if (!crop.isUpright) return 0f
        val cropArea = crop.area
        if (!cropArea.isFinite() || cropArea <= 0f) return 0f
        val content = subject ?: saliency
        if (content == null) return NEUTRAL
        if (content.area <= 0f) return NEUTRAL
        val fill = clamp01(crop.intersectionArea(content) / cropArea)
        return clamp01(
            (fill - CONTENT_FILL_MIN) / (CONTENT_FILL_IDEAL - CONTENT_FILL_MIN)
        )
    }

    // ---- combination --------------------------------------------------------------------

    /**
     * [box] inset by [by] on each side, or a zero-area rect at its centre when it is too small
     * to inset (a box narrower than twice [by] has no core, and the caller falls back).
     */
    private fun inset(box: NormRect, by: Float): NormRect {
        val dx = box.width * by
        val dy = box.height * by
        if (dx <= 0f || dy <= 0f) return NormRect(box.cx, box.cy, box.cx, box.cy)
        return NormRect(box.left + dx, box.top + dy, box.right - dx, box.bottom - dy)
    }

    /** The weighted sum of the seven shared terms, in 0..1. */
    fun combine(terms: TermScores): Float = clamp01(
        terms.subjectPlacement * WEIGHT_SUBJECT_PLACEMENT +
            terms.headroom * WEIGHT_HEADROOM +
            terms.negativeSpaceBalance * WEIGHT_NEGATIVE_SPACE +
            terms.edgeTangency * WEIGHT_EDGE_TANGENCY +
            terms.horizon * WEIGHT_HORIZON +
            terms.clipping * WEIGHT_CLIPPING +
            terms.saliencyCoverage * WEIGHT_SALIENCY
    )

    /**
     * Sum of the seven SHARED weights; 1.0 by construction, asserted in the tests.
     *
     * The three frame-quality weights are deliberately not summed here: this function exists so
     * [combine]'s arithmetic can be proven to cover exactly the terms it sums, and widening it
     * to include terms [combine] does not use would make that proof false.
     */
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
