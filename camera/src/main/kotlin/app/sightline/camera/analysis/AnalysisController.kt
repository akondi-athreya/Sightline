package app.sightline.camera.analysis

import android.os.SystemClock
import android.util.Log
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import app.sightline.trace.Trace
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * The live half of the analysis pipeline: takes the frames CameraX delivers on the bound
 * [ImageAnalysis] use case, turns each one into an immutable [AnalysisFrame] and hands it to the
 * coach's consumer.
 *
 * One instance exists per successful bind. It owns its own single-thread executor, so it is created
 * after the binding is in place and destroyed with it - see `CameraSession.bindUseCases` and
 * `CameraSession.teardown`. The use case itself is built and bound by the session, because binding
 * is the session's job; this class owns everything that happens *after* a frame arrives.
 *
 * ## Why KEEP_ONLY_LATEST, and why it is set in two places
 *
 * The backpressure strategy is [ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST] and it is mandatory, not a
 * preference. The other two strategies (`BLOCK_PRODUCER`, the default, and the deprecated
 * `STRATEGY_BLOCK_PRODUCER`) make the producer wait for the analyser; if the analyser is slower
 * than the sensor - and it will be, because it is doing a detector pass rather than nothing - the
 * pipeline backs up and the *preview* stutters, because preview and analysis share the same camera
 * pipeline. KEEP_ONLY_LATEST instead drops superseded frames before they are ever delivered: a
 * dropped frame costs nothing, and the coach gets the freshest frame rather than a stale one, which
 * is what a live guidance cue needs. The strategy is set on the builder in the session (that is
 * where the use case is configured) and documented here because this is the class whose latency
 * makes it necessary.
 *
 * ## The proxy close rule
 *
 * Every `ImageProxy` delivered to this class is released exactly once, on every path: normal
 * return, no consumer attached, a frame that could not be copied, a consumer that throws, a frame
 * that arrives while the controller is stopped, and a frame whose dispatch the pool refuses. The
 * release is not written here at all - it is the `finally` in [FrameDispatcher.handle], which is
 * the only code that sees every one of those paths - and this class must never close a proxy
 * itself, because a second `close()` on the same frame is as wrong as none.
 *
 * This is not defensive style, it is a hard requirement of the CameraX contract. The proxy owns a
 * buffer from a small, fixed pool; until it is closed the buffer is not returned to the pool, and
 * with KEEP_ONLY_LATEST the pipeline stops delivering frames once that pool is exhausted. The
 * symptom is not an exception - it is a preview that freezes a few seconds into the session and
 * never recovers, which is the single most common bug in CameraX analysis code and the reason this
 * rule is spelled out rather than assumed.
 *
 * ## Threading
 *
 * - [imageAnalysis] is configured once, in the constructor, with [FrameDispatcher.dispatchExecutor]
 *   - never the camera's executor and never the main thread. Analysis is a per-pixel loop; running
 *   it on main would drop frames on the UI thread, and running it on the camera's executor would
 *   serialise it behind preview delivery.
 * - The executor is a daemon thread named [THREAD_NAME] at a slightly reduced priority, so a
 *   leaked analysis thread can never keep the process alive and never competes with the render
 *   thread. Daemon is a safety net, not the plan: [shutdown] is what actually ends it.
 * - [setAnalyzer] may be called from any thread, including before the first frame and after
 *   [stop]; the consumer reference is `@Volatile`, so the analysis thread sees either the previous
 *   consumer or the new one, never a torn one.
 * - Frames are delivered to the consumer on the analysis thread. A consumer that touches views
 *   must post to main itself.
 *
 * ## Shutdown
 *
 * [shutdown] is the only correct way to dispose of this object and is called from the session's
 * teardown, *after* the use case has been unbound - the producer is stopped first and the pool is
 * closed second, so there is no window in which the pool is gone and CameraX is still delivering.
 * See the "why the order" note on `CameraSession.teardown`.
 *
 * It marks the controller stopped, drops the consumer, and calls [ThreadPoolExecutor.shutdown] -
 * *not* `shutdownNow`. `shutdownNow` discards queued work, and a discarded frame is a frame whose
 * `ImageProxy` is never closed; the graceful shutdown lets the at most one in-flight frame finish,
 * which is exactly the frame that closes its own proxy. The pool's `terminated` hook then writes
 * the one INFO line that accounts for any frame released after stop, which is the first moment that
 * count is final.
 *
 * ## Why the analyser stays registered when nobody is listening
 *
 * The analyser is registered once, in the constructor, and [setAnalyzer] only swaps the consumer -
 * it never calls `clearAnalyzer`. Two reasons. First, it makes the close rule unconditional: there
 * is no state in which CameraX can deliver a frame to a pipeline that has no handler, so there is
 * no path on which a proxy can be forgotten. Second, `clearAnalyzer` is documented as illegal from
 * inside `Analyzer.analyze`, and a subscribe/unsubscribe pair driven by UI state would sooner or
 * later be called from a frame callback. The cost of an unsubscribed frame is one null check and a
 * `close()`; the cost of a leaked proxy is a frozen preview.
 *
 * @param imageAnalysis the use case the session bound. Must already be bound; this class does not
 *   bind or unbind anything.
 * @param sensorOrientation the lens's `SENSOR_ORIENTATION` in degrees, resolved by the session at
 *   bind time. `0` means unknown; see [AnalysisFrame].
 */
class AnalysisController(
    val imageAnalysis: ImageAnalysis,
    private val sensorOrientation: Int,
) {

    /**
     * Single-thread pool for analysis, with a hook that fires once the worker is gone.
     *
     * A `ThreadPoolExecutor` rather than `Executors.newSingleThreadExecutor` for the `terminated`
     * override: it is the only point at which "no frame can be released after stop any more" is
     * true, so it is the only correct place to write the discarded-frame count. It runs on the
     * thread that completes the shutdown - the worker itself, or the caller if the pool never
     * started a thread - and it is called exactly once per pool by the executor's own contract.
     *
     * The thread is created lazily, so a session that never receives a frame never costs one.
     */
    private val frameClock = FrameClock()

    private val analysisExecutor: ThreadPoolExecutor = object : ThreadPoolExecutor(
        1,
        1,
        0L,
        TimeUnit.MILLISECONDS,
        LinkedBlockingQueue(),
        ThreadFactory { runnable ->
            Thread(runnable, THREAD_NAME).apply {
                // Daemon so a bug in teardown cannot pin the process; priority slightly below
                // normal so a detector pass never outranks the render thread drawing the preview.
                isDaemon = true
                priority = Thread.NORM_PRIORITY - 1
            }
        },
    ) {
        override fun terminated() {
            dispatcher.reportStopSummary(framesReceived.get(), framesDelivered.get())
        }
    }

    /**
     * Accept-or-release for every frame, and the executor CameraX is given.
     *
     * Declared after [analysisExecutor] because it submits to it; the reverse reference from
     * `terminated` is only read after construction.
     */
    private val dispatcher: FrameDispatcher<ImageProxyFrame> =
        FrameDispatcher(analysisExecutor, ::processFrame)

    /** The coach's consumer, or null when nothing is listening. Replaced wholesale, never mutated. */
    @Volatile
    private var consumer: ((AnalysisFrame) -> Unit)? = null

    private val stopRequested = AtomicBoolean(false)

    private val shutdownRequested = AtomicBoolean(false)

    /**
     * How many frames this controller has been handed, and how many it delivered.
     *
     * The difference is the whole answer to "the coach shows nothing": frames arriving but never
     * delivered means the copy failed, and no frames at all means the use case is not producing.
     * Both are reported when the controller stops. Frames released after stop are counted
     * separately by [FrameDispatcher], so this pair stays a statement about processed frames.
     */
    private val framesReceived = AtomicLong(0L)

    private val framesDelivered = AtomicLong(0L)

    /**
     * The last time a frame line was written to the trace, in `SystemClock` terms.
     *
     * The throttle. Analysis runs at ~30 fps and a line per frame would be 30 lines a second: it
     * would fill the 2000-event ring in a minute and push out the bind, the lens switch and the
     * capture - the events a developer actually needs. The first frame is always logged (it is the
     * proof that the pipeline works at all) and after that at most one line per
     * [FRAME_LOG_INTERVAL_MS], which still shows a stall or a resolution change within a second.
     */
    private var lastFrameLogElapsedMs: Long = -1L

    init {
        // Configured once, for the lifetime of this controller, so there is no window in which the
        // use case is bound with no analyser and therefore no window in which a delivered frame
        // could go unclosed. setAnalyzer(null) is expressed by clearing the consumer instead of
        // calling clearAnalyzer(), which keeps this single registration valid across re-subscribes.
        imageAnalysis.setAnalyzer(dispatcher.dispatchExecutor) { proxy: ImageProxy ->
            dispatcher.handle(ImageProxyFrame(proxy))
        }
    }

    /** True once [stop] or [shutdown] has run. A stopped controller never delivers another frame. */
    val isStopped: Boolean
        get() = dispatcher.isStopped

    /**
     * Subscribes the coach, or detaches it with null.
     *
     * Safe to call before the first frame, between frames, and after [stop] (where it is recorded
     * but never delivered, because the controller is done). Replacing the consumer takes effect for
     * the next frame; a frame already in flight goes to whichever consumer was current when it was
     * delivered, which is fine because frames carry their own timestamp.
     */
    fun setAnalyzer(analyzer: ((AnalysisFrame) -> Unit)?) {
        consumer = analyzer
    }

    /**
     * Stops delivery without releasing the executor. Idempotent.
     *
     * This is what the session calls *before* it unbinds the use case: from here on a frame that is
     * still in flight is released instead of processed, so nothing is delivered into a session that
     * is coming apart, and no frame is left holding a buffer while the unbind runs.
     */
    fun stop() {
        if (!stopRequested.compareAndSet(false, true)) return
        dispatcher.stop()
        consumer = null
        Trace.info(
            Trace.AREA_CAMERA,
            "analysis.stopped",
            "frames=" + framesReceived.get() + " delivered=" + framesDelivered.get() +
                " sensor=" + sensorOrientation + "deg",
        )
    }

    /**
     * Stops delivery and ends the analysis thread. Idempotent.
     *
     * Graceful `shutdown()` rather than `shutdownNow()`: see the class KDoc - a discarded frame
     * would be a leaked proxy. Safe to call before [stop]; safe to call twice.
     */
    fun shutdown() {
        if (!shutdownRequested.compareAndSet(false, true)) return
        stop()
        analysisExecutor.shutdown()
    }

    /**
     * The one place an accepted frame is handled.
     *
     * It does *not* close the proxy: the close belongs to [FrameDispatcher.handle]'s `finally`, so
     * that the rejected and the never-started paths are covered by the same code. A consumer that
     * throws propagates to the dispatcher, which logs it and releases the frame.
     */
    private fun processFrame(frame: ImageProxyFrame) {
        framesReceived.incrementAndGet()
        val currentConsumer = consumer ?: return
        val copied = copyFrame(frame) ?: return
        logFrame(copied)
        currentConsumer(copied)
        framesDelivered.incrementAndGet()
    }

    /**
     * Writes the first frame, then at most one frame line per [FRAME_LOG_INTERVAL_MS].
     *
     * The throttle is the reason this is not a line per frame: see [lastFrameLogElapsedMs]. The
     * first line carries the size and rotation, which is what says whether the detector is being
     * handed the buffer the mapper thinks it is - the single most common cause of a guidance box in
     * the wrong place.
     */
    private fun logFrame(frame: AnalysisFrame) {
        val now = SystemClock.elapsedRealtime()
        val first = lastFrameLogElapsedMs < 0L
        if (!first && now - lastFrameLogElapsedMs < FRAME_LOG_INTERVAL_MS) return
        lastFrameLogElapsedMs = now
        Trace.info(
            Trace.AREA_CAMERA,
            if (first) "analysis.first-frame" else "analysis.frames",
            "size=" + frame.width + "x" + frame.height +
                " rotation=" + frame.rotationDegrees + "deg" +
                " sensor=" + frame.sensorOrientation + "deg" +
                " received=" + framesReceived.get() +
                " (one line per second after the first; see AnalysisController)",
        )
    }

    /**
     * Copies the Y plane of [proxy] into a tightly packed array.
     *
     * Why a copy: the proxy's buffer is recycled as soon as the analyser returns, so handing the
     * buffer to the coach would be handing it memory that the next frame overwrites mid-detection.
     *
     * Why tightly packed: `rowStride` is usually larger than `width` (the Y plane is padded to a
     * hardware-friendly boundary), so copying the raw buffer would give the coach an array whose
     * rows do not line up with `width`. Packing here means every downstream consumer can index with
     * `y * width + x` and be right.
     *
     * @return the copied plane, or null when the frame is unusable (no planes, degenerate
     *   dimensions, or a truncated plane). Null means "skip this frame"; the caller still releases
     *   the frame, because the release is the dispatcher's and not this function's.
     */
    private fun copyFrame(frame: ImageProxyFrame): AnalysisFrame? {
        val proxy = frame.proxy
        val width = proxy.width
        val height = proxy.height
        if (width <= 0 || height <= 0) {
            Trace.warn(
                Trace.AREA_CAMERA,
                "analysis.frame-unusable",
                "degenerate frame size " + width + "x" + height + "; skipped",
            )
            return null
        }
        val planes = proxy.planes
        if (planes.isEmpty()) {
            Log.w(TAG, "Frame arrived with no image planes; skipping it")
            Trace.warn(Trace.AREA_CAMERA, "analysis.frame-unusable", "no image planes; frame skipped")
            return null
        }

        val yPlane = planes[0]
        val rowStride = yPlane.rowStride
        val pixelStride = yPlane.pixelStride
        if (rowStride <= 0 || pixelStride <= 0) {
            Log.w(TAG, "Frame has an unusable Y plane stride (row=$rowStride, pixel=$pixelStride)")
            Trace.warn(
                Trace.AREA_CAMERA,
                "analysis.frame-unusable",
                "Y plane stride row=" + rowStride + " pixel=" + pixelStride + "; frame skipped",
            )
            return null
        }

        // duplicate() so the plane's own position/mark are left untouched for CameraX to reuse.
        val source = yPlane.buffer.duplicate()
        val limit = source.limit()
        val luma = ByteArray(width * height)

        if (pixelStride == 1 && rowStride == width) {
            // Unpadded plane: one bulk read, which is the common case for the 640x480 target.
            val readable = minOf(limit, luma.size)
            if (readable < luma.size) {
                Log.w(TAG, "Y plane is shorter than the frame it describes; skipping the frame")
                Trace.warn(
                    Trace.AREA_CAMERA,
                    "analysis.frame-unusable",
                    "Y plane shorter than the frame (" + readable + " of " + luma.size + "); skipped",
                )
                return null
            }
            // Relative bulk get, so the position is rewound on the duplicate first. Rewinding the
            // duplicate is safe: the plane's own buffer is untouched.
            source.position(0)
            source.get(luma, 0, readable)
        } else {
            for (row in 0 until height) {
                val rowStart = row * rowStride
                val rowOutput = row * width
                for (column in 0 until width) {
                    val index = rowStart + column * pixelStride
                    if (index >= limit) {
                        Log.w(TAG, "Y plane ended mid-frame at row $row; skipping the frame")
                        Trace.warn(
                            Trace.AREA_CAMERA,
                            "analysis.frame-unusable",
                            "Y plane ended mid-frame at row " + row + "; skipped",
                        )
                        return null
                    }
                    luma[rowOutput + column] = source.get(index)
                }
            }
        }

        val imageInfo = proxy.imageInfo
        return AnalysisFrame(
            width = width,
            height = height,
            luma = luma,
            // Display-relative, already composed by CameraX from the use case's targetRotation and
            // the sensor orientation. This is the number the detector needs, not the raw sensor
            // angle - the raw angle is carried separately for FrameMapper.
            rotationDegrees = imageInfo.rotationDegrees,
            // ImageProxy reports nanoseconds; the coach works in milliseconds.
            timestampMs = frameClock.timeNs(
                imageInfo.timestamp, SystemClock.elapsedRealtimeNanos(), SystemClock.uptimeMillis() * NANOS_PER_MILLI,
            ) / NANOS_PER_MILLI,
            sensorOrientation = sensorOrientation,
            readColour = { size -> if (frame.isReleased) null else readColour(proxy, size) },
        )
    }

    private fun readColour(proxy: ImageProxy, size: Int): IntArray? {
        if (proxy.planes.size < 3) return null
        val (y, u, v) = proxy.planes.map { YuvPlane(it.buffer, it.rowStride, it.pixelStride) }
        return YuvColour.upright(y, u, v, proxy.width, proxy.height, proxy.imageInfo.rotationDegrees, size)
    }

    private companion object {
        const val TAG = "AnalysisController"
        const val THREAD_NAME = "sightline-analysis"
        const val NANOS_PER_MILLI = 1_000_000L

        /**
         * How often a delivered frame may write a trace line, in milliseconds.
         *
         * One per second: fast enough to show a stall or a size change while the user is still
         * looking at the screen, slow enough that a five-minute session costs 300 lines out of the
         * 2000-event ring instead of 9000.
         */
        const val FRAME_LOG_INTERVAL_MS = 1000L
    }
}

/**
 * An [ImageProxy] seen as a [ReleasableFrame]: one close, ever.
 *
 * The `AtomicBoolean` is not redundant with the dispatcher's single-release rule. CameraX delivers
 * on its own thread while the analysis thread may still be finishing the previous frame, so "one
 * path, one close" is a property of code that runs on two threads; a guard that makes `close()`
 * idempotent is cheap insurance against a future path that releases a frame twice, and a second
 * `close()` on a pooled buffer is a corruption, not a no-op.
 */
private class ImageProxyFrame(val proxy: ImageProxy) : ReleasableFrame {

    private val released = AtomicBoolean(false)

    val isReleased: Boolean get() = released.get()

    override fun release() {
        if (!released.compareAndSet(false, true)) return
        proxy.close()
    }
}
