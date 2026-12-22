package app.sightline.camera.analysis

import app.sightline.trace.Trace
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * A frame the pipeline owes exactly one release to.
 *
 * This exists so the accept-or-release rule can be compiled and proved on a JVM. The real frame is
 * an `ImageProxy`, which cannot be constructed off a device: it is created by CameraX from a
 * `SurfaceTexture`-backed buffer and its `close()` returns that buffer to a small, fixed pool. Every
 * rule in [FrameDispatcher] is a rule about *counting releases*, not about pixels, so the interface
 * carries the one thing the rule needs and the Android side supplies the `ImageProxy` behind it.
 */
interface ReleasableFrame {

    /** Returns the frame's buffer to its pool. Must be safe to call exactly once. */
    fun release()
}

/**
 * The accept-or-release decision for one analysis frame, with the release guaranteed on every path.
 *
 * ## Why this class exists at all
 *
 * On a real device (vivo I2203, Android 14, app 0.9.4) every capture was followed within ~300 ms by
 *
 * ```
 * ERROR camera analysis.frame-after-stop
 *   released on the delivering thread | RejectedExecutionException:
 *   Task ...ImageAnalysisAbstractAnalyzer$$ExternalSyntheticLambda0@f43ac4 rejected from
 *   java.util.concurrent.ThreadPoolExecutor@bd76e4a[Shutting down, pool size = 1, active threads = 0]
 * ```
 *
 * The pool had been shut down while CameraX was still delivering frames, so the dispatch was
 * rejected - and the frame's `ImageProxy` was left to a pool that no longer existed. Nothing crashed,
 * because the rejection was caught and the frame was released by hand, but the release was coupled
 * to *the task being run*: it happened because the whole frame handler was re-run inline, not
 * because the pipeline promises to release the frame. One change to that handler and the proxy
 * leaks, which in CameraX does not throw - it freezes the preview once the buffer pool is exhausted.
 *
 * So the rule lives here instead, in one `finally`, on every path: accepted and processed, accepted
 * and dropped because the controller stopped, accepted and the consumer threw, or rejected outright.
 * The number of releases per frame is one, and no caller can forget it.
 *
 * ## Why a rejected command is run on the delivering thread
 *
 * [dispatchExecutor] is what `ImageAnalysis.setAnalyzer` is given, so it is handed CameraX's own
 * opaque `Runnable` - the one that calls the analyzer with the frame. The executor never sees the
 * `ImageProxy`; the only way to reach it is to run that command. Running it inline on the thread
 * that received the frame is therefore not a fallback that happens to work, it *is* the release
 * path, and [handle] is written so that on a stopped dispatcher it does nothing but count and close.
 *
 * The alternative - a direct executor handed to CameraX with the hand-off to the pool inside the
 * analyzer - was rejected deliberately: CameraX's "one frame in flight" latch is cleared when the
 * analyzer returns, so returning before the pool has finished would let the sensor deliver frames
 * faster than they are consumed. With `KEEP_ONLY_LATEST` that means an unbounded queue of frames
 * each holding a pooled buffer, which is the same frozen preview by a slower route.
 *
 * ## Why the discard count is reported once, not per frame
 *
 * A frame released after stop is normal shutdown traffic, not an error: the producer and the
 * consumer are a few hundred milliseconds apart and the last frame always loses that race. Logging
 * it per frame put an ERROR in a report a user reads, on every capture. The count is kept here and
 * written as one INFO line by [reportStopSummary], which the controller calls when its pool has
 * terminated - the first moment the count is final.
 *
 * @param executor the analysis thread's pool, or any [Executor] in a test.
 * @param process the work for an accepted frame. May throw; the throw is logged and the frame is
 *   still released.
 */
class FrameDispatcher<T : ReleasableFrame>(
    private val executor: Executor,
    private val process: (T) -> Unit,
) {

    /**
     * The executor handed to CameraX.
     *
     * Submits the command to the pool; if the pool has been shut down, runs the command on the
     * calling thread instead. See the class KDoc: that inline run is the release path, and it costs
     * one `close()` because [handle] checks [isStopped] before doing any work.
     */
    val dispatchExecutor: Executor = Executor { command ->
        try {
            executor.execute(command)
        } catch (rejected: RejectedExecutionException) {
            // Deliberately silent: the rejection is counted by handle() and reported once, by
            // reportStopSummary, when the pool has terminated. A line per rejected frame is exactly
            // the ERROR-per-capture the device trace carried, and a shutdown is not an error.
            command.run()
        }
    }

    private val stopped = AtomicBoolean(false)
    private val stopReported = AtomicBoolean(false)
    private val releasedAfterStop = AtomicLong(0L)

    /** True once [stop] has run; an accepted task that starts after that is released, not processed. */
    val isStopped: Boolean
        get() = stopped.get()

    /** How many frames have been released without being processed. Read by the shutdown summary. */
    val releasedAfterStopCount: Long
        get() = releasedAfterStop.get()

    /**
     * The one place a frame is handled, and the one place it is released.
     *
     * The release is in `finally`, after the stopped check and the consumer call, so it cannot be
     * skipped by an early return or an exception. Nothing below the `finally` may throw: a release
     * that throws is swallowed with its class named, because a throwing `close()` must not be
     * allowed to escape into CameraX's analysis thread and take the pipeline down.
     */
    fun handle(frame: T) {
        try {
            if (stopped.get()) {
                releasedAfterStop.incrementAndGet()
                return
            }
            process(frame)
        } catch (throwable: Throwable) {
            // A consumer that throws is a bug in the coach, not a reason to stop the camera and not
            // a reason to leak the buffer. Named so the offending throwable is identifiable.
            Trace.error(Trace.AREA_CAMERA, "analysis.error", throwable, "one frame skipped")
        } finally {
            try {
                frame.release()
            } catch (throwable: Throwable) {
                Trace.error(
                    Trace.AREA_CAMERA,
                    "analysis.release-failed",
                    throwable,
                    "the frame's buffer was not returned to its pool",
                )
            }
        }
    }

    /**
     * Stops processing. Idempotent, safe from any thread, and deliberately does not touch the
     * executor: the pool is the controller's to close, and closing it before the producer has
     * stopped is the ordering bug this class was written for.
     */
    fun stop() {
        stopped.set(true)
    }

    /**
     * Writes the single INFO line that accounts for the frames released after stop, at most once.
     *
     * Called when the analysis pool has terminated, which is the first moment the count cannot
     * change any more. Silent when the count is zero: a teardown that lost no frames is the normal
     * case and must not add a line to the report.
     *
     * @param framesReceived frames the controller was handed and started processing.
     * @param framesDelivered frames handed to the consumer.
     */
    fun reportStopSummary(framesReceived: Long, framesDelivered: Long) {
        if (!stopReported.compareAndSet(false, true)) return
        val released = releasedAfterStop.get()
        if (released == 0L) return
        Trace.info(
            Trace.AREA_CAMERA,
            "analysis.released-after-stop",
            "frames=" + released + " released on the delivering thread after stop" +
                " received=" + framesReceived + " delivered=" + framesDelivered,
        )
    }
}
