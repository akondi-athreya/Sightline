package app.sightline.feature_camera

import android.graphics.Bitmap
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.absoluteOffset
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.ClipOp
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import app.sightline.camera.photo.PhotoArea
import app.sightline.camera.photo.TakenPhoto
import app.sightline.coach.detect.DetectRect
import app.sightline.core_ui.hand.Hand
import app.sightline.core_ui.hand.HandButton
import app.sightline.core_ui.hand.HandText
import app.sightline.core_ui.hand.Marker.markerBox
import app.sightline.trace.Trace
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The good photos inside one photo. Each can be cut out as it is, or taken again from closer.
 *
 * @param onKeep saves these parts as photos of their own; how many are safe.
 * @param onCloser back to the camera to take this frame again; null when that isn't possible.
 */
@Composable
fun FramesScreen(
    state: FramesState,
    onKeep: suspend (List<PhotoArea>) -> Int,
    onCloser: ((CloserWish) -> Unit)?,
    onDone: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current.applicationContext
    val picture by produceState<Bitmap?>(null, state) {
        value = withContext(Dispatchers.IO) {
            try {
                TakenPhoto.read(state.photo)?.let { photo ->
                    photo.small(LOOK_AT).also {
                        state.width = photo.width
                        state.height = photo.height
                    }
                }
            } catch (_: IOException) {
                null
            } catch (_: OutOfMemoryError) {
                null
            }
        }
        val whole = value
        if (state.step == FramesState.Step.LOOKING) {
            state.found(
                if (whole == null) emptyList() else withContext(Dispatchers.Default) {
                    try {
                        FramesFinder.find(context, whole) { !isActive }
                    } catch (failure: RuntimeException) {
                        Trace.error(Trace.AREA_COACH, "frames.failed", failure)
                        emptyList()
                    }
                },
            )
        }
    }
    FramesLayout(state, picture, onKeep, onCloser, onDone, modifier)
}

/** Short side of the copy that is shown and looked at. */
private const val LOOK_AT = 1080
private const val GROW_MS = 420
private const val COUNT_MS = 900L
private const val NOTHING_MS = 300L

@Composable
internal fun FramesLayout(
    state: FramesState,
    picture: Bitmap?,
    onKeep: suspend (List<PhotoArea>) -> Int,
    onCloser: ((CloserWish) -> Unit)?,
    onDone: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var saving by remember { mutableStateOf(false) }
    val step = state.step
    BackHandler { if (step == FramesState.Step.BIG) state.step = FramesState.Step.FOUND else onDone() }

    fun save() {
        if (saving) return
        saving = true
        scope.launch {
            val parts = state.toSave().map { state.boxes[it].let { b -> PhotoArea(b.left, b.top, b.right, b.bottom) } }
            state.savedCount = if (parts.isEmpty()) 0 else onKeep(parts)
            saving = false
            state.step = FramesState.Step.SAVED
        }
    }

    val shutter = remember { ShutterMotion() }
    val style = remember(context) { Settings(context).shutter }
    // The answer stays on the shutter for a moment, then the buttons take its place.
    var showsShutter by remember { mutableStateOf(step == FramesState.Step.LOOKING) }
    LaunchedEffect(step) {
        when (step) {
            FramesState.Step.LOOKING -> shutter.look(true)
            FramesState.Step.FOUND, FramesState.Step.NOTHING -> if (showsShutter) {
                shutter.found(state.boxes.size)
                delay(if (step == FramesState.Step.FOUND) COUNT_MS else NOTHING_MS)
                showsShutter = false
            }
            else -> showsShutter = false
        }
    }

    Column(modifier.fillMaxSize().testTag(SightlineTestTags.FRAMES).background(Hand.Night).systemBarsPadding()) {
        PhotoWithFrames(state, picture, Modifier.fillMaxWidth().weight(1f))
        val (words, more) = state.words()
        Column(Modifier.fillMaxWidth().padding(horizontal = 24.dp).semantics { liveRegion = LiveRegionMode.Polite }) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                HandText(words, 64.dp, Modifier.weight(1f), maxGrowth = 1f)
                if (step == FramesState.Step.BIG && state.boxes.size > 1) {
                    HandButton("Next", { state.show(state.open + 1) }, size = 34.dp, color = Hand.Yellow, align = Alignment.Center)
                }
            }
            HandText(more, 28.dp, Modifier.heightIn(min = 34.dp), color = Hand.Grey, maxLines = 2)
        }
        if (showsShutter) Box(Modifier.fillMaxWidth().heightIn(min = 124.dp).padding(horizontal = 16.dp, vertical = 16.dp)) {
            if (step == FramesState.Step.LOOKING) HandButton("Stop", onDone, Modifier.align(Alignment.CenterStart), size = 30.dp)
            ShutterPicture(style, shutter, Modifier.align(Alignment.Center).size(SHUTTER))
        } else Row(
            Modifier.fillMaxWidth().heightIn(min = 124.dp).padding(horizontal = 16.dp, vertical = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            when (step) {
                FramesState.Step.LOOKING -> HandButton("Stop", onDone, size = 30.dp)
                FramesState.Step.NOTHING, FramesState.Step.SAVED -> Filled("Next photo", onDone, Modifier.weight(1f))
                FramesState.Step.FOUND -> {
                    val count = state.toSave().size
                    HandButton("Camera", onDone, Modifier.padding(horizontal = 8.dp), size = 30.dp)
                    Spacer(Modifier.weight(1f))
                    if (count > 0) Filled(if (saving) "Saving" else if (state.kept.isEmpty() && count == state.boxes.size && count > 1) "Save all $count" else "Save $count", ::save)
                    else if (state.fresh.isNotEmpty()) Filled("Next photo", onDone)
                }
                FramesState.Step.BIG -> {
                    val i = state.open
                    val kept = i in state.kept
                    HandButton("Back", { state.step = FramesState.Step.FOUND }, Modifier.padding(horizontal = 8.dp), size = 30.dp)
                    val near = onCloser != null
                    val sharp = state.isSharp(i)
                    if (i in state.fresh) {
                        Spacer(Modifier.weight(1f))
                    } else if (kept) {
                        Filled("Kept", { state.toggle(i) }, Modifier.weight(1f), color = Hand.Yellow)
                    } else if (sharp || !near) {
                        Filled("From here", { state.toggle(i) }, Modifier.weight(1f))
                    } else {
                        Outlined("From here", { state.toggle(i) }, Modifier.weight(1f))
                    }
                    if (onCloser != null) {
                        val go = { onCloser(CloserWish(state, i)) }
                        if (!sharp && !kept) Filled("Go closer", go, Modifier.weight(1f)) else Outlined(if (i in state.fresh) "Again" else "Go closer", go, Modifier.weight(1f))
                    }
                }
            }
        }
    }
}

/** The big word, and a line about it. */
internal fun FramesState.words(): Pair<String, String> = when (step) {
    FramesState.Step.LOOKING -> "Looking…" to "Your photo is saved"
    FramesState.Step.NOTHING -> "Just the one" to "No extra frames here. Your photo is saved."
    FramesState.Step.FOUND -> when {
        kept.isNotEmpty() -> "${kept.size} picked"
        else -> "Found ${boxes.size}!"
    } to if (boxes.indices.any { !isSharp(it) }) "Tap a box. Dashed ones are better from closer" else "Tap a box to see it big"
    FramesState.Step.BIG -> (if (open in kept) "Keeping it" else if (open in fresh) "Got it!" else "Keep it?") to
        (if (boxes.size > 1) "${open + 1} of ${boxes.size}. " else "") +
        (if (open in fresh) "Taken again from closer" else if (isSharp(open)) "Sharp from here" else "A bit soft from here")
    FramesState.Step.SAVED -> (if (savedCount == 0) "That didn't save" else if (savedCount == 1) "Saved it!" else "Saved $savedCount!") to
        "The whole photo is saved too"
}

@Composable
private fun PhotoWithFrames(state: FramesState, picture: Bitmap?, modifier: Modifier) {
    val image = remember(picture) { picture?.asImageBitmap() }
    val big = state.step == FramesState.Step.BIG
    val near by animateFloatAsState(if (big) 1f else 0f, tween(GROW_MS), label = "near")
    val grey by animateFloatAsState(if (state.boxes.isNotEmpty() && state.step != FramesState.Step.SAVED) 1f else 0f, tween(350), label = "grey")

    // The boxes are drawn one after the other.
    var shown by remember(state) { mutableIntStateOf(if (state.step == FramesState.Step.LOOKING) 0 else MOST_INK) }
    val ink = remember(state) { Animatable(1f) }
    LaunchedEffect(state.boxes) {
        while (shown < state.boxes.size) {
            ink.snapTo(0f)
            shown++
            ink.animateTo(1f, tween(360))
            delay(120)
        }
        if (state.boxes.isNotEmpty()) shown = MOST_INK
    }

    BoxWithConstraints(modifier) {
        val density = LocalDensity.current
        val area = with(density) { Size(maxWidth.toPx(), maxHeight.toPx()) }
        val photo = picture?.let { Size(it.width.toFloat(), it.height.toFloat()) } ?: return@BoxWithConstraints
        val whole = fitted(photo, Rect(0f, 0f, 1f, 1f), area, with(density) { 8.dp.toPx() })
        val focus = state.boxes.getOrNull(state.open)?.let { fitted(photo, it.rect(), area, with(density) { 20.dp.toPx() }) } ?: whole
        val at = androidx.compose.ui.geometry.lerp(whole, focus, near)

        Canvas(
            Modifier.fillMaxSize().pointerInput(state, big) {
                if (!big) return@pointerInput
                var moved = 0f
                detectHorizontalDragGestures(
                    onDragStart = { moved = 0f },
                    onDragEnd = { if (moved < -SWIPE.toPx()) state.show(state.open + 1) else if (moved > SWIPE.toPx()) state.show(state.open - 1) },
                ) { _, by -> moved += by }
            },
        ) {
            if (image == null) return@Canvas
            clipRect {
                drawPhoto(image, at, GREY.takeIf { grey > 0f })
                if (grey in 0.01f..0.99f) drawPhoto(image, at, null, alpha = 1f - grey)
                state.boxes.forEachIndexed { i, box ->
                    if (i >= shown || state.step == FramesState.Step.SAVED) return@forEachIndexed
                    if (big && i != state.open && near > 0.5f) return@forEachIndexed
                    val r = box.rect().within(at)
                    clipRect(r.left, r.top, r.right, r.bottom, ClipOp.Intersect) { drawPhoto(image, at, null) }
                }
                state.boxes.forEachIndexed { i, box ->
                    if (i >= shown || state.step == FramesState.Step.SAVED) return@forEachIndexed
                    if (big && i != state.open && near > 0.5f) return@forEachIndexed
                    val r = box.rect().within(at)
                    markerBox(r, if (i == shown - 1) ink.value else 1f, thick = if (big) 1f else 0.65f, dashed = !state.isSharp(i))
                    if (!big && (i in state.kept || i in state.fresh)) tick(Offset(r.right - 22.dp.toPx(), r.top + 22.dp.toPx()))
                }
            }
        }

        if (state.step == FramesState.Step.FOUND) state.boxes.forEachIndexed { i, box ->
            val r = box.rect().within(whole)
            with(density) {
                Box(
                    Modifier
                        .absoluteOffset(r.left.toDp(), r.top.toDp())
                        .size(r.width.toDp(), r.height.toDp())
                        .clickable(role = Role.Button, onClickLabel = "See it big") { state.show(i) }
                        .semantics { contentDescription = "Frame ${i + 1} of ${state.boxes.size}, " + if (state.isSharp(i)) "sharp" else "a bit soft" },
                )
            }
        }
    }
}

private const val MOST_INK = 99
private val SWIPE = 40.dp
private val GREY = ColorFilter.colorMatrix(
    ColorMatrix().apply {
        setToSaturation(0f)
        // And darker, like around the yellow box of the camera.
        for (row in 0..2) for (column in 0..2) this[row, column] *= 0.6f
    },
)

private fun DetectRect.rect() = Rect(left, top, right, bottom)

/** This part, given as shares, of a photo that is drawn at [photo]. */
private fun Rect.within(photo: Rect) = Rect(
    photo.left + left * photo.width, photo.top + top * photo.height,
    photo.left + right * photo.width, photo.top + bottom * photo.height,
)

/** Where to draw a photo of size [photo] so that its [part] fills [area], with [room] around it. */
internal fun fitted(photo: Size, part: Rect, area: Size, room: Float): Rect {
    val scale = minOf((area.width - 2 * room) / (part.width * photo.width), (area.height - 2 * room) / (part.height * photo.height))
    val size = Size(photo.width * scale, photo.height * scale)
    val left = area.width / 2 - part.center.x * size.width
    val top = area.height / 2 - part.center.y * size.height
    return Rect(Offset(left, top), size)
}

private fun DrawScope.drawPhoto(image: ImageBitmap, at: Rect, filter: ColorFilter?, alpha: Float = 1f) = drawImage(
    image,
    dstOffset = androidx.compose.ui.unit.IntOffset(at.left.toInt(), at.top.toInt()),
    dstSize = IntSize(at.width.toInt().coerceAtLeast(1), at.height.toInt().coerceAtLeast(1)),
    alpha = alpha,
    colorFilter = filter,
)

private fun DrawScope.tick(at: Offset) {
    val u = 1.dp.toPx()
    drawCircle(Hand.Yellow, 17 * u, at)
    val path = Path().apply {
        moveTo(at.x - 8 * u, at.y + u)
        lineTo(at.x - 2 * u, at.y + 8 * u)
        lineTo(at.x + 9 * u, at.y - 7 * u)
    }
    drawPath(path, Hand.Night, style = Stroke(4.5f * u, cap = StrokeCap.Round, join = StrokeJoin.Round))
}

@Composable
private fun Filled(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, color: Color = Hand.White) = Box(
    modifier.clip(PILL).background(color).clickable(role = Role.Button, onClick = onClick).heightIn(min = 60.dp).padding(horizontal = 18.dp),
    contentAlignment = Alignment.Center,
) { InkText(text) }

@Composable
private fun InkText(text: String) = androidx.compose.foundation.text.BasicText(
    text,
    style = androidx.compose.ui.text.TextStyle(color = Hand.Night, fontFamily = Hand.Font),
    maxLines = 1,
    autoSize = androidx.compose.foundation.text.TextAutoSize.StepBased(
        minFontSize = with(LocalDensity.current) { 15.dp.toSp() },
        maxFontSize = with(LocalDensity.current) { 32.dp.toSp() },
    ),
)

@Composable
private fun Outlined(text: String, onClick: () -> Unit, modifier: Modifier = Modifier) = Box(
    modifier
        .clip(PILL)
        .border(2.5.dp, Hand.White, PILL)
        .clickable(role = Role.Button, onClick = onClick)
        .heightIn(min = 60.dp)
        .padding(horizontal = 14.dp),
    contentAlignment = Alignment.Center,
) { HandText(text, 30.dp, maxGrowth = 1f) }

private val PILL = RoundedCornerShape(30.dp)
