package app.sightline.coach.guidance

import kotlin.math.abs

/**
 * An axis-aligned rectangle expressed in normalised frame coordinates.
 *
 * Every value is a fraction of the frame, so `0.0` is the left/top edge and
 * `1.0` is the right/bottom edge. The origin is the TOP-LEFT corner and `y`
 * grows downwards, which matches how camera image buffers and view
 * coordinates are laid out on Android.
 *
 * WHY a bespoke type instead of the framework's `RectF`: this module is pure
 * logic. It has to compile and run on a plain JVM so the guidance rules can be
 * unit tested without an emulator, so it must not depend on the Android
 * framework at all. Normalised coordinates also make the solver independent of
 * the preview resolution and of sensor orientation.
 */
data class NormRect(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float
) {

    /** Horizontal extent. May be negative for a malformed rect; see [isValid]. */
    val width: Float
        get() = right - left

    /** Vertical extent. May be negative for a malformed rect; see [isValid]. */
    val height: Float
        get() = bottom - top

    /** Horizontal centre of the rect. This is what horizontal framing errors are measured against. */
    val cx: Float
        get() = (left + right) / 2f

    /** Vertical centre of the rect. This is what vertical framing errors are measured against. */
    val cy: Float
        get() = (top + bottom) / 2f

    /**
     * True when every corner is a finite number, whatever its magnitude.
     *
     * WHY this is separate from [isValid]: the solver has to publish a
     * rectangle even for a frame it rejects, and a `NaN` or `Infinity` corner
     * would poison every consumer that transforms it (a matrix built from an
     * infinite value draws nothing at all, or draws garbage). So the solver
     * publishes the raw box when its corners are merely out of range, and
     * substitutes a neutral placeholder only when they are not even numbers.
     */
    fun hasFiniteCorners(): Boolean =
        left.isFinite() && top.isFinite() && right.isFinite() && bottom.isFinite()

    /**
     * True when the rect is a usable measurement: all four corners finite and
     * inside the sanity envelope, and both extents at least [MIN_EXTENT].
     *
     * WHY all four checks and not just `width > 0 && height > 0`:
     *
     * - `+Infinity` satisfies `width > 0`, so an infinite subject box used to
     *   pass this gate and produce `deltaCx = -Infinity`, which then compared
     *   greater than every tolerance and emitted a confident correction. A
     *   `NaN` corner made every `>` comparison false, so a completely broken
     *   frame was treated as perfectly framed.
     * - A sub-micron box is numerically degenerate: dividing the target height
     *   by it produced ratios in the millions, i.e. an instruction to zoom in
     *   forever. [MIN_EXTENT] keeps every published ratio a finite number that
     *   a lens could conceivably act on.
     * - The envelope in [MAX_COORDINATE_MAGNITUDE] rejects values that cannot
     *   be a framing error at all, only a corrupted or uninitialised buffer.
     *
     * Negative and greater-than-one coordinates are deliberately still valid:
     * a subject partially outside the frame is a real, correctable framing
     * state, so [isValid] must not clamp or reject it.
     */
    fun isValid(): Boolean =
        left.isUsableCoordinate() &&
            top.isUsableCoordinate() &&
            right.isUsableCoordinate() &&
            bottom.isUsableCoordinate() &&
            width >= MIN_EXTENT &&
            height >= MIN_EXTENT

    /**
     * Returns a rect with the same centre whose extent is multiplied by [sx]
     * horizontally and [sy] vertically.
     *
     * The result is deliberately NOT clamped to `0..1`: the solver compares
     * sizes, and clamping would silently change the size it is asked to
     * compare. Callers that need a drawable rect clamp at the drawing site.
     */
    fun scaledAboutCenter(sx: Float, sy: Float): NormRect {
        val halfWidth = width * sx / 2f
        val halfHeight = height * sy / 2f
        return NormRect(
            left = cx - halfWidth,
            top = cy - halfHeight,
            right = cx + halfWidth,
            bottom = cy + halfHeight
        )
    }

    /**
     * Linear interpolation from this rect towards [other], `alpha` of the way.
     *
     * This is the exponential moving average step the solver applies to the
     * subject box: `alpha = 1` snaps to [other], `alpha = 0` ignores it.
     * Applied to a constant rect it returns that rect bit-for-bit, so a still
     * subject produces no drift and therefore no jitter in the emitted verb.
     */
    fun lerpTowards(other: NormRect, alpha: Float): NormRect = NormRect(
        left = left + (other.left - left) * alpha,
        top = top + (other.top - top) * alpha,
        right = right + (other.right - right) * alpha,
        bottom = bottom + (other.bottom - bottom) * alpha
    )

    companion object {

        /**
         * Largest corner magnitude treated as a real measurement.
         *
         * Four frame-widths outside the frame is already far beyond anything a
         * detector produces for a subject it can still track, so a corner past
         * this is a corrupted value rather than a framing error. The bound
         * exists because normalised coordinates are intentionally unbounded
         * (see [scaledAboutCenter]), leaving nothing else to catch a wild
         * number before it reaches a division.
         */
        const val MAX_COORDINATE_MAGNITUDE: Float = 4f

        /**
         * Smallest extent treated as a measurable box: one millionth of the
         * frame. Below this the centre and the zoom ratio are numerical noise,
         * and dividing by it produced ratios in the millions.
         */
        const val MIN_EXTENT: Float = 1e-6f

        private fun Float.isUsableCoordinate(): Boolean =
            isFinite() && abs(this) <= MAX_COORDINATE_MAGNITUDE
    }
}
