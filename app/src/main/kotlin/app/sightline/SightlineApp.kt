package app.sightline

import android.content.ClipData
import android.content.Context
import android.content.Intent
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
import androidx.compose.runtime.produceState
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
import androidx.core.content.FileProvider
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
import app.sightline.edit.PhotoEdit
import app.sightline.feature_develop.EditScreen
import app.sightline.feature_library.LibraryScreen
import app.sightline.library.ShotEntry
import app.sightline.trace.Trace
import java.io.File
import java.util.concurrent.Executors
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val MESSAGE_MS = 4_000L

private val UriSaver: Saver<MutableState<Uri?>, String> = Saver(
    save = { it.value?.toString().orEmpty() },
    restore = { saved -> mutableStateOf(saved.takeIf(String::isNotEmpty)?.let(Uri::parse)) },
)

internal enum class SightlineDestination { Viewfinder, Library, Edit, Probe }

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
    var editId by rememberSaveable { mutableStateOf<String?>(null) }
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
        when (result) {
            is CaptureResult.Success -> {
                lastShotUri = result.uri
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

                SightlineDestination.Edit -> {
                    val id = editId
                    val entry by produceState<ShotEntry?>(null, id) {
                        value = withContext(libraryWorker) { id?.let(library::find) }
                        if (value == null) destination = SightlineDestination.Library
                    }
                    entry?.let { shot ->
                        EditScreen(
                            photo = File(shot.framedPath),
                            start = PhotoEdit.fromText(shot.recipeJson),
                            onSave = { edit -> withContext(libraryWorker) { library.saveEdit(shot.id, edit, PhoneGallery(context)) } },
                            onClose = { destination = SightlineDestination.Library },
                        )
                    }
                }

                SightlineDestination.Library -> LibraryScreen(
                    store = library.store,
                    worker = libraryWorker,
                    onClose = { destination = SightlineDestination.Viewfinder },
                    onEdit = { id ->
                        editId = id
                        destination = SightlineDestination.Edit
                    },
                    onShare = { photo -> sharePhoto(context, photo) },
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

/** Opens the phone's share sheet with one photo; the chosen app can read that photo and no other. */
private fun sharePhoto(context: Context, photo: File) {
    val uri = FileProvider.getUriForFile(context, context.packageName + ".fileprovider", photo)
    val send = Intent(Intent.ACTION_SEND).apply {
        type = "image/jpeg"
        putExtra(Intent.EXTRA_STREAM, uri)
        clipData = ClipData.newRawUri(photo.name, uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    context.startActivity(Intent.createChooser(send, "Send this photo").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
}
