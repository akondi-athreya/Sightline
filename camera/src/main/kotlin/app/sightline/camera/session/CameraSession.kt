package app.sightline.camera.session

import android.content.Context
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.util.Size
import android.view.Surface
import android.hardware.camera2.CameraCharacteristics
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.Camera
import androidx.camera.core.CameraInfo
import androidx.camera.core.CameraInfoUnavailableException
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.core.ZoomState
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LiveData
import androidx.lifecycle.Observer
import app.sightline.camera.analysis.AnalysisController
import app.sightline.camera.analysis.AnalysisFrame
import app.sightline.camera.capabilities.CameraCapabilities
import app.sightline.camera.probe.CameraProbe
import app.sightline.camera.probe.LensCapabilities
import app.sightline.trace.Trace
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.util.Locale
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executor
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.abs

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
 * Threading:
 *  - Every call that touches the binding, the hardware, the [LifecycleOwner]'s observer list or the
 *    display listener is executed on the main thread. That is a CameraX requirement for the binding
 *    and a `LifecycleRegistry` requirement for observer add/remove.
 *  - [start], [switchLens], [setLensFacing] and [setZoomRatio] may be called from any dispatcher;
 *    they suspend and hop onto the main thread instead of blocking it. The camera2 probe and the
 *    JPEG work stay off the main thread ([Dispatchers.IO]).
 *  - [stop] may be called from any thread, including a background coroutine cleaning up. Its state
 *    changes happen synchronously on the calling thread under [stateLock], and the CameraX teardown
 *    (unbind, observer removal, display-listener unregistration) is marshalled onto the main thread:
 *    executed inline when the caller is already on it, posted otherwise. It never throws
 *    `IllegalStateException` for being off the main thread.
 *
 * Concurrency model: every mutable field is either `@Volatile` or guarded by [stateLock], so a UI
 * read on any thread sees a whole value rather than a half-published one. Transitions ([start],
 * [switchLens]) are mutually exclusive through [transitionInFlight], and every teardown bumps
 * [generation]. A transition captures the generation it started under and re-checks it after every
 * suspension point; a mismatch means a teardown happened in the meantime, and the transition
 * releases whatever it obtained instead of publishing it. That is what stops a destroyed screen from
 * holding the camera: ON_DESTROY bumps the generation, so an in-flight [start] can no longer re-bind
 * or re-arm the session.
 *
 * Known limitation, stated openly: [stop] cannot shut down the main executor. That executor is the
 * process main looper, owned by the platform and shared with the rest of the app; shutting it down
 * would kill the UI. What [stop] does release is the camera binding, the provider, the use cases and
 * every reference that keeps the sensor open, and it cancels the pending work it owns by
 * invalidating the generation.
 *
 * Analysis: the session binds a third use case, [ImageAnalysis], so the coach can actually see the
 * scene through [setAnalyzer]. It is configured at 640x480 with
 * `STRATEGY_KEEP_ONLY_LATEST` - a full-resolution analyser is how a phone overheats, and a blocking
 * strategy is how the preview stutters - and it is driven by [AnalysisController] on its own
 * single-thread executor, never on the camera's executor and never on main.
 *
 * That third use case is not free on every device. camera2 LIMITED hardware can run preview plus a
 * still capture but not a third concurrent surface, so a bind of all three can be rejected. That is
 * handled as a degraded mode rather than a failure: the session unbinds and retries with preview
 * plus capture, [analysisAvailable] stays false for the life of that binding, and the app keeps
 * taking photos on a device that cannot coach. The coach renders nothing when the flag is false.
 *
 * The analysis thread participates in the same lifecycle as the binding: it is created with a
 * successful bind, its use case follows the display rotation like the other two, it is stopped and
 * its thread shut down by [teardown], and it is cleared under [stateLock] so a teardown can never
 * leave a live analyser behind a cleared binding.
 */
class CameraSession(
    private val context: Context,
    host: LifecycleOwner,
    private val previewView: PreviewView,
    initialLensFacing: Int = CameraSelector.LENS_FACING_BACK,
) {

    private val mainExecutor: Executor = ContextCompat.getMainExecutor(context)
    private val displayManager: DisplayManager? = context.getSystemService(DisplayManager::class.java)
    private val displayHandler: Handler = Handler(Looper.getMainLooper())

    /**
     * Guards [generation] and [transitionInFlight], and is the publication barrier for the group of
     * fields written by [teardown]: a reader that takes this lock never sees half a teardown.
     */
    private val stateLock: Any = Any()

    private val mutableCapabilities = MutableStateFlow<CameraCapabilities?>(null)

    /**
     * Capabilities of the lens currently bound, or null before the first successful [start] and
     * after [stop]. Exposed as a flow so the UI can hide pro controls that the lens cannot honour
     * without polling, and so a lens switch immediately re-gates the controls.
     */
    val capabilities: StateFlow<CameraCapabilities?> = mutableCapabilities.asStateFlow()

    @Volatile
    private var cameraProvider: ProcessCameraProvider? = null

    @Volatile
    private var boundCamera: Camera? = null

    @Volatile
    private var previewUseCase: Preview? = null

    @Volatile
    private var imageCaptureUseCase: ImageCapture? = null

    /**
     * The bound analysis use case, or null while stopped and on a device that could not bind it.
     *
     * Kept so [applyTargetRotation] can keep its target rotation in step with the display: the
     * rotation a delivered frame reports is derived from it, so a stale value means the detector
     * starts seeing sideways frames the moment the user turns the phone.
     */
    @Volatile
    private var imageAnalysisUseCase: ImageAnalysis? = null

    /**
     * The frame pipeline for the bound analysis use case, or null when analysis is unavailable.
     *
     * Owns the dedicated analysis thread, which is why it is created per bind and shut down by
     * [teardown] instead of being reused: a rebind must never inherit a thread whose use case has
     * just been unbound.
     */
    @Volatile
    private var analysisController: AnalysisController? = null

    /**
     * The coach's consumer, held on the session rather than only inside the pipeline.
     *
     * This is what makes [setAnalyzer] safe before [start]: the subscription is stored here and
     * handed to the pipeline the moment one is created, so a caller never has to sequence its
     * subscription against the camera lifecycle.
     */
    @Volatile
    private var pendingAnalyzer: ((AnalysisFrame) -> Unit)? = null

    /** See [lensReachOf]. */
    @Volatile
    var lensReach: Float? = null
        private set

    /** See [sharesSensorClock]. */
    @Volatile
    var picturesUseSensorClock: Boolean = false
        private set

    private val mutableAnalysisAvailable = MutableStateFlow(false)

    /**
     * True while the bound camera is delivering analysis frames.
     *
     * False before the first [start], after [stop], and - importantly - for the whole lifetime of a
     * binding on a device that cannot run three use cases at once. The coach observes this and
     * renders nothing rather than waiting for frames that will never arrive.
     */
    val analysisAvailable: StateFlow<Boolean> = mutableAnalysisAvailable.asStateFlow()

    @Volatile
    private var lensFacing: Int = initialLensFacing

    /** Brightness by hand. */
    val light: CameraLight = CameraLight({ boundCamera }, previewView)

    private var wideLens: WideLens? = null
    private var mainReach: Float? = null

    /** False once a phone refused the camera we preferred over its usual back one. */
    private var mayChooseMain: Boolean = true

    @Volatile
    private var wide: Boolean = false

    /** True while the wide lens is in use instead of the main one. */
    val isWide: Boolean get() = wide && lensFacing == CameraSelector.LENS_FACING_BACK

    /**
     * The zoom of the phone's separate wide lens compared with the main one, such as 0.6. Null when
     * there is none, or when the main camera reaches it by zooming out.
     */
    val wideRatio: Float?
        get() = wideLens?.ratio?.takeIf { lensFacing == CameraSelector.LENS_FACING_BACK && (wide || (zoomRange?.start ?: 1f) > 0.95f) }

    @Volatile
    private var running: Boolean = false

    /** Set once and never cleared: the host has been destroyed for good. */
    @Volatile
    private var destroyed: Boolean = false

    /**
     * Probe result, cached for the lifetime of this session.
     *
     * Enumerating camera2 characteristics for every lens is expensive (tens of milliseconds and
     * several binder round trips on a multi-lens device) and the answer cannot change while the
     * process lives, so it is resolved once on [Dispatchers.IO] and reused by every rebind and lens
     * switch.
     */
    @Volatile
    private var cachedLenses: List<LensCapabilities>? = null

    /** Bumped by every teardown; a transition that sees a different value must abort. */
    private var generation: Long = 0L

    /** True while [start] or [setLensFacing] is in flight. Guarded by [stateLock]. */
    private var transitionInFlight: Boolean = false

    /**
     * Main-thread confined, which is what makes the check-then-set in [registerDisplayListener]
     * atomic: the display listener is registered and unregistered only from main.
     */
    private var displayListenerRegistered: Boolean = false

    /** Lens currently requested; may differ from the bound lens while a switch is in flight. */
    val activeLensFacing: Int
        get() = lensFacing

    /**
     * True when the probe found a lens on the other side of the device.
     *
     * Read from the cached probe result, not from the bound lens's capability report: the report
     * describes one lens at a time, so "is there another one" is a question only this class can
     * answer. The viewfinder draws its flip affordance from this value instead of a hardcoded
     * `true`, which put a button on every single-camera device and on every device whose front
     * camera exists but cannot be bound - a button whose only possible outcome was a stopped
     * session, a black preview and a shutter that failed on every press.
     *
     * False until the probe has run (before the first bind), which is the honest answer at that
     * point: nothing has enumerated a second lens yet.
     */
    val canFlipLens: Boolean
        get() {
            val lenses = cachedLenses ?: return false
            val other = if (lensFacing == CameraSelector.LENS_FACING_FRONT) {
                LENS_FACING_BACK_NAME
            } else {
                LENS_FACING_FRONT_NAME
            }
            return lenses.any { lens -> lens.lensFacing.contains(other, ignoreCase = true) }
        }

    /** True between a successful [start] and [stop]. */
    val isRunning: Boolean
        get() = running

    private val mutableZoomRatio = MutableStateFlow<Float?>(null)

    /**
     * The zoom ratio the LENS is actually at, or null while nothing is bound.
     *
     * This is CameraX's own `CameraInfo.zoomState`, observed rather than inferred, and that is the
     * whole point: the coach asks for a ratio and the session clamps it to the lens's range, so a
     * 4x device turns an 8x request into 4x, and a pinch may be applied a frame after it was made.
     * A readout driven from the request would therefore show a number the sensor never reached -
     * which is exactly the kind of small lie that makes a user distrust the whole control. The value
     * published here is the one the camera reports, so the readout can only be true.
     *
     * Null before the first successful [start] and after [stop]; a lens switch republishes it from
     * the newly bound camera.
     */
    val zoomRatio: StateFlow<Float?> = mutableZoomRatio.asStateFlow()

    /** The LiveData this session is observing, so it can be released after the camera is gone. */
    private var zoomLiveData: LiveData<ZoomState>? = null

    /** The observer attached to [zoomLiveData]. Main thread only. */
    private var zoomObserver: Observer<ZoomState>? = null

    /**
     * The last ratio this session wrote to the trace, so the log follows the steps a person can see
     * rather than every pointer event of a pinch.
     *
     * A pinch reports a ratio dozens of times a second and the coach re-issues `SetZoom` on the
     * frames it is still converging on. Logging each one would fill the ring buffer with the same
     * line and push the bind and the capture out of it - the exact failure mode the throttle rule
     * exists to prevent. 0.05 is below the smallest step the zoom chips offer, so no step the user
     * can select is ever suppressed, while the sub-percent jitter of a gesture is.
     */
    @Volatile
    private var lastLoggedZoomRatio: Float = -1f

    /**
     * True once a refused zoom has been written to the trace.
     *
     * Latched for the same reason [lastLoggedZoomRatio] is: a zoom that cannot be applied is
     * reported on every frame the coach asks for it, and a thousand identical refusals is a trace
     * nobody can read. Cleared by the next successful application, so a refusal after a recovery is
     * still reported.
     */
    @Volatile
    private var zoomRefusalLogged: Boolean = false

    /**
     * The bound capture use case, or null while stopped.
     *
     * Handed to [CaptureController] through a provider lambda so a capture always uses the use case
     * that is bound at that moment rather than one captured at construction time. Every field this
     * getter reads is `@Volatile`, so a caller on any thread sees either a fully published use case
     * or null - never a stale non-null reference from a binding that has since been torn down.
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

    /** Made on first use, which is on the main thread; a session may be built on any thread. */
    private val lifecycleOwner by lazy(LazyThreadSafetyMode.NONE) { PatientLifecycle(host) }

    private val lifecycleObserver: DefaultLifecycleObserver = object : DefaultLifecycleObserver {
        override fun onDestroy(owner: LifecycleOwner) {
            // The host is going away for good: release the sensor now instead of waiting for GC,
            // otherwise a recreated activity can find the camera still held by the old instance.
            // `destroyed` is set first so that a start() suspended in obtainCameraProvider or in the
            // probe sees it on resume and releases what it obtained instead of re-binding. Without
            // that flag the re-bind would re-add this observer to an already-DESTROYED registry,
            // which dispatches nothing, and the sensor would be held until process death.
            destroyed = true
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
            //
            // Only the display this viewfinder is actually attached to matters: an external monitor
            // being rotated is not our rotation, and recomputing for it would be churn on a
            // perfectly good binding. Delivered on the main looper, so reading previewView.display
            // here is legal.
            val viewDisplay = previewView.display ?: return
            if (viewDisplay.displayId != displayId) return
            applyTargetRotation()
        }
    }

    /** Stops for good; call it on the main thread. This session can't be started again. */
    fun close() {
        stop()
        lifecycleOwner.close()
    }

    /** Opens the camera afresh, for when it has stopped answering. */
    suspend fun restart() {
        Trace.warn(Trace.AREA_CAMERA, "session.restart")
        stop()
        start()
    }

    /**
     * Quarter turns clockwise the phone is held at, compared with its screen. Photos taken from now
     * on are upright for a phone held that way; the preview and the loop don't change. Main thread.
     */
    var photoTurns: Int = 0
        set(value) {
            field = value
            imageCaptureUseCase?.targetRotation = photoRotation(currentDisplayRotation())
        }

    /** Quarter turns of the screen itself. Main thread. */
    val displayTurns: Int get() = currentDisplayRotation()

    private fun photoRotation(display: Int): Int = Math.floorMod(display - photoTurns, 4)

    /** The flash setting; it survives a restart and a change of camera. */
    @Volatile
    var flashMode: Int = ImageCapture.FLASH_MODE_OFF
        set(value) {
            field = value
            imageCaptureUseCase?.flashMode = value
        }

    /** Keeps the camera open until [pictureIsIn], even if the app leaves the screen meanwhile. */
    fun pictureIsComing() = lifecycleOwner.hold()

    fun pictureIsIn() = lifecycleOwner.release()

    /**
     * Binds preview and capture to the host lifecycle.
     *
     * Suspends until the provider is ready and the binding is in place, because callers (and the
     * UI) need [capabilities] to be resolved before they render controls. Failures are logged and
     * leave [capabilities] null rather than throwing: a camera that cannot open is a state the
     * screen must survive, not an exception it must catch.
     *
     * Calling it twice is a no-op: the second call returns immediately whether the first is still in
     * flight (the transition guard) or has completed ([isRunning]). Calling it on a session whose
     * host has been destroyed is a no-op too, and so is a call that resumes after the host was
     * destroyed mid-suspension - it releases whatever it obtained instead of binding.
     */
    suspend fun start() {
        // The first line of every session, and the one that names the thing a developer would
        // otherwise have to ask about: which lens the screen asked for.
        Trace.info(Trace.AREA_CAMERA, "bind.requested", "facing=" + facingName(lensFacing))
        val attempt = tryBeginTransition(forStart = true)
        if (attempt == null) {
            // A start while one is in flight, or while the session is already running, is a no-op
            // by design. It is still worth one line: "the screen asked to bind twice" is a fact
            // about the screen, and it is invisible everywhere else.
            Trace.info(
                Trace.AREA_CAMERA,
                "bind.skipped",
                "already running or a transition is in flight",
            )
            return
        }
        try {
            bindLocked(attempt)
        } finally {
            endTransition()
        }
    }

    /**
     * Releases the camera and everything this instance holds.
     *
     * Idempotent and safe to call from any thread. The state this instance publishes is cleared
     * synchronously on the calling thread, and the CameraX teardown - unbind, display-listener
     * unregistration, lifecycle-observer removal - is marshalled onto the main thread, executing
     * inline when the caller is already there and posting otherwise. Nothing can bind again in the
     * window before the posted teardown runs, because the generation has already been bumped, so
     * any in-flight [start] or [setLensFacing] aborts on its next check.
     */
    fun stop() {
        teardown()
    }

    /**
     * Switches between the front and back lens.
     *
     * Returns false when the requested lens does not exist or cannot be bound. On failure the
     * session is left in a clean, fully stopped state: the use cases, the bound camera and the
     * provider are released, [capabilities] is null and [isRunning] is false, so the caller must
     * call [start] again. The previously bound lens is *not* still in use - a failed rebind has
     * already unbound it, and pretending otherwise is what leaves a shutter button that always
     * fails. A device with only one camera is the normal case, not an error.
     */
    suspend fun switchLens(): Boolean {
        val next = if (lensFacing == CameraSelector.LENS_FACING_FRONT) {
            CameraSelector.LENS_FACING_BACK
        } else {
            CameraSelector.LENS_FACING_FRONT
        }
        return setLensFacing(next)
    }

    /** Changes between the main back lens and the wide one; false, on the main lens, when it can't. */
    suspend fun setWide(on: Boolean): Boolean {
        if (on == isWide && running) return true
        if (on && wideLens == null) return false
        val attempt = tryBeginTransition(forStart = false) ?: return false
        try {
            wide = on
            if (bindLocked(attempt)) return true
            wide = false
            if (on) {
                // Listed, but not for us: never offer it again, and go on with the main lens.
                Trace.warn(Trace.AREA_CAMERA, "lens.wide.failed", "back to the main lens")
                wideLens = null
            }
        } finally {
            endTransition()
        }
        start()
        return false
    }

    /**
     * Rebinds to the requested lens, using `CameraSelector.LENS_FACING_BACK` or
     * `CameraSelector.LENS_FACING_FRONT`.
     *
     * Rebinding rather than using `CameraControl`'s zoom-only tricks keeps preview and capture in
     * sync and re-resolves [capabilities] for the new lens, which is the point of exposing them.
     *
     * Returns false when the session is not running, when [facing] is not one of the two supported
     * constants, or when the rebind fails - in which case the session is left fully stopped, exactly
     * as [switchLens] documents. When the requested lens is already bound and running this is a
     * no-op that returns true.
     */
    suspend fun setLensFacing(facing: Int): Boolean {
        Trace.info(
            Trace.AREA_CAMERA,
            "lens.switch.requested",
            "from=" + facingName(lensFacing) + " to=" + facingName(facing),
        )
        if (facing != CameraSelector.LENS_FACING_BACK && facing != CameraSelector.LENS_FACING_FRONT) {
            Log.w(TAG, "Rejected lens facing $facing: only LENS_FACING_BACK and LENS_FACING_FRONT are supported")
            Trace.warn(Trace.AREA_CAMERA, "lens.switch.refused", "unsupported facing=" + facing)
            return false
        }
        if (facing == lensFacing && running) {
            Trace.info(
                Trace.AREA_CAMERA,
                "lens.switch.noop",
                "facing=" + facingName(facing) + " is already bound",
            )
            return true
        }

        val previous = lensFacing
        val attempt = tryBeginTransition(forStart = false)
        if (attempt == null) {
            Trace.warn(
                Trace.AREA_CAMERA,
                "lens.switch.refused",
                "no transition slot: the session is not running, or another switch is in flight",
            )
            return false
        }
        try {
            lensFacing = facing
            wide = false
            if (bindLocked(attempt)) {
                Trace.info(Trace.AREA_CAMERA, "lens.switched", "facing=" + facingName(facing))
                return true
            }

            // The failed rebind has already unbound and cleared everything (bindLocked resets to a
            // stopped state). Restore the lens preference so a later start() retries the lens that
            // was working, rather than the one that just failed.
            synchronized(stateLock) {
                if (!destroyed) lensFacing = previous
            }
            // The session is fully stopped now, which is the state the viewfinder has to render as
            // the retry panel. Saying so explicitly is what stops "the flip did nothing" from being
            // indistinguishable from "the flip worked but the preview is black".
            Trace.warn(
                Trace.AREA_CAMERA,
                "lens.switch.failed",
                "facing=" + facingName(facing) + " would not bind; the session is stopped",
            )
            return false
        } finally {
            endTransition()
        }
    }

    /**
     * Sets the zoom ratio, clamped to the range the device reports.
     *
     * Returns the ratio that was actually applied, or null when nothing is bound or the request was
     * rejected. Clamping here rather than in the UI matters because the usable range differs per
     * lens and per device, and an out-of-range request makes CameraX throw.
     */
    suspend fun setZoomRatio(requestedRatio: Float): Float? {
        val camera = boundCamera
        if (camera == null) {
            logZoomRefusal(requestedRatio, "no camera is bound")
            return null
        }
        val clamped = clampedZoomRatio(requestedRatio)
        if (clamped == null) {
            logZoomRefusal(requestedRatio, "the lens reports no usable zoom state")
            return null
        }
        return try {
            onMainThread { camera.cameraControl.setZoomRatio(clamped) }
            zoomRefusalLogged = false
            logZoomApplied(requestedRatio, clamped)
            clamped
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (throwable: Throwable) {
            // Synchronous failures (camera closed, use case gone) surface here. The returned future
            // is deliberately not awaited: zoom is a continuous gesture and blocking on each step
            // would make the pinch feel laggy.
            Log.w(TAG, "Could not apply zoom ratio $clamped", throwable)
            Trace.error(
                Trace.AREA_CAMERA,
                "zoom.failed",
                throwable,
                "requested=" + formatRatio(requestedRatio) + " clamped=" + formatRatio(clamped),
            )
            null
        }
    }

    /**
     * Applies a zoom ratio for a continuous gesture, without suspending.
     *
     * WHY this exists next to [setZoomRatio]: a pinch reports a new ratio on every pointer event,
     * dozens of times a second, and a suspend function per event makes the gesture pay a dispatch
     * per frame for an answer nobody reads - the gesture already knows the ratio it asked for, and
     * [zoomRatio] is where the truth about what was applied is published. So the fire-and-forget
     * path hops to the main thread (inline when already there) and lets the camera's own zoom state
     * do the reporting.
     *
     * The clamp is the same clamp: [clampedZoomRatio] is shared with [setZoomRatio], so the two
     * paths cannot disagree about what a lens may be asked for.
     *
     * @param requestedRatio the ratio to apply. Out-of-range values are clamped to the bound lens;
     *   NaN and a lens that is not bound are ignored.
     */
    fun applyGestureZoom(requestedRatio: Float) {
        val camera = boundCamera ?: return
        val clamped = clampedZoomRatio(requestedRatio) ?: return
        runOnMain {
            try {
                camera.cameraControl.setZoomRatio(clamped)
                logZoomApplied(requestedRatio, clamped)
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (throwable: Throwable) {
                // A gesture step that could not be applied is not worth interrupting the pinch for:
                // the next pointer event asks again, and the published zoom state stays truthful.
                Log.w(TAG, "Could not apply gesture zoom ratio $clamped", throwable)
                Trace.error(
                    Trace.AREA_CAMERA,
                    "zoom.failed",
                    throwable,
                    "gesture requested=" + formatRatio(requestedRatio),
                )
            }
        }
    }

    /**
     * The requested ratio clamped into the bound lens's usable range, or null when it cannot be
     * applied at all.
     *
     * One implementation for both zoom paths, so a gesture and the coach are held to the same
     * limits. Returns null for NaN, for no bound camera, for no zoom state, and for a device that
     * reports an inverted range.
     */
    private fun clampedZoomRatio(requestedRatio: Float): Float? {
        val zoomState = currentZoomState() ?: return null
        return zoomTheLensHas(requestedRatio, zoomState.minZoomRatio, zoomState.maxZoomRatio)
    }

    /**
     * Starts publishing the bound camera's applied zoom ratio. Main thread only.
     *
     * A rebind replaces the camera and therefore its `zoomState` LiveData, so the previous observer
     * is always released first: leaving it attached would keep the old camera's LiveData alive and
     * publish a dead lens's ratio over the live one.
     */
    private fun attachZoomObserver() {
        detachZoomObserver()
        val camera = boundCamera ?: return
        val liveData = camera.cameraInfo.zoomState
        val observer = Observer<ZoomState> { state ->
            val applied = state.zoomRatio
            if (!applied.isNaN() && applied > 0f) {
                mutableZoomRatio.value = applied
            }
        }
        zoomObserver = observer
        zoomLiveData = liveData
        try {
            liveData.observeForever(observer)
        } catch (throwable: Throwable) {
            // A camera that will not report its zoom is not a reason to fail the binding: the
            // readout falls back to the requested ratio and the preview still works.
            zoomObserver = null
            zoomLiveData = null
            Log.w(TAG, "Could not observe the camera's zoom state", throwable)
            Trace.error(Trace.AREA_CAMERA, "zoom.observe-failed", throwable)
        }
    }

    /**
     * Stops publishing the applied zoom ratio. Main thread only.
     *
     * The LiveData is held separately from [boundCamera] because a teardown clears the camera
     * before the release runs, and an observer left attached to a dead LiveData is a leak.
     */
    private fun detachZoomObserver() {
        val observer = zoomObserver
        val liveData = zoomLiveData
        zoomObserver = null
        zoomLiveData = null
        if (observer == null || liveData == null) return
        try {
            liveData.removeObserver(observer)
        } catch (throwable: Throwable) {
            Log.w(TAG, "Could not stop observing the camera's zoom state", throwable)
            Trace.error(Trace.AREA_CAMERA, "zoom.unobserve-failed", throwable)
        }
    }

    /**
     * Subscribes the coach to the analysis pipeline, or detaches it with null.
     *
     * Safe to call at any time: before [start], between binds, and after [stop]. The consumer is
     * stored on the session and pushed into the pipeline whenever a binding creates one, so the
     * coach does not have to race the camera lifecycle - it is created before the viewfinder starts
     * and it survives a lens switch, which rebinds the pipeline underneath it.
     *
     * The consumer is invoked on the dedicated analysis thread with a frame the caller owns; it
     * must not touch views directly. A consumer that throws is logged and skipped, not propagated
     * into CameraX's pipeline.
     *
     * @param analyzer the frame consumer, or null to detach.
     */
    fun setAnalyzer(analyzer: ((AnalysisFrame) -> Unit)?) {
        pendingAnalyzer = analyzer
        analysisController?.setAnalyzer(analyzer)
    }

    /**
     * Claims the transition slot, or returns null when this call must not proceed.
     *
     * Refused when the host is destroyed and when another transition is in flight - that second
     * check is what makes concurrent [start] calls, concurrent lens switches and a [stop]/[start]
     * race impossible rather than merely unlikely. The returned value is the generation the caller
     * must still hold at every later check; see [isCurrent].
     *
     * @param forStart true for [start], which is a no-op while the session is already running; false
     *   for a lens switch, which is refused while the session is *not* running because there is no
     *   binding to switch.
     */
    private fun tryBeginTransition(forStart: Boolean): Long? = synchronized(stateLock) {
        if (destroyed || transitionInFlight) return null
        if (forStart && running) return null
        if (!forStart && !running) return null
        transitionInFlight = true
        generation
    }

    private fun endTransition() {
        synchronized(stateLock) { transitionInFlight = false }
    }

    /** True when no teardown has happened since [attempt] was captured and the host is alive. */
    private fun isCurrent(attempt: Long): Boolean = synchronized(stateLock) {
        !destroyed && generation == attempt
    }

    /**
     * Obtains the provider if needed, binds the use cases and arms the session.
     *
     * The caller must hold the transition slot for [attempt]. Every suspension point is followed by
     * an [isCurrent] check: if a teardown intervened, this returns false having released whatever it
     * obtained, so a destroyed screen cannot end up holding the camera.
     */
    private suspend fun bindLocked(attempt: Long): Boolean {
        if (!isCurrent(attempt)) return false

        val existing = cameraProvider
        val provider = existing ?: try {
            obtainCameraProvider()
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (throwable: Throwable) {
            Log.w(TAG, "Could not obtain the CameraX provider", throwable)
            Trace.error(Trace.AREA_CAMERA, "bind.failed", throwable, "stage=provider")
            return false
        }

        // Suspension point 1 (obtainCameraProvider). A stop() or ON_DESTROY may have run while we
        // were waiting for the provider future.
        if (!isCurrent(attempt)) {
            // Only release a provider we just acquired; the cached one is still owned by whoever
            // is binding now.
            if (existing == null) releaseProviderBinding(provider)
            return false
        }
        cameraProvider = provider

        when (bindUseCases(provider, attempt)) {
            BindResult.BOUND -> Unit
            BindResult.ABORTED -> return false
            BindResult.OWNER_GONE -> {
                // The host died before we could bind to it. Record that permanently so no later
                // call tries again, and give the provider back.
                Trace.warn(Trace.AREA_CAMERA, "bind.aborted", "stage=lifecycle; the host was destroyed")
                destroyed = true
                teardown(providerToRelease = provider)
                return false
            }
            BindResult.FAILED -> {
                Trace.warn(
                    Trace.AREA_CAMERA,
                    "bind.aborted",
                    "stage=use-cases; the session is left stopped",
                )
                teardown(providerToRelease = provider)
                return false
            }
        }

        return try {
            armAndPublish(provider, attempt)
        } catch (cancellation: CancellationException) {
            // Cancelled between the bind and the arming: without this the use cases would stay
            // bound with no observer to ever tear them down.
            teardown(providerToRelease = provider)
            throw cancellation
        }
    }

    /**
     * Adds the lifecycle observer, registers the display listener and publishes [running].
     *
     * Everything here happens after a successful bind, so any failure or cancellation must be
     * compensated by the caller, which is why this returns a plain Boolean and leaves the releasing
     * to [bindLocked].
     */
    private suspend fun armAndPublish(provider: ProcessCameraProvider, attempt: Long): Boolean {
        val armed = onMainThread {
            if (lifecycleOwner.lifecycle.currentState == Lifecycle.State.DESTROYED) {
                ArmResult.OWNER_DESTROYED
            } else {
                lifecycleOwner.lifecycle.addObserver(lifecycleObserver)
                registerDisplayListener()
                // The camera is bound and about to be published as running, so its zoom state can
                // be observed from here: attaching earlier would watch a camera that may still be
                // refused by the lifecycle.
                attachZoomObserver()
                ArmResult.ARMED
            }
        }
        if (armed == ArmResult.OWNER_DESTROYED) {
            // The host is already gone, so no ON_DESTROY will ever reach the observer we just
            // declined to add. Treat this as the destruction it is.
            destroyed = true
            teardown(providerToRelease = provider)
            return false
        }

        // Final publication. ON_DESTROY can fire between addObserver and here (it dispatches on the
        // main thread, which we are not on), so the flag is only raised while holding the lock that
        // the teardown path bumps.
        val active = synchronized(stateLock) {
            if (!destroyed && generation == attempt) {
                running = true
                true
            } else {
                false
            }
        }
        if (!active) {
            releaseProviderBinding(provider)
            return false
        }
        return true
    }

    /**
     * Builds and binds the use cases for [lensFacing], then resolves capabilities.
     *
     * Unbinding first is intentional: rebinding with a different selector while use cases are still
     * attached leaves the old camera open on some devices.
     *
     * Returns [BindResult.FAILED] when the lens cannot be bound - in which case the caller tears the
     * whole session down, because a partially applied binding is worse than no binding - and
     * [BindResult.ABORTED] when a teardown intervened, in which case this function has already
     * released the binding it made. A [CancellationException] at either suspension point is also
     * compensated here before it propagates, so every `bindToLifecycle` has a matching unbind on
     * every exit path, including cancellation.
     */
    private suspend fun bindUseCases(provider: ProcessCameraProvider, attempt: Long): BindResult {
        val facing = lensFacing
        var chosenMain: CameraSelector? = null
        val selector = try {
            if (facing == CameraSelector.LENS_FACING_BACK && !wide) {
                val backs = WideLens.find(provider)
                wideLens = backs.wide
                if (mayChooseMain) chosenMain = backs.main
            }
            wideLens?.takeIf { wide && facing == CameraSelector.LENS_FACING_BACK }?.selector()
                ?: chosenMain
                ?: CameraSelector.Builder().requireLensFacing(facing).build()
        } catch (illegalArgument: IllegalArgumentException) {
            Log.w(TAG, "Invalid camera selector for lens facing $facing", illegalArgument)
            Trace.error(
                Trace.AREA_CAMERA,
                "bind.failed",
                illegalArgument,
                "stage=selector facing=" + facingName(facing),
            )
            return BindResult.FAILED
        }

        // One shape for all three, so that a place in one picture is the same place in the others.
        val preview = Preview.Builder().setResolutionSelector(fourByThree()).build()
        val imageCapture = ImageCapture.Builder()
            .setResolutionSelector(fourByThree())
            .setJpegQuality(JPEG_QUALITY)
            .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
            .setFlashMode(flashMode)
            .build()
        val imageAnalysis = buildImageAnalysis()
        preview.setSurfaceProvider(previewView.surfaceProvider)

        val mainBind = try {
            onMainThread {
                bindOnMainThread(provider, selector, preview, imageCapture, imageAnalysis)
            }
        } catch (cancellation: CancellationException) {
            // Cancelled at the bind hop. The bind may already have run on the main thread even
            // though this coroutine will never see its result (resuming a cancelled continuation is
            // a no-op), so the binding has to be given back here - otherwise the sensor stays open
            // with no owner and no observer to close it.
            teardown(providerToRelease = provider)
            throw cancellation
        } catch (illegalArgument: IllegalArgumentException) {
            Log.w(TAG, "Could not bind the camera to the lifecycle", illegalArgument)
            Trace.error(
                Trace.AREA_CAMERA,
                "bind.failed",
                illegalArgument,
                "stage=bind facing=" + facingName(facing) + " chosen=" + (chosenMain != null),
            )
            if (chosenMain != null) {
                mayChooseMain = false
                return bindUseCases(provider, attempt)
            }
            return BindResult.FAILED
        } catch (illegalState: IllegalStateException) {
            Log.w(TAG, "CameraX rejected the binding because it is already in use", illegalState)
            Trace.error(
                Trace.AREA_CAMERA,
                "bind.failed",
                illegalState,
                "stage=bind facing=" + facingName(facing) + "; the camera is already in use",
            )
            return BindResult.FAILED
        }

        if (mainBind.ownerDestroyed) return BindResult.OWNER_GONE
        val camera = mainBind.camera ?: return BindResult.FAILED

        // The bind itself is synchronous on main, but a teardown could have been queued behind it.
        if (!isCurrent(attempt)) {
            releaseProviderBinding(provider)
            return BindResult.ABORTED
        }

        val resolved = try {
            resolveCapabilities(camera.cameraInfo, mainBind.exposureSteps)
        } catch (cancellation: CancellationException) {
            // Cancelled while the probe was running: the binding exists but nobody will ever arm it,
            // so give it back instead of leaving the sensor held by a caller that has gone away.
            teardown(providerToRelease = provider)
            throw cancellation
        }

        // Suspension point 2 (the probe runs on Dispatchers.IO).
        if (!isCurrent(attempt)) {
            releaseProviderBinding(provider)
            return BindResult.ABORTED
        }

        var controllerToShutdown: AnalysisController? = null
        val published = synchronized(stateLock) {
            if (destroyed || generation != attempt) {
                false
            } else {
                previewUseCase = preview
                imageCaptureUseCase = imageCapture
                boundCamera = camera
                val reach = lensReachOf(camera.cameraInfo)
                if (!isWide) mainReach = reach
                lensReach = if (isWide) wideLens?.ratio?.let { mainReach?.times(it) } else reach
                picturesUseSensorClock = sharesSensorClock(camera.cameraInfo)
                // The pipeline is built here, inside the lock, so it can never be published behind
                // a teardown that has already cleared the binding: either this block wins and the
                // controller is visible to setAnalyzer and to teardown, or the generation check
                // above refuses and no analysis thread is ever started.
                val analysis = mainBind.imageAnalysis
                if (analysis != null) {
                    val controller = AnalysisController(analysis, mainBind.sensorOrientation)
                    controller.setAnalyzer(pendingAnalyzer)
                    // A rebind - a lens switch - does not go through teardown(), so the controller
                    // it replaces would otherwise be overwritten and left running: one leaked
                    // daemon analysis thread, executor and use case per flip, and two threads that
                    // can both deliver a frame into a presenter documented as single-writer.
                    // Taken out of the field here, under the lock; shut down below, outside it.
                    controllerToShutdown = analysisController
                    analysisController = controller
                    imageAnalysisUseCase = analysis
                } else {
                    controllerToShutdown = analysisController
                    analysisController = null
                    imageAnalysisUseCase = null
                }
                mutableAnalysisAvailable.value = analysis != null
                // Published inside the lock so a concurrent stop() cannot leave a stale non-null
                // capability set behind a cleared binding.
                mutableCapabilities.value = resolved
                true
            }
        }
        // Graceful shutdown, outside stateLock: the in-flight frame must never need the lock this
        // binding holds, and at most that one frame finishes and closes its own ImageProxy.
        controllerToShutdown?.shutdown()
        if (!published) {
            releaseProviderBinding(provider)
            return BindResult.ABORTED
        }
        // Everything the developer would otherwise have to ask about, in one line: which lens,
        // which hardware level (the gate every manual control passes), the zoom range the UI is
        // allowed to offer, and whether the third use case survived the bind at all.
        Trace.info(
            Trace.AREA_CAMERA,
            "bind.bound",
            "facing=" + facingName(facing) +
                " level=" + (resolved?.hardwareLevel ?: "unknown") +
                " zoom=" + zoomRangeDescription(camera) +
                " analysis=" + (mainBind.imageAnalysis != null) +
                " sensor=" + mainBind.sensorOrientation + "deg",
        )
        if (mainBind.imageAnalysis != null) {
            Trace.info(
                Trace.AREA_CAMERA,
                "analysis.started",
                "target=" + ANALYSIS_RESOLUTION.width + "x" + ANALYSIS_RESOLUTION.height +
                    " sensor=" + mainBind.sensorOrientation + "deg",
            )
        }
        return BindResult.BOUND
    }

    /**
     * The part of the bind that must run on the main thread: the capability query, the rotation
     * assignment and the bind itself.
     *
     * Target rotation is assigned inline, before [ProcessCameraProvider.bindToLifecycle], rather
     * than posted afterwards. Posting left a window in which [start] had returned and the use cases
     * still carried their default `Surface.ROTATION_0`, so the first capture after a bind was
     * written sideways - the exact bug this class claims to prevent. Because the use-case fields are
     * published only after this returns, a caller can never obtain a use case whose rotation has not
     * been set yet.
     *
     * The display is read here, on the main thread, because `View.getDisplay()` is a main-thread
     * API.
     */
    private fun bindOnMainThread(
        provider: ProcessCameraProvider,
        selector: CameraSelector,
        preview: Preview,
        imageCapture: ImageCapture,
        imageAnalysis: ImageAnalysis,
    ): MainBind {
        // Refuse before touching the binding: bindToLifecycle on a DESTROYED owner throws, and a
        // bind that throws after unbindAll has already run would leave the previous lens dead.
        if (lifecycleOwner.lifecycle.currentState == Lifecycle.State.DESTROYED) {
            Trace.warn(Trace.AREA_CAMERA, "bind.aborted", "the lifecycle owner is DESTROYED")
            return MainBind(
                camera = null,
                exposureSteps = null,
                ownerDestroyed = true,
                imageAnalysis = null,
                sensorOrientation = 0,
            )
        }
        if (!hasCamera(provider, selector)) {
            // The single most useful line on a single-camera device: the flip was asked for and the
            // phone has no lens on that side. Nothing else in the app can say this.
            Trace.warn(
                Trace.AREA_CAMERA,
                "bind.no-camera",
                "facing=" + facingName(lensFacing) + "; this device has no lens on that side",
            )
            return MainBind(
                camera = null,
                exposureSteps = null,
                ownerDestroyed = false,
                imageAnalysis = null,
                sensorOrientation = 0,
            )
        }

        val rotation = currentDisplayRotation()
        preview.targetRotation = rotation
        imageCapture.targetRotation = photoRotation(rotation)
        // The analysis use case needs the rotation too. ImageProxy.imageInfo.rotationDegrees is
        // composed from this target rotation and the sensor orientation, so leaving it at
        // ROTATION_0 would hand the detector frames that claim to be upright in every orientation -
        // and the detector's boxes would then be mapped onto the preview at the wrong angle.
        imageAnalysis.targetRotation = rotation

        provider.unbindAll()
        val bound = bindThreeUseCases(provider, selector, preview, imageCapture, imageAnalysis)
        val camera = bound.camera
        return MainBind(
            camera = camera,
            exposureSteps = exposureCompensationSteps(camera.cameraInfo),
            ownerDestroyed = false,
            imageAnalysis = if (bound.analysisBound) imageAnalysis else null,
            // Only resolved when analysis is actually bound: the interop read is a binder call that
            // is not worth paying for on a device that will never analyse a frame.
            sensorOrientation = if (bound.analysisBound) {
                sensorOrientationOf(camera.cameraInfo)
            } else {
                0
            },
        )
    }

    /** The sensor's own shape: nothing it sees is thrown away before the app has looked at it. */
    private fun fourByThree(size: Size? = null): ResolutionSelector = ResolutionSelector.Builder()
        .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
        .apply {
            if (size != null) {
                setResolutionStrategy(ResolutionStrategy(size, ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER))
            }
        }
        .build()

    /**
     * Builds the analysis use case: keep-only-latest backpressure, a 640x480 target and a YUV plane.
     *
     * Why `STRATEGY_KEEP_ONLY_LATEST` and not the default: the default blocks the producer when the
     * analyser falls behind, and the analyser *will* fall behind because it runs a detector rather
     * than nothing. A blocked producer is a blocked camera pipeline, and the preview shares that
     * pipeline - the visible symptom is a stuttering viewfinder, not a slow coach. Keep-only-latest
     * drops superseded frames before they are ever delivered, so a slow analyser costs dropped
     * frames instead of a stuttering preview, and the coach always works on the freshest frame,
     * which is what a live guidance cue needs.
     *
     * Why 640x480: analysis buffers come out of the camera pipeline's memory pool, and a
     * full-resolution YUV frame per frame at 30fps is tens of megabytes a second of copy traffic.
     * That is the mechanism behind the phone getting hot and then throttling the camera. 640x480 is
     * ample for a scene-level cue (and for a luma histogram), and it keeps the per-frame copy in
     * [AnalysisController] small.
     *
     * Why YUV_420_888 explicitly: the Y plane of a YUV frame *is* the luma buffer this pipeline
     * wants, one byte per pixel with no conversion. It is also CameraX's default, and it is stated
     * here so that a future change of default - or a future `setOutputImageRotationEnabled` style
     * feature - cannot silently hand this pipeline an RGBA buffer whose first plane is not luma.
     *
     * `setTargetResolution` is deprecated in CameraX 1.7 in favour of `ResolutionSelector`; it is
     * used here because it states the requirement exactly and is still honoured in 1.7.0. Moving to
     * `ResolutionSelector` is a mechanical swap and changes nothing about this pipeline.
     */
    @Suppress("DEPRECATION")
    private fun buildImageAnalysis(): ImageAnalysis = ImageAnalysis.Builder()
        .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
        .setResolutionSelector(fourByThree(ANALYSIS_RESOLUTION))
        .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888)
        .build()

    /**
     * Binds preview, capture and analysis, falling back to preview plus capture when the device
     * refuses the three-use-case combination.
     *
     * Why the fallback exists: CameraX rejects a combination the device cannot run concurrently by
     * throwing [IllegalArgumentException] from `bindToLifecycle`, and that is a real device class -
     * camera2 LIMITED hardware can run preview plus one still capture, and the third surface exceeds
     * what its pipeline supports. Letting that reach the caller would mark the whole bind as failed,
     * so a phone that takes perfectly good photos would show no camera at all because it also cannot
     * coach. Degrading to two use cases and reporting analysis as unavailable is the honest outcome:
     * the shutter keeps working and the coach shows nothing.
     *
     * The failed attempt is unbound before the retry because a partially applied bind leaves the
     * camera open on some devices, which then refuses the second bind with "camera in use".
     *
     * Every other failure - notably [IllegalStateException] for a camera already in use - is not a
     * combination problem and is deliberately not caught here: the caller treats it as a failed bind
     * and tears the session down, which is what it already did for two use cases.
     */
    private fun bindThreeUseCases(
        provider: ProcessCameraProvider,
        selector: CameraSelector,
        preview: Preview,
        imageCapture: ImageCapture,
        imageAnalysis: ImageAnalysis,
    ): BoundUseCases {
        try {
            val camera = provider.bindToLifecycle(
                lifecycleOwner,
                selector,
                preview,
                imageCapture,
                imageAnalysis,
            )
            return BoundUseCases(camera = camera, analysisBound = true)
        } catch (illegalArgument: IllegalArgumentException) {
            Log.w(
                TAG,
                "Three use cases cannot be bound on this device; continuing with preview and " +
                    "capture, analysis unavailable",
                illegalArgument,
            )
            // Not an ERROR: this is a documented device class (camera2 LIMITED), and the app is
            // expected to keep taking photos on it. It is a WARN with the class name, so a coach
            // that shows nothing can be explained by the trace in one line.
            Trace.warn(
                Trace.AREA_CAMERA,
                "bind.degraded",
                illegalArgument.javaClass.name + ": " + (illegalArgument.message ?: "no message") +
                    "; analysis unavailable, preview and capture still bound",
            )
        }
        provider.unbindAll()
        val camera = provider.bindToLifecycle(lifecycleOwner, selector, preview, imageCapture)
        return BoundUseCases(camera = camera, analysisBound = false)
    }

    /**
     * Focal length as a share of the upright picture's width at 1x: how far the picture slides when
     * the phone turns. Null when the phone doesn't say.
     */
    @OptIn(ExperimentalCamera2Interop::class)
    private fun lensReachOf(cameraInfo: CameraInfo): Float? = try {
        val info = Camera2CameraInfo.from(cameraInfo)
        val focal = info.getCameraCharacteristic(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull()
        val sensor = info.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
        val side = if (sensor == null) 0f else minOf(sensor.width, sensor.height)
        if (focal == null || side <= 0f) null else (focal / side).takeIf { it in 0.3f..5f }
    } catch (_: IllegalArgumentException) {
        null
    }

    /** True when picture times count from boot like the motion sensor's, not from the last sleep. */
    @OptIn(ExperimentalCamera2Interop::class)
    private fun sharesSensorClock(cameraInfo: CameraInfo): Boolean = try {
        Camera2CameraInfo.from(cameraInfo).getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE) ==
            CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME
    } catch (_: IllegalArgumentException) {
        false
    }

    /**
     * The bound lens's sensor orientation in degrees, or 0 when it cannot be read.
     *
     * Why this is carried separately from `ImageProxy.imageInfo.rotationDegrees`: CameraX has
     * already composed the display rotation into that number, which is what a detector wants, but
     * FrameMapper has to reconstruct the whole composition - sensor angle, display rotation, lens
     * facing - to map a detection back onto the screen, and only camera2 interop exposes the raw
     * angle. On a non-camera2 backend the value is unavailable; 0 is then a stated unknown, not a
     * claim that the sensor is mounted straight.
     */
    @OptIn(ExperimentalCamera2Interop::class)
    private fun sensorOrientationOf(cameraInfo: CameraInfo): Int = try {
        // Camera2CameraInfo exposes the raw characteristics, not a sensorOrientation property.
        Camera2CameraInfo.from(cameraInfo)
            .getCameraCharacteristic(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0
    } catch (illegalArgument: IllegalArgumentException) {
        Log.w(
            TAG,
            "Sensor orientation unavailable for the bound camera; analysis frames report 0",
            illegalArgument,
        )
        Trace.warn(
            Trace.AREA_CAMERA,
            "sensor.orientation-unavailable",
            illegalArgument.javaClass.name + ": " + (illegalArgument.message ?: "no message") +
                "; frames will report 0deg",
        )
        0
    }

    private fun hasCamera(provider: ProcessCameraProvider, selector: CameraSelector): Boolean = try {
        provider.hasCamera(selector)
    } catch (cameraInfoUnavailable: CameraInfoUnavailableException) {
        Log.w(TAG, "Camera info unavailable for lens facing $lensFacing", cameraInfoUnavailable)
        Trace.warn(
            Trace.AREA_CAMERA,
            "bind.no-camera",
            cameraInfoUnavailable.javaClass.name + " for facing=" + facingName(lensFacing),
        )
        false
    } catch (illegalArgument: IllegalArgumentException) {
        Log.w(TAG, "Camera selector rejected for lens facing $lensFacing", illegalArgument)
        Trace.warn(
            Trace.AREA_CAMERA,
            "bind.no-camera",
            illegalArgument.javaClass.name + " for facing=" + facingName(lensFacing),
        )
        false
    }

    /**
     * Reads exposure-compensation support off the bound camera, for [CameraCapabilities.canSetEv].
     *
     * This is the refinement the capabilities doc used to promise without it existing: the probe
     * carries no EV field, so the only honest source is CameraX's `ExposureState` for the camera we
     * actually bound. Called on the main thread, right after the bind.
     */
    private fun exposureCompensationSteps(cameraInfo: CameraInfo): IntRange? {
        val exposureState = cameraInfo.exposureState
        if (!exposureState.isExposureCompensationSupported) return null
        val range = exposureState.exposureCompensationRange
        if (range.lower > range.upper) return null
        return range.lower..range.upper
    }

    /**
     * Turns the probe report into UI permissions for the lens that just bound.
     *
     * The probe is the only source of RAW/manual/hardware-level truth we have, and it reads camera
     * characteristics for every lens, so it is resolved once per session on [Dispatchers.IO] (see
     * [probeLenses]) and matched by camera id first. When the id is unavailable (non-camera2
     * backend) we fall back to matching the facing name, because a missing capability report must
     * degrade to "no pro controls", never to a crash.
     *
     * Suspends on the probe, so the caller must re-check its generation afterwards.
     */
    @OptIn(ExperimentalCamera2Interop::class)
    private suspend fun resolveCapabilities(
        cameraInfo: CameraInfo,
        exposureSteps: IntRange?,
    ): CameraCapabilities? {
        val lenses = probeLenses() ?: return null

        val cameraId = try {
            Camera2CameraInfo.from(cameraInfo).cameraId
        } catch (illegalArgument: IllegalArgumentException) {
            Log.w(TAG, "Camera2 interop unavailable for the bound camera", illegalArgument)
            Trace.warn(
                Trace.AREA_CAMERA,
                "capabilities.unavailable",
                illegalArgument.javaClass.name + ": camera2 interop is unavailable",
            )
            null
        }

        val lens = selectLens(lenses, cameraId)
        if (lens == null) {
            Log.w(TAG, "No probe record matched the bound lens; pro controls stay hidden")
            Trace.warn(
                Trace.AREA_CAMERA,
                "capabilities.unmatched",
                "cameraId=" + (cameraId ?: "unknown") + " facing=" + facingName(lensFacing) +
                    "; pro controls stay hidden",
            )
            return null
        }
        return CameraCapabilities.from(lens).withExposureCompensation(exposureSteps)
    }

    /**
     * The probe result for this session, computed once on [Dispatchers.IO] and cached.
     *
     * Camera2 enumeration walks the characteristics of every lens and is far too slow to run on the
     * main thread on every bind, which is what the previous caller-dispatcher version did. Returns
     * null when the probe fails, which every gate downstream treats as "no pro controls".
     */
    private suspend fun probeLenses(): List<LensCapabilities>? {
        cachedLenses?.let { return it }
        return try {
            val lenses = withContext(Dispatchers.IO) { CameraProbe.probe(context).lenses }
            cachedLenses = lenses
            lenses
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (throwable: Throwable) {
            Log.w(TAG, "Camera probe failed; capability gating falls back to no pro controls", throwable)
            Trace.error(
                Trace.AREA_CAMERA,
                "probe.failed",
                throwable,
                "capability gating falls back to no pro controls",
            )
            null
        }
    }

    /**
     * Picks the probe record for the bound lens.
     *
     * Camera id is the reliable key. The facing string is only a fallback, matched case-insensitively
     * and by substring so that "BACK", "back" and "LENS_FACING_BACK" all resolve. Note that this is
     * an *identifier* match, not a capability gate: no permission in this app is decided by
     * substring-matching a capability name.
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
     * Copies the current display rotation onto all three use cases.
     *
     * Preview needs it so the viewfinder is not sideways; ImageCapture needs it so the JPEG's EXIF
     * orientation and the actual pixel buffer match what the user saw. They are set together, on
     * every rotation change, because setting only one is what produces photos that look right in the
     * viewfinder and wrong in the gallery.
     *
     * Assigns inline and must be called on the main thread (the display listener runs on the main
     * looper, and the bind path calls the same code inside a main-thread block), so there is no
     * window in which a use case carries a rotation from a previous configuration.
     */
    private fun applyTargetRotation() {
        val rotation = currentDisplayRotation()
        previewUseCase?.targetRotation = rotation
        imageCaptureUseCase?.targetRotation = photoRotation(rotation)
        // Analysis last, and only if it is bound: this is what keeps `ImageProxy.rotationDegrees`
        // honest after the user turns the phone, so the detector's boxes stay aligned with what is
        // on screen instead of drifting by a quarter turn.
        imageAnalysisUseCase?.targetRotation = rotation
    }

    /**
     * Rotation of the display the preview is attached to. Call only from the main thread.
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

    /**
     * Registers the display listener if it is not registered already.
     *
     * Main thread only, which is what makes the flag check atomic: every caller runs on the main
     * looper (the bind path inside a main-thread block), so two registrations cannot interleave and
     * a single unregistration always matches.
     */
    private fun registerDisplayListener() {
        if (displayListenerRegistered) return
        val manager = displayManager
        if (manager == null) {
            Log.w(TAG, "No display service available; target rotation is only applied at bind time")
            Trace.warn(
                Trace.AREA_CAMERA,
                "display.unavailable",
                "no display service; target rotation is only applied at bind time",
            )
            return
        }
        manager.registerDisplayListener(displayListener, displayHandler)
        displayListenerRegistered = true
    }

    /** Main thread only; see [registerDisplayListener]. Idempotent. */
    private fun unregisterDisplayListener() {
        if (!displayListenerRegistered) return
        displayManager?.unregisterDisplayListener(displayListener)
        displayListenerRegistered = false
    }

    /**
     * Clears every published field and releases the binding.
     *
     * The field clearing happens on the calling thread under [stateLock] and the CameraX teardown is
     * marshalled to the main thread, so this is the one place a teardown can start from and it is
     * safe from any thread. Bumping [generation] invalidates any transition in flight.
     *
     * @param providerToRelease a provider the caller obtained itself and must give back, or null to
     *   release whatever this session currently holds.
     */
    private fun teardown(providerToRelease: ProcessCameraProvider? = null) {
        var controllerToShutdown: AnalysisController? = null
        val provider = synchronized(stateLock) {
            generation++
            running = false
            val held = cameraProvider
            cameraProvider = null
            boundCamera = null
            previewUseCase = null
            imageCaptureUseCase = null
            imageAnalysisUseCase = null
            // Taken out of the field here, under the lock, so nothing can subscribe to a pipeline
            // that is about to be shut down; the shutdown itself happens below, outside the lock.
            controllerToShutdown = analysisController
            analysisController = null
            mutableAnalysisAvailable.value = false
            mutableCapabilities.value = null
            mutableZoomRatio.value = null
            providerToRelease ?: held
        }
        // The producer stops first, the analysis pool second, and the gap between them is the bug
        // this ordering closes. `shutdown()` used to run here, before the unbind - but the unbind is
        // marshalled to the main thread, so the pool was closed while CameraX was still delivering:
        // the next frame was rejected with RejectedExecutionException and released on the delivering
        // thread, which on a vivo I2203 was every capture (see AnalysisController and
        // FrameDispatcher). Unbinding first means no frame is produced once the pool is gone.
        //
        // `stop()` here, not `shutdown()`: it makes an in-flight frame release itself instead of
        // being processed into a session that is coming apart, while leaving the pool alive so the
        // shutdown below can still be graceful. Both happen outside stateLock, because the frame
        // must never need the lock the teardown holds.
        controllerToShutdown?.stop()
        releaseProviderBinding(provider) { controllerToShutdown?.shutdown() }
        Trace.info(
            Trace.AREA_CAMERA,
            "session.stopped",
            "analysisReleased=" + (controllerToShutdown != null),
        )
    }

    /**
     * Unbinds on the main thread and disarms the observer and the display listener.
     *
     * @param afterRelease run on the main thread once the use cases have been unbound, whatever the
     *   unbind's outcome. This is how [teardown] sequences "stop the producer, then close the
     *   analysis pool": `runOnMain` posts when the caller is not on the main thread, so a shutdown
     *   issued after the call would otherwise still run before the unbind did.
     */
    private fun releaseProviderBinding(
        provider: ProcessCameraProvider?,
        afterRelease: () -> Unit = {},
    ) {
        runOnMain {
            try {
                if (provider != null) {
                    try {
                        provider.unbindAll()
                    } catch (throwable: Throwable) {
                        Log.w(TAG, "Could not unbind the CameraX use cases", throwable)
                        Trace.error(Trace.AREA_CAMERA, "unbind.failed", throwable)
                    }
                }
                unregisterDisplayListener()
                detachZoomObserver()
                lifecycleOwner.lifecycle.removeObserver(lifecycleObserver)
            } finally {
                // Runs even when the unbind threw: a pool left open is a leaked daemon thread, and
                // the failure it would hide is already recorded above.
                afterRelease()
            }
        }
    }

    /**
     * Runs [action] on the main thread: inline when the caller is already there, otherwise posted.
     *
     * Both `LifecycleRegistry.addObserver`/`removeObserver` and the display listener registration
     * enforce the main thread, so every call site goes through here rather than assuming the caller
     * is on it.
     */
    private fun runOnMain(action: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            action()
        } else {
            mainExecutor.execute(action)
        }
    }

    /**
     * Resolves the provider, then hops back to the main thread to build use cases.
     *
     * The future is resolved on the main executor, and the continuation is only resumed while it is
     * still active, so a cancelled [start] does not resurrect itself when the provider future lands.
     */
    private suspend fun obtainCameraProvider(): ProcessCameraProvider =
        suspendCancellableCoroutine { continuation ->
            val future = ProcessCameraProvider.getInstance(context)
            future.addListener(
                {
                    if (continuation.isActive) {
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
                    }
                },
                mainExecutor,
            )
        }

    /**
     * Runs a CameraX call on the main executor.
     *
     * CameraX asserts main-thread access for binding, unbinding and hardware control, while our
     * callers are often coroutines on a background dispatcher. Hopping through the executor keeps
     * that contract without pulling in a main dispatcher dependency.
     *
     * If the calling coroutine is cancelled while the action is queued, the action is *not* run: a
     * queued `bindToLifecycle` that executes after its caller gave up would leave a binding nobody
     * owns. Its failure is logged instead of being thrown at a cancelled continuation.
     */
    private suspend fun <T> onMainThread(action: () -> T): T =
        suspendCancellableCoroutine { continuation ->
            mainExecutor.execute {
                if (!continuation.isActive) return@execute
                try {
                    val value = action()
                    if (continuation.isActive) continuation.resume(value)
                } catch (throwable: Throwable) {
                    if (continuation.isActive) {
                        continuation.resumeWithException(throwable)
                    } else {
                        Log.w(TAG, "A CameraX call failed after its caller was cancelled", throwable)
                        Trace.error(
                            Trace.AREA_CAMERA,
                            "main-thread.call-dropped",
                            throwable,
                            "the caller was already cancelled",
                        )
                    }
                }
            }
        }

    /** Result of the main-thread half of a bind. */
    private data class MainBind(
        val camera: Camera?,
        val exposureSteps: IntRange?,
        val ownerDestroyed: Boolean,
        /** The analysis use case that was actually bound, or null when the device refused it. */
        val imageAnalysis: ImageAnalysis?,
        /** `SENSOR_ORIENTATION` of the bound lens in degrees, 0 when unknown or not bound. */
        val sensorOrientation: Int,
    )

    /**
     * What a bind attempt actually produced: the camera, and whether the third use case survived.
     *
     * `analysisBound` is not derived from [camera] because a degraded bind still returns a fully
     * usable camera - that is the whole point of the fallback.
     */
    private data class BoundUseCases(
        val camera: Camera,
        val analysisBound: Boolean,
    )

    /** Whether the session could be armed after binding. */
    /**
     * `front` or `back`, from a `CameraSelector` constant.
     *
     * WHY a word rather than the integer: the trace is read by a person, and `facing=1` is a fact
     * only the source knows. The same two words are what the probe writes into a lens record, so a
     * trace line and a capability report describe the lens the same way.
     */
    private fun facingName(facing: Int): String =
        if (facing == CameraSelector.LENS_FACING_FRONT) {
            LENS_FACING_FRONT_NAME
        } else {
            LENS_FACING_BACK_NAME
        }

    /** The bound camera's zoom range as `1.0..8.0`, or `unknown` when it cannot be read. */
    private fun zoomRangeDescription(camera: Camera): String {
        val zoomState = camera.cameraInfo.zoomState.value ?: return "unknown"
        if (zoomState.minZoomRatio > zoomState.maxZoomRatio) return "unknown"
        return formatRatio(zoomState.minZoomRatio) + ".." + formatRatio(zoomState.maxZoomRatio)
    }

    /** One zoom ratio as two decimal places, so two lines can be compared by eye. */
    private fun formatRatio(ratio: Float): String = String.format(Locale.ROOT, "%.2f", ratio)

    /**
     * Writes a zoom application to the trace, at most one line per visible step.
     *
     * The gate is [lastLoggedZoomRatio]: a pinch reports a ratio dozens of times a second and the
     * coach re-issues `SetZoom` while it converges, so an unthrottled line would fill the ring with
     * one event and push the bind and the capture out of it. A step smaller than [ZOOM_LOG_STEP] is
     * not a step a person can see, so nothing actionable is lost.
     *
     * @param requested what was asked for; reported even when it was clamped, because "the coach
     *   asked for 8x on a 4x lens" is the interesting half of the line.
     * @param applied what the lens was actually told.
     */
    private fun logZoomApplied(requested: Float, applied: Float) {
        val previous = lastLoggedZoomRatio
        if (previous >= 0f && abs(applied - previous) < ZOOM_LOG_STEP) return
        lastLoggedZoomRatio = applied
        val clamped = abs(requested - applied) > ZOOM_EPSILON
        Trace.info(
            Trace.AREA_CAMERA,
            "zoom.applied",
            "requested=" + formatRatio(requested) + " applied=" + formatRatio(applied) +
                if (clamped) " (clamped to the lens)" else "",
        )
    }

    /** One line per refusal streak, not one per frame. See [zoomRefusalLogged]. */
    private fun logZoomRefusal(requested: Float, reason: String) {
        if (zoomRefusalLogged) return
        zoomRefusalLogged = true
        Trace.warn(
            Trace.AREA_CAMERA,
            "zoom.refused",
            "requested=" + formatRatio(requested) + "; " + reason,
        )
    }

    private enum class ArmResult { ARMED, OWNER_DESTROYED }

    /**
     * Outcome of a bind attempt. The caller tears down on [FAILED], does nothing on [ABORTED]
     * (already released), and marks itself destroyed on [OWNER_GONE].
     */
    private enum class BindResult { BOUND, FAILED, ABORTED, OWNER_GONE }

    private companion object {
        const val TAG = "CameraSession"

        const val JPEG_QUALITY = 97

        /**
         * Analysis target resolution, 640x480.
         *
         * Why not the sensor's own size: see [buildImageAnalysis]. The analyser must never see a
         * full-resolution frame - that is the copy traffic, and the heat, that makes a phone
         * throttle its camera. 4:3 also matches the preview and capture aspect, so a detection box
         * maps onto the viewfinder without a letterbox correction.
         */
        val ANALYSIS_RESOLUTION: Size = Size(640, 480)

        /**
         * The word a probed lens uses to describe the back sensor.
         *
         * Matches the fallback [selectLens] already uses, because a missing capability report leaves
         * the facing as a string rather than a constant: the probe's field is human-readable text and
         * `"back"` is what the platform puts in it.
         */
        const val LENS_FACING_BACK_NAME = "back"

        /** The word a probed lens uses to describe the selfie sensor. See [LENS_FACING_BACK_NAME]. */
        const val LENS_FACING_FRONT_NAME = "front"

        /**
         * The smallest zoom change worth a trace line, in ratio units.
         *
         * Below the smallest step the zoom chips offer, so no step the user can select is
         * suppressed, while the sub-percent jitter of a pinch is. See [logZoomApplied].
         */
        const val ZOOM_LOG_STEP = 0.05f

        /** How far a requested ratio may differ from the applied one before it is called clamped. */
        const val ZOOM_EPSILON = 0.005f
    }
}

/**
 * [asked] held inside what the lens reports; null when that is no zoom at all. Nothing else may reach
 * the camera: a request for 0.6 from a lens that starts at 1 crashed a real phone's camera driver.
 */
internal fun zoomTheLensHas(asked: Float, min: Float, max: Float): Float? =
    if (asked.isNaN() || !(min > 0f && min <= max)) null else asked.coerceIn(min, max)
