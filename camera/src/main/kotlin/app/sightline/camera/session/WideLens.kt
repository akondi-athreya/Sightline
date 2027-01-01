@file:OptIn(androidx.camera.camera2.interop.ExperimentalCamera2Interop::class)

package app.sightline.camera.session

import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraMetadata
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.core.CameraInfo
import androidx.camera.core.CameraSelector
import androidx.camera.lifecycle.ProcessCameraProvider
import app.sightline.trace.Trace
import java.util.Locale

/**
 * The phone's wide back lens, where the main camera can't zoom out to it by itself. Phones offer it
 * either as a camera of its own or as a part of the main one.
 *
 * @property ratio its zoom compared with the main lens, such as 0.6.
 */
internal class WideLens private constructor(val ratio: Float, private val id: String, private val partOfMain: Boolean) {

    fun selector(): CameraSelector {
        val back = CameraSelector.Builder().requireLensFacing(CameraSelector.LENS_FACING_BACK)
        if (partOfMain) return back.setPhysicalCameraId(id).build()
        return back.addCameraFilter { all -> all.filter { Camera2CameraInfo.from(it).cameraId == id } }.build()
    }

    /** One back lens; [reach] is its focal length as a share of its sensor's width. */
    internal data class Lens(val id: String, val reach: Float, val partOfMain: Boolean)

    companion object {
        /** Null when there is none, or the phone keeps it from other apps. */
        fun find(provider: ProcessCameraProvider): WideLens? = try {
            val backs = provider.availableCameraInfos.filter { it.lensFacing == CameraSelector.LENS_FACING_BACK }
            val main = backs.firstOrNull()
            val mainLens = main?.let { lens(it, false) }
            val others = backs.drop(1).mapNotNull { lens(it, false) } +
                main?.physicalCameraInfos.orEmpty().mapNotNull { lens(it, true) }
            Trace.info(Trace.AREA_CAMERA, "lenses.back", "main=$mainLens others=$others")
            mainLens?.let { pick(it, others) }?.let { WideLens(it.reach / mainLens.reach, it.id, it.partOfMain) }
        } catch (failure: RuntimeException) {
            Trace.error(Trace.AREA_CAMERA, "lenses.unknown", failure)
            null
        }

        /** The widest lens that is clearly wider than [main]. A camera of its own is the safer choice. */
        fun pick(main: Lens, others: List<Lens>): Lens? = others
            .filter { it.reach / main.reach in WIDEST..CLEARLY_WIDER }
            .minWithOrNull(compareBy({ String.format(Locale.ROOT, "%.1f", it.reach / main.reach) }, { it.partOfMain }))

        private fun lens(info: CameraInfo, part: Boolean): Lens? {
            val facts = Camera2CameraInfo.from(info)
            val can = facts.getCameraCharacteristic(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: return null
            if (CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE !in can) return null
            val focal = facts.getCameraCharacteristic(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.minOrNull() ?: return null
            val width = facts.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)?.width ?: return null
            return if (focal > 0f && width > 0f) Lens(facts.cameraId, focal / width, part) else null
        }

        private const val WIDEST = 0.3f
        private const val CLEARLY_WIDER = 0.85f
    }
}
