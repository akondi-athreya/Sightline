package app.sightline.coach.loop

import app.sightline.coach.detect.DetectRect
import app.sightline.coach.scene.ScenePicture
import app.sightline.coach.scene.Walkway
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.sin

/** Whole walks towards a subject, played on a computer. */
class WalkingLoopTest {

    /** Aims well, and takes steps while [walks] says so. */
    private class Walker(seed: Int, standing: Boolean, private val walks: (Cue) -> Boolean) {
        private val way = Walkway(seed)
        private var time = 0L
        private var frame = 0
        private var lens = 1f
        private var wanted = 1f
        var walked = 0f
        val cues = ArrayList<Cue>()
        var photo: LoopEffect.Capture? = null
        var photoAt = 0L
        var worst = 0f

        val loop = FramingLoop(LoopConfig(maxZoom = 8f, maxSharpZoom = 2.2f)) { _, _ -> box() }
        private val stands = standing
        private fun box() = way.seen(walked, 0f).second

        fun picture(): ScenePicture = way.seen(walked, 0f).first

        fun play(seconds: Float) = apply {
            repeat((seconds * 30).toInt()) {
                if (photo != null) return@apply
                frame++
                time += 33
                if (walks(loop.state.cue)) walked = minOf(walked + 0.02f, 2.6f)
                lens += (wanted - lens).coerceIn(-0.1f, 0.1f)
                val (seen, truth) = way.seen(walked, sin(frame * 0.3f))
                val scene = object : SceneView {
                    override val gray = seen.image
                    override val subject: DetectRect? = null
                    override fun standing(box: DetectRect, fit: Float) = box.takeIf { stands }
                }
                // The walkway has no lens, so these walks are judged until the lens moves.
                for (effect in loop.onFrame(LoopFrame(seen, time, 1f, scene))) when (effect) {
                    is LoopEffect.SetZoom -> wanted = effect.ratio
                    is LoopEffect.Capture -> {
                        photo = effect
                        photoAt = time
                    }
                }
                loop.state.box?.let { worst = maxOf(worst, abs(it.width / truth.width - 1f)) }
                if (cues.lastOrNull() != loop.state.cue) cues += loop.state.cue
            }
        }
    }

    @Test
    fun `someone who walks gets the photo at the spot, 10 of 10`() {
        for (seed in 0 until 10) {
            val walker = Walker(seed, standing = true) { it == Cue.CLOSER || it == Cue.GOOD }.play(12f)
            assertNotNull("run $seed " + walker.cues, walker.photo)
            assertTrue("run $seed " + walker.cues, walker.cues.containsAll(listOf(Cue.CLOSER, Cue.GOOD, Cue.PERFECT)))
            assertTrue("run $seed walked ${walker.walked}", walker.walked > 1.8f)
            assertTrue("run $seed off by ${walker.worst}", walker.worst < 0.1f)
        }
    }

    @Test
    fun `someone who stays gets the photo from there after a moment`() {
        val walker = Walker(1, standing = true) { false }.play(8f)
        assertNotNull(walker.cues.toString(), walker.photo)
        assertTrue("after ${walker.photoAt}", walker.photoAt > 2_500)
    }

    @Test
    fun `nothing waits when walking doesn't help`() {
        val walker = Walker(1, standing = false) { false }.play(8f)
        assertNull(walker.loop.state.walk)
        assertTrue("after ${walker.photoAt}", walker.photo != null && walker.photoAt < 4_500)
    }

    @Test
    fun `a chosen frame is found again, waited for and never given up, 10 of 10`() {
        for (seed in 0 until 10) {
            val way = Walkway(seed)
            val (then, box) = way.seen(0f, 0f)
            var goes = false
            val walker = Walker(seed, standing = false) { goes && it != Cue.PERFECT && it != Cue.HOLD }
            walker.loop.goCloser(box, then, 1f)
            walker.play(4f)
            assertNull("run $seed took one from where it was " + walker.cues, walker.photo)
            assertTrue(walker.loop.state.walk!!.asked)
            goes = true
            walker.play(8f)
            assertNotNull("run $seed " + walker.cues, walker.photo)
            assertTrue("run $seed walked ${walker.walked}", walker.walked > 1.8f)
        }
    }

    @Test
    fun `the shutter takes the box on the way`() {
        val walker = Walker(2, standing = true) { true }.play(1.2f)
        val box = walker.loop.state.box
        assertNotNull(box)
        val effect = walker.loop.takeBox().single() as LoopEffect.Capture
        assertEquals(box!!.cx, effect.box.cx, 0.01f)
        assertTrue(walker.loop.takeBox().isEmpty())
    }
}
