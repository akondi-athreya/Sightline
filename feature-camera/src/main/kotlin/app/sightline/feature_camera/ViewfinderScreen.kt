package app.sightline.feature_camera

import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Log
import androidx.camera.core.CameraSelector
import androidx.camera.core.ExperimentalUseCaseApi
import androidx.camera.core.ImageCapture
import androidx.camera.view.PreviewView
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.foundation.Canvas
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import app.sightline.camera.aspect.ShotAspect
import app.sightline.camera.capabilities.CameraCapabilities
import app.sightline.camera.session.CameraSession
import app.sightline.coach.CoachMode
import app.sightline.core_ui.components.Shutter
import app.sightline.core_ui.components.barScrim
import app.sightline.core_ui.components.chromeScrim
import app.sightline.core_ui.icons.SightlineIcons
import app.sightline.core_ui.theme.Components
import app.sightline.core_ui.theme.MinTouchTarget
import app.sightline.core_ui.theme.Radius
import app.sightline.core_ui.theme.SightlineColors
import app.sightline.core_ui.theme.SightlineTokens
import app.sightline.core_ui.theme.SightlineType
import app.sightline.core_ui.theme.Space
import app.sightline.feature_camera.frame.FrameHandleDiameterDp
import app.sightline.feature_camera.frame.FrameRect
import app.sightline.feature_camera.frame.FrameState
import app.sightline.feature_camera.frame.MinFrameSizeDp
import app.sightline.feature_camera.frame.Offset as FrameOffset
import app.sightline.feature_camera.frame.frameRectOf
import app.sightline.feature_camera.frame.instructionLine
import app.sightline.feature_camera.frame.isOnHandle
import app.sightline.feature_camera.frame.moveFromDrag
import app.sightline.feature_camera.frame.resolveFrame
import app.sightline.feature_camera.frame.resizeFromDrag
import app.sightline.feature_camera.zoom.pinchToRatio
import app.sightline.trace.Trace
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

/**
 * The sparkle's accessible name while a scan is running.
 *
 * WHY a separate string: the busy ring is a visual signal only, so without this a TalkBack user has the
 * same experience this change exists to fix - a control that reports nothing while it works.
 */
private const val ScanBusyDescription = "Scanning the scene"
private const val ScanUnavailableDescription = "Scan. This camera cannot analyse frames"
private const val GridDescription = "Framing grid"
private const val LibraryDescription = "Open your last photo"
private const val ProControlsDescription = "Pro controls"
private const val RetryDescription = "Try opening the camera again"
private const val MoreControlsDescription = "More controls"
private const val CancelDescription = "Close the frame and stop guidance"

/**
 * The two controls the framed layout asks for and this build cannot honour.
 *
 * WHY they are drawn dimmed with a description that says so, rather than hidden: the row is part of
 * the layout the recording shows, and a row that appears only once a feature exists would make the
 * preview jump on the day it arrives. `CameraSession` has no timer and `:pose` has no UI, so the
 * honest rendering is a control that says why it cannot act - the same rule the sparkle follows with
 * [ScanUnavailableDescription].
 */
private const val TimerDescription = "Timer. Not available yet"
private const val PoseDescription = "Pose guide. Not available yet"

/**
 * What the screen says while it has nothing to show yet.
 *
 * WHY these exist: [ViewfinderState.RequestingPermission] and [ViewfinderState.Starting] used to
 * render no panel at all, so the screen was pure black with dimmed chrome - indistinguishable from
 * a crash or a hang, for as long as the permission dialog took. Two sentences are enough to say the
 * app is waiting rather than broken.
 */
private const val PendingPermissionMessage = "Waiting for camera access"
private const val StartingMessage = "Opening the camera"

// ---- The vertical rhythm ---------------------------------------------------
//
// WHY every figure below is a token and not a `private val` in this file: these nine numbers ARE the
// viewfinder's composition, and they used to be nine literals in a 2 500-line composable, where a
// 35 dp dead space and a 12 dp edge padding had no relationship to each other or to anything else in
// the app. They now come from `SightlineTokens`, which `DesignTokenTest` asserts is on the 4 dp grid,
// and the column adds up as follows on the 411 x 914 dp reference device:
//
//   status inset 24 + top bar 56 + dead space 32 + preview 538 + dead space 32 + pad 12
//   + caption 32 + control row 48 + gap 8 + shutter band 96 + pad 12 + nav inset 24 = 914
//
// The preview therefore keeps 538 dp of the 914 (58.9%), within a hair of the 60% that Apple, Leica
// LUX and `docs/UI_SPEC.md` all converge on, and the 8 dp it gives up versus the old layout is spent
// entirely on air around the shutter.

/** Top bar: aspect, flash, lens and the overflow. One row of 48 dp targets. */
private val TopBarHeight = Components.topBar

/**
 * Pure black dead space above and below the photo frame.
 *
 * The spec's central claim is that the chrome never covers the picture. This gap is what makes that
 * possible on a screen whose aspect does not divide evenly: the frame is contain-fitted into the
 * stage that is left, and the leftover is black rather than chrome.
 */
private val FrameDeadSpace = Components.stageDeadSpace

/** Padding at the outer edge of every row. */
private val EdgePadding = Components.edgePadding

/** The caption line below the preview: one row, centred, per the framed spec. */
private val CaptionRowHeight = Components.captionRow

/**
 * The shutter band: thumbnail | SHUTTER | cancel.
 *
 * 96 dp, eight more than the framed spec's 88, and the extra is air above the shutter and nothing
 * else. Isolation is the cheapest way to make a primary control read as primary: with 8 dp of empty
 * band above it and 16 dp of guaranteed clearance either side, the eye has nowhere else to land in
 * this row.
 */
private val ShutterRowHeight = Components.shutterBand

/**
 * The control row: timer and pose at the edges, the sparkle at its centre.
 *
 * 48 dp because it holds 48 dp targets, and the touch target is the one figure this app does not
 * trade away. The sparkle is centred rather than trailing because it is this row's only live action:
 * a row whose centre of gravity is its only working control reads as one action with two disabled
 * neighbours, which is exactly what it is.
 */
private val ControlRowHeight = Components.controlRow

/** The one deliberate gap in the column: between the control row and the shutter band. */
private val RowGap = Components.rowGap

/** The library thumb, per the spec's bottom row: a 40 dp tile in a 48 dp target. */
private val LibraryThumbSize = Components.libraryThumbTile

/**
 * The short edge, in pixels, that the library thumbnail is decoded to.
 *
 * A 40 dp tile is 120 px at 3x density, so 128 px covers it on every current density and costs
 * kilobytes. Decoding the master JPEG whole for this tile would allocate tens of megabytes while
 * the camera holds its own buffers.
 */
private const val ThumbnailTargetPx = 128

/** Photo frame aspect: 3:4, taller than it is wide, full width on the reference device. */
private const val FRAME_ASPECT = 3f / 4f

/**
 * Caption crossfade on the line below the preview.
 *
 * Read from the motion tokens rather than written here, so the one figure this screen animates a
 * sentence with is the same figure `DesignTokenTest` asserts is at or under the 300 ms ceiling.
 */
private const val HintCrossfadeMs = SightlineTokens.MotionCaptionCrossfadeMs

/**
 * One turn of the sparkle's busy ring, in ms.
 *
 * WHY 900 ms: slow enough to read as work rather than as a spinner competing with the picture, and fast
 * enough that a 300 ms scan visibly moves the ring instead of looking like a static arc.
 */
private const val ScanBusySpinMs = 900

/** Capture flash: a 12% peak over 180 ms. Never enough to blind. */
private const val CaptureFlashMs = 180
private const val CaptureFlashPeak = 0.12f

/** How long a capture flash is held at its peak before it fades out. */
private const val CaptureFlashHoldMs = 60L

// ---- Typography -----------------------------------------------------------
//
// WHY there is no local type here any more: this file used to declare three `TextStyle`s of its own
// (14/500, 13/600, 12/500) while `SightlineType` declared five others, so the viewfinder was the one
// screen in the app whose type was not on the scale and could not be asserted. Every style below
// comes from `SightlineType`, which builds itself from `SightlineTokens.typeScale` - see
// `core-ui/src/test/kotlin/app/sightline/core_ui/theme/DesignTokenTest.kt`.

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
 * The screen is a vertical stack, as `docs/FRAMED_UX_SPEC.md` measures it from the iOS app: the status
 * inset, a 56 dp top bar (`3:4` + chevron, flash, lens + chevron, `...`), the photo frame contain-fitted
 * into the stage that is left (with 32 dp of pure black above and below it), the caption line, an 8 dp
 * gap, a 48 dp control row (timer and pose at its edges, the sparkle that summons the frame at its
 * centre), the 96 dp shutter band (thumb, shutter, X), and the navigation inset. Every control lives in
 * that black dead space or in the bars, which is what keeps `docs/UI_SPEC.md`'s central claim true:
 * **the chrome never covers the photo frame at rest**. The one deliberate exception is the lens-stop
 * pill, which the framed spec puts inside the preview at its bottom-left, because a zoom control
 * belongs beside the picture it changes.
 *
 * ## What the rewrite changed, and why
 *
 * The owner's verdict on the previous version was that it was disappointing, and the reason is visible
 * in the numbers rather than in the taste: nine band heights that related to nothing, three `TextStyle`s
 * declared here beside five declared in `core-ui`, two glyphs drawn outside the icon set, and a shutter
 * that shared a row with two controls of nearly the same visual weight. Every one of those is now
 * either a token or a documented decision:
 *
 * - **Hierarchy.** The shutter is the only filled white mass; every other control is a 1.75 dp glyph at
 *   70% white (38% when it cannot act). Its band is 96 dp, the tallest in the column, with 8 dp of air
 *   above it and 16 dp guaranteed either side.
 * - **Rhythm.** Every vertical figure comes from `SightlineTokens`, on the 4 dp grid, and the column
 *   adds up to the reference device's 914 dp exactly (see the arithmetic beside the constants).
 * - **Type.** Five ordered steps from `SightlineType`; the caption is the only sentence, at 15 sp in
 *   black dead space. No local `TextStyle` remains.
 * - **Icons.** One weight, one box, one source: the overflow dots, the chevron and the pose figure moved
 *   into `SightlineIcons`.
 * - **Scrim.** One pill over the picture (the lens row, at 72%) instead of loose text with no backdrop.
 * - **Motion.** Three things move, all with token durations: the frame arriving, a selection changing,
 *   and the shutter pressing.
 *
 * The previous version of this screen was full-bleed - the preview ran under the controls, and the
 * controls floated on top of the image behind 55% scrims. That is a legitimate design, but it is not
 * this product's: with a target frame, a caption and a shutter ring all competing with the picture, the
 * user cannot tell which marks belong to the photo and which to the app. Framing the preview in black
 * settles it - anything on the picture is guidance, anything in the black is a control.
 *
 * ## What the chrome is made of
 *
 * Every control is a 48 dp target wrapping a 24 dp [SightlineIcons] glyph drawn on a `Canvas`, over the
 * spec's 55% scrim. There is not one text button and not one Material icon: text appears only as the
 * aspect ratio, as the lens stops inside the preview, and as the caption line - the roles the spec
 * allows in a viewfinder. The shutter is the real [Shutter] from `core-ui`: a 66 dp ring and disc in an
 * 88 dp target, with the 90/180 ms press.
 *
 * ## The loop
 *
 * The sparkle (the control row's trailing end) calls [CoachViewModel.scan]. From then on the coach owns
 * the screen: the yellow frame appears around the rectangle the analysis says would make a good
 * photograph, the caption says how to move the phone, the lens zooms itself to fill that rectangle, and
 * when the framing is aligned the shutter grows its accent ring, one haptic fires, and the capture
 * happens by itself - once. The frame follows the scene as the user pans, because it is the analysis's
 * output and not a fixed box; the corner handle refines it by hand. Tapping outside the frame, or the X,
 * leaves guidance; the sparkle always means "scan again", never "cancel".
 *
 * ## What a capture does here
 *
 * Nothing navigational. The screen reports the shot to its host, fills its own
 * library thumb, and stays exactly where it is with the camera still bound, so a
 * second shot is one press away and the grid, the flash and the aspect survive.
 * The thumb is the way into the editor. This used to be the opposite - every
 * capture left the screen - which is why the controls reset themselves and why
 * "take two photos" was impossible.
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
 *
 *   The shot shape is passed WITH the capture rather than left for the host to look up, because the
 *   screen is the only party that knows which chip is lit at the instant the shutter ran. Before
 *   this, `onAspectSelected` reported the choice up and nothing read it back, so the photo was
 *   always the lens's default 3:4 whatever the chip said.
 * @param onAspectSelected receives the shot shape a capture should be cropped to, whenever it
 *   changes. Kept for hosts that need the value earlier than the capture (a preview crop, a
 *   preference to remember); the capture itself is told again at shutter time.
 * @param onOpenProControls opens the manual-controls panel; null means the panel does not exist
 *   in this build, so the button is not drawn. A disabled button is a worse answer: it advertises a
 *   feature and refuses to open it, with nothing on screen saying why.
 * @param onCaptureError receives anything [onCapture] throws (other than cancellation).
 * @param onSessionReady hands the bound session to the host, which needs it to reach the capture
 *   use case at shutter time.
 * @param recentShotUri the last photo this screen captured, or null before the first one. It fills
 *   the library thumb, which is the only way into the editor now that a capture no longer navigates
 *   away: the thumb is how the user reviews a shot, and a permanently empty slot with no handler
 *   was three dead controls in one row.
 * @param onOpenLibrary opens that photo from the thumb. Null, or a null [recentShotUri], omits the
 *   thumb entirely rather than drawing a control that cannot act.
 */
@OptIn(ExperimentalUseCaseApi::class)
@Composable
@Suppress("DEPRECATION")
fun ViewfinderScreen(
    modifier: Modifier = Modifier,
    initialLensFacing: Int = CameraSelector.LENS_FACING_BACK,
    capabilitiesOf: (CameraCapabilities?, Boolean) -> ViewfinderCapabilities =
        ::viewfinderCapabilitiesOf,
    onCapture: suspend (aspect: ShotAspect?) -> Unit,
    onAspectSelected: (ShotAspect) -> Unit = {},
    onOpenProControls: (() -> Unit)? = null,
    onCaptureError: (Throwable) -> Unit = {},
    onSessionReady: (CameraSession) -> Unit = {},
    recentShotUri: Uri? = null,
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

    // WHY the failure is a value of its own rather than being inferred from `phase`: the panel has
    // to say DIFFERENT things for "no camera", "another app holds it" and "the other lens would not
    // bind", and `phase == Failed` cannot tell them apart. Reporting a failed flip as
    // `CameraUnavailable` told the user "Another app may be using it" about the camera they were
    // looking through a second earlier.
    var failure by remember(session) { mutableStateOf(ViewfinderFailure.CameraUnavailable) }

    // How many times the user has asked the binding effect to try again. The panel stops offering
    // the button at [MaxCameraRetries], because a camera that cannot open in 50 ms can be asked
    // forever and never answer.
    var retryAttempts by remember(session) { mutableStateOf(0) }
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
        Trace.info(
            Trace.AREA_UI,
            "viewfinder.bind",
            "permission=granted retry=" + retryToken,
        )
        session.start()
        if (session.isRunning) {
            phase = BindingPhase.Bound
            // A bind that worked clears the count, so the next unrelated failure gets its three
            // attempts back rather than inheriting a spent budget.
            retryAttempts = 0
        } else {
            // The session did not reach running, so every control on the screen is disabled and
            // the retry panel is drawn. This is the line that separates "the camera never bound"
            // from "the camera bound and the UI did not notice".
            Trace.warn(
                Trace.AREA_UI,
                "viewfinder.bind-failed",
                "the session is not running; showing " + ViewfinderFailure.CameraUnavailable.name,
            )
            failure = ViewfinderFailure.CameraUnavailable
            phase = BindingPhase.Failed
        }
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
            Trace.error(Trace.AREA_CAMERA, "flash.apply-failed", throwable, "mode=" + mode)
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
        phase == BindingPhase.Failed -> ViewfinderState.Failed(failure)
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
        if (capturing || !controlsEnabled) {
            // The shutter is drawn disabled in these states, so a press means the user found a way
            // to hit it anyway (a fast double tap, a stale composition). Recording it is the
            // difference between "the shutter is dead" and "the shutter was told to stand down".
            Trace.warn(
                Trace.AREA_UI,
                "tap.disabled",
                "shutter: capturing=" + capturing + " controlsEnabled=" + controlsEnabled +
                    " state=" + state.javaClass.simpleName,
            )
            return
        }
        Trace.info(
            Trace.AREA_UI,
            "tap.shutter",
            "aspect=" + (selectedAspect?.let(::shotAspectLabel) ?: "none"),
        )
        capturing = true
        coach.beginCapture()
        // Read once, here, so the shape handed to the capture is the one the chip is showing at
        // the instant of the press - not whatever the host last happened to receive.
        val aspect = selectedAspect
        scope.launch {
            try {
                onCapture(aspect)
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (throwable: Throwable) {
                Trace.error(Trace.AREA_UI, "capture.error", throwable)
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

    // Leaving `Bound` for any reason - a failed flip, the permission being revoked, the session
    // stopping - must take the guidance with it. The coach publishes from analysis frames, and a
    // stopped session delivers none, so without this the last bracket and caption stayed on screen
    // over a black preview: guidance about a frame that is no longer being captured. `exitGuidance`
    // is idempotent and queues one request, so it is safe on every such transition. Placed after
    // the coach is created because the effect has to close over it.
    LaunchedEffect(coach, phase) {
        if (phase != BindingPhase.Bound) coach.exitGuidance()
    }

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

    // What the overlay, the caption and the mode strip are allowed to describe.
    //
    // WHY the coach's published state is not drawn directly: the coach publishes from analysis
    // frames, and a session that is not `Bound` delivers none. Its last snapshot therefore stayed
    // on screen after a failed flip - a bracket and a caption over a black preview, describing a
    // frame nobody is capturing - and the mode strip kept reading Scan for a scan that could no
    // longer run. Substituting the idle snapshot whenever the camera is not live makes every drawn
    // control and the strip agree with the picture in one place instead of six.
    val drawn: CoachUiState = if (controlsEnabled) coachState else CoachUiState.Idle

    // Guidance is what the coach is DOING, not what happens to be on screen. After a capture the
    // bracket stays up as a record of where the shot was taken from, and treating that as active
    // guidance drew the level over it and turned the sparkle into a cancel button.
    val guidanceActive = drawn.isGuiding

    /**
     * The user's manual adjustment in preview pixels, or null while the coach's rect is the one drawn.
     *
     * WHY it is state rather than a derived value: it is what the user's finger produced, and nothing
     * the analysis publishes can reconstruct it. It is dropped the moment the coach publishes a new
     * rectangle (see the effect inside the preview box), because a hand adjustment made against the
     * previous analysis frame would pin the frame to an opinion the app no longer holds.
     */
    var manualFrame by remember { mutableStateOf<FrameRect?>(null) }

    /**
     * The manual manipulation in progress, or null when nobody is touching the frame.
     *
     * WHY this is separate from [manualFrame]: the rect outlives the gesture - it is what stays on
     * screen while the user positions the frame - while this value is what the caption and the
     * gesture arbitration read. See [FrameState].
     */
    var frameManipulation by remember { mutableStateOf<FrameState?>(null) }

    // Something the X can dismiss: a frame to close, or guidance to leave. Derived from the coach's
    // target and the manual adjustment rather than from a "did the user tap" flag, so the X is drawn
    // enabled exactly when there is something behind it - the rule the strip's two words followed.
    val guidanceShowing = drawn.targetRect != null || manualFrame != null || drawn.mode != CoachMode.OFF

    // The ring is the app's "about to fire" signal, so it is gated on the latch as well as on the
    // solver: an armed ring over a shutter the coach will refuse is a lie about the next instant.
    val shutterArmed = drawn.armed && drawn.canCapture

    // No analysis frames means the request queue never drains, so a tap on the sparkle cannot
    // complete. The sparkle AND the strip's Scan read this one value, because they are one action:
    // gating only the sparkle left a tappable word beside a dimmed button.
    val scanReady = scanEnabled(controlsEnabled = controlsEnabled, analysisAvailable = analysisAvailable)

    // A scan is queued or being applied, so the sparkle has to show that it is working. A scan scores
    // the next frame and may retry up to three times, which is hundreds of milliseconds of a control
    // that would otherwise look exactly as it did before the tap.
    val scanBusy = drawn.scanOutcome is ScanOutcome.Scanning

    // The answer to the last scan when it found nothing, or null when the line is the coach's to speak.
    // Read from the one published outcome rather than from a flag, so the caption and the busy sparkle
    // cannot describe two different taps.
    val nothingWorthFraming = scanOutcomeCaption(drawn.scanOutcome)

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

    /**
     * Switches to the other lens.
     *
     * WHY it is a function rather than one inline lambda: the framed layout offers the flip in two
     * places - the top bar's lens control, and the trailing end of the lens-stop row inside the
     * preview - and both are the same action with the same enable state. One implementation is what
     * stops them disagreeing, the rule the sparkle and the old Scan label already followed.
     */
    fun flipLens() {
        if (flipInFlight) return
        Trace.info(
            Trace.AREA_UI,
            "tap.flip",
            "from=" + if (session.activeLensFacing == CameraSelector.LENS_FACING_FRONT) {
                "front"
            } else {
                "back"
            },
        )
        flipInFlight = true
        scope.launch {
            // The result decides everything. switchLens() leaves the session fully stopped when the
            // rebind fails, so an optimistic flip left the UI on the front lens while frames came
            // from the back one: the bracket was mirrored onto the wrong side of the screen, the
            // preview was black and every shutter press failed with no retry offered.
            val switched = session.switchLens()
            val activeIsFront = session.activeLensFacing == CameraSelector.LENS_FACING_FRONT
            when (lensFlipOutcome(switched, activeIsFront)) {
                // Nothing to record on success: the bridge derives the facing from the session,
                // which is the only party that knows.
                is LensFlip.Switched -> {
                    Trace.info(
                        Trace.AREA_UI,
                        "flip.done",
                        "switched=" + switched + " activeIsFront=" + activeIsFront,
                    )
                    haptics.performHapticFeedback(HapticFeedbackType.SegmentTick)
                }

                // The session restored the lens that was bound and left itself stopped, so the
                // screen shows the retry panel instead of a live preview, a mirrored bracket and a
                // shutter that always fails. The reason is recorded as a FLIP failure, because
                // "another app may be using it" is the wrong sentence for a lens that would not
                // bind while the user was looking through the other one.
                LensFlip.Failed -> {
                    Trace.warn(
                        Trace.AREA_UI,
                        "flip.failed",
                        "switched=" + switched + " activeIsFront=" + activeIsFront +
                            "; the screen shows the retry panel",
                    )
                    failure = ViewfinderFailure.LensSwitchFailed
                    phase = BindingPhase.Failed
                }
            }
            flipInFlight = false
        }
    }

    // ---- The guidance frame ----------------------------------------------
    //
    // The frame is the rectangle the coach's analysis says would make an aesthetic photograph, drawn
    // where and at what size the analysis reports it. It is NOT a size this screen chooses:
    // `frameRectOf` scales whatever the analysis published, so a frame covering a third of the preview
    // and one covering a twelfth are both drawn as measured. The corner handle only lets the user
    // refine that rectangle, and `resolveFrame` decides which of the two is on screen.
    val density = LocalDensity.current
    val frameMinSizePx = with(density) { MinFrameSizeDp.dp.toPx() }
    val frameHandleRadiusPx = with(density) { (FrameHandleDiameterDp / 2f).dp.toPx() }

    Box(
        modifier = modifier
            .fillMaxSize()
            // The stage surround: pure black, so the photo frame is the only lit rectangle.
            .background(SightlineColors.Ink)
            // Named for the emulator job: "a capture must not navigate away" is asserted by
            // checking that this node is still displayed afterwards. See SightlineTestTags.
            .testTag(SightlineTestTags.VIEWFINDER),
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
                canFlipLens = capabilities.canFlipLens,
                flipEnabled = controlsEnabled && !flipInFlight,
                onToggleFlash = {
                    Trace.info(Trace.AREA_UI, "tap.flash", "on=" + !flashEnabled)
                    flashEnabled = !flashEnabled
                    haptics.performHapticFeedback(
                        if (flashEnabled) HapticFeedbackType.ToggleOn else HapticFeedbackType.ToggleOff,
                    )
                },
                onToggleGrid = {
                    Trace.info(Trace.AREA_UI, "tap.grid", "on=" + !gridVisible)
                    gridVisible = !gridVisible
                    haptics.performHapticFeedback(
                        if (gridVisible) HapticFeedbackType.ToggleOn else HapticFeedbackType.ToggleOff,
                    )
                },
                onCycleAspect = {
                    val options = capabilities.shotAspects
                    if (options.size > 1) {
                        val index = options.indexOf(selectedAspect)
                        val next = options[(index + 1) % options.size]
                        Trace.info(
                            Trace.AREA_UI,
                            "tap.aspect",
                            "from=" + (selectedAspect?.let(::shotAspectLabel) ?: "none") +
                                " to=" + shotAspectLabel(next),
                        )
                        selectedAspect = next
                        haptics.performHapticFeedback(HapticFeedbackType.SegmentTick)
                    }
                },
                onOpenProControls = onOpenProControls,
                onFlipLens = { flipLens() },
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

                // The frame's coordinate space: the preview box, in pixels. It is the same box the
                // overlay's canvas occupies, so a rect computed here and drawn there agree exactly.
                val previewRect = remember(frameWidth, frameHeight, density) {
                    with(density) {
                        FrameRect.ofSize(
                            left = 0f,
                            top = 0f,
                            width = frameWidth.toPx(),
                            height = frameHeight.toPx(),
                        )
                    }
                }

                // What the analysis currently says, in preview pixels. `drawn.targetRect` has already
                // been rotated, mirrored and clamped into 0..1 by `AnalysisBridge.projectToScreen`,
                // and `frameRectOf` only scales it - so the frame drawn here cannot disagree with
                // that projection about where the target is, at any size the analysis asks for.
                val coachFrame = drawn.targetRect?.let { target ->
                    frameRectOf(
                        left = target.left,
                        top = target.top,
                        right = target.right,
                        bottom = target.bottom,
                        preview = previewRect,
                    )
                }

                val resolvedFrame = resolveFrame(
                    coach = coachFrame,
                    manual = manualFrame,
                    dragging = frameManipulation != null,
                )

                // Read inside the pointer handlers below, which are installed once and must never
                // work from the values captured when they were installed.
                val latestResolvedFrame = rememberUpdatedState(resolvedFrame)
                val latestPreviewRect = rememberUpdatedState(previewRect)
                val latestFrameManipulation = rememberUpdatedState(frameManipulation)

                // A new analysed rectangle supersedes a manual adjustment: the frame exists to show
                // what the analysis currently recommends, and a nudge made against the previous
                // analysis frame would pin the frame to an opinion the app no longer holds. Guarded
                // on "nobody is touching it" so a coach update landing mid-drag cannot yank the frame
                // out from under the user's fingers.
                LaunchedEffect(coachFrame) {
                    if (frameManipulation == null) manualFrame = null
                }

                Box(
                    modifier = Modifier
                        .size(frameWidth, frameHeight)
                        .align(Alignment.Center)
                        .clipToBounds()
                        // The surface the camera binds to. Named so a test can tell "no frame" from
                        // "no layout": this node existing while the shutter stays disabled is a
                        // camera fault, not a Compose one.
                        .testTag(SightlineTestTags.PREVIEW)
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

                                // The frame's own tap, decided before the coach's: a tap inside the
                                // frame is about the frame, and it must not also be read as "I am
                                // done" and dismiss the guidance the frame is marking.
                                val frame = latestResolvedFrame.value
                                if (frame != null && frame.contains(FrameOffset(offset.x, offset.y))) {
                                    when (latestFrameManipulation.value) {
                                        // The handle is live but the user tapped instead of dragging:
                                        // hand the frame back to the coach, the same exit the locked
                                        // state offers. Every state therefore has a way out with one
                                        // tap, and none of them can be left stuck on by a stray tap.
                                        FrameState.Sizing -> {
                                            Trace.info(
                                                Trace.AREA_UI,
                                                "frame.release",
                                                "a tap with the handle live hands the frame back",
                                            )
                                            manualFrame = null
                                            frameManipulation = null
                                        }

                                        // Locked after a resize: the tap hands the frame back to
                                        // the coach, which is how a nudge is abandoned without
                                        // closing the frame.
                                        FrameState.Positioning -> {
                                            Trace.info(
                                                Trace.AREA_UI,
                                                "frame.release",
                                                "the manual adjustment is dropped",
                                            )
                                            manualFrame = null
                                            frameManipulation = null
                                        }

                                        // A tap on a frame nobody is touching unlocks the handle,
                                        // so it can be adjusted without a drag already in flight.
                                        null -> {
                                            Trace.info(
                                                Trace.AREA_UI,
                                                "frame.unlock",
                                                "the handle is live",
                                            )
                                            frameManipulation = FrameState.Sizing
                                        }
                                    }
                                    return@detectTapGestures
                                }

                                val state = latestCoachState
                                if (state.mode == CoachMode.OFF) return@detectTapGestures
                                val target = state.targetRect
                                val inside = target != null &&
                                    offset.x >= target.left * size.width &&
                                    offset.x <= target.right * size.width &&
                                    offset.y >= target.top * size.height &&
                                    offset.y <= target.bottom * size.height
                                if (!inside) {
                                    Trace.info(
                                        Trace.AREA_UI,
                                        "tap.preview",
                                        "outside the target; leaving guidance",
                                    )
                                    coach.exitGuidance()
                                }
                            }
                        }
                        // The manual adjustment of the frame: the corner handle resizes it, and
                        // once it is locked a drag inside it moves it.
                        //
                        // Installed as its own detector, like the pinch below, so a one-finger drag
                        // that starts on neither the handle nor a locked frame does nothing at all
                        // and consumes nothing - the tap and pinch detectors beside it keep their
                        // events.
                        //
                        // Keyed on Unit for the same reason the tap detector is: the frame moves on
                        // every analysis frame while the user pans, and re-keying here would tear
                        // the gesture down at frame rate. Everything it reads is a
                        // `rememberUpdatedState`, so the closure is never stale.
                        .pointerInput(Unit) {
                            var mode = FrameDrag.None
                            var startRect = FrameRect(left = 0f, top = 0f, right = 0f, bottom = 0f)
                            var total = FrameOffset.Zero

                            detectDragGestures(
                                onDragStart = { position ->
                                    total = FrameOffset.Zero
                                    val rect = latestResolvedFrame.value
                                    val point = FrameOffset(position.x, position.y)
                                    mode = when {
                                        rect == null -> FrameDrag.None

                                        // A locked frame: a drag anywhere inside it moves it.
                                        latestFrameManipulation.value == FrameState.Positioning &&
                                            rect.contains(point) -> {
                                            startRect = rect
                                            FrameDrag.Move
                                        }

                                        // Otherwise only the dot resizes, so a drag that starts on
                                        // the picture inside the frame never resizes it by accident.
                                        isOnHandle(rect, point, frameHandleRadiusPx) -> {
                                            startRect = rect
                                            frameManipulation = FrameState.Sizing
                                            Trace.info(
                                                Trace.AREA_UI,
                                                "frame.resize-start",
                                                "w=" + rect.width + " h=" + rect.height,
                                            )
                                            FrameDrag.Resize
                                        }

                                        else -> FrameDrag.None
                                    }
                                },
                                onDrag = { change, amount ->
                                    when (mode) {
                                        // Not our gesture: nothing is consumed, so the pinch and the
                                        // tap beside this detector still see a clean event stream.
                                        FrameDrag.None -> Unit

                                        FrameDrag.Resize -> {
                                            total = FrameOffset(
                                                x = total.x + amount.x,
                                                y = total.y + amount.y,
                                            )
                                            manualFrame = resizeFromDrag(
                                                start = startRect,
                                                drag = total,
                                                minSize = frameMinSizePx,
                                                preview = latestPreviewRect.value,
                                            )
                                            change.consume()
                                        }

                                        FrameDrag.Move -> {
                                            total = FrameOffset(
                                                x = total.x + amount.x,
                                                y = total.y + amount.y,
                                            )
                                            manualFrame = moveFromDrag(
                                                start = startRect,
                                                drag = total,
                                                preview = latestPreviewRect.value,
                                            )
                                            change.consume()
                                        }
                                    }
                                },
                                onDragEnd = {
                                    // "It locks when you let go": the handle stops resizing and
                                    // the whole frame becomes a move target. See FrameState.
                                    if (mode == FrameDrag.Resize) {
                                        frameManipulation = FrameState.Positioning
                                        val locked = manualFrame
                                        Trace.info(
                                            Trace.AREA_UI,
                                            "frame.lock",
                                            "w=" + (locked?.width ?: 0f) +
                                                " h=" + (locked?.height ?: 0f),
                                        )
                                    }
                                    mode = FrameDrag.None
                                },
                                onDragCancel = {
                                    // Treated as a release: leaving the frame in the resizing state
                                    // would let the next drag silently resize a frame the user
                                    // believes is locked.
                                    if (mode == FrameDrag.Resize) {
                                        frameManipulation = FrameState.Positioning
                                    }
                                    mode = FrameDrag.None
                                    Trace.info(Trace.AREA_UI, "frame.drag-cancel", null)
                                },
                            )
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
                            onZoomEnd = { ratio ->
                                Trace.info(
                                    Trace.AREA_UI,
                                    "pinch.end",
                                    "ratio=" + String.format(java.util.Locale.ROOT, "%.2f", ratio),
                                )
                                applyUserZoom(ratio)
                            },
                        ),
                ) {
                    PreviewLayer(previewView = previewView, modifier = Modifier.fillMaxSize())

                    ViewfinderOverlay(
                        modifier = Modifier.fillMaxSize(),
                        gridVisible = gridVisible,
                        // The level sits over the middle of the picture, so it is only allowed
                        // while the user is being coached - never at rest.
                        levelVisible = guidanceActive,
                        // The frame, at whatever rect the analysis published - or at the user's
                        // manual adjustment while they are manipulating it. Never a size this
                        // screen chose.
                        frameRect = resolvedFrame,
                        armed = shutterArmed,
                    )

                    if (flashAlpha > 0f) {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .background(Color.White.copy(alpha = flashAlpha)),
                        )
                    }

                    // The lens stops, inside the preview at its bottom-left, with the flip at the
                    // trailing end of the same row - the framed spec's placement, and the reason
                    // the shutter row below has only three slots. Drawn after the capture flash so
                    // a shot does not white out the controls for its 180 ms.
                    LensStopsRow(
                        zoom = zoom,
                        enabled = controlsEnabled,
                        canFlipLens = capabilities.canFlipLens,
                        flipEnabled = controlsEnabled && !flipInFlight,
                        onSelect = { stop ->
                            Trace.info(
                                Trace.AREA_UI,
                                "tap.zoom-chip",
                                "ratio=" + String.format(java.util.Locale.ROOT, "%.2f", stop),
                            )
                            applyUserZoom(stop)
                            haptics.performHapticFeedback(HapticFeedbackType.SegmentTick)
                        },
                        onFlipLens = { flipLens() },
                        modifier = Modifier.align(Alignment.BottomStart),
                    )
                }
            }

            // The spec's 12 dp padding between the photo frame's dead space and the caption line.
            Spacer(modifier = Modifier.height(EdgePadding))

            // The caption line: the answer to a scan that found nothing, else the coach's instruction,
            // else the frame's caption while the coach has nothing to say. It is the only text the
            // viewfinder draws, and it sits in the black dead space below the preview - never over the
            // picture.
            CaptionLine(
                text = nothingWorthFraming ?: instructionLine(
                    coachInstruction = drawn.instruction,
                    manipulation = frameManipulation,
                ),
                // Accent for the frame's own captions, and for "nothing worth framing here": that
                // sentence is the frame's verdict on this view, and it is the one thing on the screen
                // the user has to notice for the tap they just made to have been worth making.
                accent = nothingWorthFraming != null || frameManipulation != null,
            )

            // The control row: timer and pose at its edges, the sparkle at its centre. The sparkle is
            // what summons the frame - it is the scan that makes the analysis publish one - so it is
            // the one control in this row that can act today, and it sits where the row's weight is.
            ControlRow(
                scanEnabled = scanReady,
                scanBusy = scanBusy,
                frameVisible = guidanceShowing,
                onScan = {
                    // A tap on the sparkle always means "scan". Leaving guidance is the tap on the
                    // picture and the X; making the sparkle cancel meant that after any scan or
                    // capture it dropped the box and a third tap was needed to scan again.
                    Trace.info(Trace.AREA_UI, "tap.scan", "control=sparkle")
                    coach.scan()
                    // A scan asks for a fresh analysis, so any manual adjustment is stale by
                    // definition: the frame the user nudged described the previous measurement.
                    manualFrame = null
                    frameManipulation = null
                    haptics.performHapticFeedback(HapticFeedbackType.SegmentTick)
                },
            )

            // The one gap in the column, and it is here on purpose: it is the air above the shutter.
            Spacer(modifier = Modifier.height(RowGap))

            ShutterRow(
                shutterEnabled = controlsEnabled && !capturing,
                armed = shutterArmed,
                // Drawn only once there is a photo to open. Before the first capture the slot would
                // be a dimmed tile that cannot act and cannot say why - one of the three dead
                // controls the audit found in this row. It is now the way into the editor, so it
                // appears the moment there is something to open.
                thumbnailUri = recentShotUri.takeIf { onOpenLibrary != null },
                onShutter = { runCapture() },
                cancelEnabled = guidanceShowing,
                onCancel = {
                    Trace.info(
                        Trace.AREA_UI,
                        "tap.cancel",
                        "frame=" + guidanceShowing + " mode=" + drawn.mode.name,
                    )
                    // The X is what the strip's Photo word used to be: leave guidance. Expressed
                    // through the same pure derivation the strip used, so there is one definition
                    // of what "no guidance" means rather than two that can drift.
                    when (stripActionOf(StripSelection.Photo, drawn.mode, scanReady)) {
                        StripAction.ExitGuidance -> coach.exitGuidance()
                        StripAction.Scan, StripAction.Noop -> Unit
                    }
                    manualFrame = null
                    frameManipulation = null
                    haptics.performHapticFeedback(HapticFeedbackType.SegmentTick)
                },
                onOpenLibrary = onOpenLibrary,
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
                copy = failureCopyOf(failure = state.reason, attempts = retryAttempts),
                modifier = Modifier
                    .align(Alignment.Center)
                    .padding(horizontal = Space.xl),
                onRetry = {
                    Trace.info(
                        Trace.AREA_UI,
                        "tap.retry",
                        "attempt=" + (retryAttempts + 1) + " failure=" + failure.name,
                    )
                    // Counted BEFORE the effect re-runs, so the panel's own copy and the retry
                    // budget cannot disagree: at [MaxCameraRetries] the button is not drawn at all.
                    retryAttempts += 1
                    retryToken += 1
                },
            )

            // The two states that used to draw nothing at all. A black screen with dimmed chrome is
            // indistinguishable from a crash, and the permission dialog can take as long as the
            // user takes to read it.
            is ViewfinderState.RequestingPermission -> PendingPanel(
                message = PendingPermissionMessage,
                modifier = Modifier
                    .align(Alignment.Center)
                    .padding(horizontal = Space.xl),
            )

            is ViewfinderState.Starting,
            is ViewfinderState.Idle,
            -> PendingPanel(
                message = StartingMessage,
                modifier = Modifier
                    .align(Alignment.Center)
                    .padding(horizontal = Space.xl),
            )

            // Ready draws its own controls; there is nothing to explain over the picture.
            is ViewfinderState.Ready -> Unit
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
/**
 * Records a tap on a control that cannot act, and changes nothing else.
 *
 * WHY this exists: a disabled control is invisible in every other log. The user reports "I tapped
 * it and nothing happened", and there is no way to tell a control that was refused from one that
 * was never touched - which is the single most expensive ambiguity in a debugging loop that costs a
 * day per round trip. A tap on a disabled control is therefore a bug signal, not noise, and it is
 * logged at WARN so it stands out in the report.
 *
 * The observer runs on the Initial pass, which is delivered parent-first: the control's own pointer
 * detector runs afterwards on the Main pass and consumes the gesture, but by then the press has
 * already been recorded. Nothing is consumed here, so a disabled control behaves exactly as before.
 *
 * @param label the control's name as a person would say it, e.g. `shutter`.
 * @param enabled the same value the control was drawn with.
 */
private fun Modifier.recordDisabledTap(label: String, enabled: Boolean): Modifier =
    if (enabled) {
        this
    } else {
        this.pointerInput(label) {
            awaitPointerEventScope {
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    if (event.type == PointerEventType.Press) {
                        Trace.warn(
                            Trace.AREA_UI,
                            "tap.disabled",
                            label + ": the control cannot act in this state",
                        )
                    }
                }
            }
        }
    }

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
 * The lens stops inside the preview, at its bottom-left, with the flip at the trailing end - one pill.
 *
 * ## WHY the stops are text inside the picture rather than chips below it
 *
 * This is the layout the iOS recording shows, and it is the right place for them: the stops change
 * what the picture contains, so they belong beside it, within reach of the thumb that is already
 * pinching over it.
 *
 * ## WHY one pill instead of six
 *
 * The row used to be loose text with a dark pill behind whichever stop was active, which produced two
 * defects at once. The inactive ratios had no backdrop at all, so on a blown sky they measured about
 * 1.3:1 and simply disappeared - the spec's own rule is that nothing over the picture sits on less
 * than a 55% scrim. And six separately-pilled stops read as six controls, not as one row.
 *
 * A single 72% pill fixes both: one scrim, one silhouette, one object on the picture. The active stop
 * is then carried by *value* - a filled white circle with black text - which is legible on any scene
 * and needs no second colour, and a 1 dp rule separates the stops from the flip so the flip reads as
 * a different kind of action inside the same cluster rather than as a seventh stop.
 *
 * ## WHY the stops are 48 dp squares inside the pill
 *
 * The pill is 48 dp tall ([Components.lensPill]) and a stop fills it exactly, so the active circle is
 * the height of the container it sits in and the row's width is fixed rather than label-driven. Four
 * stops, an off-ladder readout, the rule and the flip come to 297 dp inside the 352 dp the pill has
 * on a 392 dp screen - see `LayoutCollisionTest`, which is where that budget is asserted. The worst
 * case needs 337 dp of screen: below that (a 320 dp phone, while a pinch is between two stops) the
 * fifth 48 dp pill does not fit and the row's clip would take the flip's rim. That is the price of a
 * stop whose width no longer follows its label, and it is recorded in the test rather than hidden.
 *
 * ## What the row says
 *
 * The active stop is derived from the ratio the LENS reports, not from the last tap: after a pinch
 * that stops between stops, no stop is lit and the exact ratio is drawn in its own pill instead, so
 * the row always describes the picture that is actually on screen. See [ZoomUiState].
 *
 * @param zoom the derived zoom state; a lens with one stop draws no stops and only the flip.
 * @param enabled false while the camera is not ready; the row dims rather than disappearing.
 * @param canFlipLens whether the device has a second lens; the flip is omitted entirely if not.
 * @param flipEnabled false while a flip is already in flight.
 * @param onSelect invoked with the chosen ratio.
 * @param onFlipLens switches to the other lens.
 */
@Composable
private fun LensStopsRow(
    zoom: ZoomUiState,
    enabled: Boolean,
    canFlipLens: Boolean,
    flipEnabled: Boolean,
    onSelect: (Float) -> Unit,
    onFlipLens: () -> Unit,
    modifier: Modifier = Modifier,
) {
    // The whole row is ONE pill, not six. See the KDoc above for why: one container means one scrim,
    // one silhouette and one target, instead of a wall of chips with nothing behind the text.
    val shape = RoundedCornerShape(Radius.pill)
    Row(
        modifier = modifier
            .padding(horizontal = EdgePadding, vertical = Space.xs)
            .height(Components.lensPill)
            .clip(shape)
            // 72%, not 55%: this is a bar of text over a picture, and muted text on the lighter scrim
            // measures 3.27:1 against a blown sky. `DesignTokenTest` asserts both numbers, so the
            // choice is recorded rather than remembered.
            .barScrim(shape)
            .padding(horizontal = Components.lensPillInset),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        zoom.stops.forEach { stop ->
            LensStop(
                label = zoomLabel(stop),
                active = zoom.isActive(stop),
                enabled = enabled,
                onClick = { onSelect(stop) },
            )
        }

        // A ratio the ladder does not name - a pinch that stopped at 1.7x - gets its own pill. The row
        // must never leave the user with no statement of what the lens is actually doing.
        if (zoom.stops.isNotEmpty() && zoom.stops.none { stop -> zoom.isActive(stop) }) {
            LensStop(
                label = zoom.readout,
                active = true,
                enabled = enabled,
                onClick = { },
            )
        }

        if (canFlipLens) {
            // A rule between the stops and the flip, so the flip reads as a different kind of action
            // inside the same cluster rather than as a seventh stop.
            Box(
                modifier = Modifier
                    .padding(horizontal = Space.xs)
                    .width(1.dp)
                    .height(Space.lg)
                    .background(SightlineColors.OnChromeMuted),
            )
            ChromeIconButton(
                description = FlipLensDescription,
                onClick = onFlipLens,
                modifier = Modifier.recordDisabledTap("flip", flipEnabled),
                enabled = flipEnabled,
                scrimmed = false,
            ) { tint ->
                SightlineIcons.Flip(tint = tint)
            }
        }
    }
}

/**
 * One lens stop: muted text at rest, the active one as a filled white CIRCLE with black text.
 *
 * ## WHY the shape is a square box and not a pill
 *
 * The stop used to be `heightIn(min = MinTouchTarget)` with a horizontal padding, so its width
 * followed the label: the active "2x" stop measured about 40 dp by 48 dp and, clipped to
 * `Radius.pill`, read as an oval rather than the circle the design calls for - the owner's "it is
 * not in a circle shape. It is a kind of a rectangle, oval shape". A stop is now one fixed square,
 * `Components.lensStop` on BOTH axes, clipped to [CircleShape]. Equal width and height is the whole
 * of the fix: a circle cannot be anything else, whatever the label is. The square is the 48 dp
 * touch target, so the visible circle and the tappable area are the same object, and it is exactly
 * as tall as the pill that contains it ([Components.lensPill]) - a stop that was taller than its own
 * pill would be clipped by the row's `clip(shape)`.
 *
 * ## WHY the active stop is white and not the accent
 *
 * The accent belongs to the guidance frame and means "this is the target". A zoom stop is a different
 * kind of fact, and giving it the accent would make two unrelated things shout in the same colour -
 * the failure the Nothing and Leica palettes avoid by carrying selection in *value* rather than hue.
 * White-on-black for the active stop, muted white for the rest: selection is legible from the
 * silhouette alone, which survives a blown sky, a dark room, and a colour-blind eye.
 *
 * ## WHY the pill fades in rather than snapping
 *
 * The active stop changes on a tap and on every pinch that crosses a stop, so it is the one piece of
 * state on this screen that can change several times a second. A hard cut reads as flicker; a 120 ms
 * crossfade reads as the selection settling. The duration is `MotionSelectionMs`, and the colour is
 * lerped from the inactive tint to the pill's black so the text does not blink between two colours.
 *
 * @param active true for the stop the lens is at: that one is drawn in the filled circle.
 */
@Composable
private fun LensStop(
    label: String,
    active: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    // A circle, not a stadium: `size` pins both axes to one figure, so no label length can turn it
    // back into the oval that was reported. See the KDoc above.
    val shape = CircleShape
    val selected by animateFloatAsState(
        targetValue = if (active) 1f else 0f,
        animationSpec = tween(durationMillis = SightlineTokens.MotionSelectionMs),
        label = "lensStopSelected",
    )
    val inactiveTint = if (enabled) {
        SightlineColors.OnChromeMuted
    } else {
        SightlineColors.OnChrome.copy(alpha = SightlineTokens.AlphaIconDisabled)
    }
    val tint = lerp(inactiveTint, SightlineColors.Void, selected)
    Box(
        modifier = modifier
            .size(Components.lensStop)
            .clip(shape)
            .background(SightlineColors.OnChrome.copy(alpha = selected), shape)
            .clickable(
                enabled = enabled,
                role = Role.RadioButton,
                onClickLabel = label,
                onClick = onClick,
            )
            // A quarter of the label's room kept back from the rim, so a two-character ratio never
            // touches the circle's edge. The box is a fixed square, so this is padding inside it and
            // not a width: it cannot change the shape.
            .padding(horizontal = Space.xs),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = SightlineType.ModeLabel,
            color = tint,
            maxLines = 1,
            textAlign = TextAlign.Center,
        )
    }
}

/**
 * The top bar: aspect, flash, lens, and the overflow that holds the rest - 48 dp targets, 24 dp glyphs.
 *
 * ## The layout, from the framed spec
 *
 * `3:4` with a chevron, the flash, the lens with a chevron, and `...`. The aspect control shows the
 * ratio as TEXT beside its glyph and tints itself when the selection is a deliberate choice: 3:4, 4:5,
 * 1:1 and 9:16 used to render identically with only a haptic for feedback, so the user could cycle the
 * whole row and never learn what the next photo would be. See [aspectChipOf].
 *
 * The lens control IS the flip, and its chevron is what says so: it switches to the other lens rather
 * than opening a list, because a front/back switch is the only lens choice this app has. It is the same
 * action as the flip at the end of the lens-stop row inside the preview - two affordances, one handler,
 * one enable state - because the bar is where a thumb starts and that row is where it already is while
 * it zooms.
 *
 * The grid and the pro controls moved behind the `...`. The framed spec's bar has four items and a grid
 * is not one of them, but deleting a control a user may rely on is not what "match the layout" means,
 * so both live one tap away. The overflow expands a row under the bar rather than opening a menu: no new
 * surface, no new dismissal rule, and the same 48 dp targets as everything else.
 *
 * The pro glyph is drawn only when the lens can honour manual controls AND the host supplied a handler
 * for the panel. `proAvailable` alone was not enough: the shell passes no handler today, so the button
 * was drawn dimmed on every device that supports pro - a promise with no panel behind it.
 *
 * @param enabled false while the camera is not live; every control dims together, because a top bar
 *   half of which looks live is worse than one that is uniformly off.
 */
@Composable
private fun TopBar(
    capabilities: ViewfinderCapabilities,
    flashEnabled: Boolean,
    gridVisible: Boolean,
    selectedAspect: ShotAspect?,
    enabled: Boolean,
    canFlipLens: Boolean,
    flipEnabled: Boolean,
    onToggleFlash: () -> Unit,
    onToggleGrid: () -> Unit,
    onCycleAspect: () -> Unit,
    onOpenProControls: (() -> Unit)?,
    onFlipLens: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val aspect = aspectChipOf(
        options = capabilities.shotAspects,
        selected = selectedAspect,
    )
    var overflowOpen by remember { mutableStateOf(false) }

    Column(modifier = modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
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
                if (aspect.visible) {
                    ChromeIconButton(
                        description = aspect.description,
                        onClick = onCycleAspect,
                        modifier = Modifier.recordDisabledTap("aspect", enabled),
                        enabled = enabled,
                        // The accent means "you changed this": the default shape is drawn plain, a
                        // deliberate choice is tinted. That is the one piece of state the old chip
                        // could not express at all.
                        active = aspect.highlighted,
                        label = aspect.label,
                        trailing = { tint -> SightlineIcons.Chevron(tint = tint) },
                    ) { tint ->
                        SightlineIcons.Aspect(tint = tint)
                    }
                }

                if (capabilities.hasFlash) {
                    ChromeIconButton(
                        description = if (flashEnabled) "Turn flash off" else "Turn flash on",
                        onClick = onToggleFlash,
                        modifier = Modifier.recordDisabledTap("flash", enabled),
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

                if (canFlipLens) {
                    ChromeIconButton(
                        description = FlipLensDescription,
                        onClick = onFlipLens,
                        modifier = Modifier.recordDisabledTap("lens", flipEnabled),
                        enabled = flipEnabled,
                        trailing = { tint -> SightlineIcons.Chevron(tint = tint) },
                    ) { tint ->
                        SightlineIcons.Flip(tint = tint)
                    }
                }
            }

            ChromeIconButton(
                description = MoreControlsDescription,
                onClick = { overflowOpen = !overflowOpen },
                modifier = Modifier.recordDisabledTap("overflow", enabled),
                enabled = enabled,
                active = overflowOpen,
            ) { tint ->
                SightlineIcons.More(tint = tint)
            }
        }

        // The overflow row expands instead of appearing. It used to pop into existence at full height,
        // which made a tap on `...` look like the bar had been replaced rather than opened; a 200 ms
        // expand with a fade reads as the bar making room. Nothing about the row's contents, its tags
        // or its handlers changes.
        AnimatedVisibility(
            visible = overflowOpen,
            enter = expandVertically(
                animationSpec = tween(durationMillis = SightlineTokens.MotionOverlayExpandMs),
                expandFrom = Alignment.Top,
            ) + fadeIn(animationSpec = tween(durationMillis = SightlineTokens.MotionOverlayExpandMs)),
            exit = shrinkVertically(
                animationSpec = tween(durationMillis = SightlineTokens.MotionOverlayExpandMs),
                shrinkTowards = Alignment.Top,
            ) + fadeOut(animationSpec = tween(durationMillis = SightlineTokens.MotionOverlayExpandMs)),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(TopBarHeight)
                    .padding(horizontal = EdgePadding),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Space.xs),
            ) {
                ChromeIconButton(
                    description = GridDescription,
                    onClick = onToggleGrid,
                    modifier = Modifier.recordDisabledTap("grid", enabled),
                    enabled = enabled,
                    active = gridVisible,
                ) { tint ->
                    SightlineIcons.Grid(tint = tint)
                }

                if (capabilities.proAvailable && onOpenProControls != null) {
                    ChromeIconButton(
                        description = ProControlsDescription,
                        onClick = onOpenProControls,
                        modifier = Modifier.recordDisabledTap("pro-controls", enabled),
                        enabled = enabled,
                    ) { tint ->
                        SightlineIcons.Develop(tint = tint)
                    }
                }
            }
        }
    }
}

/**
 * The caption line below the preview: one centred sentence, in the black dead space.
 *
 * ## What it says, and who wins
 *
 * The answer to a scan that found nothing ("nothing worth framing here"), else the coach's instruction,
 * else the frame's own caption while the user is manipulating it - see `instructionLine`, where that
 * arbitration is written down and tested. The line is single-line and ellipsises rather than wrapping,
 * because two lines of text under a 3:4 preview would push the shutter row down at the exact moment the
 * coach started talking.
 *
 * ## Why the frame's caption and the nothing-worthy message are accent
 *
 * The frame's captions belong to the yellow frame and are drawn in its colour, which is the framed
 * spec's instruction. The coach's guidance stays white because `docs/UI_SPEC.md` makes the accent an
 * identity colour - and the accent is reserved for sentences that are the app's own verdict rather than
 * advice the user may ignore. "Nothing worth framing here" is such a verdict: it is the only feedback
 * for a tap that found nothing, so it is drawn in the one colour this screen uses to mean "look at
 * this" rather than in the same white as the guidance the user has learned to read past.
 *
 * The crossfade is short and linear in feel because both states are static text: a longer fade reads as
 * the app thinking, and a slide would move the sentence sideways for no reason.
 *
 * @param text the line to draw, or null when there is nothing to say.
 * @param accent true while the line is the frame's own caption or the nothing-worthy message.
 */
@Composable
private fun CaptionLine(
    text: String?,
    accent: Boolean,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(CaptionRowHeight)
            .padding(horizontal = EdgePadding),
        contentAlignment = Alignment.Center,
    ) {
        Crossfade(
            targetState = text,
            animationSpec = tween(durationMillis = HintCrossfadeMs),
            label = "captionCrossfade",
        ) { line ->
            if (line != null) {
                Text(
                    text = line,
                    style = SightlineType.GuidanceCaption,
                    color = if (accent) SightlineColors.Accent else SightlineColors.TextPrimary,
                    maxLines = 1,
                    softWrap = false,
                    // Ellipsis, not a mid-word clip: a truncated glyph run looks like a broken layout,
                    // while "..." reads as a shortened sentence.
                    overflow = TextOverflow.Ellipsis,
                    textAlign = TextAlign.Center,
                    modifier = Modifier
                        .fillMaxWidth()
                        .semantics { liveRegion = LiveRegionMode.Polite },
                )
            }
        }
    }
}

/**
 * The bottom row: library thumb, shutter, and the X - fixed relative positions, because that is where a
 * thumb lands and users arrive trained by the system camera.
 *
 * The X is the framed spec's cancel, and it does what the mode strip's Photo word used to do: leave
 * guidance and close the frame. It took the flip's slot, because the flip moved into the lens-stop row
 * inside the preview where the spec puts it - so the row keeps three slots and the shutter stays
 * centred.
 *
 * The shutter is [Shutter] from `core-ui`: 66 dp ring and disc inside an 88 dp touch target, with 3 dp
 * of edge rejection so a grip on the ring does not fire, and the 90/180 ms press. `armed` turns on its
 * 2 dp accent ring, which is the app's only "you are level" signal.
 *
 * ## WHY this row is 96 dp and the neighbours are 48
 *
 * The shutter is the primary action, and primary is a property of the whole row, not of the button:
 * - It is the only filled white disc on the screen. Every other control is a 1.75 dp stroked glyph at
 *   70% white, so the shutter is the brightest object on the picture's frame.
 * - It has [Components.shutterClearance] of guaranteed empty space either side (the spacers below),
 *   and 8 dp of empty band above it (the gap before this row). Nothing crowds it.
 * - The two controls that share the row are a 40 dp tile and a 48 dp glyph, both of which sit inside
 *   the same 96 dp band without approaching the shutter's mass.
 *
 * That is the hierarchy in one sentence: one big white circle, two small grey ones, and air.
 */
@Composable
private fun ShutterRow(
    shutterEnabled: Boolean,
    armed: Boolean,
    cancelEnabled: Boolean,
    thumbnailUri: Uri?,
    onShutter: () -> Unit,
    onCancel: () -> Unit,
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
        // The left and right weights are kept even when a control is absent, so the shutter stays
        // centred: a row whose middle moves with the state of the left slot is a shutter the thumb
        // has to go looking for on every shot.
        Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
            if (thumbnailUri != null && onOpenLibrary != null) {
                LibraryThumb(photoUri = thumbnailUri, onClick = onOpenLibrary)
            }
        }

        // A floor on the space around the primary control, so a future wide control in either
        // weighted box cannot crowd it. The weights centre the shutter; these guarantee the air.
        Spacer(modifier = Modifier.width(Components.shutterClearance))

        Shutter(
            onCapture = onShutter,
            // Tagged on the Shutter itself rather than on a wrapper: the click and the disabled
            // state are semantics of this node, so a test can both assert readiness and press it
            // through one tag. A wrapping Box would carry the tag but none of the actions.
            modifier = Modifier
                .testTag(SightlineTestTags.SHUTTER)
                .recordDisabledTap("shutter", shutterEnabled),
            enabled = shutterEnabled,
            aligned = armed,
        )

        Spacer(modifier = Modifier.width(Components.shutterClearance))

        Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) {
            ChromeIconButton(
                description = CancelDescription,
                onClick = onCancel,
                modifier = Modifier.recordDisabledTap("cancel", cancelEnabled),
                enabled = cancelEnabled,
            ) { tint ->
                SightlineIcons.Close(tint = tint)
            }
        }
    }
}

/**
 * The library thumb: a 40 dp tile in a 48 dp target, showing the last photo this screen captured.
 *
 * WHY it exists only after a capture: it used to be drawn always, dimmed, with no handler behind it -
 * a slot that looked like every camera app's review button and did nothing when pressed. It is now
 * the way into the editor (a capture no longer navigates away), so it is drawn exactly when there is
 * a photo to open, and it shows that photo rather than a generic glyph.
 *
 * The bitmap is decoded once per URI, off the main thread, at a sampled size: the master JPEG is a
 * full-resolution file and decoding it whole for a 40 dp tile would cost tens of megabytes on the
 * main thread for something the user sees for a second. A decode that fails leaves the glyph tile in
 * place, which is still a working control - the tap opens the editor either way.
 */
@Composable
private fun LibraryThumb(
    photoUri: Uri,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val shape = RoundedCornerShape(Radius.sm)
    val thumbnail = rememberThumbnail(photoUri)
    Box(
        modifier = modifier
            .size(MinTouchTarget)
            // The same radius as the tile it contains: the 48 dp target used to be clipped to a
            // circle while the 40 dp photo inside it was a rounded square, so the press feedback and
            // the picture disagreed about what shape this control is.
            .clip(shape)
            // Appears only after a successful capture, which makes it the end-to-end assertion
            // that the bind, the writer and the permission path all worked. See SightlineTestTags.
            .testTag(SightlineTestTags.THUMBNAIL)
            .clickable(
                enabled = true,
                role = Role.Button,
                onClickLabel = LibraryDescription,
                onClick = onClick,
            )
            .semantics { contentDescription = LibraryDescription },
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
            if (thumbnail != null) {
                Image(
                    bitmap = thumbnail,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                SightlineIcons.Library(tint = SightlineColors.OnChrome)
            }
        }
    }
}

/**
 * Decodes a small bitmap for the library thumb, once per URI.
 *
 * WHY the sampling: `BitmapFactory` with `inJustDecodeBounds` first reports the stored size without
 * allocating the pixels, and `inSampleSize` then decodes at the nearest power of two that still
 * covers the tile. A 12 MP JPEG becomes a few hundred kilobytes instead of fifty megabytes, which
 * matters because this runs while the viewfinder is live and the camera holds its own buffers.
 *
 * Null when the URI cannot be read. A thumbnail that will not decode is not worth an error: the tile
 * falls back to its glyph and the tap still opens the editor.
 */
@Composable
private fun rememberThumbnail(uri: Uri): ImageBitmap? {
    val thumbnail by produceState<ImageBitmap?>(initialValue = null, key1 = uri) {
        value = withContext(Dispatchers.IO) {
            try {
                decodeThumbnail(uri)
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (throwable: Throwable) {
                Log.w(TAG, "Could not decode the library thumbnail for $uri", throwable)
                // The file NAME only: a trace must never carry a user's file path.
                Trace.warn(
                    Trace.AREA_UI,
                    "thumbnail.failed",
                    throwable.javaClass.name + ": could not decode " + uri.lastPathSegment,
                )
                null
            }
        }
    }
    return thumbnail
}

/**
 * The decode itself, kept out of the composable so the coroutine body above stays one expression.
 *
 * @return the sampled bitmap, or null when the file cannot be read or reports no size.
 */
private fun decodeThumbnail(uri: Uri): ImageBitmap? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(uri.path, bounds)
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

    val options = BitmapFactory.Options().apply {
        // A power of two at or above the tile's own size: decoding larger would be wasted pixels,
        // decoding smaller would blur a 40 dp square at 3x density.
        inSampleSize = sampleSizeFor(shortEdge = minOf(bounds.outWidth, bounds.outHeight))
    }
    val bitmap = BitmapFactory.decodeFile(uri.path, options) ?: return null
    return bitmap.asImageBitmap()
}

/**
 * The smallest power of two that still leaves at least [target] pixels on the short edge.
 *
 * WHY a power of two: `BitmapFactory` documents `inSampleSize` as a power of two for every decoder
 * that supports it, and any other value is rounded down to one by the platform - asking for 3 would
 * silently give 2, which is exactly the kind of guess this file does not make.
 */
private fun sampleSizeFor(shortEdge: Int, target: Int = ThumbnailTargetPx): Int {
    var sample = 1
    while (shortEdge / (sample * 2) >= target) {
        sample *= 2
    }
    return sample
}

/**
 * The control row: timer and pose, centred, with the sparkle at its trailing end.
 *
 * ## Where the sparkle went, and why there
 *
 * The framed spec does not say where the iOS app puts its sparkle, so this is a decision rather than a
 * measurement: it goes at the trailing end of the control row, the row of occasional, secondary controls
 * below the caption. It is the first place a thumb reaches under the picture, it is not over the
 * photograph, and it does not compete with the shutter - the three properties the old hint-row placement
 * was chosen for, in the row this layout actually has.
 *
 * The sparkle is what makes the frame appear: it starts the scan, and the scan is what makes the
 * analysis publish a rectangle. So it is the only control in this row that can act today; the two beside
 * it are drawn dimmed with a description that says why, which is the rule [ScanUnavailableDescription]
 * already follows for a device that cannot analyse frames.
 *
 * ## Why the sparkle spins while it works
 *
 * A scan does not resolve on the tap. It queues a request that the analysis thread drains on its next
 * frame, scores a scene that has not been measured yet, and retries up to three times if there is
 * nothing scoreable in it - so the honest duration of a tap is a few hundred milliseconds, and
 * sometimes a whole second. A control that looks identical throughout that window is indistinguishable
 * from one that never received the tap, which is precisely the complaint this change answers. The ring
 * is drawn around the glyph rather than replacing it, so the control keeps its identity while it works,
 * and it is accent-coloured because the accent is this app's one "something is happening" colour.
 *
 * @param scanEnabled false when no analysis frames are arriving, so no scan can complete.
 * @param scanBusy true while a scan is queued or in flight; the sparkle draws a turning ring.
 * @param frameVisible true while a frame is on screen; the sparkle reports it as active.
 */
@Composable
private fun ControlRow(
    scanEnabled: Boolean,
    scanBusy: Boolean,
    frameVisible: Boolean,
    onScan: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(ControlRowHeight)
            .padding(horizontal = EdgePadding),
    ) {
        // The two controls this build cannot honour go to the edges, at disabled weight, so they read
        // as the row's context rather than as its content.
        Box(modifier = Modifier.align(Alignment.CenterStart)) {
            ChromeIconButton(
                description = TimerDescription,
                onClick = null,
                enabled = false,
            ) { tint ->
                SightlineIcons.Timer(tint = tint)
            }
        }
        Box(modifier = Modifier.align(Alignment.CenterEnd)) {
            ChromeIconButton(
                description = PoseDescription,
                onClick = null,
                enabled = false,
            ) { tint ->
                SightlineIcons.Pose(tint = tint)
            }
        }

        // The row's one live action, at the row's centre of gravity. A control that is the only thing
        // in its row that works has to be where the eye lands first, and the centre of a 48 dp band
        // between two 38%-opacity glyphs is the strongest position on this screen after the shutter.
        Box(modifier = Modifier.align(Alignment.Center)) {
            ChromeIconButton(
                description = when {
                    scanBusy -> ScanBusyDescription
                    scanEnabled -> ScanDescription
                    else -> ScanUnavailableDescription
                },
                onClick = onScan,
                modifier = Modifier.recordDisabledTap("scan", scanEnabled),
                enabled = scanEnabled,
                active = frameVisible,
                busy = scanBusy,
            ) { tint ->
                SightlineIcons.Scan(tint = tint)
            }
        }
    }
}

/**
 * WHY there are no glyph composables here any more
 *
 * This file used to draw three glyphs of its own - the overflow dots, the chevron and the pose figure -
 * while every other icon in the app came from `SightlineIcons`. Three local glyphs meant three more
 * places for the stroke weight, the box size and the caps to drift from the one rule the icon set
 * exists to enforce: the chevron's 1.75 dp stroke was written out as a literal here while the set read
 * it from `SightlineTokens.IconStrokeDp`. They now live in the icon set as `SightlineIcons.More`,
 * `SightlineIcons.Chevron` and `SightlineIcons.Pose`, drawn at the same weight from the same tokens.
 */

/**
 * What a drag on the preview is doing.
 *
 * WHY an enum and not a pair of Booleans: there are two drags (resize and move) plus "this drag is not
 * ours", and a Boolean pair makes "both" representable. The value lives in the pointer handler's own
 * scope, so no composable reads it and it never causes a recomposition.
 */
private enum class FrameDrag {
    None,
    Resize,
    Move,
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
 * @param label optional text drawn beside the glyph, in the same tint. WHY it exists: the aspect
 *   control has four states that a single glyph cannot express, and the only honest way to show
 *   which one is current is to print it. A labelled control keeps the 48 dp minimum HEIGHT and
 *   grows horizontally, so it stays one shape in one place rather than a second kind of button.
 * @param trailing an optional glyph drawn after the label, in the same tint. WHY it exists: the framed
 *   spec's bar shows a chevron beside the aspect and the lens, and the chevron is what says the control
 *   changes something rather than reporting something.
 * @param busy true while the control's action is in flight. WHY it exists: an action that takes hundreds
 *   of milliseconds - a scan waits for the next analysis frame and may retry three times - has to look
 *   like work in progress, because a control that is pixel-identical before and after a tap reads as a
 *   control that ignored it. The ring is drawn over the control rather than replacing its glyph so the
 *   control keeps its identity and its hit target while it works.
 * @param scrimmed whether the control paints its own 55% scrim. True everywhere except inside the
 *   lens-stop pill, where the pill is already the backdrop: two scrims stacked would read as a darker
 *   circle sitting on a lighter pill, i.e. as a second, heavier button, which is precisely the
 *   hierarchy this screen is trying to remove.
 */
@Composable
private fun ChromeIconButton(
    description: String,
    onClick: (() -> Unit)?,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    active: Boolean = false,
    busy: Boolean = false,
    label: String? = null,
    trailing: (@Composable (Color) -> Unit)? = null,
    scrimmed: Boolean = true,
    icon: @Composable (Color) -> Unit,
) {
    val actionable = enabled && onClick != null
    // Three tints and no fourth: disabled, active, idle. Idle is 70% white rather than full white so
    // that the hierarchy holds at a glance - a screen where every glyph is 100% white has no primary
    // object on it, and the shutter (the only filled white mass) would be competing with eight icons
    // instead of being the brightest thing in the chrome.
    val tint = when {
        !actionable -> SightlineColors.OnChrome.copy(alpha = SightlineTokens.AlphaIconDisabled)
        active -> SightlineColors.Accent
        else -> SightlineColors.OnChromeMuted
    }
    val size = if (label == null) {
        Modifier.size(MinTouchTarget)
    } else {
        Modifier.heightIn(min = MinTouchTarget)
    }
    val scrim = if (scrimmed) Modifier.chromeScrim(CircleShape) else Modifier
    Box(
        modifier = modifier
            .then(size)
            .clip(CircleShape)
            .then(scrim)
            .clickable(
                enabled = actionable,
                role = Role.Button,
                onClickLabel = description,
                onClick = { onClick?.invoke() },
            )
            .semantics {
                contentDescription = description
                if (!actionable) disabled()
            }
            .padding(horizontal = if (label == null) 0.dp else Space.sm),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Space.xs),
        ) {
            icon(tint)
            if (label != null) {
                // Crossfaded, not swapped: this label is the only text in the top bar and it changes
                // when the user cycles the aspect, which is a mode change. A hard swap reads as a
                // repaint; a 120 ms crossfade reads as the control settling on a new value.
                Crossfade(
                    targetState = label,
                    animationSpec = tween(durationMillis = SightlineTokens.MotionSelectionMs),
                    label = "chromeLabel",
                ) { text ->
                    Text(
                        text = text,
                        style = SightlineType.HudReadout,
                        color = tint,
                        maxLines = 1,
                    )
                }
            }
            if (trailing != null) {
                trailing(tint)
            }
        }
        // Drawn last so it sits over the glyph, and only while busy so no control carries a spinner it
        // is not using.
        if (busy) {
            ScanBusyRing()
        }
    }
}

/**
 * The turning ring that says a scan is running, drawn around a control's glyph.
 *
 * One 90-degree arc on a 2 dp stroke at the control's own radius: enough motion to read as work at arm's
 * length, small enough that it never competes with the picture behind it. Accent-coloured because the
 * accent is this app's only "something is happening" colour, and stroked rather than filled so the glyph
 * underneath stays legible.
 *
 * WHY a `BoxScope` extension: it fills the control it is placed in, which is the only way the ring's
 * radius follows the 48 dp touch target instead of being a second, guessed constant.
 */
@Composable
private fun BoxScope.ScanBusyRing() {
    val transition = rememberInfiniteTransition(label = "scanBusy")
    val angle: Float by transition.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = ScanBusySpinMs, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "scanBusyAngle",
    )
    Canvas(
        modifier = Modifier
            .matchParentSize()
            .rotate(angle)
            .clearAndSetSemantics { },
    ) {
        val strokePx = 2.dp.toPx()
        // Inset by half the stroke so the arc's outer edge lands on the control's edge rather than a
        // pixel outside it, which the parent's circle clip would shave into a flat spot.
        val inset = strokePx / 2f
        drawArc(
            color = SightlineColors.Accent,
            startAngle = -90f,
            sweepAngle = 90f,
            useCenter = false,
            topLeft = Offset(inset, inset),
            size = Size(size.width - strokePx, size.height - strokePx),
            style = Stroke(width = strokePx, cap = StrokeCap.Round),
        )
    }
}

/**
 * Shown when the camera could not be opened.
 *
 * The words and the retry button both come from [FailureCopy], which is pure and tested: the panel
 * used to hardcode "Another app may be using it" for every failure - false after a failed lens flip -
 * and always drew a button that could be pressed forever on a device whose camera can never open.
 *
 * @param copy the title, the explanation and whether retrying is still worth offering.
 * @param onRetry re-runs the binding effect. Not called at all when [FailureCopy.retryOffered] is
 *   false, because the button is not drawn.
 */
@Composable
private fun FailurePanel(
    copy: FailureCopy,
    onRetry: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val shape = RoundedCornerShape(Radius.lg)
    Column(
        modifier = modifier
            .clip(shape)
            .background(SightlineColors.Surface)
            .border(1.dp, SightlineColors.Hairline, shape)
            .padding(Space.xl)
            // Lets a failing test read "the camera would not open" instead of just "no shutter".
            .testTag(SightlineTestTags.STATUS_PANEL),
        verticalArrangement = Arrangement.spacedBy(Space.md),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = copy.title,
            style = SightlineType.ScreenTitle,
            color = SightlineColors.TextPrimary,
            textAlign = TextAlign.Center,
        )
        Text(
            text = copy.body,
            style = SightlineType.GuidanceCaption,
            color = SightlineColors.TextSecondary,
            textAlign = TextAlign.Center,
        )
        if (copy.retryOffered) {
            PanelButton(
                label = "Try again",
                description = RetryDescription,
                onClick = onRetry,
                modifier = Modifier.padding(top = Space.xs),
            )
        }
    }
}

/**
 * What the screen says while it has nothing to show yet.
 *
 * WHY this exists: RequestingPermission and Starting rendered NO panel, so the screen was a black
 * rectangle with dimmed chrome while the system permission dialog was up. A user cannot tell that
 * apart from a frozen app, and the dialog can stay up for as long as they take to read it.
 *
 * Deliberately plain text with no button and no progress indicator: there is nothing the user can
 * press here (the permission prompt belongs to the system, and the bind takes milliseconds), and a
 * spinner that never resolves is its own kind of lie.
 */
@Composable
private fun PendingPanel(
    message: String,
    modifier: Modifier = Modifier,
) {
    Text(
        text = message,
        style = SightlineType.GuidanceCaption,
        color = SightlineColors.TextSecondary,
        textAlign = TextAlign.Center,
        modifier = modifier
            .semantics { liveRegion = LiveRegionMode.Polite }
            // Same tag as the failure panel: a test asking "why is the shutter disabled?" gets one
            // answer either way, and the panel's own text says which of the two it is.
            .testTag(SightlineTestTags.STATUS_PANEL),
    )
}

/**
 * The bordered pill the panels use for their one action.
 *
 * Material's `Button` is avoided for the same reason the permission panel avoids it: its ripple
 * and container colours come from the scheme and read as generic chrome over a black viewfinder.
 */
@Composable
private fun PanelButton(
    label: String,
    description: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val shape = RoundedCornerShape(Radius.pill)
    Box(
        modifier = modifier
            .height(MinTouchTarget)
            .clip(shape)
            .background(SightlineColors.SurfaceHigh)
            .border(1.dp, SightlineColors.Hairline, shape)
            .clickable(
                role = Role.Button,
                onClickLabel = description,
                onClick = onClick,
            )
            .semantics { contentDescription = description }
            .padding(horizontal = Space.xl),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = SightlineType.Subtitle,
            color = SightlineColors.TextPrimary,
        )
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
