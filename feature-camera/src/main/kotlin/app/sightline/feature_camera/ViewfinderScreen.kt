package app.sightline.feature_camera

import android.util.Log
import androidx.camera.core.CameraSelector
import androidx.camera.core.ExperimentalUseCaseApi
import androidx.camera.core.ImageCapture
import androidx.camera.view.PreviewView
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import app.sightline.camera.aspect.ShotAspect
import app.sightline.camera.capabilities.CameraCapabilities
import app.sightline.camera.session.CameraSession
import app.sightline.coach.CoachMode
import app.sightline.core_ui.components.Shutter
import app.sightline.core_ui.components.SightlineChip
import app.sightline.core_ui.components.chromeScrim
import app.sightline.core_ui.icons.SightlineIcons
import app.sightline.core_ui.theme.MinTouchTarget
import app.sightline.core_ui.theme.Radius
import app.sightline.core_ui.theme.SightlineColors
import app.sightline.core_ui.theme.SightlineTokens
import app.sightline.core_ui.theme.Space
import app.sightline.feature_camera.zoom.pinchToRatio
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val TAG = "ViewfinderScreen"

// ---- Copy -----------------------------------------------------------------
// No sentence appears in the viewfinder at rest; these strings exist only as
// accessibility labels, which is where a camera app is allowed to be verbose.

private const val FlipLensDescription = "Switch camera"
private const val ScanDescription = "Scan the scene for a frame"
private const val ScanUnavailableDescription = "Scan. This camera cannot analyse frames"
private const val GridDescription = "Framing grid"
private const val PhotoModeDescription = "Photo"
private const val ScanModeDescription = "Scan"
private const val LibraryDescription = "Open library"
private const val LibraryUnavailableDescription = "Library. Not available yet."
private const val TimerDescription = "Timer. Not available yet."
private const val ProControlsDescription = "Pro controls"
private const val ProControlsPlaceholderDescription = "Pro controls. Not available yet."
private const val RetryDescription = "Try opening the camera again"

// ---- Layout, from docs/UI_SPEC.md (411 x 914 dp reference) -----------------

/** Top bar: aspect, flash, grid, timer. */
private val TopBarHeight = 56.dp

/**
 * Pure black dead space above and below the photo frame.
 *
 * The spec's central claim is that the chrome never covers the picture. This gap
 * is what makes that possible on a screen whose aspect does not divide evenly:
 * the frame is contain-fitted into the stage that is left, and the leftover is
 * black rather than chrome.
 */
private val FrameDeadSpace = 35.dp

/** Padding at the outer edge of every row, and under the mode strip. */
private val EdgePadding = 12.dp

/** The hint row's own height. */
private val HintRowHeight = 32.dp

/**
 * The band the hint row lives in: the 8 dp gap above it, the 32 dp row, and the
 * 8 dp gap below it.
 *
 * 48 dp, which is exactly the scan button's touch target - so the sparkle sits
 * in that band at the trailing edge, above the flip and never on the photo,
 * without adding a row the spec does not have.
 */
private val HintBandHeight = 48.dp

/** Shutter row: thumb 40 | SHUTTER 66 | flip 48, inside an 88 dp band. */
private val ShutterRowHeight = 88.dp

/** Mode strip: Photo · Scan. */
private val ModeStripHeight = 32.dp

/** Gap between the shutter row and the mode strip. */
private val RowGap = 8.dp

/** The library thumb, per the spec's bottom row. */
private val LibraryThumbSize = 40.dp

/** Photo frame aspect: 3:4, taller than it is wide, full width on the reference device. */
private const val FRAME_ASPECT = 3f / 4f

/** Caption crossfade in the hint row, per the spec's motion table. */
private const val HintCrossfadeMs = 150

/** Capture flash: a 12% peak over 180 ms. Never enough to blind. */
private const val CaptureFlashMs = 180
private const val CaptureFlashPeak = 0.12f

/** How long a capture flash is held at its peak before it fades out. */
private const val CaptureFlashHoldMs = 60L

// ---- Typography: the five roles the spec allows ---------------------------

/** Guidance captions: 14sp/500. */
private val CaptionStyle = TextStyle(
    fontSize = 14.sp,
    fontWeight = FontWeight.Medium,
    letterSpacing = 0.1.sp,
)

/** Mode labels: 13sp/600. */
private val ModeLabelStyle = TextStyle(
    fontSize = 13.sp,
    fontWeight = FontWeight.SemiBold,
    letterSpacing = 0.2.sp,
)

/** HUD readouts: 12sp/500, tabular figures so a changing number does not jitter. */
private val ReadoutStyle = TextStyle(
    fontSize = 12.sp,
    fontWeight = FontWeight.Medium,
    fontFeatureSettings = "tnum",
)

/**
 * Where the camera binding has got to. Private because it is an implementation
 * detail of the binding effect; the screen exposes it only as a [ViewfinderState].
 */
private enum class BindingPhase {
    Idle,
    Starting,
    Bound,
    Failed,
}

/**
 * The viewfinder: a framed live preview, black chrome around it, and the coach
 * wired to the shutter.
 *
 * ## The layout, and the rule it exists to keep
 *
 * The screen is a vertical stack, exactly as `docs/UI_SPEC.md` specifies:
 * the status inset, a 56 dp top bar, the photo frame contain-fitted into the
 * stage that is left (with 35 dp of pure black above and below it), then
 * 12 / 32 / 8 / 88 / 8 / 32 / 12 and the navigation inset. Every control lives
 * in that black dead space or in the bars, which is what makes the spec's
 * central claim true: **the chrome never covers the photo frame at rest**.
 *
 * The previous version of this screen was full-bleed - the preview ran under the
 * controls, and the controls floated on top of the image behind 55% scrims. That
 * is a legitimate design, but it is not this product's: with a target bracket,
 * a caption and a shutter ring all competing with the picture, the user cannot
 * tell which marks belong to the photo and which to the app. Framing the preview
 * in black settles it - anything on the picture is guidance, anything in the
 * black is a control.
 *
 * ## What the chrome is made of
 *
 * Every control is a 48 dp target wrapping a 24 dp [SightlineIcons] glyph drawn
 * on a `Canvas`, over the spec's 55% scrim. There is not one text button and not
 * one Material icon: text appears only as the mode labels (`Photo` · `Scan`), as
 * the guidance caption, and as the zoom readout - the three roles the spec
 * allows in a viewfinder. The shutter is the real [Shutter] from `core-ui`: a
 * 66 dp ring and disc in an 88 dp target, with the 90/180 ms press.
 *
 * ## The loop
 *
 * The sparkle (bottom-right, above the flip) calls [CoachViewModel.scan]. From
 * then on the coach owns the screen: the yellow bracket appears at the aesthetic
 * target, the caption in the hint row says how to move the phone, the lens zooms
 * itself to fill the target, and when the framing is aligned the shutter grows
 * its accent ring, one haptic fires, and the capture happens by itself - once.
 * Tapping outside the bracket, or the sparkle again, leaves guidance.
 *
 * ## Edge-to-edge
 *
 * The host window is switched to draw behind the system bars from a
 * DisposableEffect and restored on dispose, and the stack compensates with
 * `statusBarsPadding` / `navigationBarsPadding`. The spec's 24 dp status inset is
 * the reference device's value; taking the real inset instead is what keeps the
 * top bar clear of a cutout.
 *
 * @param modifier applied to the root box.
 * @param initialLensFacing lens to open with, using `CameraSelector.LENS_FACING_*`.
 * @param capabilitiesOf maps the camera module's report plus the session's lens count to the
 *   controls that may be drawn. The second argument is `session.canFlipLens`: whether a second
 *   lens exists is a fact about the device that the per-lens report cannot carry, and it used to be
 *   a hardcoded `true`, which drew a flip button that could only ever fail.
 * @param onCapture suspends until the capture has been WRITTEN, not merely requested. The screen
 *   holds the shutter disabled and the coach in `CAPTURING` until it returns, so a double tap
 *   cannot produce two photographs and the coach cannot resume guidance mid-exposure; a host that
 *   returns as soon as the request is queued re-opens both holes.
 * @param onAspectSelected receives the shot shape a capture should be cropped to.
 * @param onOpenProControls opens the manual-controls panel; null draws it disabled.
 * @param onCaptureError receives anything [onCapture] throws (other than cancellation).
 * @param onSessionReady hands the bound session to the host, which needs it to reach the capture
 *   use case at shutter time.
 * @param onOpenLibrary opens the library from the thumb; null draws it disabled. Optional so an
 *   existing host keeps compiling.
 */
@OptIn(ExperimentalUseCaseApi::class)
@Composable
@Suppress("DEPRECATION")
fun ViewfinderScreen(
    modifier: Modifier = Modifier,
    initialLensFacing: Int = CameraSelector.LENS_FACING_BACK,
    capabilitiesOf: (CameraCapabilities?, Boolean) -> ViewfinderCapabilities =
        ::viewfinderCapabilitiesOf,
    onCapture: suspend () -> Unit,
    onAspectSelected: (ShotAspect) -> Unit = {},
    onOpenProControls: (() -> Unit)? = null,
    onCaptureError: (Throwable) -> Unit = {},
    onSessionReady: (CameraSession) -> Unit = {},
    onOpenLibrary: (() -> Unit)? = null,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    val permission = rememberCameraPermissionState()
    val haptics = LocalHapticFeedback.current

    // The view is created once and handed to both the AndroidView host and the session. Creating a
    // View here is not camera work: no binding, no surface request, nothing that touches the sensor.
    val previewView = remember(context) {
        PreviewView(context).apply {
            // FILL_CENTER fills the frame and crops the overflow. The frame is 3:4 and the sensor is
            // usually 4:3, so something has to be cropped; cropping here rather than letterboxing
            // keeps the picture edge-to-edge inside its own box, which is what the frame is for.
            scaleType = PreviewView.ScaleType.FILL_CENTER
            // COMPATIBLE renders through a TextureView, which composites correctly inside Compose
            // and under our overlay canvases. PERFORMANCE mode uses a SurfaceView, which punches a
            // hole in the window; on several OEM builds that hole is not repositioned after a
            // Compose layout pass and the result is a black frame or a preview drawn over the
            // controls. The extra copy is worth a viewfinder that always shows the image.
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
        }
    }

    // Construction only. Nothing is bound and no sensor is opened until the LaunchedEffect below.
    val session = remember(previewView, lifecycleOwner) {
        CameraSession(
            context = context,
            lifecycleOwner = lifecycleOwner,
            previewView = previewView,
            initialLensFacing = initialLensFacing,
        )
    }

    // Mandatory teardown. Without this the process keeps the camera sensor open after the screen
    // leaves composition, and the next app that opens the camera - including our own gallery
    // preview - fails with "camera in use".
    DisposableEffect(session) {
        onDispose { session.stop() }
    }

    // Hand the session to the host so it can reach the bound ImageCapture use case at shutter
    // time. The screen still creates and destroys the session - this is a read-only seam.
    LaunchedEffect(session) { onSessionReady(session) }

    var phase by remember(session) { mutableStateOf(BindingPhase.Idle) }
    var retryToken by remember(session) { mutableStateOf(0) }
    var capturing by remember { mutableStateOf(false) }
    var flipInFlight by remember { mutableStateOf(false) }
    var gridVisible by remember { mutableStateOf(false) }
    var flashEnabled by remember { mutableStateOf(false) }
    // There is deliberately no local `isFrontFacing` here. The bracket's mirroring is a
    // fact about the sensor, and the sensor belongs to the session: the screen used to keep
    // its own boolean, flip it optimistically, and hand it down, so after a failed switch the
    // guidance was mirrored onto the opposite side of the screen from the subject. The bridge
    // now reads `session.activeLensFacing` itself.

    val rawCapabilities by session.capabilities.collectAsState()
    // Observed directly from the session rather than only through the coach's published state: with
    // no analysis frames the coach never publishes, so the state can lag the truth exactly when the
    // sparkle needs to be disabled.
    val analysisAvailable by session.analysisAvailable.collectAsState()
    // Keyed on the session's lens count as well: the flip affordance comes from the
    // device's lens list, not from the per-lens report.
    val capabilities = remember(rawCapabilities, session.canFlipLens, capabilitiesOf) {
        capabilitiesOf(rawCapabilities, session.canFlipLens)
    }

    // Keyed on `capabilities`, so switching lens re-seeds the selection: an aspect the old lens
    // could deliver may not exist on the new one.
    var selectedAspect by remember(capabilities) { mutableStateOf(capabilities.defaultAspect) }

    // Tells the caller which shape captures should use, including the initial default, so the
    // capture crop and the highlighted aspect control can never disagree.
    LaunchedEffect(selectedAspect) {
        selectedAspect?.let { aspect -> onAspectSelected(aspect) }
    }

    // Binding lives in an effect, never in the composition body: the body can run many times per
    // frame, and binding a camera on every recomposition would be catastrophic.
    LaunchedEffect(session, permission.isGranted, retryToken) {
        if (!permission.isGranted) {
            session.stop()
            phase = BindingPhase.Idle
            return@LaunchedEffect
        }
        phase = BindingPhase.Starting
        session.start()
        phase = if (session.isRunning) BindingPhase.Bound else BindingPhase.Failed
    }

    // Flash is a property of the capture use case, so it has to be re-applied whenever the use case
    // is rebuilt - which is what a lens switch does.
    LaunchedEffect(session, capabilities, flashEnabled) {
        if (!capabilities.hasFlash) {
            flashEnabled = false
            return@LaunchedEffect
        }
        val imageCapture = session.imageCapture ?: return@LaunchedEffect
        val mode = if (flashEnabled) ImageCapture.FLASH_MODE_ON else ImageCapture.FLASH_MODE_OFF
        try {
            withContext(Dispatchers.Main.immediate) {
                imageCapture.flashMode = mode
            }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (throwable: Throwable) {
            // The use case can be unbound between the read and the write (host stopped, lens
            // switched). A flash that did not apply is not worth interrupting the user for.
            Log.w(TAG, "Could not apply flash mode $mode", throwable)
        }
    }

    EdgeToEdgeEffect()

    val state: ViewfinderState = when {
        !permission.isGranted && permission.isPermanentlyDenied ->
            ViewfinderState.PermissionDenied(canAskAgain = false)
        !permission.isGranted && permission.hasRequestedOnce ->
            ViewfinderState.PermissionDenied(canAskAgain = true)
        !permission.isGranted -> ViewfinderState.RequestingPermission
        phase == BindingPhase.Bound -> ViewfinderState.Ready(capabilities)
        phase == BindingPhase.Failed -> ViewfinderState.Failed(ViewfinderFailure.CameraUnavailable)
        phase == BindingPhase.Starting -> ViewfinderState.Starting
        else -> ViewfinderState.Idle
    }

    val controlsEnabled = state is ViewfinderState.Ready

    // ---- The coach ------------------------------------------------------
    //
    // The capture action is passed to the coach as a lambda, but the lambda needs the coach to
    // report completion, so one of the two has to be filled in after the other exists. A remembered
    // holder is the least clever way to break that cycle: the coach always calls through it, and it
    // points at whatever the latest composition built.
    val captureBridge = remember(session) { mutableStateOf<() -> Unit>({ }) }
    val coach = remember(session) {
        CoachViewModel(
            context = context,
            session = session,
            onCapture = { captureBridge.value() },
        )
    }
    val coachState by coach.state.collectAsState()

    // The tap gesture is installed once (see the pointerInput below), so it must read the current
    // state rather than the one captured when the gesture was installed.
    val latestCoachState by rememberUpdatedState(coachState)

    /**
     * Takes one photo, unless one is already in flight or the camera is not ready.
     *
     * The guard is checked and set synchronously, before the coroutine is launched, so a second tap
     * in the same frame sees `capturing == true` and is dropped. The coach's own latch is the
     * second guard: it emits `Capture` at most once per target, so the auto-capture path cannot
     * double-fire even if this flag were somehow cleared early.
     *
     * A rejected request reports NOTHING. WHY: reporting `onCaptureFinished()` for a capture that
     * was never begun ended `CAPTURING` underneath the real exposure - the coach re-armed within a
     * frame, issued `SetZoom` while the sensor was busy and flashed instructions at a user who was
     * holding still. Only the capture that actually started may report its own completion.
     */
    fun runCapture() {
        if (capturing || !controlsEnabled) return
        capturing = true
        coach.beginCapture()
        scope.launch {
            try {
                onCapture()
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (throwable: Throwable) {
                onCaptureError(throwable)
            } finally {
                // Released when the capture has been written, which is what `onCapture`'s
                // contract now says it awaits.
                capturing = false
                coach.onCaptureFinished()
            }
        }
    }

    SideEffect { captureBridge.value = { runCapture() } }

    // Attached once the camera is actually bound, and again after a rebind (a lens switch rebuilds
    // the use cases), so the analyser is never handed to a session that has nothing to give it.
    LaunchedEffect(coach, phase) {
        if (phase == BindingPhase.Bound) coach.attach()
    }

    DisposableEffect(coach) {
        onDispose { coach.close() }
    }

    // One haptic per alignment, and only per alignment: the coach emits the tick once per lock, so
    // this collector can forward it without counting anything itself.
    LaunchedEffect(coach) {
        coach.haptics.collect {
            haptics.performHapticFeedback(HapticFeedbackType.GestureThresholdActivate)
        }
    }

    // The capture flash: 0 -> 12% -> 0 over 180 ms. Driven by `capturing` rather than by the
    // coach's mode so a manual shutter press flashes exactly like an automatic one.
    var flashHeld by remember { mutableStateOf(false) }
    LaunchedEffect(capturing) {
        if (capturing) {
            flashHeld = true
            delay(CaptureFlashHoldMs)
            flashHeld = false
        }
    }
    val flashAlpha by animateFloatAsState(
        targetValue = if (flashHeld) CaptureFlashPeak else 0f,
        animationSpec = tween(durationMillis = CaptureFlashMs),
        label = "captureFlash",
    )

    // Guidance is what the coach is DOING, not what happens to be on screen. After a capture the
    // bracket stays up as a record of where the shot was taken from, and treating that as active
    // guidance drew the level over it and turned the sparkle into a cancel button.
    val guidanceActive = coachState.isGuiding

    // The ring is the app's "about to fire" signal, so it is gated on the latch as well as on the
    // solver: an armed ring over a shutter the coach will refuse is a lie about the next instant.
    val shutterArmed = coachState.armed && coachState.canCapture

    // No analysis frames means the request queue never drains, so a tap on the sparkle cannot
    // complete. It is drawn disabled, with a description that says why, instead of doing nothing.
    val scanEnabled = controlsEnabled && analysisAvailable

    // ---- Zoom -----------------------------------------------------------
    //
    // The readout is the ratio the LENS reports, never the ratio the coach asked for and never the
    // one the last gesture requested. A 4x lens asked for 8x is at 4x, and the number on screen has
    // to describe the picture the user is about to take; anything else is a small lie that makes
    // the whole control untrustworthy.
    val appliedZoomRatio by session.zoomRatio.collectAsState()

    // Read from the session rather than from a constant, and re-read when the binding changes: the
    // range is a fact about the lens that is bound, so a flip can change it, and a lens that cannot
    // zoom must not be offered a chip row.
    val zoomRange: ClosedFloatingPointRange<Float>? = remember(capabilities, phase) {
        session.zoomRange
    }

    // True once the user has taken the zoom for this target; the coach stops applying its own.
    val userOverrideZoom by coach.userOverrideZoom.collectAsState()

    val zoom: ZoomUiState = remember(zoomRange, appliedZoomRatio, userOverrideZoom) {
        zoomUiStateOf(
            range = zoomRange,
            appliedRatio = appliedZoomRatio,
            userOverride = userOverrideZoom,
        )
    }

    // The gesture is installed once, so it reads the live range and ratio through these rather than
    // through the values captured when it was installed - the same reason the tap handler uses
    // `latestCoachState`. A pinch that clamped to a range from two lens switches ago would refuse
    // ratios the current lens can reach.
    val latestZoomRange = rememberUpdatedState(zoomRange)
    val latestZoomRatio = rememberUpdatedState(zoom.ratio)

    // Shared with the tap handler so a two-finger pinch can never be read as a tap, whatever order
    // the two pointer detectors see the event in. Touched only from pointer handlers, which run on
    // the main thread.
    val zoomGesture = remember { ZoomGestureFlag() }

    /**
     * Applies a ratio the user asked for, and stands the coach down for this target.
     *
     * Both halves are required and neither is optional: applying the ratio without raising the
     * override leaves the coach free to pull the lens back on the next frame, which is exactly the
     * "if I want to zoom out, it is not coming back" report this change exists to fix.
     *
     * Fire-and-forget on purpose: the session clamps and applies on the main thread, and the
     * applied value comes back through `session.zoomRatio`, so the readout and the active chip are
     * driven by the camera rather than by this call.
     */
    fun applyUserZoom(ratio: Float) {
        session.applyGestureZoom(ratio)
        coach.onUserZoom(ratio)
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            // The stage surround: pure black, so the photo frame is the only lit rectangle.
            .background(SightlineColors.Ink),
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding(),
        ) {
            TopBar(
                capabilities = capabilities,
                flashEnabled = flashEnabled,
                gridVisible = gridVisible,
                selectedAspect = selectedAspect,
                enabled = controlsEnabled,
                onToggleFlash = {
                    flashEnabled = !flashEnabled
                    haptics.performHapticFeedback(
                        if (flashEnabled) HapticFeedbackType.ToggleOn else HapticFeedbackType.ToggleOff,
                    )
                },
                onToggleGrid = {
                    gridVisible = !gridVisible
                    haptics.performHapticFeedback(
                        if (gridVisible) HapticFeedbackType.ToggleOn else HapticFeedbackType.ToggleOff,
                    )
                },
                onCycleAspect = {
                    val options = capabilities.shotAspects
                    if (options.size > 1) {
                        val index = options.indexOf(selectedAspect)
                        selectedAspect = options[(index + 1) % options.size]
                        haptics.performHapticFeedback(HapticFeedbackType.SegmentTick)
                    }
                },
                onOpenProControls = onOpenProControls,
            )

            // The stage: everything between the top bar and the hint band, with the photo frame
            // contain-fitted into it and 35 dp of black left over on each side of the frame.
            BoxWithConstraints(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(vertical = FrameDeadSpace),
            ) {
                // Contain-fit a 3:4 box: the width may not exceed the stage, and the height may not
                // either, so whichever limit binds first decides both.
                val frameWidth = minOf(maxWidth, maxHeight * FRAME_ASPECT)
                val frameHeight = frameWidth / FRAME_ASPECT

                LaunchedEffect(coach, frameWidth, frameHeight) {
                    // The facing is not passed down: the bridge reads it from the session, which is
                    // the only party that knows which sensor is delivering frames.
                    coach.setPreviewGeometry(
                        viewAspect = frameWidth / frameHeight,
                    )
                }

                Box(
                    modifier = Modifier
                        .size(frameWidth, frameHeight)
                        .align(Alignment.Center)
                        .clipToBounds()
                        .pointerInput(Unit) {
                            // A tap anywhere but inside the target is "I am done": it is the only
                            // gesture on the picture, and it must not be swallowed by the preview.
                            //
                            // Keyed on Unit on purpose. Keying it on `coachState.targetRect` tore
                            // the detector down and re-installed it at frame rate, because the box
                            // moves on every guidance frame - and a tap that began during the swap
                            // was dropped. The state is read through rememberUpdatedState instead,
                            // so the closure is current without re-keying the gesture.
                            detectTapGestures { offset ->
                                // A pinch is not a tap: the second finger landing is the user
                                // zooming, and dismissing guidance under their fingers would be a
                                // bug they could see.
                                if (zoomGesture.active) return@detectTapGestures
                                val state = latestCoachState
                                if (state.mode == CoachMode.OFF) return@detectTapGestures
                                val target = state.targetRect
                                val inside = target != null &&
                                    offset.x >= target.left * size.width &&
                                    offset.x <= target.right * size.width &&
                                    offset.y >= target.top * size.height &&
                                    offset.y <= target.bottom * size.height
                                if (!inside) coach.exitGuidance()
                            }
                        }
                        // Pinch to zoom. Installed as its own detector so the tap above keeps
                        // working: this one consumes nothing until a second finger is down, so a
                        // single-finger tap is never stolen by the zoom.
                        .zoomPinch(
                            rangeState = latestZoomRange,
                            ratioState = latestZoomRatio,
                            flag = zoomGesture,
                            // The override is raised the instant the second finger lands, before any
                            // ratio changes: the user has taken the zoom, so the coach stands down
                            // now rather than after the next frame it would have zoomed on.
                            onZoomStart = { startRatio -> coach.onUserZoom(startRatio) },
                            onZoom = { ratio -> applyUserZoom(ratio) },
                            // Commit: the final ratio is applied once more so the lens is left
                            // exactly where the gesture ended, even if an intermediate step was
                            // dropped while the main thread was busy.
                            onZoomEnd = { ratio -> applyUserZoom(ratio) },
                        ),
                ) {
                    PreviewLayer(previewView = previewView, modifier = Modifier.fillMaxSize())

                    ViewfinderOverlay(
                        modifier = Modifier.fillMaxSize(),
                        gridVisible = gridVisible,
                        // The level sits over the middle of the picture, so it is only allowed
                        // while the user is being coached - never at rest.
                        levelVisible = guidanceActive,
                        targetRect = coachState.targetRect,
                        armed = shutterArmed,
                    )

                    if (flashAlpha > 0f) {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .background(Color.White.copy(alpha = flashAlpha)),
                        )
                    }
                }
            }

            // The spec's 12 dp padding between the photo frame's dead space and the hint row.
            Spacer(modifier = Modifier.height(EdgePadding))

            HintBand(
                caption = coachState.instruction,
                readout = zoom.readout,
                guidanceActive = guidanceActive,
                scanEnabled = scanEnabled,
                onScan = {
                    // A tap on the sparkle always means "scan". Leaving guidance is the tap on the
                    // picture and the Photo label; making the sparkle cancel meant that after any
                    // scan or capture it dropped the box and a third tap was needed to scan again.
                    coach.scan()
                    haptics.performHapticFeedback(HapticFeedbackType.SegmentTick)
                },
            )

            // The zoom stops, directly above the shutter where a thumb reaches them. Drawn only
            // when the lens offers a choice: a single chip cannot change anything and reads as a
            // broken control (the same rule the aspect chips follow).
            if (zoom.showsStops) {
                Spacer(modifier = Modifier.height(RowGap))

                ZoomStops(
                    zoom = zoom,
                    enabled = controlsEnabled,
                    onSelect = { stop ->
                        applyUserZoom(stop)
                        haptics.performHapticFeedback(HapticFeedbackType.SegmentTick)
                    },
                )
            }

            ShutterRow(
                shutterEnabled = controlsEnabled && !capturing,
                armed = shutterArmed,
                canFlipLens = capabilities.canFlipLens,
                flipEnabled = controlsEnabled && !flipInFlight,
                libraryAvailable = onOpenLibrary != null,
                onShutter = { runCapture() },
                onFlipLens = {
                    if (!flipInFlight) {
                        flipInFlight = true
                        scope.launch {
                            // The result decides everything. switchLens() leaves the session fully
                            // stopped when the rebind fails, so an optimistic flip left the UI on
                            // the front lens while frames came from the back one: the bracket was
                            // mirrored onto the wrong side of the screen, the preview was black and
                            // every shutter press failed with no retry offered.
                            val switched = session.switchLens()
                            val activeIsFront =
                                session.activeLensFacing == CameraSelector.LENS_FACING_FRONT
                            when (lensFlipOutcome(switched, activeIsFront)) {
                                // Nothing to record on success: the bridge derives the facing
                                // from the session, which is the only party that knows.
                                is LensFlip.Switched ->
                                    haptics.performHapticFeedback(HapticFeedbackType.SegmentTick)

                                // The session restored the lens that was bound and left itself
                                // stopped, so the screen shows the retry panel instead of a live
                                // preview, a mirrored bracket and a shutter that always fails.
                                LensFlip.Failed -> phase = BindingPhase.Failed
                            }
                            flipInFlight = false
                        }
                    }
                },
                onOpenLibrary = onOpenLibrary,
            )

            Spacer(modifier = Modifier.height(RowGap))

            ModeStrip(
                guidanceActive = guidanceActive,
                onPhoto = {
                    if (guidanceActive) coach.exitGuidance()
                    haptics.performHapticFeedback(HapticFeedbackType.SegmentTick)
                },
                onScan = {
                    coach.scan()
                    haptics.performHapticFeedback(HapticFeedbackType.SegmentTick)
                },
            )

            Spacer(modifier = Modifier.height(EdgePadding))
        }

        when (state) {
            is ViewfinderState.PermissionDenied -> CameraPermissionPanel(
                state = permission,
                modifier = Modifier
                    .align(Alignment.Center)
                    .padding(horizontal = Space.xl),
            )

            is ViewfinderState.Failed -> FailurePanel(
                modifier = Modifier
                    .align(Alignment.Center)
                    .padding(horizontal = Space.xl),
                onRetry = { retryToken += 1 },
            )

            else -> Unit
        }
    }
}

/**
 * Hosts the [PreviewView].
 *
 * The factory returns the instance created above rather than building a new one, because the
 * session needs the same view to hand its `surfaceProvider` to. Compose only calls the factory once
 * per composition, and `remember` guarantees the instance survives recomposition.
 */
@Composable
private fun PreviewLayer(previewView: PreviewView, modifier: Modifier = Modifier) {
    AndroidView(
        factory = { previewView },
        modifier = modifier,
    )
}

/**
 * Whether a pinch is in progress on the preview.
 *
 * WHY a plain mutable holder and not a `MutableState`: the tap detector and the pinch detector both
 * need to know, but nothing is DRAWN from it, so making it observable would recompose the whole
 * viewfinder twice per pinch for a value no composable reads. Pointer handlers all run on the main
 * thread, so no synchronisation is needed either.
 */
private class ZoomGestureFlag {
    var active: Boolean = false
}

/**
 * Pinch-to-zoom, as a pointer detector that refuses to be a general gesture.
 *
 * ## WHY it is written out rather than `detectTransformGestures`
 *
 * Two rules decide whether this feels like a camera or like a fight, and `detectTransformGestures`
 * gets both wrong for this screen:
 *
 *  1. **The single-finger tap belongs to the tap detector.** That tap dismisses guidance, and it is
 *     the only way out of it besides the Photo label. This detector therefore consumes nothing
 *     while one finger is down - not the down, not the moves, not the up - so the tap detector
 *     installed beside it sees an untouched stream and fires normally. It only starts consuming once
 *     a SECOND finger is down, which is also what cancels a half-formed tap when a pinch begins.
 *
 *  2. **The ratio is accumulated from where the gesture started.** The start ratio is captured once,
 *     when the second finger lands, and every step is `pinchToRatio(start, cumulativeScale, range)`.
 *     Reading the live zoom back into the gesture would compound it against a value the camera has
 *     not applied yet - see [pinchToRatio] for the full failure mode. Nothing here reads back what
 *     it wrote, so a dropped step cannot desynchronise the fingers from the lens.
 *
 * A lens that cannot zoom (`range` null, or a single-ratio range) is left completely alone: the
 * gesture consumes nothing and calls nothing, so a two-finger pinch on a fixed lens still behaves
 * like a tap-and-hold rather than swallowing the touch.
 *
 * @param rangeState the lens's live zoom range. Read per event, not captured.
 * @param ratioState the ratio the lens is live at, captured once per gesture as the start ratio.
 * @param flag raised while the pinch runs, so the tap detector beside it can stand down.
 * @param onZoomStart invoked with the start ratio when the pinch begins, before any ratio changes.
 * @param onZoom invoked with each new ratio the gesture asks for.
 * @param onZoomEnd invoked once with the final ratio when the last finger lifts.
 */
private fun Modifier.zoomPinch(
    rangeState: State<ClosedFloatingPointRange<Float>?>,
    ratioState: State<Float>,
    flag: ZoomGestureFlag,
    onZoomStart: (Float) -> Unit,
    onZoom: (Float) -> Unit,
    onZoomEnd: (Float) -> Unit,
): Modifier = pointerInput(Unit) {
    awaitEachGesture {
        // Cleared at the start of every gesture: a previous pinch that was cancelled (a call
        // arriving, a second consumer taking the stream) must not leave the tap handler disabled.
        flag.active = false
        // `requireUnconsumed = false`: the tap detector beside this one consumes its down event, and
        // a zoom that refused to start on a consumed down would never start at all.
        awaitFirstDown(requireUnconsumed = false)

        var zooming = false
        var startRatio = 0f
        var accumulatedScale = 1f
        var lastRatio = 0f

        while (true) {
            val event = awaitPointerEvent()
            val pressed = event.changes.count { change -> change.pressed }
            if (pressed == 0) break

            // One finger is the tap detector's business. Nothing is consumed and nothing is
            // applied; if a pinch is already running, the remaining finger simply ends it.
            if (pressed < 2) continue

            val range = rangeState.value
            if (range == null || range.start >= range.endInclusive) continue

            if (!zooming) {
                zooming = true
                flag.active = true
                startRatio = ratioState.value
                accumulatedScale = 1f
                lastRatio = startRatio
                onZoomStart(startRatio)
            }

            val delta = event.calculateZoom()
            if (delta.isFinite() && delta > 0f && delta != 1f) {
                accumulatedScale *= delta
                lastRatio = pinchToRatio(
                    startRatio = startRatio,
                    scale = accumulatedScale,
                    range = range,
                )
                onZoom(lastRatio)
            }

            // Consumed only now, with two fingers down: this is a zoom, not a tap, and the tap
            // detector must see it as one.
            event.changes.forEach { change ->
                if (change.pressed) change.consume()
            }
        }

        if (zooming) {
            flag.active = false
            onZoomEnd(lastRatio)
        }
    }
}

/**
 * The zoom stop chips: `0.5x  1x  2x` above the shutter.
 *
 * Built from [SightlineChip] and the design tokens rather than from bespoke pills, so the row lines
 * up with the aspect and mode chips and the selected stop is carried by the accent alone - the
 * spec's one-accent rule. The chip's label is its accessible name, and `selected` is reported to
 * TalkBack, so the row is usable without sight of the highlight.
 *
 * The active chip is derived from the ratio the LENS reports, not from the last tap: after a pinch
 * that stops between stops, no chip is lit, which is the truth. See [ZoomUiState].
 *
 * @param zoom the derived zoom state; [ZoomUiState.showsStops] has already decided this row exists.
 * @param enabled false while the camera is not ready; the chips dim rather than disappearing.
 * @param onSelect invoked with the chosen ratio.
 */
@Composable
private fun ZoomStops(
    zoom: ZoomUiState,
    enabled: Boolean,
    onSelect: (Float) -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = EdgePadding),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        zoom.stops.forEachIndexed { index, stop ->
            if (index > 0) {
                Spacer(modifier = Modifier.width(Space.xs))
            }
            SightlineChip(
                label = zoomLabel(stop),
                selected = zoom.isActive(stop),
                onClick = { onSelect(stop) },
                enabled = enabled,
            )
        }
    }
}

/**
 * The top bar: aspect, flash, grid, timer - icons only, 48 dp targets, 24 dp glyphs.
 *
 * Four items is what the spec's top bar holds. The pro-controls glyph joins them only on a lens that
 * can honour manual controls ([ViewfinderCapabilities.proAvailable]); hiding it entirely would
 * strand the feature on the devices that have it, and the spec has no other slot for it.
 *
 * The timer is drawn disabled rather than omitted: `CameraSession` has no timer, and a live-looking
 * control that does nothing is the defect this rewrite is meant to remove. Its description says so,
 * which is the precedent the old scan placeholder set.
 */
@Composable
private fun TopBar(
    capabilities: ViewfinderCapabilities,
    flashEnabled: Boolean,
    gridVisible: Boolean,
    selectedAspect: ShotAspect?,
    enabled: Boolean,
    onToggleFlash: () -> Unit,
    onToggleGrid: () -> Unit,
    onCycleAspect: () -> Unit,
    onOpenProControls: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .height(TopBarHeight)
            .padding(horizontal = EdgePadding),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Space.xs),
        ) {
            if (capabilities.showsAspectRatioChips) {
                val aspectLabel = selectedAspect?.let(::shotAspectLabel)
                ChromeIconButton(
                    description = if (aspectLabel == null) {
                        "Aspect ratio"
                    } else {
                        String.format(Locale.ROOT, "Aspect ratio %s", aspectLabel)
                    },
                    onClick = onCycleAspect,
                    enabled = enabled,
                ) { tint ->
                    SightlineIcons.Aspect(tint = tint)
                }
            }

            if (capabilities.hasFlash) {
                ChromeIconButton(
                    description = if (flashEnabled) "Turn flash off" else "Turn flash on",
                    onClick = onToggleFlash,
                    enabled = enabled,
                    active = flashEnabled,
                ) { tint ->
                    if (flashEnabled) {
                        SightlineIcons.FlashOn(tint = tint)
                    } else {
                        SightlineIcons.FlashOff(tint = tint)
                    }
                }
            }

            ChromeIconButton(
                description = GridDescription,
                onClick = onToggleGrid,
                active = gridVisible,
            ) { tint ->
                SightlineIcons.Grid(tint = tint)
            }
        }

        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Space.xs),
        ) {
            ChromeIconButton(
                description = TimerDescription,
                onClick = null,
            ) { tint ->
                SightlineIcons.Timer(tint = tint)
            }

            if (capabilities.proAvailable) {
                ChromeIconButton(
                    description = if (onOpenProControls == null) {
                        ProControlsPlaceholderDescription
                    } else {
                        ProControlsDescription
                    },
                    onClick = onOpenProControls,
                    enabled = enabled,
                ) { tint ->
                    SightlineIcons.Develop(tint = tint)
                }
            }
        }
    }
}

/**
 * The hint row and the sparkle, in the band the spec leaves between the photo and the shutter.
 *
 * The row holds one of two things, never both: the zoom readout at rest, or the coach's single
 * caption. The spec calls this "lens chips <-> guidance caption"; the chips that used to live here
 * were text buttons pretending to be tappable, and the readout says the same thing without that
 * pretence. The real, tappable zoom stops now have their own row below this band - see
 * [ZoomStops] - so this row is text only, and the readout is the ratio the lens reports.
 *
 * The crossfade is 150 ms and linear in feel because both states are static text: a longer fade
 * reads as the app thinking, and a slide would move the caption sideways for no reason.
 */
@Composable
private fun HintBand(
    caption: String?,
    readout: String?,
    guidanceActive: Boolean,
    scanEnabled: Boolean,
    onScan: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .height(HintBandHeight)
            .padding(horizontal = EdgePadding),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .weight(1f)
                .height(HintRowHeight),
            contentAlignment = Alignment.CenterStart,
        ) {
            Crossfade(
                targetState = caption,
                animationSpec = tween(durationMillis = HintCrossfadeMs),
                label = "hintCrossfade",
            ) { text ->
                if (text == null) {
                    Text(
                        text = readout.orEmpty(),
                        style = ReadoutStyle,
                        color = SightlineColors.TextSecondary,
                        maxLines = 1,
                    )
                } else {
                    Text(
                        text = text,
                        style = CaptionStyle,
                        // Captions are white, never accent: the accent is an identity colour and at
                        // 1.41:1 against a bright scene it cannot carry text.
                        color = SightlineColors.TextPrimary,
                        maxLines = 1,
                        softWrap = false,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    )
                }
            }
        }

        ChromeIconButton(
            description = if (scanEnabled) ScanDescription else ScanUnavailableDescription,
            onClick = onScan,
            enabled = scanEnabled,
            active = guidanceActive,
        ) { tint ->
            SightlineIcons.Scan(tint = tint)
        }
    }
}

/**
 * The bottom row: library thumb, shutter, flip - fixed relative positions, because that is where a
 * thumb lands and users arrive trained by the system camera.
 *
 * The shutter is [Shutter] from `core-ui`: 66 dp ring and disc inside an 88 dp touch target, with
 * 3 dp of edge rejection so a grip on the ring does not fire, and the 90/180 ms press. `armed`
 * turns on its 2 dp accent ring, which is the app's only "you are level" signal.
 */
@Composable
private fun ShutterRow(
    shutterEnabled: Boolean,
    armed: Boolean,
    canFlipLens: Boolean,
    flipEnabled: Boolean,
    libraryAvailable: Boolean,
    onShutter: () -> Unit,
    onFlipLens: () -> Unit,
    onOpenLibrary: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .height(ShutterRowHeight)
            .padding(horizontal = Space.xl),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
            LibraryThumb(
                available = libraryAvailable,
                onClick = onOpenLibrary,
            )
        }

        Shutter(
            onCapture = onShutter,
            enabled = shutterEnabled,
            aligned = armed,
        )

        Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) {
            if (canFlipLens) {
                ChromeIconButton(
                    description = FlipLensDescription,
                    onClick = onFlipLens,
                    enabled = flipEnabled,
                ) { tint ->
                    SightlineIcons.Flip(tint = tint)
                }
            }
        }
    }
}

/**
 * The library thumb: a 40 dp tile in a 48 dp target.
 *
 * Drawn as a tile rather than as another round icon button because it is a thumbnail slot in every
 * camera app the spec surveyed - the shape is what says "your last photo goes here", and it will
 * hold one when the library is wired. Until then it carries the library glyph and says it is not
 * available, rather than showing an empty hole.
 */
@Composable
private fun LibraryThumb(
    available: Boolean,
    onClick: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val shape = RoundedCornerShape(Radius.sm)
    val description = if (available) LibraryDescription else LibraryUnavailableDescription
    val tint = if (available) {
        SightlineColors.OnChrome
    } else {
        SightlineColors.OnChrome.copy(alpha = SightlineTokens.AlphaIconDisabled)
    }
    Box(
        modifier = modifier
            .size(MinTouchTarget)
            .clip(CircleShape)
            .clickable(
                enabled = available && onClick != null,
                role = Role.Button,
                onClickLabel = description,
                onClick = { onClick?.invoke() },
            )
            .semantics {
                contentDescription = description
                if (!available || onClick == null) disabled()
            },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .size(LibraryThumbSize)
                .clip(shape)
                .background(SightlineColors.SurfaceHigh)
                .border(width = 1.dp, color = SightlineColors.Hairline, shape = shape),
            contentAlignment = Alignment.Center,
        ) {
            SightlineIcons.Library(tint = tint)
        }
    }
}

/**
 * Photo · Scan, at 13 sp / 600, the active one in the accent.
 *
 * These are the only words in the viewfinder at rest, and they are labels rather than buttons in
 * the sense the spec forbids: a mode strip is the one control a camera app names, and both entries
 * describe a mode, not an action. "Scan" is also the second way into the product's core loop, so
 * the sparkle is not the only discoverable path to it.
 */
@Composable
private fun ModeStrip(
    guidanceActive: Boolean,
    onPhoto: () -> Unit,
    onScan: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .height(ModeStripHeight),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        ModeLabel(
            label = PhotoModeDescription,
            selected = !guidanceActive,
            onClick = onPhoto,
        )
        Spacer(modifier = Modifier.width(Space.xl))
        ModeLabel(
            label = ScanModeDescription,
            selected = guidanceActive,
            onClick = onScan,
        )
    }
}

/** One mode label. `selectable` gives TalkBack the selected state for free. */
@Composable
private fun ModeLabel(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier
            .height(ModeStripHeight)
            .selectable(
                selected = selected,
                role = Role.Tab,
                onClick = onClick,
            )
            .padding(horizontal = Space.sm),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = ModeLabelStyle,
            color = if (selected) SightlineColors.Accent else SightlineColors.TextSecondary,
            maxLines = 1,
        )
    }
}

/**
 * One chrome control: a 48 dp target, the spec's 55% scrim, and a 24 dp Canvas glyph.
 *
 * WHY every control goes through this: the spec's icon rule is a single stroke weight in a single
 * box, and the only way to keep it is to have one place that decides the box. A control that
 * painted its own background would eventually paint a different alpha, and 55% is the measured
 * minimum below which white on a blown highlight fails the contrast threshold.
 *
 * @param description the accessible name. Never empty: an unlabelled button is unusable with
 *   TalkBack, and the glyph alone does not say what it does.
 * @param onClick the action, or null for a control that exists but cannot act yet. A null handler
 *   draws at 38% and reports itself disabled, rather than looking live and swallowing the tap.
 * @param active true when the control's state is on: the accent is the only colour that means
 *   "active" in this app.
 */
@Composable
private fun ChromeIconButton(
    description: String,
    onClick: (() -> Unit)?,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    active: Boolean = false,
    icon: @Composable (Color) -> Unit,
) {
    val actionable = enabled && onClick != null
    val tint = when {
        !actionable -> SightlineColors.OnChrome.copy(alpha = SightlineTokens.AlphaIconDisabled)
        active -> SightlineColors.Accent
        else -> SightlineColors.OnChrome
    }
    Box(
        modifier = modifier
            .size(MinTouchTarget)
            .clip(CircleShape)
            .chromeScrim(CircleShape)
            .clickable(
                enabled = actionable,
                role = Role.Button,
                onClickLabel = description,
                onClick = { onClick?.invoke() },
            )
            .semantics {
                contentDescription = description
                if (!actionable) disabled()
            },
        contentAlignment = Alignment.Center,
    ) {
        icon(tint)
    }
}

/** Shown when the camera could not be opened. Retry re-runs the binding effect. */
@Composable
private fun FailurePanel(
    onRetry: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val shape = RoundedCornerShape(Radius.lg)
    Column(
        modifier = modifier
            .clip(shape)
            .background(SightlineColors.Surface)
            .border(1.dp, SightlineColors.Hairline, shape)
            .padding(Space.xl),
        verticalArrangement = Arrangement.spacedBy(Space.md),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = "Camera unavailable",
            style = MaterialTheme.typography.headlineMedium,
            color = SightlineColors.TextPrimary,
            textAlign = TextAlign.Center,
        )
        Text(
            text = "Sightline could not open the camera. Another app may be using it.",
            style = MaterialTheme.typography.bodyMedium,
            color = SightlineColors.TextSecondary,
            textAlign = TextAlign.Center,
        )
        Box(
            modifier = Modifier
                .padding(top = Space.xs)
                .height(MinTouchTarget)
                .clip(RoundedCornerShape(Radius.pill))
                .background(SightlineColors.SurfaceHigh)
                .border(1.dp, SightlineColors.Hairline, RoundedCornerShape(Radius.pill))
                .clickable(
                    role = Role.Button,
                    onClickLabel = RetryDescription,
                    onClick = onRetry,
                )
                .semantics { contentDescription = RetryDescription }
                .padding(horizontal = Space.xl),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = "Try again",
                style = MaterialTheme.typography.titleMedium,
                color = SightlineColors.TextPrimary,
            )
        }
    }
}

/**
 * Switches the host window to draw behind the system bars, and puts it back on dispose.
 *
 * Done in an effect because it touches the window, which is a side effect; done here rather than in
 * the Activity so the viewfinder is full-bleed wherever it is hosted. The previous value is not
 * captured, because `WindowCompat` offers no getter for it; restoring "fits system windows" is the
 * conservative choice for whatever screen replaces this one.
 */
@Composable
private fun EdgeToEdgeEffect() {
    val view = LocalView.current
    DisposableEffect(view) {
        val window = view.context.findActivity()?.window
        if (window != null) {
            WindowCompat.setDecorFitsSystemWindows(window, false)
        }
        onDispose {
            if (window != null) {
                WindowCompat.setDecorFitsSystemWindows(window, true)
            }
        }
    }
}
