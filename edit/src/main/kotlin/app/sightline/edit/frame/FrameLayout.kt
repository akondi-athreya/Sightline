package app.sightline.edit.frame

import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/**
 * An integer, half-open rectangle in canvas pixels: [left, right) x [top, bottom).
 *
 * WHY OUR OWN RECT AND NOT `android.graphics.Rect`: the layout maths has to be testable on a plain
 * JVM with no Android SDK, because the export geometry is the part most likely to be silently wrong
 * and the least likely to be caught by looking at a phone. A two-line value type is a cheap price
 * for being able to prove it with unit tests.
 */
data class Rect(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
) {
    val width: Int
        get() = right - left

    val height: Int
        get() = bottom - top

    /** True when the rect encloses no pixels at all, which is how "no area" is expressed. */
    val isEmpty: Boolean
        get() = width <= 0 || height <= 0

    /**
     * True when the two rects share at least one pixel.
     *
     * Strict inequalities on both axes, so rects that merely *touch* along an edge do not count as
     * overlapping. That is the correct test for "does the caption sit on the photo": a caption whose
     * first row is the photo's first missing row is fine.
     */
    fun overlaps(other: Rect): Boolean =
        left < other.right && other.left < right && top < other.bottom && other.top < bottom

    /** True when this rect lies entirely within [other]. */
    fun isInside(other: Rect): Boolean =
        !isEmpty && left >= other.left && top >= other.top && right <= other.right && bottom <= other.bottom

    companion object {
        /** The no-area rect, returned instead of throwing when the input cannot produce a frame. */
        val EMPTY: Rect = Rect(0, 0, 0, 0)
    }
}

/**
 * The geometry of a framed photo: the size of the canvas to export and where the image sits in it.
 *
 * ## THE PIXELS-NOT-DP RULE
 *
 * Every number here is in **source image pixels**. The margin is a fraction of the *shorter image
 * edge*, so `margin = 0.06` on a 4032x3024 photo means 181 px on every side, and the same recipe on
 * a 8064x6048 photo means 362 px. It never means "24 dp".
 *
 * This is the single most important rule in the frame feature, and it is a rule because the
 * obvious wrong implementation looks correct for a whole release:
 *
 *  - A frame laid out in dp looks perfect in the preview, because the preview *is* drawn at screen
 *    density. The compositor then applies that dp margin to a 12 MP bitmap, where 24 dp at 3x
 *    density is 72 px out of 4032 — a 1.8% hairline that reads as a rendering bug, while the preview
 *    showed a confident 6% border.
 *  - Worse, the error is *invisible in the test environment*: the preview and the export agree on a
 *    low-resolution test image and disagree on every real photo.
 *  - And dp is a density concept that has no meaning at all in an exported JPEG, which is read on
 *    a device whose density we do not know.
 *
 * So: the margin is a ratio, the ratio is applied to pixels, and the result is rounded to whole
 * pixels once, at the end. Nothing downstream is allowed to reintroduce a density.
 *
 * ## WHY THE BOTTOM IS WIDER
 *
 * See [FrameStyle.bottomMarginRatio]. The asymmetry is the visual signature of a print, so it is
 * part of the layout and not a decoration applied later.
 *
 * ## WHY DEGENERATE INPUT IS NOT AN EXCEPTION
 *
 * The caller is a renderer driven by user gestures; a zero-width bitmap or a margin slider dragged
 * negative is an ordinary transient state, not a programming error. Throwing there would crash the
 * editor mid-edit. [ZERO] is returned instead, and every consumer treats a zero layout as "draw
 * nothing", which is the same thing the user sees when they drag the slider to zero.
 */
data class FrameLayout(
    /** Width of the export canvas, in pixels, border included. */
    val canvasWidth: Int,

    /** Height of the export canvas, in pixels, border included. */
    val canvasHeight: Int,

    /** Where the untouched photo goes inside the canvas. Never fractional, never outside. */
    val image: Rect,

    /** Border width on the left, top and right. Kept so callers can align text to it. */
    val sideMargin: Int,

    /** Border width at the bottom. Equal to [sideMargin] unless the style is asymmetric. */
    val bottomMargin: Int,
) {
    /** The whole canvas as a rect, for containment checks. */
    val canvas: Rect
        get() = Rect(0, 0, canvasWidth, canvasHeight)

    /** True when there is nothing to draw: the degenerate result of bad input. */
    val isZero: Boolean
        get() = canvasWidth <= 0 || canvasHeight <= 0 || image.isEmpty

    /**
     * The region a Specs block may be printed in, for this layout.
     *
     * @return an empty rect for every style that does not print text ([FrameStyle.printsText]), so a
     *   caller that ignores the style flag still cannot print metadata onto a plain border.
     */
    fun specsArea(style: FrameStyle): Rect = specsArea(style, canvasWidth, canvasHeight)

    /**
     * The region a Specs block may be printed in, clipped to an explicit canvas.
     *
     * The area is carved out of the **bottom margin band** — from the bottom edge of the photo to
     * the bottom edge of the canvas — and inset vertically by a quarter of the band on each side.
     * That construction is what makes the "never overlaps the photo" property structural rather
     * than something a test has to hope for: the band starts at `image.bottom`, and the inset is at
     * least one pixel whenever the band is tall enough to be used at all.
     *
     * Horizontally the area is aligned to the photo's own left and right edges, so the caption
     * column matches the image column — the same alignment a printed caption would have — and is
     * then clipped to the canvas in case the caller is measuring against a resized output.
     *
     * @param canvasWidth,canvasHeight the canvas to fit inside. Pass the layout's own values unless
     *   you are laying out a different-sized output; the rect is clipped, never scaled.
     */
    fun specsArea(style: FrameStyle, canvasWidth: Int, canvasHeight: Int): Rect {
        if (!style.printsText) {
            return Rect.EMPTY
        }
        return textArea(style, canvasWidth, canvasHeight)
    }

    /**
     * The region any burned-in text may use: the Specs block *and* the date stamp.
     *
     * Separate from [specsArea] because the date stamp is a recipe-level choice that applies to any
     * frame with a bottom margin, while the Specs block is a property of the frame style. Both live
     * in the same band, and the compositor sets them side by side inside it.
     *
     * [style] is taken but not consulted: the band is a property of the geometry, and every style
     * that has a bottom margin has it. The parameter stays so that a future style which reserves a
     * *side* column instead of a bottom band can be handled here without changing the signature the
     * compositor already calls.
     */
    fun textArea(style: FrameStyle, canvasWidth: Int, canvasHeight: Int): Rect {
        if (isZero || canvasWidth <= 0 || canvasHeight <= 0) {
            return Rect.EMPTY
        }
        val bandTop = image.bottom
        val bandBottom = canvasHeight
        val bandHeight = bandBottom - bandTop
        // Below this the band is a hairline: any inset would leave no rows, and printing into a
        // 1-2 px strip produces illegible noise rather than a caption.
        if (bandHeight < MIN_USABLE_BAND_PX) {
            return Rect.EMPTY
        }
        val inset = bandHeight / 4
        val top = bandTop + inset
        val bottom = bandBottom - inset
        val left = maxOf(image.left, 0)
        val right = minOf(image.right, canvasWidth)
        if (bottom <= top || right <= left) {
            return Rect.EMPTY
        }
        return Rect(left, top, right, bottom)
    }

    companion object {
        /** The result for input that cannot produce a frame. Callers draw nothing. */
        val ZERO: FrameLayout = FrameLayout(0, 0, Rect.EMPTY, 0, 0)

        /**
         * A bottom band shorter than this (in pixels) is not worth printing into.
         *
         * Four pixels is the point below which `bandHeight / 4` rounds to zero inset, i.e. the only
         * values that would let the text rect touch the photo's edge.
         */
        private const val MIN_USABLE_BAND_PX: Int = 4

        /**
         * Computes the export geometry for one photo in one frame.
         *
         * The arithmetic, in order:
         *  1. `shortEdge` = the shorter side of the *image*, in image pixels.
         *  2. `side` = `shortEdge * margin * style.marginScale`, rounded half up.
         *  3. `bottom` = `side * style.bottomMarginRatio`, rounded half up, so the asymmetry is a
         *     fixed multiple of the side border and cannot drift when the margin changes.
         *  4. canvas = image plus the border on each side.
         *
         * The side border is clamped to half the shorter edge. The photo is never resized, so this
         * is not about the photo disappearing — it is about the frame staying a frame. Past that
         * point the border is wider than the picture and the export becomes a mat with a stamp in
         * it; a slider dragged to its maximum should not silently do that.
         *
         * @param imageWidth,imageHeight source bitmap size in pixels. Must be positive.
         * @param style the frame being applied.
         * @param margin border width as a fraction of the shorter image edge, from `FrameRecipe`.
         *   Negative, NaN or infinite values are rejected as degenerate rather than clamped: a
         *   clamped NaN would silently produce a frame nobody asked for.
         * @return the layout, or [ZERO] when the input cannot produce one.
         */
        fun compute(
            imageWidth: Int,
            imageHeight: Int,
            style: FrameStyle,
            margin: Float,
        ): FrameLayout {
            if (imageWidth <= 0 || imageHeight <= 0) {
                return ZERO
            }
            if (!margin.isFinite() || margin < 0f) {
                return ZERO
            }
            val shortEdge = min(imageWidth, imageHeight)
            val scale = margin * style.marginScale
            if (scale <= 0f) {
                // Full bleed. Still a layout, not a zero: the photo is the canvas.
                return FrameLayout(
                    canvasWidth = imageWidth,
                    canvasHeight = imageHeight,
                    image = Rect(0, 0, imageWidth, imageHeight),
                    sideMargin = 0,
                    bottomMargin = 0,
                )
            }
            val maxSide = (shortEdge - 1) / 2
            val side = min(roundHalfUp(shortEdge.toFloat() * scale), maxSide)
            if (side <= 0) {
                // The margin is positive but rounds to nothing on this image: a sub-pixel border
                // would be invisible, and drawing it would only cost a resample.
                return FrameLayout(
                    canvasWidth = imageWidth,
                    canvasHeight = imageHeight,
                    image = Rect(0, 0, imageWidth, imageHeight),
                    sideMargin = 0,
                    bottomMargin = 0,
                )
            }
            val bottom = max(side, roundHalfUp(side.toFloat() * style.bottomMarginRatio))
            return FrameLayout(
                canvasWidth = imageWidth + 2 * side,
                canvasHeight = imageHeight + side + bottom,
                image = Rect(side, side, side + imageWidth, side + imageHeight),
                sideMargin = side,
                bottomMargin = bottom,
            )
        }

        /**
         * Rounds a non-negative float to the nearest pixel, ties away from zero.
         *
         * Written as `floor(v + 0.5)` rather than `kotlin.math.round` because `round` breaks ties to
         * even, which would make 181.5 px and 182.5 px both land on 182 — a one-pixel discontinuity
         * in the border as the user drags the margin slider, visible as a shimmer.
         */
        private fun roundHalfUp(value: Float): Int = floor(value + 0.5f).toInt()
    }
}
