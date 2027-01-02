package app.sightline.feature_camera

import android.graphics.Bitmap
import android.net.Uri
import android.view.HapticFeedbackConstants
import android.view.View
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.view.PreviewView
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.toSize
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import app.sightline.core_ui.hand.Notice
import app.sightline.camera.photo.PhotoArea
import app.sightline.camera.photo.PhotoCut
import app.sightline.camera.photo.TakenPhoto
import app.sightline.camera.session.CameraSession
import app.sightline.coach.detect.DetectRect
import app.sightline.coach.loop.Cue
import app.sightline.coach.loop.FrameShape
import app.sightline.coach.loop.FramingLoop
import app.sightline.coach.loop.LoopPhase
import app.sightline.coach.loop.LoopState
import app.sightline.core_ui.hand.Hand
import app.sightline.core_ui.hand.HandButton
import app.sightline.core_ui.hand.HandText
import app.sightline.trace.Trace
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The preview ends here, as a share of the screen's height; below it are only the buttons. */
internal const val PREVIEW_HEIGHT = 0.88f

/** Blown up further than this, nothing is left of a photo. */
private const val FURTHEST_ZOOM = 10f
/** How long a line about the floor stays. */
private const val LINE_MS = 5_000L
private val ZOOM_TICKS = listOf(1f, 2f, 5f)

/**
 * The camera. Point, hold still, follow the word; the app takes the photo.
 *
 * @param onCapture takes one photo and keeps the part the cut chooses (null keeps all). True when
 *   the photo is safe in storage.
 * @param onCaptureForFrames takes the whole picture and looks for more photos inside it.
 * @param onFindMore looks inside the photo just taken; null when there is none fresh.
 * @param closer a frame to take again from closer, until [onCloserDone].
 * @param covered something lies over the camera; don't look for photos behind it.
 * @param extras more lines for the More panel, for test builds.
 */
@Composable
fun ViewfinderScreen(
    onCapture: suspend (PhotoCut?) -> Boolean,
    onOpenLibrary: () -> Unit,
    modifier: Modifier = Modifier,
    lastPhoto: Uri? = null,
    onSessionReady: (CameraSession) -> Unit = {},
    onCaptureForFrames: suspend () -> Unit = { onCapture(null) },
    onFindMore: (() -> Unit)? = null,
    closer: CloserWish? = null,
    onCloserDone: () -> Unit = {},
    covered: Boolean = false,
    extras: (LoopDriver) -> List<MoreItem> = { emptyList() },
) {
    val context = LocalContext.current
    var introSeen by remember { mutableStateOf(IntroSeen.get(context)) }
    Box(modifier.fillMaxSize().background(Hand.Night).testTag(SightlineTestTags.VIEWFINDER)) {
        if (!introSeen) {
            Intro(onStart = {
                IntroSeen.set(context)
                introSeen = true
            })
            return@Box
        }
        val permission = rememberCameraPermissionState()
        when {
            permission.isGranted -> Camera(onCapture, onCaptureForFrames, onOpenLibrary, lastPhoto, onSessionReady, onFindMore, closer, onCloserDone, covered, extras)
            permission.hasRequestedOnce -> CameraPermissionPanel(permission)
        }
    }
}

private enum class Opening { STARTING, READY, FAILED }

@Composable
private fun Camera(
    onCapture: suspend (PhotoCut?) -> Boolean,
    onCaptureForFrames: suspend () -> Unit,
    onOpenLibrary: () -> Unit,
    lastPhoto: Uri?,
    onSessionReady: (CameraSession) -> Unit,
    onFindMore: (() -> Unit)?,
    closer: CloserWish?,
    onCloserDone: () -> Unit,
    covered: Boolean,
    extras: (LoopDriver) -> List<MoreItem>,
) {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    val haptics = LocalHapticFeedback.current
    val view = LocalView.current

    val preview = remember(context) {
        PreviewView(context).apply {
            scaleType = PreviewView.ScaleType.FILL_CENTER
            // Drawn with the rest of the screen, so the grey can be painted over it.
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
        }
    }
    val session = remember(preview, owner) { CameraSession(context, owner, preview) }
    val capture by rememberUpdatedState(onCapture)
    var capturing by remember { mutableStateOf(false) }
    val shutter = remember { ShutterMotion() }

    val driver = remember(session) {
        lateinit var made: LoopDriver
        made = LoopDriver(context.applicationContext, session) { ask ->
            shutter.snap(auto = true)
            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
            scope.launch {
                capturing = true
                val turns = made.pictureTurns
                session.photoTurns = made.turns
                made.captured(safely { capture(BoxCut(ask.box.rotatedQuarterTurns(turns), ask.seen.turned(turns))) })
                capturing = false
            }
        }
        made
    }
    DisposableEffect(session) {
        onSessionReady(session)
        onDispose {
            driver.close()
            session.close()
        }
    }
    DisposableEffect(owner, driver) {
        val watcher = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_START) driver.start()
            if (event == Lifecycle.Event.ON_STOP) driver.stop()
        }
        owner.lifecycle.addObserver(watcher)
        onDispose { owner.lifecycle.removeObserver(watcher) }
    }

    var opening by remember(session) { mutableStateOf(Opening.STARTING) }
    var attempt by remember { mutableIntStateOf(0) }
    LaunchedEffect(session, attempt) {
        opening = Opening.STARTING
        session.start()
        opening = if (session.isRunning) Opening.READY else Opening.FAILED
    }

    if (opening == Opening.FAILED) {
        Notice(
            title = "The camera won't open",
            lines = listOf("Another app may be using it. Close that app and try again."),
            button = "Try again",
            onButton = { attempt++ },
            modifier = Modifier.testTag(SightlineTestTags.STATUS_PANEL),
        )
        return
    }

    val settings = remember(context) { Settings(context) }
    var flash by remember { mutableIntStateOf(settings.flash) }
    var grid by remember { mutableStateOf(settings.grid) }
    var shape by remember { mutableStateOf(settings.shape) }
    var moreOpen by remember { mutableStateOf(false) }
    var style by remember { mutableStateOf(settings.shutter) }
    var choosing by remember { mutableStateOf(false) }
    var changing by remember { mutableStateOf(false) }
    val spot = remember(session) { LightSpot { session.light.reach } }
    val capabilities by session.capabilities.collectAsState()
    val hasFlash = capabilities?.flashAvailable == true

    LaunchedEffect(shape) {
        driver.shape = shape
        settings.shape = shape
    }
    LaunchedEffect(grid) { settings.grid = grid }
    LaunchedEffect(flash) { settings.flash = flash }
    // Behind a share sheet or another box of Android's the camera still runs, but nobody is aiming it.
    val life by owner.lifecycle.currentStateFlow.collectAsState()
    val inFront = life.isAtLeast(Lifecycle.State.RESUMED)
    val coveredBy = if (moreOpen) "more" else if (choosing) "shutter styles" else if (covered) "popup" else if (!inFront) "another app" else null
    val active = coveredBy == null
    LaunchedEffect(driver, coveredBy) { driver.coveredBy = coveredBy }
    var standHere by remember { mutableStateOf(settings.standHere) }
    LaunchedEffect(standHere) {
        settings.standHere = standHere
        driver.showsWhereToStand = standHere
    }
    val wanted = rememberWanted(closer)
    LaunchedEffect(closer, wanted, active, opening) {
        // The loop forgets everything whenever the camera was covered, so it is told again.
        val zoom = closer?.state?.takenAtZoom
        if (wanted != null && zoom != null && active && opening == Opening.READY) {
            driver.goCloser(wanted, closer.state.boxes[closer.frame], zoom, closer.state.takenTurned)
        }
    }
    BackHandler(enabled = closer != null && !moreOpen, onBack = onCloserDone)
    LaunchedEffect(flash, capabilities) {
        session.flashMode = if (hasFlash) flash else ImageCapture.FLASH_MODE_OFF
    }

    val loop = driver.state.collectAsState()
    LaunchedEffect(driver, shutter) {
        driver.state.collect { now ->
            val box = now.box
            if (now.phase == LoopPhase.LOCKED) shutter.aimAt(1f, 0f, 0f)
            else if (now.phase == LoopPhase.GUIDING && box != null) driver.mapping().toView(box).let { seen ->
                shutter.aimAt(FramingLoop.closeness(box, LoopDriver.PICTURE_ASPECT), (seen.cx - 0.5f) / 0.33f, (seen.cy - 0.5f) / 0.12f)
            } else shutter.noAim()
        }
    }
    val stand = driver.stand.collectAsState()
    val standSays by driver.standSays.collectAsState()
    LaunchedEffect(standSays) {
        if (standSays.line != null && !standSays.pointing) {
            delay(LINE_MS)
            driver.standLineRead()
        }
    }
    val forgotten by driver.forgotten.collectAsState()
    LaunchedEffect(forgotten) { preview.keepScreenOn = !forgotten }
    val ratio by session.zoomRatio.collectAsState()

    fun zoomTo(to: Float) {
        val range = session.zoomRange ?: return
        val allowed = to.coerceIn(range.start, range.endInclusive)
        session.applyGestureZoom(allowed)
        driver.userZoom(allowed)
    }

    /** Runs one change of camera at a time; the picture, the zoom and the box all start afresh. */
    fun changeLens(change: suspend () -> Unit) {
        if (changing || capturing || opening != Opening.READY) return
        changing = true
        spot.clear()
        session.light.reset()
        scope.launch {
            try {
                change()
                driver.otherLens()
                if (!session.isRunning) opening = Opening.FAILED
            } finally {
                changing = false
            }
        }
    }

    // The other lens would be another picture, and the frame to get closer to would be lost.
    fun widest(): Float = session.wideRatio?.takeIf { closer == null } ?: session.zoomRange?.start ?: 1f

    fun furthest(): Float = minOf(session.zoomRange?.endInclusive ?: 1f, FURTHEST_ZOOM)

    var wantedZoom by remember { mutableFloatStateOf(1f) }

    /** Zooms to what the button will say, over to the wide lens and back where that is a lens of its own. */
    fun zoomToShown(to: Float) {
        val wide = session.wideRatio
        wantedZoom = to
        // While the lenses change the finger goes on, so it is the last wish that counts.
        fun apply() = zoomTo(if (session.isWide) wantedZoom / (session.wideRatio ?: 1f) else wantedZoom)
        val needsWide = wide != null && to < 0.97f && closer == null
        if (needsWide == session.isWide) apply() else changeLens {
            session.setWide(needsWide)
            apply()
        }
    }

    val zoomTouch = remember(session) {
        object : ZoomTouch {
            override fun sliding(on: Boolean) = driver.hold(LoopDriver.Hand.ZOOM, on)

            override fun zoom(to: Float) {
                // A tick under the thumb at 1x, 2x, 5x and the ends.
                if (to in ZOOM_TICKS || to == widest() || to == furthest()) view.tick()
                zoomToShown(to)
            }
        }
    }

    fun takeNow() {
        if (capturing || changing || opening != Opening.READY) return
        // On the way to a better spot, the photo is the box.
        if (loop.value.walk != null && loop.value.box != null) return driver.takeBox()
        if (closer != null) return view.tick()
        Trace.info(Trace.AREA_UI, "tap.shutter", "shape=" + (shape?.label ?: "auto"))
        shutter.snap()
        capturing = true
        driver.userCapture()
        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
        val wanted = shape
        session.photoTurns = driver.turns
        scope.launch {
            driver.captured(safely { capture(wanted?.let(::shapeCut)) })
            capturing = false
        }
    }

    fun takeForFrames() {
        if (closer != null) return takeNow()
        if (capturing || changing || opening != Opening.READY) return
        Trace.info(Trace.AREA_UI, "hold.shutter", "")
        shutter.snap()
        capturing = true
        driver.userCapture()
        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
        session.photoTurns = driver.turns
        scope.launch {
            driver.captured(safely { onCaptureForFrames(); true })
            capturing = false
        }
    }

    LightKeeper(spot, session.light, driver, lockable = flash == ImageCapture.FLASH_MODE_OFF || !hasFlash)
    LaunchedEffect(inFront) { if (!inFront) spot.clear() }

    Box(Modifier.fillMaxSize()) {
        CameraLayout(
            // Words wait while a thumb zooms or sets the light; they would be in the way.
            cue = if (driver.adjusting || standSays.pointing) Cue.NONE else loop.value.cue,
            lastPhoto = rememberSmallPhoto(lastPhoto),
            zoom = ratio?.takeIf { capabilities?.canZoom == true || session.wideRatio != null }
                ?.let { ZoomNow(if (session.isWide) it * (session.wideRatio ?: 1f) else it, widest(), furthest()) },
            enabled = opening == Opening.READY && !capturing && !changing,
            onPhotos = onOpenLibrary,
            onShutter = ::takeNow,
            onHold = ::takeForFrames,
            zoomTouch = zoomTouch,
            // Its own photo is the best moment of all, so it isn't grey then.
            shutter = ShutterLook(
                style, shutter,
                running = active && loop.value.cue != Cue.TOO_HOT,
                grey = !capturing && (opening != Opening.READY || changing),
            ),
            onFlip = if (closer == null && session.canFlipLens && capabilities != null) ({ changeLens { session.switchLens() } }) else null,
            onMore = if (closer == null) ({ moreOpen = true }) else null,
            extra = when {
                closer != null || capturing -> null
                onFindMore != null -> "Find more" to onFindMore
                else -> null
            },
            turns = driver.turns,
            spot = when {
                closer != null || capturing || !standHere -> null
                standSays.pointing || loop.value.walk?.asked == true -> "Stop" to driver::stopStanding
                session.activeLensFacing == CameraSelector.LENS_FACING_FRONT -> null
                standSays.better -> "Stand here" to driver::askWhereToStand
                else -> "Best spot" to driver::askWhereToStand
            },
        ) {
            CameraPicture(preview, driver, loop, grid, spot, stand, fixed = closer != null, onPinch = { factor -> zoomTo((session.zoomRatio.value ?: 1f) * factor) })
        }

        if (closer != null) Wanted(wanted, closer.state.boxes[closer.frame], onCloserDone, Modifier.align(Alignment.TopStart))
        else if (!driver.adjusting) {
            val place = Modifier.align(Alignment.TopStart).statusBarsPadding().padding(start = 24.dp, end = 96.dp, top = 8.dp)
            val now = stand.value
            if (now != null) StandWords(now, place) else standSays.line?.let { StandLine(it, place) }
        }

        if (driver.clip != null) HandText(
            "Recording a clip",
            26.dp,
            Modifier.align(Alignment.TopStart).statusBarsPadding().padding(start = 24.dp, top = 8.dp),
            color = Hand.Yellow,
        )

        if (moreOpen) MorePanel(
            items = buildList {
                if (hasFlash) add(MoreItem("Flash", FLASH_NAMES[flash]) { flash = NEXT_FLASH.getValue(flash) })
                add(MoreItem("Shape", shape?.label ?: "Auto") {
                    val all = listOf(null) + FrameShape.entries
                    shape = all[(all.indexOf(shape) + 1) % all.size]
                })
                add(MoreItem("Where to stand", if (standHere) "On" else "Off") { standHere = !standHere })
                add(MoreItem("Grid", if (grid) "On" else "Off") { grid = !grid })
                add(MoreItem("Customize shutter") { choosing = true })
                addAll(extras(driver))
            },
            onClose = { moreOpen = false },
        )

        if (choosing) CustomizeShutter(
            chosen = style,
            onChoose = {
                style = it
                settings.shutter = it
            },
            onBack = { choosing = false },
        )
    }
}

/** The words and the few buttons, over the [picture]. */
@Composable
internal fun CameraLayout(
    cue: Cue,
    lastPhoto: Bitmap?,
    zoom: ZoomNow?,
    enabled: Boolean,
    onPhotos: () -> Unit,
    onShutter: () -> Unit,
    zoomTouch: ZoomTouch,
    shutter: ShutterLook,
    onMore: (() -> Unit)?,
    onFlip: (() -> Unit)? = null,
    turns: Int = 0,
    onHold: () -> Unit = {},
    extra: Pair<String, () -> Unit>? = null,
    spot: Pair<String, () -> Unit>? = null,
    picture: @Composable () -> Unit,
) {
    Box(Modifier.fillMaxSize()) {
        picture()
        BottomShade(Modifier.align(Alignment.BottomCenter), words = turns == 0)
        TopShade(Modifier.align(Alignment.TopCenter))
        if (turns != 0) TurnedWords(cue, turns)
        Box(Modifier.fillMaxSize().navigationBarsPadding()) {
            if (turns == 0) CueWords(
                cue,
                Modifier.align(Alignment.BottomStart).padding(start = 24.dp, end = 20.dp, bottom = 184.dp),
            )
            BottomRow(
                lastPhoto = lastPhoto,
                zoom = zoom,
                enabled = enabled,
                onPhotos = onPhotos,
                onShutter = onShutter,
                onHold = onHold,
                zoomTouch = zoomTouch,
                shutter = shutter,
                onFlip = onFlip,
                modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 20.dp),
                turns = turns,
            )
            // Above the last photo, in the corner that the zoom leaves free.
            if (extra != null) HandButton(
                text = extra.first,
                onClick = extra.second,
                size = 26.dp,
                color = Hand.Yellow,
                align = Alignment.Center,
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .padding(start = 10.dp, bottom = 100.dp)
                    .width(88.dp)
                    .turnedFor(turns)
                    .testTag(SightlineTestTags.FIND_MORE),
            )
            // The same corner on the other side, above Flip.
            if (spot != null) HandButton(
                text = spot.first,
                onClick = spot.second,
                size = 26.dp,
                color = StandOrange,
                align = Alignment.Center,
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(end = 10.dp, bottom = 100.dp)
                    .width(88.dp)
                    .turnedFor(turns)
                    .testTag(SightlineTestTags.BEST_SPOT),
            )
        }
        if (onMore != null) HandButton(
            text = "More",
            onClick = onMore,
            size = 30.dp,
            align = Alignment.Center,
            modifier = Modifier
                .align(Alignment.TopEnd)
                .statusBarsPadding()
                .padding(end = 12.dp, top = if (turns == 0) 0.dp else 12.dp)
                .turnedFor(turns)
                .testTag(SightlineTestTags.MORE),
        )
    }
}

private val FLASH_NAMES = mapOf(
    ImageCapture.FLASH_MODE_OFF to "Off",
    ImageCapture.FLASH_MODE_AUTO to "Auto",
    ImageCapture.FLASH_MODE_ON to "On",
)
private val NEXT_FLASH = mapOf(
    ImageCapture.FLASH_MODE_OFF to ImageCapture.FLASH_MODE_AUTO,
    ImageCapture.FLASH_MODE_AUTO to ImageCapture.FLASH_MODE_ON,
    ImageCapture.FLASH_MODE_ON to ImageCapture.FLASH_MODE_OFF,
)

private suspend fun safely(capture: suspend () -> Boolean): Boolean = try {
    capture()
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (failure: Exception) {
    Trace.error(Trace.AREA_UI, "capture.error", failure)
    false
}

/**
 * A light tick under the finger. Not Compose's TextHandleMove: Android leaves that one out on phones
 * whose maker has not switched it on, and then nothing is felt.
 */
internal fun View.tick() {
    if (!performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)) performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
}

private fun shapeCut(shape: FrameShape) = PhotoCut { photo ->
    PhotoArea.middle(if (photo.width > photo.height) 1f / shape.ratio else shape.ratio, photo.width, photo.height)
}

@Composable
private fun CameraPicture(
    preview: PreviewView,
    driver: LoopDriver,
    loop: State<LoopState>,
    grid: Boolean,
    spot: LightSpot,
    stand: State<Stand?>,
    fixed: Boolean,
    onPinch: (Float) -> Unit,
) {
    var area by remember { mutableStateOf(Size.Zero) }
    val pinch by rememberUpdatedState(onPinch)
    val density = LocalDensity.current.density
    val lineHalf = LINE_HALF_DP * density
    val near = 48 * density
    val touch = remember(driver, spot, density, fixed) {
        object : BoxTouch {
            override val box: Rect? get() = driver.state.value.box?.let { driver.mapping().toView(it).onScreen(area) }
            override val resizable get() = driver.state.value.phase == LoopPhase.GUIDING

            override val lit get() = spot.open

            override fun tapped(at: Offset) {
                if (!driver.standSays.value.pointing) return spot.tap(at, near)
                val (x, y) = at.x / area.width to at.y / area.height
                driver.mapping().toPicture(DetectRect(x, y, x, y)).let { driver.standFor(it.left, it.top) }
            }

            override fun tappedTwice() {
                if (fixed) return
                if (driver.standSays.value.pointing) driver.stopStanding()
                spot.clear()
                if (box != null) driver.dismiss()
                driver.look()
            }

            override fun dragged(by: Offset) = spot.drag(by.upAsSeen(driver.turns) / lineHalf)

            override fun resizeStarted() = driver.hold(LoopDriver.Hand.BOX, true)
            override fun resizeEnded() = driver.hold(LoopDriver.Hand.BOX, false)
            override fun resized(to: Rect) = driver.resize(
                driver.mapping().toPicture(
                    DetectRect(to.left / area.width, to.top / area.height, to.right / area.width, to.bottom / area.height),
                ),
            )

            override fun pinched(factor: Float) = pinch(factor)
        }
    }
    val shown = loop.value.box != null
    Box(
        Modifier
            .fillMaxWidth()
            .fillMaxHeight(PREVIEW_HEIGHT)
            .clipToBounds()
            .onSizeChanged {
                area = it.toSize()
                if (it.width > 0 && it.height > 0) driver.viewAspect = it.width.toFloat() / it.height
            }
            .testTag(SightlineTestTags.PREVIEW)
            .semantics {
                contentDescription = "Camera picture"
                onClick(if (shown) "Choose something else" else "Find a photo now") {
                    if (shown) driver.dismiss() else driver.look()
                    true
                }
                fun light(up: Float): Boolean {
                    spot.tap(spot.at ?: Offset(area.width / 2, area.height / 2), near)
                    spot.drag(up)
                    return true
                }
                customActions = listOf(
                    CustomAccessibilityAction("Brighter") { light(0.25f) },
                    CustomAccessibilityAction("Darker") { light(-0.25f) },
                )
            }
            .boxTouch(touch),
    ) {
        AndroidView({ preview }, Modifier.fillMaxSize())
        Spotlight(
            loop = loop,
            box = { loop.value.box?.let { driver.mapping().toView(it) } },
            grid = grid,
            modifier = Modifier.fillMaxSize(),
        )
        StandCircle({ stand.value }, driver::mapping, Modifier.fillMaxSize())
        LightMark(spot, driver.turns)
    }
}

/** The photo that [closer] is about, read again. */
@Composable
private fun rememberWanted(closer: CloserWish?): Bitmap? = produceState<Bitmap?>(null, closer) {
    value = if (closer == null) null else withContext(Dispatchers.IO) {
        try {
            TakenPhoto.read(closer.state.photo)?.small(480)
        } catch (_: java.io.IOException) {
            null
        }
    }
}.value

/** The frame to take again, small, so that it can be found again; and the way back. */
@Composable
internal fun Wanted(photo: Bitmap?, box: DetectRect, onBack: () -> Unit, modifier: Modifier = Modifier) = androidx.compose.foundation.layout.Column(
    modifier.statusBarsPadding().padding(start = 20.dp),
) {
    HandButton("Back", onBack, size = 30.dp)
    val part = remember(photo, box) {
        photo?.let {
            val left = (box.left * it.width).toInt().coerceIn(0, it.width - 1)
            val top = (box.top * it.height).toInt().coerceIn(0, it.height - 1)
            Bitmap.createBitmap(it, left, top, (box.width * it.width).toInt().coerceIn(1, it.width - left), (box.height * it.height).toInt().coerceIn(1, it.height - top))
        }
    }
    if (part != null) Image(
        part.asImageBitmap(), "The photo to take from closer",
        Modifier.padding(top = 4.dp).heightIn(max = 110.dp).widthIn(max = 96.dp).clip(RoundedCornerShape(10.dp)).border(2.dp, Hand.Yellow, RoundedCornerShape(10.dp)),
    )
}

/** The picture fades out behind the words and the buttons, so both are readable over anything. */
@Composable
private fun BottomShade(modifier: Modifier, words: Boolean) {
    Box(
        modifier.fillMaxSize().drawBehind {
            // Measured from the bottom like the words are, so it reaches them on every screen.
            fun up(dp: Int) = (1f - dp.dp.toPx() / size.height).coerceIn(0f, 1f)
            val end = maxOf(PREVIEW_HEIGHT, up(125))
            if (!words) {
                drawRect(Brush.verticalGradient(up(230) to Color.Transparent, end to Hand.Night))
                return@drawBehind
            }
            drawRect(
                Brush.verticalGradient(
                    up(372) to Color.Transparent,
                    up(267) to Hand.Night.copy(alpha = 0.55f),
                    minOf(up(192), end) to Hand.Night.copy(alpha = 0.7f),
                    end to Hand.Night,
                ),
            )
        },
    )
}

/** The words along the lower edge as seen by someone holding the phone sideways, clear of the buttons. */
@Composable
private fun TurnedWords(cue: Cue, turns: Int) {
    if (cue == Cue.NONE) return
    // The buttons are on the left when the phone's left side is up, and on the right the other way.
    val buttons = 205.dp
    Box(
        Modifier.fillMaxSize().turnedFor(turns).drawBehind {
            fun up(dp: Int) = (1f - dp.dp.toPx() / size.height).coerceIn(0f, 1f)
            drawRect(
                Brush.verticalGradient(
                    up(120) to Color.Transparent,
                    up(74) to Hand.Night.copy(alpha = 0.6f),
                    1f to Hand.Night.copy(alpha = 0.75f),
                ),
            )
        },
    ) {
        CueWords(
            cue.heldAt(turns),
            Modifier.align(Alignment.BottomStart).navigationBarsPadding().padding(
                start = if (turns == 1) buttons else 32.dp,
                end = if (turns == 3) buttons else 96.dp,
                bottom = if (turns == 2) 96.dp else 12.dp,
            ),
            size = 56.dp,
        )
    }
}

/** The same at the top, softer: "More" and the clock would vanish on a white wall. */
@Composable
private fun TopShade(modifier: Modifier) {
    val bar = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    Box(
        modifier.fillMaxWidth().height(bar + 110.dp).drawBehind {
            drawRect(
                Brush.verticalGradient(
                    0f to Hand.Night.copy(alpha = 0.62f),
                    (bar + 44.dp).toPx() / size.height to Hand.Night.copy(alpha = 0.5f),
                    1f to Color.Transparent,
                ),
            )
        },
    )
}

/** The last photo, small, loaded off the main thread. */
@Composable
private fun rememberSmallPhoto(uri: Uri?): Bitmap? = produceState<Bitmap?>(null, uri) {
    val path = uri?.path
    value = if (path == null) null else withContext(Dispatchers.IO) {
        try {
            TakenPhoto.read(File(path))?.small(160)
        } catch (_: java.io.IOException) {
            null
        }
    }
}.value
