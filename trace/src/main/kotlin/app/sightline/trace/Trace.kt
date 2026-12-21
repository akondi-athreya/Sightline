package app.sightline.trace

import java.io.File

/**
 * The one trace instance in the process.
 *
 * ## Why an `object` and not an injected dependency
 *
 * Every seam that needs to write a line is already deep inside a camera callback, a Compose effect
 * or a `suspend` function whose signature is fixed by the module that owns it. Threading a recorder
 * through `CameraSession`, `CoachViewModel`, the analyser and the viewfinder would change four
 * public constructors and every call site of them - a large, risky refactor of code that is already
 * working - in exchange for testability the recorder does not need, because the recorder is itself
 * tested directly with a fake clock. A process-wide singleton is the standard shape for a logger
 * for exactly this reason, and it is the reason [recorder] is replaceable: a test that wants a
 * pinned clock installs its own instance and puts the default back afterwards.
 *
 * ## Why it is safe before anything exists
 *
 * Nothing here touches the filesystem until [flushTo] is called with a file, so the object is
 * usable from the very first line of the process - before the app's directories exist, before any
 * `Context` has been obtained, and on a JVM with no Android runtime at all. That matters because
 * the most interesting events (a bind that fails, a permission that is refused) happen before any
 * of the app's own storage is ready.
 *
 * ## Never-throw
 *
 * Every function here delegates to a [TraceRecorder], whose public methods already absorb their own
 * failures. These wrappers add one more guard so that even a recorder that was replaced with a
 * hostile implementation cannot break a caller: see the "never throw into the caller" rule on
 * [TraceRecorder].
 */
object Trace {

    /** The area label for camera work; used by `CameraSession` and the analysis pipeline. */
    const val AREA_CAMERA: String = "camera"

    /** The area label for the coach bridge. */
    const val AREA_COACH: String = "coach"

    /** The area label for user-visible controls and navigation. */
    const val AREA_UI: String = "ui"

    /** The area label for the self-test. */
    const val AREA_SELFTEST: String = "selftest"

    /**
     * The recorder in use.
     *
     * `@Volatile` because a test may replace it while a camera thread is writing through it: the
     * field must be either the old instance or the new one, never a torn reference. Production code
     * never assigns to this; only [install] does.
     */
    @Volatile
    var recorder: TraceRecorder = TraceRecorder()
        private set

    /**
     * Replaces the recorder, returning the one that was there.
     *
     * For tests and for the app's startup wiring (which installs a recorder whose failure hook
     * writes to logcat). The previous instance is returned so a test can restore it, and so the
     * caller can still read what was recorded before the swap.
     *
     * @param replacement the recorder to use from now on.
     * @return the recorder that was installed before this call.
     */
    fun install(replacement: TraceRecorder): TraceRecorder {
        val previous = recorder
        recorder = replacement
        return previous
    }

    /** Records an ordinary event. See [TraceRecorder.info]. */
    fun info(area: String, event: String, detail: String? = null) {
        try {
            recorder.info(area, event, detail)
        } catch (ignored: Throwable) {
            // The recorder already absorbs its own failures; this is the belt-and-braces case of a
            // replaced recorder that throws. A trace call must never be the reason a tap does
            // nothing, so the failure stops here - counted, never propagated.
            swallow(ignored)
        }
    }

    /** Records a non-fatal problem. See [TraceRecorder.warn]. */
    fun warn(area: String, event: String, detail: String? = null) {
        try {
            recorder.warn(area, event, detail)
        } catch (ignored: Throwable) {
            swallow(ignored)
        }
    }

    /** Records a failure with its exception class and message. See [TraceRecorder.error]. */
    fun error(area: String, event: String, throwable: Throwable, detail: String? = null) {
        try {
            recorder.error(area, event, throwable, detail)
        } catch (ignored: Throwable) {
            swallow(ignored)
        }
    }

    /** Everything held, oldest first. */
    fun snapshot(): List<TraceEvent> = try {
        recorder.snapshot()
    } catch (ignored: Throwable) {
        swallow(ignored)
        emptyList()
    }

    /** Discards everything held. */
    fun clear() {
        try {
            recorder.clear()
        } catch (ignored: Throwable) {
            swallow(ignored)
        }
    }

    /** Appends the events not yet written to [file]. See [TraceRecorder.flushTo]. */
    fun flushTo(file: File): Boolean = try {
        recorder.flushTo(file)
    } catch (ignored: Throwable) {
        swallow(ignored)
        false
    }

    /** How many events the ring has discarded. */
    fun droppedCount(): Int = try {
        recorder.droppedCount()
    } catch (ignored: Throwable) {
        swallow(ignored)
        0
    }

    /**
     * How many trace calls were abandoned because the recorder itself threw.
     *
     * Zero on every healthy session. A non-zero value here means the trace is incomplete and the
     * reader should not treat a missing event as evidence that nothing happened.
     */
    fun swallowedFailureCount(): Int = swallowedFailures

    /** Counts a failure that was absorbed rather than propagated. */
    private fun swallow(throwable: Throwable) {
        // Both the count and the last summary are kept, because "the trace failed 12 times" without
        // a reason is a fact the developer cannot act on.
        swallowedFailures++
        lastSwallowedFailure = throwable.javaClass.name + ": " + (throwable.message ?: "no message")
    }

    /** The last failure absorbed by [swallow], or null when none happened. */
    fun lastSwallowedFailure(): String? = lastSwallowedFailure

    @Volatile
    private var swallowedFailures: Int = 0

    @Volatile
    private var lastSwallowedFailure: String? = null
}
