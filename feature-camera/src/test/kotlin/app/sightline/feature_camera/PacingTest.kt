package app.sightline.feature_camera

import app.sightline.coach.loop.LoopPhase
import app.sightline.feature_camera.Pacing.Do
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PacingTest {
    private fun worked(pacing: Pacing, fromMs: Long, phase: LoopPhase, strain: Strain = Strain.NONE) =
        (0 until 30).count { pacing.next(fromMs + it * 33, phase, 1, strain) == Do.WORK }

    @Test
    fun `a cool phone in use looks at every picture`() {
        assertEquals(30, worked(Pacing(), 1_000, LoopPhase.SEARCHING))
    }

    @Test
    fun `a warm phone looks less, but guides at full speed`() {
        assertEquals(10, worked(Pacing(), 1_000, LoopPhase.SEARCHING, Strain.SOME))
        for (phase in listOf(LoopPhase.GUIDING, LoopPhase.LOCKED, LoopPhase.CAPTURING)) {
            assertEquals(30, worked(Pacing(), 1_000, phase, Strain.HOT))
        }
    }

    @Test
    fun `a hot phone stops looking and starts again when it is cool`() {
        val pacing = Pacing()
        assertEquals(Do.PAUSE, pacing.next(1_000, LoopPhase.RESTING, 1, Strain.HOT))
        assertEquals(Do.WORK, pacing.next(1_033, LoopPhase.RESTING, 1, Strain.NONE))
    }

    @Test
    fun `a hot phone finishes a photo that is nearly framed, but doesn't guide for ever`() {
        val pacing = Pacing()
        assertEquals(Do.WORK, pacing.next(1_000, LoopPhase.GUIDING, 1, Strain.HOT))
        assertEquals(Do.WORK, pacing.next(10_000, LoopPhase.GUIDING, 1, Strain.HOT))
        assertEquals(Do.PAUSE, pacing.next(11_100, LoopPhase.GUIDING, 1, Strain.HOT))
        assertEquals(Do.WORK, pacing.next(11_200, LoopPhase.GUIDING, 1, Strain.NONE))
    }

    @Test
    fun `left alone it slows down, then lets the screen sleep, and a touch wakes it`() {
        val pacing = Pacing()
        pacing.next(1_000, LoopPhase.SEARCHING, 1, Strain.NONE)
        assertEquals(10, worked(pacing, 50_000, LoopPhase.SEARCHING))
        assertFalse(pacing.isForgotten(50_000))
        assertTrue(pacing.isForgotten(160_000))
        pacing.busy(160_000)
        assertFalse(pacing.isForgotten(160_100))
        assertEquals(30, worked(pacing, 160_100, LoopPhase.SEARCHING))
    }
}
