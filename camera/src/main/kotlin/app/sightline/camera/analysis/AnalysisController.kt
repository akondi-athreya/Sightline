package app.sightline.camera.analysis

import android.os.SystemClock
import android.util.Log
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import app.sightline.trace.Trace
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException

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
 * Every `ImageProxy` delivered to this class is closed in a `finally` block, on every path: normal
 * return, no consumer attached, a frame that could not be copied, and an exception thrown by the
 * coach's own consumer. This is not defensive style, it is a hard requirement of the CameraX
 * contract. The proxy owns a buffer from a small, fixed pool; until it is closed the buffer is not
 * returned to the pool, and with KEEP_ONLY_LATEST the pipeline stops delivering frames once that
 * pool is exhausted. The symptom is not an exception - it is a preview that freezes a few seconds
 * into the session and never recovers, which is the single most common bug in CameraX analysis
 * code and the reason this rule is spelled out rather than assumed.
 *
 * The coach's consumer is called *inside* that `try`, so a consumer that throws (or returns early)
 * still cannot leak the proxy, and the throw is logged rather than allowed to kill CameraX's
 * analysis thread. A pipeline that dies on one bad frame is worse than one that skips it.
 *
 * ## Threading
 *
 * - [imageAnalysis] is configured once, in the constructor, with this instance's own
 *   single-thread executor - never the camera's executor and never the main thread. Analysis is a
 *   per-pixel loop; running it on main would drop frames on the UI thread, and running it on the
 *   camera's executor would serialise it behind preview delivery.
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
 * teardown. It marks the controller stopped, drops the consumer, and calls
 * [ExecutorService.shutdown] - *not* `shutdownNow`. `shutdownNow` discards queued work, and a
 * discarded frame is a frame whose `ImageProxy` is never closed; the graceful shutdown lets the at
 * most one in-flight frame finish, which is exactly the frame that closes its own proxy.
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
     * Single-thread executor for analysis. Created eagerly but idle until the first frame, because
     * a `ThreadPoolExecutor` does not start its thread until a task is submitted - so a session
     * that never receives a frame never costs a thread.
     */
    private val analysisExecutor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, THREAD_NAME).apply {
            // Daemon so a bug in teardown cannot pin the process; priority slightly below normal so
            // a detector pass never outranks the render thread that is drawing the preview.
            isDaemon = true
            priority = Thread.NORM_PRIORITY - 1
        }
    }

    /**
     * The executor handed to CameraX. It exists so that a frame arriving after [shutdown] cannot
     * surface as a `RejectedExecutionException` on the camera's thread: the rejection is caught and
     * the frame is released inline instead. See [handleFrame] - the inline run only ever closes the
     * proxy, because [stopped] is already true by then.
     */
    private val dispatchExecutor: Executor = Executor { command ->
        try {
            analysisExecutor.execute(command)
        } catch (rejected: RejectedExecutionException) {
            Log.w(
                TAG,
                "Analysis executor is shut down; releasing the pending frame on the delivering thread",
                rejected,
            )
            Trace.error(
                Trace.AREA_CAMERA,
                "analysis.frame-after-stop",
                rejected,
                "released on the delivering thread",
            )
            // Runs the same command, which is handleFrame: stopped is true, so it closes the proxy
            // and returns without touching the buffer. One frame, once, at teardown.
            command.run()
        }
    }

    /** The coach's consumer, or null when nothing is listening. Replaced wholesale, never mutated. */
    @Volatile
    private var consumer: ((AnalysisFrame) -> Unit)? = null

    /** Set once by [stop]; makes the analysis thread drain and release instead of processing. */
    @Volatile
    private var stopped: Boolean = false

    /** True once [stop] or [shutdown] has run. A stopped controller never delivers another frame. */
    val isStopped: Boolean
        get() = stopped

    /**
     * How many frames this controller has been handed, and how many it delivered.
     *
     * The difference is the whole answer to "the coach shows nothing": frames arriving but never
     * delivered means the copy failed, and no frames at all means the use case is not producing.
     * Both are reported when the controller stops.
     */
    private var framesReceived: Long = 0L

    private var framesDelivered: Long = 0L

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
        imageAnalysis.setAnalyzer(dispatchExecutor) { proxy: ImageProxy -> handleFrame(proxy) }
    }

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
     * Stops delivery without releasing the executor.
     *
     * Used when the pipeline must go quiet but the object may still be inspected; the session
     * teardown calls [shutdown] instead, which also ends the thread.
     */
    fun stop() {
        stopped = true
        consumer = null
        Trace.info(
            Trace.AREA_CAMERA,
            "analysis.stopped",
            "frames=" + framesReceived + " delivered=" + framesDelivered +
                " sensor=" + sensorOrientation + "deg",
        )
    }

    /**
     * Stops delivery and ends the analysis thread. Idempotent.
     *
     * Graceful `shutdown()` rather than `shutdownNow()`: see the class KDoc - a discarded frame
     * would be a leaked proxy.
     */
    fun shutdown() {
        stop()
        analysisExecutor.shutdown()
    }

    /**
     * The one place a frame is handled. Closes [proxy] on every exit path.
     *
     * Order matters: the stopped check and the consumer check both happen *inside* the `try`, so an
     * early return still runs the `finally` and still releases the buffer.
     */
    private fun handleFrame(proxy: ImageProxy) {
        try {
            if (stopped) return
            framesReceived++
            val currentConsumer = consumer ?: return
            val frame = copyFrame(proxy) ?: return
            logFrame(frame)
            try {
                currentConsumer(frame)
                framesDelivered++
            } catch (throwable: Throwable) {
                // A consumer that throws is a bug in the coach, not a reason to stop the camera.
                // Logged with the class so the offending throwable is identifiable, then the next
                // frame is processed normally.
                Log.w(TAG, "Analysis consumer failed on one frame; continuing", throwable)
                Trace.error(Trace.AREA_CAMERA, "analysis.error", throwable, "one frame skipped")
            }
        } finally {
            // The rule. Nothing below this line may throw, and nothing above it may skip it.
            proxy.close()
        }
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
                " received=" + framesReceived +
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
     * `y * width + x` and be right, and [LumaHistogram] can treat the array as a flat pixel list.
     *
     * @return the copied plane, or null when the frame is unusable (no planes, degenerate
     *   dimensions, or a truncated plane). Null means "skip this frame"; the caller still closes
     *   the proxy.
     */
    private fun copyFrame(proxy: ImageProxy): AnalysisFrame? {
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
            timestampMs = imageInfo.timestamp / NANOS_PER_MILLI,
            sensorOrientation = sensorOrientation,
        )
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
