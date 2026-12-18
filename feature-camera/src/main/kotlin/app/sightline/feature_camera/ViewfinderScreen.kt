package app.sightline.feature_camera

import android.util.Log
import androidx.camera.core.CameraSelector
import androidx.camera.core.ExperimentalUseCaseApi
import androidx.camera.core.ImageCapture
import androidx.camera.view.PreviewView
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import app.sightline.camera.aspect.ShotAspect
import app.sightline.camera.capabilities.CameraCapabilities
import app.sightline.camera.session.CameraSession
import app.sightline.core_ui.theme.MinTouchTarget
import app.sightline.core_ui.theme.Radius
import app.sightline.core_ui.theme.SightlineColors
import app.sightline.core_ui.theme.Space
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val TAG = "ViewfinderScreen"

private const val FlipLensDescription = "Switch camera"
private const val ScanPlaceholderDescription = "Scan. Not available yet."
private const val RetryDescription = "Try opening the camera again"
private const val ProControlsDescription = "Pro controls"
private const val ProControlsPlaceholderDescription = "Pro controls. Not available yet."

/** Opacity of the small circular buttons so the image stays readable underneath them. */
private const val ControlScrimAlpha = 0.55f

/** Size of the glyph inside a 48 dp control. */
private val ControlGlyphInset = Space.md

/**
 * Where the camera binding has got to. Private because it is an implementation detail of the
 * binding effect; the screen exposes it only as a [ViewfinderState].
 */
private enum class BindingPhase {
    Idle,
    Starting,
    Bound,
    Failed,
}

/**
 * The full-bleed viewfinder.
 *
 * Layout, bottom to top: the preview fills the whole window (behind the status and navigation bars),
 * the [ViewfinderOverlay] draws the grid, level and safe-area frame on top of it, and the controls
 * sit in the areas the system leaves free.
 *
 * Why the controls are positioned the way they are:
 * - The shutter is centred horizontally and anchored to the bottom, inside a bar that is at most
 *   about 160 dp tall including insets. On a 6.7" device that is roughly 850 dp of usable height, so
 *   the shutter's centre lands around 88% down the screen: comfortably inside the bottom third, and
 *   inside the arc a thumb can reach without regripping.
 * - Nothing in the control bar has a fixed height. The buttons use `heightIn(min = ...)` or a fixed
 *   square, and the only text in the controls is the aspect-ratio label at `labelSmall`. At a 2x
 *   font scale that label doubles, the chips grow with it because their height is a minimum rather
 *   than a maximum, and the chip row scrolls horizontally instead of being clipped. The bar is never
 *   given a height budget it could exceed.
 * - The lens flip and the (disabled) scan slot are stacked on the right. The spec asks for the flip
 *   on the right and the scan slot bottom-right; stacking them keeps both on the right edge, with
 *   scan as the bottom-most element, without pushing the shutter off centre. The pro affordance
 *   joins that stack above the flip, because it belongs with the other lens-level actions.
 * - The flash toggle and the zoom readout share the top-left corner: both describe the lens that is
 *   currently bound, and both disappear when the lens cannot back them.
 *
 * Which controls exist is decided entirely by [ViewfinderCapabilities], never by this file. The
 * screen draws the flash toggle only when the bound lens has a flash unit, the chip row only for
 * shapes the sensor can actually deliver, and the pro affordance only when at least one manual
 * control can be driven. A device that can do none of those shows none of them, and that is a gate
 * on a value read from the hardware, not a list of device names.
 *
 * Edge-to-edge: the host window is switched to draw behind the system bars from a DisposableEffect
 * and restored on dispose. Doing it here rather than in the Activity means the viewfinder is
 * genuinely full-bleed wherever it is hosted, and the controls compensate with their own insets.
 *
 * @param modifier applied to the root box.
 * @param initialLensFacing lens to open with, using `CameraSelector.LENS_FACING_*`.
 * @param capabilitiesOf maps the camera module's report to the controls that may be drawn. Injectable
 *   so a host or a screenshot test can substitute a profile; the default is the real mapping in
 *   [viewfinderCapabilitiesOf].
 * @param onCapture suspends until the capture has been requested. The screen guarantees it is never
 *   invoked twice concurrently, so a double tap cannot produce two photographs.
 * @param onAspectSelected receives the shot shape a capture should be cropped to: once with the
 *   lens's default when the preview comes up, and again on every chip tap. The caller applies it
 *   through `CropGeometry` at capture time. The preview is deliberately not re-shaped: `CameraSession`
 *   has no aspect setter, the preview surface is filled and centre-cropped by `PreviewView`, and
 *   resizing the capture use case to change a preview rectangle would make the viewfinder disagree
 *   with the file that is actually written. Defaults to a no-op so an existing host keeps compiling;
 *   with a no-op the crop simply stays at the lens default.
 * @param onOpenProControls opens the manual-controls panel. When null the pro affordance is drawn
 *   disabled and says so, rather than looking tappable and doing nothing.
 * @param onCaptureError receives anything [onCapture] throws (other than cancellation) so the caller
 *   can surface it. Kept as a callback so this screen does not own error UI it cannot describe.
 */
@OptIn(ExperimentalUseCaseApi::class)
@Composable
@Suppress("DEPRECATION")
fun ViewfinderScreen(
    modifier: Modifier = Modifier,
    initialLensFacing: Int = CameraSelector.LENS_FACING_BACK,
    capabilitiesOf: (CameraCapabilities?) -> ViewfinderCapabilities = ::viewfinderCapabilitiesOf,
    onCapture: suspend () -> Unit,
    onAspectSelected: (ShotAspect) -> Unit = {},
    onOpenProControls: (() -> Unit)? = null,
    onCaptureError: (Throwable) -> Unit = {},
    onSessionReady: (CameraSession) -> Unit = {},
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    val permission = rememberCameraPermissionState()

    // The view is created once and handed to both the AndroidView host and the session. Creating a
    // View here is not camera work: no binding, no surface request, nothing that touches the sensor.
    val previewView = remember(context) {
        PreviewView(context).apply {
            // FILL_CENTER is the scale type that fills the view and crops the overflow, i.e. the
            // behaviour the View-based CameraX API calls RESIZE_MODE_FILL_CENTER. PreviewView
            // renamed it to ScaleType, so this is the correct spelling in 1.7.0.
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
    // time. The screen still creates and destroys the session - this is a read-only seam, not a
    // transfer of ownership. It exists because CaptureController needs the use case that is bound
    // at the instant of capture, and only this composable knows which one that is after a lens
    // switch.
    LaunchedEffect(session) { onSessionReady(session) }

    var phase by remember(session) { mutableStateOf(BindingPhase.Idle) }
    var retryToken by remember(session) { mutableStateOf(0) }
    var capturing by remember { mutableStateOf(false) }
    var gridVisible by remember { mutableStateOf(false) }
    var levelVisible by remember { mutableStateOf(true) }
    var flashEnabled by remember { mutableStateOf(false) }

    val rawCapabilities by session.capabilities.collectAsState()
    val capabilities = remember(rawCapabilities, capabilitiesOf) {
        capabilitiesOf(rawCapabilities)
    }

    // Keyed on `capabilities`, so switching lens re-seeds the selection: an aspect the old lens
    // could deliver may not exist on the new one, and keeping the stale choice would leave a chip
    // selected that is no longer drawn, or a crop the sensor cannot produce. A null default (no
    // report yet, unknown sensor) leaves the selection null, which the effect below ignores.
    var selectedAspect by remember(capabilities) { mutableStateOf(capabilities.defaultAspect) }

    // Tells the caller which shape captures should use, including the initial default, so the
    // capture crop and the highlighted chip can never disagree. One effect, keyed on the selection,
    // rather than a chip-tap handler plus a separate "initial value" path.
    LaunchedEffect(selectedAspect) {
        selectedAspect?.let { aspect -> onAspectSelected(aspect) }
    }

    // Binding lives in an effect, never in the composition body: the body can run many times per
    // frame, and binding a camera on every recomposition would be catastrophic. The keys are the
    // session, the permission answer and the retry counter, so it re-runs exactly when one of those
    // genuinely changes.
    //
    // Rotation is not a key on purpose. CameraSession owns targetRotation: it sets it on both use
    // cases at bind time and re-applies it from its DisplayManager listener, which fires on every
    // rotation. Re-binding here on a configuration change would flash the preview and would race
    // that listener, so this screen deliberately does not duplicate it.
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
    // is rebuilt - which is what a lens switch does. Keying on the resolved capabilities gives us a
    // new value after every rebind.
    //
    // The first line is the gate, not a guard: a lens with no flash unit must never be left with
    // FLASH_MODE_ON, so a stale "on" from the previous lens is cleared here rather than being
    // carried over. Setting the state re-runs this effect once with flashEnabled = false, which
    // then returns immediately, so there is no loop.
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

    val triggerShutter: () -> Unit = {
        // The guard is checked and set synchronously, before the coroutine is launched, so a second
        // tap in the same frame sees `capturing == true` and is dropped. Together with the shutter's
        // own `enabled = false` this is the double-tap protection.
        if (!capturing && controlsEnabled) {
            capturing = true
            scope.launch {
                try {
                    onCapture()
                } catch (cancellation: CancellationException) {
                    throw cancellation
                } catch (throwable: Throwable) {
                    onCaptureError(throwable)
                } finally {
                    capturing = false
                }
            }
        }
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(SightlineColors.Ink),
    ) {
        PreviewLayer(previewView = previewView, modifier = Modifier.fillMaxSize())

        ViewfinderOverlay(
            modifier = Modifier.fillMaxSize(),
            gridVisible = gridVisible,
            levelVisible = levelVisible,
        )

        if (state is ViewfinderState.Ready || state is ViewfinderState.Starting) {
            TopControlBar(
                modifier = Modifier.align(Alignment.TopCenter),
                capabilities = capabilities,
                flashEnabled = flashEnabled,
                onToggleFlash = { flashEnabled = !flashEnabled },
                selectedAspect = selectedAspect,
                onSelectAspect = { selectedAspect = it },
            )

            BottomControlBar(
                modifier = Modifier.align(Alignment.BottomCenter),
                shutterEnabled = controlsEnabled && !capturing,
                capabilities = capabilities,
                onShutter = triggerShutter,
                onFlipLens = {
                    // A device with one lens returns false and keeps the current one; there is
                    // nothing to report, because the preview simply does not change.
                    scope.launch { session.switchLens() }
                },
                onOpenProControls = onOpenProControls,
            )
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
 * Lens state on the left, aspect-ratio chips on the right.
 *
 * A Box rather than a Row with a weight: the chip row scrolls horizontally and would otherwise claim
 * the whole width, squeezing the flash toggle to nothing. A start padding keeps the two from
 * colliding when the chip row is wide.
 *
 * Each child is drawn only when the bound lens supports it, and the Box collapses to nothing when
 * none of them is supported - an empty top bar costs no space and draws no empty frame.
 */
@Composable
private fun TopControlBar(
    capabilities: ViewfinderCapabilities,
    flashEnabled: Boolean,
    onToggleFlash: () -> Unit,
    selectedAspect: ShotAspect?,
    onSelectAspect: (ShotAspect) -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier
            .fillMaxWidth()
            .statusBarsPadding()
            .padding(horizontal = Space.lg, vertical = Space.sm),
    ) {
        Column(
            modifier = Modifier.align(Alignment.CenterStart),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(Space.sm),
        ) {
            if (capabilities.hasFlash) {
                FlashToggle(
                    flashEnabled = flashEnabled,
                    onToggle = onToggleFlash,
                )
            }
            if (capabilities.canZoom) {
                ZoomReadout(
                    label = capabilities.zoomLabel,
                )
            }
        }
        if (capabilities.showsAspectRatioChips) {
            AspectChipRow(
                options = capabilities.shotAspects,
                selected = selectedAspect,
                onSelect = onSelectAspect,
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .padding(start = MinTouchTarget + Space.sm),
            )
        }
    }
}

/**
 * Flash switch.
 *
 * Uses `toggleable` rather than `clickable` so the node reports itself as a switch with an on/off
 * state, which is what it is; TalkBack then announces "Flash, on" instead of an unlabelled button.
 * Only drawn when the bound lens actually has a flash unit - the caller checks
 * [ViewfinderCapabilities.hasFlash], so this composable never has to guess.
 */
@Composable
private fun FlashToggle(
    flashEnabled: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val description = if (flashEnabled) "Turn flash off" else "Turn flash on"
    Box(
        modifier = modifier
            .size(MinTouchTarget)
            .clip(CircleShape)
            .background(SightlineColors.Surface.copy(alpha = ControlScrimAlpha))
            .toggleable(
                value = flashEnabled,
                role = Role.Switch,
                onValueChange = { onToggle() },
            )
            .semantics { contentDescription = description }
            .padding(ControlGlyphInset),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            drawBoltGlyph(
                color = if (flashEnabled) SightlineColors.Amber else SightlineColors.TextPrimary,
            )
        }
    }
}

/**
 * The lens's maximum zoom, as a readout rather than a control.
 *
 * Why not a button: `CameraSession` exposes no zoom setter, so a tappable zoom control here would be
 * a control that does nothing - the exact defect the scan slot exists to avoid. The capability is
 * still worth surfacing, because "this lens reaches 5x" is true and useful, so it is drawn as
 * unstyled text with no click role and no border. When the session grows a zoom setter this becomes
 * the control; until then it must not look like one.
 *
 * Drawn only when the lens reports a zoom range wider than 1x, and it says nothing at all when the
 * lens reported no range: [ViewfinderCapabilities.zoomLabel] is null in that case, and an empty
 * readout would be noise.
 */
@Composable
private fun ZoomReadout(
    label: String?,
    modifier: Modifier = Modifier,
) {
    if (label == null) return
    val description = String.format(Locale.ROOT, "Lens zooms up to %s", label)
    Text(
        text = label,
        style = MaterialTheme.typography.labelSmall,
        color = SightlineColors.TextSecondary,
        maxLines = 1,
        modifier = modifier.semantics { contentDescription = description },
    )
}

/**
 * One chip per shot shape the lens can actually deliver.
 *
 * The row scrolls horizontally so that a long label at a 2x font scale is reachable by swiping
 * instead of being clipped by the screen edge. An empty list never reaches this composable - the
 * caller checks [ViewfinderCapabilities.showsAspectRatioChips] - so an unknown sensor draws nothing
 * rather than a row with a made-up default in it.
 */
@Composable
private fun AspectChipRow(
    options: List<ShotAspect>,
    selected: ShotAspect?,
    onSelect: (ShotAspect) -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier.horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(Space.xs),
    ) {
        options.forEach { aspect ->
            AspectChip(
                aspect = aspect,
                selected = aspect == selected,
                onSelect = onSelect,
            )
        }
    }
}

/**
 * A single shot-shape chip.
 *
 * Height is a minimum, never a maximum, so the chip grows with the font scale instead of clipping
 * its label. `selectable` is used because the chips are a single-choice group, which gives TalkBack
 * the "selected" state for free.
 */
@Composable
private fun AspectChip(
    aspect: ShotAspect,
    selected: Boolean,
    onSelect: (ShotAspect) -> Unit,
) {
    val shape = RoundedCornerShape(Radius.pill)
    val label = shotAspectLabel(aspect)
    val description = String.format(Locale.ROOT, "Aspect ratio %s", label)
    Box(
        modifier = Modifier
            .heightIn(min = MinTouchTarget)
            .clip(shape)
            .background(
                if (selected) {
                    SightlineColors.SurfaceHigh
                } else {
                    SightlineColors.Surface.copy(alpha = ControlScrimAlpha)
                },
            )
            .border(
                width = 1.dp,
                color = if (selected) SightlineColors.Amber else SightlineColors.Hairline,
                shape = shape,
            )
            .selectable(
                selected = selected,
                role = Role.RadioButton,
                onClick = { onSelect(aspect) },
            )
            .semantics { contentDescription = description }
            .padding(horizontal = Space.md),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = if (selected) SightlineColors.TextPrimary else SightlineColors.TextSecondary,
            maxLines = 1,
        )
    }
}

/**
 * Shutter, pro entry point, lens flip and the reserved scan slot.
 *
 * The bar has no height constraint: it is exactly as tall as its tallest child plus insets, which is
 * what keeps it from clipping at large font scales and on short screens. The right-hand stack simply
 * gets shorter on a lens that offers fewer of those actions.
 */
@Composable
private fun BottomControlBar(
    shutterEnabled: Boolean,
    capabilities: ViewfinderCapabilities,
    onShutter: () -> Unit,
    onFlipLens: () -> Unit,
    onOpenProControls: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(horizontal = Space.xl, vertical = Space.lg),
    ) {
        ShutterButton(
            onClick = onShutter,
            enabled = shutterEnabled,
            modifier = Modifier.align(Alignment.Center),
        )

        Column(
            modifier = Modifier.align(Alignment.CenterEnd),
            verticalArrangement = Arrangement.spacedBy(Space.sm),
        ) {
            if (capabilities.proAvailable) {
                ProButton(
                    onClick = onOpenProControls,
                    enabled = shutterEnabled,
                )
            }
            if (capabilities.canFlipLens) {
                FlipLensButton(
                    onClick = onFlipLens,
                    enabled = shutterEnabled,
                )
            }
            ScanSlotButton()
        }
    }
}

/**
 * Entry point to the manual controls, drawn only for a lens that can honour them.
 *
 * Two separate reasons to be unavailable, and they are not the same thing:
 *  - the lens cannot drive any manual control ([ViewfinderCapabilities.proAvailable] is false), in
 *    which case the caller does not draw this at all - there is nothing behind the door;
 *  - the lens can, but the host has not wired a handler, in which case the button is drawn disabled
 *    and its description says "not available yet", following the scan slot's precedent. A button
 *    that looks live and silently swallows the tap is worse than one that admits it is inert.
 */
@Composable
private fun ProButton(
    onClick: (() -> Unit)?,
    enabled: Boolean,
    modifier: Modifier = Modifier,
) {
    val active = enabled && onClick != null
    val description = if (onClick == null) ProControlsPlaceholderDescription else ProControlsDescription
    Box(
        modifier = modifier
            .size(MinTouchTarget)
            .clip(CircleShape)
            .background(SightlineColors.Surface.copy(alpha = ControlScrimAlpha))
            .clickable(
                enabled = active,
                onClickLabel = ProControlsDescription,
                role = Role.Button,
                onClick = { onClick?.invoke() },
            )
            .semantics {
                contentDescription = description
                if (!active) disabled()
            },
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = "PRO",
            style = MaterialTheme.typography.labelSmall,
            color = if (active) SightlineColors.TextPrimary else SightlineColors.TextDisabled,
            maxLines = 1,
        )
    }
}

/**
 * Lens flip.
 *
 * Drawn as two opposed arrows rather than shipped as an icon, because the app carries no icon
 * dependency and a glyph we draw cannot be missing at runtime.
 */
@Composable
private fun FlipLensButton(
    onClick: () -> Unit,
    enabled: Boolean,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier
            .size(MinTouchTarget)
            .clip(CircleShape)
            .background(SightlineColors.Surface.copy(alpha = ControlScrimAlpha))
            .clickable(
                enabled = enabled,
                onClickLabel = FlipLensDescription,
                role = Role.Button,
                onClick = onClick,
            )
            .semantics { contentDescription = FlipLensDescription }
            .padding(ControlGlyphInset),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            drawSwapGlyph(
                color = if (enabled) SightlineColors.TextPrimary else SightlineColors.TextDisabled,
            )
        }
    }
}

/**
 * Reserved slot for the scan entry point, which arrives in P6.
 *
 * Deliberately inert: no click handler, `disabled()` semantics, and a description that says so. A
 * placeholder that looks tappable and then does nothing would be worse than one that announces it
 * is unavailable, and faking the behaviour here would leave P6 with two implementations to
 * reconcile.
 */
@Composable
private fun ScanSlotButton(modifier: Modifier = Modifier) {
    Box(
        modifier = modifier
            .size(MinTouchTarget)
            .clip(CircleShape)
            .background(SightlineColors.Surface.copy(alpha = ControlScrimAlpha))
            .semantics {
                contentDescription = ScanPlaceholderDescription
                disabled()
            }
            .padding(ControlGlyphInset),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            drawCornerBrackets(
                color = SightlineColors.TextDisabled,
                armLength = size.minDimension * 0.34f,
                strokeWidth = 1.5.dp.toPx(),
            )
        }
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
                .heightIn(min = MinTouchTarget)
                .clip(RoundedCornerShape(Radius.pill))
                .background(SightlineColors.SurfaceHigh)
                .border(1.dp, SightlineColors.Hairline, RoundedCornerShape(Radius.pill))
                .clickable(
                    role = Role.Button,
                    onClickLabel = RetryDescription,
                    onClick = onRetry,
                )
                .semantics { contentDescription = RetryDescription }
                .padding(horizontal = Space.xl, vertical = Space.md),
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

/** A lightning bolt, drawn inside the current canvas bounds. */
private fun DrawScope.drawBoltGlyph(color: Color) {
    val width = size.width
    val height = size.height
    val path = Path().apply {
        moveTo(width * 0.58f, height * 0.02f)
        lineTo(width * 0.18f, height * 0.56f)
        lineTo(width * 0.45f, height * 0.56f)
        lineTo(width * 0.40f, height * 0.98f)
        lineTo(width * 0.82f, height * 0.42f)
        lineTo(width * 0.54f, height * 0.42f)
        close()
    }
    drawPath(path = path, color = color)
}

/** Two opposed arrows: the conventional "switch camera" glyph. */
private fun DrawScope.drawSwapGlyph(color: Color) {
    val stroke = 1.8.dp.toPx()
    val headSize = size.minDimension * 0.20f
    val left = size.width * 0.12f
    val right = size.width * 0.88f
    val upperY = size.height * 0.36f
    val lowerY = size.height * 0.64f

    drawLine(
        color = color,
        start = Offset(left, upperY),
        end = Offset(right, upperY),
        strokeWidth = stroke,
        cap = StrokeCap.Round,
    )
    drawArrowHead(tipX = right, tipY = upperY, headSize = headSize, pointsRight = true, color = color)

    drawLine(
        color = color,
        start = Offset(right, lowerY),
        end = Offset(left, lowerY),
        strokeWidth = stroke,
        cap = StrokeCap.Round,
    )
    drawArrowHead(tipX = left, tipY = lowerY, headSize = headSize, pointsRight = false, color = color)
}

/** Solid triangular arrow head whose tip sits at ([tipX], [tipY]). */
private fun DrawScope.drawArrowHead(
    tipX: Float,
    tipY: Float,
    headSize: Float,
    pointsRight: Boolean,
    color: Color,
) {
    val backX = if (pointsRight) tipX - headSize else tipX + headSize
    val halfHeight = headSize * 0.5f
    val path = Path().apply {
        moveTo(tipX, tipY)
        lineTo(backX, tipY - halfHeight)
        lineTo(backX, tipY + halfHeight)
        close()
    }
    drawPath(path = path, color = color)
}
