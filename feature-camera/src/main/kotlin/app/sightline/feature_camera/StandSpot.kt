package app.sightline.feature_camera

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.sightline.coach.ViewMapping
import app.sightline.coach.detect.DetectRect
import app.sightline.coach.detect.Found
import app.sightline.core_ui.hand.HandText
import kotlin.math.roundToInt

/**
 * The circle on the floor to stand in for a better photo.
 *
 * @property ring the circle in the upright picture, as shares of it; empty while it is behind the camera.
 * @property steps how many steps away it is.
 * @property isBelow it lies below what the screen shows.
 */
data class Stand(val ring: List<Pair<Float, Float>>, val steps: Int, val isBelow: Boolean)

/**
 * Works out where to stand, from how the phone is tilted and where the subject touches the floor. It
 * only speaks up when it can be sure enough: a known thing that stands on a floor, seen down to its
 * feet, believably tall, not too far, and no traffic around.
 *
 * Pictures are upright, of the back camera, [aspect] wide for their height; places in it are shares.
 */
internal class StandSpot(private val aspect: Float = LoopDriver.PICTURE_ASPECT) {
    /** Where the feet were last seen, in a world that stays still while the phone turns. */
    private var feet: Vec? = null
    private var goal = 0f

    var distance = 0f
        private set
    var walk = 0f
        private set

    fun clear() {
        feet = null
        goal = 0f
    }

    /** What stands in [box], when [fit] times closer is worth walking; else null. */
    fun standing(seen: List<Found>, box: DetectRect, fit: Float, hold: Hold, focal: Float): DetectRect? {
        if (fit <= 1f || seen.any { it.kind in TRAFFIC }) return null
        val main = seen.filter { it.kind in TALL && it.score >= SURE && it.box.cx in box.left..box.right && it.box.cy in box.top..box.bottom }
            .maxByOrNull { it.box.width * it.box.height } ?: return null
        if (main.box.bottom > LOWEST || main.box.top < 1f - LOWEST) return null
        val lens = lens(focal)
        val spot = Floor.spot(ray(lens, main.box.cx, main.box.bottom), hold.up, 1f / fit) as? Floor.Answer.Spot ?: return null
        if (spot.distance < NEAREST_M) return null
        // Someone cut off by a table seems to stand further away, and then to be a giant.
        if (tall(ray(lens, main.box.cx, main.box.top), hold.up, spot.distance) !in TALL.getValue(main.kind)) return null
        val goal = maxOf(spot.distance / fit, CLOSEST_M)
        if (spot.distance - goal < Floor.STEP_M) return null
        clear()
        this.goal = goal
        return main.box
    }

    /** The circle now. [subject] is the one from [standing] in this picture, or null while it can't be seen. */
    fun now(subject: DetectRect?, hold: Hold, focal: Float, visible: DetectRect): Stand? {
        if (goal == 0f) return null
        val lens = lens(focal)
        if (subject != null && subject.bottom <= LOWEST && subject.cx in 0f..1f) {
            val at = hold.world(ray(lens, subject.cx, subject.bottom)).unit()
            feet = feet?.let { (it + (at - it) * FOLLOW).unit() } ?: at
        }
        val spot = feet?.let { Floor.spot(hold.seen(it), hold.up, 1f, goal) } as? Floor.Answer.Spot ?: return null
        distance = spot.distance
        walk = spot.walk
        if (spot.walk < Floor.STEP_M / 2) return null
        val middle = lens.show(spot.middle)
        val ring = spot.ring.map { lens.show(it) }.takeIf { all -> all.all { it != null } }.orEmpty().filterNotNull().map { (x, y) -> x to y * aspect }
        return Stand(ring, maxOf(1, (spot.walk / Floor.STEP_M).roundToInt()), middle == null || middle.second * aspect > visible.bottom)
    }

    /** Lengths in picture widths. */
    private fun lens(focal: Float) = Lens(focal, 0.5f, 0.5f / aspect)

    private fun ray(lens: Lens, x: Float, y: Float) = lens.ray(x, y / aspect)

    /** How high above the floor something on [ray] is, [distance] away. */
    private fun tall(ray: Vec, up: Vec, distance: Float): Float {
        val rise = ray dot up
        val flat = (ray - up * rise).length
        return Floor.HELD_AT_M + distance * rise / flat.coerceAtLeast(0.01f)
    }

    private companion object {
        /** Lower than this, the feet may be cut off by the edge. */
        const val LOWEST = 0.975f
        const val SURE = 0.5f
        const val NEAREST_M = 1.5f
        const val CLOSEST_M = 1f

        /** The feet wobble a little from frame to frame; the circle shouldn't. */
        const val FOLLOW = 0.15f

        /** Things that stand on floors, and how tall they can seem, in metres. */
        val TALL = mapOf(
            "person" to 0.7f..2.3f, "dog" to 0.15f..1.2f, "horse" to 1f..2.8f, "cow" to 0.9f..2.3f, "sheep" to 0.4f..1.5f,
            "bicycle" to 0.6f..1.6f, "bench" to 0.35f..1.5f, "chair" to 0.4f..1.6f, "fire hydrant" to 0.3f..1.3f,
        )
        val TRAFFIC = setOf("car", "motorcycle", "bus", "train", "truck", "traffic light")
    }
}

internal val StandOrange = Color(0xFFFF8A1F)

/** Draws the circle into the area the preview fills. */
@Composable
internal fun StandCircle(stand: () -> Stand?, mapping: () -> ViewMapping, modifier: Modifier = Modifier) = Canvas(modifier) {
    val ring = stand()?.ring?.takeIf { it.size > 2 } ?: return@Canvas
    val map = mapping()
    val path = Path()
    ring.forEachIndexed { i, (x, y) ->
        val at = map.toView(DetectRect(x, y, x, y)).onScreen(size).topLeft
        if (i == 0) path.moveTo(at.x, at.y) else path.lineTo(at.x, at.y)
    }
    path.close()
    drawPath(path, StandOrange.copy(alpha = 0.35f))
    drawPath(path, Color.Black.copy(alpha = 0.4f), style = Stroke(7.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
    drawPath(path, StandOrange, style = Stroke(4.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
}

/** The line about the circle. Nobody should walk with their eyes on the phone alone. */
@Composable
internal fun StandWords(stand: Stand, modifier: Modifier = Modifier) = Column(modifier.semantics { liveRegion = LiveRegionMode.Polite }) {
    HandText("${stand.steps} step${if (stand.steps == 1) "" else "s"} to the circle", 30.dp, color = StandOrange, maxLines = 2)
    HandText(if (stand.isBelow) "Look around first. Tip the phone down" else "Look around first", 24.dp, maxLines = 2)
}
