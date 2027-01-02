package app.sightline.feature_camera

import androidx.compose.ui.geometry.Offset
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.log2
import kotlin.math.pow
import kotlin.math.sign

/** The zoom a camera is at, and how far it goes; 1 is the main lens, less is a wide one. */
internal data class ZoomNow(val now: Float, val min: Float, val max: Float) {
    val label get() = ZoomSteps.label(now)
}

/**
 * The sums behind the half circle around the shutter. The zoom of the moment is at the top; wider is
 * to the left and closer to the right. Angles are radians from the top, clockwise; lengths are dp.
 */
internal class ZoomArc(private val min: Float, max: Float, private val radius: Float) {
    private val max = maxOf(min, max)

    /** The numbers on the arc, which are also the places where a finger stays a moment. */
    val marks: List<Float> = buildList {
        if (min < 0.97f) add(min)
        for (mark in listOf(1f, 2f, 5f)) if (mark in min..this@ZoomArc.max) add(mark)
        val end = this@ZoomArc.max
        if (isEmpty() || log2(end / last()) > 0.3f) add(end)
    }

    /** How far the finger goes for so many doublings: a small way does a lot, and the end is always on the arc. */
    private fun way(doubles: Float) = if (doubles < 0.02f) 0f else (doubles * DP_TO_DOUBLE / radius).coerceIn(LEAST, MOST)

    fun leftOf(zoom: Float): Float = way(log2(zoom / min))

    fun rightOf(zoom: Float): Float = way(log2(max / zoom))

    /** Where [zoom] is on the arc while [top] is at the top. */
    fun angleOf(zoom: Float, top: Float): Float {
        val doubles = log2(zoom / top)
        val all = if (doubles < 0f) log2(top / min) else log2(max / top)
        if (all < 0.02f) return 0f
        return doubles / all * if (doubles < 0f) leftOf(top) else rightOf(top)
    }

    private fun zoomAt(angle: Float, top: Float): Float {
        val way = if (angle < 0f) leftOf(top) else rightOf(top)
        if (way <= 0f) return top
        val mark = marks.minByOrNull { abs(angleOf(it, top) - angle) }
        if (mark != null && abs(angleOf(mark, top) - angle) < (if (mark == 1f) 5f else 3f) * DEGREE) return mark
        val all = if (angle < 0f) log2(top / min) else log2(max / top)
        return (top * 2f.pow(angle / way * all)).coerceIn(min, max)
    }

    /** What a tap at [angle] asks for while the camera is at [now], or null for nothing there. */
    fun tapped(angle: Float, now: Float): Float? {
        if (abs(angle) > 12 * DEGREE) {
            marks.filter { !ZoomSteps.same(it, now) }
                .minByOrNull { abs(angleOf(it, now) - angle) }
                ?.takeIf { abs(angleOf(it, now) - angle) < 14 * DEGREE }
                ?.let { return it }
        }
        return if (abs(angle) < 24 * DEGREE) ZoomSteps.tapped(now, max) else null
    }

    /** One slide of a finger that began while the camera was at [from]. */
    inner class Slide(val from: Float) {
        private var at = 0f
        private var past = 0f
        var zoom = from
            private set

        /** Where the dot is: on the zoom, or a little past the end when the finger pulls there. */
        val angle: Float get() = (if (zoom in marks) angleOf(zoom, from) else at) + sign(past) * minOf(6 * DEGREE, abs(past) * 0.2f)

        /** The finger went from [a] to [b], both seen from the middle of the shutter. */
        fun move(a: Offset, b: Offset): Float {
            var turn = angleAt(b) - angleAt(a)
            if (turn > PI) turn -= 2 * PI.toFloat()
            if (turn < -PI) turn += 2 * PI.toFloat()
            // Along the arc, across it or straight to the side: people do all three. Close to the
            // middle a small move is a big turn, so it counts for less there.
            val round = turn * radius * minOf(1f, hypot(b.x, b.y) / (0.6f * radius))
            val aside = b.x - a.x
            val by = (if (abs(aside) > abs(round)) aside else round) / radius
            if (by * past < 0f) past = 0f
            val to = at + by
            at = to.coerceIn(-leftOf(from), rightOf(from))
            // What goes past the end is forgotten, so turning round answers at once.
            past += to - at
            zoom = zoomAt(at, from)
            return zoom
        }
    }

    companion object {
        const val DEGREE = (PI / 180).toFloat()

        /** So far for twice as big: 1x to 10x in a centimetre and a half. */
        const val DP_TO_DOUBLE = 28f
        private const val LEAST = 45 * DEGREE
        private const val MOST = 78 * DEGREE

        fun angleAt(seen: Offset): Float = atan2(seen.x, -seen.y)
    }
}
