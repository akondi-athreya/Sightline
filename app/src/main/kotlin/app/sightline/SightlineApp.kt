package app.sightline

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Log
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.collectAsState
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
import app.sightline.feature_camera.CloserWish
import app.sightline.feature_camera.FramesScreen
import app.sightline.feature_camera.FramesState
import app.sightline.feature_camera.LoopDriver
import app.sightline.feature_camera.MoreItem
import app.sightline.feature_camera.ViewfinderScreen
import app.sightline.edit.PhotoEdit
import app.sightline.feature_develop.EditScreen
import app.sightline.feature_library.LibraryScreen
import app.sightline.library.ShotEntry
import app.sightline.trace.Trace
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

private const val MESSAGE_MS = 4_000L

/** How long "Find more" stays after a photo. */
private const val FIND_MORE_MS = 9_000L
private const val GOT_IT_MS = 1_200L

/** A slow phone needs a second or two for a picture; a stuck camera must not lock the button. */
private const val PICTURE_WAIT_MS = 4_000L

/** How long another camera app may have to wait for our lens. */
private const val CAMERA_FREE_MS = 3_000L

private val UriSaver: Saver<MutableState<Uri?>, String> = Saver(
    save = { it.value?.toString().orEmpty() },
    restore = { saved -> mutableStateOf(saved.takeIf(String::isNotEmpty)?.let(Uri::parse)) },
)

internal enum class SightlineDestination { Viewfinder, Library, Edit, Frames, Probe }

/**
 * The whole app: the camera, the photos and the editor.
 *
 * @param covered something lies over the app; no photo may be taken behind it.
 * @param testItems extra lines for the camera's More panel; empty in a release build.
 */
@Composable
fun SightlineApp(
    modifier: Modifier = Modifier,
    covered: Boolean = false,
    testItems: (LoopDriver) -> List<MoreItem> = { emptyList() },
) {
    var destination by rememberSaveable { mutableStateOf(SightlineDestination.Viewfinder) }
    var editId by rememberSaveable { mutableStateOf<String?>(null) }
    var lastShotUri by rememberSaveable(saver = UriSaver) { mutableStateOf<Uri?>(null) }
    var message by remember { mutableStateOf<String?>(null) }

    // The frames found in the last photo. Lost when Android throws the app out, but the photo is not.
    var frames by remember { mutableStateOf<FramesState?>(null) }
    var fresh by remember { mutableStateOf<FramesState?>(null) }
    var closer by remember { mutableStateOf<CloserWish?>(null) }
    var widePath by rememberSaveable { mutableStateOf<String?>(null) }
    // While the phone's own camera app has the lens, ours must not be on screen.
    var lending by remember { mutableStateOf(false) }

    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()

    val library = remember(context) { AppLibrary.of(context) }
    val libraryWorker = AppLibrary.worker
    LaunchedEffect(library) { library.startOnce() }
    // The newest photo may come from an earlier visit, or may just have been deleted in the library.
    LaunchedEffect(library, destination) {
        if (destination == SightlineDestination.Viewfinder) library.newestPhoto { lastShotUri = it }
    }

    var session by remember { mutableStateOf<CameraSession?>(null) }
    val captureController = remember(context) {
        CaptureController(
            context = context,
            onStuck = { scope.launch { session?.restart() } },
            // The screen went away while the photo was being saved; it still belongs in the library.
            onCaptureAbandoned = { library.record(it.result) },
            imageCaptureProvider = { session?.imageCapture },
        )
    }

    LaunchedEffect(message) {
        if (message != null) {
            delay(MESSAGE_MS)
            message = null
        }
    }

    LaunchedEffect(fresh) {
        if (fresh != null) {
            delay(FIND_MORE_MS)
            fresh = null
        }
    }

    // Leaving the camera screen closes the camera, and a picture still on its way would be lost.
    val picturesComing = remember { MutableStateFlow(0) }

    suspend fun take(cut: PhotoCut?, forFrames: Boolean): Boolean {
        fresh = null
        picturesComing.update { it + 1 }
        val camera = session
        camera?.pictureIsComing()
        // Another lens, or the selfie side, can't be found again by the camera that walks closer.
        val zoom = camera?.takeIf { it.activeLensFacing == CameraSelector.LENS_FACING_BACK && !it.isWide }?.zoomRatio?.value
        val turned = camera?.photoTurns ?: 0
        val isIn = AtomicBoolean(false)
        val result = captureController.capture(cut) {
            if (isIn.compareAndSet(false, true)) {
                picturesComing.update { it - 1 }
                camera?.pictureIsIn()
            }
        }
        return when (result) {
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
                val wish = closer
                val whole = result.originalUri.path?.let(::File)
                if (wish != null) {
                    wish.state.tookCloser(wish.frame)
                    scope.launch {
                        // Long enough to read "Got it!".
                        delay(GOT_IT_MS)
                        if (closer === wish) {
                            closer = null
                            destination = SightlineDestination.Frames
                        }
                    }
                } else if (whole != null) {
                    val found = FramesState(whole, zoom, turned)
                    if (forFrames) {
                        frames = found
                        destination = SightlineDestination.Frames
                    } else {
                        fresh = found
                    }
                }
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

    val takeWide = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { taken ->
        val photo = widePath?.let(::File)
        widePath = null
        lending = false
        if (photo != null) scope.launch {
            val kept = withContext(libraryWorker) {
                // Some camera apps say no and have written it all the same.
                if (photo.length() > 0) library.keep(photo, PhoneGallery(context)) else null.also { photo.delete() }
            }
            Trace.info(Trace.AREA_UI, "wide.back", "taken=" + taken + " size=" + kept?.width + "x" + kept?.height)
            if (kept != null) {
                lastShotUri = Uri.fromFile(photo)
                frames = FramesState(photo, null)
                destination = SightlineDestination.Frames
            } else if (taken) message = "That photo didn't save"
        }
    }
    val hasCameraApp = remember(context) { Intent(MediaStore.ACTION_IMAGE_CAPTURE).resolveActivity(context.packageManager) != null }

    if (lending) LaunchedEffect(Unit) {
        val photo = File(widePath ?: return@LaunchedEffect)
        val from = SystemClock.elapsedRealtime()
        val free = waitUntilCamerasAreFree(context, CAMERA_FREE_MS)
        Trace.info(Trace.AREA_UI, "wide.lent", "free=" + free + " after " + (SystemClock.elapsedRealtime() - from) + " ms")
        try {
            takeWide.launch(FileProvider.getUriForFile(context, context.packageName + ".fileprovider", photo))
            message = "Choose 0.6 in your phone's camera"
        } catch (_: ActivityNotFoundException) {
            widePath = null
            lending = false
            message = "No camera app to borrow"
        }
    }

    BackHandler(enabled = destination != SightlineDestination.Viewfinder) {
        destination = SightlineDestination.Viewfinder
    }

    val screens = rememberSaveableStateHolder()
    Box(modifier.fillMaxSize().background(Hand.Night)) {
        screens.SaveableStateProvider(destination.name) {
            when (destination) {
                SightlineDestination.Viewfinder -> if (!lending) ViewfinderScreen(
                    onCapture = { cut -> take(cut, forFrames = false) },
                    onCaptureForFrames = { take(null, forFrames = true) },
                    onFindMore = fresh?.let { found ->
                        {
                            fresh = null
                            frames = found
                            destination = SightlineDestination.Frames
                        }
                    },
                    onWide = if (!hasCameraApp) null else ({
                        widePath = library.newPhotoFile().path
                        lending = true
                    }),
                    closer = closer,
                    onCloserDone = {
                        closer = null
                        destination = SightlineDestination.Frames
                    },
                    onOpenLibrary = {
                        scope.launch {
                            withTimeoutOrNull(PICTURE_WAIT_MS) { picturesComing.first { it == 0 } }
                            destination = SightlineDestination.Library
                        }
                    },
                    lastPhoto = lastShotUri,
                    onSessionReady = { session = it },
                    covered = covered,
                    extras = { driver ->
                        if (!BuildConfig.DEBUG) emptyList()
                        else testItems(driver) + MoreItem("Camera facts") { destination = SightlineDestination.Probe }
                    },
                )

                SightlineDestination.Frames -> {
                    val state = frames
                    if (state == null) LaunchedEffect(Unit) { destination = SightlineDestination.Viewfinder } else FramesScreen(
                        state = state,
                        onKeep = { parts ->
                            val kept = withContext(libraryWorker) { parts.mapNotNull { library.keepPart(state.photo, it, PhoneGallery(context)) } }
                            kept.lastOrNull()?.let { lastShotUri = Uri.fromFile(File(it.originalPath)) }
                            if (kept.size < parts.size) message = "Not all of them could be saved"
                            else if (kept.any { it.galleryUri == null }) message = "Saved here, but not in your gallery"
                            kept.size
                        },
                        onCloser = if (state.takenAtZoom == null) null else ({ wish ->
                            closer = wish
                            destination = SightlineDestination.Viewfinder
                        }),
                        onDone = { destination = SightlineDestination.Viewfinder },
                    )
                }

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
                            onSave = { edit ->
                                val (saved, inGallery) = withContext(libraryWorker) {
                                    val saved = library.saveEdit(shot.id, edit, PhoneGallery(context))
                                    saved to (library.find(shot.id)?.let { it.editedPath == null || it.editedGalleryUri != null } ?: true)
                                }
                                if (saved && !inGallery) message = "Saved here, but not in your gallery"
                                saved
                            },
                            onClose = { destination = SightlineDestination.Library },
                        )
                    }
                }

                SightlineDestination.Library -> LibraryScreen(
                    store = library.store,
                    worker = libraryWorker,
                    recorded = library.recorded.collectAsState().value,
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
                    .fillMaxWidth()
                    .background(Hand.Night)
                    .statusBarsPadding()
                    .padding(horizontal = 24.dp, vertical = 12.dp)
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
