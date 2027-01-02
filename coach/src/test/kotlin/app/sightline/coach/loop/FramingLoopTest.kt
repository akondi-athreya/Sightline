package app.sightline.coach.loop

import app.sightline.coach.detect.DetectRect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FramingLoopTest {
    private val right = DetectRect(0.40f, 0.25f, 0.90f, 0.75f)
    private val middle = DetectRect(0.25f, 0.25f, 0.75f, 0.75f)

    private fun twenty(name: String, make: (Int) -> FakeHands) {
        val runs = (0 until 20).toList().parallelStream().map { make(it).play(9f) }.toList()
        for ((seed, hands) in runs.withIndex()) {
            assertEquals("$name, run $seed", 1, hands.saved)
            assertTrue("$name, run $seed: photo off by ${hands.worstPhoto}", hands.worstPhoto < 0.03f)
        }
    }

    @Test
    fun `the box never jumps in size while the lens zooms in, 20 of 20`() {
        for (seed in 0 until 20) {
            val off = FakeHands(seed).play(9f).worstSize
            assertTrue("run $seed: box off by $off", off < 0.03f)
        }
    }

    @Test
    fun `normal light gives exactly one photo, 20 of 20`() = twenty("normal") { FakeHands(it) }

    @Test
    fun `bright light gives exactly one photo, 20 of 20`() = twenty("bright") { FakeHands(it, light = 1.5f) }

    @Test
    fun `dark room gives exactly one photo, 20 of 20`() = twenty("dark") { FakeHands(it, light = 0.25f) }

    @Test
    fun `selfie camera gives exactly one photo, 20 of 20`() = twenty("selfie") { FakeHands(it, mirrored = true) }

    @Test
    fun `no motion sensor and no zoom still give exactly one photo`() {
        twenty("plain") { FakeHands(it, motionSensor = false, maxZoom = 1f) }
    }

    @Test
    fun `a failed photo is tried again by itself, 20 of 20`() = twenty("failed") { FakeHands(it, photosThatFail = 1) }

    @Test
    fun `it gives up after three failed photos and says so`() {
        val hands = FakeHands(3, photosThatFail = 99).play(9f)
        assertEquals(3, hands.tries.size)
        assertEquals(LoopPhase.RESTING, hands.loop.state.phase)
    }

    @Test
    fun `two photos in a row, and the second one zooms from the real zoom`() {
        val hands = FakeHands(4).play(7f)
        assertEquals(1, hands.saved)
        hands.x += 250f
        hands.y -= 120f
        hands.play(8f)
        assertEquals(2, hands.saved)
        // In, back out, in again, back out.
        assertEquals(listOf(1.3f, 1f, 1.3f, 1f), hands.zooms.map { Math.round(it * 20f) / 20f })
        assertTrue("off by ${hands.worstPhoto}", hands.worstPhoto < 0.03f)
    }

    @Test
    fun `someone who stays at the photo they got is asked to move on, for a while`() {
        val hands = FakeHands(4)
        while (hands.saved == 0) hands.play(0.1f)
        hands.play(3f)
        assertEquals(Cue.NONE, hands.loop.state.cue)
        hands.play(3f)
        assertEquals(Cue.MOVE_ON, hands.loop.state.cue)
        hands.play(6f)
        assertEquals(Cue.NONE, hands.loop.state.cue)
        assertEquals(1, hands.saved)
    }

    @Test
    fun `it never zooms past what the sensor can show sharply`() {
        val hands = FakeHands(5, maxSharpZoom = 1.2f).play(8f)
        assertEquals(1.2f, hands.zooms.max(), 1e-4f)
        assertEquals(1, hands.saved)
    }

    @Test
    fun `the words point the way the person must turn`() {
        fun firstWord(box: DetectRect, mirrored: Boolean = false): Cue {
            val hands = FakeHands(2, mirrored = mirrored).finds(box)
            hands.follows = false
            hands.play(1.5f)
            assertEquals(LoopPhase.GUIDING, hands.loop.state.phase)
            return hands.loop.state.cue
        }
        assertEquals(Cue.RIGHT, firstWord(right))
        assertEquals(Cue.LEFT, firstWord(right, mirrored = true))
        assertEquals(Cue.LEFT, firstWord(DetectRect(0.1f, 0.25f, 0.6f, 0.75f)))
        assertEquals(Cue.UP, firstWord(DetectRect(0.25f, 0.05f, 0.75f, 0.55f)))
        assertEquals(Cue.DOWN, firstWord(DetectRect(0.25f, 0.45f, 0.75f, 0.95f)))
    }

    @Test
    fun `nothing worth a photo takes three looks with a pause between them`() {
        val hands = FakeHands(6).finds(null)
        hands.follows = false
        hands.play(0.9f)
        assertEquals(1, hands.looks)
        hands.play(1.2f)
        assertEquals(3, hands.looks)
        assertEquals(Cue.TRY_ELSEWHERE, hands.loop.state.cue)
        assertEquals(0, hands.tries.size)
    }

    @Test
    fun `it does not look while the phone moves`() {
        val hands = FakeHands(6)
        repeat(60) {
            hands.x += 5f
            hands.play(1f / 30f)
        }
        assertEquals(0, hands.looks)
    }

    @Test
    fun `a dismissed box stays away until the scene is new`() {
        val hands = FakeHands(8).finds(right)
        hands.follows = false
        hands.play(1.5f)
        hands.loop.dismiss()
        assertNull(hands.loop.state.box)
        hands.play(4f)
        assertEquals(1, hands.looks)
        hands.x += 260f
        hands.play(3f)
        assertEquals(2, hands.looks)
        assertEquals(LoopPhase.GUIDING, hands.loop.state.phase)
    }

    @Test
    fun `asking by hand looks at the same scene again`() {
        val hands = FakeHands(8).finds(right)
        hands.follows = false
        hands.play(1.5f)
        hands.loop.dismiss()
        hands.loop.look()
        hands.play(0.2f)
        assertEquals(2, hands.looks)
        val shown = hands.avoided.single()
        assertEquals("the box it just showed", right.cx, shown.cx, 0.03f)
        assertEquals(right.cy, shown.cy, 0.03f)
        hands.loop.dismiss()
        hands.x += 260f
        hands.play(3f)
        assertEquals(3, hands.looks)
        // Turned away: the old box is left behind, off to the side, and blocks nothing here.
        assertTrue("${hands.avoided}", hands.avoided.all { it.right < 0.35f })
    }

    @Test
    fun `a box made bigger by hand is the box that gets saved`() {
        val hands = FakeHands(9).finds(right)
        hands.follows = false
        hands.play(1.5f)
        val before = hands.loop.state.box!!
        val bigger = DetectRect(before.cx - 0.3f, before.cy - 0.3f, before.cx + 0.3f, before.cy + 0.3f)
        hands.loop.resize(bigger)
        hands.follows = true
        hands.play(6f)
        assertEquals(1, hands.saved)
        val box = hands.tries.single().box
        assertEquals(1f, box.width / box.height, 0.02f)
        assertEquals("zoomed to fit the bigger box", 0.7f * 0.94f / 0.6f, hands.zooms.first(), 0.03f)
    }

    @Test
    fun `no photo is taken while a finger holds the box`() {
        val hands = FakeHands(9).finds(middle)
        hands.loop.held = true
        hands.play(4f)
        assertEquals(0, hands.tries.size)
        hands.loop.held = false
        hands.play(3f)
        assertEquals(1, hands.saved)
    }

    @Test
    fun `the shutter button takes the scene as done`() {
        val hands = FakeHands(10)
        hands.follows = false
        hands.play(1.5f)
        hands.loop.onUserCapture()
        assertEquals(LoopPhase.CAPTURING, hands.loop.state.phase)
        hands.loop.onCaptured(true)
        hands.play(5f)
        assertEquals("no automatic photo of the same scene", 0, hands.tries.size)
    }
}
