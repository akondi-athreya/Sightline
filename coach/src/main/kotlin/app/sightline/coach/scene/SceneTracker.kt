package app.sightline.coach.scene

import app.sightline.coach.detect.DetectRect
import kotlin.math.abs

/**
 * Remembers one view of a scene and says, frame after frame, where that view has gone.
 *
 * Each frame is matched to the remembered view itself, not to the frame before it, so errors do
 * not pile up. When the phone has panned so far that little of that view is left, a newer frame
 * with a known position stands in for it.
 */
class SceneTracker {

    private class Key(val picture: ScenePicture, val fromStart: SceneShift)

    private var start: Key? = null
    private var key: Key? = null
    private var last: SceneShift = SceneShift.NONE
    private var lastZoom = 1f
    private var misses = 0

    /** Zoom the camera has reported but the picture has not shown yet. */
    private var pendingZoom = 1f

    /** Where the motion sensor alone says the view has gone, and how far it has travelled. */
    private var sensedTotal = SceneShift.NONE
    private var travel = 0f

    /** What to follow when the user walks towards it; null follows the scene as a whole. */
    private var subject: DetectRect? = null

    /** Where the remembered view is now, or null while it cannot be seen. */
    var shift: SceneShift? = null
        private set

    val isActive: Boolean get() = start != null

    /**
     * @param anywhere true when the first frame may already be far from [picture].
     * @param subject the part of [picture] to hold on to while the user walks towards it.
     */
    fun begin(picture: ScenePicture, zoom: Float, anywhere: Boolean = false, subject: DetectRect? = null) {
        this.subject = subject
        val first = Key(if (subject == null) picture else picture.of(subject), SceneShift.NONE)
        start = first
        key = first
        last = SceneShift.NONE
        lastZoom = zoom
        misses = if (anywhere) 1 else 0
        pendingZoom = 1f
        sensedTotal = SceneShift.NONE
        travel = 0f
        shift = SceneShift.NONE
    }

    fun clear() {
        start = null
        key = null
        shift = null
    }

    /**
     * @param zoom the lens zoom the camera reports now; the picture may lag a few frames behind.
     * @param sensed how far the picture should have moved since the last frame by the phone's motion
     *   sensor, or null without one. It bridges blur and plain walls, where pictures alone say nothing.
     */
    fun update(picture: ScenePicture, zoom: Float, sensed: SceneShift? = null): SceneShift? {
        val first = start ?: return null
        val from = key ?: first
        val step = zoom / lastZoom
        // While the lens moves the report and the picture disagree, so try in-between zooms too.
        if (sensed != null) {
            last = last.then(sensed)
            sensedTotal = sensedTotal.zoomed(step).then(sensed)
            travel += maxOf(abs(sensed.tx), abs(sensed.ty))
        }
        val slack = SENSED_SLACK + travel * SENSED_ERROR
        val sensedFromKey = if (sensed == null) null else from.fromStart.inverse().then(sensedTotal)
        val guess = from.fromStart.inverse().then(last)
        val expected = pendingZoom * step
        pendingZoom = expected
        val scales = if (abs(expected - 1f) < 0.02f) SceneMatcher.ONE
        else floatArrayOf(1f, expected, (1f + expected) / 2f)
        lastZoom = zoom

        var found = SceneMatcher.match(
            from.picture, picture, guess, reach = if (misses == 0) 0.15f else 0.6f, scales = scales,
            sensed = sensedFromKey, slack = slack,
        )
        if (found?.isReliable != true && from !== first) {
            found = SceneMatcher.match(first.picture, picture, last, reach = 0.6f, scales = scales,
                sensed = sensedTotal.takeIf { sensed != null }, slack = slack)
                ?.takeIf { it.isReliable }
            if (found != null) {
                key = first
                return accept(found.shift, picture, found)
            }
        }
        if (found?.isReliable != true) {
            misses++
            last = last.zoomed(pendingZoom)
            pendingZoom = 1f
            shift = if (sensed != null && misses <= MAX_SENSED_FRAMES) last else null
            return shift
        }
        return accept(from.fromStart.then(found.shift), picture, found)
    }

    private fun accept(total: SceneShift, picture: ScenePicture, match: SceneMatch): SceneShift {
        pendingZoom *= last.scale / total.scale
        if (abs(pendingZoom - 1f) < 0.03f) pendingZoom = 1f
        last = total
        misses = 0
        shift = total
        // Walking moves the scene without turning the phone, so let the sensor's view follow slowly.
        sensedTotal = sensedTotal.copy(
            tx = sensedTotal.tx + (total.tx - sensedTotal.tx) * FOLLOW,
            ty = sensedTotal.ty + (total.ty - sensedTotal.ty) * FOLLOW,
        )
        travel *= 1f - FOLLOW
        val current = key
        if (current != null && match.agreement > 0.5f && match.support >= if (subject == null) 14 else 9) {
            val local = match.shift
            val far = abs(local.tx) > picture.image.width * NEW_KEY_AT ||
                abs(local.ty) > picture.image.height * NEW_KEY_AT ||
                local.scale > 1.35f || local.scale < 0.74f
            // Near things change their look sooner than a wall does, so stay closer to what was seen last.
            val near = subject
            if (near == null) {
                if (far) key = Key(picture, total)
            } else if (far || local.scale > 1.15f || local.scale < 0.87f) {
                key = Key(picture.of(total.map(near, picture.image.width, picture.image.height)), total)
            }
        }
        return total
    }

    private companion object {
        const val NEW_KEY_AT = 0.3f
        const val SENSED_SLACK = 6f
        const val SENSED_ERROR = 0.1f
        const val FOLLOW = 0.02f

        /** Drift of a phone gyroscope stays small for about this long, 2.5 s at 30 frames a second. */
        const val MAX_SENSED_FRAMES = 75
    }
}
