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
import app.sightline.trace.Trace
import java.util.Locale
import kotlin.math.abs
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
 * attempts - and it ends on [ScanOutcome.NothingWorthFraming] with a reason, so
 * the caption can say "nothing worth framing here" instead of the screen simply
 * not changing.
 *
 * ## No scan ends in silence
 *
 * Every path out of a scan lands on a value the screen can draw: [ScanOutcome.Scanning]
 * while the work is in flight, [ScanOutcome.Found] when it produces a frame, and
 * [ScanOutcome.NothingWorthFraming] with a non-blank reason for each of the four ways it can end
 * without one - the scene never scored ([NOTHING_REASON_NO_SCENE]), the preview never reported its
 * geometry ([NOTHING_REASON_NO_GEOMETRY]), the queued tap went stale ([NOTHING_REASON_STALE]), and
 * the camera stopped delivering frames ([NOTHING_REASON_NO_FRAMES]). Three of those four used to
 * `return` with the UI state untouched, which is the reported defect: the user tapped, nothing
 * happened, and the app knew why and said nothing. [finishScanWithNothing] is the single funnel, so a
 * fifth way cannot be added without going through it.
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

    /**
     * True from the instant a scan is accepted until it either produces a frame or gives up.
     *
     * WHY this is a field rather than a value derived from the controller: "is a scan running" is not a
     * fact about the coach. The coach only knows about the frame it was last fed, so between the tap and
     * the next analysis frame it says nothing at all - which is exactly the window in which the user is
     * looking at an unchanged screen wondering whether the tap registered. Volatile because it is
     * written on the UI thread ([scan], [exitGuidance]) and read on the analysis thread ([publish]).
     */
    @Volatile
    private var scanInFlight: Boolean = false

    /**
     * Why the last scan ended with nothing to frame, or null when it found something or has not run.
     *
     * Kept beside [scanInFlight] rather than inside the coach because the reasons include ones the coach
     * never sees - a tap refused with no analysis frames, a tap that went stale in the queue, a preview
     * that never reported its geometry - and every one of them has to end up on screen as
     * [ScanOutcome.NothingWorthFraming] with a reason, never as silence.
     */
    @Volatile
    private var scanNothingReason: String? = null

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
     * The last mode this bridge published, so a transition is one line and not thirty a second.
     *
     * [publish] runs on every analysis frame, so the mode has to be compared rather than logged:
     * a session that sits in WATCHING for a minute is one event, not 1800.
     */
    private var lastPublishedMode: CoachMode? = null

    /**
     * True once this target has produced a capture, so a give-up can be told from a success.
     *
     * Volatile because it is set from two threads - a scan on the UI thread, a capture on main and
     * a publish on the analysis thread - and read by the analysis thread that decides whether to
     * report a give-up.
     */
    @Volatile
    private var captureEmittedForTarget: Boolean = false

    /** The last target rect written to the trace; a box that moves less than this is not news. */
    private var lastLoggedTarget: DetectRect? = null

    /**
     * The last screen rect the published UI state carried as a bracket, or null when it carried none.
     *
     * Kept only so a still bracket is one trace line instead of one per analysis frame - the same
     * reason [lastLoggedTarget] exists for the command stream.
     */
    private var lastPublishedTarget: DetectRect? = null

    /**
     * What the last publish said about the bracket: [BRACKET_NONE], [BRACKET_DRAWN] or
     * [BRACKET_DROPPED].
     *
     * A string rather than an enum so the state and the word written into the trace cannot drift
     * apart, and so a reader of the trace greps the same three words the code branches on.
     */
    private var lastBracketReport: String = BRACKET_NONE

    /** The last zoom command written to the trace, so a converging solver is one line per step. */
    private var lastLoggedZoomCommand: Float = -1f

    /**
     * The user tapped the sparkle, or the Scan mode label.
     *
     * Queued rather than executed here because the controller belongs to the
     * analysis thread. A scan that finds nothing ends on
     * [ScanOutcome.NothingWorthFraming] with a reason and puts "nothing worth
     * framing here" on the caption line, rather than being a no-op: a tap that
     * changes nothing on screen is indistinguishable from a tap that was never
     * delivered.
     *
     * Refused outright when the bound camera is not delivering analysis frames:
     * with no frames the queue never drains, so a queued scan would be a promise
     * the session cannot keep. The sparkle is drawn disabled in that case (see
     * [CoachUiState.canScan]); this is the same fact enforced at the boundary,
     * and the refusal is now visible rather than a log line the user never sees.
     */
    fun scan() {
        if (closed) return
        if (!session.analysisAvailable.value) {
            // The tap is accepted by the button only when the sparkle is enabled, so reaching here
            // means the two disagreed - or the frames stopped between the draw and the tap. Both
            // are bug signals, and both look identical to the user: "I tapped it and nothing
            // happened".
            Trace.warn(
                Trace.AREA_COACH,
                "scan.refused",
                "no analysis frames; the queue would never drain",
            )
            // WHY the state is written from the UI thread here, when every other write happens on the
            // analysis thread: with no analysis frames there is no publisher to race against - the
            // state is frozen - so this is the only way a refused tap can become visible at all.
            scanInFlight = false
            scanNothingReason = NOTHING_REASON_NO_FRAMES
            publishScanOutcomeFromUiThread()
            return
        }
        Trace.info(Trace.AREA_COACH, "scan.requested")
        // A new tap is a new question, so the previous "nothing here" answer comes off the screen before
        // the work starts - the caption can never contradict the busy sparkle beside it. Both flags are
        // set before the request is queued, so the first publish after the tap already reads Scanning.
        scanNothingReason = null
        scanInFlight = true
        // A new target is a new decision, so the coach gets its zoom back. Cleared here rather than
        // on exit or on capture because the user's ratio stays theirs until they ask the app to
        // look again - and cleared only once the scan is actually accepted, so a refused tap
        // cannot quietly hand the zoom back to the solver.
        mutableUserOverrideZoom.value = false
        captureEmittedForTarget = false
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
        val alreadyOverridden = mutableUserOverrideZoom.value
        mutableUserOverrideZoom.value = true
        // One line per takeover, not one per pointer event: this is called for every step of a
        // pinch, and the interesting fact is the moment the coach lost the zoom to the user.
        if (!alreadyOverridden) {
            Trace.info(
                Trace.AREA_COACH,
                "zoom.user-takeover",
                "ratio=" + formatRatio(ratio) + "; the coach's auto-zoom stands down",
            )
        }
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
        Trace.info(Trace.AREA_COACH, "guidance.exit")
        // Leaving guidance also cancels any scan still queued for this tap: the user asked for the frame
        // to go away, so the outcome returns to Idle rather than leaving a "nothing here" message they
        // never asked for on the caption line.
        scanInFlight = false
        scanNothingReason = null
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
        Trace.info(Trace.AREA_COACH, "capture.begin")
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
        if (!captureBegun) {
            Trace.warn(
                Trace.AREA_COACH,
                "capture.finish-ignored",
                "no capture was begun; the completion describes an exposure that never started",
            )
            return
        }
        Trace.info(Trace.AREA_COACH, "capture.finish")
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
        Trace.info(
            Trace.AREA_COACH,
            "coach.attached",
            "analysisAvailable=" + session.analysisAvailable.value +
                " zoomRange=" + zoomRangeDescription(),
        )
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
        Trace.info(Trace.AREA_COACH, "coach.detached")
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
        if (!viewAspect.isFinite() || viewAspect <= 0f) {
            Trace.warn(
                Trace.AREA_COACH,
                "geometry.refused",
                "viewAspect=" + viewAspect + " is not usable; the previous geometry stays",
            )
            return
        }
        if (this.viewAspect == viewAspect) return
        // A scan is refused until this arrives, so a session with no geometry is a scan that never
        // completes. One line, on change, is what makes that visible.
        Trace.info(Trace.AREA_COACH, "geometry.set", "viewAspect=" + formatRatio(viewAspect))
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
        lastLoggedTarget = null
        captureEmittedForTarget = false
        Trace.info(
            Trace.AREA_COACH,
            "controller.rebuilt",
            "reason=lens facing=" + (if (isFrontFacing) "front" else "back") +
                " zoomRange=" + zoomRangeDescription(),
        )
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
                    } else {
                        // The tap outlived the scene it was asked about. This was one of the two ways a
                        // scan used to vanish without trace; it now ends as a visible outcome with a
                        // reason instead of leaving the user tapping a sparkle that seems dead.
                        finishScanWithNothing(NOTHING_REASON_STALE)
                    }
                }

                is CoachRequest.Exit -> {
                    controller.reset()
                    instructionText = null
                    // Leaving guidance cancels the pending scan with it: Idle is the honest outcome for
                    // a look the user called off, not "nothing worth framing".
                    scanInFlight = false
                    scanNothingReason = null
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
                    Trace.error(
                        Trace.AREA_COACH,
                        "scan.dropped",
                        IllegalStateException("no usable preview geometry"),
                        "after " + MAX_GEOMETRY_WAIT_FRAMES + " frames, viewAspect=" + viewAspect +
                            "; setPreviewGeometry() is not being called from layout",
                    )
                }
                // The tap is over whatever the log said, so it ends on a value the caption can show.
                // Falling through to `continue` without this was a silent failure: the scan stopped
                // existing and the screen said nothing at all.
                finishScanWithNothing(NOTHING_REASON_NO_GEOMETRY)
                continue
            }
            val shown = controller.scan()
            if (shown == null) {
                // The retry rule is a pure function so it is asserted on a JVM rather than by tapping a
                // phone: another attempt leaves the outcome Scanning, the last one ends it on
                // NothingWorthFraming. Going quiet instead of ending on a value is the defect here.
                val outcome = scanOutcomeAfterFailedAttempt(
                    attemptsUsed = scan.attempts + 1,
                    maxAttempts = MAX_SCAN_ATTEMPTS,
                )
                if (outcome is ScanOutcome.NothingWorthFraming) {
                    // The tap was accepted and the scene never became scoreable: a wall, a lens
                    // cap, or a detector that found nothing. This is the line that answers "why
                    // does the sparkle do nothing on my phone" - and the state that answers it on
                    // the phone itself.
                    Trace.warn(
                        Trace.AREA_COACH,
                        "scan.failed",
                        "no scoreable scene after " + MAX_SCAN_ATTEMPTS + " attempts",
                    )
                    finishScanWithNothing(outcome.reason)
                } else {
                    requests.add(
                        CoachRequest.Scan(
                            queuedAtMs = SystemClock.elapsedRealtime(),
                            attempts = scan.attempts + 1,
                        ),
                    )
                }
                continue
            }
            // A frame was found: the sparkle stops being busy and the caption drops any "nothing here"
            // line from the previous tap in the same publish that draws the new bracket.
            scanInFlight = false
            scanNothingReason = null
            instructionText = null
            captureEmittedForTarget = false
            lastLoggedTarget = null
            Trace.info(
                Trace.AREA_COACH,
                "scan.produced",
                "rect=" + describeRect(shown.rect) + " mode=" + controller.mode.name,
            )
        }
    }

    /**
     * Ends the scan on screen: not busy any more, and "nothing worth framing here" if it found nothing.
     *
     * WHY every give-up funnels through one function: the four ways a scan can end without a frame - the
     * scene never scored, the preview never reported its geometry, the tap went stale in the queue, the
     * camera stopped delivering frames - each had its own `return` and three of them left the UI state
     * exactly as it was. One function means a fifth way cannot be added without landing here.
     *
     * @param reason why, in words - never blank, because a blank reason is a silent failure with extra
     *   steps.
     */
    private fun finishScanWithNothing(reason: String) {
        scanInFlight = false
        scanNothingReason = reason
        Trace.warn(Trace.AREA_COACH, "scan.nothing", "reason=" + reason)
    }

    /**
     * Re-derives the published outcome on the UI thread.
     *
     * Only for [scan]'s refusal, where no analysis frame will ever publish: with no frames the state is
     * frozen, so there is nothing to race and this is the only way the refusal can reach the caption.
     * Every other write happens inside [publish] on the analysis thread.
     */
    private fun publishScanOutcomeFromUiThread() {
        val current = _state.value
        _state.value = current.copy(
            scanOutcome = scanOutcomeOf(
                mode = current.mode,
                targetRect = current.targetRect,
                scanInFlight = scanInFlight,
                emptyReason = scanNothingReason,
            ),
        )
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
                is CoachCommand.Instruction -> {
                    // Only on a change: the controller re-issues the same caption on every frame it
                    // still applies to, and the trace is for the moments the screen changed.
                    if (command.text != instructionText) {
                        Trace.info(
                            Trace.AREA_COACH,
                            "instruction.changed",
                            "text=" + command.text + " verb=" + command.verb.name,
                        )
                    }
                    instructionText = command.text
                }

                CoachCommand.ClearGuidance -> {
                    if (instructionText != null) {
                        Trace.info(Trace.AREA_COACH, "command.clear-guidance")
                    }
                    instructionText = null
                }

                // The target's coordinates are re-derived from the snapshot by
                // publish(), so the command itself carries nothing to keep.
                is CoachCommand.ShowTarget -> logShowTarget(command.rect)

                is CoachCommand.SetZoom -> {
                    logZoomCommand(command.ratio)
                    effects.add(command)
                }

                CoachCommand.Capture -> {
                    Trace.info(
                        Trace.AREA_COACH,
                        "command.capture",
                        "mode=" + controller.mode.name + " autoCapture=true",
                    )
                    effects.add(command)
                }

                CoachCommand.HapticTick -> {
                    Trace.info(Trace.AREA_COACH, "command.haptic", "the framing locked")
                    effects.add(command)
                }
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
                    val allowed = autoZoomAllowed(userOverrode = mutableUserOverrideZoom.value)
                    if (!allowed) {
                        // The user owns the zoom for this target. Worth one line per step: a coach
                        // that stops zooming is otherwise indistinguishable from a solver that
                        // decided nothing, and this is the exact behaviour a user reported as
                        // "it never zooms back".
                        Trace.info(
                            Trace.AREA_COACH,
                            "zoom.suppressed",
                            "requested=" + formatRatio(effect.ratio) + "; the user owns the zoom",
                        )
                    }
                    if (allowed) {
                        // The applied ratio is the only true one: the session clamps
                        // every request to the lens's range, so a 4x device turns an
                        // 8x request into 4x. Feeding it back is what keeps the
                        // readout and the next step describing the lens instead of
                        // the request. Queued rather than written, because the
                        // controller is analysis-thread confined.
                        val applied = session.setZoomRatio(effect.ratio)
                        Trace.info(
                            Trace.AREA_COACH,
                            "zoom.command",
                            "requested=" + formatRatio(effect.ratio) +
                                " applied=" + (applied?.let(::formatRatio) ?: "refused"),
                        )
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
        if (captureInFlight) {
            // The controller latches its own capture, so this is the second guard firing: either a
            // burst of frames drained two commands, or a shutter press raced the automatic one.
            // Both are bugs the user sees as a duplicate photo.
            Trace.warn(
                Trace.AREA_COACH,
                "capture.suppressed",
                "a capture is already in flight; the second command was dropped",
            )
            return
        }
        captureInFlight = true
        captureBegun = true
        captureEmittedForTarget = true
        Trace.info(Trace.AREA_COACH, "capture.command", "auto-capture reached the shutter")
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
            Trace.error(Trace.AREA_COACH, "detector.close-failed", throwable)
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
        // The frame RIDES THE SCENE: draw where it is now, not where it was chosen.
        val frameTarget = snapshot.liveFrame ?: snapshot.targetFrame
        val target = if (frame != null && frameTarget != null) {
            drawableTarget(frameTarget = frameTarget, frame = frame)
        } else {
            null
        }

        logModeTransition(snapshot.mode)
        logPublishedTarget(frameTarget = frameTarget, drawn = target)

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
            // Derived here, from the same instant as the bracket and the caption, so the busy sparkle
            // and the "nothing worth framing" line cannot describe two different taps.
            scanOutcome = scanOutcomeOf(
                mode = snapshot.mode,
                targetRect = target,
                scanInFlight = scanInFlight,
                emptyReason = scanNothingReason,
            ),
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
            Trace.error(
                Trace.AREA_COACH,
                "target.unprojectable",
                IllegalStateException("a target exists but no screen rect could be derived"),
                AnalysisBridge.geometryDescription(frameTarget, frame, aspect, isFrontFacing),
            )
        }
        return null
    }

    /**
     * Writes a mode change, and reads a give-up out of the one transition that means it.
     *
     * WHY the ARMED -> GUIDING edge is the give-up signal: the controller latches a bounded attempt
     * and, when it runs out of budget, replaces the caption with the hand-over instruction and stops
     * lighting the ring for the rest of that target - which is exactly this edge, with no capture
     * emitted. A drift out of alignment produces the same edge, which is why the line says what it
     * observed rather than asserting a verdict, and why the caption line next to it confirms which
     * of the two it was.
     */
    private fun logModeTransition(mode: CoachMode) {
        val previous = lastPublishedMode
        lastPublishedMode = mode
        if (previous == mode) return
        Trace.info(
            Trace.AREA_COACH,
            "mode.changed",
            (previous?.name ?: "none") + "->" + mode.name +
                " target=" + (if (controller.snapshot().targetFrame != null) "yes" else "no"),
        )
        // ARMED -> CAPTURING is the capture succeeding, not a give-up. The old test was
        // `mode != ARMED`, which counted the capture itself as a give-up and wrote a warning
        // 1 ms after every automatic photo (see the 0.9.7 session: capture at 16.851, this
        // warning at 16.852).
        val gaveUp = mode == CoachMode.GUIDING || mode == CoachMode.WATCHING || mode == CoachMode.OFF
        if (previous == CoachMode.ARMED && gaveUp && !captureEmittedForTarget) {
            Trace.warn(
                Trace.AREA_COACH,
                "autocapture.gaveup",
                "left ARMED without capturing; the hand-over caption is on screen" +
                    " (a drift out of alignment looks the same - see the instruction line)",
            )
        }
    }

    /**
     * Writes whether the state the overlay is about to draw actually carries a bracket, and why not
     * when it does not.
     *
     * WHY this event exists: a whole 92-second session on a vivo I2203 went by with the user saying
     * the yellow bracket was never drawn, and the trace could not settle it, because the bracket had
     * no event of its own. Everything around it was recorded - `command.show-target`, `mode.changed`,
     * `instruction.changed`, every zoom - so the log showed a coach that was plainly working while
     * the one artefact the user was looking for was absent from the record entirely. "Is the bracket
     * on screen?" has to be answerable from the trace alone.
     *
     * The two answers are therefore told apart at the point the UI state carries them:
     *
     * - `coach.target.drawn`, with the SCREEN rect the overlay draws and the FRAME-space target it
     *   was projected from, so a bracket drawn in the wrong place is visible in the numbers rather
     *   than only in a screenshot.
     * - `coach.target.dropped`, with the reason, whenever the state carries no drawable rect -
     *   either because the coach holds no target any more, or because it holds one that could not
     *   be projected. The second is a BUG and is logged as a warning: a target the user cannot see
     *   is the same as no target.
     *
     * Latched on what was last reported, so a session that sits on one composition writes one line
     * per state change and one per visible movement, not thirty a second.
     *
     * @param frameTarget the coach's target in normalised frame space, or null when it holds none.
     * @param drawn the same target as the overlay will draw, or null when nothing is drawable.
     */
    private fun logPublishedTarget(frameTarget: DetectRect?, drawn: DetectRect?) {
        if (frameTarget != null && drawn != null) {
            val previous = lastPublishedTarget
            val moved = previous == null || movedEnough(previous, drawn)
            if (lastBracketReport == BRACKET_DRAWN && !moved) return
            lastBracketReport = BRACKET_DRAWN
            lastPublishedTarget = drawn
            Trace.info(
                Trace.AREA_COACH,
                "coach.target.drawn",
                "rect=" + describeRect(drawn) + " from target=" + describeRect(frameTarget),
            )
            return
        }

        lastPublishedTarget = null
        // Nothing was drawn and nothing is held: the ordinary idle state, not news.
        if (frameTarget == null && lastBracketReport == BRACKET_NONE) return
        if (lastBracketReport == BRACKET_DROPPED) return
        lastBracketReport = BRACKET_DROPPED
        val reason = if (frameTarget == null) {
            "reason=no-target; the coach holds no target, so the overlay has nothing to draw"
        } else {
            "reason=projection-failed; target=" + describeRect(frameTarget) +
                " produced no screen rect, so NO bracket is on screen"
        }
        Trace.warn(Trace.AREA_COACH, "coach.target.dropped", reason)
    }

    /**
     * True when [rect] has moved at least [TARGET_LOG_STEP] from [previous] on some edge.
     *
     * Same threshold the command-stream log uses, so the two lines in a trace agree about what
     * counts as "the bracket moved".
     */
    private fun movedEnough(previous: DetectRect, rect: DetectRect): Boolean =
        abs(previous.left - rect.left) >= TARGET_LOG_STEP ||
            abs(previous.top - rect.top) >= TARGET_LOG_STEP ||
            abs(previous.right - rect.right) >= TARGET_LOG_STEP ||
            abs(previous.bottom - rect.bottom) >= TARGET_LOG_STEP

    /** One line per target that moved enough to be worth drawing, so motion is not a log flood. */
    private fun logShowTarget(rect: DetectRect) {
        val previous = lastLoggedTarget
        lastLoggedTarget = rect
        if (previous != null &&
            abs(previous.left - rect.left) < TARGET_LOG_STEP &&
            abs(previous.top - rect.top) < TARGET_LOG_STEP &&
            abs(previous.right - rect.right) < TARGET_LOG_STEP &&
            abs(previous.bottom - rect.bottom) < TARGET_LOG_STEP
        ) {
            return
        }
        Trace.info(Trace.AREA_COACH, "command.show-target", "rect=" + describeRect(rect))
    }

    /** One line per visible zoom step the solver asks for; see [lastLoggedZoomCommand]. */
    private fun logZoomCommand(ratio: Float) {
        val previous = lastLoggedZoomCommand
        if (previous >= 0f && abs(ratio - previous) < ZOOM_LOG_STEP) return
        lastLoggedZoomCommand = ratio
        Trace.info(Trace.AREA_COACH, "command.set-zoom", "ratio=" + formatRatio(ratio))
    }

    /** A rect as `0.10,0.20,0.40,0.50`, the four edges in normalised coordinates. */
    private fun describeRect(rect: DetectRect): String = String.format(
        Locale.ROOT,
        "%.2f,%.2f,%.2f,%.2f",
        rect.left,
        rect.top,
        rect.right,
        rect.bottom,
    )

    /** A ratio as two decimals, so two lines can be compared by eye. */
    private fun formatRatio(ratio: Float): String = String.format(Locale.ROOT, "%.2f", ratio)

    /** The bound lens's zoom range, or `unknown` when it cannot be read. */
    private fun zoomRangeDescription(): String {
        val range = session.zoomRange ?: return "unknown"
        return formatRatio(range.start) + ".." + formatRatio(range.endInclusive)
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
         * How far a target must move before it is worth a trace line, in normalised units.
         *
         * The controller re-issues `ShowTarget` whenever the mapped rect changes, which on a moving
         * subject is every frame. 2% of the frame is below what the overlay can visibly move, so
         * nothing a reader would notice is suppressed - but a minute of tracking costs a handful of
         * lines instead of 1800.
         */
        const val TARGET_LOG_STEP = 0.02f

        /** The three words [logPublishedTarget] writes, and branches on. */
        const val BRACKET_NONE = "none"

        /** See [BRACKET_NONE]. */
        const val BRACKET_DRAWN = "drawn"

        /** See [BRACKET_NONE]. */
        const val BRACKET_DROPPED = "dropped"

        /** The smallest zoom command worth a line; matches the camera session's own gate. */
        const val ZOOM_LOG_STEP = 0.05f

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
