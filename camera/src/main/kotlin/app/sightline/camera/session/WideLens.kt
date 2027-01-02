@file:OptIn(androidx.camera.camera2.interop.ExperimentalCamera2Interop::class)

package app.sightline.camera.session

import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraMetadata
import android.os.Build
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
        if (!partOfMain) return own(id)
        return CameraSelector.Builder().requireLensFacing(CameraSelector.LENS_FACING_BACK).setPhysicalCameraId(id).build()
    }

    /**
     * One back lens; [reach] is its focal length as a share of its sensor's width, [zoomsOutTo] the
     * least zoom it has by itself, below 1 for a camera that goes over to its wide lens on its own.
     */
    internal data class Lens(val id: String, val reach: Float, val partOfMain: Boolean, val zoomsOutTo: Float = 1f)

    /** What the back cameras offer: [main] is the camera to start with, null for the phone's usual one. */
    internal class Backs(val main: CameraSelector?, val wide: WideLens?)

    companion object {
        /** Null when there is none, or the phone keeps it from other apps. */
        fun find(provider: ProcessCameraProvider): Backs = try {
            val backs = provider.availableCameraInfos.filter { it.lensFacing == CameraSelector.LENS_FACING_BACK }
            val main = backs.firstOrNull()
            val mainLens = main?.let { lens(it, false) }
            val others = backs.drop(1).mapNotNull { lens(it, false) } +
                main?.physicalCameraInfos.orEmpty().mapNotNull { lens(it, true) }
            Trace.info(Trace.AREA_CAMERA, "lenses.back", "main=$mainLens others=$others")
            val roomier = mainLens?.let { roomier(it, others) }
            Backs(
                roomier?.let { own(it.id) },
                if (mainLens == null || roomier != null) null
                else pick(mainLens, others)?.let { WideLens(it.reach / mainLens.reach, it.id, it.partOfMain) },
            )
        } catch (failure: RuntimeException) {
            Trace.error(Trace.AREA_CAMERA, "lenses.unknown", failure)
            Backs(null, null)
        }

        /** The widest lens that is clearly wider than [main]. A camera of its own is the safer choice. */
        fun pick(main: Lens, others: List<Lens>): Lens? = others
            .filter { it.reach / main.reach in WIDEST..CLEARLY_WIDER }
            .minWithOrNull(compareBy({ String.format(Locale.ROOT, "%.1f", it.reach / main.reach) }, { it.partOfMain }))

        /** The same view as [main] from a camera that also zooms out to the wide lens, when [main] doesn't. */
        fun roomier(main: Lens, others: List<Lens>): Lens? =
            if (main.zoomsOutTo <= ZOOMS_OUT) null
            else others.filter { !it.partOfMain && it.zoomsOutTo <= ZOOMS_OUT && it.reach / main.reach in SAME_VIEW }.minByOrNull { it.zoomsOutTo }

        private fun own(id: String): CameraSelector = CameraSelector.Builder().requireLensFacing(CameraSelector.LENS_FACING_BACK)
            .addCameraFilter { all -> all.filter { Camera2CameraInfo.from(it).cameraId == id } }.build()

        private fun lens(info: CameraInfo, part: Boolean): Lens? {
            val facts = Camera2CameraInfo.from(info)
            val can = facts.getCameraCharacteristic(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: return null
            if (CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE !in can) return null
            val focal = facts.getCameraCharacteristic(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.minOrNull() ?: return null
            val width = facts.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)?.width ?: return null
            val out = if (Build.VERSION.SDK_INT >= 30) facts.getCameraCharacteristic(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)?.lower else null
            return if (focal > 0f && width > 0f) Lens(facts.cameraId, focal / width, part, out ?: 1f) else null
        }

        private const val WIDEST = 0.3f
        private const val CLEARLY_WIDER = 0.85f
        private const val ZOOMS_OUT = 0.95f
        private val SAME_VIEW = 0.85f..1.15f
    }
}
