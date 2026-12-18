package app.sightline.camera.capabilities

import app.sightline.camera.aspect.ShotAspect
import app.sightline.camera.probe.LensCapabilities
import java.util.Locale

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
