package app.sightline.coach.score

import kotlin.math.max
import kotlin.math.min

/**
 * A rectangle in normalised frame coordinates.
 *
 * (0,0) is the top-left corner of the sensor frame, (1,1) the bottom-right; x grows to the
 * right and y grows downwards, matching the image coordinate system the rest of the pipeline
 * uses. Because the coordinates are normalised, a rect means the same thing on every sensor
 * resolution and every preview size, which is what lets the frame scorer be a pure function
 * with no bitmaps in it.
 *
 * WHY a local copy instead of importing `app.sightline.coach.guidance.Geometry.NormRect`:
 * the scorer must stay compilable and unit-testable on its own (JVM only, no Android), and
 * the guidance type is owned by a module this task must not modify. The two shapes are kept
 * field-for-field identical - `left/top/right/bottom`, `cx`, `cy`, `width`, `height`,
 * `isValid()`, `scaledAboutCenter(sx, sy)` - so a `ScoredFrame.crop` can be handed to the
 * guidance solver by field-for-field copy at the module boundary, with no conversion logic
 * to get wrong.
 */
data class NormRect(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float
) {

    /** Horizontal centre. */
    val cx: Float get() = (left + right) * 0.5f

    /** Vertical centre. */
    val cy: Float get() = (top + bottom) * 0.5f

    /** Width; negative if the rect was built with right < left. */
    val width: Float get() = right - left

    /** Height; negative if the rect was built with bottom < top. */
    val height: Float get() = bottom - top

    /** Area in normalised units; 0 for a degenerate rect, never negative. */
    val area: Float get() = if (width <= 0f || height <= 0f) 0f else width * height

    /** True for a real, upright rectangle sitting inside the frame. */
    val isUpright: Boolean get() = width > 0f && height > 0f

    /**
     * True when every coordinate is finite, the rect has positive extent, and it lies inside
     * the unit square.
     *
     * [EDGE_TOLERANCE] absorbs float rounding at the frame border: a crop computed as
     * `1.0000001` from a legitimate edge-hugging placement is not an invalid crop, and
     * rejecting it would silently drop the very candidates the generator is trying to offer.
     */
    fun isValid(): Boolean {
        if (!left.isFinite() || !top.isFinite() || !right.isFinite() || !bottom.isFinite()) {
            return false
        }
        if (width <= 0f || height <= 0f) return false
        if (left < -EDGE_TOLERANCE || top < -EDGE_TOLERANCE) return false
        if (right > 1f + EDGE_TOLERANCE || bottom > 1f + EDGE_TOLERANCE) return false
        return true
    }

    /**
     * True when the two rects overlap with positive area.
     *
     * Rects that merely share an edge do NOT intersect: a crop whose edge is exactly flush
     * with the saliency box contains no part of it, and reporting an intersection there would
     * let a crop claim coverage it does not have.
     */
    fun intersects(other: NormRect): Boolean =
        left < other.right && other.left < right && top < other.bottom && other.top < bottom

    /** Area shared with [other]; 0 when they do not overlap. */
    fun intersectionArea(other: NormRect): Float {
        val w = min(right, other.right) - max(left, other.left)
        val h = min(bottom, other.bottom) - max(top, other.top)
        return if (w <= 0f || h <= 0f) 0f else w * h
    }

    /** True when [other] lies entirely inside this rect (within [EDGE_TOLERANCE]). */
    fun contains(other: NormRect): Boolean =
        other.left >= left - EDGE_TOLERANCE &&
            other.top >= top - EDGE_TOLERANCE &&
            other.right <= right + EDGE_TOLERANCE &&
            other.bottom <= bottom + EDGE_TOLERANCE

    /**
     * Maps a frame x coordinate into this rect's local 0..1 space.
     *
     * Values outside 0..1 mean "outside the crop", which is exactly what the composition
     * terms need to detect a subject the crop has cut off.
     */
    fun relativeX(x: Float): Float = if (width <= 0f) 0.5f else (x - left) / width

    /** Maps a frame y coordinate into this rect's local 0..1 space. */
    fun relativeY(y: Float): Float = if (height <= 0f) 0.5f else (y - top) / height

    /**
     * Scales this rect about its own centre, keeping it inside the frame.
     *
     * Same contract as the guidance solver's `NormRect.scaledAboutCenter`: a scale above 1
     * grows the rect outward from its centre, a scale below 1 shrinks it. The result is
     * pushed back inside the unit square rather than rejected, because the guidance solver
     * uses this to animate a target rect toward the frame edge and a half-off-frame rect is
     * a worse outcome than a clamped one.
     */
    fun scaledAboutCenter(sx: Float, sy: Float): NormRect {
        val halfW = min(width * sx * 0.5f, 0.5f)
        val halfH = min(height * sy * 0.5f, 0.5f)
        val l = min(max(cx - halfW, 0f), max(0f, 1f - 2f * halfW))
        val t = min(max(cy - halfH, 0f), max(0f, 1f - 2f * halfH))
        return NormRect(l, t, l + 2f * halfW, t + 2f * halfH)
    }

    companion object {
        /** Slack allowed at the frame border before a rect counts as outside the frame. */
        const val EDGE_TOLERANCE: Float = 1e-4f

        /** Builds a rect from a centre and an extent; the caller owns the frame fit. */
        fun centred(cx: Float, cy: Float, width: Float, height: Float): NormRect =
            NormRect(cx - width * 0.5f, cy - height * 0.5f, cx + width * 0.5f, cy + height * 0.5f)
    }
}
