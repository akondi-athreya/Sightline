package app.sightline.coach.find

import app.sightline.coach.detect.DetectRect
import app.sightline.coach.detect.Found
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SeveralFramesTest {
    /** Beautiful spots; a box is worth more the better it is centred on one. */
    private class Scene(val spots: List<Pair<Float, Float>>, val things: List<Found> = emptyList(), val firstLook: Float = 1f) : PhotoJudge {
        var looks = 0
        private fun value(b: DetectRect) = spots.maxOfOrNull { (x, y) -> SeveralFrames.GOOD + 1f - 5 * abs(b.cx - x) - 5 * abs(b.cy - y) } ?: -1f
        override fun things(photo: WholePhoto) = things
        override fun rate(photo: WholePhoto, boxes: List<DetectRect>) =
            Ratings(FloatArray(boxes.size), FloatArray(boxes.size) { value(boxes[it]) * firstLook })
        override fun worth(photo: WholePhoto, box: DetectRect): Float {
            looks++
            return value(box)
        }
    }

    private val photo = object : WholePhoto {
        override val aspect = 0.75f
        override fun colour(area: DetectRect, size: Int) = IntArray(size * size)
    }

    private fun Scene.find() = SeveralFrames(this).find(photo)

    @Test
    fun `each good spot gets a frame of its own`() {
        val found = Scene(listOf(0.25f to 0.25f, 0.75f to 0.3f, 0.5f to 0.78f)).find()
        assertTrue("$found", found.size >= 3)
        for ((x, y) in listOf(0.25f to 0.25f, 0.75f to 0.3f, 0.5f to 0.78f)) {
            assertTrue("$x $y in $found", found.any { abs(it.cx - x) < 0.15f && abs(it.cy - y) < 0.15f })
        }
    }

    @Test
    fun `a dull photo is just the one`() {
        assertEquals(emptyList<DetectRect>(), Scene(emptyList()).find())
    }

    @Test
    fun `the second look decides, and there are never more than twelve`() {
        // The first look likes everything the second turns down.
        val scene = Scene(emptyList(), firstLook = -1f)
        assertEquals(emptyList<DetectRect>(), scene.find())
        assertTrue("${scene.looks}", scene.looks in 1..12)
    }

    @Test
    fun `nobody is cut in half, but head and shoulders are fine`() {
        val person = Found("person", 0.9f, DetectRect(0.4f, 0.2f, 0.6f, 0.9f))
        assertTrue(SeveralFrames.harm(DetectRect(0.5f, 0.1f, 0.9f, 0.5f), listOf(person)) > 1f)
        assertEquals(0f, SeveralFrames.harm(DetectRect(0.3f, 0.15f, 0.7f, 0.6f), listOf(person)), 0f)
        val cat = Found("cat", 0.9f, person.box)
        assertTrue(SeveralFrames.harm(DetectRect(0.3f, 0.15f, 0.7f, 0.6f), listOf(cat)) > 1f)
        for (box in Scene(listOf(0.5f to 0.5f, 0.3f to 0.3f), listOf(cat)).find()) assertEquals(0f, SeveralFrames.harm(box, listOf(cat)), 0f)
    }

    @Test
    fun `boxes are real photo shapes that fit one run of the model per batch or two`() {
        for (aspect in listOf(0.75f, 4f / 3f)) {
            val boxes = SeveralFrames.boxes(aspect)
            assertTrue("${boxes.size}", boxes.size in 100..500)
            for (box in boxes) assertTrue("$box", box.isValid() && box.width * box.height <= 0.5f)
        }
    }
}
