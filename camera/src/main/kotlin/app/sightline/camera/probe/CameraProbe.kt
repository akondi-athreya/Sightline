package app.sightline.camera.probe

import android.content.Context
import android.graphics.ImageFormat
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.os.Build
import android.util.Size
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.util.Locale
import kotlin.math.abs

/*
 * Sightline camera capability probe (task P0.8) -- MERGED model.
 *
 * This file is the union of two versions that were written without sight of each other:
 *
 *  - schema 1 (the version in the repo, and the one the rest of the app reads) had the right
 *    data model: a required `device` block so a pasted report identifies the phone it came
 *    from, and per-lens fields named for what they are (`cameraId`, `supportsRaw`,
 *    `maxJpegWidth`, `isoMin`, ...).
 *
 *  - schema 2 (the candidate) had three real defect fixes but silently renamed and dropped
 *    fields, which would have broken every consumer at compile time and made the two
 *    already-collected device reports in docs/devices/ unreadable.
 *
 * The merge rule is one sentence long: KEEP the candidate's fixes, RESTORE the committed
 * model, and never make a consumer choose between them. Concretely:
 *
 *  1. Every schema-1 field is present again, with its schema-1 name and type.
 *  2. Where schema 2 improved a type (the JPEG size became nullable, because "the platform
 *     did not report a JPEG size" is different from "the JPEG size is 0x0"), the improved
 *     field is canonical and the schema-1 name is a computed alias. An alias cannot drift
 *     out of sync with the value it aliases, which is why it is a `get()` and not a copy.
 *  3. Schema-2 additive fields are all kept, so nothing the candidate gained is lost.
 *  4. The serialiser emits `schema: 2` AND every schema-1 key name, so a schema-1 reader
 *     still works on a schema-2 document.
 *  5. [parseProbeReport] reads both schemas, so the vivo I2203 and realme RMX3461 reports
 *     stay loadable.
 *
 * One value semantics does change, deliberately, and it is called out where it happens:
 * `manualControlsHonest` now fails CLOSED (fix 2). A LEGACY or unrecognised hardware level
 * used to pass that check; it no longer does.
 *
 * The mapping logic is deliberately pure -- no android.* and no org.json inside the
 * PURE LOGIC block -- so it compiles and unit-tests on a plain JVM. The block between the
 * PURE LOGIC sentinels is extracted verbatim by the verification harness and compiled
 * against a reproduction of the three consumers' property accesses.
 */

// >>> BEGIN PURE LOGIC BLOCK >>>

/**
 * Camera hardware level, as reported by
 * [android.hardware.camera2.CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL].
 *
 * This is an enum rather than the raw string the probe used to carry for one reason: a
 * string gate cannot fail closed. Comparing `hardwareLevel != "LEGACY"` accepts every value
 * that is not literally "LEGACY" -- including values this code has never seen, which is
 * exactly the case where the probe must refuse to claim support. An enum has a finite,
 * closed set of cases, and [UNKNOWN] gives unmapped values somewhere honest to land.
 */
enum class HardwareLevel {
    /** Legacy HAL: manual keys are accepted by the API but silently ignored by the HAL. */
    LEGACY,

    /** Limited: manual sensor support is usable when the MANUAL_SENSOR capability is present. */
    LIMITED,

    /** Full: manual sensor support is usable when the MANUAL_SENSOR capability is present. */
    FULL,

    /** Level 3: manual sensor support is usable when the MANUAL_SENSOR capability is present. */
    LEVEL_3,

    /** External camera (e.g. a USB webcam): no manual control surface. */
    EXTERNAL,

    /** Value not in the closed set above. Treated as "cannot determine", never as support. */
    UNKNOWN,
}

/*
 * Mirrors of the CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_* integer constants.
 * They are duplicated here, rather than referenced, so this block stays free of android.*
 * and can be compiled on a plain JVM. The values are fixed by the camera2 API and have not
 * changed since API 21; CameraProbe.readLens passes the raw int straight through, so there
 * is exactly one place that translates them.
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
 * future API -- becomes [HardwareLevel.UNKNOWN]. That is the whole point of the fix: an
 * unrecognised level must not be able to pass a manual-controls gate.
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
 * surface, and [HardwareLevel.UNKNOWN] is excluded because there is no evidence either way.
 */
internal val MANUAL_CAPABLE_LEVELS: Set<HardwareLevel> = setOf(
    HardwareLevel.LIMITED,
    HardwareLevel.FULL,
    HardwareLevel.LEVEL_3,
)

/**
 * The manual-controls gate.
 *
 * Requires BOTH a hardware level known to honour manual keys AND the reported MANUAL_SENSOR
 * capability. Both conditions are positive evidence; a missing or unrecognised value on
 * either side yields `false`. This is the fail-closed rule.
 */
internal fun gateManual(level: HardwareLevel, supportsManualSensor: Boolean): Boolean =
    supportsManualSensor && level in MANUAL_CAPABLE_LEVELS

/**
 * Alias of [gateManual] kept because the name reads better at call sites.
 *
 * "Advertised" is the honest word: it says the device claims to support manual controls, not
 * that it honours them. Only a real capture session proves the latter.
 */
internal fun isManualAdvertised(level: HardwareLevel, supportsManualSensor: Boolean): Boolean =
    gateManual(level, supportsManualSensor)

/**
 * Human-readable reasons why a lens's manual controls are gated off, empty when they are not.
 *
 * These notes are the difference between a report a reviewer can act on and a bare `false`.
 * When the gate fails closed on a device the reviewer has in hand, they need to know which
 * condition failed -- the hardware level or the capability -- without re-reading this source.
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
 * Why both: `getOutputSizes(JPEG)` returns the sensor's *binned* output sizes, which is what
 * a normal capture produces. The full-resolution sizes live in
 * `getHighResolutionOutputSizes(JPEG)` (API 23+) and only appear there. Reading one list
 * under-reports the sensor -- a vivo I2203 reported 3840x2160 (8.3 MP, and 16:9) on a
 * 50 MP-class sensor because the binned list was all the probe looked at.
 *
 * Area decides. Aspect ratio only breaks an exact-area tie, preferring the native 4:3 shape:
 * a 16:9 crop of the same pixel count carries less sensor area and is not a better answer to
 * "what is the largest capture this camera can produce".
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
 * `maxZoomRatio` null on every API 26-29 device. `SCALER_AVAILABLE_MAX_DIGITAL_ZOOM` has been
 * available since API 21 and carries the same information for those devices.
 *
 * Invalid values are rejected rather than passed through: a null, NaN, infinite, or sub-1x
 * maximum is not a zoom ratio, and reporting it would put a meaningless number in the report.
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

/** Physical sensor dimensions in millimetres, the input to a 35 mm equivalent focal length. */
data class SensorPhysicalSize(val widthMm: Float, val heightMm: Float)

/**
 * Schema version of [ProbeReport].
 *
 * Version 2 only ADDS fields. Every field name schema 1 carried is still emitted with the
 * same name, because real device data was already collected under schema 1 (see
 * docs/devices/) and must stay readable. A consumer that switches on the version must treat
 * an unknown-but-higher version as additive, not as a break.
 */
const val PROBE_SCHEMA_VERSION: Int = 2

/** The version the two reports in docs/devices/ were written under. */
const val PROBE_SCHEMA_VERSION_1: Int = 1

/*
 * The schema-1 wire contract, as data.
 *
 * These lists exist so the serialiser can be checked against the contract instead of the
 * contract living only in a reviewer's memory: a test asserts that the probe's own output
 * contains every name here, and that the two collected device reports contain no key this
 * list does not explain (apart from the operator-authored provenance fields).
 */
val SCHEMA_1_REPORT_KEYS: List<String> = listOf("schema", "device", "lenses")

val SCHEMA_1_DEVICE_KEYS: List<String> = listOf(
    "manufacturer",
    "model",
    "device",
    "sdkInt",
    "release",
)

val SCHEMA_1_LENS_KEYS: List<String> = listOf(
    "cameraId",
    "lensFacing",
    "hardwareLevel",
    "supportsRaw",
    "supportsManualSensor",
    "supportsManualPostProcessing",
    "manualControlsHonest",
    "isoRange",
    "exposureRangeNs",
    "maxZoomRatio",
    "focalLengthsMm",
    "sensorOrientation",
    "flashAvailable",
    "maxJpeg",
)

/**
 * Provenance fields the collector types by hand when a report is filed, never by the probe.
 *
 * They are named here so the compatibility test can exclude them explicitly rather than
 * silently: a probe cannot know who sideloaded the APK or on what date, and inventing a value
 * would be worse than omitting the key.
 */
val OPERATOR_AUTHORED_REPORT_KEYS: List<String> = listOf("collectedAt", "collectedBy")

/**
 * Identity of the phone that produced a report.
 *
 * This block is the reason a pasted report is worth anything: a capability figure without the
 * model, the build fingerprint and the API level beside it cannot be reproduced or trusted.
 * It is a required field of [ProbeReport] for exactly that reason -- schema 2 had dropped it,
 * which turned every report into an anonymous list of numbers.
 */
data class DeviceInfo(
    val manufacturer: String,
    val model: String,
    val device: String,
    val sdkInt: Int,
    val release: String,
)

/**
 * Everything the probe could determine about one camera.
 *
 * Schema-1 field names come first and are unchanged, so `CameraCapabilities.from`,
 * `CameraSession.selectLens` and the rest of the app keep compiling against this type
 * untouched. Schema-2 additions follow; each one is nullable or empty-defaulted so a
 * partially readable camera still produces a valid report rather than failing the run.
 */
data class LensCapabilities(
    // --- schema 1: identity, geometry and gating (names and meaning unchanged) ---
    val cameraId: String,
    val lensFacing: String,
    val hardwareLevel: String,
    val supportsRaw: Boolean,
    val supportsManualSensor: Boolean,
    val supportsManualPostProcessing: Boolean,
    val isoMin: Int?,
    val isoMax: Int?,
    val exposureMinNs: Long?,
    val exposureMaxNs: Long?,
    val maxZoomRatio: Float?,
    val focalLengthsMm: List<Float>?,
    val sensorOrientation: Int,
    val flashAvailable: Boolean,
    /**
     * Largest still-capture width in pixels, or null when the platform reported no JPEG size.
     *
     * Schema 2 made this nullable on purpose. Schema 1's non-null `Int` conflated "no size was
     * reported" with "the size is zero", and a zero width silently became a 0x0 mode in the
     * aspect-ratio maths. Null says "unknown"; [maxJpegWidth] maps that back to 0 for the
     * schema-1 consumers, which is the value they already handle.
     */
    val jpegWidth: Int? = null,
    val jpegHeight: Int? = null,
    // --- schema 2 additions ---
    /** Logical camera id this entry is a physical sub-camera of, or null for a logical camera. */
    val parentId: String? = null,
    /** True when [parentId] is set, i.e. this entry describes a physical sub-camera. */
    val isPhysical: Boolean = false,
    /** SENSOR_INFO_PIXEL_ARRAY_SIZE: the sensor's own active pixel array, before any binning. */
    val pixelArray: SizeRecord? = null,
    /** Largest RAW_SENSOR output size, present only when the device reports RAW support. */
    val rawSize: SizeRecord? = null,
    /** Largest high-resolution JPEG size, when the device reports one. */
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
     * The candidate's name for [cameraId].
     *
     * Kept as a computed alias, not a stored field, so the two names cannot disagree: there is
     * one value and two ways to read it. Nothing in the app reads this name yet; it exists
     * because schema-2 code (and the schema-2 JSON) spells it `id`.
     */
    val id: String get() = cameraId

    /**
     * Schema-1 name for [jpegWidth], mapping "not reported" onto schema 1's zero.
     *
     * Deliberately NOT deprecated: it is the name `CameraCapabilities.from` reads, and a
     * deprecation warning in a file this merge may not modify is noise, not guidance. The
     * schema-1 names are the wire contract, not a legacy spelling.
     */
    val maxJpegWidth: Int get() = jpegWidth ?: 0

    /** Schema-1 name for [jpegHeight], mapping "not reported" onto schema 1's zero. */
    val maxJpegHeight: Int get() = jpegHeight ?: 0

    /**
     * Whether manual controls are advertised, under the schema-1 name.
     *
     * Deprecated because "honest" claimed more than a metadata read can prove, but retained
     * because schema-1 JSON consumers and `CameraCapabilities.from` read it.
     *
     * VALUE SEMANTICS CHANGED WITH FIX 2, and this is the one deliberate behaviour change in
     * the merge: schema 1 computed `supportsManualSensor && hardwareLevel != "LEGACY"`, which
     * failed OPEN for EXTERNAL, UNKNOWN and any level this code has never seen. It now
     * delegates to the closed enum gate, so those cases report `false`.
     */
    @Deprecated(
        message = "Renamed to manualControlsAdvertised; 'honest' overstated what a metadata read can prove. " +
            "Retained so schema-1 consumers and schema-1 JSON keep working. Now fails closed.",
        level = DeprecationLevel.WARNING,
    )
    val manualControlsHonest: Boolean get() = manualControlsAdvertised

    /**
     * The fail-closed manual gate, stored rather than recomputed.
     *
     * It is a field because the enum-to-string boundary happens in the probe: a consumer that
     * only has the string cannot re-derive this without re-parsing it, and a second
     * implementation of the gate is a second chance to fail open.
     */
    val manualControlsAdvertised: Boolean
        get() = gateManual(hardwareLevelFromLevelName(hardwareLevel), supportsManualSensor)

    /** ISO range as a range, or null when either bound is missing or the range is reversed. */
    val isoRange: IntRange?
        get() {
            val min = isoMin
            val max = isoMax
            if (min == null || max == null || min > max) return null
            return min..max
        }

    /** Shutter range in nanoseconds, or null when either bound is missing or the range is reversed. */
    val exposureRangeNs: LongRange?
        get() {
            val min = exposureMinNs
            val max = exposureMaxNs
            if (min == null || max == null || min > max) return null
            return min..max
        }

    /**
     * Whether the maximum still-capture size came from the high-resolution list.
     *
     * A reviewer looking at a 50 MP sensor that reports 8.3 MP needs to know whether the
     * high-res path was consulted at all; this distinguishes "binned only" from "high-res was
     * read and it really is smaller".
     */
    val usedHighResolutionPath: Boolean
        get() {
            val highRes = highResJpeg ?: return false
            val width = jpegWidth ?: return false
            val height = jpegHeight ?: return false
            return highRes.width.toLong() * highRes.height.toLong() > width.toLong() * height.toLong()
        }

    /**
     * One line for the diagnostics list, under the schema-1 name and shape.
     *
     * Uses [maxJpegWidth] rather than [jpegWidth] so an unknown size still renders as "n/a"
     * instead of "nullxnull".
     */
    fun summaryLine(): String = buildString {
        append(lensFacing.uppercase())
        append("  -  ")
        append(hardwareLevel)
        append("  -  ")
        append(if (maxJpegWidth > 0) "${maxJpegWidth}x${maxJpegHeight}" else "n/a")
    }
}

/**
 * Maps a stored hardware-level name back to [HardwareLevel].
 *
 * The report carries the level as a string because that is what JSON can hold, but the gate
 * must run on the closed enum. An unknown or misspelled name becomes [HardwareLevel.UNKNOWN],
 * which the gate rejects -- the fail-closed direction.
 */
internal fun hardwareLevelFromLevelName(name: String): HardwareLevel = when (name.uppercase(Locale.ROOT)) {
    "LEGACY" -> HardwareLevel.LEGACY
    "LIMITED" -> HardwareLevel.LIMITED
    "FULL" -> HardwareLevel.FULL
    "LEVEL_3", "LEVEL3" -> HardwareLevel.LEVEL_3
    "EXTERNAL" -> HardwareLevel.EXTERNAL
    else -> HardwareLevel.UNKNOWN
}

/**
 * The probe's output for one run.
 *
 * [device] is required and non-nullable: a report without it cannot be interpreted, so there
 * is no valid report without it -- including the failure reports. [error] is non-null exactly
 * when the probe could not complete; it exists because the alternative, an empty [lenses]
 * list, is indistinguishable from "this device has no cameras", and because a failed probe
 * must report rather than throw.
 */
data class ProbeReport(
    val device: DeviceInfo,
    val lenses: List<LensCapabilities> = emptyList(),
    val error: String? = null,
    /** Report-level notes that are not about one lens (e.g. a skipped platform feature). */
    val notes: List<String> = emptyList(),
    /**
     * Schema of the document this report was READ from; [PROBE_SCHEMA_VERSION] for a fresh run.
     *
     * Kept as provenance rather than as the version to write back: [toJson] always emits
     * [PROBE_SCHEMA_VERSION], because the document it produces is a schema-2 document. A report
     * parsed out of a schema-1 file and serialised again therefore claims 2 -- anything else
     * would be a document that says schema 1 while carrying schema-2 keys.
     */
    val schemaVersion: Int = PROBE_SCHEMA_VERSION,
) {

    /** True when the probe could not complete. Always accompanied by [error]. */
    val failed: Boolean get() = error != null

    /** One-line identity of the phone that produced this report. */
    val deviceLabel: String
        get() = "${device.manufacturer} ${device.model} (${device.device}, API ${device.sdkInt})"

    /**
     * Human-readable lines for the diagnostics screen, one per lens plus the device header.
     *
     * Pure, so the screen stays a thin renderer and this formatting is unit-tested.
     */
    fun summaryLines(): List<String> {
        val lines = ArrayList<String>(lenses.size + 2)
        lines.add(deviceLabel)
        if (error != null) lines.add("probe failed: $error")
        for (lens in lenses) {
            val marker = if (lens.isPhysical) "  (physical of ${lens.parentId})" else ""
            lines.add(lens.summaryLine() + marker)
        }
        lines.addAll(notes)
        return lines
    }
}

// >>> END PURE LOGIC BLOCK >>>

/**
 * Reads the device's cameras into a [ProbeReport].
 *
 * Never throws: every platform call that can fail is wrapped, and a failure at the top level
 * short-circuits into a report whose [ProbeReport.error] explains what happened. A diagnostic
 * that crashes the app on launch is worse than no diagnostic at all.
 */
object CameraProbe {

    /**
     * Enumerates every camera the platform will admit to, including physical sub-cameras.
     *
     * `getCameraIdList()` throws [CameraAccessException] -- it is the one call here whose
     * failure took the whole app down on launch, because it was the only one not wrapped. It
     * is wrapped now, and its failure becomes [ProbeReport.error].
     *
     * The device block is read FIRST, before anything can fail, so every report this method
     * returns -- success or failure -- says which phone produced it. That ordering is the
     * whole point of the restored `device` field.
     */
    fun probe(context: Context): ProbeReport {
        val device = readDeviceInfo()
        val manager = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
            ?: return ProbeReport(device = device, error = "CameraManager is not available on this device")

        val cameraIds = try {
            manager.cameraIdList
        } catch (access: CameraAccessException) {
            // The documented failure mode: camera service unavailable, disconnected, or in error.
            return ProbeReport(
                device = device,
                error = "cameraIdList failed: CameraAccessException (reason=${access.reason}): " +
                    (access.message ?: "no message"),
            )
        } catch (denied: SecurityException) {
            return ProbeReport(
                device = device,
                error = "cameraIdList denied by the platform: " + (denied.message ?: "no message"),
            )
        } catch (unexpected: Exception) {
            // Deliberately broad. Vendor camera HALs throw undocumented runtime exceptions
            // here, and this call runs at launch: reporting is always better than crashing.
            return ProbeReport(
                device = device,
                error = "cameraIdList failed unexpectedly: ${unexpected.javaClass.simpleName}: " +
                    (unexpected.message ?: "no message"),
            )
        }

        if (cameraIds.isEmpty()) {
            return ProbeReport(device = device, error = "cameraIdList returned no cameras")
        }

        val reportNotes = ArrayList<String>(1)
        val physicalWalkAvailable = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
        if (!physicalWalkAvailable) {
            // Said out loud rather than silently: on API 26-27 a multi-lens phone legitimately
            // reports one logical camera, and a reviewer must not read that as a probe bug.
            reportNotes.add(
                "Physical sub-cameras are not enumerable below API 28 (physicalCameraIds); " +
                    "this report lists logical cameras only",
            )
        }

        val lenses = ArrayList<LensCapabilities>(cameraIds.size)
        for (cameraId in cameraIds) {
            val characteristics = runCatching { manager.getCameraCharacteristics(cameraId) }.getOrNull()
            if (characteristics == null) continue

            lenses.add(readLens(cameraId, parentId = null, characteristics = characteristics))

            // getCameraIdList() reports LOGICAL cameras only, so a three-lens phone shows up as
            // a single entry and the probe under-reports the hardware. The physical
            // sub-cameras are reachable via physicalCameraIds (API 28+), so each one is emitted
            // as its own child entry rather than being silently dropped.
            if (physicalWalkAvailable) {
                for (physicalId in characteristics.physicalCameraIds) {
                    // A physical id can fail to resolve independently of its parent; skip that
                    // one rather than losing the whole logical camera.
                    val physical = runCatching { manager.getCameraCharacteristics(physicalId) }.getOrNull()
                    if (physical == null) continue
                    lenses.add(readLens(physicalId, parentId = cameraId, characteristics = physical))
                }
            }
        }

        if (lenses.isEmpty()) {
            return ProbeReport(
                device = device,
                error = "No camera characteristics could be read from ${cameraIds.size} reported id(s)",
                notes = reportNotes,
            )
        }
        return ProbeReport(device = device, lenses = lenses, notes = reportNotes)
    }

    /**
     * Reads one camera's characteristics into [LensCapabilities].
     *
     * Every characteristic read is individually nullable: a HAL that omits a key should cost
     * that key only, not the whole camera. Nothing here throws -- the caller has already
     * resolved the characteristics object.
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
        val supportsManualPostProcessing =
            capabilities.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_POST_PROCESSING)
        val supportsRaw = capabilities.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_RAW)

        val notes = ArrayList<String>(manualGateNotes(level, supportsManualSensor))
        if (parentId != null && level == HardwareLevel.UNKNOWN) {
            // Physical sub-cameras commonly omit INFO_SUPPORTED_HARDWARE_LEVEL entirely. The
            // gate correctly fails closed here; the note says why, so it is not read as "this
            // sub-camera has no manual support" when the truth is "nobody said".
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

        val rawSize = if (supportsRaw) {
            largestSize(configurationMap?.getOutputSizes(ImageFormat.RAW_SENSOR).toProbeSizes())
        } else {
            null
        }

        val pixelArray = characteristics.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)?.toProbeSize()
        val physicalSize = characteristics.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
        val isoRange = characteristics.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
        val exposureRange = characteristics.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)

        return LensCapabilities(
            cameraId = cameraId,
            lensFacing = when (characteristics.get(CameraCharacteristics.LENS_FACING)) {
                CameraCharacteristics.LENS_FACING_BACK -> "back"
                CameraCharacteristics.LENS_FACING_FRONT -> "front"
                CameraCharacteristics.LENS_FACING_EXTERNAL -> "external"
                else -> "unknown"
            },
            hardwareLevel = level.name,
            supportsRaw = supportsRaw,
            supportsManualSensor = supportsManualSensor,
            supportsManualPostProcessing = supportsManualPostProcessing,
            isoMin = isoRange?.lower,
            isoMax = isoRange?.upper,
            exposureMinNs = exposureRange?.lower,
            exposureMaxNs = exposureRange?.upper,
            maxZoomRatio = readMaxZoomRatio(characteristics),
            focalLengthsMm = characteristics.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.toList(),
            sensorOrientation = characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0,
            flashAvailable = characteristics.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) ?: false,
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
     * Reading only CONTROL_ZOOM_RATIO_RANGE left maxZoomRatio null on API 26-29, which is most
     * of the fleet. The fallback is delegated to the pure [resolveMaxZoomRatio] so the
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

    /**
     * Identity of this phone.
     *
     * Read from [Build] rather than from a BuildConfig so a sideloaded debug build reports the
     * same values as a store build -- the report is about the hardware, not the app.
     */
    private fun readDeviceInfo(): DeviceInfo = DeviceInfo(
        manufacturer = Build.MANUFACTURER,
        model = Build.MODEL,
        device = Build.DEVICE,
        sdkInt = Build.VERSION.SDK_INT,
        release = Build.VERSION.RELEASE,
    )
}

/** Converts one platform size, or null when absent. */
private fun Size?.toProbeSize(): ProbeSize? = this?.let { ProbeSize(it.width, it.height) }

/** Converts a platform size list, tolerating null. */
private fun Array<out Size>?.toProbeSizes(): List<ProbeSize> =
    this?.map { ProbeSize(it.width, it.height) }.orEmpty()

// >>> BEGIN JSON SERIALISATION BLOCK >>>

/**
 * Serialises a report to the schema-2 JSON document, which also carries every schema-1 key.
 *
 * Hand-written rather than reflection-based so the field names and their order are visible in
 * one place: schema-1 consumers depend on those exact names, and an accidental rename in a
 * serialiser is invisible in review. Both spellings are emitted for the fields schema 2
 * renamed (`cameraId`/`id`, `maxJpeg`/`jpegWidth`), because a document that satisfies only one
 * reader is not a merged document.
 *
 * The version keys always carry [PROBE_SCHEMA_VERSION], even for a report parsed out of a
 * schema-1 file: this function writes a schema-2 document, and a version key that disagrees
 * with the keys around it is worse than no version key at all.
 */
fun ProbeReport.toJson(): String {
    val json = StringBuilder(2048)
    json.append('{')
    // Schema 1 key, now carrying 2: a schema-1 reader checks presence, not equality.
    json.append("\"schema\":").append(PROBE_SCHEMA_VERSION)
    json.append(",\"schemaVersion\":").append(PROBE_SCHEMA_VERSION)
    json.append(",\"device\":").append(deviceJson(device))
    json.append(",\"error\":").append(jsonString(error))
    json.append(",\"notes\":").append(stringArrayJson(notes))
    json.append(",\"lenses\":[")
    lenses.forEachIndexed { index, lens ->
        if (index > 0) json.append(',')
        appendLens(json, lens)
    }
    json.append("]}")
    return json.toString()
}

/**
 * The schema-1 name for [ProbeReport.toJson], retained for callers written against schema 1.
 *
 * Deprecated because [toJson] now returns the same string; keeping both means a schema-1 call
 * site compiles unchanged. Note that schema-1 `toJson()` returned a `JSONObject`: a caller
 * that relied on that must use [toJsonObject] instead, which is the one API change the merge
 * could not avoid (see the merge report).
 */
@Deprecated("Use toJson(); this alias exists only so schema-1 call sites keep compiling.")
fun ProbeReport.toJsonString(): String = toJson()

/** The schema-1 `JSONObject` view of [toJson], for callers that want to walk the document. */
fun ProbeReport.toJsonObject(): JSONObject = JSONObject(toJson())

/**
 * One lens as a [JSONObject], under the schema-1 name and shape.
 *
 * Schema 1 had this as a member of [LensCapabilities]; it is an extension here so the data
 * class stays free of org.json and the model block stays compilable on a plain JVM. Callers in
 * another package must import it, which is the only difference from the schema-1 member.
 */
fun LensCapabilities.toJson(): JSONObject = JSONObject(
    StringBuilder(512).also { appendLens(it, this) }.toString(),
)

private fun deviceJson(device: DeviceInfo): String = StringBuilder(160).apply {
    append('{')
    append("\"manufacturer\":").append(jsonString(device.manufacturer))
    append(",\"model\":").append(jsonString(device.model))
    append(",\"device\":").append(jsonString(device.device))
    append(",\"sdkInt\":").append(device.sdkInt)
    append(",\"release\":").append(jsonString(device.release))
    append('}')
}.toString()

private fun appendLens(json: StringBuilder, lens: LensCapabilities) {
    json.append('{')
    // --- schema-1 keys, in the schema-1 order ---
    json.append("\"cameraId\":").append(jsonString(lens.cameraId))
    json.append(",\"lensFacing\":").append(jsonString(lens.lensFacing))
    json.append(",\"hardwareLevel\":").append(jsonString(lens.hardwareLevel))
    json.append(",\"supportsRaw\":").append(lens.supportsRaw)
    json.append(",\"supportsManualSensor\":").append(lens.supportsManualSensor)
    json.append(",\"supportsManualPostProcessing\":").append(lens.supportsManualPostProcessing)
    // Schema-1 name, schema-2 (fail-closed) value. Reading the field directly rather than the
    // deprecated alias keeps this file free of a suppression that would hide a real one.
    json.append(",\"manualControlsHonest\":").append(lens.manualControlsAdvertised)
    json.append(",\"isoRange\":").append(intRangeJson(lens.isoMin, lens.isoMax))
    json.append(",\"exposureRangeNs\":").append(longRangeJson(lens.exposureMinNs, lens.exposureMaxNs))
    json.append(",\"maxZoomRatio\":").append(jsonNumber(lens.maxZoomRatio))
    json.append(",\"focalLengthsMm\":").append(floatArrayJson(lens.focalLengthsMm))
    json.append(",\"sensorOrientation\":").append(lens.sensorOrientation)
    json.append(",\"flashAvailable\":").append(lens.flashAvailable)
    json.append(",\"maxJpeg\":").append(maxJpegJson(lens.jpegWidth, lens.jpegHeight))
    // --- schema-2 keys, additive ---
    json.append(",\"id\":").append(jsonString(lens.id))
    json.append(",\"jpegWidth\":").append(jsonNumber(lens.jpegWidth))
    json.append(",\"jpegHeight\":").append(jsonNumber(lens.jpegHeight))
    json.append(",\"manualControlsAdvertised\":").append(lens.manualControlsAdvertised)
    json.append(",\"parentId\":").append(jsonString(lens.parentId))
    json.append(",\"isPhysical\":").append(lens.isPhysical)
    json.append(",\"pixelArray\":").append(sizeRecordJson(lens.pixelArray))
    json.append(",\"rawSize\":").append(sizeRecordJson(lens.rawSize))
    json.append(",\"highResJpeg\":").append(sizeRecordJson(lens.highResJpeg))
    json.append(",\"notes\":").append(stringArrayJson(lens.notes))
    json.append(",\"sensorPhysicalSize\":").append(physicalSizeJson(lens.sensorPhysicalSize))
    json.append(",\"minimumFocusDistance\":").append(jsonNumber(lens.minimumFocusDistance))
    json.append(",\"afAvailableModes\":").append(intArrayJson(lens.afAvailableModes))
    json.append(",\"aeAvailableModes\":").append(intArrayJson(lens.aeAvailableModes))
    json.append(",\"maxFrameDurationNanos\":").append(jsonNumber(lens.maxFrameDurationNanos))
    json.append('}')
}

/**
 * The schema-1 `maxJpeg` object, or null.
 *
 * Schema 1 emitted null for a 0x0 size and schema 2's null width means the same thing, so the
 * two collapse onto one rule: no positive width means no object.
 */
private fun maxJpegJson(width: Int?, height: Int?): String {
    if (width == null || height == null || width <= 0) return "null"
    return "{\"w\":$width,\"h\":$height}"
}

private fun intRangeJson(min: Int?, max: Int?): String {
    if (min == null || max == null) return "null"
    return "{\"min\":$min,\"max\":$max}"
}

private fun longRangeJson(min: Long?, max: Long?): String {
    if (min == null || max == null) return "null"
    return "{\"min\":$min,\"max\":$max}"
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

private fun floatArrayJson(values: List<Float>?): String {
    if (values == null) return "null"
    return values.joinToString(separator = ",", prefix = "[", postfix = "]") { jsonNumber(it) }
}

private fun stringArrayJson(values: List<String>): String {
    val json = StringBuilder(64)
    json.append('[')
    values.forEachIndexed { index, value ->
        if (index > 0) json.append(',')
        json.append(jsonString(value))
    }
    json.append(']')
    return json.toString()
}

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

/**
 * Parses a report written under schema 1 or schema 2.
 *
 * Why this exists: two real device reports (vivo I2203, realme RMX3461) were collected under
 * schema 1 and live in docs/devices/. A schema-2 model that cannot read them would have made
 * that data write-only, so both spellings of every renamed field are accepted on the way in:
 * `cameraId` or `id`, `maxJpeg` or `jpegWidth`/`jpegHeight`, `supportsRaw` or a non-null
 * `rawSize`.
 *
 * A missing `device` block is rejected rather than defaulted. That is the regression this
 * merge repairs: a report that cannot name its phone is not a report, and silently filling in
 * "unknown" would hide exactly the bug that dropped the field.
 */
fun parseProbeReport(document: String): ProbeReport {
    val root = JSONObject(document)
    val deviceJson = root.optJSONObject("device")
        ?: throw JSONException("probe report has no \"device\" object; a report that cannot identify its device is rejected")
    val device = DeviceInfo(
        manufacturer = deviceJson.optString("manufacturer", "unknown"),
        model = deviceJson.optString("model", "unknown"),
        device = deviceJson.optString("device", "unknown"),
        sdkInt = deviceJson.optInt("sdkInt", 0),
        release = deviceJson.optString("release", "unknown"),
    )

    val lensesJson = root.optJSONArray("lenses") ?: JSONArray()
    val lenses = ArrayList<LensCapabilities>(lensesJson.length())
    for (index in 0 until lensesJson.length()) {
        val lensJson = lensesJson.optJSONObject(index)
        if (lensJson == null) continue
        lenses.add(readLens(lensJson))
    }

    val schemaVersion = if (root.has("schemaVersion")) {
        root.optInt("schemaVersion", PROBE_SCHEMA_VERSION_1)
    } else {
        root.optInt("schema", PROBE_SCHEMA_VERSION_1)
    }

    return ProbeReport(
        device = device,
        lenses = lenses,
        error = optNullableString(root, "error"),
        notes = readStringList(root, "notes"),
        schemaVersion = schemaVersion,
    )
}

/** Reads one lens entry, accepting either schema's spelling of every renamed field. */
private fun readLens(json: JSONObject): LensCapabilities {
    val cameraId = json.optString("cameraId").ifEmpty { json.optString("id") }
    val maxJpeg = json.optJSONObject("maxJpeg")
    val jpegWidth = optNullableInt(json, "jpegWidth") ?: optNullableInt(maxJpeg, "w")
    val jpegHeight = optNullableInt(json, "jpegHeight") ?: optNullableInt(maxJpeg, "h")
    val isoRange = json.optJSONObject("isoRange")
    val exposureRange = json.optJSONObject("exposureRangeNs")
    val rawSize = readSizeRecord(json, "rawSize")

    val parentId = optNullableString(json, "parentId")

    // Neither `manualControlsHonest` (schema 1) nor `manualControlsAdvertised` (schema 2) is
    // read back in as a value: the flag is recomputed from the hardware level and the
    // MANUAL_SENSOR capability, which are both in the document. A stored boolean can only
    // disagree with its own inputs, and a schema-1 document's value was computed fail-open,
    // so re-deriving it is strictly safer than trusting it.
    return LensCapabilities(
        cameraId = cameraId,
        lensFacing = json.optString("lensFacing", "unknown"),
        hardwareLevel = json.optString("hardwareLevel", HardwareLevel.UNKNOWN.name),
        supportsRaw = if (json.has("supportsRaw")) json.optBoolean("supportsRaw", false) else rawSize != null,
        supportsManualSensor = json.optBoolean("supportsManualSensor", false),
        supportsManualPostProcessing = json.optBoolean("supportsManualPostProcessing", false),
        isoMin = optNullableInt(json, "isoMin") ?: optNullableInt(isoRange, "min"),
        isoMax = optNullableInt(json, "isoMax") ?: optNullableInt(isoRange, "max"),
        exposureMinNs = optNullableLong(json, "exposureMinNs") ?: optNullableLong(exposureRange, "min"),
        exposureMaxNs = optNullableLong(json, "exposureMaxNs") ?: optNullableLong(exposureRange, "max"),
        maxZoomRatio = optNullableFloat(json, "maxZoomRatio"),
        focalLengthsMm = readFloatList(json, "focalLengthsMm"),
        sensorOrientation = json.optInt("sensorOrientation", 0),
        flashAvailable = json.optBoolean("flashAvailable", false),
        jpegWidth = jpegWidth,
        jpegHeight = jpegHeight,
        parentId = parentId,
        isPhysical = json.optBoolean("isPhysical", parentId != null),
        pixelArray = readSizeRecord(json, "pixelArray"),
        rawSize = rawSize,
        highResJpeg = readSizeRecord(json, "highResJpeg"),
        notes = readStringList(json, "notes"),
        sensorPhysicalSize = readPhysicalSize(json),
        minimumFocusDistance = optNullableFloat(json, "minimumFocusDistance"),
        afAvailableModes = readIntList(json, "afAvailableModes"),
        aeAvailableModes = readIntList(json, "aeAvailableModes"),
        maxFrameDurationNanos = optNullableLong(json, "maxFrameDurationNanos"),
    )
}

private fun optNullableInt(source: JSONObject?, key: String): Int? {
    if (source == null || !source.has(key) || source.isNull(key)) return null
    return source.optInt(key)
}

private fun optNullableLong(source: JSONObject?, key: String): Long? {
    if (source == null || !source.has(key) || source.isNull(key)) return null
    return source.optLong(key)
}

private fun optNullableFloat(source: JSONObject?, key: String): Float? {
    if (source == null || !source.has(key) || source.isNull(key)) return null
    val value = source.optDouble(key, Double.NaN)
    if (value.isNaN()) return null
    return value.toFloat()
}

private fun optNullableString(source: JSONObject, key: String): String? {
    if (!source.has(key) || source.isNull(key)) return null
    val value = source.optString(key)
    return if (value.isEmpty()) null else value
}

private fun readIntList(source: JSONObject, key: String): List<Int> {
    val array = source.optJSONArray(key) ?: return emptyList()
    val values = ArrayList<Int>(array.length())
    for (index in 0 until array.length()) {
        values.add(array.optInt(index))
    }
    return values
}

private fun readFloatList(source: JSONObject, key: String): List<Float>? {
    val array = source.optJSONArray(key) ?: return null
    val values = ArrayList<Float>(array.length())
    for (index in 0 until array.length()) {
        values.add(array.optDouble(index, 0.0).toFloat())
    }
    return values
}

private fun readStringList(source: JSONObject, key: String): List<String> {
    val array = source.optJSONArray(key) ?: return emptyList()
    val values = ArrayList<String>(array.length())
    for (index in 0 until array.length()) {
        values.add(array.optString(index))
    }
    return values
}

private fun readSizeRecord(source: JSONObject, key: String): SizeRecord? {
    val json = source.optJSONObject(key) ?: return null
    val width = json.optInt("width", 0)
    val height = json.optInt("height", 0)
    if (width <= 0 || height <= 0) return null
    val megapixels = json.optDouble("megapixels", width.toDouble() * height.toDouble() / 1_000_000.0)
    return SizeRecord(width, height, megapixels.toFloat())
}

private fun readPhysicalSize(source: JSONObject): SensorPhysicalSize? {
    val json = source.optJSONObject("sensorPhysicalSize") ?: return null
    return SensorPhysicalSize(
        widthMm = json.optDouble("widthMm", 0.0).toFloat(),
        heightMm = json.optDouble("heightMm", 0.0).toFloat(),
    )
}

// >>> END JSON SERIALISATION BLOCK >>>
