package app.sightline.feature_develop.gl

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The coalescing policy, checked as arithmetic rather than by watching a preview stutter.
 *
 * The property that matters is not "it is fast" but "the frame that is drawn is the newest state",
 * and the reason it needs a test is that the wrong behaviour looks right: a queue of sixty stale
 * recipes still produces sixty frames of plausible-looking picture, just a quarter of a second behind
 * the user's finger. Nothing on the screen says the design is wrong.
 *
 * Every test drives a fake clock, so "one frame per vsync" is asserted exactly rather than by
 * sleeping and hoping.
 */
class RenderSchedulerTest {

    /** A monotonic clock the test moves by hand. */
    private class FakeClock {
        var nanos: Long = 0L
        fun read(): Long = nanos
        fun advance(nanoseconds: Long) {
            nanos += nanoseconds
        }
    }

    private fun schedulerWith(clock: FakeClock): RenderScheduler<String> =
        RenderScheduler(VSYNC_NANOS) { clock.read() }

    // ------------------------------------------------------------------------- coalescing --

    @Test
    fun feedingAHundredRapidUpdatesRendersOneFrame() {
        val clock = FakeClock()
        val scheduler = schedulerWith(clock)

        for (index in 0 until 100) {
            scheduler.submit("recipe-$index")
            // No time passes: this is a burst of touch events inside one frame.
        }

        assertEquals("recipe-99", scheduler.poll())
        assertNull("only one frame may come out of a burst", scheduler.poll())
        assertEquals(99L, scheduler.coalesced)
        assertFalse(scheduler.hasPending())
    }

    @Test
    fun theRenderedFrameUsesTheLastRecipeNotTheFirst() {
        val clock = FakeClock()
        val scheduler = schedulerWith(clock)

        scheduler.submit("first")
        scheduler.submit("second")
        scheduler.submit("third")

        assertEquals("third", scheduler.poll())
    }

    @Test
    fun aSingleUpdateRendersExactlyOnce() {
        val clock = FakeClock()
        val scheduler = schedulerWith(clock)

        scheduler.submit("only")
        assertEquals("only", scheduler.poll())
        assertNull("a second poll has nothing to hand out", scheduler.poll())
        assertEquals(0L, scheduler.coalesced)
        assertEquals(0L, scheduler.rendered)
    }

    @Test
    fun noUpdatesRendersNothing() {
        val clock = FakeClock()
        val scheduler = schedulerWith(clock)

        assertNull(scheduler.poll())
        assertFalse(scheduler.hasPending())
        assertEquals(0L, scheduler.rendered)
        assertEquals(0L, scheduler.coalesced)
        // The clock is not even consulted when nothing is pending, which is what makes an idle
        // preview genuinely free rather than a poll per frame.
        assertEquals(0L, clock.nanos)
    }

    @Test
    fun updatesBetweenFramesEachGetTheirOwnFrame() {
        val clock = FakeClock()
        val scheduler = schedulerWith(clock)

        scheduler.submit("a")
        assertEquals("a", scheduler.poll())

        clock.advance(VSYNC_NANOS)
        scheduler.submit("b")
        assertEquals("b", scheduler.poll())
    }

    // ------------------------------------------------------------------------------ vsync --

    @Test
    fun atMostOneFramePerVsync() {
        val clock = FakeClock()
        val scheduler = schedulerWith(clock)

        scheduler.submit("a")
        assertEquals("a", scheduler.poll())

        // A second request arrives inside the same vsync window: it must wait, and it must survive.
        scheduler.submit("b")
        assertNull("a second frame in the same vsync is not allowed", scheduler.poll())
        assertTrue("the request must still be pending, not dropped", scheduler.hasPending())

        clock.advance(VSYNC_NANOS - 1)
        assertNull("one nanosecond early is still early", scheduler.poll())

        clock.advance(1)
        assertEquals("b", scheduler.poll())
    }

    @Test
    fun aZeroIntervalDisablesTheVsyncGate() {
        val clock = FakeClock()
        val scheduler = RenderScheduler<String>(0L) { clock.read() }

        scheduler.submit("a")
        assertEquals("a", scheduler.poll())
        scheduler.submit("b")
        assertEquals("b", scheduler.poll())
    }

    // ------------------------------------------------------------------------ cancellation --

    @Test
    fun aCancelledJobRendersNothing() {
        val clock = FakeClock()
        val scheduler = schedulerWith(clock)

        val job = scheduler.submit("dropped")
        assertTrue("the job was still pending, so it must cancel", job.cancel())

        assertNull("a cancelled request must never become a frame", scheduler.poll())
        assertFalse(scheduler.hasPending())
        assertEquals(1L, scheduler.cancelled)
        assertEquals(0L, scheduler.rendered)
    }

    @Test
    fun aCancelledJobReportsItselfAsDropped() {
        val clock = FakeClock()
        val scheduler = schedulerWith(clock)

        val job = scheduler.submit("dropped")
        assertTrue(job.isPending)
        job.cancel()
        assertFalse(job.isPending)
        assertTrue(job.isDropped)
    }

    @Test
    fun cancellingTwiceIsHarmless() {
        val clock = FakeClock()
        val scheduler = schedulerWith(clock)

        val job = scheduler.submit("dropped")
        assertTrue(job.cancel())
        assertFalse("a second cancel has nothing left to drop", job.cancel())
        assertEquals(1L, scheduler.cancelled)
    }

    @Test
    fun aSupersededJobCannotCancelTheNewerOne() {
        val clock = FakeClock()
        val scheduler = schedulerWith(clock)

        val first = scheduler.submit("first")
        val second = scheduler.submit("second")

        assertFalse("the first request was already replaced", first.cancel())
        assertTrue(first.isDropped)
        assertTrue(second.isPending)
        assertEquals("second", scheduler.poll())
    }

    @Test
    fun aClaimedJobCannotBeCancelled() {
        val clock = FakeClock()
        val scheduler = schedulerWith(clock)

        val job = scheduler.submit("rendering")
        assertEquals("rendering", scheduler.poll())
        assertFalse("a request already handed to the renderer cannot be taken back", job.cancel())
    }

    @Test
    fun cancelAllDropsWhateverIsPending() {
        val clock = FakeClock()
        val scheduler = schedulerWith(clock)

        scheduler.submit("a")
        scheduler.submit("b")
        assertTrue(scheduler.cancelAll())
        assertNull(scheduler.poll())
        assertFalse("nothing left to cancel", scheduler.cancelAll())
    }

    // --------------------------------------------------------------------------- listeners --

    @Test
    fun aFrameListenerHearsEveryFinishedFrame() {
        val clock = FakeClock()
        val scheduler = schedulerWith(clock)
        val heard = ArrayList<RenderedFrame<String>>()
        assertTrue(scheduler.addFrameListener { frame -> heard.add(frame) })

        scheduler.submit("a")
        scheduler.poll()
        scheduler.onFrameRendered("a", contextGeneration = 3)

        clock.advance(VSYNC_NANOS)
        scheduler.submit("b")
        scheduler.poll()
        scheduler.onFrameRendered("b", contextGeneration = 3)

        assertEquals(2, heard.size)
        assertEquals("a", heard[0].request)
        assertEquals("b", heard[1].request)
        assertEquals("frame sequence counts frames, not requests", 1L, heard[0].sequence)
        assertEquals(2L, heard[1].sequence)
        assertEquals(
            "the generation is how a UI tells a frame after a context loss from one before it",
            3,
            heard[1].contextGeneration
        )
        assertEquals(2L, scheduler.rendered)
    }

    @Test
    fun aRemovedListenerStopsHearingFrames() {
        val clock = FakeClock()
        val scheduler = schedulerWith(clock)
        val heard = ArrayList<RenderedFrame<String>>()
        val listener = FrameListener<String> { frame -> heard.add(frame) }

        assertTrue(scheduler.addFrameListener(listener))
        assertFalse("registering twice must not duplicate the listener", scheduler.addFrameListener(listener))

        scheduler.onFrameRendered("a", contextGeneration = 0)
        assertEquals(1, heard.size)

        assertTrue(scheduler.removeFrameListener(listener))
        scheduler.onFrameRendered("b", contextGeneration = 0)
        assertEquals(1, heard.size)
    }

    private companion object {
        /** 60 Hz, as a whole number of nanoseconds, so the gate's arithmetic is exact in the tests. */
        const val VSYNC_NANOS: Long = 16_666_667L
    }
}
