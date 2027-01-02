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

/** Why there is no circle: [line] is for the user, the name for the log. */
internal enum class NoSpot(val line: String) {
    NO_SENSOR("This phone can't measure the ground"),
    NO_LENS("This phone can't measure the ground"),
    SELFIE("Only with the back camera"),
    SIDEWAYS("Hold the phone upright for this"),
    TRAFFIC("Traffic here. Better stay where you are"),
    NOTHING_KNOWN("Tap where it meets the ground"),
    CUT_OFF("Get all of it in the picture first"),
    NOT_FLOOR("Tap lower, on the ground"),
    TOO_FAR("Too far away. Come closer first"),
    NEAR("You are close enough already"),
    ODD_HEIGHT("Can't see where it meets the ground"),
}

/** All those lines, for a test on a phone. */
object StandLines {
    val all: List<String> = NoSpot.entries.map { it.line }
}

/** Somewhere to walk to: what stands there and the photo to take of it. */
internal class Goal(val subject: DetectRect, val photo: DetectRect, val fit: Float)

/**
 * Works out where to stand, from how the phone is tilted and where the subject touches the floor. It
 * only speaks up when it can be sure enough: a known thing that stands on a floor, seen down to its
 * feet, believably tall, not too far, and no traffic around. Somebody who asks can also tap the ground
 * under anything else, a tree or a pot; then only the height stays unchecked.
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

    /** Why the latest question had no answer; null when it had one. */
    var why: NoSpot? = null
        private set

    fun clear() {
        feet = null
        goal = 0f
    }

    private fun no(why: NoSpot): Nothing? {
        this.why = why
        return null
    }

    /** How far from it to end up, when that is a walk worth making. */
    private fun goalFor(ray: Vec, up: Vec, fit: Float): Pair<Float, Float>? {
        val spot = when (val answer = Floor.spot(ray, up, 1f / fit)) {
            is Floor.Answer.Spot -> answer
            Floor.Answer.NotFloor -> return no(NoSpot.NOT_FLOOR)
            is Floor.Answer.TooFar -> return no(NoSpot.TOO_FAR)
        }
        val goal = maxOf(spot.distance / fit, CLOSEST_M)
        if (spot.distance < NEAREST_M || spot.distance - goal < Floor.STEP_M) return no(NoSpot.NEAR)
        return spot.distance to goal
    }

    /** The distance to end up at from [thing], if the whole of it stands on a floor that can be seen. */
    private fun goalFor(thing: Found, fit: Float, hold: Hold, focal: Float): Float? {
        if (thing.box.bottom > LOWEST || thing.box.top < 1f - LOWEST) return no(NoSpot.CUT_OFF)
        if (fit <= 1f) return no(NoSpot.NEAR)
        val lens = lens(focal)
        val (distance, goal) = goalFor(ray(lens, thing.box.cx, thing.box.bottom), hold.up, fit) ?: return null
        // Someone cut off by a table seems to stand further away, and then to be a giant.
        if (tall(ray(lens, thing.box.cx, thing.box.top), hold.up, distance) !in TALL.getValue(thing.kind)) return no(NoSpot.ODD_HEIGHT)
        return goal
    }

    /**
     * The best known thing to walk up to, whatever the yellow box is around. Small in the picture, it
     * would fill a photo of [full] size from nearer by. Changes nothing until [start].
     */
    fun nearby(seen: List<Found>, hold: Hold, focal: Float, visible: DetectRect, full: Pair<Float, Float>, at: Pair<Float, Float>? = null): Goal? {
        why = null
        if (seen.any { it.kind in TRAFFIC }) return no(NoSpot.TRAFFIC)
        val known = seen.filter { it.kind in TALL && it.score >= SURE && it.box.cx in visible.left..visible.right }
            .filter { at == null || at.first in it.box.left - SLIP..it.box.right + SLIP && at.second in it.box.top..it.box.bottom + SLIP }
            .sortedByDescending { it.box.width * it.box.height }
        if (known.isEmpty()) return no(NoSpot.NOTHING_KNOWN)
        var first: NoSpot? = null
        for (thing in known) {
            val box = thing.box
            val fit = minOf(full.first / (box.width * ROOM_BESIDE), full.second / (box.height * ROOM_ABOVE))
            if (fit >= WORTH_WALKING && goalFor(thing, fit, hold, focal) != null) {
                why = null
                return Goal(box, photo(box.cx, box.bottom + box.height * ROOM_BELOW, full, fit), fit)
            }
            first = first ?: if (fit < WORTH_WALKING) NoSpot.NEAR else why
        }
        return no(first ?: NoSpot.NOTHING_KNOWN)
    }

    /** Never an answer, only whether [why] is traffic. */
    fun traffic(seen: List<Found>): Goal? = no(if (seen.any { it.kind in TRAFFIC }) NoSpot.TRAFFIC else NoSpot.NOTHING_KNOWN)

    /** Somebody tapped [x], [y]: the thing that stands there, or else the ground itself, to get twice as close to. */
    fun tapped(seen: List<Found>, x: Float, y: Float, hold: Hold, focal: Float, visible: DetectRect, full: Pair<Float, Float>): Goal? {
        nearby(seen, hold, focal, visible, full, x to y)?.let { return it }
        if (why == NoSpot.TRAFFIC) return null
        why = null
        goalFor(ray(lens(focal), x, y), hold.up, TWICE) ?: return null
        return Goal(DetectRect(x, y, x, y), photo(x, y + full.second / TWICE * 0.1f, full, TWICE), TWICE)
    }

    private fun photo(x: Float, bottom: Float, full: Pair<Float, Float>, fit: Float): DetectRect {
        val (w, h) = full.first / fit to full.second / fit
        return DetectRect(x - w / 2, bottom - h, x + w / 2, bottom)
    }

    /** From now on the circle leads to [to]. */
    fun start(to: Goal, hold: Hold, focal: Float) {
        clear()
        val ray = ray(lens(focal), to.subject.cx, to.subject.bottom)
        goal = goalFor(ray, hold.up, to.fit)?.second ?: return
        feet = hold.world(ray).unit()
    }

    /** The photo was made smaller or bigger on the way: it is [left] times closer from here. */
    fun aim(left: Float) {
        if (goal > 0f && distance > 0f) goal = maxOf(distance / left, CLOSEST_M)
    }

    /** What stands in [box], when [fit] times closer is worth walking; else null. */
    fun standing(seen: List<Found>, box: DetectRect, fit: Float, hold: Hold, focal: Float): DetectRect? {
        why = null
        if (seen.any { it.kind in TRAFFIC }) return no(NoSpot.TRAFFIC)
        val main = seen.filter { it.kind in TALL && it.score >= SURE && it.box.cx in box.left..box.right && it.box.cy in box.top..box.bottom }
            .maxByOrNull { it.box.width * it.box.height } ?: return no(NoSpot.NOTHING_KNOWN)
        val goal = goalFor(main, fit, hold, focal) ?: return null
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
        return Stand(ring, maxOf(1, (spot.walk / Floor.STEP_M).roundToInt()), middle == null || middle.second * aspect > visible.top + visible.height * CLEAR)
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

        /** Lower on the screen than this, the big button hides the circle. */
        const val CLEAR = 0.9f

        /** Less than this is as well done by zooming. */
        const val WORTH_WALKING = 1.5f

        /** How much closer to get to something only a finger pointed out. */
        const val TWICE = 2f

        /** A photo of a thing leaves this much room around it, in its own widths and heights. */
        const val ROOM_BESIDE = 1.35f
        const val ROOM_ABOVE = 1.25f
        const val ROOM_BELOW = 0.1f

        /** A finger lands this far beside what it means. */
        const val SLIP = 0.04f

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

/** What the camera says about the circle when there is none to show. */
@Composable
internal fun StandLine(line: String, modifier: Modifier = Modifier) =
    HandText(line, 30.dp, modifier.semantics { liveRegion = LiveRegionMode.Polite }, color = StandOrange, maxLines = 3)
