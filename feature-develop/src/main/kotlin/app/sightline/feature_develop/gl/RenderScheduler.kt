package app.sightline.feature_develop.gl

import java.util.concurrent.CopyOnWriteArrayList

/**
 * One rendered frame, reported to [FrameListener]s so the UI can show progress and so a caller can
 * tell "the preview is up to date" from "the preview is about to be up to date".
 *
 * [sequence] counts frames, not requests: frame 7 is the seventh frame this scheduler has been told
 * about, whatever happened to the requests in between. [contextGeneration] is the host's GL context
 * generation, so a frame rendered after a context loss is distinguishable from one rendered before
 * it - which is exactly what you need when a preview goes black on resume.
 */
data class RenderedFrame<T>(
    val request: T,
    val sequence: Long,
    val contextGeneration: Int,
    val renderedAtNanos: Long
)

/** Receives every frame the host finishes. Called on the render thread. */
fun interface FrameListener<T> {
    fun onFrameRendered(frame: RenderedFrame<T>)
}

/**
 * A handle on one submitted request.
 *
 * Its whole purpose is [cancel]: a request that is no longer wanted (the user dragged back to where
 * they started, the screen was closed) must be droppable before it becomes a frame, and the caller
 * must be able to tell whether the drop succeeded.
 */
class RenderJob<T> internal constructor(
    internal val request: T,
    val sequence: Long,
    private val owner: RenderScheduler<T>
) {

    /** Where a job is in its life. A job never goes back to [PENDING]. */
    enum class State {
        /** Queued; will be rendered if it is still the newest when the next frame comes. */
        PENDING,

        /** Handed to the renderer; it is now somebody else's problem. */
        CLAIMED,

        /** Dropped by its owner before it could be rendered. */
        CANCELLED,

        /** Dropped because a newer request arrived. The normal fate of a slider tick. */
        SUPERSEDED
    }

    @Volatile
    internal var state: State = State.PENDING

    /** True while this request can still become a frame. */
    val isPending: Boolean
        get() = state == State.PENDING

    /** True once this request can no longer become a frame, for any reason. */
    val isDropped: Boolean
        get() = state == State.CANCELLED || state == State.SUPERSEDED

    /**
     * Drops this request. Returns false if it was no longer pending, so the caller can tell a real
     * cancellation from one that arrived too late (the frame has already been handed to the renderer).
     */
    fun cancel(): Boolean = owner.cancel(this)
}

/**
 * Latest-wins frame coalescing for the preview.
 *
 * WHY THIS EXISTS
 *
 * A slider drag produces a recipe per touch event - sixty a second, sometimes more on a 120 Hz panel.
 * Rendering all of them is worse than useless: each one is already stale by the time it reaches the
 * GPU, the queue grows, and the picture the user finally sees lags their finger by a quarter of a
 * second. What the preview actually needs is "show me the newest state as soon as you can", which is
 * a one-slot mailbox, not a queue.
 *
 * So this class keeps exactly one pending request. [submit] replaces the pending one and records that
 * it coalesced; [poll] hands the newest one to the renderer and clears the slot. A hundred submits
 * between two frames produce one frame, and that frame is the hundredth.
 *
 * WHY IT IS PURE
 *
 * No GL, no Android, no coroutines, no clock of its own (the clock is injected). The whole policy -
 * coalescing, the vsync gate, cancellation, the counters a debug overlay reads - is therefore
 * assertable in a plain JVM test, which is the only way to check "renders far fewer frames" without
 * a phone in your hand. `RenderSchedulerTest` covers it.
 *
 * THREADING
 *
 * Safe from any thread: [submit] and [cancel] come from the UI thread, [poll] and [onFrameRendered]
 * from the render thread. The lock here protects the mailbox, and nothing else - it is emphatically
 * not a lock around GL, which no lock can make safe (see the ownership note in `RenderHost`).
 *
 * @param minFrameIntervalNanos the shortest gap between two frames this scheduler will hand out. One
 *   vsync by default. The gate matters when the loop is driven by touch events rather than by vsync:
 *   without it, a 240 Hz touch panel would ask for 240 frames a second and the GPU would spend the
 *   whole budget on frames the display never shows. Set it to 0 to disable.
 * @param nanoClock monotonic nanoseconds. Injected so tests do not have to sleep.
 */
class RenderScheduler<T>(
    private val minFrameIntervalNanos: Long = DEFAULT_MIN_FRAME_INTERVAL_NANOS,
    private val nanoClock: () -> Long = { System.nanoTime() }
) {

    private val lock = Any()

    private var pendingJob: RenderJob<T>? = null

    private var nextSequence: Long = 1

    /** Start time of the last frame handed out, or [NEVER] before the first. */
    private var lastFrameStartNanos: Long = NEVER

    private var coalescedCount: Long = 0
    private var renderedCount: Long = 0
    private var cancelledCount: Long = 0

    private val listeners = CopyOnWriteArrayList<FrameListener<T>>()

    init {
        if (minFrameIntervalNanos < 0) {
            throw IllegalArgumentException(
                "minFrameIntervalNanos must be non-negative, was $minFrameIntervalNanos"
            )
        }
    }

    /** Requests dropped because a newer one replaced them. A slider drag makes this climb fast. */
    val coalesced: Long
        get() = synchronized(lock) { coalescedCount }

    /** Frames reported through [onFrameRendered]. */
    val rendered: Long
        get() = synchronized(lock) { renderedCount }

    /** Requests dropped by [RenderJob.cancel] or [cancelAll]. */
    val cancelled: Long
        get() = synchronized(lock) { cancelledCount }

    /** True when a request is waiting for a frame. */
    fun hasPending(): Boolean = synchronized(lock) { pendingJob != null }

    /**
     * Queues [request] as the newest state to render, replacing any request that has not been polled.
     *
     * Returns a handle so the caller can cancel it. The replaced request is marked
     * [RenderJob.State.SUPERSEDED] rather than cancelled: nothing went wrong, the world simply moved
     * on, and a debug overlay should be able to tell those two apart.
     */
    fun submit(request: T): RenderJob<T> = synchronized(lock) {
        val previous = pendingJob
        if (previous != null) {
            previous.state = RenderJob.State.SUPERSEDED
            coalescedCount++
        }
        val job = RenderJob(request, nextSequence, this)
        nextSequence++
        pendingJob = job
        job
    }

    /**
     * Takes the newest pending request if a frame may start now, otherwise returns null.
     *
     * Null means "no frame this time", for one of two reasons the caller must handle differently:
     * nothing is pending (do nothing), or a frame started less than [minFrameIntervalNanos] ago (ask
     * to be called again on the next vsync, or the request will sit in the mailbox until the next
     * unrelated event wakes the loop). [hasPending] distinguishes them.
     *
     * A request that is held back by the gate stays pending: the gate delays a frame, it never loses
     * one.
     */
    fun poll(): T? = synchronized(lock) {
        val job = pendingJob ?: return@synchronized null
        val now = nanoClock()
        if (lastFrameStartNanos != NEVER && now - lastFrameStartNanos < minFrameIntervalNanos) {
            return@synchronized null
        }
        pendingJob = null
        job.state = RenderJob.State.CLAIMED
        lastFrameStartNanos = now
        job.request
    }

    /**
     * Reports a finished frame to every [FrameListener].
     *
     * Called by the host after the draw, on the render thread. Listeners are iterated from a
     * copy-on-write list so a listener that adds or removes a listener (a composition that goes away
     * mid-frame) cannot corrupt the iteration.
     */
    fun onFrameRendered(request: T, contextGeneration: Int) {
        val sequence = synchronized(lock) {
            renderedCount++
            renderedCount
        }
        val frame = RenderedFrame(request, sequence, contextGeneration, nanoClock())
        for (listener in listeners) {
            listener.onFrameRendered(frame)
        }
    }

    /** Registers [listener]. Returns false if it was already registered. */
    fun addFrameListener(listener: FrameListener<T>): Boolean = listeners.addIfAbsent(listener)

    /** Unregisters [listener]. Returns false if it was not registered. */
    fun removeFrameListener(listener: FrameListener<T>): Boolean = listeners.remove(listener)

    /** Drops the pending request, if any. Returns true if one was dropped. */
    fun cancelAll(): Boolean = synchronized(lock) {
        val job = pendingJob ?: return@synchronized false
        pendingJob = null
        job.state = RenderJob.State.CANCELLED
        cancelledCount++
        true
    }

    /** Drops [job] if it is still the pending one. Called through [RenderJob.cancel]. */
    internal fun cancel(job: RenderJob<T>): Boolean = synchronized(lock) {
        if (job.state != RenderJob.State.PENDING) {
            return@synchronized false
        }
        job.state = RenderJob.State.CANCELLED
        if (pendingJob === job) {
            pendingJob = null
        }
        cancelledCount++
        true
    }

    companion object {

        /** One frame per 60 Hz vsync. */
        const val DEFAULT_MIN_FRAME_INTERVAL_NANOS: Long = 16_666_667L

        /** Sentinel for "no frame has started yet"; never used in arithmetic. */
        private const val NEVER: Long = Long.MIN_VALUE
    }
}
