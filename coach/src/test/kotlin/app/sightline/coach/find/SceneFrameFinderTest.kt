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

    private fun rated(worth: Float = 3f, framing: (DetectRect) -> Float) =
        CropRanker { _, boxes -> Ratings(FloatArray(boxes.size) { framing(boxes[it]) }, FloatArray(boxes.size) { worth }) }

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
        val ranker = rated { -10f * kotlin.math.abs(it.cx - wanted.cx) }
        val box = SceneFrameFinder(ranker).find(scene(null), FindRequest(visible, FrameShape.SQUARE))!!
        assertTrue("$box", box.cx > 0.6f)
    }

    @Test
    fun `the box stays on what the phone points at, also held sideways`() {
        // A branch in the middle that no detector knows, and open sky at the top that the model likes a bit more.
        for (turns in 0..3) {
            val held = object : SceneView {
                override val gray = if (turns % 2 == 0) GrayImage(96, 128, FloatArray(96 * 128)) else GrayImage(128, 96, FloatArray(96 * 128))
                override val subject: DetectRect? = null
                override val turns = turns
            }
            val box = SceneFrameFinder(rated { -2f * it.cy }).find(held, FindRequest(visible, null))!!
            assertTrue("$turns $box", kotlin.math.abs(box.cx - 0.5f) < 0.12f && kotlin.math.abs(box.cy - 0.5f) < 0.12f)
        }
    }

    /** The model likes big boxes, [bigger] says how much, and outlines [thing], given as the upright picture shows it. */
    private fun outlining(thing: DetectRect?, worth: Float = 3f, bigger: Float = 0.5f) = CropRanker { _, boxes ->
        val side = SubjectFit.SIDE
        val middle = FloatArray(side * side) {
            val x = (it % side + 0.5f) / side
            val y = (it / side + 0.5f) / side
            if (thing != null && x in thing.left..thing.right && y in thing.top..thing.bottom) 0.9f else 0.05f
        }
        Ratings(FloatArray(boxes.size) { bigger * boxes[it].width * boxes[it].height }, FloatArray(boxes.size) { worth }, middle)
    }

    @Test
    fun `the box comes close around what the phone points at, however it is held`() {
        for (turns in 0..3) for (shape in listOf(null, FrameShape.NINE_SIXTEEN)) {
            val held = object : SceneView {
                override val gray = if (turns % 2 == 0) GrayImage(96, 128, FloatArray(96 * 128)) else GrayImage(128, 96, FloatArray(96 * 128))
                override val subject: DetectRect? = null
                override val turns = turns
            }
            val branch = DetectRect(0.42f, 0.4f, 0.6f, 0.62f)
            val request = FindRequest(visible, shape)
            val wide = SceneFrameFinder(outlining(null)).find(held, request)!!
            val box = SceneFrameFinder(outlining(branch)).find(held, request)!!
            val seen = box.rotatedQuarterTurns(turns)
            assertTrue("$turns $seen", seen.left < branch.left && seen.right > branch.right && seen.top < branch.top && seen.bottom > branch.bottom)
            assertTrue("$turns $box in $wide", box.width * box.height < 0.7f * wide.width * wide.height)
            assertTrue("$box", box.isValid() && box.width >= FrameCandidates.MIN_WIDTH - 0.001f && box.height >= FrameCandidates.MIN_HEIGHT - 0.001f)
            assertTrue("$box", FrameShape.entries.any { kotlin.math.abs(box.width * 0.75f / box.height - it.ratio) < 0.002f })
        }
    }

    @Test
    fun `a thing at the edge doesn't pull the box in, and coming closer never brings a box to a dull scene`() {
        val request = FindRequest(visible, null)
        val wide = SceneFrameFinder(outlining(null)).find(scene(null), request)
        assertEquals(wide, SceneFrameFinder(outlining(DetectRect(0.7f, 0.05f, 0.95f, 0.15f))).find(scene(null), request))
        assertNull(SceneFrameFinder(outlining(DetectRect(0.4f, 0.4f, 0.6f, 0.6f), worth = 0f)).find(scene(null), request))
    }

    @Test
    fun `the box stays wide when the model finds the close one much worse`() {
        val request = FindRequest(visible, null)
        val branch = DetectRect(0.42f, 0.4f, 0.6f, 0.62f)
        fun find(thing: DetectRect?, bigger: Float) = SceneFrameFinder(outlining(thing, bigger = bigger)).find(scene(null), request)!!
        assertEquals(find(null, 20f), find(branch, 20f))
        assertTrue(find(null, 0.5f) != find(branch, 0.5f))
    }

    @Test
    fun `asking again after the close box brings another one`() {
        val finder = SceneFrameFinder(outlining(DetectRect(0.4f, 0.4f, 0.6f, 0.6f)))
        val first = finder.find(scene(null), FindRequest(visible, null, asked = true))!!
        val second = finder.find(scene(null), FindRequest(visible, null, asked = true, avoid = listOf(first)))!!
        assertTrue("$first $second", first != second && kotlin.math.abs(first.width * first.height - second.width * second.height) > 0.05f)
    }

    @Test
    fun `a dull view with a small thing in it gets a tighter box around the thing`() {
        val bottle = DetectRect(0.45f, 0.5f, 0.55f, 0.72f)
        fun with(things: List<DetectRect>) = object : SceneView {
            override val gray = GrayImage(96, 128, FloatArray(96 * 128) { 100f })
            override val subject: DetectRect? = null
            override val subjects = things
        }
        // The model likes big boxes best and finds every box a bit plain.
        val ranker = CropRanker { _, boxes ->
            Ratings(FloatArray(boxes.size) { 20f * boxes[it].width }, FloatArray(boxes.size) { SceneFrameFinder.WORTH_A_PHOTO - 0.1f })
        }
        val request = FindRequest(visible, FrameShape.THREE_FOUR)
        val box = SceneFrameFinder(ranker).find(with(listOf(bottle)), request)!!
        assertTrue("$box", box.left <= 0.46f && box.right >= 0.54f && box.top <= 0.52f && box.bottom >= 0.7f)
        assertTrue("$box", bottle.width * bottle.height >= 0.1f * box.width * box.height)
        assertNull("nothing in it", SceneFrameFinder(ranker).find(with(emptyList()), request))
    }

    @Test
    fun `a dull scene gets no box, unless someone is in it or the user asks`() {
        fun find(worth: Float, person: DetectRect?, asked: Boolean) =
            SceneFrameFinder(rated(worth) { 1f }).find(scene(person), FindRequest(visible, null, asked))
        val someone = DetectRect(0.4f, 0.3f, 0.6f, 0.75f)
        val dull = SceneFrameFinder.WORTH_A_PHOTO - 0.05f
        assertNull(find(dull, null, false))
        assertNotNull(find(dull, null, true))
        assertNotNull(find(dull, someone, false))
        assertNull("a wall the person model mistook for someone", find(SceneFrameFinder.WORTH_WITH_A_PERSON - 0.05f, someone, false))
        assertNotNull(find(SceneFrameFinder.WORTH_A_PHOTO + 0.05f, null, false))
    }

    @Test
    fun `asking again brings another box until there is nothing else`() {
        val finder = SceneFrameFinder(rated { -kotlin.math.abs(it.cx - 0.5f) })
        val seen = ArrayList<DetectRect>()
        repeat(3) {
            val box = finder.find(scene(null), FindRequest(visible, null, asked = true, avoid = seen))!!
            for (old in seen) {
                val w = minOf(old.right, box.right) - maxOf(old.left, box.left)
                val h = minOf(old.bottom, box.bottom) - maxOf(old.top, box.top)
                val shared = maxOf(0f, w) * maxOf(0f, h)
                assertTrue("$old $box", shared / (old.width * old.height + box.width * box.height - shared) < 0.56f)
            }
            seen += box
        }
        val everything = FrameCandidates.all(FindRequest(visible, null), 0.75f)
        assertNotNull(finder.find(scene(null), FindRequest(visible, null, asked = true, avoid = everything)))
    }

    @Test
    fun `the main thing stays whole when the model doesn't mind`() {
        val cup = DetectRect(0.62f, 0.55f, 0.8f, 0.75f)
        val withCup = object : SceneView {
            override val gray = scene(null).gray
            override val subject: DetectRect? = null
            override val thing = cup
        }
        val box = SceneFrameFinder(rated { 0f }).find(withCup, FindRequest(visible, null))!!
        assertTrue("$box", box.left <= cup.left && box.right >= cup.right && box.top <= cup.top && box.bottom >= cup.bottom)
    }

    @Test
    fun `a clear subject may be a little plain, a bare wall may not`() {
        fun find(worth: Float, things: List<DetectRect>) = SceneFrameFinder(rated(worth) { 0f }).find(
            object : SceneView {
                override val gray = scene(null).gray
                override val subject: DetectRect? = null
                override val subjects = things
            },
            FindRequest(visible, null),
        )
        val bottle = listOf(DetectRect(0.35f, 0.3f, 0.65f, 0.75f))
        val between = (SceneFrameFinder.WORTH_WITH_A_SUBJECT + SceneFrameFinder.WORTH_A_PHOTO) / 2
        assertNotNull(find(between, bottle))
        assertNull(find(between, emptyList()))
        assertNull("lost in the picture", find(between, listOf(DetectRect(0.45f, 0.45f, 0.5f, 0.5f))))
        assertNull("nothing but a wall with a smudge", find(SceneFrameFinder.WORTH_WITH_A_SUBJECT - 0.3f, bottle))
    }

    @Test
    fun `a person seen everywhere doesn't overrule the model`() {
        val ranker = rated { -kotlin.math.abs(it.cx - 0.75f) }
        val request = FindRequest(visible, FrameShape.SQUARE)
        val without = SceneFrameFinder(ranker).find(scene(null), request)
        assertEquals(without, SceneFrameFinder(ranker).find(scene(DetectRect(0f, 0f, 1f, 1f)), request))
    }

    @Test
    fun `a poor scene gets no box`() {
        val poor = rated(-3f) { 1f }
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
