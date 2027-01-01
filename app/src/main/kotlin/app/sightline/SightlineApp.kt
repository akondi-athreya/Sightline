package app.sightline

import android.net.Uri
import android.os.Build
import android.util.Log
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.sightline.camera.photo.PhotoCut
import app.sightline.camera.probe.ProbeScreen
import app.sightline.camera.session.CameraSession
import app.sightline.camera.session.CaptureController
import app.sightline.camera.session.CaptureResult
import app.sightline.core_ui.hand.Hand
import app.sightline.core_ui.hand.HandText
import app.sightline.feature_camera.LoopDriver
import app.sightline.feature_camera.MoreItem
import app.sightline.feature_camera.ViewfinderScreen
import app.sightline.feature_develop.DevelopScreen
import app.sightline.feature_library.LibraryScreen
import app.sightline.trace.Trace
import java.util.concurrent.Executors
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private const val MESSAGE_MS = 4_000L

private val UriSaver: Saver<MutableState<Uri?>, String> = Saver(
    save = { it.value?.toString().orEmpty() },
    restore = { saved -> mutableStateOf(saved.takeIf(String::isNotEmpty)?.let(Uri::parse)) },
)

internal enum class SightlineDestination { Develop, Viewfinder, Library, Probe }

/**
 * The whole app: the camera, the photos and the editor.
 *
 * @param testItems extra lines for the camera's More panel; empty in a release build.
 */
@Composable
fun SightlineApp(
    modifier: Modifier = Modifier,
    testItems: (LoopDriver) -> List<MoreItem> = { emptyList() },
) {
    var destination by rememberSaveable { mutableStateOf(SightlineDestination.Viewfinder) }
    var developUri by rememberSaveable(saver = UriSaver) { mutableStateOf<Uri?>(null) }
    var lastShotUri by rememberSaveable(saver = UriSaver) { mutableStateOf<Uri?>(null) }
    var message by remember { mutableStateOf<String?>(null) }

    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()

    val libraryWorker = remember {
        Executors.newSingleThreadExecutor { work -> Thread(work, "sightline-library") }
            .asCoroutineDispatcher()
    }
    DisposableEffect(libraryWorker) { onDispose { libraryWorker.close() } }
    val library = remember(context, libraryWorker) {
        libraryWiringOver(
            filesDir = context.filesDir,
            scheduler = LibraryWorkScheduler { work -> scope.launch(libraryWorker) { work() } },
            log = { line -> Log.i(LibraryWiringLogTag, line) },
            deviceModel = Build.MODEL,
        )
    }
    LaunchedEffect(library) { library.startOnce() }
    // The newest photo may come from an earlier visit, or may just have been deleted in the library.
    LaunchedEffect(library, destination) {
        if (destination == SightlineDestination.Viewfinder) library.newestPhoto { lastShotUri = it }
    }

    var session by remember { mutableStateOf<CameraSession?>(null) }
    val captureController = remember(context) {
        CaptureController(context = context, imageCaptureProvider = { session?.imageCapture })
    }

    LaunchedEffect(message) {
        if (message != null) {
            delay(MESSAGE_MS)
            message = null
        }
    }

    val onCapture: suspend (PhotoCut?) -> Boolean = { cut ->
        val result = captureController.capture(cut)
        val after = shellAfterCapture(destination, lastShotUri, developUri, result)
        destination = after.destination
        lastShotUri = after.lastShotUri
        developUri = after.developUri
        when (result) {
            is CaptureResult.Success -> {
                Trace.info(
                    Trace.AREA_UI,
                    "photo.saved",
                    "size=" + result.width + "x" + result.height + " framed=" + (cut != null && !result.cutFailed) +
                        " gallery=" + result.isInGallery,
                )
                message = when {
                    result.cutFailed -> "Kept the whole photo, not just the frame"
                    !result.isInGallery -> "Saved here, but not in your gallery"
                    else -> null
                }
                library.record(result)
                true
            }
            is CaptureResult.Failure -> {
                Trace.warn(
                    Trace.AREA_UI,
                    "photo.failed",
                    result.reason + " " + (result.cause?.let { it.javaClass.name + ": " + it.message } ?: ""),
                )
                message = "That photo didn't save"
                false
            }
        }
    }

    BackHandler(enabled = destination != SightlineDestination.Viewfinder) {
        destination = SightlineDestination.Viewfinder
    }

    val screens = rememberSaveableStateHolder()
    Box(modifier.fillMaxSize().background(Hand.Night)) {
        screens.SaveableStateProvider(destination.name) {
            when (destination) {
                SightlineDestination.Viewfinder -> ViewfinderScreen(
                    onCapture = onCapture,
                    onOpenLibrary = { destination = SightlineDestination.Library },
                    lastPhoto = lastShotUri,
                    onSessionReady = { session = it },
                    extras = { driver ->
                        if (!BuildConfig.DEBUG) emptyList()
                        else testItems(driver) + MoreItem("Camera facts") { destination = SightlineDestination.Probe }
                    },
                )

                SightlineDestination.Develop -> {
                    val uri = developUri
                    if (uri == null) {
                        LaunchedEffect(Unit) { destination = SightlineDestination.Viewfinder }
                    } else {
                        DevelopScreen(
                            modifier = Modifier.fillMaxSize(),
                            photoUri = uri,
                            onDone = { destination = SightlineDestination.Viewfinder },
                        )
                    }
                }

                SightlineDestination.Library -> LibraryScreen(
                    modifier = Modifier.fillMaxSize(),
                    store = library.store,
                    onOpenShot = { uri ->
                        developUri = uri
                        destination = SightlineDestination.Develop
                    },
                )

                SightlineDestination.Probe -> if (BuildConfig.DEBUG) ProbeScreen()
            }
        }

        message?.let { text ->
            HandText(
                text = text,
                size = 26.dp,
                color = Hand.Yellow,
                maxLines = 2,
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .statusBarsPadding()
                    .padding(start = 24.dp, top = 12.dp, end = 96.dp)
                    .semantics { liveRegion = LiveRegionMode.Polite },
            )
        }
    }
}
