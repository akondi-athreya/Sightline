package app.sightline.feature_library

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.toSize

/** How close the user looks at one photo, and at which part: pinch, or tap twice. */
@Stable
internal class CloserLook {
    var scale: Float by mutableFloatStateOf(1f)
        private set

    /** How far the photo is pushed from the middle, in pixels. */
    var moved: Offset by mutableStateOf(Offset.Zero)
        private set

    var area: Size = Size.Zero

    val isClose: Boolean get() = scale > 1.01f

    /** The place under the fingers stays under them. */
    fun change(by: Float, around: Offset, pan: Offset) {
        val next = (scale * by).coerceIn(1f, CLOSEST)
        val from = around - Offset(area.width / 2, area.height / 2)
        val free = from - (from - moved) * (next / scale) + pan
        scale = next
        // The photo's edge never comes further in than the edge of its place.
        val x = area.width * (next - 1) / 2
        val y = area.height * (next - 1) / 2
        moved = Offset(free.x.coerceIn(-x, x), free.y.coerceIn(-y, y))
    }

    fun toggle(at: Offset) = if (isClose) reset() else change(TWO_TAPS, at, Offset.Zero)

    fun reset() {
        scale = 1f
        moved = Offset.Zero
    }

    private companion object {
        const val CLOSEST = 6f
        const val TWO_TAPS = 2.5f
    }
}

internal fun Modifier.closerLook(look: CloserLook, enabled: Boolean): Modifier = this
    .clipToBounds()
    .onSizeChanged { look.area = it.toSize() }
    .pointerInput(look, enabled) { if (enabled) detectTapGestures(onDoubleTap = look::toggle) }
    .pointerInput(look, enabled) {
        if (!enabled) return@pointerInput
        awaitEachGesture {
            awaitFirstDown(requireUnconsumed = false)
            do {
                val event = awaitPointerEvent()
                // One finger on a whole photo belongs to the swipe to the next one.
                if (event.changes.count { it.pressed } >= 2 || look.isClose) {
                    val pan = event.calculatePan()
                    val zoom = event.calculateZoom()
                    if (pan != Offset.Zero || zoom != 1f) {
                        look.change(zoom, event.calculateCentroid(useCurrent = false), pan)
                        event.changes.forEach { it.consume() }
                    }
                }
            } while (event.changes.any { it.pressed })
        }
    }
    .graphicsLayer {
        scaleX = look.scale
        scaleY = look.scale
        translationX = look.moved.x
        translationY = look.moved.y
    }
