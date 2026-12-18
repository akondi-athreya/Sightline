package app.sightline.camera.capabilities

import app.sightline.camera.probe.LensCapabilities

/**
 * Aspect ratios the UI is allowed to offer for one lens.
 *
 * Declared here, instead of reusing androidx.camera.core.AspectRatio, so that the gating logic in
 * this file stays free of Android types and can be exercised by plain JVM unit tests. A binding
 * layer can map these values onto CameraX constants without this file knowing about them.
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
 * Two deliberate distinctions:
 *  - The ranges ([isoRange], [shutterRangeNs]) are *reported facts* and stay populated even when
 *    the matching control is disabled, so diagnostics can show what the hardware claims. The
 *    `can...` flags are the *permissions* the UI must gate on.
 *  - Manual sensor control is only trusted when the probe says the hardware is honest *and* the
 *    hardware level actually supports it. Either signal alone is not enough: a LEGACY device can
 *    claim the feature, and a FULL device can be reported dishonestly by a bad vendor HAL.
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
) {

    /** True for the LEGACY hardware level, which ignores manual capture requests. */
    val isLegacyHardware: Boolean
        get() = hardwareLevel.normalisedLevel().contains(LEGACY_LEVEL_MARKER)

    /**
     * True when the hardware level itself is allowed to expose per-frame manual control.
     *
     * The camera2 spec only guarantees manual sensor and manual post-processing control at FULL and
     * LEVEL_3; LEGACY ignores the settings and LIMITED implements them inconsistently. The marker
     * matching is deliberately tolerant of the different ways a level can be spelled in the probe
     * report ("FULL", "INFO_SUPPORTED_HARDWARE_LEVEL_FULL", "LEVEL_3", "LEVEL3").
     */
    private val hardwareSupportsManualControl: Boolean
        get() {
            val level = hardwareLevel.normalisedLevel()
            return level.contains(FULL_LEVEL_MARKER) ||
                level.contains(LEVEL_3_LEVEL_MARKER) ||
                level.contains(LEVEL_3_COMPACT_MARKER)
        }

    /**
     * The single gate every manual control must pass.
     *
     * All three conditions are required: the device claims the capability, the probe judged the
     * claim honest, and the hardware level is one where the claim can be true.
     */
    val canUseManualControls: Boolean
        get() = supportsManualSensor && manualControlsHonest && hardwareSupportsManualControl

    /** RAW/DNG capture. Gated on the probe's answer, minus hardware that cannot emit RAW at all. */
    val canShootRaw: Boolean
        get() = supportsRawCapture && !isLegacyHardware

    /** ISO slider. Requires an honest manual-sensor device and a usable reported range. */
    val canSetIso: Boolean
        get() = canUseManualControls && isoRange?.isEmpty() == false

    /** Shutter-speed control, in nanoseconds. Same gate as ISO, with its own range. */
    val canSetShutter: Boolean
        get() = canUseManualControls && shutterRangeNs?.isEmpty() == false

    /** Manual focus distance. Same gate as ISO; the probe carries no focus-travel information. */
    val canSetManualFocus: Boolean
        get() = canUseManualControls

    /**
     * Exposure compensation.
     *
     * Always true on purpose: exposure compensation rides on the auto-exposure loop and is
     * available on every hardware level, and the probe contract carries no EV field to gate on.
     * This flag therefore means "not gated here", and the session refines it from CameraX's
     * ExposureState at bind time. It exists so callers still have one uniform flag to read.
     */
    val canSetEv: Boolean
        get() = true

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
            if (longEdge * 9 / 16 >= MIN_SUPPORTED_EDGE_PX) {
                supported.add(CaptureAspectRatio.RATIO_16_9)
            }
            // 1:1 is a centre crop whose side is the sensor's short edge.
            if (shortEdge >= MIN_SUPPORTED_EDGE_PX) {
                supported.add(CaptureAspectRatio.RATIO_1_1)
            }
            return supported
        }

    companion object {
        /** Smallest crop edge we are willing to call a supported mode. */
        const val MIN_SUPPORTED_EDGE_PX: Int = 480

        private const val MIN_SENSOR_RATIO_FOR_4_3: Float = 1.30f
        private const val LEGACY_LEVEL_MARKER: String = "LEGACY"
        private const val FULL_LEVEL_MARKER: String = "FULL"
        private const val LEVEL_3_LEVEL_MARKER: String = "LEVEL_3"
        private const val LEVEL_3_COMPACT_MARKER: String = "LEVEL3"

        /**
         * Maps a probe record onto the flags the UI reads.
         *
         * Range sanitising happens here rather than in the UI: a device that reports a reversed or
         * one-sided range (a real vendor bug) becomes a null range, which the computed flags already
         * treat as "control unavailable". That is why no caller needs to null-check before use and
         * why a malformed report disables a slider instead of crashing the screen.
         */
        fun from(lens: LensCapabilities): CameraCapabilities {
            val isoMin = lens.isoMin
            val isoMax = lens.isoMax
            val isoRange = if (isoMin != null && isoMax != null && isoMin <= isoMax) {
                isoMin..isoMax
            } else {
                null
            }

            val exposureMin = lens.exposureMinNs
            val exposureMax = lens.exposureMaxNs
            val shutterRangeNs = if (exposureMin != null && exposureMax != null && exposureMin <= exposureMax) {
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
 * Upper-cases a hardware-level string so marker matching does not depend on vendor casing.
 * Locale-invariant on purpose: Turkish dotless-i must not change how "LIMITED" compares.
 */
private fun String.normalisedLevel(): String = uppercase()
