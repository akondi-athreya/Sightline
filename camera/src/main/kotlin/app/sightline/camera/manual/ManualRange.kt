package app.sightline.camera.manual

import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * One closed min/max window for a single manual control, plus the clamping rules that keep a
 * request inside it.
 *
 * Why this type exists: every manual control in this app ends up as a camera2 request value, and
 * the device rejects or silently mangles values outside the range it reported. Those ranges are
 * not uniform either: the vivo I2203 reports ISO 50-3200 and a 78 us - 10.5 s shutter, while the
 * realme RMX3461 reports ISO 100-1600 and a 10 us - 32 s shutter. A default of ISO 50 is therefore
 * in range on one phone and out of range on the other. Clamping through this type, at the last
 * moment before the value is written into a request, is what makes a single UI code path correct on
 * both.
 *
 * Deliberately pure Kotlin, with no `android.*` import, so the clamping rules are exercised by
 * plain JVM unit tests instead of by a phone.
 *
 * Two design points worth knowing before using it:
 *  - [isSupported] is false when the window is degenerate (max <= min) or either bound is not
 *    finite. A fixed-focus lens reports a minimum focus distance of 0 dioptres, which makes the
 *    focus window 0..0; that is "no manual focus travel", not "a range of one value", and it must
 *    not be offered as a slider. A vendor that reports a reversed range produces the same verdict.
 *  - [clamp] answers "what value should I send" and returns NaN when it has no honest answer, while
 *    [clampOrNull] / [clampIntOrNull] / [clampNanosOrNull] answer "should I send anything at all"
 *    and return null. Request building must use the null-returning forms: a NaN written into a
 *    capture request is rejected by the framework, and a clamped-to-garbage value is worse, because
 *    it looks like the user's setting was honoured.
 *
 * Equality caveat: [UNSUPPORTED] holds NaN bounds, and NaN is not equal to itself, so two unsupported
 * ranges do not compare equal under [equals]. Test support with [isSupported], never by comparing
 * against [UNSUPPORTED].
 */
data class ManualRange(val min: Float, val max: Float) {

    /**
     * True only when this window can honestly hold a value: both bounds finite and a real span.
     *
     * The strict `max > min` is what turns "min == max" into unsupported. For ISO and shutter that
     * means a device that reports a single usable value, which no HAL actually honours as a
     * settable window; for focus it is the fixed-focus lens described above.
     */
    val isSupported: Boolean
        get() = min.isFinite() && max.isFinite() && max > min

    /** Width of the window, or NaN when [isSupported] is false. */
    val span: Float
        get() = if (isSupported) max - min else Float.NaN

    /**
     * Clamps [value] into this window.
     *
     * Returns [Float.NaN] when the window is unsupported or [value] itself is NaN or infinite,
     * because neither case has a value that may be sent to the hardware. Callers that build capture
     * requests should prefer [clampOrNull], which turns that NaN into the null they need.
     */
    fun clamp(value: Float): Float {
        if (!isSupported) return Float.NaN
        if (!value.isFinite()) return Float.NaN
        return value.coerceIn(min, max)
    }

    /**
     * Clamps [value] into this window, preserving null.
     *
     * A null input stays null and never becomes zero: "the user has not chosen a focus distance" and
     * "the user chose infinity" are different requests, and 0.0 dioptres is a real, meaningful focus
     * distance. Non-finite inputs are rejected to null rather than propagated, so a NaN that leaks
     * out of a slider calculation disables that one control instead of poisoning the whole request.
     */
    fun clampOrNull(value: Float?): Float? {
        if (value == null) return null
        val clamped = clamp(value)
        return if (clamped.isFinite()) clamped else null
    }

    /**
     * Clamps an integer-valued control (ISO, exposure compensation in EV steps) into this window.
     *
     * The float window is narrowed to the whole numbers it actually contains before the rounded
     * result is clamped again, so the returned value is both a valid integer and inside the range.
     * Without that second clamp a window such as 99.5..1600.4 could return 1600 for a request of
     * 1600.4 and a window such as 100.2..100.6 could return a value outside the window entirely.
     */
    fun clampIntOrNull(value: Int?): Int? {
        if (value == null) return null
        val clamped = clamp(value.toFloat())
        if (!clamped.isFinite()) return null
        val lower = ceil(min.toDouble()).toInt()
        val upper = floor(max.toDouble()).toInt()
        val rounded = clamped.roundToInt()
        return if (lower <= upper) rounded.coerceIn(lower, upper) else rounded
    }

    /**
     * Clamps a nanosecond duration (shutter speed) into this window.
     *
     * Shutter ranges come off the probe as `Long` nanoseconds but the window is stored as `Float`, so
     * the conversion is not lossless: a float carries 24 significant bits, which at the longest
     * shutter a phone reports (32 s, i.e. 3.2e10 ns) means a spacing of about 2 us. That error is far
     * below any device's exposure step and the HAL rounds to its own step anyway, but it is why the
     * result is treated as "the requested time, to within a microsecond" and never as exact. The
     * result is clamped once more against the whole nanoseconds the window contains, so it can never
     * land outside the range this object reports.
     */
    fun clampNanosOrNull(value: Long?): Long? {
        if (value == null) return null
        val clamped = clamp(value.toFloat())
        if (!clamped.isFinite()) return null
        val lower = ceil(min.toDouble()).toLong()
        val upper = floor(max.toDouble()).toLong()
        val rounded = clamped.roundToLong()
        return if (lower <= upper) rounded.coerceIn(lower, upper) else rounded
    }

    companion object {
        /**
         * The answer for "this control has no usable range on this device".
         *
         * Holds NaN bounds so that [isSupported] is false without a special case, and every
         * null-returning clamp hands back null for it. Compare with [isSupported], not with equality.
         */
        val UNSUPPORTED: ManualRange = ManualRange(Float.NaN, Float.NaN)

        /**
         * Builds a window from the probe's nullable float bounds, never throwing.
         *
         * A null bound (the characteristic was absent), a non-finite bound, or a reversed pair
         * (`max <= min`, a real vendor bug) all collapse to [UNSUPPORTED]. That is the point: a
         * missing or malformed capability report must disable one control, not take down the screen.
         */
        fun fromBounds(min: Float?, max: Float?): ManualRange {
            if (min == null || max == null) return UNSUPPORTED
            return sanitise(ManualRange(min, max))
        }

        /** [fromBounds] for integer bounds, as the probe reports ISO sensitivity. */
        fun fromIntBounds(min: Int?, max: Int?): ManualRange {
            if (min == null || max == null) return UNSUPPORTED
            return sanitise(ManualRange(min.toFloat(), max.toFloat()))
        }

        /** [fromBounds] for the probe's `Long` nanosecond exposure bounds. */
        fun fromNanosBounds(min: Long?, max: Long?): ManualRange {
            if (min == null || max == null) return UNSUPPORTED
            return sanitise(ManualRange(min.toFloat(), max.toFloat()))
        }

        /** A window known to be good, for callers that already validated their own bounds. */
        fun of(min: Float, max: Float): ManualRange = sanitise(ManualRange(min, max))

        private fun sanitise(range: ManualRange): ManualRange =
            if (range.isSupported) range else UNSUPPORTED
    }
}
