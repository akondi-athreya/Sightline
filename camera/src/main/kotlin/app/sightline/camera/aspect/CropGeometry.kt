package app.sightline.camera.aspect

/**
 * Pure integer and float geometry for turning a sensor-sized frame into a
 * shot-sized one.
 *
 * The problem this solves: the sensor delivers a fixed shape (say 4080x3060, 4:3)
 * while the user has picked 4:5. The preview and the JPEG must show the *same*
 * region, or the photo stops matching what was framed. That means the crop has to
 * be computed once, in source pixels, and then used both to drive the preview
 * viewport and to cut the captured frame.
 *
 * Two rules are load-bearing and are documented on the functions that use them:
 *
 * - Rounding: derived dimensions round to the nearest pixel with halves rounded
 *   up, and the leftover margin is split with a floor, so the crop is centred to
 *   within half a pixel. See [centerCrop].
 * - Rotation: a rotated frame has swapped dimensions, and the crop rect is
 *   returned in the coordinate frame of the *rotated* image. Both
 *   [cropForRotation] and [previewViewport] take the same `quarterTurns` and
 *   therefore express their result in that same rotated frame; a caller that
 *   passes the same turns to both gets a preview region and a capture crop that
 *   describe the identical pixels. Passing turns to only one of them is the
 *   mismatch this unit exists to prevent.
 *
 * Every function is total: degenerate input (zero or negative sizes) yields a
 * zero-area rect instead of throwing, because callers hit this routinely - a
 * view that has not been laid out yet reports 0x0, and a surface callback can
 * fire with a stale size after a rotation. A source too small to represent the
 * requested ratio at all is treated the same way: a documented empty rect, never
 * a crop of the wrong shape.
 *
 * There are no Android framework imports here on purpose: this unit is compiled
 * and tested on the JVM, and the maths is the part that has to be provably right.
 */
object CropGeometry {

    /**
     * An axis-aligned rectangle in integer pixels.
     *
     * [width] and [height] are extents, not an exclusive right/bottom edge, so
     * `left + width` is the first column *after* the rect. A rect is empty when
     * either extent is zero or negative.
     */
    data class IntRect(val left: Int, val top: Int, val width: Int, val height: Int) {

        /** First column after this rect, i.e. `left + width`. */
        val right: Int get() = left + width

        /** First row after this rect, i.e. `top + height`. */
        val bottom: Int get() = top + height

        /** True when the rect covers no pixels at all. */
        val isEmpty: Boolean get() = width <= 0 || height <= 0

        /** Area in pixels; zero for an empty rect. */
        val area: Long get() = if (isEmpty) 0L else width.toLong() * height.toLong()
    }

    /**
     * A rectangle in normalised coordinates, where 0..1 spans the whole source
     * along each axis independently. Used to drive the preview texture matrix.
     */
    data class FloatRect(val left: Float, val top: Float, val width: Float, val height: Float) {

        /** Right edge, `left + width`, normally at most 1. */
        val right: Float get() = left + width

        /** Bottom edge, `top + height`, normally at most 1. */
        val bottom: Float get() = top + height

        /** True when the rect covers no area. */
        val isEmpty: Boolean get() = width <= 0f || height <= 0f
    }

    private val EMPTY_INT_RECT = IntRect(left = 0, top = 0, width = 0, height = 0)
    private val EMPTY_FLOAT_RECT = FloatRect(left = 0f, top = 0f, width = 0f, height = 0f)

    /**
     * Returns the largest rectangle of [target]'s shape that fits inside a
     * `sourceWidth` x `sourceHeight` frame, centred, in source pixels.
     *
     * WHY this shape: the rect is *inscribed*, never larger than the source. The
     * limiting axis keeps the full source extent and the other axis is derived
     * from it, which is the only way to guarantee (a) no upscaling and (b) that
     * the crop is exactly the target ratio rather than a stretched version of it.
     * The comparison of source shape against target shape is done by
     * cross-multiplying integers (`sourceWidth * target.heightRatio` versus
     * `sourceHeight * target.widthRatio`), so a source that already matches the
     * target exactly is recognised as a match and is returned whole, with no
     * one-pixel shave from float error.
     *
     * ROUNDING RULE, documented because tests assert it:
     * - The derived extent is `round(limitExtent * ratioNumerator / ratioDenominator)`
     *   with halves rounded up (away from zero). All arithmetic is in [Long], so a
     *   large sensor never overflows an Int.
     * - The margin on the other axis is `(source - extent)` split with an integer
     *   floor division by 2, so `left = floor((sourceWidth - width) / 2)`. This is
     *   why a 2295-wide crop of a 4080-wide source starts at 892 and not 893: the
     *   odd leftover pixel goes to the right/bottom side, which keeps `left` and
     *   `top` non-negative and keeps `left + width <= sourceWidth` exact.
     * - The result is still clamped to the source bounds, so the returned rect can
     *   never escape the frame even if a future rounding change overshoots.
     *
     * MINIMUM SIZE, documented because it is a behaviour and not just a guard: a
     * source whose short edge is smaller than the target's larger ratio unit has no
     * rectangle of that shape at all. A 1x1 source has no 9:16 crop; deriving one
     * would return a square labelled 9:16, which is worse than admitting there is
     * nothing to show. Such a source yields the same zero-area rect as a 0x0 one.
     * This is the case an unmeasured view hits, so it must be documented, not
     * silently wrong.
     *
     * @return a rect inside the source, or a zero-area rect if any input size is
     *   zero or negative, or too small to represent [target].
     */
    fun centerCrop(sourceWidth: Int, sourceHeight: Int, target: ShotAspect): IntRect {
        if (sourceWidth <= 0 || sourceHeight <= 0) {
            return EMPTY_INT_RECT
        }
        if (!canRepresent(sourceWidth = sourceWidth, sourceHeight = sourceHeight, target = target)) {
            return EMPTY_INT_RECT
        }

        // Integer cross-multiplication: true when the source is wider than the
        // target, i.e. the height is the limiting axis.
        val sourceIsWider: Boolean =
            sourceWidth.toLong() * target.heightRatio > sourceHeight.toLong() * target.widthRatio

        var width: Int
        var height: Int
        if (sourceIsWider) {
            height = sourceHeight
            width = roundScaled(sourceHeight.toLong(), target.widthRatio, target.heightRatio).toInt()
        } else {
            width = sourceWidth
            height = roundScaled(sourceWidth.toLong(), target.heightRatio, target.widthRatio).toInt()
        }

        // Defensive clamp: rounding can at most land on the source bound, but the
        // invariant "never exceeds the source" is worth stating in code.
        if (width > sourceWidth) {
            width = sourceWidth
        }
        if (height > sourceHeight) {
            height = sourceHeight
        }
        if (width <= 0 || height <= 0) {
            return EMPTY_INT_RECT
        }

        val left = (sourceWidth - width) / 2
        val top = (sourceHeight - height) / 2
        return IntRect(left = left, top = top, width = width, height = height)
    }

    /**
     * Same as [centerCrop], but for a frame that is rotated by `quarterTurns`
     * quarter turns (90 degrees each) before it is cropped.
     *
     * WHY this exists: a phone held in portrait while the sensor is mounted
     * landscape delivers a landscape buffer that the pipeline turns upright. If
     * the crop is computed from the unrotated buffer, a 3:4 shot of an upright
     * scene comes out landscape - the "sideways photo" bug. Rotation is handled
     * here, once, rather than being re-derived at each call site.
     *
     * ROTATION CONVENTION, documented because tests assert it:
     * - `quarterTurns` is the number of clockwise 90 degree turns applied to the
     *   image *before* cropping, and it is normalised modulo 4 into 0..3, so -1
     *   means the same as 3 and 5 the same as 1.
     * - An odd number of turns swaps the axes, so the effective frame is
     *   `height x width`; an even number keeps `width x height`.
     * - The returned rect is expressed in the pixel frame of the *rotated* image,
     *   ready to be applied directly to the already-rotated bitmap or buffer.
     *   It is not mapped back into the original buffer's coordinates.
     * - For 0 and 2 turns the rect is numerically identical, because the crop is
     *   centred: a 180 degree turn moves the centre onto itself, so a centred rect
     *   maps to itself.
     *
     * @return a rect inside the rotated frame, or a zero-area rect for degenerate
     *   or too-small sizes.
     */
    fun cropForRotation(width: Int, height: Int, target: ShotAspect, quarterTurns: Int): IntRect {
        if (width <= 0 || height <= 0) {
            return EMPTY_INT_RECT
        }
        return if (normaliseTurns(quarterTurns) % 2 == 1) {
            centerCrop(sourceWidth = height, sourceHeight = width, target = target)
        } else {
            centerCrop(sourceWidth = width, sourceHeight = height, target = target)
        }
    }

    /**
     * Returns the part of the source, in normalised 0..1 coordinates, that a
     * fill-scaled preview must show so that the preview matches the capture.
     *
     * WHY this shape: the capture is [cropForRotation] of the source to [target],
     * so the preview has to show exactly that same region. Anything else
     * reintroduces the "the photo does not match what I framed" bug - for example a
     * preview that fills the view with the whole 4:3 sensor while the JPEG is a 4:5
     * centre crop silently loses the sides the user could see.
     *
     * ROTATION: [quarterTurns] must be the same value the caller passes to
     * [cropForRotation], and the returned region is expressed in the *rotated*
     * frame - the same frame the crop rect is in, and the same frame the caller
     * rotates its preview texture into. Normalising against the rotated frame is
     * what makes the two functions agree: an odd number of turns makes the capture
     * crop the whole rotated frame, and this function then reports the whole
     * region (0, 0, 1, 1). Normalising against the unrotated source instead is the
     * bug this parameter fixes - it reported a region covering 56% of the width
     * while the capture took 100% of it.
     *
     * The region is the centre crop expressed as fractions of the *rotated* frame,
     * each axis normalised independently:
     * `left = crop.left / frameWidth`, `width = crop.width / frameWidth`, and the
     * same on the vertical axis. Note the consequence: because the two axes use
     * different denominators, `FloatRect.width / FloatRect.height` is *not* the
     * target ratio. The region is correct in rotated-pixel space, where
     * `(width * frameWidth) / (height * frameHeight)` equals the target ratio.
     * That pixel-space test is the one to assert against.
     *
     * The view size is used only as a validity guard: a view that has not been
     * measured reports zero, and there is nothing meaningful to show. The view size
     * deliberately does not shrink the region, because clamping the region to the
     * view's own shape would show less than the capture takes. When the view shape
     * differs from the target shape the caller must letterbox the region to fill
     * the view without cropping it further.
     *
     * @param quarterTurns clockwise quarter turns applied to the source before the
     *   crop, normalised modulo 4; 0 means "no rotation", which is the behaviour of
     *   the previous signature.
     * @return a rect inside 0..1 on both axes, or a zero-area rect for degenerate
     *   source or view sizes, or a source too small to represent [target].
     */
    fun previewViewport(
        sourceWidth: Int,
        sourceHeight: Int,
        target: ShotAspect,
        viewWidth: Int,
        viewHeight: Int,
        quarterTurns: Int = 0
    ): FloatRect {
        if (sourceWidth <= 0 || sourceHeight <= 0 || viewWidth <= 0 || viewHeight <= 0) {
            return EMPTY_FLOAT_RECT
        }

        val turns = normaliseTurns(quarterTurns)
        val frameWidth = if (turns % 2 == 1) sourceHeight else sourceWidth
        val frameHeight = if (turns % 2 == 1) sourceWidth else sourceHeight

        val crop = cropForRotation(
            width = sourceWidth,
            height = sourceHeight,
            target = target,
            quarterTurns = turns
        )
        if (crop.isEmpty) {
            return EMPTY_FLOAT_RECT
        }

        return FloatRect(
            left = crop.left.toFloat() / frameWidth.toFloat(),
            top = crop.top.toFloat() / frameHeight.toFloat(),
            width = crop.width.toFloat() / frameWidth.toFloat(),
            height = crop.height.toFloat() / frameHeight.toFloat()
        )
    }

    /**
     * True when a `sourceWidth` x `sourceHeight` frame contains at least one
     * integer rectangle of [target]'s shape.
     *
     * The test is exact and device-independent: the short edge must be at least the
     * larger of the target's two ratio units, because a ratio of 9:16 needs 16
     * pixels of height before a single valid width exists. Anything smaller is a
     * view that has not been laid out (or a nonsense size), not a frame we should
     * pretend to crop.
     */
    private fun canRepresent(sourceWidth: Int, sourceHeight: Int, target: ShotAspect): Boolean {
        val shortEdge = minOf(sourceWidth, sourceHeight)
        val largestUnit = maxOf(target.widthRatio, target.heightRatio)
        return shortEdge >= largestUnit
    }

    /** Normalises any turn count into 0..3, so -1 means 3 and 5 means 1. */
    private fun normaliseTurns(quarterTurns: Int): Int = ((quarterTurns % 4) + 4) % 4

    /**
     * Returns `value * numerator / denominator` rounded to the nearest integer,
     * with halves rounded up (away from zero).
     *
     * Implemented as `floor((2 * value * numerator + denominator) / (2 * denominator))`
     * in [Long] so no intermediate product can overflow and no float rounding can
     * creep in. The `+ denominator` in the numerator is what turns a truncating
     * division into a half-up rounding.
     */
    private fun roundScaled(value: Long, numerator: Int, denominator: Int): Long {
        val num = numerator.toLong()
        val den = denominator.toLong()
        return (2L * value * num + den) / (2L * den)
    }
}
