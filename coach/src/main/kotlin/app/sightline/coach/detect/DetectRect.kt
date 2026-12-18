package app.sightline.coach.detect

/**
 * A rectangle in a normalised 2D coordinate space whose origin is the TOP-LEFT corner of the
 * frame, with `left`/`right` running left-to-right along +x and `top`/`bottom` running
 * top-to-bottom along +y.
 *
 * Coordinates are unit-free fractions: `0f` is the left/top edge of the frame and `1f` is the
 * right/bottom edge. The same type is used for sensor space (the detector's output buffer) and
 * for screen space (the preview view), which is what lets [FrameMapper] express the conversion
 * as one pure function.
 *
 * Instances are immutable value objects. Nothing here clamps or validates implicitly: call
 * [isValid] or [clamped] explicitly at the boundary where that policy belongs.
 */
data class DetectRect(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
) {

    /** Horizontal centre of the rect, in the same normalised units. */
    val cx: Float
        get() = (left + right) * 0.5f

    /** Vertical centre of the rect, in the same normalised units. */
    val cy: Float
        get() = (top + bottom) * 0.5f

    /** Width of the rect. Positive for a valid rect; may be negative or zero otherwise. */
    val width: Float
        get() = right - left

    /** Height of the rect. Positive for a valid rect; may be negative or zero otherwise. */
    val height: Float
        get() = bottom - top

    /** True when all four coordinates are finite. */
    fun hasFiniteCoordinates(): Boolean =
        left.isFinite() && top.isFinite() && right.isFinite() && bottom.isFinite()

    /**
     * True when all four coordinates are finite, the rect has strictly positive area, and it
     * lies entirely inside the unit square `0f..1f` on both axes.
     *
     * A rect that is merely outside the frame is not "invalid input" for [FrameMapper] - that
     * case is handled by [clamped]. This predicate is about degenerate or corrupt data.
     */
    fun isValid(): Boolean {
        if (!hasFiniteCoordinates()) {
            return false
        }
        if (width <= 0f || height <= 0f) {
            return false
        }
        return left >= 0f && top >= 0f && right <= 1f && bottom <= 1f
    }

    /**
     * Every coordinate forced into `0f..1f`, with `left <= right` and `top <= bottom` preserved.
     *
     * A rect that lies entirely outside the frame collapses onto the nearest edge and therefore
     * comes back with zero area - that is a legitimate "nothing visible here" answer, not an
     * error. A rect with a non-finite coordinate has no meaningful clamp and returns [INVALID].
     */
    fun clamped(): DetectRect {
        if (!hasFiniteCoordinates()) {
            return INVALID
        }
        val clampedLeft = left.coerceIn(0f, 1f)
        val clampedTop = top.coerceIn(0f, 1f)
        val clampedRight = right.coerceIn(0f, 1f)
        val clampedBottom = bottom.coerceIn(0f, 1f)
        return DetectRect(
            left = minOf(clampedLeft, clampedRight),
            top = minOf(clampedTop, clampedBottom),
            right = maxOf(clampedLeft, clampedRight),
            bottom = maxOf(clampedTop, clampedBottom),
        )
    }

    /**
     * Mirror of this rect about the vertical centre line of the unit square: `x -> 1 - x`.
     *
     * This is the operation a front-facing camera preview applies, and the one the saved photo
     * does NOT apply - which is exactly why [FrameMapper] has to do it explicitly.
     */
    fun flippedHorizontally(): DetectRect = DetectRect(
        left = 1f - right,
        top = top,
        right = 1f - left,
        bottom = bottom,
    )

    /**
     * This rect rotated by [n] quarter turns CLOCKWISE about the centre of the unit square.
     *
     * One quarter turn maps a corner `(x, y)` to `(1 - y, x)`, so a rect in the top-left corner
     * ends up in the top-right corner. Negative and out-of-range counts are normalised modulo 4.
     * The result is the axis-aligned bounding box of the rotated corners, which is exact for
     * quarter turns because they are axis-aligned permutations.
     */
    fun rotatedQuarterTurns(n: Int): DetectRect {
        val l = left
        val t = top
        val r = right
        val b = bottom
        return when (((n % QUARTER_TURNS) + QUARTER_TURNS) % QUARTER_TURNS) {
            0 -> this
            1 -> DetectRect(1f - b, l, 1f - t, r)
            2 -> DetectRect(1f - r, 1f - b, 1f - l, 1f - t)
            else -> DetectRect(t, 1f - r, b, 1f - l)
        }
    }

    companion object {
        /** Number of quarter turns in a full rotation. */
        const val QUARTER_TURNS: Int = 4

        /** The whole frame, `(0, 0) - (1, 1)`. */
        val FULL: DetectRect = DetectRect(0f, 0f, 1f, 1f)

        /**
         * Sentinel for "no usable rect": every coordinate is `NaN`.
         *
         * Note that [isValid] is false for this value and that `DetectRect` equality with it is
         * always false, because `NaN != NaN` - test it with `isValid()` instead of `==`.
         */
        val INVALID: DetectRect = DetectRect(Float.NaN, Float.NaN, Float.NaN, Float.NaN)
    }
}
