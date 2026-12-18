package app.sightline.coach.guidance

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
     * True when the rect has a positive width and height.
     *
     * WHY this exists: the solver divides by [height] to work out a zoom ratio.
     * A detector can hand back a degenerate (zero area) box for a lost subject,
     * and a bare division would produce `Infinity` or `NaN` that then poisons
     * every downstream comparison. Callers gate on this before dividing.
     */
    fun isValid(): Boolean = width > 0f && height > 0f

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
}
