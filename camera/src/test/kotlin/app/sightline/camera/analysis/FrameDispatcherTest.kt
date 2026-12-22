package app.sightline.camera.analysis

import app.sightline.trace.Level
import app.sightline.trace.Trace
import app.sightline.trace.TraceEvent
import app.sightline.trace.TraceRecorder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Pure JVM tests for [FrameDispatcher] - no Android, no device, no Robolectric.
 *
 * `ImageProxy` cannot be constructed off a device (it is built by CameraX around a buffer from its
 * own pool), so the frame is modelled by [FakeFrame], which counts its releases. That is the whole
 * property under test: the pipeline owes every frame exactly one release, and the count is the
 * thing that can be asserted without a camera.
 *
 * The trace is real, not a mock: [TraceRecorder] is pure, so the tests read the events the
 * production code actually writes and can prove the log is one INFO line rather than an ERROR per
 * frame - which is the regression the vivo report carried.
 */
class FrameDispatcherTest {

    private lateinit var previousRecorder: TraceRecorder
    private lateinit var recorder: TraceRecorder

    @Before
    fun installRecorder() {
        // The throttle is off: these tests assert on exact event counts, and the production
        // recorder's 100 ms identical-event window would hide a per-frame line instead of failing.
        previousRecorder = Trace.install(TraceRecorder(throttleWindowMs = 0L))
        recorder = Trace.recorder
    }

    @After
    fun restoreRecorder() {
        Trace.install(previousRecorder)
    }

    @Test
    fun rejectedDispatchReleasesTheFrameExactlyOnce() {
        val frame = FakeFrame()
        val processed = AtomicInteger(0)
        val dispatcher = FrameDispatcher<FakeFrame>(ShutDownExecutor) { processed.incrementAndGet() }
        dispatcher.stop()

        // Exactly what CameraX does with the executor it is handed: post a command that runs the
        // analyser for one frame. The pool is gone, so this is the release path.
        dispatcher.dispatchExecutor.execute(Runnable { dispatcher.handle(frame) })

        assertEquals(1, frame.releases.get())
        assertEquals(0, processed.get())
        assertEquals(1L, dispatcher.releasedAfterStopCount)
        assertEquals(0, eventsOf(Level.ERROR).size)
    }

    @Test
    fun normalDispatchReleasesTheFrameExactlyOnce() {
        val pool = Executors.newSingleThreadExecutor()
        try {
            val released = CountDownLatch(1)
            val frame = FakeFrame(released)
            val processed = AtomicInteger(0)
            val dispatcher = FrameDispatcher<FakeFrame>(pool) { processed.incrementAndGet() }
            dispatcher.dispatchExecutor.execute(Runnable { dispatcher.handle(frame) })

            assertTrue(released.await(AWAIT_SECONDS, TimeUnit.SECONDS))
            assertEquals(1, processed.get())
            assertEquals(1, frame.releases.get())
            assertEquals(0L, dispatcher.releasedAfterStopCount)
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun throwingConsumerReleasesTheFrameExactlyOnce() {
        val pool = Executors.newSingleThreadExecutor()
        try {
            val released = CountDownLatch(1)
            val frame = FakeFrame(released)
            val dispatcher = FrameDispatcher<FakeFrame>(pool) {
                throw IllegalStateException("consumer exploded")
            }
            dispatcher.dispatchExecutor.execute(Runnable { dispatcher.handle(frame) })

            assertTrue(released.await(AWAIT_SECONDS, TimeUnit.SECONDS))
            assertEquals(1, frame.releases.get())
            // The failure is still reported, with the throwable's class in the detail.
            val errors = eventsOf(Level.ERROR)
            assertEquals(1, errors.size)
            assertEquals("analysis.error", errors[0].event)
            assertTrue((errors[0].detail ?: "").contains("IllegalStateException"))
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun shutdownWithAFrameInFlightReleasesThatFrame() {
        val pool = Executors.newSingleThreadExecutor()
        val entered = CountDownLatch(1)
        val hold = CountDownLatch(1)
        val released = CountDownLatch(1)
        val frame = FakeFrame(released)
        // The frame is already running when the shutdown starts: this is the "one in flight" case
        // the session teardown has to drain rather than discard.
        val dispatcher = FrameDispatcher<FakeFrame>(pool) {
            entered.countDown()
            hold.await(AWAIT_SECONDS, TimeUnit.SECONDS)
        }
        dispatcher.dispatchExecutor.execute(Runnable { dispatcher.handle(frame) })
        assertTrue(entered.await(AWAIT_SECONDS, TimeUnit.SECONDS))

        // The teardown order, in the order the session now uses it: stop the consumer, then close
        // the pool gracefully. shutdown() - not shutdownNow() - is what lets this frame finish.
        dispatcher.stop()
        pool.shutdown()
        assertFalse(pool.isTerminated())
        assertEquals(0, frame.releases.get())

        hold.countDown()
        assertTrue(released.await(AWAIT_SECONDS, TimeUnit.SECONDS))
        assertEquals(1, frame.releases.get())
        assertEquals(0L, dispatcher.releasedAfterStopCount)
    }

    @Test
    fun framesReleasedAfterStopAreReportedOnceNotPerFrame() {
        val dispatcher = FrameDispatcher<FakeFrame>(ShutDownExecutor) { }
        dispatcher.stop()

        repeat(5) {
            dispatcher.dispatchExecutor.execute(Runnable { dispatcher.handle(FakeFrame()) })
        }
        // Called twice on purpose: the pool's terminated hook must be idempotent.
        dispatcher.reportStopSummary(5, 0)
        dispatcher.reportStopSummary(5, 0)

        val reported = recorder.snapshot().filter { it.event == "analysis.released-after-stop" }
        assertEquals(1, reported.size)
        assertEquals(Level.INFO, reported[0].level)
        assertTrue((reported[0].detail ?: "").startsWith("frames=5"))
        assertEquals(0, eventsOf(Level.ERROR).size)
    }

    @Test
    fun aShutdownThatLostNoFramesWritesNoLine() {
        val dispatcher = FrameDispatcher<FakeFrame>(ShutDownExecutor) { }
        dispatcher.stop()
        dispatcher.reportStopSummary(3, 3)

        assertEquals(0, recorder.snapshot().size)
    }

    private fun eventsOf(level: Level): List<TraceEvent> =
        recorder.snapshot().filter { it.level == level }

    /** An `ImageProxy` stand-in: the only fact under test is how many times it is closed. */
    private class FakeFrame(private val released: CountDownLatch? = null) : ReleasableFrame {

        val releases = AtomicInteger(0)

        override fun release() {
            releases.incrementAndGet()
            released?.countDown()
        }
    }

    /** A pool that has already been shut down: `execute` refuses, as `ThreadPoolExecutor` does. */
    private object ShutDownExecutor : Executor {
        override fun execute(command: Runnable) {
            throw RejectedExecutionException("Task rejected from a pool that is shutting down")
        }
    }

    private companion object {
        const val AWAIT_SECONDS = 5L
    }
}
