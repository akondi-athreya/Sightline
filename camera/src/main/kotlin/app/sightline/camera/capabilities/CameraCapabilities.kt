package app.sightline.camera.capabilities

import app.sightline.camera.aspect.ShotAspect
import app.sightline.camera.probe.LensCapabilities
import java.util.Locale
import java.util.logging.Logger

/**
 * Aspect ratios the UI is allowed to offer for one lens.
 *
 * Declared here, instead of reusing androidx.camera.core.AspectRatio, so that the gating logic in
 * this file stays free of Android types and can be exercised by plain JVM unit tests. A binding
 * layer can map these values onto CameraX constants without this file knowing about them.
 *
 * Orientation: these are *sensor* ratios, landscape, width:height. The product-facing shot shapes
 * are portrait and live in [ShotAspect]; [AspectMapping] is the only supported translation between
 * the two, because they are not one-to-one (a 4:3 sensor yields both 3:4 and 4:5 shots).
 */
enum class CaptureAspectRatio(val widthUnits: Int, val heightUnits: Int) {
    RATIO_4_3(4, 3),
    RATIO_16_9(16, 9),
    RATIO_1_1(1, 1);

    /** Long edge divided by short edge, used to test whether a crop fits the sensor. */
    val ratio: Float
        get() = widthUnits.toFloat() / heightUnits.toFloat()
}

/**
 * The camera2 hardware level, as a closed set.
 *
 * Why a closed enum: the level string is the *only* signal we have that a device honours manual
 * capture settings, and it arrives as free text from the probe. Matching it by substring is a
 * fail-open bug - `"LEVEL_3_LEGACY"` contains `"LEVEL_3"`, `"NOT_FULL"` contains `"FULL"`, and an
 * empty or unrecognised string contains nothing but was previously read as "not LEGACY", which
 * un-gated RAW. Parsing into this enum once, with [UNKNOWN] as the default for anything the closed
 * table does not recognise, makes every gate fail CLOSED instead.
 *
 * Only [FULL] and [LEVEL_3] promise manual per-frame control; [LEGACY] ignores those settings and
 * [LIMITED] implements them inconsistently. RAW is guaranteed from [LIMITED] upwards. [EXTERNAL]
 * describes a plugged-in camera (HDMI/USB capture) and cannot emit DNG.
 */
enum class HardwareLevel {

    LEGACY,
    LIMITED,
    FULL,
    LEVEL_3,
    EXTERNAL,

    /** Anything the probe reported that this enum does not recognise, including null and "". */
    UNKNOWN;

    /** True when the level is allowed to expose manual sensor and manual post-processing control. */
    val supportsManualControl: Boolean
        get() = this == FULL || this == LEVEL_3

    /** True when the level is allowed to emit RAW/DNG. */
    val supportsRawCapture: Boolean
        get() = this == LIMITED || this == FULL || this == LEVEL_3

    companion object {
        /** Prefix of `CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_*` names. */
        private const val INFO_SUPPORTED_PREFIX: String = "INFO_SUPPORTED_HARDWARE_LEVEL_"

        /** Prefix some HALs use when they report the short enum name. */
        private const val HARDWARE_LEVEL_PREFIX: String = "HARDWARE_LEVEL_"

        /**
         * Parses a reported hardware level into this closed set.
         *
         * The string is trimmed, upper-cased with [Locale.ROOT] (so Turkish dotless-i cannot change
         * the comparison), has '-' and spaces folded to '_', and has one of the two documented
         * prefixes stripped. The remainder must match a [HardwareLevel] name *exactly*; there is no
         * substring or prefix matching anywhere in this function, so `"NOT_FULL"`,
         * `"FULLY_UNSUPPORTED"`, `"LEVEL3_NOT_REALLY"`, `"LEVEL_3_LEGACY"`, `"LIMITED_HARDWARE"`,
         * `""` and `null` all parse to [UNKNOWN].
         */
        fun parse(raw: String?): HardwareLevel {
            if (raw == null) return UNKNOWN
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return UNKNOWN
            var normalised = trimmed.uppercase(Locale.ROOT).replace('-', '_').replace(' ', '_')
            normalised = when {
                normalised.startsWith(INFO_SUPPORTED_PREFIX) -> normalised.removePrefix(INFO_SUPPORTED_PREFIX)
                normalised.startsWith(HARDWARE_LEVEL_PREFIX) -> normalised.removePrefix(HARDWARE_LEVEL_PREFIX)
                else -> normalised
            }
            return when (normalised) {
                "LEGACY" -> LEGACY
                "LIMITED" -> LIMITED
                "FULL" -> FULL
                "LEVEL_3" -> LEVEL_3
                "LEVEL3" -> LEVEL_3
                // `INFO_SUPPORTED_HARDWARE_LEVEL_3` strips to the bare digit.
                "3" -> LEVEL_3
                "EXTERNAL" -> EXTERNAL
                else -> UNKNOWN
            }
        }
    }
}

/**
 * What the UI may actually offer for one lens, derived from the probe's [LensCapabilities].
 *
 * Why this type exists: the raw probe report is a description of hardware, not of permissions.
 * Devices routinely advertise capabilities they honour only partially (a LEGACY camera reports
 * manual sensor control and then ignores every manual request), and CameraX surfaces a few
 * capabilities as nullable ranges. Turning the report into explicit yes/no answers once, in a pure
 * value object, means every screen gates on the same decision and no screen can render a slider
 * that silently does nothing.
 *
 * The booleans are computed from the raw fields, so a value object can never hold a "true" control
 * flag that contradicts its own data, and the type is constructible in a JVM test with no
 * Context and no device.
 *
 * Every gate here fails CLOSED. An unrecognised hardware level, a malformed range, an absent
 * probe record and an unrefined exposure state all resolve to "this control is not offered".
 *
 * Three deliberate distinctions:
 *  - The ranges ([isoRange], [shutterRangeNs]) are *reported facts* and stay populated even when
 *    the matching control is disabled, so diagnostics can show what the hardware claims. The
 *    `can...` flags are the *permissions* the UI must gate on.
 *  - Manual sensor control is only trusted when the probe says the hardware is honest *and* the
 *    hardware level is one where the claim can be true ([HardwareLevel.supportsManualControl]).
 *    Either signal alone is not enough: a LEGACY device can claim the feature, and a FULL device
 *    can be reported dishonestly by a bad vendor HAL.
 *  - [exposureCompensationSteps] is the only field this file cannot derive from the probe, because
 *    the probe contract carries no EV data. It is null until the session refines it from CameraX's
 *    `ExposureState` at bind time via [withExposureCompensation], and [canSetEv] is false while it
 *    is null.
 */
data class CameraCapabilities(
    val hardwareLevel: String,
    val supportsRawCapture: Boolean,
    val supportsManualSensor: Boolean,
    val manualControlsHonest: Boolean,
    val isoRange: IntRange?,
    val shutterRangeNs: LongRange?,
    val maxZoomRatio: Float?,
    val flashAvailable: Boolean,
    val sensorJpegWidth: Int,
    val sensorJpegHeight: Int,
    /**
     * Exposure-compensation support in EV index steps, as CameraX's `ExposureState` reports it, or
     * null when the session has not refined it (or the device does not support EV at all).
     *
     * Negative indices are normal and meaningful here (they are EV offsets, not physical
     * quantities), which is why [canSetEv] does not reuse the positivity rule the ISO and shutter
     * ranges must satisfy.
     */
    val exposureCompensationSteps: IntRange? = null,
) {

    /** The reported level parsed into the closed [HardwareLevel] set; [HardwareLevel.UNKNOWN] if unrecognised. */
    val parsedHardwareLevel: HardwareLevel
        get() = HardwareLevel.parse(hardwareLevel)

    /** True only for a level that parsed as exactly [HardwareLevel.LEGACY]. */
    val isLegacyHardware: Boolean
        get() = parsedHardwareLevel == HardwareLevel.LEGACY

    /**
     * The single gate every manual control must pass.
     *
     * All three conditions are required: the device claims the capability, the probe judged the
     * claim honest, and the hardware level is one where the claim can be true. An unrecognised
     * level fails this gate, which is the point of [HardwareLevel.UNKNOWN].
     */
    val canUseManualControls: Boolean
        get() = supportsManualSensor && manualControlsHonest && parsedHardwareLevel.supportsManualControl

    /**
     * RAW/DNG capture.
     *
     * Gated on the probe's answer *and* on a level that promises RAW
     * ([HardwareLevel.supportsRawCapture]: LIMITED, FULL, LEVEL_3). An unrecognised level is
     * refused, so an empty or unknown level string can no longer enable DNG.
     */
    val canShootRaw: Boolean
        get() = supportsRawCapture && parsedHardwareLevel.supportsRawCapture

    /** ISO slider. Requires an honest manual-sensor device and a physically usable reported range. */
    val canSetIso: Boolean
        get() = canUseManualControls && isUsable(isoRange)

    /** Shutter-speed control, in nanoseconds. Same gate as ISO, with its own range. */
    val canSetShutter: Boolean
        get() = canUseManualControls && isUsable(shutterRangeNs)

    /** Manual focus distance. Same gate as ISO; the probe carries no focus-travel information. */
    val canSetManualFocus: Boolean
        get() = canUseManualControls

    /**
     * Exposure compensation.
     *
     * True only when the session refined [exposureCompensationSteps] from CameraX's `ExposureState`
     * at bind time and that state reports a usable span. The probe contract carries no EV field, so
     * this is false for a plain [from] result - it does not mean "EV is impossible", it means "no
     * caller has verified that EV works on this binding". Fail-closed, per the same rule as every
     * other flag in this class.
     */
    val canSetEv: Boolean
        get() = exposureCompensationSteps?.let { it.last > it.first } ?: false

    /** True when the lens reports a zoom range wider than 1x. */
    val canZoom: Boolean
        get() = (maxZoomRatio ?: 1f) > 1f

    /**
     * The highest ratio at which this sensor still has a real pixel behind every saved pixel.
     *
     * Convenience over [maxSafeZoom] that reads the sensor geometry from this probe report, so a
     * caller holding a `CameraCapabilities` never has to remember which two fields are the sensor
     * size. It is the same number the coach is handed as its zoom ceiling; see the KDoc on
     * [maxSafeZoom] for why the ceiling exists at all.
     *
     * @param outputWidth the width, in pixels, of the photograph the app will actually save.
     * @param outputHeight the height, in pixels, of that photograph.
     * @return at least `1.0f`, and `1.0f` when the probe has no usable sensor geometry.
     */
    fun safeZoomFor(outputWidth: Int, outputHeight: Int): Float =
        maxSafeZoom(
            sensorWidth = sensorJpegWidth,
            sensorHeight = sensorJpegHeight,
            outputWidth = outputWidth,
            outputHeight = outputHeight,
        )

    /** Convenience for "show the pro controls section at all". */
    val supportsAnyManualControl: Boolean
        get() = canSetIso || canSetShutter || canSetManualFocus

    /**
     * Aspect ratios that can be produced from this sensor without upscaling.
     *
     * The sensor's longest edge is fixed, so every ratio narrower than the sensor is reachable by
     * cropping; anything wider would need invented pixels. A ratio is also dropped when the crop
     * would fall below [MIN_SUPPORTED_EDGE_PX], because a thumbnail-sized "16:9 mode" is worse
     * than not offering it. Returns an empty list when the sensor geometry is unknown.
     *
     * This list is in *sensor* orientation. The product-facing portrait shapes are
     * [availableShotAspects].
     */
    val aspectRatios: List<CaptureAspectRatio>
        get() {
            val longEdge = maxOf(sensorJpegWidth, sensorJpegHeight)
            val shortEdge = minOf(sensorJpegWidth, sensorJpegHeight)
            if (longEdge <= 0 || shortEdge <= 0) return emptyList()

            val sensorRatio = longEdge.toFloat() / shortEdge.toFloat()
            val supported = mutableListOf<CaptureAspectRatio>()

            // 4:3 needs a sensor at least 4:3 wide; a square or portrait-only sensor cannot give it.
            if (sensorRatio >= MIN_SENSOR_RATIO_FOR_4_3) {
                supported.add(CaptureAspectRatio.RATIO_4_3)
            }
            // 16:9 is a vertical crop of the full width, so its height is 9/16 of the long edge.
            // The product is formed in Long: a 3e8-pixel-wide sensor overflows an Int here, which
            // silently dropped 16:9 for that sensor even though the crop is 1.7e8 px tall.
            if (longEdge.toLong() * 9L / 16L >= MIN_SUPPORTED_EDGE_PX) {
                supported.add(CaptureAspectRatio.RATIO_16_9)
            }
            // 1:1 is a centre crop whose side is the sensor's short edge.
            if (shortEdge >= MIN_SUPPORTED_EDGE_PX) {
                supported.add(CaptureAspectRatio.RATIO_1_1)
            }
            return supported
        }

    /**
     * Every portrait shot shape this lens can actually deliver, in [ShotAspect] terms.
     *
     * This is the list a ratio picker must render. It exists because [aspectRatios] is expressed in
     * sensor orientation and cannot name 4:5 or 9:16 at all, so a UI gated on [aspectRatios] alone
     * could never offer two of the four shapes the product defines. See [AspectMapping].
     */
    val availableShotAspects: List<ShotAspect>
        get() = aspectRatios.flatMap { ratio -> AspectMapping.shotAspectsFor(ratio) }

    /**
     * Returns a copy carrying the exposure-compensation support the session read from CameraX's
     * `ExposureState`, so [canSetEv] reflects the binding rather than an assumption.
     *
     * @param steps the inclusive range of EV indices the camera accepts, or null when exposure
     *   compensation is unsupported on this binding.
     */
    fun withExposureCompensation(steps: IntRange?): CameraCapabilities = copy(exposureCompensationSteps = steps)

    companion object {
        /** Smallest crop edge we are willing to call a supported mode. */
        const val MIN_SUPPORTED_EDGE_PX: Int = 480

        private const val MIN_SENSOR_RATIO_FOR_4_3: Float = 1.30f

        /**
         * A range is only offered when its span is at least `max / MIN_SPAN_DIVISOR`, i.e. 5% of
         * the top of the range. A one-position slider (`800..800`) is rejected by the `max > min`
         * rule alone; this rule additionally rejects a two-position slider that would read as a
         * broken control (`800..801`).
         */
        private const val MIN_SPAN_DIVISOR: Long = 20L

        /**
         * True when [range] can drive a real slider.
         *
         * A range qualifies only when both bounds are present, the lower bound is strictly
         * positive (ISO 0 and a 0 ns exposure are rejected by every HAL, so a range starting at 0
         * is a malformed report, not a wide range), the upper bound is greater than the lower, and
         * the span is a meaningful fraction of the top of the range.
         */
        fun isUsable(range: IntRange?): Boolean {
            if (range == null) return false
            return isUsable(min = range.first.toLong(), max = range.last.toLong())
        }

        /** Long-range overload of [isUsable], for the nanosecond shutter range. */
        fun isUsable(range: LongRange?): Boolean {
            if (range == null) return false
            return isUsable(min = range.first, max = range.last)
        }

        private fun isUsable(min: Long, max: Long): Boolean {
            if (min <= 0L) return false
            if (max <= min) return false
            val span = max - min
            return span >= max / MIN_SPAN_DIVISOR
        }

        /**
         * Maps a probe record onto the flags the UI reads.
         *
         * A range is carried over exactly as reported, because it is a diagnostic fact, and a
         * device that reports a reversed, negative, zero-based or single-valued range (a real
         * vendor bug) is refused by [isUsable] rather than by being rewritten here. That split is
         * why no caller needs to null-check before use and why a malformed report disables a
         * slider instead of crashing the screen.
         *
         * The result's [canSetEv] is false: EV is refined by the session through
         * [withExposureCompensation] once a camera is bound.
         */
        fun from(lens: LensCapabilities): CameraCapabilities {
            val isoMin = lens.isoMin
            val isoMax = lens.isoMax
            val isoRange = if (isoMin != null && isoMax != null) {
                isoMin..isoMax
            } else {
                null
            }

            val exposureMin = lens.exposureMinNs
            val exposureMax = lens.exposureMaxNs
            val shutterRangeNs = if (exposureMin != null && exposureMax != null) {
                exposureMin..exposureMax
            } else {
                null
            }

            return CameraCapabilities(
                hardwareLevel = lens.hardwareLevel,
                supportsRawCapture = lens.supportsRaw,
                supportsManualSensor = lens.supportsManualSensor,
                manualControlsHonest = lens.manualControlsHonest,
                isoRange = isoRange,
                shutterRangeNs = shutterRangeNs,
                maxZoomRatio = lens.maxZoomRatio,
                flashAvailable = lens.flashAvailable,
                sensorJpegWidth = lens.maxJpegWidth,
                sensorJpegHeight = lens.maxJpegHeight,
            )
        }
    }
}

/**
 * The highest zoom ratio at which the sensor still has a real pixel behind every saved pixel.
 *
 * ## WHY this ceiling exists, and why it is computed rather than typed
 *
 * A sensor delivers W x H pixels. Zooming by Z makes the camera read a region of W/Z x H/Z sensor
 * pixels and still hand back a photograph at the output size, so:
 *
 *  - while `W/Z >= outputWidth` and `H/Z >= outputHeight`, every output pixel is a sensor pixel and
 *    the image is oversampled: detail, noise and colour all hold;
 *  - past that point the pipeline is inventing pixels. On a phone whose JPEG pipeline is well
 *    tuned this hides; on a mid-range Android the crop goes soft, noisy and blocky quickly. The
 *    product owner reported exactly this against the iPhone and was right about the cause.
 *
 * Solving both inequalities for Z gives the ceiling this function returns:
 *
 * ```
 * maxSafeZoom = min(sensorWidth / outputWidth, sensorHeight / outputHeight)
 * ```
 *
 * The number is per-device and per-capture-size, so it can never be a constant: the same build
 * yields about 2.08x on a 4000x3000 mid-range sensor saving a 1080x1440 portrait crop, and 4.25x
 * on an 8160x6120 flagship saving the same crop. A typed `maxZoom = 2f` would either cripple the
 * flagship or lie on the mid-range phone, which is the bug this replaces.
 *
 * The two axes are compared independently and the SMALLER wins because a crop is a rectangle: a
 * zoom that still fits horizontally but overruns vertically is already upscaling on the short axis.
 * Sensor and output may be given in different orientations (a landscape sensor feeding a portrait
 * photo, the normal case); the per-axis minimum absorbs that, which is why this function does not
 * normalise either pair.
 *
 * ## Failure is 1.0, never a fraction and never a NaN
 *
 * A zero or negative dimension means the probe (or the caller's output size) is not a measurement.
 * A ratio cannot be derived from it, and two wrong answers are available: 0.0 or a negative ratio
 * (which would let a caller clamp the lens to nonsense) and `Infinity` (which would disable the
 * ceiling entirely and reinstate the over-zoom). Returning `1.0f` says "no headroom beyond the
 * native field of view", which is the only claim that is true of every sensor, and it is logged
 * because a probe reporting a zero edge is a device bug worth seeing in a logcat. A sensor
 * smaller than the output resolves to a ratio below 1.0 by the same arithmetic and is likewise
 * floored at `1.0f`: zooming out is not what this ceiling is for, and a `0.8` handed to a lens
 * that cannot go below 1.0 would be clamped away anyway.
 *
 * @param sensorWidth the sensor's JPEG width in pixels, i.e. `CameraCapabilities.sensorJpegWidth`.
 * @param sensorHeight the sensor's JPEG height in pixels.
 * @param outputWidth the width of the photograph the app will save.
 * @param outputHeight the height of that photograph.
 * @return the highest ratio that keeps the capture oversampled, at least `1.0f`; `1.0f` for any
 *   non-positive dimension.
 */
fun maxSafeZoom(
    sensorWidth: Int,
    sensorHeight: Int,
    outputWidth: Int,
    outputHeight: Int,
): Float {
    if (sensorWidth <= 0 || sensorHeight <= 0 || outputWidth <= 0 || outputHeight <= 0) {
        // Logged rather than thrown: a bad probe edge must not take the camera down, and the
        // caller is given the only answer that is safe for every sensor.
        SAFE_ZOOM_LOG.warning(
            "maxSafeZoom: non-positive dimension (sensor ${sensorWidth}x$sensorHeight, " +
                "output ${outputWidth}x$outputHeight); assuming no headroom, ceiling 1.0"
        )
        return NO_HEADROOM_ZOOM
    }
    // Double, not Float: a 50 MP sensor is 8e6 pixels across, and the division is then rounded
    // once, at the end, instead of twice.
    val horizontal = sensorWidth.toDouble() / outputWidth.toDouble()
    val vertical = sensorHeight.toDouble() / outputHeight.toDouble()
    val ceiling = minOf(horizontal, vertical)
    if (!ceiling.isFinite() || ceiling < 1.0) return NO_HEADROOM_ZOOM
    return ceiling.toFloat()
}

/**
 * Whether a zoom stop may be drawn for a capture size whose ceiling is [maxSafeZoom].
 *
 * WHY a stop has to be gated by the ceiling and not only by the lens range: the chip row is a
 * promise. A 1x / 2x / 5x row on a phone whose sensor runs out of real detail at 2.08x offers a
 * 5x chip that produces a visibly soft photograph, and the user has no way to know that the app
 * knew. Hiding the chip is the honest answer; the lens range alone cannot express it, because the
 * lens can physically reach 5x - it just cannot reach it with pixels.
 *
 * The stop AT the ceiling is offered: at exactly `maxSafeZoom` every output pixel is still a
 * sensor pixel, which is the last stop that is worth taking.
 *
 * @param stop a candidate stop's ratio.
 * @param maxSafeZoom the ceiling for the current capture size, from [maxSafeZoom]. A non-finite or
 *   non-positive ceiling means "no ceiling known" and allows every stop, so a caller that has not
 *   computed one degrades to the lens-range behaviour rather than to an empty row.
 * @return false for a non-finite or non-positive [stop], true when it does not exceed the ceiling.
 */
fun isZoomStopSafe(stop: Float, maxSafeZoom: Float): Boolean {
    if (!stop.isFinite() || stop <= 0f) return false
    if (!maxSafeZoom.isFinite() || maxSafeZoom <= 0f) return true
    return stop <= maxSafeZoom
}

/**
 * The ceiling reported when no zoom headroom can be established: the native field of view.
 *
 * Not a tunable. It is the multiplicative identity of zoom, so it is the only ratio that is
 * simultaneously "do not zoom" and "at least the sensor can do this".
 */
private const val NO_HEADROOM_ZOOM: Float = 1.0f

/** Tag for the one warning this file can raise; kept as a constant so logcat filtering works. */
private val SAFE_ZOOM_LOG: Logger = Logger.getLogger("app.sightline.camera.capabilities.SafeZoom")

/**
 * The one supported translation between the sensor ratios a lens can produce
 * ([CaptureAspectRatio], landscape) and the portrait shot shapes the product offers ([ShotAspect]).
 *
 * Why this exists: the two enums cannot express each other. A 4:3 sensor gives both a 3:4 and a 4:5
 * crop, a 16:9 sensor gives a 9:16 crop, and 1:1 gives 1:1 - so the forward direction is
 * one-to-many and the reverse direction is many-to-one. Without this mapping a ratio picker gated
 * on [CameraCapabilities.aspectRatios] could never offer 4:5 or 9:16, two of the four shapes the
 * product defines.
 *
 * Round-tripping is stable in the sense the geometry needs: for every shot aspect `a`,
 * `captureRatioFor(a)` is a sensor ratio whose crop contains `a`'s crop (same long edge, so
 * `CropGeometry.centerCrop` cuts exactly the requested shape out of it).
 */
object AspectMapping {

    /** Portrait shot shapes obtainable from a sensor [ratio], in display order. */
    fun shotAspectsFor(ratio: CaptureAspectRatio): List<ShotAspect> = when (ratio) {
        CaptureAspectRatio.RATIO_4_3 -> listOf(ShotAspect.RATIO_3_4, ShotAspect.RATIO_4_5)
        CaptureAspectRatio.RATIO_16_9 -> listOf(ShotAspect.RATIO_9_16)
        CaptureAspectRatio.RATIO_1_1 -> listOf(ShotAspect.RATIO_1_1)
    }

    /** The sensor ratio a shot [aspect] is cropped out of. Total, and the inverse of [shotAspectsFor]. */
    fun captureRatioFor(aspect: ShotAspect): CaptureAspectRatio = when (aspect) {
        ShotAspect.RATIO_3_4 -> CaptureAspectRatio.RATIO_4_3
        ShotAspect.RATIO_4_5 -> CaptureAspectRatio.RATIO_4_3
        ShotAspect.RATIO_1_1 -> CaptureAspectRatio.RATIO_1_1
        ShotAspect.RATIO_9_16 -> CaptureAspectRatio.RATIO_16_9
    }
}
