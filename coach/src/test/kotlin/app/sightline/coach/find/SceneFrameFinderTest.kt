package app.sightline.coach.find

import app.sightline.coach.ViewMapping
import app.sightline.coach.detect.DetectRect
import app.sightline.coach.loop.FindRequest
import app.sightline.coach.loop.FrameShape
import app.sightline.coach.loop.SceneView
import app.sightline.coach.scene.GrayImage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SceneFrameFinderTest {
    private val visible = ViewMapping(3f / 4f, 0.5f).visible

    private fun scene(person: DetectRect?) = object : SceneView {
        override val gray = GrayImage(96, 128, FloatArray(96 * 128) { 100f })
        override val subject = person
    }

    @Test
    fun `every box is a real photo shape inside the picture`() {
        for (shape in FrameShape.entries) {
            val boxes = FrameCandidates.all(FindRequest(visible, shape), 0.75f)
            assertTrue(boxes.size in 20..120)
            for (box in boxes) {
                assertEquals(shape.label, shape.ratio, box.width * 0.75f / box.height, 0.002f)
                assertTrue("$box", box.isValid())
            }
        }
    }

    @Test
    fun `a person is kept whole with air above the head`() {
        for (x in listOf(0.3f, 0.45f, 0.6f)) {
            val person = DetectRect(x - 0.1f, 0.30f, x + 0.1f, 0.75f)
            val box = SceneFrameFinder().find(scene(person), FindRequest(visible, null))!!
            assertTrue("$box", box.left <= person.left && box.right >= person.right)
            assertTrue("$box", box.top < person.top - 0.01f && box.bottom >= person.bottom)
        }
    }

    @Test
    fun `held sideways the photo is wide and the person still whole and upright`() {
        for (turns in listOf(1, 3)) for (x in listOf(0.35f, 0.5f, 0.65f)) {
            // Seen upright: a wide picture, someone standing in it.
            val person = DetectRect(x - 0.05f, 0.35f, x + 0.05f, 0.7f)
            val lying = object : SceneView {
                override val gray = GrayImage(128, 96, FloatArray(96 * 128) { 100f })
                override val subject = person
                override val turns = turns
            }
            val box = SceneFrameFinder().find(lying, FindRequest(visible, FrameShape.THREE_FOUR))!!
            val seen = box.rotatedQuarterTurns(turns)
            assertEquals("wide as seen", 4f / 3f, seen.width * 4f / 3f / seen.height, 0.005f)
            assertTrue("$seen", seen.left <= person.left && seen.right >= person.right)
            assertTrue("$seen", seen.top < person.top && seen.bottom >= person.bottom)
        }
    }

    @Test
    fun `the model picks in a scene without people`() {
        val wanted = DetectRect(0.5f, 0.5f, 1f, 1f)
        val ranker = CropRanker { _, boxes -> FloatArray(boxes.size) { -kotlin.math.abs(boxes[it].cx - wanted.cx) } }
        val box = SceneFrameFinder(ranker).find(scene(null), FindRequest(visible, FrameShape.SQUARE))!!
        assertTrue("$box", box.cx > 0.6f)
    }

    @Test
    fun `a dull scene gets no box, unless someone is in it or the user asks`() {
        val ranker = CropRanker { _, boxes -> FloatArray(boxes.size) { 1f } }
        fun find(rating: Float?, person: DetectRect?, asked: Boolean) =
            SceneFrameFinder(ranker) { rating }.find(scene(person), FindRequest(visible, null, asked))
        assertNull(find(4.03f, null, false))
        assertNotNull(find(4.03f, null, true))
        assertNotNull(find(4.03f, DetectRect(0.4f, 0.3f, 0.6f, 0.75f), false))
        assertNotNull(find(4.5f, null, false))
        assertNotNull("without the judge every scene counts", find(null, null, false))
    }

    @Test
    fun `a person seen everywhere doesn't overrule the model`() {
        val ranker = CropRanker { _, boxes -> FloatArray(boxes.size) { -kotlin.math.abs(boxes[it].cx - 0.75f) } }
        val request = FindRequest(visible, FrameShape.SQUARE)
        val without = SceneFrameFinder(ranker).find(scene(null), request)
        assertEquals(without, SceneFrameFinder(ranker).find(scene(DetectRect(0f, 0f, 1f, 1f)), request))
    }

    @Test
    fun `a poor scene gets no box`() {
        val poor = CropRanker { _, boxes -> FloatArray(boxes.size) { -2f } }
        assertNull(SceneFrameFinder(poor).find(scene(null), FindRequest(visible, null)))
        assertNull("nothing to go on", SceneFrameFinder().find(scene(null), FindRequest(visible, null)))
    }

    @Test
    fun `a broken model leaves the person rules working`() {
        val broken = CropRanker { _, _ -> error("no model") }
        val person = DetectRect(0.4f, 0.3f, 0.6f, 0.8f)
        assertNotNull(SceneFrameFinder(broken).find(scene(person), FindRequest(visible, null)))
    }
}
