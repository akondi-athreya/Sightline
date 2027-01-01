package app.sightline.feature_camera

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import kotlin.math.abs
import kotlin.math.max

/** What a finger can do on the camera picture. Everything is in pixels of the preview area. */
internal interface BoxTouch {
    /** The box on screen now, or null. */
    val box: Rect?

    /** True when the box may be dragged bigger or smaller. */
    val resizable: Boolean

    fun tapped(at: Offset)
    fun resizeStarted()
    fun resized(to: Rect)
    fun resizeEnded()

    /** Two fingers spread by [factor] since the last call. */
    fun pinched(factor: Float)
}

internal enum class Corner(val right: Boolean, val bottom: Boolean) {
    TOP_LEFT(false, false), TOP_RIGHT(true, false), BOTTOM_LEFT(false, true), BOTTOM_RIGHT(true, true);

    fun of(box: Rect) = Offset(if (right) box.right else box.left, if (bottom) box.bottom else box.top)

    /**
     * [box] with this corner pulled to [finger]: the opposite corner stays, and so does the shape,
     * because the shape is a real photo shape. The width stays between [least] and [most].
     */
    fun pulled(box: Rect, finger: Offset, least: Float, most: Float): Rect {
        val x = if (right) box.left else box.right
        val y = if (bottom) box.top else box.bottom
        val ratio = box.width / box.height
        val width = max(
            if (right) finger.x - x else x - finger.x,
            (if (bottom) finger.y - y else y - finger.y) * ratio,
        ).coerceIn(least, max(least, most))
        val height = width / ratio
        val left = if (right) x else x - width
        val top = if (bottom) y else y - height
        return Rect(left, top, left + width, top + height)
    }

    companion object {
        /** The corner of [box] within [reach] of [finger], the nearest if there are two. */
        fun near(box: Rect, finger: Offset, reach: Float): Corner? =
            entries.map { it to (it.of(box) - finger).getDistance() }.filter { it.second <= reach }.minByOrNull { it.second }?.first
    }
}

/** Tap, pinch to zoom, and drag a corner of the box. */
internal fun Modifier.boxTouch(touch: BoxTouch): Modifier = pointerInput(touch) {
    val reach = 36.dp.toPx()
    awaitEachGesture {
        val down = awaitFirstDown()
        val start = touch.box
        val corner = if (start != null && touch.resizable) Corner.near(start, down.position, reach) else null
        var offset = Offset.Zero
        var moved = false
        var pinching = false
        var resizing = false
        if (corner != null) {
            offset = corner.of(start!!) - down.position
            resizing = true
            touch.resizeStarted()
        }
        try {
            while (true) {
                val event = awaitPointerEvent()
                val fingers = event.changes.filter { it.pressed }
                if (fingers.isEmpty()) break
                if (fingers.size >= 2 && !resizing) {
                    pinching = true
                    val factor = event.calculateZoom()
                    if (factor.isFinite() && abs(factor - 1f) > 1e-4f) touch.pinched(factor)
                    event.changes.forEach { it.consume() }
                } else {
                    val finger = fingers.first()
                    if ((finger.position - down.position).getDistance() > viewConfiguration.touchSlop) moved = true
                    val box = touch.box
                    if (resizing && moved && box != null) {
                        // The box follows the scene while it is held, so always start from where it is now.
                        touch.resized(corner!!.pulled(box, finger.position + offset, size.width * 0.3f, size.width * 1.3f))
                        finger.consume()
                    }
                }
            }
        } finally {
            if (resizing) touch.resizeEnded()
        }
        if (!moved && !pinching) touch.tapped(down.position)
    }
}
