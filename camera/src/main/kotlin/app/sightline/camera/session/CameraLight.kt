@file:androidx.annotation.OptIn(androidx.camera.camera2.interop.ExperimentalCamera2Interop::class)

package app.sightline.camera.session

import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureRequest
import androidx.camera.camera2.interop.Camera2CameraControl
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.CaptureRequestOptions
import androidx.camera.core.Camera
import androidx.camera.core.FocusMeteringAction
import androidx.camera.view.PreviewView
import app.sightline.trace.Trace
import java.util.Locale
import kotlin.math.roundToInt

/**
 * How bright the picture is: measured at a spot the user tapped, made brighter or darker by hand, and
 * then kept while the phone is aimed. Main thread only. A phone that can't do one of these simply
 * goes without it.
 */
class CameraLight internal constructor(private val camera: () -> Camera?, private val preview: PreviewView) {
    private var index = 0
    private var changed = false
    private var locked = false

    /** How far it can be changed, in stops to each side of 0. Zero when this lens can't. */
    val reach: Float
        get() {
            val state = camera()?.cameraInfo?.exposureState ?: return 0f
            if (!state.isExposureCompensationSupported) return 0f
            val step = state.exposureCompensationStep.toFloat()
            val range = state.exposureCompensationRange
            return minOf(-range.lower * step, range.upper * step, MOST_STOPS).coerceAtLeast(0f)
        }

    /** Focuses and measures the light at a place on the preview, in its pixels, until told otherwise. */
    fun measureAt(x: Float, y: Float) = carefully("measure") { camera ->
        unlock(camera)
        changed = true
        val point = preview.meteringPointFactory.createPoint(x, y)
        val both = FocusMeteringAction.Builder(point, FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE).disableAutoCancel().build()
        val lightOnly = FocusMeteringAction.Builder(point, FocusMeteringAction.FLAG_AE).disableAutoCancel().build()
        val action = listOf(both, lightOnly).firstOrNull { camera.cameraInfo.isFocusMeteringSupported(it) }
        if (action != null) camera.cameraControl.startFocusAndMetering(action)
        Trace.info(Trace.AREA_CAMERA, "light.measured", "can=${action != null} reach=$reach")
    }

    /** Brighter above 0, darker below, in stops. */
    fun change(stops: Float) = carefully("change") { camera ->
        unlock(camera)
        val state = camera.cameraInfo.exposureState
        if (!state.isExposureCompensationSupported) return@carefully
        val wanted = (stops.coerceIn(-reach, reach) / state.exposureCompensationStep.toFloat()).roundToInt()
            .coerceIn(state.exposureCompensationRange.lower, state.exposureCompensationRange.upper)
        if (wanted == index) return@carefully
        index = wanted
        changed = true
        camera.cameraControl.setExposureCompensationIndex(wanted)
    }

    /** Keeps the light as it is now, also when the tapped thing moves through the picture. Not with a flash, which needs its own. */
    fun keep() = carefully("keep") { camera ->
        if (locked || !changed) return@carefully
        val can = Camera2CameraInfo.from(camera.cameraInfo).getCameraCharacteristic(CameraCharacteristics.CONTROL_AE_LOCK_AVAILABLE) == true
        Trace.info(Trace.AREA_CAMERA, "light.kept", String.format(Locale.ROOT, "step=%d lock=%b", index, can))
        if (!can) return@carefully
        locked = true
        Camera2CameraControl.from(camera.cameraControl).setCaptureRequestOptions(
            CaptureRequestOptions.Builder().setCaptureRequestOption(CaptureRequest.CONTROL_AE_LOCK, true).build(),
        )
    }

    /** Back to the phone's own choice. */
    fun reset() = carefully("reset") { camera ->
        if (!changed) return@carefully
        changed = false
        unlock(camera)
        if (index != 0) camera.cameraControl.setExposureCompensationIndex(0)
        index = 0
        camera.cameraControl.cancelFocusAndMetering()
    }

    private fun unlock(camera: Camera) {
        if (!locked) return
        locked = false
        Camera2CameraControl.from(camera.cameraControl).clearCaptureRequestOptions()
    }

    private inline fun carefully(what: String, act: (Camera) -> Unit) {
        val camera = camera() ?: return
        try {
            act(camera)
        } catch (failure: RuntimeException) {
            Trace.error(Trace.AREA_CAMERA, "light.failed", failure, what)
        }
    }

    private companion object {
        /** More than this is black or white on any phone. */
        const val MOST_STOPS = 2f
    }
}
