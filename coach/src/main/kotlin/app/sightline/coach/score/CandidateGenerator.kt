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

    /** True when the crop is inside the frame and large enough to be worth offering. */
    fun accepts(crop: NormRect): Boolean {
        if (!crop.isValid()) return false
        if (crop.width < MIN_SIDE || crop.height < MIN_SIDE) return false
        return crop.area >= MIN_AREA_FRACTION
    }

    /**
     * The largest crop of normalised aspect [na] whose centre is as close as possible to
     * ([cx], [cy]).
     *
     * The crop is always the largest that fits the frame - the generator never zooms in to
     * chase a centre, because a smaller crop is a worse photograph for every other term. When
     * the requested centre is too close to an edge to be reachable, the crop slides back
     * inside the frame instead, which keeps the subject as centred as the frame allows.
     */
    private fun placedAt(na: Float, cx: Float, cy: Float): NormRect? {
        val maxWidth = if (na <= 1f) na else 1f
        val maxHeight = if (na <= 1f) 1f else 1f / na
        if (maxWidth <= MIN_SIDE || maxHeight <= MIN_SIDE) return null
        val left = clamp(cx - maxWidth * 0.5f, 0f, 1f - maxWidth)
        val top = clamp(cy - maxHeight * 0.5f, 0f, 1f - maxHeight)
        return NormRect(left, top, left + maxWidth, top + maxHeight)
    }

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
        val maxWidth = if (na <= 1f) na else 1f
        val maxHeight = if (na <= 1f) 1f else 1f / na
        for (entry in order) {
            val ix = entry.value.first
            val iy = entry.value.second
            val widthByX = min(sx / ix, (1f - sx) / (1f - ix))
            val heightByY = min(sy / iy, (1f - sy) / (1f - iy))
            if (widthByX <= 0f || heightByY <= 0f) continue
            val width = min(widthByX, min(maxWidth, heightByY * na))
            if (width <= MIN_SIDE) continue
            val height = width / na
            if (height > maxHeight + 1e-4f) continue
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
