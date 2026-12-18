package app.sightline.camera.session

import android.content.Context
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Surface
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.Camera
import androidx.camera.core.CameraInfo
import androidx.camera.core.CameraInfoUnavailableException
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.Preview
import androidx.camera.core.ZoomState
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import app.sightline.camera.capabilities.CameraCapabilities
import app.sightline.camera.probe.CameraProbe
import app.sightline.camera.probe.LensCapabilities
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executor
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Owns the CameraX binding for one viewfinder.
 *
 * Why this class exists: binding CameraX correctly is not just `bindToLifecycle` once. The camera
 * has to be released when the host stops (otherwise the process holds the sensor and the next app
 * that opens the camera fails), reopened when it returns, rebound when the user switches lens, and
 * the JPEG orientation has to follow the display or every photo is written sideways. All of that
 * state lives here so the Compose layer only calls [start], [stop], [switchLens] and [setZoomRatio].
 *
 * Lifecycle semantics: the use cases are bound to the host [LifecycleOwner], so CameraX itself
 * closes the camera when the owner drops below STARTED (ON_STOP) and reopens it at ON_START. This
 * class does not duplicate that with its own ON_START/ON_STOP observer, because a second observer
 * would fight CameraX for the camera and produce "camera in use" errors. What it does add is a
 * full teardown on ON_DESTROY, which CameraX does not do for us.
 *
 * Threading: every CameraX call that touches the binding or the hardware is executed on the main
 * executor, because CameraX requires it; callers may call these methods from any dispatcher.
 * Suspending methods hop onto the main thread instead of blocking it.
 *
 * Known limitation, stated openly: [stop] cannot shut down the main executor. That executor is the
 * process main looper, owned by the platform and shared with the rest of the app; shutting it down
 * would kill the UI. What [stop] does release is the camera binding, the provider, the use cases and
 * every reference that keeps the sensor open, and it cancels the pending work it owns.
 */
class CameraSession(
    private val context: Context,
    private val lifecycleOwner: LifecycleOwner,
    private val previewView: PreviewView,
    initialLensFacing: Int = CameraSelector.LENS_FACING_BACK,
) {

    private val mainExecutor: Executor = ContextCompat.getMainExecutor(context)
    private val displayManager: DisplayManager? = context.getSystemService(DisplayManager::class.java)
    private val displayHandler: Handler = Handler(Looper.getMainLooper())

    private val mutableCapabilities = MutableStateFlow<CameraCapabilities?>(null)

    /**
     * Capabilities of the lens currently bound, or null before the first successful [start] and
     * after [stop]. Exposed as a flow so the UI can hide pro controls that the lens cannot honour
     * without polling, and so a lens switch immediately re-gates the controls.
     */
    val capabilities: StateFlow<CameraCapabilities?> = mutableCapabilities.asStateFlow()

    private var cameraProvider: ProcessCameraProvider? = null
    private var boundCamera: Camera? = null
    private var previewUseCase: Preview? = null
    private var imageCaptureUseCase: ImageCapture? = null

    @Volatile
    private var lensFacing: Int = initialLensFacing

    @Volatile
    private var running: Boolean = false

    private var displayListenerRegistered: Boolean = false

    /** Lens currently requested; may differ from the bound lens while a switch is in flight. */
    val activeLensFacing: Int
        get() = lensFacing

    /** True between a successful [start] and [stop]. */
    val isRunning: Boolean
        get() = running

    /**
     * The bound capture use case, or null while stopped.
     *
     * Handed to [CaptureController] through a provider lambda so a capture always uses the use case
     * that is bound at that moment rather than one captured at construction time.
     */
    val imageCapture: ImageCapture?
        get() = imageCaptureUseCase

    /**
     * Zoom range of the bound camera in linear ratio terms, or null when nothing is bound.
     *
     * This is a snapshot of CameraX's zoom state, so the UI should treat it as advisory and clamp
     * again through [setZoomRatio], which is the authoritative path.
     */
    val zoomRange: ClosedFloatingPointRange<Float>?
        get() {
            val zoomState = currentZoomState() ?: return null
            if (zoomState.minZoomRatio > zoomState.maxZoomRatio) return null
            return zoomState.minZoomRatio..zoomState.maxZoomRatio
        }

    private val lifecycleObserver: DefaultLifecycleObserver = object : DefaultLifecycleObserver {
        override fun onDestroy(owner: LifecycleOwner) {
            // The host is going away for good: release the sensor now instead of waiting for GC,
            // otherwise a recreated activity can find the camera still held by the old instance.
            stop()
        }
    }

    private val displayListener: DisplayManager.DisplayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) {
            // A newly attached display cannot be the one this viewfinder renders on; nothing to do.
        }

        override fun onDisplayRemoved(displayId: Int) {
            // Losing our display tears the host down through the lifecycle; nothing to do here.
        }

        override fun onDisplayChanged(displayId: Int) {
            // Rotation (or size) changed. Both use cases must be told, otherwise CameraX keeps
            // writing JPEGs oriented for the rotation that was current when they were bound, which
            // is the single most common cause of sideways photos.
            applyTargetRotation()
        }
    }

    /**
     * Binds preview and capture to the host lifecycle.
     *
     * Suspends until the provider is ready and the binding is in place, because callers (and the
     * UI) need [capabilities] to be resolved before they render controls. Failures are logged and
     * leave [capabilities] null rather than throwing: a camera that cannot open is a state the
     * screen must survive, not an exception it must catch. Calling it twice is a no-op.
     */
    suspend fun start() {
        if (running) return

        val existingProvider = cameraProvider
        val provider = if (existingProvider != null) {
            existingProvider
        } else {
            try {
                obtainCameraProvider()
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (throwable: Throwable) {
                Log.w(TAG, "Could not obtain the CameraX provider", throwable)
                return
            }
        }
        cameraProvider = provider

        val bound = try {
            bindUseCases(provider)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (throwable: Throwable) {
            Log.w(TAG, "Could not bind the camera use cases", throwable)
            false
        }
        if (!bound) return

        lifecycleOwner.lifecycle.addObserver(lifecycleObserver)
        registerDisplayListener()
        running = true
    }

    /**
     * Releases the camera and everything this instance holds.
     *
     * Idempotent and safe to call from any thread: the unbind is posted to the main executor, so the
     * sensor is released even when the caller is a background coroutine cleaning up.
     */
    fun stop() {
        running = false
        unregisterDisplayListener()
        lifecycleOwner.lifecycle.removeObserver(lifecycleObserver)

        val provider = cameraProvider
        cameraProvider = null
        boundCamera = null
        previewUseCase = null
        imageCaptureUseCase = null
        mutableCapabilities.value = null

        if (provider != null) {
            mainExecutor.execute {
                try {
                    provider.unbindAll()
                } catch (throwable: Throwable) {
                    Log.w(TAG, "Could not unbind the CameraX use cases", throwable)
                }
            }
        }
    }

    /**
     * Switches between the front and back lens.
     *
     * Returns false when the requested lens does not exist or cannot be bound, in which case the
     * previous lens stays in use. A device with only one camera is the normal case, not an error.
     */
    suspend fun switchLens(): Boolean {
        val next = if (lensFacing == CameraSelector.LENS_FACING_FRONT) {
            CameraSelector.LENS_FACING_BACK
        } else {
            CameraSelector.LENS_FACING_FRONT
        }
        return setLensFacing(next)
    }

    /**
     * Rebinds to the requested lens, using `CameraSelector.LENS_FACING_BACK` or
     * `CameraSelector.LENS_FACING_FRONT`.
     *
     * Rebinding rather than using `CameraControl`'s zoom-only tricks keeps preview and capture in
     * sync and re-resolves [capabilities] for the new lens, which is the point of exposing them.
     */
    suspend fun setLensFacing(facing: Int): Boolean {
        if (facing == lensFacing && running) return true

        val provider = cameraProvider ?: return false
        val previous = lensFacing
        lensFacing = facing

        val bound = try {
            bindUseCases(provider)
        } catch (cancellation: CancellationException) {
            lensFacing = previous
            throw cancellation
        } catch (throwable: Throwable) {
            Log.w(TAG, "Could not switch to lens facing $facing", throwable)
            false
        }

        if (!bound) {
            lensFacing = previous
            return false
        }
        return true
    }

    /**
     * Sets the zoom ratio, clamped to the range the device reports.
     *
     * Returns the ratio that was actually applied, or null when nothing is bound or the request was
     * rejected. Clamping here rather than in the UI matters because the usable range differs per
     * lens and per device, and an out-of-range request makes CameraX throw.
     */
    suspend fun setZoomRatio(requestedRatio: Float): Float? {
        if (requestedRatio.isNaN()) return null

        val camera = boundCamera ?: return null
        val zoomState = currentZoomState() ?: return null
        if (zoomState.minZoomRatio > zoomState.maxZoomRatio) return null

        val clamped = requestedRatio.coerceIn(zoomState.minZoomRatio, zoomState.maxZoomRatio)
        return try {
            onMainThread { camera.cameraControl.setZoomRatio(clamped) }
            clamped
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (throwable: Throwable) {
            // Synchronous failures (camera closed, use case gone) surface here. The returned future
            // is deliberately not awaited: zoom is a continuous gesture and blocking on each step
            // would make the pinch feel laggy.
            Log.w(TAG, "Could not apply zoom ratio $clamped", throwable)
            null
        }
    }

    /** Resolves the provider off the main thread, then hops back to build use cases. */
    private suspend fun obtainCameraProvider(): ProcessCameraProvider =
        suspendCancellableCoroutine { continuation ->
            val future = ProcessCameraProvider.getInstance(context)
            future.addListener(
                {
                    try {
                        continuation.resume(future.get())
                    } catch (cancellation: CancellationException) {
                        continuation.resumeWithException(cancellation)
                    } catch (execution: ExecutionException) {
                        continuation.resumeWithException(execution.cause ?: execution)
                    } catch (interruption: InterruptedException) {
                        Thread.currentThread().interrupt()
                        continuation.resumeWithException(interruption)
                    }
                },
                mainExecutor,
            )
        }

    /**
     * Builds and binds the use cases for [lensFacing], then resolves capabilities.
     *
     * Unbinding first is intentional: rebinding with a different selector while use cases are still
     * attached leaves the old camera open on some devices. Everything here runs on the main thread
     * because CameraX requires it.
     */
    private suspend fun bindUseCases(provider: ProcessCameraProvider): Boolean {
        val selector = try {
            CameraSelector.Builder().requireLensFacing(lensFacing).build()
        } catch (illegalArgument: IllegalArgumentException) {
            Log.w(TAG, "Invalid camera selector for lens facing $lensFacing", illegalArgument)
            return false
        }

        val available = try {
            provider.hasCamera(selector)
        } catch (cameraInfoUnavailable: CameraInfoUnavailableException) {
            Log.w(TAG, "Camera info unavailable for lens facing $lensFacing", cameraInfoUnavailable)
            false
        } catch (illegalArgument: IllegalArgumentException) {
            Log.w(TAG, "Camera selector rejected for lens facing $lensFacing", illegalArgument)
            false
        }
        if (!available) return false

        val preview = Preview.Builder().build()
        val imageCapture = ImageCapture.Builder()
            .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
            .build()
        preview.setSurfaceProvider(previewView.surfaceProvider)

        val camera = try {
            onMainThread {
                provider.unbindAll()
                provider.bindToLifecycle(lifecycleOwner, selector, preview, imageCapture)
            }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (illegalArgument: IllegalArgumentException) {
            Log.w(TAG, "Could not bind the camera to the lifecycle", illegalArgument)
            return false
        } catch (illegalState: IllegalStateException) {
            Log.w(TAG, "CameraX rejected the binding because it is already in use", illegalState)
            return false
        }

        previewUseCase = preview
        imageCaptureUseCase = imageCapture
        boundCamera = camera

        applyTargetRotation()
        mutableCapabilities.value = resolveCapabilities(camera.cameraInfo)
        return true
    }

    /**
     * Turns the probe report into UI permissions for the lens that just bound.
     *
     * The probe is the only source of RAW/manual/hardware-level truth we have, and it reads camera
     * characteristics for every lens, so it is called once per bind and matched by camera id first.
     * When the id is unavailable (non-camera2 backend) we fall back to matching the facing name,
     * because a missing capability report must degrade to "no pro controls", never to a crash.
     */
    @OptIn(ExperimentalCamera2Interop::class)
    private fun resolveCapabilities(cameraInfo: CameraInfo): CameraCapabilities? {
        val report = try {
            CameraProbe.probe(context)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (throwable: Throwable) {
            Log.w(TAG, "Camera probe failed; capability gating falls back to no pro controls", throwable)
            return null
        }

        val cameraId = try {
            Camera2CameraInfo.from(cameraInfo).cameraId
        } catch (illegalArgument: IllegalArgumentException) {
            Log.w(TAG, "Camera2 interop unavailable for the bound camera", illegalArgument)
            null
        }

        val lens = selectLens(report.lenses, cameraId)
        if (lens == null) {
            Log.w(TAG, "No probe record matched the bound lens; pro controls stay hidden")
            return null
        }
        return CameraCapabilities.from(lens)
    }

    /**
     * Picks the probe record for the bound lens.
     *
     * Camera id is the reliable key. The facing string is only a fallback, matched case-insensitively
     * and by substring so that "BACK", "back" and "LENS_FACING_BACK" all resolve.
     */
    private fun selectLens(lenses: List<LensCapabilities>, cameraId: String?): LensCapabilities? {
        if (cameraId != null) {
            val exact = lenses.firstOrNull { it.cameraId == cameraId }
            if (exact != null) return exact
        }
        val expected = if (lensFacing == CameraSelector.LENS_FACING_FRONT) "front" else "back"
        return lenses.firstOrNull { it.lensFacing.contains(expected, ignoreCase = true) }
    }

    /**
     * Copies the current display rotation onto both use cases.
     *
     * Preview needs it so the viewfinder is not sideways; ImageCapture needs it so the JPEG's EXIF
     * orientation and the actual pixel buffer match what the user saw. They are set together, on
     * every rotation change, because setting only one is what produces photos that look right in the
     * viewfinder and wrong in the gallery.
     */
    private fun applyTargetRotation() {
        val rotation = currentDisplayRotation()
        mainExecutor.execute {
            previewUseCase?.targetRotation = rotation
            imageCaptureUseCase?.targetRotation = rotation
        }
    }

    /**
     * Rotation of the display the preview is attached to.
     *
     * Read from the view rather than from a WindowManager default display, so a viewfinder inside a
     * multi-window or external display reports its own rotation. Falls back to the natural
     * orientation when the view is not attached yet, which is the case during the first bind.
     */
    private fun currentDisplayRotation(): Int {
        val display = previewView.display ?: return Surface.ROTATION_0
        return display.rotation
    }

    private fun currentZoomState(): ZoomState? = boundCamera?.cameraInfo?.zoomState?.value

    private fun registerDisplayListener() {
        if (displayListenerRegistered) return
        val manager = displayManager
        if (manager == null) {
            Log.w(TAG, "No display service available; target rotation is only applied at bind time")
            return
        }
        manager.registerDisplayListener(displayListener, displayHandler)
        displayListenerRegistered = true
    }

    private fun unregisterDisplayListener() {
        if (!displayListenerRegistered) return
        displayManager?.unregisterDisplayListener(displayListener)
        displayListenerRegistered = false
    }

    /**
     * Runs a CameraX call on the main executor.
     *
     * CameraX asserts main-thread access for binding, unbinding and hardware control, while our
     * callers are often coroutines on a background dispatcher. Hopping through the executor keeps
     * that contract without pulling in a main dispatcher dependency.
     */
    private suspend fun <T> onMainThread(action: () -> T): T =
        suspendCancellableCoroutine { continuation ->
            mainExecutor.execute {
                try {
                    continuation.resume(action())
                } catch (throwable: Throwable) {
                    continuation.resumeWithException(throwable)
                }
            }
        }

    private companion object {
        const val TAG = "CameraSession"
    }
}
