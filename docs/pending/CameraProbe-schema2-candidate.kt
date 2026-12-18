package app.sightline.camera.probe

import android.content.Context
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.graphics.ImageFormat
import android.os.Build
import android.util.Size
import java.util.Locale
import kotlin.math.abs

/*
 * Sightline camera capability probe (task P0.8).
 *
 * The probe exists to answer one question honestly: what can this device's camera
 * actually do? It is diagnostic code that runs at launch, so it must never be the
 * reason the app dies, and it must never claim a capability it cannot evidence.
 *
 * Two rules follow from that, and most of the shape of this file:
 *
 *  1. Every platform call is wrapped. On flaky hardware any of them can throw, and an
 *     exception escaping into composition takes the app down on launch. A probe that
 *     cannot read a camera reports why instead of crashing.
 *
 *  2. Every gate fails CLOSED. A capability that cannot be positively confirmed is
 *     reported as absent. The earlier string-based check ("hardwareLevel != LEGACY")
 *     failed open: any unmapped value, including a value this code had never seen,
 *     passed as honest.
 *
 * The mapping logic is deliberately pure (no android.* references, no Context) so it
 * can be compiled and unit-tested on a plain JVM. The block between the PURE LOGIC
 * sentinels below is extracted verbatim by the test harness and compiled against
 * CameraProbeTest.kt; everything outside it needs a device.
 */

// >>> BEGIN PURE LOGIC BLOCK >>>

/**
 * Camera hardware level, as reported by [android.hardware.camera2.CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL].
 *
 * This is an enum rather than the raw string the probe used to carry for one reason:
 * a string gate cannot fail closed. Comparing `hardwareLevel != "LEGACY"` accepts every
 * value that is not literally "LEGACY" -- including values the code has never seen,
 * which is exactly the case where the probe should refuse to claim support. An enum
 * has a finite, closed set of cases, and [UNKNOWN] gives unmapped values somewhere
 * honest to land.
 */
enum class HardwareLevel {
    /** Legacy HAL: manual keys are accepted by the API but silently ignored by the HAL. */
    LEGACY,

    /** Limited: manual sensor support is usable when the MANUAL_SENSOR capability is also present. */
    LIMITED,

    /** Full: manual sensor support is usable when the MANUAL_SENSOR capability is also present. */
    FULL,

    /** Level 3: manual sensor support is usable when the MANUAL_SENSOR capability is also present. */
    LEVEL_3,

    /** External camera (e.g. USB webcam): no manual control surface. */
    EXTERNAL,

    /** Value not in the closed set above. Treated as "cannot determine", never as support. */
    UNKNOWN,
}

/*
 * Mirrors of the CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_* integer constants.
 * They are duplicated here (rather than referenced) so this block stays free of
 * android.* and can be compiled on a plain JVM. The values are fixed by the camera2
 * API and have not changed since API 21; CameraProbe.readLens passes the raw int
 * straight through, so there is exactly one place that translates them.
 */
internal const val RAW_HARDWARE_LEVEL_LIMITED: Int = 0
internal const val RAW_HARDWARE_LEVEL_LEGACY: Int = 1
internal const val RAW_HARDWARE_LEVEL_FULL: Int = 2
internal const val RAW_HARDWARE_LEVEL_LEVEL_3: Int = 3
internal const val RAW_HARDWARE_LEVEL_EXTERNAL: Int = 4

/** Sentinel for "the platform did not report a hardware level at all". Maps to [HardwareLevel.UNKNOWN]. */
internal const val RAW_HARDWARE_LEVEL_ABSENT: Int = -1

/**
 * Maps the raw INFO_SUPPORTED_HARDWARE_LEVEL integer to [HardwareLevel].
 *
 * Anything outside the closed set -- an absent value, a negative, or a level added in a
 * future API -- becomes [HardwareLevel.UNKNOWN]. That is the whole point of the fix:
 * an unrecognised level must not be able to pass a manual-controls gate.
 */
internal fun hardwareLevelFrom(rawValue: Int): HardwareLevel = when (rawValue) {
    RAW_HARDWARE_LEVEL_LEGACY -> HardwareLevel.LEGACY
    RAW_HARDWARE_LEVEL_LIMITED -> HardwareLevel.LIMITED
    RAW_HARDWARE_LEVEL_FULL -> HardwareLevel.FULL
    RAW_HARDWARE_LEVEL_LEVEL_3 -> HardwareLevel.LEVEL_3
    RAW_HARDWARE_LEVEL_EXTERNAL -> HardwareLevel.EXTERNAL
    else -> HardwareLevel.UNKNOWN
}

/**
 * The only hardware levels on which manual sensor keys are documented to reach the HAL.
 *
 * [HardwareLevel.EXTERNAL] is excluded because external cameras expose no manual control
 * surface, and [HardwareLevel.UNKNOWN] is excluded because we have no evidence either way.
 */
internal val MANUAL_CAPABLE_LEVELS: Set<HardwareLevel> = setOf(
    HardwareLevel.LIMITED,
    HardwareLevel.FULL,
    HardwareLevel.LEVEL_3,
)

/**
 * The manual-controls gate.
 *
 * Requires BOTH a hardware level known to honour manual keys AND the reported
 * MANUAL_SENSOR capability. Both conditions are positive evidence; a missing or
 * unrecognised value on either side yields `false`. This is the fail-closed rule.
 */
internal fun gateManual(level: HardwareLevel, supportsManualSensor: Boolean): Boolean =
    supportsManualSensor && level in MANUAL_CAPABLE_LEVELS

/**
 * Alias of [gateManual] kept because the name reads better at call sites.
 *
 * "Advertised" is the honest word: it says the device claims to support manual controls,
 * not that it honours them. Only a real capture session proves the latter.
 */
internal fun isManualAdvertised(level: HardwareLevel, supportsManualSensor: Boolean): Boolean =
    gateManual(level, supportsManualSensor)

/**
 * Human-readable reasons why a lens's manual controls are gated off, empty when they are not.
 *
 * These notes are the difference between a report a reviewer can act on and a bare
 * `false`. When the gate fails closed on a device the reviewer has in hand, they need to
 * know which condition failed -- the hardware level or the capability -- without
 * re-reading the probe source.
 */
internal fun manualGateNotes(level: HardwareLevel, supportsManualSensor: Boolean): List<String> {
    val notes = ArrayList<String>(2)
    if (!supportsManualSensor) {
        notes.add("MANUAL_SENSOR capability not reported: manual exposure and focus keys are unavailable")
    }
    when (level) {
        HardwareLevel.LEGACY -> notes.add("LEGACY hardware: manual keys are ignored by the HAL")
        HardwareLevel.EXTERNAL -> notes.add("EXTERNAL hardware: manual controls are not supported for external cameras")
        HardwareLevel.UNKNOWN -> notes.add("Unrecognised hardware level: manual control support cannot be determined")
        HardwareLevel.LIMITED,
        HardwareLevel.FULL,
        HardwareLevel.LEVEL_3,
        -> Unit
    }
    return notes
}

/** Native sensor shape. Used only to break area ties, never to override area. */
internal const val NATIVE_ASPECT_RATIO: Float = 4f / 3f

/**
 * A width/height pair, independent of `android.util.Size` so the size logic is testable.
 */
internal data class ProbeSize(val width: Int, val height: Int) {

    val area: Long get() = width.toLong() * height.toLong()

    val isValid: Boolean get() = width > 0 && height > 0

    val aspectRatio: Float get() = if (height > 0) width.toFloat() / height.toFloat() else 0f

    val megapixels: Float get() = area / 1_000_000f
}

/**
 * Picks the largest still-capture size across BOTH the ordinary and high-resolution lists.
 *
 * Why both: `getOutputSizes(JPEG)` returns the sensor's *binned* output sizes, which is
 * what a normal capture produces. The full-resolution sizes live in
 * `getHighResolutionOutputSizes(JPEG)` (API 23+) and only appear there. Reading one list
 * under-reports the sensor -- a vivo I2203 reported 3840x2160 (8.3 MP, and 16:9) on a
 * 50 MP-class sensor because the binned list was all the probe looked at.
 *
 * Area decides. Aspect ratio only breaks an exact-area tie, preferring the native 4:3
 * shape: a 16:9 crop of the same pixel count carries less sensor area and is not a better
 * answer to "what is the largest capture this camera can produce".
 */
internal fun bestJpegSize(sizes: List<ProbeSize>, highResSizes: List<ProbeSize>): ProbeSize? {
    val candidates = ArrayList<ProbeSize>(sizes.size + highResSizes.size)
    for (size in sizes) {
        if (size.isValid) candidates.add(size)
    }
    for (size in highResSizes) {
        if (size.isValid) candidates.add(size)
    }
    if (candidates.isEmpty()) return null
    return candidates.maxWithOrNull(
        compareBy<ProbeSize> { it.area }
            .thenByDescending { abs(it.aspectRatio - NATIVE_ASPECT_RATIO) },
    )
}

/** Largest valid size in a single list, or null when the list is empty or entirely invalid. */
internal fun largestSize(sizes: List<ProbeSize>): ProbeSize? {
    var best: ProbeSize? = null
    for (size in sizes) {
        if (!size.isValid) continue
        val current = best
        if (current == null || size.area > current.area) best = size
    }
    return best
}

/**
 * Resolves the maximum zoom ratio, preferring the API 30 source and falling back to the
 * pre-API-30 one.
 *
 * `CONTROL_ZOOM_RATIO_RANGE` only exists from API 30, so reading it alone left
 * `maxZoomRatio` null on every API 26-29 device. `SCALER_AVAILABLE_MAX_DIGITAL_ZOOM` has
 * been available since API 21 and carries the same information for those devices.
 *
 * Invalid values are rejected rather than passed through: a null, NaN, infinite, or
 * sub-1x maximum is not a zoom ratio, and reporting it would put a meaningless number in
 * the report.
 */
internal fun resolveMaxZoomRatio(zoomRatioRange: List<Float>?, maxDigitalZoom: Float?): Float? {
    if (zoomRatioRange != null && zoomRatioRange.size >= 2) {
        val upper = zoomRatioRange[1]
        if (upper.isFinite() && upper >= 1f) return upper
    }
    if (maxDigitalZoom != null && maxDigitalZoom.isFinite() && maxDigitalZoom >= 1f) {
        return maxDigitalZoom
    }
    return null
}

/** A resolved width/height in pixels, with the derived megapixel count the UI shows. */
data class SizeRecord(val width: Int, val height: Int, val megapixels: Float) {

    companion object {

        /** Builds a record from a [ProbeSize]; returns null for absent or zero sizes. */
        internal fun of(size: ProbeSize?): SizeRecord? {
            if (size == null || !size.isValid) return null
            return SizeRecord(size.width, size.height, size.megapixels)
        }
    }
}

// >>> END PURE LOGIC BLOCK >>>

/**
 * Schema version of [ProbeReport].
 *
 * Bumped to 2 for task P0.8. Version 2 only ADDS fields; every field name that schema 1
 * carried is still emitted with the same name and meaning, because real device data was
 * already collected under schema 1 and must stay readable. Consumers that switch on the
 * version must treat unknown-but-version-2 reports as additive.
 */
const val PROBE_SCHEMA_VERSION: Int = 2

/** Physical sensor dimensions in millimetres, the input to a 35 mm equivalent focal length. */
data class SensorPhysicalSize(val widthMm: Float, val heightMm: Float)

/**
 * Everything the probe could determine about one camera.
 *
 * Schema-1 field names come first and are unchanged. Schema-2 additions follow; each one
 * is nullable or empty-defaulted so a partially readable camera still produces a valid
 * report.
 */
data class LensCapabilities(
    // --- schema 1 (names and meaning unchanged) ---
    val id: String,
    val hardwareLevel: String,
    val supportsManualSensor: Boolean,
    val manualControlsAdvertised: Boolean,
    @Deprecated(
        message = "Renamed to manualControlsAdvertised; 'honest' overstated what the probe can prove. " +
            "Retained only so schema-1 JSON consumers keep working.",
        level = DeprecationLevel.WARNING,
    )
    val manualControlsHonest: Boolean,
    val maxZoomRatio: Float?,
    val jpegWidth: Int?,
    val jpegHeight: Int?,
    // --- schema 2 additions ---
    /** Logical camera id this entry is a physical sub-camera of, or null for a logical camera. */
    val parentId: String? = null,
    /** True when [parentId] is set, i.e. this entry describes a physical sub-camera. */
    val isPhysical: Boolean = false,
    /** SENSOR_INFO_PIXEL_ARRAY_SIZE: the sensor's own active pixel array, before any binning. */
    val pixelArray: SizeRecord? = null,
    /** Largest RAW_SENSOR output size, present only when the device reports RAW support. */
    val rawSize: SizeRecord? = null,
    /** Largest high-resolution JPEG size, when it exceeds the binned JPEG size. */
    val highResJpeg: SizeRecord? = null,
    /** Why any control is gated off. Empty when nothing was gated. */
    val notes: List<String> = emptyList(),
    // --- schema 2, collected now for P1 so no second device round is needed ---
    val sensorPhysicalSize: SensorPhysicalSize? = null,
    val minimumFocusDistance: Float? = null,
    val afAvailableModes: List<Int> = emptyList(),
    val aeAvailableModes: List<Int> = emptyList(),
    val maxFrameDurationNanos: Long? = null,
) {

    /**
     * Whether the maximum still-capture size came from the high-resolution list.
     *
     * A reviewer looking at a 50 MP sensor that reports 8.3 MP needs to know whether the
     * high-res path was consulted at all; this distinguishes "binned only" from
     * "high-res was read and it really is smaller".
     */
    val usedHighResolutionPath: Boolean
        get() = highResJpeg != null && jpegWidth != null && jpegHeight != null &&
            highResJpeg.let { it.width.toLong() * it.height.toLong() } >
            jpegWidth.toLong() * jpegHeight.toLong()
}

/**
 * The probe's output for one run.
 *
 * [error] is non-null exactly when the probe could not complete. It exists because the
 * alternative -- an empty [lenses] list -- is indistinguishable from "this device has no
 * cameras", and because a failed probe must report rather than throw.
 */
data class ProbeReport(
    val schemaVersion: Int = PROBE_SCHEMA_VERSION,
    val lenses: List<LensCapabilities> = emptyList(),
    val error: String? = null,
) {

    val failed: Boolean get() = error != null
}

/**
 * Reads the device's cameras into a [ProbeReport].
 *
 * Never throws: every platform call that can fail is wrapped, and a failure at the top
 * level short-circuits into a report whose [ProbeReport.error] explains what happened.
 * A diagnostic that crashes the app on launch is worse than no diagnostic at all.
 */
object CameraProbe {

    /**
     * Enumerates every camera the platform will admit to, including physical sub-cameras.
     *
     * `getCameraIdList()` throws [CameraAccessException] -- it is the one call here whose
     * failure took the whole app down on launch, because it was the only one not wrapped.
     * It is wrapped now, and its failure becomes [ProbeReport.error].
     */
    fun probe(context: Context): ProbeReport {
        val manager = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
            ?: return ProbeReport(error = "CameraManager is not available on this device")

        val cameraIds = try {
            manager.cameraIdList
        } catch (access: CameraAccessException) {
            // The documented failure mode: camera service unavailable, disconnected, or in error.
            return ProbeReport(
                error = "cameraIdList failed: CameraAccessException (reason=${access.reason}): " +
                    (access.message ?: "no message"),
            )
        } catch (denied: SecurityException) {
            return ProbeReport(
                error = "cameraIdList denied by the platform: " + (denied.message ?: "no message"),
            )
        } catch (unexpected: Exception) {
            // Deliberately broad. Vendor camera HALs throw undocumented runtime exceptions
            // here, and this call runs at launch: reporting is always better than crashing.
            return ProbeReport(
                error = "cameraIdList failed unexpectedly: ${unexpected.javaClass.simpleName}: " +
                    (unexpected.message ?: "no message"),
            )
        }

        if (cameraIds.isEmpty()) {
            return ProbeReport(error = "cameraIdList returned no cameras")
        }

        val lenses = ArrayList<LensCapabilities>(cameraIds.size)
        for (cameraId in cameraIds) {
            val characteristics = runCatching { manager.getCameraCharacteristics(cameraId) }.getOrNull()
            if (characteristics == null) continue

            lenses.add(readLens(cameraId, parentId = null, characteristics = characteristics))

            // getCameraIdList() reports LOGICAL cameras only, so a three-lens phone shows up
            // as a single entry and the probe under-reports the hardware. The physical
            // sub-cameras are reachable via physicalCameraIds (API 28+), so each one is
            // emitted as its own child entry rather than being silently dropped.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                for (physicalId in characteristics.physicalCameraIds) {
                    // A physical id can fail to resolve independently of its parent; skip
                    // that one rather than losing the whole logical camera.
                    val physical = runCatching { manager.getCameraCharacteristics(physicalId) }.getOrNull()
                    if (physical == null) continue
                    lenses.add(readLens(physicalId, parentId = cameraId, characteristics = physical))
                }
            }
        }

        if (lenses.isEmpty()) {
            return ProbeReport(error = "No camera characteristics could be read from ${cameraIds.size} reported id(s)")
        }
        return ProbeReport(lenses = lenses)
    }

    /**
     * Reads one camera's characteristics into [LensCapabilities].
     *
     * Every characteristic read is individually nullable: a HAL that omits a key should
     * cost that key only, not the whole camera. Nothing here throws -- the caller has
     * already resolved the characteristics object.
     */
    private fun readLens(
        cameraId: String,
        parentId: String?,
        characteristics: CameraCharacteristics,
    ): LensCapabilities {
        val rawLevel = characteristics.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)
            ?: RAW_HARDWARE_LEVEL_ABSENT
        val level = hardwareLevelFrom(rawLevel)

        val capabilities = characteristics.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
            ?: IntArray(0)
        val supportsManualSensor =
            capabilities.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR)

        val advertised = isManualAdvertised(level, supportsManualSensor)
        val notes = ArrayList<String>(manualGateNotes(level, supportsManualSensor))
        if (parentId != null && level == HardwareLevel.UNKNOWN) {
            // Physical sub-cameras commonly omit INFO_SUPPORTED_HARDWARE_LEVEL entirely.
            // The gate correctly fails closed here; the note says why so it is not read as
            // "this sub-camera has no manual support" when the truth is "nobody said".
            notes.add("Physical sub-camera: hardware level is not reported by the platform; manual support unverified")
        }

        val configurationMap = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val jpegSizes: List<ProbeSize> = configurationMap?.getOutputSizes(ImageFormat.JPEG).toProbeSizes()
        // API 23+. These are the full-resolution sizes that getOutputSizes() omits.
        val highResSizes: List<ProbeSize> = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            configurationMap?.getHighResolutionOutputSizes(ImageFormat.JPEG).toProbeSizes()
        } else {
            emptyList()
        }

        val bestJpeg = bestJpegSize(jpegSizes, highResSizes)
        val bestHighRes = largestSize(highResSizes)

        val supportsRaw = capabilities.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_RAW)
        val rawSize = if (supportsRaw) {
            largestSize(configurationMap?.getOutputSizes(ImageFormat.RAW_SENSOR).toProbeSizes())
        } else {
            null
        }

        val pixelArray = characteristics.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)?.toProbeSize()
        val physicalSize = characteristics.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)

        return LensCapabilities(
            id = cameraId,
            hardwareLevel = level.name,
            supportsManualSensor = supportsManualSensor,
            manualControlsAdvertised = advertised,
            manualControlsHonest = advertised,
            maxZoomRatio = readMaxZoomRatio(characteristics),
            jpegWidth = bestJpeg?.width,
            jpegHeight = bestJpeg?.height,
            parentId = parentId,
            isPhysical = parentId != null,
            pixelArray = SizeRecord.of(pixelArray),
            rawSize = SizeRecord.of(rawSize),
            highResJpeg = SizeRecord.of(bestHighRes),
            notes = notes,
            sensorPhysicalSize = physicalSize?.let {
                SensorPhysicalSize(widthMm = it.width, heightMm = it.height)
            },
            minimumFocusDistance = characteristics.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE),
            afAvailableModes = characteristics.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)?.toList()
                .orEmpty(),
            aeAvailableModes = characteristics.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_MODES)?.toList()
                .orEmpty(),
            maxFrameDurationNanos = characteristics.get(CameraCharacteristics.SENSOR_INFO_MAX_FRAME_DURATION),
        )
    }

    /**
     * Maximum zoom ratio, API 30 source first, then the pre-API-30 fallback.
     *
     * Reading only CONTROL_ZOOM_RATIO_RANGE left maxZoomRatio null on API 26-29, which is
     * most of the fleet. The fallback is delegated to the pure [resolveMaxZoomRatio] so the
     * precedence is unit-tested rather than trusted.
     */
    private fun readMaxZoomRatio(characteristics: CameraCharacteristics): Float? {
        val zoomRatioRange = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            characteristics.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
                ?.let { listOf(it.lower, it.upper) }
        } else {
            null
        }
        val maxDigitalZoom = characteristics.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM)
        return resolveMaxZoomRatio(zoomRatioRange, maxDigitalZoom)
    }
}

/** Converts one platform size, or null when absent. */
private fun Size?.toProbeSize(): ProbeSize? = this?.let { ProbeSize(it.width, it.height) }

/** Converts a platform size list, tolerating null. */
private fun Array<out Size>?.toProbeSizes(): List<ProbeSize> =
    this?.map { ProbeSize(it.width, it.height) }.orEmpty()

/**
 * Serialises a report to the schema-2 JSON document.
 *
 * Hand-written rather than reflection-based so the field names and their order are
 * visible in one place: schema 1 consumers depend on those exact names, and an
 * accidental rename in a serializer is invisible in review.
 */
fun ProbeReport.toJson(): String {
    val json = StringBuilder(2048)
    json.append('{')
    json.append("\"schemaVersion\":").append(schemaVersion)
    json.append(",\"error\":").append(jsonString(error))
    json.append(",\"lenses\":[")
    lenses.forEachIndexed { index, lens ->
        if (index > 0) json.append(',')
        appendLens(json, lens)
    }
    json.append("]}")
    return json.toString()
}

private fun appendLens(json: StringBuilder, lens: LensCapabilities) {
    json.append('{')
    json.append("\"id\":").append(jsonString(lens.id))
    json.append(",\"hardwareLevel\":").append(jsonString(lens.hardwareLevel))
    json.append(",\"supportsManualSensor\":").append(lens.supportsManualSensor)
    json.append(",\"manualControlsAdvertised\":").append(lens.manualControlsAdvertised)
    // Kept for schema-1 consumers: same name, same meaning, same value.
    @Suppress("DEPRECATION")
    json.append(",\"manualControlsHonest\":").append(lens.manualControlsHonest)
    json.append(",\"maxZoomRatio\":").append(jsonNumber(lens.maxZoomRatio))
    json.append(",\"jpegWidth\":").append(jsonNumber(lens.jpegWidth))
    json.append(",\"jpegHeight\":").append(jsonNumber(lens.jpegHeight))
    json.append(",\"parentId\":").append(jsonString(lens.parentId))
    json.append(",\"isPhysical\":").append(lens.isPhysical)
    json.append(",\"pixelArray\":").append(sizeRecordJson(lens.pixelArray))
    json.append(",\"rawSize\":").append(sizeRecordJson(lens.rawSize))
    json.append(",\"highResJpeg\":").append(sizeRecordJson(lens.highResJpeg))
    json.append(",\"notes\":[")
    lens.notes.forEachIndexed { index, note ->
        if (index > 0) json.append(',')
        json.append(jsonString(note))
    }
    json.append(']')
    json.append(",\"sensorPhysicalSize\":").append(physicalSizeJson(lens.sensorPhysicalSize))
    json.append(",\"minimumFocusDistance\":").append(jsonNumber(lens.minimumFocusDistance))
    json.append(",\"afAvailableModes\":").append(intArrayJson(lens.afAvailableModes))
    json.append(",\"aeAvailableModes\":").append(intArrayJson(lens.aeAvailableModes))
    json.append(",\"maxFrameDurationNanos\":").append(jsonNumber(lens.maxFrameDurationNanos))
    json.append('}')
}

private fun sizeRecordJson(record: SizeRecord?): String {
    if (record == null) return "null"
    return "{\"width\":${record.width},\"height\":${record.height},\"megapixels\":${jsonNumber(record.megapixels)}}"
}

private fun physicalSizeJson(size: SensorPhysicalSize?): String {
    if (size == null) return "null"
    return "{\"widthMm\":${jsonNumber(size.widthMm)},\"heightMm\":${jsonNumber(size.heightMm)}}"
}

private fun intArrayJson(values: List<Int>): String =
    values.joinToString(separator = ",", prefix = "[", postfix = "]")

private fun jsonNumber(value: Number?): String {
    if (value == null) return "null"
    return when (value) {
        is Float -> if (value.isFinite()) String.format(Locale.ROOT, "%.4f", value) else "null"
        is Double -> if (value.isFinite()) String.format(Locale.ROOT, "%.4f", value) else "null"
        else -> value.toString()
    }
}

/** Minimal JSON string encoder: quotes, backslashes and control characters. */
private fun jsonString(value: String?): String {
    if (value == null) return "null"
    val out = StringBuilder(value.length + 2)
    out.append('"')
    for (character in value) {
        when {
            character == '"' -> out.append("\\\"")
            character == '\\' -> out.append("\\\\")
            character == '\n' -> out.append("\\n")
            character == '\r' -> out.append("\\r")
            character == '\t' -> out.append("\\t")
            character.code < 0x20 -> out.append(String.format(Locale.ROOT, "\\u%04x", character.code))
            else -> out.append(character)
        }
    }
    out.append('"')
    return out.toString()
}
