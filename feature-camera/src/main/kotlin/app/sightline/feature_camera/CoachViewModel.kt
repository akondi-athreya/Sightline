package app.sightline.feature_camera

import android.content.Context
import app.sightline.camera.analysis.AnalysisFrame
import app.sightline.camera.session.CameraSession
import app.sightline.coach.CoachCommand
import app.sightline.coach.CoachConfig
import app.sightline.coach.CoachController
import app.sightline.coach.CoachFrame
import app.sightline.coach.CoachMode
import app.sightline.coach.detect.DetectRect
import app.sightline.coach.detect.MediaPipeSubjectDetector
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Finds the subject in a frame, in normalised FRAME coordinates.
 *
 * WHY this is declared here rather than taken from `:coach`: the detector is a
 * perception concern (ML Kit today, a TFLite model tomorrow) and the coach
 * module is deliberately pure Kotlin with no Android dependency, so it cannot
 * own one. Declaring the seam in the camera module is what lets the loop be
 * wired and tested before the model exists, and lets the implementation be
 * swapped without touching a single rule in [CoachController].
 */
fun interface SubjectDetector {

    /**
     * @param frame the frame to look at.
     * @return the subject box in normalised frame coordinates, or null when
     *   nothing was found - which the coach treats as "the subject is not here"
     *   and answers by coasting on its tracker before giving up.
     */
    fun detect(frame: CoachFrame): DetectRect?
}

/**
 * STUB detector: claims the centre 30% of the frame is the subject, always.
 *
 * This is NOT detection and must not ship as one. It exists so the loop can be
 * exercised end to end - scan, bracket, guide, zoom, capture - before ML Kit is
 * wired, and it is deliberately the most boring possible answer: a fixed box
 * that never moves means the guidance the coach produces is a pure function of
 * where the user points the phone relative to the target, which is exactly what
 * makes the wiring observable in a manual test.
 *
 * The tell that it is a stub: it never returns null, so "point at your subject"
 * can never be produced, and it never follows anything. When the real detector
 * lands, it is injected through [CoachViewModel]'s constructor and this class
 * becomes unused.
 *
 * @param fraction edge length of the box as a fraction of the frame, `0..1`.
 */
class CentreSubjectDetector(
    private val fraction: Float = CENTRE_FRACTION,
) : SubjectDetector {

    override fun detect(frame: CoachFrame): DetectRect? {
        if (frame.width <= 0 || frame.height <= 0) return null
        val half = fraction.coerceIn(0f, 1f) / 2f
        return DetectRect(
            left = 0.5f - half,
            top = 0.5f - half,
            right = 0.5f + half,
            bottom = 0.5f + half,
        )
    }

    private companion object {
        /** The stub's box: the middle third of the frame. */
        const val CENTRE_FRACTION = 0.3f
    }
}

/**
 * The bridge between the camera and the coach: owns the state machine, feeds it
 * frames, and executes the commands it returns.
 *
 * ## What was missing before this class
 *
 * Every part of the product already existed and was tested on its own -
 * [CoachController] decides, `FrameMapper` maps, `CameraSession` zooms and
 * captures, the overlay draws - and none of them were connected. This is the
 * connection, and it is the only class that holds both a `CameraSession` and a
 * `CoachController`.
 *
 * ## Threading, and why it is arranged this way
 *
 * [CoachController] is documented as not thread safe and meant to be driven from
 * the analysis thread. So it is: every read and every write of the controller
 * happens inside [onAnalysisFrame], which the analyser calls on its own thread.
 * The UI thread never touches it. Anything the UI thread wants to ask for - a
 * scan, an exit, the end of a capture - is queued in [requests] and applied at
 * the top of the next frame, which costs at most one frame interval (~33 ms) and
 * buys a single-writer discipline with no locks and no torn state.
 *
 * The other direction is equally strict: commands are drained on the UI thread,
 * because every one of them is a platform call (`CameraControl.setZoomRatio`,
 * the capture use case, the haptic motor) and those belong to the main thread.
 * The UI-visible part of a frame - mode, target, caption, armed - is computed on
 * the analysis thread and published through a [StateFlow], which is safe to
 * write from any thread and which only emits when the value actually changed.
 *
 * ## Why this is not an `androidx.lifecycle.ViewModel`
 *
 * It needs a live [CameraSession] and an explicit `close()`, it holds no saved
 * state, and adding `lifecycle-viewmodel-compose` for a class with a constructor
 * argument would be a new dependency for no behaviour. The screen owns it with
 * `remember(session)` and disposes it in a `DisposableEffect`, which is the same
 * lifetime an androidx ViewModel would have had.
 *
 * @param session the open camera session. Not started by this class: the screen
 *   binds the camera and tells the host through `onSessionReady`.
 * @param onCapture the capture action, invoked at most once per target. It is
 *   supplied by the screen so the same guard covers a tap on the shutter and an
 *   auto-capture, and the caller must report completion through
 *   [onCaptureFinished].
 * @param detector the subject detector; see [CentreSubjectDetector] for the
 *   stub that stands in until ML Kit is wired.
 */
class CoachViewModel(
    context: Context,
    private val session: CameraSession,
    private val onCapture: () -> Unit,
    // The real detector by default; tests inject [CentreSubjectDetector]. It degrades to null
    // detections when the model asset is missing, so a bad build shows no box rather than crashing.
    private val detector: SubjectDetector = MediaPipeSubjectDetector(context.applicationContext),
) {

    /** Main-thread scope for the platform calls the coach asks for. */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    /** Requests from the UI thread, applied on the next frame. See the class KDoc. */
    private val requests = ConcurrentLinkedQueue<CoachRequest>()

    /**
     * Set when the preview geometry changed and the controller still has no
     * target, so it can be rebuilt without losing anything the user can see.
     */
    private val geometryChanged = AtomicBoolean(false)

    private val _state = MutableStateFlow(CoachUiState.Idle)

    /**
     * What the overlay draws. Always consistent with itself: `armed` is derived
     * from the same snapshot as `targetRect`, so the bracket and the shutter ring
     * cannot disagree about whether the framing is locked.
     */
    val state: StateFlow<CoachUiState> = _state.asStateFlow()

    private val _haptics = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    /**
     * One-shot haptic events, one per alignment.
     *
     * A flow rather than a counter in the state because a tick is an event, not
     * a value: a recomposition that re-reads the state must not buzz the phone
     * again, and a tick that arrives while the screen is collecting must not be
     * lost (hence the one-slot buffer).
     */
    val haptics: SharedFlow<Unit> = _haptics.asSharedFlow()

    /** The preview's width / height, read on the analysis thread. */
    @Volatile
    private var viewAspect: Float = CoachFrame.DEFAULT_ASPECT

    /** True when the bound lens is the selfie camera. */
    @Volatile
    private var isFrontFacing: Boolean = false

    /** Set by [close]; the analyser may still deliver a frame after detach. */
    @Volatile
    private var closed: Boolean = false

    /** Set while a capture is in flight, so two paths cannot both fire one. */
    @Volatile
    private var captureInFlight: Boolean = false

    /** The state machine. Analysis-thread confined; see the class KDoc. */
    private var controller: CoachController = newController()

    /** The last frame, kept so the target can be re-mapped without a new one. */
    private var lastFrame: CoachFrame? = null

    /** The caption currently earned, or null. Analysis-thread confined. */
    private var instructionText: String? = null

    /**
     * The user tapped the sparkle, or the Scan mode label.
     *
     * Queued rather than executed here because the controller belongs to the
     * analysis thread. A scan that finds nothing leaves the state untouched, so
     * tapping the sparkle at a blank wall is a no-op rather than an error.
     */
    fun scan() {
        if (closed) return
        requests.add(CoachRequest.Scan)
    }

    /**
     * Leave guidance: drop the target, the caption and the latch.
     *
     * Called by the scan button when guidance is already running, by the Photo
     * mode label, and by a tap outside the target box. The next [scan] starts
     * from a clean slate, which is what makes "exit and try again" behave the
     * way the user expects.
     */
    fun exitGuidance() {
        requests.add(CoachRequest.Exit)
    }

    /**
     * A capture is about to start, whoever started it.
     *
     * Told to the coach so it stops coaching and stops issuing instructions
     * while the sensor is busy: an instruction that arrives mid-exposure is
     * advice about a frame that is already gone.
     */
    fun beginCapture() {
        requests.add(CoachRequest.CaptureStarted)
    }

    /**
     * The capture finished, successfully or not.
     *
     * Clears the in-flight latch first, so a failed capture does not leave the
     * auto-capture path permanently disabled, then lets the coach return to
     * watching with its exactly-once latch intact - which is what stops the app
     * taking the same photo twice a fraction of a second apart.
     */
    fun onCaptureFinished() {
        captureInFlight = false
        requests.add(CoachRequest.CaptureFinished)
    }

    /**
     * Starts feeding frames to the coach.
     *
     * Called from a `DisposableEffect` in the screen, once the camera is bound.
     * The analyser runs on the camera's own executor, which is exactly the
     * thread the controller wants.
     */
    fun attach() {
        closed = false
        session.setAnalyzer { frame -> onAnalysisFrame(frame) }
    }

    /**
     * Stops feeding frames.
     *
     * The analyser is replaced with an inert one rather than cleared: a null
     * analyser would unbind `ImageAnalysis` on some CameraX versions, and the
     * screen may still be showing a preview. [closed] makes the inert one a
     * no-op even if the pipeline delivers one last frame.
     */
    fun detach() {
        closed = true
        session.setAnalyzer { }
    }

    /**
     * Tells the coach what the preview box looks like.
     *
     * The aspect matters because the preview fills its box and crops the
     * overflow, so the same normalised rect covers a different part of the
     * image at 3:4 than at 16:9. Called from layout, which is the only place
     * that knows the answer, and again whenever the lens changes.
     *
     * @param viewAspect width / height of the preview box. Non-positive values
     *   are ignored: there is no sensible geometry to apply.
     * @param isFrontFacing true for the selfie lens, whose preview is mirrored.
     */
    fun setPreviewGeometry(viewAspect: Float, isFrontFacing: Boolean) {
        if (viewAspect <= 0f) return
        if (this.viewAspect == viewAspect && this.isFrontFacing == isFrontFacing) return
        this.viewAspect = viewAspect
        this.isFrontFacing = isFrontFacing
        geometryChanged.set(true)
    }

    /** Stops the scope and detaches. Safe to call twice. */
    fun close() {
        closed = true
        requests.clear()
        scope.cancel()
    }

    /**
     * One analysis frame: apply what the UI asked for, feed the frame, publish.
     *
     * Runs on the analyser's thread and is the ONLY place the controller is
     * touched. Order matters: queued requests are applied first so a scan that
     * arrived between frames picks the target from the previous scene (which is
     * what the controller's remembered scene is for) and is then guided on this
     * frame, rather than being guided one frame late.
     */
    private fun onAnalysisFrame(analysisFrame: AnalysisFrame) {
        if (closed) return
        rebuildControllerIfGeometryChanged()

        val frame = AnalysisBridge.toCoachFrame(analysisFrame)
        lastFrame = frame

        drainRequests()
        applyCommands(controller.onFrame(frame, detector.detect(frame)))
        publish()
    }

    /**
     * Replaces the controller when the preview geometry changed while it was
     * idle.
     *
     * WHY rebuild rather than reconfigure: [CoachConfig] is immutable and the
     * controller takes it in the constructor, and a controller that had a target
     * cannot be swapped without the user seeing the box jump. So the rebuild is
     * gated on [CoachMode.OFF] - no target, no latch, nothing to lose - which is
     * also the state the screen is in before the first scan, when the geometry
     * is first known.
     */
    private fun rebuildControllerIfGeometryChanged() {
        if (!geometryChanged.getAndSet(false)) return
        if (controller.mode != CoachMode.OFF) return
        controller = newController()
        instructionText = null
    }

    /**
     * A controller whose own mapping is neutral.
     *
     * WHY the geometry given to the coach is identity rather than the live
     * numbers: the drawable target is mapped by [AnalysisBridge.toScreenRect]
     * from the frame-space target, because this class - not the controller -
     * owns the live view aspect and the lens facing, and those change (a
     * rotation, a flip) without a new scan. Feeding the controller a neutral
     * geometry means its internal `ShowTarget` cannot veto a scan or disagree
     * with the bridge about where the box goes; the box the user sees is the
     * one the bridge produced. `sensorAspect = viewAspect` is the neutral choice
     * for the same reason: no crop, so the mapping cannot collapse to zero area.
     */
    private fun newController(): CoachController = CoachController(
        config = CoachConfig(
            enableAutoZoom = true,
            enableAutoCapture = true,
            zoomAvailable = true,
            isFrontFacing = isFrontFacing,
            viewAspect = viewAspect,
            sensorAspect = viewAspect,
            sensorOrientationDegrees = 0,
            displayRotationDegrees = 0,
        ),
    )

    /** Applies queued UI requests, in order, on the analysis thread. */
    private fun drainRequests() {
        while (true) {
            val request = requests.poll() ?: return
            when (request) {
                CoachRequest.Scan -> {
                    controller.scan()
                    instructionText = null
                }

                CoachRequest.Exit -> {
                    controller.reset()
                    instructionText = null
                }

                CoachRequest.CaptureStarted -> controller.onCaptureStarted()
                CoachRequest.CaptureFinished -> controller.onCaptureFinished()
            }
        }
    }

    /**
     * Splits the coach's commands into UI state (applied here) and platform
     * effects (posted to the main thread).
     *
     * The split is not cosmetic: the caption and the target are values the next
     * [publish] will read, so they are applied before it; zoom, capture and the
     * haptic are actions with a thread of their own to be on.
     */
    private fun applyCommands(commands: List<CoachCommand>) {
        if (commands.isEmpty()) return
        val effects = ArrayList<CoachCommand>(commands.size)
        for (command in commands) {
            when (command) {
                is CoachCommand.Instruction -> instructionText = command.text
                CoachCommand.ClearGuidance -> instructionText = null
                // The target's coordinates are re-derived from the snapshot by
                // publish(), so the command itself carries nothing to keep.
                is CoachCommand.ShowTarget -> Unit
                is CoachCommand.SetZoom, CoachCommand.Capture, CoachCommand.HapticTick ->
                    effects.add(command)
            }
        }
        if (effects.isEmpty()) return
        scope.launch { runEffects(effects) }
    }

    /** Runs the platform effects on the main thread, in the order the coach asked. */
    private fun runEffects(effects: List<CoachCommand>) {
        if (closed) return
        for (effect in effects) {
            when (effect) {
                is CoachCommand.SetZoom -> {
                    // setZoomRatio is suspend and clamps to the device's range, so it is launched
                    // rather than called inline; a failed zoom is not worth failing a frame over.
                    scope.launch { session.setZoomRatio(effect.ratio) }
                }
                CoachCommand.Capture -> requestCapture()
                CoachCommand.HapticTick -> _haptics.tryEmit(Unit)
                is CoachCommand.ShowTarget,
                is CoachCommand.Instruction,
                CoachCommand.ClearGuidance -> Unit
            }
        }
    }

    /**
     * Fires the capture, at most once.
     *
     * Two independent guards, because this is the one irreversible action in the
     * loop. The controller already latches `Capture` to once per target; this
     * flag additionally covers the window between emitting the command and the
     * capture finishing, during which a second command could still be drained
     * from a burst of frames. Two photos of the same composition a fraction of a
     * second apart is the most visible bug the app can have.
     */
    private fun requestCapture() {
        if (captureInFlight) return
        captureInFlight = true
        onCapture()
    }

    /**
     * Publishes the UI-visible slice of the current state.
     *
     * The target is mapped here, from the frame-space rect the coach decided on,
     * through [AnalysisBridge] - the single transform in the app. Doing it on
     * every publish (rather than storing what `ShowTarget` said) is what keeps
     * the box correct across a rotation or a lens flip, when the geometry
     * changes but the coach has no reason to re-issue anything.
     */
    private fun publish() {
        val snapshot = controller.snapshot()
        val frame = lastFrame
        val frameTarget = snapshot.targetFrame
        val target = if (frame != null && frameTarget != null) {
            AnalysisBridge.toScreenRect(
                rect = frameTarget,
                frame = frame,
                viewAspect = viewAspect,
                isFrontFacing = isFrontFacing,
            ).takeIf { it.width > 0f && it.height > 0f }
        } else {
            null
        }

        _state.value = CoachUiState(
            mode = snapshot.mode,
            targetRect = target,
            instruction = if (snapshot.mode == CoachMode.OFF) null else instructionText,
            armed = snapshot.mode == CoachMode.ARMED,
            zoomRatio = snapshot.zoomRatio,
        )
    }

    /** Everything the UI thread may ask the analysis thread to do. */
    private enum class CoachRequest {
        Scan,
        Exit,
        CaptureStarted,
        CaptureFinished,
    }
}
