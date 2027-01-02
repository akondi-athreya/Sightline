package app.sightline

import android.content.Context
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraManager
import android.os.Handler
import android.os.Looper
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Waits until nobody holds a camera. Another camera app that opens while we still have the lens has to take
 * it away from us, and on a slow phone it then gives up with "Can't connect to the camera".
 *
 * @return false when a camera was still busy after [maxMs].
 */
internal suspend fun waitUntilCamerasAreFree(context: Context, maxMs: Long): Boolean {
    val manager = context.getSystemService(CameraManager::class.java)
    val all = try {
        manager.cameraIdList.toSet()
    } catch (_: CameraAccessException) {
        return false
    }
    return withTimeoutOrNull(maxMs) {
        suspendCancellableCoroutine { waiting ->
            // Android tells the state of every camera right after registering, and every change after that.
            val watcher = object : CameraManager.AvailabilityCallback() {
                private val free = HashSet<String>()

                override fun onCameraAvailable(cameraId: String) {
                    free.add(cameraId)
                    if (free.containsAll(all) && waiting.isActive) {
                        manager.unregisterAvailabilityCallback(this)
                        waiting.resume(true)
                    }
                }

                override fun onCameraUnavailable(cameraId: String) {
                    free.remove(cameraId)
                }
            }
            manager.registerAvailabilityCallback(watcher, Handler(Looper.getMainLooper()))
            waiting.invokeOnCancellation { manager.unregisterAvailabilityCallback(watcher) }
        }
    } ?: false
}
