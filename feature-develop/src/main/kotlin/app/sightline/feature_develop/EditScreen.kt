package app.sightline.feature_develop

import android.graphics.Bitmap
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectable
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Slider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import app.sightline.camera.photo.TakenPhoto
import app.sightline.core_ui.hand.Hand
import app.sightline.core_ui.hand.HandButton
import app.sightline.core_ui.hand.HandText
import app.sightline.core_ui.hand.MarkedButton
import app.sightline.core_ui.hand.Marker.markerBox
import app.sightline.edit.EditGroup
import app.sightline.edit.Knob
import app.sightline.edit.Look
import app.sightline.edit.PhotoEdit
import app.sightline.trace.Trace
import java.io.File
import kotlin.math.max
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val SCREEN_SIDE = 1280
private const val THUMB_SIDE = 160

private enum class Tab(val label: String, val group: EditGroup?) {
    LOOKS("Looks", null), LIGHT("Light", EditGroup.LIGHT), COLOUR("Colour", EditGroup.COLOUR), FILM("Film", EditGroup.FILM)
}

/**
 * Changes how a photo looks. Hold the photo to see it as it was taken.
 *
 * @param photo the photo as framed; it is only read.
 * @param onSave puts the edit in a full size copy; true when that is safely stored.
 */
@Composable
fun EditScreen(photo: File, start: PhotoEdit, onSave: suspend (PhotoEdit) -> Boolean, onClose: () -> Unit, modifier: Modifier = Modifier) {
    val history = remember(photo) { EditHistory(start) }
    val scope = rememberCoroutineScope()
    var tab by rememberSaveable { mutableStateOf(Tab.LOOKS) }
    var saving by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    var leaving by remember { mutableStateOf(false) }

    val original by produceState<Result<Bitmap>?>(null, photo) {
        value = withContext(Dispatchers.IO) { runCatching { forScreen(photo) } }
        value?.exceptionOrNull()?.let { Trace.error(Trace.AREA_UI, "edit.open-failed", it) }
    }
    val picture = original?.getOrNull()
    var shown by remember(photo) { mutableStateOf<Bitmap?>(null) }
    LaunchedEffect(picture) {
        if (picture == null) return@LaunchedEffect
        snapshotFlow { history.now }.conflate().collect { edit ->
            shown = withContext(Dispatchers.Default) { EditedPhoto.preview(picture, edit) }
        }
    }

    // Kept here so that they stay ready while another tab is open.
    val samples by produceState<Map<Look, Bitmap>>(emptyMap(), picture) {
        if (picture == null) return@produceState
        value = withContext(Dispatchers.Default) {
            val small = square(picture)
            Look.entries.associateWith { EditedPhoto.preview(small, PhotoEdit(it)) }
        }
    }

    fun save() {
        if (saving) return
        saving = true
        failed = false
        leaving = false
        scope.launch {
            val saved = onSave(history.now)
            saving = false
            if (saved) onClose() else failed = true
        }
    }

    fun leave() {
        if (saving) return
        if (history.changed) leaving = true else onClose()
    }
    BackHandler { if (leaving) leaving = false else leave() }

    BoxWithConstraints(modifier.fillMaxSize().background(Hand.Night).systemBarsPadding()) {
        val panel = (maxHeight * 0.36f).coerceIn(150.dp, 300.dp)
        Column(Modifier.fillMaxSize()) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                HandButton("Back", ::leave, size = 30.dp)
                Spacer(Modifier.weight(1f))
                if (history.canUndo && !saving) HandButton("Undo", history::undo, Modifier.padding(end = 28.dp), size = 30.dp)
                when {
                    saving -> HandText("Saving", 30.dp, color = Hand.Grey)
                    history.changed -> HandButton("Save", ::save, size = 30.dp, color = Hand.Yellow)
                }
            }
            Box(Modifier.fillMaxWidth().weight(1f).padding(horizontal = 12.dp), contentAlignment = Alignment.Center) {
                when {
                    original?.isFailure == true -> HandText("This photo won't open", 34.dp, maxLines = 2, align = TextAlign.Center)
                    picture != null -> Photo(before = picture, after = shown ?: picture)
                }
                if (failed) HandText("That didn't save. Try again.", 28.dp, Modifier.align(Alignment.BottomCenter), color = Hand.Yellow)
            }
            if (picture != null) {
                Tabs(tab, { tab = it }, Modifier.padding(top = 8.dp))
                Box(Modifier.fillMaxWidth().height(panel)) {
                    val group = tab.group
                    if (group == null) Looks(samples, history.now.look, history::choose) else Knobs(group, history)
                }
            }
        }
        if (leaving) Leave(onSave = ::save, onThrowAway = onClose, onStay = { leaving = false })
    }
}

@Composable
private fun Photo(before: Bitmap, after: Bitmap) {
    var held by remember { mutableStateOf(false) }
    Image(
        bitmap = (if (held) before else after).asImageBitmap(),
        contentDescription = "Your photo",
        contentScale = ContentScale.Fit,
        modifier = Modifier
            .fillMaxSize()
            .pointerInput(Unit) {
                awaitEachGesture {
                    awaitFirstDown()
                    held = true
                    waitForUpOrCancellation()
                    held = false
                }
            },
    )
    if (held) HandText("As taken", 28.dp)
}

@Composable
private fun Tabs(chosen: Tab, onChoose: (Tab) -> Unit, modifier: Modifier) {
    Row(modifier.fillMaxWidth().padding(horizontal = 12.dp), horizontalArrangement = Arrangement.SpaceBetween) {
        for (tab in Tab.entries) {
            Box(
                Modifier
                    .heightIn(min = 56.dp)
                    .widthIn(min = 56.dp)
                    .selectable(tab == chosen, role = Role.Tab) { onChoose(tab) },
                contentAlignment = Alignment.Center,
            ) {
                HandText(tab.label, 30.dp, color = if (tab == chosen) Hand.Yellow else Hand.White)
            }
        }
    }
}

@Composable
private fun Looks(samples: Map<Look, Bitmap>, chosen: Look, onChoose: (Look) -> Unit) {
    val scroll = rememberLazyListState(initialFirstVisibleItemIndex = (chosen.ordinal - 1).coerceAtLeast(0))
    LazyRow(
        Modifier.fillMaxSize(),
        state = scroll,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
        verticalAlignment = Alignment.CenterVertically,
        contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 20.dp),
    ) {
        items(Look.entries) { look ->
            val sample = samples[look]
            Column(
                Modifier.width(96.dp).selectable(look == chosen, role = Role.RadioButton) { onChoose(look) },
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Box(Modifier.size(96.dp), contentAlignment = Alignment.Center) {
                    sample?.let { Image(it.asImageBitmap(), null, Modifier.size(84.dp)) }
                    if (look == chosen) Canvas(Modifier.size(88.dp)) { markerBox(Rect(Offset.Zero, size)) }
                }
                HandText(look.label, 24.dp, color = if (look == chosen) Hand.Yellow else Hand.White)
            }
        }
    }
}

@Composable
private fun Knobs(group: EditGroup, history: EditHistory) {
    LazyColumn(Modifier.fillMaxSize().padding(horizontal = 20.dp)) {
        items(Knob.entries.filter { it.group == group }) { knob ->
            KnobSlider(knob, history.now[knob], { total ->
                // The slider shows look and turn together; only the user's own part is stored.
                history.turn(knob, total - (history.now.look.knobs[knob] ?: 0f))
            }, history::turned)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun KnobSlider(knob: Knob, value: Float, onTurn: (Float) -> Unit, onDone: () -> Unit) {
    val amount = (value * 100).roundToInt()
    val turn by rememberUpdatedState(onTurn)
    Column(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth().padding(top = 6.dp)) {
            HandText(knob.label, 26.dp, Modifier.weight(1f))
            HandText(amount.toString(), 26.dp, color = if (amount == 0) Hand.Grey else Hand.Yellow)
        }
        Slider(
            value = value,
            onValueChange = { turn(if (kotlin.math.abs(it) < 0.03f) 0f else it) },
            onValueChangeFinished = onDone,
            valueRange = knob.least..1f,
            modifier = Modifier
                .fillMaxWidth()
                .height(48.dp)
                .semantics {
                    contentDescription = knob.label
                    stateDescription = amount.toString()
                },
            thumb = { Canvas(Modifier.size(26.dp)) { drawCircle(Hand.White) } },
            track = {
                Canvas(Modifier.fillMaxWidth().height(26.dp)) {
                    fun x(v: Float) = size.width * (v - knob.least) / (1f - knob.least)
                    val y = size.height / 2
                    drawLine(Hand.Grey.copy(alpha = 0.5f), Offset(0f, y), Offset(size.width, y), 2.dp.toPx(), StrokeCap.Round)
                    if (amount != 0) drawLine(Hand.Yellow, Offset(x(0f), y), Offset(x(value), y), 5.dp.toPx(), StrokeCap.Round)
                    if (knob.signed) drawLine(Hand.Grey, Offset(x(0f), y - 7.dp.toPx()), Offset(x(0f), y + 7.dp.toPx()), 2.dp.toPx())
                }
            },
        )
    }
}

@Composable
private fun Leave(onSave: () -> Unit, onThrowAway: () -> Unit, onStay: () -> Unit) {
    Box(
        Modifier
            .fillMaxSize()
            .background(Hand.Night.copy(alpha = 0.7f))
            .pointerInput(Unit) { awaitEachGesture { awaitFirstDown().consume(); if (waitForUpOrCancellation() != null) onStay() } },
        contentAlignment = Alignment.BottomCenter,
    ) {
        Column(Modifier.fillMaxWidth().background(Hand.Night).padding(24.dp)) {
            HandText("Keep your changes?", 44.dp, Modifier.padding(bottom = 16.dp), maxLines = 2)
            MarkedButton("Save them", onSave)
            HandButton("Throw them away", onThrowAway, Modifier.fillMaxWidth().padding(top = 8.dp), size = 30.dp, align = Alignment.Center)
        }
    }
}

private fun forScreen(file: File): Bitmap {
    val photo = TakenPhoto.read(file) ?: throw java.io.IOException("not a photo")
    val small = photo.small(SCREEN_SIDE * 3 / 4)
    val shrink = SCREEN_SIDE / max(small.width, small.height).toFloat()
    if (shrink >= 1f) return small
    return Bitmap.createScaledBitmap(small, (small.width * shrink).roundToInt(), (small.height * shrink).roundToInt(), true)
}

private fun square(picture: Bitmap): Bitmap {
    val side = minOf(picture.width, picture.height)
    val middle = Bitmap.createBitmap(picture, (picture.width - side) / 2, (picture.height - side) / 2, side, side)
    return Bitmap.createScaledBitmap(middle, THUMB_SIDE, THUMB_SIDE, true)
}
