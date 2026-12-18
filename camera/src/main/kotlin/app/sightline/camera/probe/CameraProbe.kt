package app.sightline.camera.probe

import android.content.Context
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject

/**
 * Reads what the hardware can actually do, per lens, and serialises it.
 *
 * This is the ground truth for the whole app: every manual control and every
 * RAW affordance is gated on these values. It requires no permission and no
 * camera session — characteristics are metadata.
 */
object CameraProbe {

    private const val CAP_RAW = 3
    private const val CAP_MANUAL_SENSOR = 1
    private const val CAP_MANUAL_POST_PROCESSING = 2

    fun probe(context: Context): ProbeReport {
        val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val cameras = mutableListOf<LensCapabilities>()

        for (id in manager.cameraIdList) {
            val chars = runCatching { manager.getCameraCharacteristics(id) }.getOrNull() ?: continue
            val caps = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: intArrayOf()

            val isoRange = chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
            val exposureRange = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)

            val zoomMax = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                chars.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)?.upper
            } else null

            val jpegSizes = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                ?.getOutputSizes(ImageFormat.JPEG)
                ?.maxByOrNull { it.width.toLong() * it.height.toLong() }

            cameras += LensCapabilities(
                cameraId = id,
                lensFacing = when (chars.get(CameraCharacteristics.LENS_FACING)) {
                    CameraCharacteristics.LENS_FACING_BACK -> "back"
                    CameraCharacteristics.LENS_FACING_FRONT -> "front"
                    CameraCharacteristics.LENS_FACING_EXTERNAL -> "external"
                    else -> "unknown"
                },
                hardwareLevel = when (chars.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)) {
                    CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY -> "LEGACY"
                    CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED -> "LIMITED"
                    CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_FULL -> "FULL"
                    CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_3 -> "LEVEL_3"
                    CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_EXTERNAL -> "EXTERNAL"
                    else -> "UNKNOWN"
                },
                supportsRaw = caps.contains(CAP_RAW),
                supportsManualSensor = caps.contains(CAP_MANUAL_SENSOR),
                supportsManualPostProcessing = caps.contains(CAP_MANUAL_POST_PROCESSING),
                isoMin = isoRange?.lower,
                isoMax = isoRange?.upper,
                exposureMinNs = exposureRange?.lower,
                exposureMaxNs = exposureRange?.upper,
                maxZoomRatio = zoomMax,
                focalLengthsMm = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.toList(),
                sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0,
                flashAvailable = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) ?: false,
                maxJpegWidth = jpegSizes?.width ?: 0,
                maxJpegHeight = jpegSizes?.height ?: 0,
            )
        }

        return ProbeReport(
            device = DeviceInfo(
                manufacturer = Build.MANUFACTURER,
                model = Build.MODEL,
                device = Build.DEVICE,
                sdkInt = Build.VERSION.SDK_INT,
                release = Build.VERSION.RELEASE,
            ),
            lenses = cameras,
        )
    }
}

data class DeviceInfo(
    val manufacturer: String,
    val model: String,
    val device: String,
    val sdkInt: Int,
    val release: String,
)

data class LensCapabilities(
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
    val maxJpegWidth: Int,
    val maxJpegHeight: Int,
) {
    /** LEGACY devices expose manual keys that the HAL silently ignores. */
    val manualControlsHonest: Boolean get() = supportsManualSensor && hardwareLevel != "LEGACY"

    fun summaryLine(): String = buildString {
        append(lensFacing.uppercase())
        append("  ·  ")
        append(hardwareLevel)
        append("  ·  ")
        append(if (maxJpegWidth > 0) "${maxJpegWidth}x${maxJpegHeight}" else "n/a")
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("cameraId", cameraId)
        put("lensFacing", lensFacing)
        put("hardwareLevel", hardwareLevel)
        put("supportsRaw", supportsRaw)
        put("supportsManualSensor", supportsManualSensor)
        put("supportsManualPostProcessing", supportsManualPostProcessing)
        put("manualControlsHonest", manualControlsHonest)
        put("isoRange", if (isoMin != null && isoMax != null) JSONObject().put("min", isoMin).put("max", isoMax) else JSONObject.NULL)
        put("exposureRangeNs", if (exposureMinNs != null && exposureMaxNs != null) {
            JSONObject().put("min", exposureMinNs).put("max", exposureMaxNs)
        } else JSONObject.NULL)
        put("maxZoomRatio", maxZoomRatio ?: JSONObject.NULL)
        put("focalLengthsMm", focalLengthsMm?.let { list -> JSONArray().also { arr -> list.forEach { arr.put(it) } } } ?: JSONObject.NULL)
        put("sensorOrientation", sensorOrientation)
        put("flashAvailable", flashAvailable)
        put("maxJpeg", if (maxJpegWidth > 0) JSONObject().put("w", maxJpegWidth).put("h", maxJpegHeight) else JSONObject.NULL)
    }
}

data class ProbeReport(val device: DeviceInfo, val lenses: List<LensCapabilities>) {

    fun toJsonString(): String = toJson().toString(2)

    fun toJson(): JSONObject = JSONObject().apply {
        put("schema", 1)
        put("device", JSONObject().apply {
            put("manufacturer", device.manufacturer)
            put("model", device.model)
            put("device", device.device)
            put("sdkInt", device.sdkInt)
            put("release", device.release)
        })
        put("lenses", JSONArray().also { arr -> lenses.forEach { arr.put(it.toJson()) } })
    }
}
