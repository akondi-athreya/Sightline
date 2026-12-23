package app.sightline.coach.score

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * The four aspect ratios the product ships. The ratio is the PIXEL aspect of the delivered
 * crop, width / height, so all four are portrait: a phone camera's natural product is the
 * upright frame.
 *
 * WHY these four: 3:4 is the sensor's own portrait aspect and the safest default; 4:5 is the
 * Instagram feed shape and the one portrait shooters choose for people; 1:1 is the classic
 * square; 9:16 is full-bleed stories and reels, the most aggressive crop and therefore the one
 * most likely to clip a subject - which is exactly why the tangency term has to be strict.
 */
enum class CropAspect(val label: String, val ratio: Float) {
    /** 3:4 portrait - the sensor's native aspect. */
    THREE_FOUR("3:4", 3f / 4f),

    /** 4:5 portrait - social feed portrait. */
    FOUR_FIVE("4:5", 4f / 5f),

    /** 1:1 square. */
    SQUARE("1:1", 1f),

    /** 9:16 portrait - stories and reels. */
    NINE_SIXTEEN("9:16", 9f / 16f)
}

/**
 * How a candidate crop was arrived at. Recorded so the scorer, the UI and the tests can all
 * say *why* a crop exists, and so a duplicate crop produced by two different rules is
 * attributable to the rule that claimed it first.
 */
enum class CropStrategy {
    /** Largest crop of this aspect centred on the subject. */
    SUBJECT_CENTRED,

    /** Largest crop of this aspect centred on the saliency centroid. */
    SALIENCY_CENTRED,

    /** Largest crop of this aspect that lands the subject centre on a thirds intersection. */
    THIRDS,

    /** Largest crop of this aspect, centred in the frame - the "leave it alone" option. */
    MAXIMAL
}

/** One candidate crop, with the rule that produced it and its position in the fixed order. */
data class Candidate(
    val crop: NormRect,
    val aspect: CropAspect,
    val strategy: CropStrategy,
    val index: Int
)

/**
 * Proposes the crops the scorer will judge.
 *
 * The generator is a pure function of [SceneFeatures]: same scene in, same candidates out, in
 * the same order, every time. No randomness anywhere - not because a randomised search would
 * be wrong, but because the one-tap feature must give the same answer twice in a row when the
 * user taps scan twice, and because a nondeterministic crop makes a failing test impossible to
 * debug.
 *
 * Order is fixed as: aspect in [CropAspect] declaration order, then strategy in [CropStrategy]
 * declaration order. That order is the scorer's last tie-breaker, so it is part of the
 * contract, not an implementation detail.
 *
 * Geometry note that trips people up: candidates are normalised rects, but their aspect ratio
 * is a PIXEL ratio. On a 4:3 landscape preview a 3:4 crop is 0.5625 wide in normalised units,
 * not 0.75, because a normalised unit is 4/3 wider than it is tall in pixels. The generator
 * converts once, in [normalisedAspectFor], so nothing downstream has to think about it.
 */
object CandidateGenerator {

    /**
     * Smallest crop the product will offer, as a fraction of the frame area.
     *
     * WHY 18%: below that a crop is a digital zoom - on a 12MP sensor it is under 2MP, and a
     * phone's pixels are small enough that the result is visibly soft and noisy. Offering the
     * user a crop that looks crisp in the viewfinder and mushy when they open it is worse than
     * offering no crop at all. 18% keeps the smallest offered crop at roughly 2MP on a 12MP
     * sensor, which is the floor for a shot worth keeping.
     */
    const val MIN_AREA_FRACTION = 0.18f

    /**
     * How much of each axis a frame must leave unused, on each side, before it counts as a
     * frame rather than a band.
     *
     * WHY a margin exists at all, and why 6%: the size of a recommended frame is the analysis's
     * output, and the thing the user is asked to do with it is aim - put the frame in the middle
     * of the viewfinder and the subject in the frame. A crop that reaches both opposite edges
     * of the preview in either axis is not a frame at all: it is a band, it has no centre worth
     * aiming at, and the pan it implies is the whole viewfinder sliding rather than a picture
     * being composed. That is the 0.9.6 defect (see `FrameShapeTest`), and it is a property of
     * the crop's SHAPE, not of its score, so no composition term can catch it.
     *
     * 6% per side is 12% of the axis: on a 1080x1440 preview that is 65 px of clearance at the
     * narrowest, about the width of the frame's own corner radius, which is the point at which
     * a crop stops reading as "the whole picture" and starts reading as "a picture inside the
     * picture". It is also the smallest margin that survives the guidance solver's own 7% dead
     * band: a frame inset by 6% per side can still be panned to the centre of the viewfinder
     * and be *told* it has arrived.
     *
     * ## How the margin is enforced
     *
     * As a SPAN cap, not as a per-edge inset: a candidate's width and height may each be at
     * most [MAX_SPAN], so at least [EDGE_MARGIN] of the axis is left outside the frame at each
     * end and the crop cannot reach two opposite edges from any position. A per-edge inset
     * would be the wrong rule, because a subject that itself hugs the preview edge (the classic
     * bad starting frame - see `FrameScorerTest.edgeHuggingSubjectIsNotLeftTouchingTheFrameEdge`)
     * can only be contained by a frame that follows it to that edge, and cutting the subject to
     * buy margin trades a band for a worse defect. The span cap keeps the frame off both
     * opposite edges while letting it follow the subject along the axis the subject is on.
     */
    const val EDGE_MARGIN = 0.06f

    /**
     * Largest share of one axis a frame may span: `1 - 2 * EDGE_MARGIN`.
     *
     * The generator never produces a crop wider or taller than this, so no candidate can touch
     * two opposite edges of the frame, and [accepts] rejects any rect that does - including one
     * slid into place later by the scorer.
     */
    const val MAX_SPAN: Float = 1f - 2f * EDGE_MARGIN

    /**
     * How far a crop's achieved aspect may sit from its declared one, as a fraction.
     *
     * WHY 1%: the four shipped aspects are 1.6% to 78% apart from each other, so a 1% band
     * cannot make one aspect look like another; it only absorbs the float error of computing a
     * width, a height and a clamp from the same normalised aspect. A crop that is outside 1% of
     * every declared aspect is not a frame the product ships, whatever it scores.
     */
    const val ASPECT_TOLERANCE = 0.01f

    /** Two rects closer than this on every edge are the same photograph. */
    private const val DUPLICATE_TOLERANCE = 1e-3f

    /** Below this side length a crop is degenerate; never emitted. */
    private const val MIN_SIDE = 1e-3f

    private val THIRD_POINTS: List<Pair<Float, Float>> = listOf(
        1f / 3f to 1f / 3f,
        2f / 3f to 1f / 3f,
        1f / 3f to 2f / 3f,
        2f / 3f to 2f / 3f
    )

    /**
     * All candidate crops for [scene], in deterministic order.
     *
     * Returns an empty list when the scene has neither a subject nor a saliency box: there is
     * nothing to anchor a crop to, and the scorer turns that into a null answer rather than a
     * guess.
     */
    fun generate(scene: SceneFeatures): List<Candidate> {
        if (!scene.hasAnythingToFrame) return emptyList()
        val subject = scene.usableSubject
        val saliency = scene.usableSaliency
        val frameAspect = scene.safeFrameAspect
        val out = ArrayList<Candidate>(CropAspect.values().size * CropStrategy.values().size)
        for (aspect in CropAspect.values()) {
            val na = normalisedAspectFor(aspect, frameAspect)
            if (na <= 0f || !na.isFinite()) continue
            val forThisAspect = ArrayList<NormRect>(CropStrategy.values().size)
            for (strategy in CropStrategy.values()) {
                val crop = when (strategy) {
                    CropStrategy.SUBJECT_CENTRED -> subject?.let { placedAt(na, it.cx, it.cy) }
                    CropStrategy.SALIENCY_CENTRED -> saliency?.let { placedAt(na, it.cx, it.cy) }
                    CropStrategy.THIRDS -> subject?.let { thirdsCrop(na, it.cx, it.cy) }
                    CropStrategy.MAXIMAL -> placedAt(na, 0.5f, 0.5f)
                } ?: continue
                if (!accepts(crop)) continue
                if (!isProperFrame(crop, aspect, frameAspect)) continue
                if (forThisAspect.any { sameCrop(it, crop) }) continue
                forThisAspect.add(crop)
                out.add(Candidate(crop, aspect, strategy, out.size))
            }
        }
        return out
    }

    /**
     * Normalised width / height for [aspect] on a frame of [frameAspect].
     *
     * `pixelAspect = (w * frameWidth) / (h * frameHeight)`, so `w / h = pixelAspect /
     * frameAspect`.
     */
    fun normalisedAspectFor(aspect: CropAspect, frameAspect: Float): Float {
        if (!frameAspect.isFinite() || frameAspect <= 0f) return 0f
        return aspect.ratio / frameAspect
    }

    /**
     * True when the crop is inside the frame, large enough to be worth offering, and shaped
     * like a frame rather than a band.
     *
     * The shape test is [MAX_SPAN]: a crop spanning more than `1 - 2 * EDGE_MARGIN` of either
     * axis touches (or nearly touches) two opposite edges of the preview, which is the band the
     * 0.9.6 trace shipped. Because it is enforced here, on the single gate every candidate and
     * every slid candidate passes through, there is no route into the scorer - or out of it -
     * that can produce one.
     */
    fun accepts(crop: NormRect): Boolean {
        if (!crop.isValid()) return false
        if (crop.width < MIN_SIDE || crop.height < MIN_SIDE) return false
        if (!leavesEdgeMargin(crop)) return false
        return crop.area >= MIN_AREA_FRACTION
    }

    /**
     * True when [crop] leaves [EDGE_MARGIN] unused at each end of both axes.
     *
     * The literal statement of the product rule, and the reason it is a SPAN test rather than a
     * "does this rect touch both edges" test: a rect of span `1 - 2 * EDGE_MARGIN` cannot reach
     * both opposite edges from any position, so the rule holds for every placement the scorer
     * can slide a crop into, not only the one the generator chose. Stated the other way round -
     * "a frame may not touch two opposite edges" - the same test would let a crop sit flush
     * against one edge, and a frame flush against the top of the preview has no headroom above
     * the subject, which is the same compositional failure one edge earlier.
     */
    fun leavesEdgeMargin(crop: NormRect): Boolean =
        crop.width <= MAX_SPAN + NormRect.EDGE_TOLERANCE &&
            crop.height <= MAX_SPAN + NormRect.EDGE_TOLERANCE

    /**
     * True when [crop] is a proper frame: an accepted crop whose achieved pixel aspect matches
     * [aspect] within [ASPECT_TOLERANCE].
     *
     * This is the whole shape contract in one call, so the generator ("did I build what I
     * meant") and the scorer ("is this still a frame after I slid it") judge a crop by exactly
     * the same rule. The achieved aspect is measured from the rect's own normalised width and
     * height against [frameAspect], never from the aspect that was requested - a crop is
     * whatever its corners say it is.
     *
     * @param crop the rect to judge.
     * @param aspect the aspect the crop claims to be.
     * @param frameAspect the preview's width / height.
     */
    fun isProperFrame(crop: NormRect, aspect: CropAspect, frameAspect: Float): Boolean {
        if (!accepts(crop)) return false
        val na = normalisedAspectFor(aspect, frameAspect)
        if (na <= 0f || !na.isFinite()) return false
        val achieved = crop.width / crop.height
        if (!achieved.isFinite() || achieved <= 0f) return false
        return abs(achieved - na) <= na * ASPECT_TOLERANCE
    }

    /**
     * The largest crop of normalised aspect [na] whose centre is as close as possible to
     * ([cx], [cy]), sized under the [MAX_SPAN] cap and kept inside the frame.
     *
     * The crop is always the largest that fits under the cap - the generator never zooms in to
     * chase a centre, because a smaller crop is a worse photograph for every other term. When
     * the requested centre is too close to an edge to be reachable, the crop slides back inside
     * the frame instead, which keeps the subject as centred as the frame allows. It may end up
     * flush with one edge (see [EDGE_MARGIN] for why that is allowed and not a band), never with
     * two opposite ones, because the cap makes the span strictly less than the frame.
     *
     * WHY the size is capped at [MAX_SPAN] in BOTH axes and not at the frame: the old version
     * capped the width at the frame and derived the height from it, so on a landscape preview
     * every portrait aspect came out exactly `1.0` tall - a full-height band, at the frame's top
     * edge, with `top` clamped to 0 by the placement below. That is the traced defect
     * (`rect=0.13,0.00,0.88,1.00`). Capping the span in both axes is what makes the crop a
     * rectangle of its declared aspect that reaches no two opposite edges.
     */
    private fun placedAt(na: Float, cx: Float, cy: Float): NormRect? {
        val width = largestSpanningWidth(na)
        if (width <= MIN_SIDE) return null
        val height = width / na
        if (height <= MIN_SIDE) return null
        val left = clamp(cx - width * 0.5f, 0f, 1f - width)
        val top = clamp(cy - height * 0.5f, 0f, 1f - height)
        return NormRect(left, top, left + width, top + height)
    }

    /**
     * Widest normalised width a crop of aspect [na] may take while staying inside
     * [MAX_SPAN] on both axes.
     *
     * `h = w / na` must also be at most [MAX_SPAN], so `w <= MAX_SPAN * na`; and `w` itself
     * must be at most [MAX_SPAN]. One axis is always the binding one, which is exactly what
     * makes the result a proper rectangle instead of a strip.
     */
    private fun largestSpanningWidth(na: Float): Float =
        min(MAX_SPAN, MAX_SPAN * na)

    /**
     * The largest crop of normalised aspect [na] that places the point ([sx], [sy]) exactly on
     * a thirds intersection.
     *
     * Intersections are tried nearest-first to the subject, so the crop honours "the nearest
     * thirds intersection" literally; an intersection that cannot be reached from this subject
     * position (it would push the crop outside the frame, or shrink it below
     * [MIN_AREA_FRACTION]) is skipped and the next nearest is used. If none can be reached -
     * possible when the subject hugs a corner - the strategy yields nothing for this aspect
     * rather than a crop that lies about where the subject sits.
     *
     * Derivation for one axis: with the subject at [sx] and the target intersection at [ix],
     * the crop's centre must be at `sx + w * (0.5 - ix)`; requiring that centre to be at least
     * `w / 2` from both frame edges reduces to `w <= sx / ix` and `w <= (1 - sx) / (1 - ix)`.
     * The same pair applies to the vertical axis, and `h = w / na` ties them together.
     *
     * The crop is then capped at [MAX_SPAN] like every other candidate, so a thirds crop can no
     * more span the frame than a centred one can. The subject stays exactly on the intersection
     * (the position is never clamped away from it); what the cap removes is size, not the claim.
     */
    private fun thirdsCrop(na: Float, sx: Float, sy: Float): NormRect? {
        if (!sx.isFinite() || !sy.isFinite()) return null
        val order = THIRD_POINTS.withIndex().sortedWith(
            compareBy<IndexedValue<Pair<Float, Float>>>(
                { entry ->
                    val dx = sx - entry.value.first
                    val dy = sy - entry.value.second
                    sqrt(dx * dx + dy * dy)
                },
                { entry -> entry.index }
            )
        )
        val maxWidth = largestSpanningWidth(na)
        for (entry in order) {
            val ix = entry.value.first
            val iy = entry.value.second
            val widthByX = min(sx / ix, (1f - sx) / (1f - ix))
            val heightByY = min(sy / iy, (1f - sy) / (1f - iy))
            if (widthByX <= 0f || heightByY <= 0f) continue
            val width = min(widthByX, min(maxWidth, heightByY * na))
            if (width <= MIN_SIDE) continue
            val height = width / na
            if (height > MAX_SPAN + NormRect.EDGE_TOLERANCE) continue
            val left = clamp(sx - ix * width, 0f, 1f - width)
            val top = clamp(sy - iy * height, 0f, 1f - height)
            val crop = NormRect(left, top, left + width, top + height)
            if (!accepts(crop)) continue
            return crop
        }
        return null
    }

    private fun sameCrop(a: NormRect, b: NormRect): Boolean =
        abs(a.left - b.left) <= DUPLICATE_TOLERANCE &&
            abs(a.top - b.top) <= DUPLICATE_TOLERANCE &&
            abs(a.right - b.right) <= DUPLICATE_TOLERANCE &&
            abs(a.bottom - b.bottom) <= DUPLICATE_TOLERANCE

    private fun clamp(value: Float, lo: Float, hi: Float): Float = min(max(value, lo), max(lo, hi))
}
