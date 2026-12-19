package app.sightline.camera.analysis

/**
 * Luma statistics over a frame's Y plane.
 *
 * Why this file exists: the guidance solver already consumes two numbers - how much of the frame is
 * blown out and how much is crushed to black - and until now nothing in the app computed them. They
 * are the two failure modes a user can actually act on ("too much sky", "you are shooting into a
 * dark corner"), and they are cheap: one pass over the Y plane, no allocation, no Android type in
 * sight.
 *
 * Why it is pure Kotlin: this is the part of the analysis pipeline that must be provable on a JVM
 * with no device, no camera and no Robolectric. Keeping `android.*` out of this file is what lets
 * [LumaHistogramTest] run as a plain unit test, and it keeps the maths independent of whichever
 * camera backend produced the frame.
 *
 * ## Input
 *
 * A luma buffer is the Y plane of an NV21 / YUV_420_888 frame: one unsigned byte per pixel, `0` is
 * black and `255` is white. Kotlin's [Byte] is signed, so every value is read through
 * `and 0xFF` - a `0xFF` byte is `-1` to the language and `255` to the sensor, and getting that wrong
 * turns every highlight into a shadow.
 *
 * ## Thresholds
 *
 * A pixel counts as a clipped highlight when its luma is strictly above [HIGHLIGHT_CEILING] (250)
 * and as a clipped shadow when it is strictly below [SHADOW_FLOOR] (5). Strict, not inclusive: a
 * pixel at exactly 250 still carries usable detail, and counting it as clipped would make an
 * already-correct exposure look blown. The two bands do not overlap, so on a normal frame the two
 * fractions cannot sum above 1.
 *
 * ## Edge cases
 *
 * - An empty buffer returns `0`, never `NaN`. `0f / 0` is `NaN` in Kotlin and `NaN` compares false
 *   against every threshold downstream, so an empty frame would silently disable the solver's
 *   clipping branches instead of reporting "nothing is clipped".
 * - A null buffer is treated the same way. Kotlin callers cannot pass one, but this object is
 *   reached from Java call sites and from a frame that arrived without a Y plane, and a
 *   statistics helper must not be the thing that throws.
 * - A short read - fewer bytes than `width * height` - is not an error here. The fraction is taken
 *   over the bytes actually present, which is the only honest denominator available.
 * - Every result is clamped to `0f..1f` and checked for finiteness, so no consumer has to.
 */
object LumaHistogram {

    /**
     * Pixels strictly brighter than this are counted as clipped highlights.
     *
     * 250 rather than 255 because sensor highlight roll-off reaches full white a stop before the
     * detail is gone; 250 is the last value that still carries texture.
     */
    const val HIGHLIGHT_CEILING: Int = 250

    /** Pixels strictly darker than this are counted as clipped shadows. */
    const val SHADOW_FLOOR: Int = 5

    /** Largest luma value a Y-plane byte can hold. */
    const val MAX_LUMA: Int = 255

    /**
     * Fraction of pixels whose luma is above [HIGHLIGHT_CEILING], in `0f..1f`.
     *
     * @param luma the Y plane, one unsigned byte per pixel; null or empty returns `0f`.
     * @return `0f` for an empty or null buffer, otherwise the clipped fraction clamped to `0f..1f`.
     */
    fun clippedHighlights(luma: ByteArray?): Float =
        fractionOf(luma) { value -> value > HIGHLIGHT_CEILING }

    /**
     * Fraction of pixels whose luma is below [SHADOW_FLOOR], in `0f..1f`.
     *
     * @param luma the Y plane, one unsigned byte per pixel; null or empty returns `0f`.
     * @return `0f` for an empty or null buffer, otherwise the crushed fraction clamped to `0f..1f`.
     */
    fun clippedShadows(luma: ByteArray?): Float =
        fractionOf(luma) { value -> value < SHADOW_FLOOR }

    /**
     * Mean luma of the buffer in raw luma units, `0f..255f`.
     *
     * Deliberately not normalised: this is a diagnostic ("the scene is metering around 120"), and
     * dividing by 255 at the call site is one multiply that the caller can see. Use
     * [meanLumaNormalised] when a `0f..1f` figure is what is wanted.
     *
     * @param luma the Y plane, one unsigned byte per pixel; null or empty returns `0f`.
     */
    fun meanLuma(luma: ByteArray?): Float {
        if (luma == null || luma.isEmpty()) return 0f
        var sum = 0L
        for (value in luma) {
            sum += (value.toInt() and 0xFF).toLong()
        }
        val mean = sum.toFloat() / luma.size.toFloat()
        if (!mean.isFinite()) return 0f
        return mean.coerceIn(0f, MAX_LUMA.toFloat())
    }

    /**
     * [meanLuma] expressed as a fraction of full scale, in `0f..1f`.
     *
     * @param luma the Y plane, one unsigned byte per pixel; null or empty returns `0f`.
     */
    fun meanLumaNormalised(luma: ByteArray?): Float =
        (meanLuma(luma) / MAX_LUMA.toFloat()).coerceIn(0f, 1f)

    /**
     * Counts the bytes satisfying [predicate] and returns the fraction, defensively.
     *
     * One implementation for both clipped fractions so the empty, short-read, non-finite and clamp
     * behaviour cannot drift between them.
     */
    private inline fun fractionOf(luma: ByteArray?, predicate: (Int) -> Boolean): Float {
        if (luma == null || luma.isEmpty()) return 0f
        var matched = 0
        for (value in luma) {
            if (predicate(value.toInt() and 0xFF)) {
                matched++
            }
        }
        val fraction = matched.toFloat() / luma.size.toFloat()
        if (!fraction.isFinite()) return 0f
        return fraction.coerceIn(0f, 1f)
    }
}
