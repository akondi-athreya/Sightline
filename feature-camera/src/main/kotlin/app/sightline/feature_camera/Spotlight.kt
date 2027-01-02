package app.sightline.feature_camera

import android.os.Build
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.lerp
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.ClipOp
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.unit.dp
import app.sightline.coach.detect.DetectRect
import app.sightline.coach.loop.Cue
import app.sightline.coach.loop.LoopPhase
import app.sightline.coach.loop.LoopState
import app.sightline.core_ui.hand.Hand
import app.sightline.core_ui.hand.Marker.cornerMarks
import app.sightline.core_ui.hand.Marker.markerBox
import app.sightline.trace.Trace

/** A box on screen in pixels, from a box in 0..1 of the preview area. */
internal fun DetectRect.onScreen(size: Size): Rect =
    Rect(left * size.width, top * size.height, right * size.width, bottom * size.height)

/**
 * The spotlight: everything grey except the chosen photo, with a marker box around it and white
 * corners where it has to go. Drawn over the preview only, so none of it can reach a saved photo.
 *
 * @param box the chosen photo in 0..1 of this area, read while drawing so a moving box costs no
 *   recomposition.
 */
@Composable
internal fun Spotlight(loop: State<LoopState>, box: () -> DetectRect?, grid: Boolean, modifier: Modifier = Modifier) {
    val state = loop.value
    val shown = state.box != null
    val gotIt = state.cue == Cue.GOT_IT

    val grey by animateFloatAsState(if (shown) 1f else 0f, tween(if (shown) 350 else 650), label = "grey")
    // The rest darkens only once the colour has arrived.
    val shade by animateFloatAsState(if (gotIt) 0.5f else 0f, tween(350, delayMillis = if (gotIt) 200 else 0), label = "shade")
    val corners by animateFloatAsState(if (state.phase == LoopPhase.GUIDING) 1f else 0f, tween(250), label = "corners")

    // At the photo the colour runs from the box over the whole screen, and it stays until the next box.
    val floods = remember { booleanArrayOf(false) }
    when (state.phase) {
        LoopPhase.CAPTURING -> floods[0] = shown
        LoopPhase.GUIDING, LoopPhase.LOCKED -> floods[0] = false
        else -> Unit
    }
    val flood by animateFloatAsState(if (floods[0]) 1f else 0f, if (floods[0]) tween(FLOOD_MS) else snap(), label = "flood")

    val ink = remember { Animatable(1f) }
    LaunchedEffect(state.boxId) {
        if (state.boxId == 0) return@LaunchedEffect
        ink.snapTo(0f)
        ink.animateTo(1f, tween(750))
    }

    // The box stays up under "Got it!", when the loop has already let go of it.
    val last = remember { arrayOfNulls<DetectRect>(1) }
    val greyWorks = rememberGreyWorks(shown)

    Canvas(modifier) {
        if (grid) thirds()
        val current = box()
        // A photo from the shutter is of everything, so an old box must not come back with "Got it!".
        val whole = state.phase == LoopPhase.CAPTURING && current == null
        if (current != null) last[0] = current else if (whole || (!gotIt && shade <= 0f && grey <= 0f)) last[0] = null
        val at = (current ?: last[0])?.onScreen(size) ?: return@Canvas
        val drawn = ink.value

        val coloured = lerp(at, Rect(Offset.Zero, size), flood)
        clipRect(coloured.left, coloured.top, coloured.right, coloured.bottom, ClipOp.Difference) { dim(grey, greyWorks) }
        if (drawn < 1f) clipRect(at.left, at.top, at.right, at.bottom) { dim(grey * (1f - drawn), greyWorks) }
        if (shade > 0f) clipRect(at.left, at.top, at.right, at.bottom, ClipOp.Difference) {
            drawRect(Color.Black.copy(alpha = shade))
        }

        if (corners > 0f) {
            val target = Rect(Offset((size.width - at.width) / 2f, (size.height - at.height) / 2f), at.size)
            cornerMarks(target, corners)
        }
        if (current != null || gotIt || shade > 0f) markerBox(at, drawn)
    }
}

private const val FLOOD_MS = 450

private fun DrawScope.dim(amount: Float, grey: Boolean) {
    if (amount <= 0f) return
    if (grey) {
        // A colourless source takes the colour out of whatever is under it.
        drawRect(Color.Gray.copy(alpha = amount), blendMode = BlendMode.Saturation)
        drawRect(Color.Black.copy(alpha = 0.4f * amount))
    } else {
        drawRect(Color.Black.copy(alpha = 0.62f * amount))
    }
}

private fun DrawScope.thirds() {
    val line = Hand.White.copy(alpha = 0.4f)
    for (part in 1..2) {
        val x = size.width * part / 3f
        val y = size.height * part / 3f
        drawLine(line, Offset(x, 0f), Offset(x, size.height), 1.dp.toPx())
        drawLine(line, Offset(0f, y), Offset(size.width, y), 1.dp.toPx())
    }
}

/**
 * Whether this phone can take the colour out of a live picture without stuttering. Checked once:
 * the pace with the grey on is compared with the pace without it. A phone that can't keep up gets
 * a darker surrounding instead, which looks nearly the same and costs nothing.
 */
@Composable
private fun rememberGreyWorks(grey: Boolean): Boolean {
    var works by remember { mutableStateOf(GreySpeed.works) }
    LaunchedEffect(grey) {
        if (!GreySpeed.works || (if (grey) GreySpeed.withGrey else GreySpeed.without) != null) return@LaunchedEffect
        // Let the first drawing and the fade settle.
        repeat(20) { withFrameNanos { } }
        val times = LongArray(46)
        for (i in times.indices) times[i] = withFrameNanos { it }
        val typical = (1 until times.size).map { times[it] - times[it - 1] }.sorted()[35] / 1e6f
        GreySpeed.measured(grey, typical)
        works = GreySpeed.works
    }
    return works
}

internal object GreySpeed {
    var works = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
        private set

    /** Milliseconds per screen frame, three out of four are at least this fast. */
    var withGrey: Float? = null
        private set
    var without: Float? = null
        private set

    fun measured(grey: Boolean, ms: Float) {
        if (grey) withGrey = ms else without = ms
        val slow = withGrey ?: return
        works = works && !tooSlow(slow, without)
        Trace.info(Trace.AREA_UI, "grey.speed", "with=" + slow + "ms without=" + without + "ms keep=" + works)
    }

    /** Slower than 40 a second, and the grey is to blame. */
    fun tooSlow(withGrey: Float, without: Float?): Boolean = withGrey > 25f && withGrey > 1.4f * (without ?: 16.7f)
}
