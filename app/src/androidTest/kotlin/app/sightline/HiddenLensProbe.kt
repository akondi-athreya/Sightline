package app.sightline

import android.annotation.SuppressLint
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Asks a real phone for every camera by number, also those it leaves out of its list, and says what
 * it got under the tag SightlineLens. Run by hand; it passes whatever the answers are, and saves no picture:
 *
 *     adb shell am instrument -w -e class app.sightline.HiddenLensProbe \
 *       app.sightline.test/androidx.test.runner.AndroidJUnitRunner
 */
@RunWith(AndroidJUnit4::class)
class HiddenLensProbe {
    private fun say(text: String) = Log.i("SightlineLens", text)

    @Test
    fun askForEveryCamera() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val cameras = context.getSystemService(CameraManager::class.java)
        val thread = HandlerThread("lenses").apply { start() }
        val handler = Handler(thread.looper)
        val listed = cameras.cameraIdList.toList()
        say("listed=$listed on ${Build.MODEL}, Android ${Build.VERSION.SDK_INT}")
        for (id in (0..9).map { it.toString() }.union(listed)) {
            val facts = try {
                cameras.getCameraCharacteristics(id)
            } catch (no: Exception) {
                say("id=$id facts refused: $no")
                continue
            }
            val zoom = if (Build.VERSION.SDK_INT >= 30) facts[CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE] else null
            say(
                "id=$id listed=${id in listed} facing=${facts[CameraCharacteristics.LENS_FACING]}" +
                    " focal=${facts[CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS]?.toList()}" +
                    " sensor=${facts[CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE]} zoom=$zoom" +
                    " can=${facts[CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES]?.toList()} parts=${facts.physicalCameraIds}",
            )
            // The widest the camera itself offers, which is where a logical camera switches lenses.
            say("id=$id " + try { open(cameras, id, zoom?.lower, handler) } catch (no: Exception) { "open refused: $no" })
        }
        thread.quitSafely()
    }

    @SuppressLint("MissingPermission")
    private fun open(cameras: CameraManager, id: String, widest: Float?, handler: Handler): String {
        val done = CountDownLatch(1)
        val frames = AtomicInteger()
        var outcome = "no answer in 8 s"
        var device: CameraDevice? = null
        var seen = ""
        val reader = ImageReader.newInstance(640, 480, ImageFormat.YUV_420_888, 3)
        reader.setOnImageAvailableListener({ it.acquireLatestImage()?.close() }, handler)
        cameras.openCamera(id, object : CameraDevice.StateCallback() {
            override fun onOpened(camera: CameraDevice) {
                device = camera
                outcome = "opened, but no session"
                @Suppress("DEPRECATION")
                camera.createCaptureSession(listOf(reader.surface), object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        outcome = "opened, but no pictures"
                        val request = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                            addTarget(reader.surface)
                            if (Build.VERSION.SDK_INT >= 30 && widest != null) set(CaptureRequest.CONTROL_ZOOM_RATIO, widest)
                        }.build()
                        session.setRepeatingRequest(request, object : CameraCaptureSession.CaptureCallback() {
                            override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, result: TotalCaptureResult) {
                                val lens = if (Build.VERSION.SDK_INT >= 29) result[CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID] else null
                                val ratio = if (Build.VERSION.SDK_INT >= 30) result[CaptureResult.CONTROL_ZOOM_RATIO] else null
                                seen = "focal=${result[CaptureResult.LENS_FOCAL_LENGTH]} zoom=$ratio active=$lens"
                                if (frames.incrementAndGet() == 30) done.countDown()
                            }
                        }, handler)
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        outcome = "opened, but the session was refused"
                        done.countDown()
                    }
                }, handler)
            }

            override fun onDisconnected(camera: CameraDevice) {
                outcome = "taken away"
                camera.close()
                done.countDown()
            }

            override fun onError(camera: CameraDevice, error: Int) {
                outcome = "error $error"
                camera.close()
                done.countDown()
            }
        }, handler)
        done.await(8, TimeUnit.SECONDS)
        device?.close()
        reader.close()
        return if (frames.get() > 0) "WORKS: ${frames.get()} pictures, $seen" else outcome
    }
}
