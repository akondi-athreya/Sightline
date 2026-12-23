package app.sightline

import androidx.activity.compose.BackHandler
import androidx.camera.core.ImageCapture
import android.net.Uri
import android.os.Build
import android.util.Log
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
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import app.sightline.trace.Trace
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
import app.sightline.feature_camera.CaptureAppliesShotAspect
import app.sightline.feature_camera.ViewfinderScreen
import app.sightline.feature_camera.captureFailureMessage
import app.sightline.feature_camera.shotAspectLabel
import app.sightline.feature_develop.DevelopScreen
import app.sightline.feature_library.LibraryScreen
import java.util.Locale
import java.util.concurrent.Executors
import kotlinx.coroutines.asCoroutineDispatcher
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
 * The saved form of "no photo is open in the editor".
 *
 * Why a sentinel instead of saving null: a `Saver`'s saved value cannot itself be null, so "no
 * photo" needs a value that cannot be mistaken for one. No parsed `Uri` renders as an empty string,
 * so an empty string is unambiguous.
 */
private const val NoDevelopUri = ""

/**
 * Saves the editor's photo across configuration change, process death and screen switches.
 *
 * Why a `Uri`-to-`String` saver: the state's type is nullable (`Uri?`) and the saved value has to be
 * a non-null `Bundle` primitive, so the pair (a sentinel for "none", a string for a real URI) is
 * simpler than teaching `Bundle` about a nullable Parcelable. The string form also keeps the saved
 * state to a few bytes and is independent of which `Uri` implementation the publisher returned.
 */
private val DevelopUriStateSaver: Saver<MutableState<Uri?>, String> = Saver(
    save = { state -> state.value?.toString() ?: NoDevelopUri },
    restore = { saved ->
        mutableStateOf(saved.takeIf { it != NoDevelopUri }?.let(Uri::parse))
    },
)

/**
 * Which screen the shell is showing.
 *
 * Why an enum rather than a navigation library: there are a handful of screens and no arguments
 * between them. A `when` over an enum is exhaustive, so a new screen cannot be added without this
 * file being updated, and it costs no dependency, no back-stack machinery and no saved-state graph.
 *
 * Why `internal` and not `private`: [shellAfterCapture] in `ShellNavigation.kt` takes one of these
 * and is covered by a Robolectric test, so the type has to be visible to the module's own tests.
 * `internal` is still invisible outside `:app`.
 */
internal enum class SightlineDestination {
    Develop,
    /** The live camera. The default, because the app is a camera. */
    Viewfinder,

    /**
     * The shot library: every capture the app has indexed, as a contact sheet.
     *
     * Reached from the viewfinder's library thumbnail and left with a back press. It is a
     * destination rather than a sheet over the viewfinder because opening a shot from it replaces
     * the library with the editor, and a back press from the editor then has to land somewhere the
     * user recognises - the camera, not a grid they never left.
     */
    Library,

    /**
     * The P0 capability probe.
     *
     * Debug builds only: the chip that opens it and the route itself are both guarded by
     * [BuildConfig.DEBUG], because a screen of hardware fingerprints is an instrument for filling
     * the device matrix, not a feature of the product a user installs.
     */
    Probe,
}

/**
 * The app shell: the viewfinder, with the shot library behind it and the capability probe behind it
 * in debug builds.
 *
 * ## The library
 *
 * The shell is where the app's one `ShotStore` is constructed (see `LibraryWiring`), where the
 * startup orphan sweep is kicked off, where every finished capture is recorded, and where the grid
 * is reachable from the viewfinder's library thumb. Before this, `:feature-library` had a complete
 * screen and nothing in the app constructed a store or opened it, so the shots the app wrote were
 * invisible to it and no master was ever deleted.
 *
 * Why the probe still exists at all: the probe screen is the instrument that fills the device
 * matrix. It is the only place that reports what a given phone's sensors, aspect ratios and manual
 * controls actually are, and that data is collected on hardware the team does not own. Removing it
 * to make the app "look finished" would delete the measurement apparatus.
 *
 * Why it is no longer in the release navigation: it was reachable identically in release, so every
 * user saw a floating "Probe" chip one tap from a screen of hardware fingerprints. The argument for
 * keeping it was always about the team's device matrix, and the team runs debug builds - and
 * [reportProbeForAutomation] in MainActivity needs no chip at all.
 *
 * ## What a capture does, and what it no longer does
 *
 * A successful capture STAYS on the viewfinder. It used to navigate to the editor unconditionally,
 * which unmounted the viewfinder, released the camera, and reset the grid, the flash and the aspect
 * on the way back - so a user could not take two photos in a row, and the "Saved" confirmation
 * appeared on the editor screen rather than on the camera the user was still looking at. Every
 * camera app keeps the user on the viewfinder and puts the new photo in the corner; the thumbnail
 * is now the way into the editor, and the editor is still one tap away.
 *
 * The aspect the user picked is passed WITH the capture ([ViewfinderScreen.onCapture]) instead of
 * being reported and forgotten. See [savedMessage] for what the confirmation says about it: until
 * `CaptureController.capture()` can take a shot shape, the shell says plainly that the saved file
 * keeps the full frame rather than implying a crop that did not happen.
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
    //
    // Why saveable, when `destination` above is: they are one piece of state in two variables. With
    // a plain `remember` here, any configuration change while the editor is open (font scale, dark
    // mode, locale, "don't keep activities") restored `Develop` with a null URI, and the user was
    // bounced back to the camera with the photo they were editing gone.
    var developUri by rememberSaveable(saver = DevelopUriStateSaver) { mutableStateOf<Uri?>(null) }

    // The shot shape the user picked, mirrored here so the shell can say what the saved file is.
    //
    // This value used to be reported up and never read by anyone: the screen told the host "4:5"
    // and the host cropped nothing, so the photo was always the lens default while the chip showed
    // the user's choice. It is now passed WITH each capture ([ViewfinderScreen.onCapture]), and
    // [savedMessage] uses it to describe the file honestly - including saying that the shape is not
    // applied yet while `CaptureController.capture()` cannot take one.
    //
    // Plain `remember` is enough: the screen re-reports its default whenever the bound lens changes,
    // so a configuration change that loses this value re-seeds itself on the next capability
    // emission instead of staying silently stale.
    var selectedAspect by remember { mutableStateOf<ShotAspect?>(null) }

    // The last photo this session captured. It fills the viewfinder's library thumb, and the thumb
    // is the way into the library, because a capture no longer navigates away.
    //
    // Why saveable, with the same saver as `developUri`: a configuration change right after a shot
    // must not empty the thumb the user is about to tap. Null before the first capture, which is
    // what makes the thumb absent rather than dimmed.
    var lastShotUri by rememberSaveable(saver = DevelopUriStateSaver) { mutableStateOf<Uri?>(null) }

    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }

    // The app's one shot library, constructed here at the shell and nowhere else.
    //
    // WHY APP-SCOPED: `ShotStore` holds the decoded index in memory and documents itself as
    // single-threaded, so a second instance over the same files would keep its own copy of the
    // index and its first save would drop the other one's rows - a master on disk with no row,
    // which is precisely the orphan the startup sweep exists to clean up. One store, one worker,
    // every caller (the grid, the recorder, the sweep) going through it.
    //
    // WHY A PRIVATE SINGLE-THREAD EXECUTOR RATHER THAN `Dispatchers.IO`: the store's contract is
    // "call me from one thread". `Dispatchers.IO` is a pool, so two library writes could land on
    // two threads at once. One named thread makes the contract hold by construction, and it costs
    // nothing because library work is a handful of small file writes per shot.
    val applicationContext = context.applicationContext
    val libraryWorker = remember {
        Executors.newSingleThreadExecutor { work -> Thread(work, "sightline-library") }
            .asCoroutineDispatcher()
    }
    DisposableEffect(libraryWorker) {
        onDispose { libraryWorker.close() }
    }
    val libraryLog: (String) -> Unit = remember {
        { line -> Log.i(LibraryWiringLogTag, line) }
    }
    val library = remember(applicationContext, libraryWorker) {
        libraryWiringOver(
            filesDir = applicationContext.filesDir,
            scheduler = LibraryWorkScheduler { work -> scope.launch(libraryWorker) { work() } },
            log = libraryLog,
            deviceModel = Build.MODEL,
        )
    }

    // The startup pass: load the index, then reclaim masters nothing references. Once per process,
    // off the main thread, logged. Without it every capture ever taken stays on disk forever - see
    // `LibraryWiring`'s KDoc for why nothing else can reclaim them.
    LaunchedEffect(library) { library.startOnce() }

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
    val onCapture: suspend (aspect: ShotAspect?) -> Unit = { aspect ->
        // The shell's side of the shutter: what the capture path returned, which is the fact the
        // camera module cannot report (it does not know what the UI does with the result).
        Trace.info(
            Trace.AREA_UI,
            "capture.host.requested",
            "aspect=" + (aspect?.let(::shotAspectLabel) ?: "none"),
        )
        when (val result = captureController.capture(aspect)) {
            is CaptureResult.Success -> {
                // The decision lives in `shellAfterCapture` so a JVM test can prove it without a
                // camera. It returns the destination it was given: a capture fills the thumb and
                // the editor target and never moves the user, because leaving the viewfinder here
                // released the camera and reset the controls, so a second shot meant setting
                // everything up again. The editor is two taps away: the thumb opens the library and
                // a cell opens the editor.
                val after = shellAfterCapture(
                    destination = destination,
                    lastShotUri = lastShotUri,
                    developUri = developUri,
                    result = result,
                )
                destination = after.destination
                lastShotUri = after.lastShotUri
                developUri = after.developUri
                // The file NAME only, never the path: a trace must not carry a user's file path.
                Trace.info(
                    Trace.AREA_UI,
                    "capture.host.saved",
                    "file=" + (result.galleryUri ?: result.uri).lastPathSegment +
                        " size=" + result.width + "x" + result.height +
                        " gallery=" + result.isInGallery,
                )
                showMessage(savedMessage(result, aspect))

                // Every capture is recorded, so the grid has something to show and the sweep can
                // tell a referenced master from an orphan. Queued, not awaited: the shutter must
                // return before a JPEG decode, a thumbnail encode and an index write, or a second
                // shot would stutter. A record that fails costs the shot nothing - the master and
                // the gallery copy are already on disk - so the failure is logged, not surfaced.
                library.record(result)
            }
            // The failure's `reason` is written for the log and names internal types, so it is not
            // shown; CaptureController has already logged it with its cause.
            is CaptureResult.Failure -> {
                Trace.warn(
                    Trace.AREA_UI,
                    "capture.host.failed",
                    result.cause?.javaClass?.name?.plus(": ")?.plus(result.cause?.message)
                        ?: "the capture produced no image and no cause",
                )
                showMessage(captureFailureMessage(result.cause))
            }
        }
    }

    // The thumb's action: open the library.
    //
    // It used to open the last shot in the editor, which left every other shot in the app
    // unreachable - the grid existed and nothing opened it. The grid is now the way in, and a cell
    // opens the editor, so the last shot is still two taps from the shutter and every earlier shot
    // is reachable at all. Dismissing any confirmation first keeps a "Saved ..." snackbar from
    // following the user onto the next screen.
    val onOpenLibrary: () -> Unit = {
        Trace.info(Trace.AREA_UI, "nav.library", "from=thumbnail")
        snackbarHostState.currentSnackbarData?.dismiss()
        destination = SightlineDestination.Library
    }

    // Leaving the library, the editor or the probe returns to the camera, which is what a back
    // press means on a screen that was opened from the viewfinder. On the viewfinder itself back
    // is left alone so it exits the activity normally. This is the library's back route: it has no
    // back button of its own, because a full-screen grid with a title is a place, and a place is
    // left the way every other place on Android is left.
    BackHandler(enabled = destination != SightlineDestination.Viewfinder) {
        Trace.info(Trace.AREA_UI, "nav.back", "from=" + destination.name)
        destination = SightlineDestination.Viewfinder
    }

    // One saved-state slot per destination, which is what keeps a screen's `rememberSaveable`
    // values alive while it is not being shown. `rememberSaveable` alone is not enough: the value
    // is released when the composable leaves composition, so Viewfinder -> Probe -> back would
    // rebuild the camera permission holder with no memory of the first ask and pop the system
    // dialog unprompted. This is the same mechanism a navigation library uses, at the cost of one
    // `remember`.
    val destinationStates = rememberSaveableStateHolder()

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(SightlineColors.Ink),
    ) {
        destinationStates.SaveableStateProvider(destination.name) {
            when (destination) {
                SightlineDestination.Viewfinder -> ViewfinderScreen(
                    modifier = Modifier.fillMaxSize(),
                    onCapture = onCapture,
                    onAspectSelected = { aspect -> selectedAspect = aspect },
                    // Never the throwable's own message: it names internal types and says nothing
                    // about whether the photo exists. See captureFailureMessage.
                    onCaptureError = { throwable -> showMessage(captureFailureMessage(throwable)) },
                    onSessionReady = { session -> readySession = session },
                    recentShotUri = lastShotUri,
                    onOpenLibrary = onOpenLibrary,
                )

                SightlineDestination.Develop -> {
                    val uri = developUri
                    if (uri == null) {
                        // Unreachable now that the URI is saved alongside the destination; kept as
                        // a guard against a restored state that disagrees. Writing `destination`
                        // here would be a state write during composition, so the correction is
                        // posted as an effect instead: composition only reads.
                        LaunchedEffect(Unit) {
                            destination = SightlineDestination.Viewfinder
                        }
                    } else {
                        DevelopScreen(
                            modifier = Modifier.fillMaxSize(),
                            photoUri = uri,
                            onDone = {
                                Trace.info(Trace.AREA_UI, "nav.viewfinder", "from=develop")
                                destination = SightlineDestination.Viewfinder
                            },
                        )
                    }
                }

                SightlineDestination.Library -> LibraryScreen(
                    modifier = Modifier.fillMaxSize(),
                    store = library.store,
                    // A cell hands over the shot's private master as a `file://` URI, which is what
                    // the editor's `loadStrategyFor` maps to FILE and what the recipe model replays
                    // from. The gallery copy is never opened: another app may have transcoded it.
                    onOpenShot = { uri ->
                        Trace.info(Trace.AREA_UI, "nav.develop", "from=library")
                        snackbarHostState.currentSnackbarData?.dismiss()
                        developUri = uri
                        destination = SightlineDestination.Develop
                    },
                )

                SightlineDestination.Probe -> {
                    if (BuildConfig.DEBUG) {
                        ProbeScreen()
                    } else {
                        // A saved state written by a debug build can still name Probe. Rendering
                        // nothing and returning to the camera is better than shipping the screen.
                        LaunchedEffect(Unit) {
                            destination = SightlineDestination.Viewfinder
                        }
                    }
                }
            }
        }

        if (BuildConfig.DEBUG && destination == SightlineDestination.Viewfinder) {
            ProbeAffordance(
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .padding(end = Space.sm),
                onClick = {
                    Trace.info(Trace.AREA_UI, "nav.probe")
                    destination = SightlineDestination.Probe
                },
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
 * ## The shot shape
 *
 * [aspect] is the shape the chip showed when the shutter ran. While
 * [CaptureAppliesShotAspect] is false the capture path cannot crop to it, and the confirmation says
 * so - "full frame, 4:5 not applied yet" - instead of printing "4:5" beside a photo that is the
 * whole sensor frame. A confirmation that describes a crop nobody performed is exactly the class of
 * lie this pass exists to remove; the chip makes the same admission, so the two cannot disagree.
 *
 * The pixel dimensions are formatted with [Locale.ROOT] because they are digits inside an English
 * sentence: the default locale would render them in Devanagari or Eastern Arabic numerals on a
 * device set to those locales, next to ASCII text. A zero dimension is CameraX's way of saying it
 * could not measure the file, so it is left out rather than shown as "0 x 0".
 */
private fun savedMessage(success: CaptureResult.Success, aspect: ShotAspect?): String {
    // Prefer the published gallery copy: the private master is invisible to the user, so naming
    // it in a confirmation is technically true and practically a lie. If publishing failed we
    // say so, because "saved" with no photo in the gallery is the bug the user already reported.
    val name = success.galleryUri?.lastPathSegment?.substringAfterLast('/')
        ?: success.uri.lastPathSegment?.substringAfterLast('/')
        ?: "the capture"
    if (success.galleryUri == null) {
        return String.format(Locale.ROOT, "Saved to app only - %s (gallery publish failed)", name)
    }

    val dimensions = if (success.width > 0 && success.height > 0) {
        String.format(Locale.ROOT, "%d x %d", success.width, success.height)
    } else {
        null
    }
    val shape = aspect?.let(::shotAspectLabel)
    // A failed crop keeps the full frame, so say which happened rather than printing "4:5"
    // beside a photo that is not 4:5.
    val shapeNote = when {
        shape == null -> null
        success.hasChosenAspect -> shape
        else -> String.format(Locale.ROOT, "full frame, %s not applied", shape)
    }
    val detail = listOfNotNull(shapeNote, dimensions).joinToString(", ")
    return if (detail.isEmpty()) {
        String.format(Locale.ROOT, "Saved %s", name)
    } else {
        String.format(Locale.ROOT, "Saved %s (%s)", name, detail)
    }
}

/**
 * The small chip that opens the capability probe.
 *
 * Only rendered in debug builds (see the call site). Sized to [MinTouchTarget] because a control on
 * a live viewfinder that is smaller than the minimum touch target is a control people miss while
 * holding a phone one-handed. The scrim keeps the chip findable over both a bright sky and a dark
 * room without hiding the image behind it.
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
