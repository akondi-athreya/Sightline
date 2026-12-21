package app.sightline.feature_camera

import android.content.Context
import android.os.SystemClock
import android.util.Log
import androidx.camera.core.CameraSelector
import app.sightline.camera.analysis.AnalysisFrame
import app.sightline.camera.session.CameraSession
import app.sightline.coach.CoachCommand
import app.sightline.coach.CoachConfig
import app.sightline.coach.CoachController
import app.sightline.coach.CoachFrame
import app.sightline.coach.CoachMode
import app.sightline.coach.SubjectDetector
import app.sightline.coach.detect.DetectRect
import app.sightline.coach.detect.MediaPipeSubjectDetector
import app.sightline.feature_camera.zoom.autoZoomAllowed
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
 * scan, an exit, the end of a capture, the ratio the lens granted - is queued in
 * [requests] and applied at the top of the next frame, which costs at most one
 * frame interval (~33 ms) and buys a single-writer discipline with no locks and
 * no torn state.
 *
 * The other direction is equally strict: commands are drained on the UI thread,
 * because every one of them is a platform call (`CameraControl.setZoomRatio`,
 * the capture use case, the haptic motor) and those belong to the main thread.
 * The UI-visible part of a frame - mode, target, caption, armed - is computed on
 * the analysis thread and published through a [StateFlow], which is safe to
 * write from any thread and which only emits when the value actually changed.
 *
 * ## The request queue is drained in two passes
 *
 * Exits and capture notifications are applied BEFORE the frame, and scans AFTER
 * it. WHY: [CoachController.scan] scores the scene of the last frame it saw, and
 * the controller only sees a scene when a frame is fed to it. Draining a batch
 * in plain FIFO order therefore lost scans in two deterministic ways - a fast
 * double tap on the sparkle (exit, then scan) reset the controller and then
 * scanned a controller with no scene, and the first scan after a geometry
 * rebuild met a freshly built controller with no scene either. Both dropped the
 * user's tap and made a third tap necessary.
 *
 * ## A scan that fails is retried, not discarded
 *
 * `scan()` reports failure with null - "there is nothing scoreable yet" - and
 * this class re-queues the same tap for the next frame instead of swallowing it.
 * A scene with genuinely nothing in it still ends after [MAX_SCAN_ATTEMPTS]
 * attempts, so a blank wall is a no-op rather than an infinite loop.
 *
 * ## Where the yellow bracket comes from, and where it can vanish
 *
 * [CoachCommand.ShowTarget] is deliberately DISCARDED by [applyCommands]: the
 * rect the overlay draws is re-derived on every publish from
 * `snapshot().targetFrame`, because the coach's own screen mapping is computed
 * from a [CoachConfig] fixed at construction, while the live preview aspect and
 * the lens facing change without a new scan. That makes [publish] the only place
 * the bracket can be lost - and therefore the only place that has to report
 * losing it. See [drawableTarget], which is what turns a silently missing
 * bracket into one log line naming every geometry input.
 *
 * ## A scan waits for the preview's geometry
 *
 * The scan scores a crop and maps it into screen space, and a crop mapped
 * against an unknown preview aspect is a target nothing can draw. Before the
 * first layout pass there is no aspect at all, so [applyScans] holds the tap and
 * re-queues it until either geometry arrives or [MAX_GEOMETRY_WAIT_FRAMES] have
 * gone by, at which point it says so. Dropping the tap - the old behaviour - is
 * indistinguishable from the sparkle being broken.
 *
 * ## Stale requests are dropped
 *
 * Each queued request is stamped with [SystemClock.elapsedRealtime]. On a device
 * that falls back to two use cases no frames arrive at all, so a scan queued
 * before a pause would otherwise be applied on the first frame after a resume -
 * minutes later, to a scene the user has long since left. A scan older than
 * [MAX_SCAN_AGE_MS] is dropped; the same stamp covers a request that survives a
 * lens flip or a backgrounded preview.
 *
 * ## One config per bound lens
 *
 * The controller is built from the lens that is actually bound -
 * [CoachConfig.forBoundLens] takes `canZoom` and the real `zoomRange` - and it
 * is rebuilt when the lens changes. WHY: the zoom range is a fact about the
 * hardware, and a config that claims a zoom a selfie camera does not have makes
 * auto-capture impossible on that lens (every `SetZoom` is clamped away, the
 * subject never grows, the dwell never elapses, `Capture` never fires).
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

    /**
     * True once a projection failure has been logged.
     *
     * WHY a latch and not a plain log: [publish] runs on every analysis frame, so
     * an unconditional log would print thirty lines a second for a failure whose
     * cause has not changed. It is cleared by the next successful projection and
     * by a new preview geometry, so each distinct failure is reported once.
     * Volatile because the layout thread clears it while the analyser reads it.
     */
    @Volatile
    private var geometryFailureLogged: Boolean = false

    /** Same latch, for a scan that never received a usable preview geometry. */
    @Volatile
    private var geometryWaitLogged: Boolean = false

    private val _state = MutableStateFlow(CoachUiState.Idle)

    /**
     * What the overlay draws. Always consistent with itself: `armed` is derived
     * from the same snapshot as `targetRect`, so the bracket and the shutter ring
     * cannot disagree about whether the framing is locked.
     */
    val state: StateFlow<CoachUiState> = _state.asStateFlow()

    private val mutableUserOverrideZoom = MutableStateFlow(false)

    /**
     * True once the user has taken the zoom away from the coach for the current target.
     *
     * This is the product rule from the bug report, held as explicit state rather than as a flag
     * checked inside a lambda: "if I want to zoom out, it is not coming back". A user who pinches
     * or taps a zoom chip has made a decision about the focal length, and a coach that keeps
     * issuing `SetZoom` on the next frame is arguing with their fingers - which is worse than a
     * camera that never zoomed at all. So the first touch wins and [runEffects] stops applying the
     * coach's zoom commands.
     *
     * The scope is the TARGET, not the session: [scan] clears it, because a new scan is a new
     * subject and therefore a new decision. That is what keeps the override from turning into
     * "auto-zoom is off until the app restarts".
     *
     * Exposed as a flow rather than kept private so the screen derives its zoom state from the same
     * value the gate reads, instead of keeping a second copy of the fact that could disagree with
     * it - and so a future "the coach has stood down" affordance has something to observe.
     */
    val userOverrideZoom: StateFlow<Boolean> = mutableUserOverrideZoom.asStateFlow()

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

    /**
     * True when the bound lens is the selfie camera.
     *
     * Seeded from the session, not from `false`: a session handed to this class
     * may already be bound to the front lens, and a bridge that assumed the back
     * lens would mirror the bracket the wrong way until the next flip.
     */
    @Volatile
    private var isFrontFacing: Boolean =
        session.activeLensFacing == CameraSelector.LENS_FACING_FRONT

    /** Set by [close]; the analyser may still deliver a frame after detach. */
    @Volatile
    private var closed: Boolean = false

    /** Set while an automatic capture is in flight, so two paths cannot both fire one. */
    @Volatile
    private var captureInFlight: Boolean = false

    /**
     * True when a capture this bridge started is still running.
     *
     * Separate from [captureInFlight], which is the auto-capture latch: this one
     * is the COMPLETION token, set by both [beginCapture] (a shutter press) and
     * the automatic path. [onCaptureFinished] reports completion only when it is
     * set. WHY: a rejected capture request - the screen's guard, or a second
     * press while the sensor is busy - starts nothing, and reporting it as
     * finished ended `CoachMode.CAPTURING` while the real exposure was still
     * running, so the coach resumed GUIDING and issued `SetZoom` mid-exposure.
     */
    @Volatile
    private var captureBegun: Boolean = false

    /** The state machine. Analysis-thread confined; see the class KDoc. */
    private var controller: CoachController = newController()

    /** The last frame, kept so the target can be re-mapped without a new one. */
    private var lastFrame: CoachFrame? = null

    /** The caption currently earned, or null. Analysis-thread confined. */
    private var instructionText: String? = null

    /** The lens the controller was built for; a change rebuilds it. */
    private var boundLensFacing: Int = session.activeLensFacing

    /**
     * The user tapped the sparkle, or the Scan mode label.
     *
     * Queued rather than executed here because the controller belongs to the
     * analysis thread. A scan that finds nothing leaves the state untouched, so
     * tapping the sparkle at a blank wall is a no-op rather than an error.
     *
     * Refused outright when the bound camera is not delivering analysis frames:
     * with no frames the queue never drains, so a queued scan would be a promise
     * the session cannot keep. The sparkle is drawn disabled in that case (see
     * [CoachUiState.canScan]); this is the same fact enforced at the boundary.
     */
    fun scan() {
        if (closed) return
        if (!session.analysisAvailable.value) return
        // A new target is a new decision, so the coach gets its zoom back. Cleared here rather than
        // on exit or on capture because the user's ratio stays theirs until they ask the app to
        // look again - and cleared only once the scan is actually accepted, so a refused tap
        // cannot quietly hand the zoom back to the solver.
        mutableUserOverrideZoom.value = false
        requests.add(CoachRequest.Scan(queuedAtMs = SystemClock.elapsedRealtime(), attempts = 0))
    }

    /**
     * The user moved the zoom themselves: a pinch step, or a tap on a zoom chip.
     *
     * Two things happen, and both are needed. The override is raised, so no `SetZoom` the coach has
     * already decided on will be applied - the gate is in [runEffects], which is the single place a
     * zoom command becomes a camera call, so there is no path around it. And the applied ratio is
     * fed back to the controller through [CoachRequest.ZoomApplied], because the controller tracks
     * the zoom it believes the lens is at; a controller left thinking the lens is at 1x would plan
     * its next step from a fiction the moment the override clears on the next scan.
     *
     * Safe to call on every gesture step: the override is idempotent and the feedback is one small
     * request per call, drained on the next frame.
     *
     * @param ratio the ratio the lens was asked for and is expected to have applied.
     */
    fun onUserZoom(ratio: Float) {
        if (closed) return
        mutableUserOverrideZoom.value = true
        if (ratio.isNaN()) return
        requests.add(
            CoachRequest.ZoomApplied(
                ratio = ratio,
                queuedAtMs = SystemClock.elapsedRealtime(),
            ),
        )
    }

    /**
     * Leave guidance: drop the target, the caption and the latch.
     *
     * Called by a tap outside the target box and by the Photo mode label. The
     * next [scan] starts from a clean slate, which is what makes "exit and try
     * again" behave the way the user expects.
     */
    fun exitGuidance() {
        requests.add(CoachRequest.Exit(queuedAtMs = SystemClock.elapsedRealtime()))
    }

    /**
     * A capture is about to start, whoever started it.
     *
     * Told to the coach so it stops coaching and stops issuing instructions
     * while the sensor is busy: an instruction that arrives mid-exposure is
     * advice about a frame that is already gone. Setting [captureBegun] here is
     * what makes this press's own completion reportable - and only this press's.
     */
    fun beginCapture() {
        captureBegun = true
        requests.add(CoachRequest.CaptureStarted(queuedAtMs = SystemClock.elapsedRealtime()))
    }

    /**
     * The capture finished, successfully or not.
     *
     * Clears the in-flight latch first, so a failed capture does not leave the
     * auto-capture path permanently disabled, then lets the coach return to
     * watching with its exactly-once latch intact - which is what stops the app
     * taking the same photo twice a fraction of a second apart.
     *
     * A call that arrives without a capture having been begun - the screen
     * rejecting a request because one is already in flight - is ignored: it
     * describes an exposure that never started, and honouring it would end
     * `CAPTURING` underneath the real one.
     */
    fun onCaptureFinished() {
        if (!captureBegun) return
        captureBegun = false
        captureInFlight = false
        requests.add(CoachRequest.CaptureFinished(queuedAtMs = SystemClock.elapsedRealtime()))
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
     * The analyser is cleared rather than replaced with an inert lambda: the
     * session stores it on itself, so an inert one would keep a strong reference
     * to this dead bridge for the life of the session, and a host that keeps the
     * session alive across screens would never be able to attach the next one
     * without going through [attach] first. [closed] still makes a frame that is
     * already in flight a no-op.
     */
    fun detach() {
        closed = true
        session.setAnalyzer(null)
    }

    /**
     * Tells the coach what the preview box looks like.
     *
     * The aspect matters because the preview fills its box and crops the
     * overflow, so the same normalised rect covers a different part of the
     * image at 3:4 than at 16:9. Called from layout, which is the only place
     * that knows the answer, and again whenever the lens changes.
     *
     * The lens facing is NOT taken from the caller: it is read from
     * [CameraSession.activeLensFacing]. WHY: the screen used to keep its own
     * boolean, flip it optimistically, and hand it down - so after a failed
     * switch the bridge mirrored a bracket the sensor was not mirroring and drew
     * the guidance on the opposite side of the screen from the subject. The
     * session is the only party that knows which sensor is delivering frames.
     *
     * @param viewAspect width / height of the preview box. Non-positive and
     *   non-finite values are ignored: there is no sensible geometry to apply.
     */
    fun setPreviewGeometry(viewAspect: Float) {
        // WHY the finiteness test and not only the sign check: a layout that has
        // not been measured yet reports 0 x 0, and `0f / 0f` is NaN - for which
        // `viewAspect <= 0f` is FALSE. The old guard therefore installed a NaN
        // aspect, FrameMapper answered every projection with a rect of no area,
        // and the bracket was dropped on every frame with nothing logged. An
        // infinite aspect arrives the same way, from a zero height.
        if (!viewAspect.isFinite() || viewAspect <= 0f) return
        if (this.viewAspect == viewAspect) return
        this.viewAspect = viewAspect
        geometryFailureLogged = false
        geometryWaitLogged = false
        geometryChanged.set(true)
    }

    /**
     * True when [viewAspect] is a value a projection can use.
     *
     * A NaN or infinite aspect is not "unset" in any way the arithmetic can
     * tell: it propagates into the mapper, which answers with a rect that has no
     * area, which the overlay then declines to draw. Every read of [viewAspect]
     * goes through this predicate.
     */
    private fun hasUsableViewAspect(): Boolean = viewAspect.isFinite() && viewAspect > 0f

    /** Stops the scope and detaches. Safe to call twice. */
    fun close() {
        if (closed) return
        // Detach before cancelling: the session owns the analyzer reference, and
        // a cancelled scope does not stop CameraX from calling it.
        detach()
        requests.clear()
        releaseDetector()
        scope.cancel()
    }

    /**
     * One analysis frame: apply what the UI asked for, feed the frame, publish.
     *
     * Runs on the analyser's thread and is the ONLY place the controller is
     * touched. Order matters, and it is three steps rather than two: exits and
     * capture notifications are applied first, then the frame is fed, then the
     * scans. A scan has to run AFTER `onFrame` because the scene it scores is the
     * one `onFrame` measured - see the class KDoc.
     */
    private fun onAnalysisFrame(analysisFrame: AnalysisFrame) {
        if (closed) return

        val scans = drainRequests()
        rebuildControllerIfLensChanged()
        rebuildControllerIfGeometryChanged()

        val frame = AnalysisBridge.toCoachFrame(analysisFrame)
        lastFrame = frame

        applyCommands(controller.onFrame(frame, detector.detect(frame)))
        applyScans(scans)
        publish()
    }

    /**
     * The session's own lens facing, which is the only authority on which sensor
     * is delivering frames.
     */
    private fun boundLensIsFront(): Boolean =
        session.activeLensFacing == CameraSelector.LENS_FACING_FRONT

    /**
     * Replaces the controller when the bound lens changed.
     *
     * WHY a rebuild and not a reconfiguration: [CoachConfig] is immutable and
     * carries the lens's zoom range, its facing and its preview aspect, and a
     * controller built for one lens is wrong for the other in every one of those
     * fields. The old controller had no way to learn about the new lens, which is
     * how a selfie session ended up driving a 1.0..8.0 zoom range and never
     * taking a photo.
     *
     * The target is dropped with it, which is correct: the composition the user
     * framed through the other lens is not on screen any more.
     */
    private fun rebuildControllerIfLensChanged() {
        val facing = session.activeLensFacing
        if (facing == boundLensFacing) return
        boundLensFacing = facing
        isFrontFacing = boundLensIsFront()
        controller = newController()
        instructionText = null
        lastFrame = null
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
     *
     * The mode check comes BEFORE the flag is consumed. WHY: consuming first and
     * then bailing discarded the notification for the rest of the session, so a
     * rotation or a lens flip during guidance left the controller on the old
     * geometry until the process died.
     */
    private fun rebuildControllerIfGeometryChanged() {
        if (controller.mode != CoachMode.OFF) return
        if (!geometryChanged.getAndSet(false)) return
        controller = newController()
        instructionText = null
    }

    /**
     * A controller built for the lens that is bound right now.
     *
     * The zoom facts come from the session, not from a constant: `canZoom` is the
     * bound lens's own report and `zoomRange` is its real range, so a selfie lens
     * (1.0..1.0 on almost every device) produces `zoomAvailable = false` and the
     * solver advises STEP_CLOSER/STEP_BACK instead of asking for a focal length
     * the device will clamp away.
     *
     * The geometry given to the coach is identity rather than the live numbers:
     * the drawable target is mapped by [AnalysisBridge.projectToScreen] from the
     * frame-space target, because this class - not the controller - owns the live
     * view aspect and the lens facing, and those change without a new scan.
     * Feeding the controller a neutral geometry means its internal `ShowTarget`
     * cannot veto a scan or disagree with the bridge about where the box goes;
     * the box the user sees is the one the bridge produced.
     */
    private fun newController(): CoachController = CoachController(
        config = CoachConfig.forBoundLens(
            canZoom = session.capabilities.value?.canZoom == true,
            zoomRange = session.zoomRange,
            isFrontFacing = isFrontFacing,
            // The controller's mapping is only a fallback - this class owns the
            // drawable rect - but a non-finite aspect here still broke the tap:
            // [CoachController.scan] cannot map its crop, returns null, and the
            // user's scan is retried three times and dropped. Never hand the
            // coach a value the mapper has to reject.
            viewAspect = if (hasUsableViewAspect()) viewAspect else CoachFrame.DEFAULT_ASPECT,
        ),
    )

    /**
     * Applies every queued request, in order, and returns the scans for the
     * caller to apply after the frame.
     *
     * A scan is removed from the queue and handed back rather than executed
     * here: it scores the scene of the last frame, and the frame that has not
     * been fed yet is the one it should score. Requests older than
     * [MAX_SCAN_AGE_MS] are dropped, because the scene they were asked for no
     * longer exists.
     */
    private fun drainRequests(): List<CoachRequest.Scan> {
        var scans: MutableList<CoachRequest.Scan>? = null
        val now = SystemClock.elapsedRealtime()
        while (true) {
            val request = requests.poll() ?: break
            when (request) {
                is CoachRequest.Scan -> {
                    if (now - request.queuedAtMs <= MAX_SCAN_AGE_MS) {
                        val pending = scans ?: ArrayList<CoachRequest.Scan>(2).also { scans = it }
                        pending.add(request)
                    }
                }

                is CoachRequest.Exit -> {
                    controller.reset()
                    instructionText = null
                    // A scan queued BEFORE the exit is the user changing their mind:
                    // drop it rather than re-opening a box they just cancelled. A scan
                    // queued after it is the double tap this two-pass drain exists for.
                    scans = null
                }

                is CoachRequest.CaptureStarted -> {
                    controller.onCaptureStarted()
                    // The caption goes the instant the shutter is pressed: the
                    // mode stops the coach, and a stale "Hold it there" left
                    // under the flash reads as advice about the exposure.
                    instructionText = null
                }

                is CoachRequest.CaptureFinished -> controller.onCaptureFinished()

                is CoachRequest.ZoomApplied -> controller.onZoomApplied(request.ratio)
            }
        }
        return scans ?: emptyList()
    }

    /**
     * Applies the scans that were waiting on this frame.
     *
     * A null from [CoachController.scan] means "nothing scoreable yet", which is
     * what the first frame after an exit or a rebuild looks like. The tap is
     * re-queued for the next frame rather than dropped, up to
     * [MAX_SCAN_ATTEMPTS] times so a genuinely empty scene stays a no-op.
     */
    private fun applyScans(scans: List<CoachRequest.Scan>) {
        if (scans.isEmpty()) return
        for (scan in scans) {
            // WHY a scan waits for geometry rather than being applied: it scores
            // the scene AND maps the winning crop into screen space, and a crop
            // mapped against an unknown preview aspect is a target the overlay
            // cannot draw. Applying it anyway produced exactly the reported bug
            // - captions and zoom running over a target with no bracket - on
            // every frame before the first layout pass. Holding the tap costs
            // one frame interval once the layout lands.
            if (!hasUsableViewAspect()) {
                if (scan.geometryWaits < MAX_GEOMETRY_WAIT_FRAMES) {
                    requests.add(
                        CoachRequest.Scan(
                            queuedAtMs = SystemClock.elapsedRealtime(),
                            attempts = scan.attempts,
                            geometryWaits = scan.geometryWaits + 1,
                        ),
                    )
                } else if (!geometryWaitLogged) {
                    geometryWaitLogged = true
                    Log.e(
                        TAG,
                        "Dropped a scan after $MAX_GEOMETRY_WAIT_FRAMES frames with no usable " +
                            "preview geometry (viewAspect=$viewAspect); setPreviewGeometry() " +
                            "is not being called from layout",
                    )
                }
                continue
            }
            val shown = controller.scan()
            if (shown == null) {
                if (scan.attempts < MAX_SCAN_ATTEMPTS) {
                    requests.add(
                        CoachRequest.Scan(
                            queuedAtMs = SystemClock.elapsedRealtime(),
                            attempts = scan.attempts + 1,
                        ),
                    )
                }
                continue
            }
            instructionText = null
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
    private suspend fun runEffects(effects: List<CoachCommand>) {
        if (closed) return
        for (effect in effects) {
            when (effect) {
                is CoachCommand.SetZoom -> {
                    // The user wins. Checked here, at the moment the command would become a camera
                    // call, rather than where the command is produced: a command already sitting in
                    // the effects list when the pinch starts is exactly the one that would yank the
                    // lens out of the user's fingers. See [userOverrideZoom].
                    if (autoZoomAllowed(userOverrode = mutableUserOverrideZoom.value)) {
                        // The applied ratio is the only true one: the session clamps
                        // every request to the lens's range, so a 4x device turns an
                        // 8x request into 4x. Feeding it back is what keeps the
                        // readout and the next step describing the lens instead of
                        // the request. Queued rather than written, because the
                        // controller is analysis-thread confined.
                        val applied = session.setZoomRatio(effect.ratio)
                        if (applied != null) {
                            requests.add(
                                CoachRequest.ZoomApplied(
                                    ratio = applied,
                                    queuedAtMs = SystemClock.elapsedRealtime(),
                                ),
                            )
                        }
                    }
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
        captureBegun = true
        onCapture()
    }

    /**
     * Releases the detector, which holds native memory.
     *
     * The [SubjectDetector] contract in this module has no `close()`, so the
     * release is opportunistic: a detector that is [AutoCloseable] is closed,
     * and one that is not is left to its owner. Without this the MediaPipe graph
     * of every visit to the viewfinder stayed alive for the life of the process -
     * enter and leave the screen N times and the app holds N native graphs.
     */
    private fun releaseDetector() {
        val closeable = detector as? AutoCloseable ?: return
        try {
            closeable.close()
        } catch (throwable: Throwable) {
            // A detector that cannot release its graph is not worth failing the
            // screen teardown over; the leak is bounded by one per visit.
            Log.w(TAG, "Could not close the subject detector", throwable)
        }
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
            drawableTarget(frameTarget = frameTarget, frame = frame)
        } else {
            null
        }

        _state.value = CoachUiState(
            mode = snapshot.mode,
            targetRect = target,
            instruction = if (snapshot.mode == CoachMode.OFF) null else instructionText,
            armed = snapshot.mode == CoachMode.ARMED,
            zoomRatio = snapshot.zoomRatio,
            // Straight from the latch, so the ring and the box cannot promise a
            // photo the coach will refuse to take.
            canCapture = snapshot.canCapture,
            analysisAvailable = session.analysisAvailable.value,
        )
    }

    /**
     * The target as the overlay will draw it, or null when there is genuinely
     * nothing drawable - which, with a target in hand, is a BUG and is logged.
     *
     * WHY this is a function of its own: a bracket that does not appear is the
     * single most damaging thing this screen can do, and the previous code made
     * it indistinguishable from "no guidance is running" by folding every
     * projection failure into the same `null` the overlay reads. Three things are
     * different here, and each one is a failure this class actually had:
     *
     * 1. **A missing geometry is not fatal.** If [viewAspect] is not usable the
     *    projection uses [AnalysisBridge.fallbackViewAspect], so a bracket is
     *    still drawn - placed approximately, because the fallback assumes the
     *    preview shows the whole buffer - instead of the feature disappearing.
     *    A visible box in the wrong place is something a user can report and a
     *    developer can fix; nothing at all is a dead feature.
     * 2. **A failure is logged once**, with every input of the projection (see
     *    [AnalysisBridge.geometryDescription]). The latch is cleared by the next
     *    successful projection, so a persistent failure is one line, not thirty
     *    a second, and a new failure after a recovery is still reported.
     * 3. **Zero area is a failure, not a rect.** [AnalysisBridge.projectToScreen]
     *    returns null for it, which is what makes this branch reachable at all.
     *
     * @param frameTarget the coach's target in normalised frame space.
     * @param frame the frame it was measured on; carries the two angles.
     * @return a drawable screen rect, or null when the projection failed.
     */
    private fun drawableTarget(frameTarget: DetectRect, frame: CoachFrame): DetectRect? {
        val aspect = if (hasUsableViewAspect()) {
            viewAspect
        } else {
            AnalysisBridge.fallbackViewAspect(frame)
        }
        val projected = AnalysisBridge.projectToScreen(
            target = frameTarget,
            frame = frame,
            viewAspect = aspect,
            scaleType = AnalysisBridge.scaleType,
            isFrontFacing = isFrontFacing,
        )
        if (projected != null) {
            geometryFailureLogged = false
            return projected
        }
        if (!geometryFailureLogged) {
            geometryFailureLogged = true
            Log.e(
                TAG,
                "Coach has a target but no drawable screen rect; " +
                    AnalysisBridge.geometryDescription(frameTarget, frame, aspect, isFrontFacing),
            )
        }
        return null
    }

    /**
     * Everything the UI thread may ask the analysis thread to do.
     *
     * Each request carries the moment it was queued, so the drain can tell a
     * request that is one frame old from one that survived a pause.
     */
    private sealed interface CoachRequest {

        /** [SystemClock.elapsedRealtime] when the request was queued, in ms. */
        val queuedAtMs: Long

        /**
         * The user asked for a scan.
         *
         * @property attempts how many frames have already failed to score a
         *   scene for this tap; bounded by [MAX_SCAN_ATTEMPTS].
         */
        data class Scan(
            override val queuedAtMs: Long,
            val attempts: Int,
            val geometryWaits: Int = 0,
        ) : CoachRequest

        /** The user left guidance. */
        data class Exit(override val queuedAtMs: Long) : CoachRequest

        /** A capture began; coaching stops until [CaptureFinished]. */
        data class CaptureStarted(override val queuedAtMs: Long) : CoachRequest

        /** A capture this bridge started has finished. */
        data class CaptureFinished(override val queuedAtMs: Long) : CoachRequest

        /**
         * The lens reported the ratio it actually applied.
         *
         * @property ratio the applied zoom ratio, already clamped by the lens.
         */
        data class ZoomApplied(
            val ratio: Float,
            override val queuedAtMs: Long,
        ) : CoachRequest
    }

    private companion object {

        /** Log tag for the one failure this class cannot report to the UI. */
        const val TAG = "CoachViewModel"

        /**
         * How long a queued scan stays valid.
         *
         * 1.5 s is about 45 frames: long enough that a scan which lands one or
         * two frames before the preview pauses still applies, short enough that
         * a scan queued before a background/resume cycle is dropped rather than
         * pointed at a scene the user left minutes ago.
         */
        const val MAX_SCAN_AGE_MS = 1_500L

        /**
         * How many frames a scan may wait for the preview's geometry.
         *
         * 90 frames is about 3 s at 30 fps: far longer than the gap between the
         * first analysis frame and the first layout pass (one or two frames), and
         * short enough that a screen which never reports its geometry fails with
         * one log line instead of holding a dead tap for the session.
         */
        const val MAX_GEOMETRY_WAIT_FRAMES = 90

        /**
         * How many frames a scan may fail to find a scene before the tap is
         * abandoned.
         *
         * The first frame after an exit or a rebuild has no scene, so one retry
         * is the normal case; the cap exists so a genuinely empty scene ends as
         * a no-op instead of re-queueing forever.
         */
        const val MAX_SCAN_ATTEMPTS = 3
    }
}
