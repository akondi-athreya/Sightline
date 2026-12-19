package app.sightline

import androidx.activity.compose.BackHandler
import androidx.camera.core.ImageCapture
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.sightline.camera.aspect.ShotAspect
import app.sightline.camera.probe.ProbeScreen
import app.sightline.camera.session.CameraSession
import app.sightline.camera.session.CaptureController
import app.sightline.camera.session.CaptureResult
import app.sightline.core_ui.theme.MinTouchTarget
import app.sightline.core_ui.theme.SightlineColors
import app.sightline.core_ui.theme.Space
import app.sightline.feature_camera.ViewfinderScreen
import app.sightline.feature_develop.DevelopScreen
import java.util.Locale
import kotlinx.coroutines.launch

private const val ProbeAffordanceDescription = "Open capability probe"

/** Opacity of the probe chip so the live image stays readable underneath it. */
private const val ProbeChipScrimAlpha = 0.18f

/**
 * How far above the bottom edge the capture confirmation sits.
 *
 * The viewfinder's bottom control bar is at most about 160 dp tall including the system insets,
 * and the shutter is centred inside it. A snackbar pinned to the very bottom would cover the
 * shutter and the flip button at the exact moment the user wants to take a second shot, so the
 * host lifts it clear of that bar instead of stacking two interactive surfaces on top of each
 * other.
 */
private val SnackbarLift = 200.dp

/** Padding inside the probe chip, on top of the minimum touch target it is given. */
private val ProbeChipHorizontalPadding = Space.md
private val ProbeChipVerticalPadding = Space.sm

/**
 * Which screen the shell is showing.
 *
 * Why an enum rather than a navigation library: there are two screens and no arguments between
 * them. A `when` over an enum is exhaustive, so a third screen cannot be added without this file
 * being updated, and it costs no dependency, no back-stack machinery and no saved-state graph.
 */
private enum class SightlineDestination {
    Develop,
    /** The live camera. The default, because the app is a camera. */
    Viewfinder,

    /** The P0 capability probe, kept reachable because it is how the device matrix is collected. */
    Probe,
}

/**
 * The app shell: the viewfinder, with the capability probe still reachable behind it.
 *
 * Why the probe is not deleted now that the viewfinder opens first: the probe screen is the
 * instrument that fills the device matrix. It is the only place that reports what a given phone's
 * sensors, aspect ratios and manual controls actually are, and that data is collected on hardware
 * the team does not own. Removing it to make the app "look finished" would delete the measurement
 * apparatus. It is therefore kept, one tap away, behind a chip on the right edge of the viewfinder
 * rather than on the camera's main path.
 *
 * Why a chip rather than a long-press on a title: the viewfinder is full-bleed and deliberately
 * has no app bar - a title over the live image would be chrome over the photograph. The chip is
 * the "small overflow action" that a long-press would otherwise have been, and unlike a hidden
 * gesture it is discoverable by whoever is holding an unfamiliar review device.
 *
 * @param modifier applied to the root box.
 * @param imageCaptureProvider supplies the `ImageCapture` use case that is bound at the instant the
 *   shutter runs, which is what [CaptureController] requires. See [boundImageCapture] for why the
 *   default returns null today; this is the one seam in the capture path that the shell cannot
 *   close by itself, and it is a parameter so that closing it later is a one-line change here or
 *   in the activity rather than a rewrite.
 */
@Composable
fun SightlineApp(
    modifier: Modifier = Modifier,
    imageCaptureProvider: () -> ImageCapture? = ::boundImageCapture,
) {
    var destination by rememberSaveable { mutableStateOf(SightlineDestination.Viewfinder) }

    // The photo the editor is working on. The gallery copy is preferred because it is the file the
    // user can actually find; the private master is the fallback when publishing failed.
    var developUri by remember { mutableStateOf<Uri?>(null) }

    // The shot shape the next capture should be cropped to. Recorded here rather than inside the
    // screen because the crop is applied by CropGeometry at capture time, which is the caller's
    // side of the boundary; the screen only reports what the user picked (including the lens
    // default when the preview comes up). Plain `remember` is enough: the screen re-reports its
    // default whenever the bound lens changes, so a configuration change that loses this value
    // re-seeds itself on the next capability emission instead of staying silently stale.
    var selectedAspect by remember { mutableStateOf<ShotAspect?>(null) }

    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }

    // One controller per activity composition. `rememberUpdatedState` keeps the controller stable
    // while still calling the latest provider: rebuilding the controller on every recomposition
    // would mint a new per-instance file tag each time for no benefit, and reading a stale
    // provider would capture through a use case from a lens that has since been replaced.
    // The session the viewfinder creates and owns. Held here only to reach its bound
    // ImageCapture; the screen remains responsible for starting and stopping it.
    var readySession by remember { mutableStateOf<CameraSession?>(null) }
    val sessionProvider: () -> ImageCapture? = {
        readySession?.imageCapture ?: imageCaptureProvider()
    }
    val currentProvider by rememberUpdatedState(sessionProvider)
    val captureController = remember(context) {
        CaptureController(
            context = context,
            imageCaptureProvider = { currentProvider() },
        )
    }

    // Confirmation is launched rather than awaited. `SnackbarHostState.showSnackbar` suspends until
    // the snackbar is dismissed, and the viewfinder keeps its shutter disabled until `onCapture`
    // returns - so awaiting it here would lock the shutter for the whole snackbar duration and
    // make a rapid second shot impossible. Dismissing the previous snackbar first keeps a burst of
    // presses from queueing a backlog of messages the user would have to sit through.
    val showMessage: (String) -> Unit = { message ->
        scope.launch {
            snackbarHostState.currentSnackbarData?.dismiss()
            snackbarHostState.showSnackbar(message)
        }
    }

    // The single capture path. `ViewfinderScreen` already drops a second tap while a capture is in
    // flight (`capturing` is set synchronously before the coroutine is launched), so this lambda
    // must not add a guard of its own: a second guard would be a second source of truth about
    // whether a shot is running, and the two can disagree after cancellation. One path, one flag.
    val onCapture: suspend () -> Unit = {
        when (val result = captureController.capture()) {
            is CaptureResult.Success -> {
                showMessage(savedMessage(result))
                // Edit the private master, not the gallery share copy: CaptureResult's contract says
                // sharing uses galleryUri and editing uses uri, and the publisher may still be
                // finalising the gallery row when the editor opens.
                developUri = result.uri
                destination = SightlineDestination.Develop
            }
            is CaptureResult.Failure -> showMessage(result.reason)
        }
    }

    // Leaving the probe returns to the camera, which is what a back press means on a screen that
    // was opened from the viewfinder. On the viewfinder itself back is left alone so it exits the
    // activity normally.
    BackHandler(enabled = destination != SightlineDestination.Viewfinder) {
        destination = SightlineDestination.Viewfinder
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(SightlineColors.Ink),
    ) {
        when (destination) {
            SightlineDestination.Viewfinder -> ViewfinderScreen(
                modifier = Modifier.fillMaxSize(),
                onCapture = onCapture,
                onAspectSelected = { aspect -> selectedAspect = aspect },
                onCaptureError = { throwable -> showMessage(describe(throwable)) },
                onSessionReady = { session -> readySession = session },
            )

            SightlineDestination.Develop -> {
                val uri = developUri
                if (uri == null) {
                    // Reachable only if the editor is entered without a photo; go back rather than
                    // showing an empty canvas that looks like a bug.
                    destination = SightlineDestination.Viewfinder
                } else {
                    DevelopScreen(
                        modifier = Modifier.fillMaxSize(),
                        photoUri = uri,
                        onDone = { destination = SightlineDestination.Viewfinder },
                    )
                }
            }

            SightlineDestination.Probe -> ProbeScreen()
        }

        if (destination == SightlineDestination.Viewfinder) {
            ProbeAffordance(
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .padding(end = Space.sm),
                onClick = { destination = SightlineDestination.Probe },
            )
        }

        SnackbarHost(
            hostState = snackbarHostState,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(horizontal = Space.lg)
                .padding(bottom = SnackbarLift),
        )
    }
}

/**
 * The bound capture use case, which the shell does not currently have.
 *
 * Why this returns null: `ViewfinderScreen` builds and owns its `CameraSession` inside its own
 * composition (`remember(previewView, lifecycleOwner)` over a `PreviewView` it also creates), and
 * the session and the bound use case come from the viewfinder's `onSessionReady` callback, so a
 * shutter press saves a real JPEG. The screen still owns creating and stopping the session; this
 * host only reads the use case at the instant of capture, because a lens switch replaces it.
 */
private fun boundImageCapture(): ImageCapture? = null

/**
 * The confirmation shown after a successful capture, naming the file that was written.
 *
 * Why the name and not the URI: the file is app-private (`file://` in `filesDir/originals`), so
 * the path is long, contains the app's sandbox root, and tells the user nothing they can act on.
 * The file name is the identity the library will use, and it is what a tester will look for.
 *
 * The pixel dimensions are formatted with [Locale.ROOT] because they are digits inside an English
 * sentence: the default locale would render them in Devanagari or Eastern Arabic numerals on a
 * device set to those locales, next to ASCII text. A zero dimension is CameraX's way of saying it
 * could not measure the file, so it is left out rather than shown as "0 x 0".
 */
private fun savedMessage(success: CaptureResult.Success): String {
    // Prefer the published gallery copy: the private master is invisible to the user, so naming
    // it in a confirmation is technically true and practically a lie. If publishing failed we
    // say so, because "saved" with no photo in the gallery is the bug the user already reported.
    val name = success.galleryUri?.lastPathSegment?.substringAfterLast('/')
        ?: success.uri.lastPathSegment?.substringAfterLast('/')
        ?: "the capture"
    if (success.galleryUri == null) {
        return String.format(Locale.ROOT, "Saved to app only - %s (gallery publish failed)", name)
    }
    val hasDimensions = success.width > 0 && success.height > 0
    return if (hasDimensions) {
        String.format(
            Locale.ROOT,
            "Saved %s (%d x %d)",
            name,
            success.width,
            success.height,
        )
    } else {
        String.format(Locale.ROOT, "Saved %s", name)
    }
}

/**
 * A short, human-readable reason for a throwable the viewfinder handed back.
 *
 * `CameraSession` and `CaptureController` already log their causes, so this exists only to put
 * something specific on screen instead of a class name where a message is available.
 */
private fun describe(throwable: Throwable): String =
    throwable.message ?: throwable.javaClass.simpleName

/**
 * The small chip that opens the capability probe.
 *
 * Sized to [MinTouchTarget] because a control on a live viewfinder that is smaller than the
 * minimum touch target is a control people miss while holding a phone one-handed. The scrim keeps
 * the chip findable over both a bright sky and a dark room without hiding the image behind it.
 */
@Composable
private fun ProbeAffordance(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier
            .heightIn(min = MinTouchTarget)
            .clip(RoundedCornerShape(percent = 50))
            .background(Color.White.copy(alpha = ProbeChipScrimAlpha))
            .clickable(onClick = onClick, role = Role.Button)
            .padding(
                horizontal = ProbeChipHorizontalPadding,
                vertical = ProbeChipVerticalPadding,
            )
            .semantics { contentDescription = ProbeAffordanceDescription },
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = "Probe",
            style = MaterialTheme.typography.labelSmall,
            color = Color.White.copy(alpha = 0.85f),
        )
    }
}
