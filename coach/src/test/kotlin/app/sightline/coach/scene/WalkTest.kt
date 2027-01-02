package app.sightline.coach.scene

import app.sightline.coach.detect.DetectRect
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sin

/** A subject that stands well in front of a wall, so the two grow at different speeds for someone who walks up to it. */
class Walkway(private val seed: Int) {
    private val near = 4f
    private val far = 12f

    private val wall = Wall(seed)
    private val front = Wall(seed + 100)

    /** The picture after walking [walked] metres, and where the subject is in it. */
    fun seen(walked: Float, sway: Float): Pair<ScenePicture, DetectRect> {
        val back = wall.look(450f + sway * near / far, 450f, 400f * (far - walked) / far, 0f, 1f).image
        val scale = near / (near - walked)
        val w = back.width
        val h = back.height
        val front = front.look(450f + sway, 450f, 400f / scale, 0f, 1f).image
        val half = 0.14f * scale
        val cx = 0.5f - sway / 400f * scale
        val box = DetectRect(cx - half, 0.5f - half * 1.2f, cx + half, 0.5f + half * 1.2f)
        val pixels = back.pixels.copyOf()
        for (y in 0 until h) for (x in 0 until w) {
            if ((x + 0.5f) / w in box.left..box.right && (y + 0.5f) / h in box.top..box.bottom) pixels[y * w + x] = front.pixels[y * w + x]
        }
        return ScenePicture(GrayImage(w, h, pixels)) to box
    }
}

class WalkTest {
    private fun worst(seed: Int, subject: Boolean): Float {
        val tracker = SceneTracker()
        val way = Walkway(seed)
        val (first, box) = way.seen(0f, 0f)
        tracker.begin(first, 1f, subject = box.takeIf { subject })
        var worst = 0f
        // 2.4 m in four seconds.
        for (i in 1..120) {
            val (picture, truth) = way.seen(2.4f * i / 120, 6f * sin(i * 0.2f))
            val shift = tracker.update(picture, 1f) ?: return 9f
            val at = shift.map(box, picture.image.width, picture.image.height)
            worst = max(worst, max(abs(at.width / truth.width - 1f), abs(at.cx - truth.cx) / truth.width))
        }
        return worst
    }

    @Test
    fun `the box stays on the subject while walking to it, 10 of 10`() {
        val off = (0 until 10).map { worst(it, subject = true) }
        println("WALK " + off)
        assertTrue(off.toString(), off.all { it < 0.1f })
    }
}
