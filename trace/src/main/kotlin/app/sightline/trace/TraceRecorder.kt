package app.sightline.trace

import java.io.File
import java.io.IOException
import java.nio.charset.StandardCharsets

/**
 * A bounded, thread-safe, never-throwing record of what the camera did this session.
 *
 * WHY it exists: a camera bug on a phone the developer does not own is otherwise invisible. Logcat
 * is not available to the person holding the phone, and asking them to reproduce it while typing is
 * not a plan. This keeps the last couple of thousand things the session path did, in memory, so the
 * self-test screen can dump it into one file that a user can mail back.
 *
 * ## Why the cap is 2000
 *
 * The buffer has to survive the whole session in a process that is already holding camera buffers,
 * a preview surface and an analysis pipeline, so it is measured in tens of kilobytes, not megabytes.
 * A [TraceEvent] is roughly 100 bytes of payload plus its strings, so 2000 events is on the order of
 * a few hundred kilobytes at worst and usually far less - affordable on a device with a 192 MB heap
 * where the alternative, an out-of-memory kill, destroys the very evidence we want. 2000 is also
 * more than enough: the instrumented call sites fire on bind, capture, analysis results, permission
 * and self-test transitions - not per frame at 30 fps - so a session reaches the cap only after a
 * genuinely long run, and by then the interesting events are the recent ones. When it does fill, the
 * oldest is discarded first and counted in [droppedCount], because a trace whose head is missing is
 * still useful while a trace whose tail is missing has lost the failure.
 *
 * ## Why the throttle
 *
 * The one path that *can* fire per frame is an analysis result or a preview callback. Without a
 * throttle, one stuck callback at 30 fps evicts the entire buffer in 66 seconds and the trace ends
 * up holding 2000 copies of the same line - which is strictly worse than holding 3. So an
 * [Level.INFO] event identical to the immediately preceding one, inside
 * [DEFAULT_THROTTLE_WINDOW_MS], is dropped and counted in [throttledCount]. Only INFO: a repeated
 * WARN or ERROR is exactly the thing a reader needs to see repeated, so severity is never throttled.
 * The window is measured from the last *recorded* event, not the last suppressed one, so a stream
 * that never stops still leaves a periodic marker rather than going silent for the session.
 *
 * ## Why nothing here may throw
 *
 * This is a diagnostic that runs inside the camera's hot path. A logging failure that propagates
 * takes down a preview or a capture - the user loses their shot because the logger tripped - which
 * is a strictly worse outcome than losing the log line. Every public method therefore catches
 * `Throwable`, increments [failureCount] and returns a harmless value: an empty snapshot, a zero
 * byte count. The counter is the honest part: it is printed in the report header as `absorbed`, so
 * a silently degraded trace cannot look like a clean one.
 *
 * ## Testability
 *
 * Both clocks are constructor parameters. Wall time and elapsed time come from different sources
 * (a wall clock can step, an elapsed clock cannot), and injecting them lets a JVM test move time by
 * exactly 12 345 ms and assert on the rendered column, which is not possible against
 * `System.currentTimeMillis`.
 *
 * @param capacity the ring buffer's cap. Values below one are raised to one rather than rejected:
 *   this is constructed during camera startup, where throwing is the failure mode we are avoiding.
 * @param throttleWindowMs the identical-[Level.INFO] suppression window; zero disables the throttle.
 * @param wallClockMs wall-clock source for [TraceEvent.atMs].
 * @param elapsedClockMs monotonic source for [TraceEvent.sinceStartMs], in milliseconds.
 */
class TraceRecorder(
    capacity: Int = DEFAULT_CAPACITY,
    private val throttleWindowMs: Long = DEFAULT_THROTTLE_WINDOW_MS,
    private val wallClockMs: () -> Long = { System.currentTimeMillis() },
    private val elapsedClockMs: () -> Long = { System.nanoTime() / NANOS_PER_MILLI },
) {

    /** The effective cap, after the guard in the constructor. */
    val capacity: Int = capacity.coerceAtLeast(1)

    private val buffer: ArrayDeque<TraceEvent> = ArrayDeque(this.capacity)
    private val startedAtMs: Long = wallClockMs()
    private val originElapsedMs: Long = elapsedClockMs()

    private var droppedEvents: Int = 0
    private var throttledEvents: Int = 0
    private var absorbedFailures: Int = 0
    private var flushedEvents: Int = 0
    private var lastInfoKey: String? = null
    private var lastInfoAtMs: Long = 0L

    /** How many events were discarded because the buffer was full. Never negative. */
    @Synchronized
    fun droppedCount(): Int = droppedEvents

    /** How many repeated identical [Level.INFO] events were suppressed by the throttle. */
    val throttledCount: Int
        @Synchronized get() = throttledEvents

    /** How many times a public method caught a `Throwable` and carried on. Non-zero means degraded. */
    val failureCount: Int
        @Synchronized get() = absorbedFailures

    /** How many events the buffer currently holds. */
    val eventCount: Int
        @Synchronized get() = buffer.size

    /** Wall-clock creation time, which the report prints as the trace's start. */
    val startMs: Long
        get() = startedAtMs

    /**
     * Records an [Level.INFO] event.
     *
     * @param area the subsystem, one of the `Trace.AREA_*` constants.
     * @param event the stable name of what happened.
     * @param detail free text; folded to one line and clipped to [MAX_DETAIL_LENGTH].
     */
    @Synchronized
    fun info(area: String, event: String, detail: String? = null) {
        absorb(Unit) { record(Level.INFO, area, event, detail, null) }
    }

    /**
     * Records a [Level.WARN] event: something recovered from, worth seeing in a report.
     *
     * Never throttled, because a warning that repeats is a warning the reader needs to see repeat.
     */
    @Synchronized
    fun warn(area: String, event: String, detail: String? = null) {
        absorb(Unit) { record(Level.WARN, area, event, detail, null) }
    }

    /**
     * Records a [Level.ERROR] event, optionally with the `Throwable` that was swallowed.
     *
     * WHY the throwable is a parameter and not caught here: the caller is the one that decided to
     * survive the exception, so the caller is the one that has it. Passing it in is what puts the
     * exception's class name into the detail, which is the field a reader greps for.
     *
     * @param detail what was being attempted; may be null.
     * @param throwable the exception that was absorbed, whose class and message are appended to the
     *   detail; may be null.
     */
    @Synchronized
    fun error(area: String, event: String, throwable: Throwable, detail: String? = null) {
        absorb(Unit) { record(Level.ERROR, area, event, detail, throwable) }
    }

    /**
     * Records a [Level.ERROR] event whose detail is entirely the exception.
     *
     * This overload exists so a call site that has only a `Throwable` can write
     * `error(area, event, throwable)` without a dummy null. A literal `null` third argument binds
     * to this overload rather than to the detail one - Kotlin prefers the candidate that uses no
     * default arguments - and records an error with no detail, which is the same outcome either
     * way. Both call shapes are exercised in `TraceRecorderTest`.
     */
    @Synchronized
    fun error(area: String, event: String, detail: String? = null) {
        absorb(Unit) { record(Level.ERROR, area, event, detail, null) }
    }

    /**
     * A copy of the buffer, oldest event first.
     *
     * WHY a copy and not the live list: the caller renders it on a different thread while the camera
     * thread keeps appending. A copy taken under the lock is the only way the report can be
     * internally consistent - header counts and body from the same instant.
     */
    @Synchronized
    fun snapshot(): List<TraceEvent> = absorb(emptyList()) { buffer.toList() }

    /**
     * Empties the buffer and resets every counter.
     *
     * The counters go with the events on purpose: after a clear, the buffer holds nothing and a
     * header claiming 1880 dropped events would describe a document that no longer exists. The
     * clocks are not reset, so elapsed time keeps meaning "since the recorder was created".
     */
    @Synchronized
    fun clear() {
        absorb(Unit) {
            buffer.clear()
            droppedEvents = 0
            throttledEvents = 0
            absorbedFailures = 0
            flushedEvents = 0
            lastInfoKey = null
            lastInfoAtMs = 0L
        }
    }

    /**
     * Appends the events recorded since the last flush to [file], one rendered line each, and
     * returns how many were written.
     *
     * WHY append rather than overwrite: a long session can be flushed more than once (the self-test
     * screen, then a share action), and a second flush that truncated the file would silently
     * destroy the earlier half of the trace. The flushed cursor advances only on success, so a
     * failed write leaves the events pending rather than losing them.
     *
     * The parent directory is created when missing. A path that cannot be written - a read-only
     * mount, a parent that is a regular file - returns 0 and increments [failureCount]; it does not
     * throw, because this is called from a UI action that must not crash.
     *
     * @return true when the file was written; false when there was nothing new or the write
     *   failed. The caller (the report exporter) only needs to know whether it may proceed.
     */
    @Synchronized
    fun flushTo(file: File): Boolean = absorb(false) {
        val pending = buffer.size - flushedEvents
        if (pending <= 0) {
            return@absorb false
        }
        val parent = file.parentFile
        if (parent != null && !parent.exists() && !parent.mkdirs() && !parent.exists()) {
            throw IOException("cannot create directory for the trace file")
        }
        val builder = StringBuilder(pending * 96)
        for (index in flushedEvents until buffer.size) {
            builder.append(TraceReport.formatLine(buffer[index])).append('\n')
        }
        file.appendText(builder.toString(), StandardCharsets.UTF_8)
        flushedEvents = buffer.size
        true
    }

    /**
     * [flushTo] for a path string, so a call site holding a path does not have to build a [File].
     */
    @Synchronized
    fun flushTo(path: String): Boolean = flushTo(File(path))

    /**
     * The counts to hand to [TraceReport], read under one lock so the header agrees with a
     * [snapshot] taken beside it.
     */
    @Synchronized
    fun summary(): TraceSummary = absorb(
        TraceSummary(capacity = capacity, startedAtMs = startedAtMs),
    ) {
        TraceSummary(
            recorded = buffer.size,
            dropped = droppedEvents,
            throttled = throttledEvents,
            failures = absorbedFailures,
            capacity = capacity,
            startedAtMs = startedAtMs,
            durationMs = elapsedClockMs() - originElapsedMs,
        )
    }

    private fun record(
        level: Level,
        area: String,
        event: String,
        detail: String?,
        throwable: Throwable?,
    ) {
        val now = wallClockMs()
        val folded = fold(detail, throwable)
        if (isThrottled(level, area, event, folded, now)) {
            throttledEvents += 1
            return
        }
        if (buffer.size >= capacity) {
            buffer.removeFirst()
            droppedEvents += 1
            // The flushed cursor is an offset into the buffer, so an eviction from the head moves
            // every remaining index down by one. Without this the next flush would re-emit one
            // event it had already written and skip one it had not.
            if (flushedEvents > 0) {
                flushedEvents -= 1
            }
        }
        buffer.addLast(
            TraceEvent(
                atMs = now,
                sinceStartMs = elapsedClockMs() - originElapsedMs,
                level = level,
                area = area,
                event = event,
                detail = folded,
            ),
        )
    }

    /**
     * True when [level] is INFO and this event repeats the previous one inside the window.
     *
     * Only the *immediately preceding* INFO is compared: the point is to collapse a stuck callback,
     * not to de-duplicate a whole session, and a map keyed by event name would grow without bound in
     * a process that must not grow.
     */
    private fun isThrottled(
        level: Level,
        area: String,
        event: String,
        detail: String?,
        nowMs: Long,
    ): Boolean {
        if (level != Level.INFO || throttleWindowMs <= 0L) {
            return false
        }
        val key = area + KEY_SEPARATOR + event + KEY_SEPARATOR + (detail ?: "")
        if (key == lastInfoKey && nowMs - lastInfoAtMs < throttleWindowMs) {
            return true
        }
        lastInfoKey = key
        lastInfoAtMs = nowMs
        return false
    }

    /**
     * One line, at most [MAX_DETAIL_LENGTH] characters, with the throwable's class name in it.
     *
     * WHY fold before clipping and not after: a detail that is clipped first can end in the middle
     * of a `\r\n`, leaving a stray `\n` that breaks the one-line-per-event contract and the whole
     * column alignment with it. Folding first means the clip can only ever cut visible text.
     *
     * The exception is rendered as `ClassSimpleName: message` rather than `toString()`, because
     * `toString()` repeats the package name and eats the 300-character budget that the message
     * needs. The simple name is what a reader greps for.
     */
    private fun fold(detail: String?, throwable: Throwable?): String? {
        val exceptionText = throwable?.let { throwable ->
            val name = throwable.javaClass.simpleName
            val message = throwable.message
            if (message.isNullOrBlank()) name else name + ": " + message
        }
        val parts = ArrayList<String>(2)
        if (!detail.isNullOrBlank()) {
            parts.add(detail)
        }
        if (!exceptionText.isNullOrBlank()) {
            parts.add(exceptionText)
        }
        if (parts.isEmpty()) {
            return null
        }
        val joined = parts.joinToString(EXCEPTION_SEPARATOR)
        val folded = joined
            .replace("\r\n", " ")
            .replace('\r', ' ')
            .replace('\n', ' ')
            .replace('\t', ' ')
            .trim()
        if (folded.isEmpty()) {
            return null
        }
        return TraceReport.clip(folded, MAX_DETAIL_LENGTH)
    }

    /**
     * Runs [block], returning [fallback] if it throws anything at all.
     *
     * The counter is incremented here rather than at each call site so there is exactly one place
     * where "we swallowed something" is decided, and so no catch block is ever empty.
     */
    private inline fun <T> absorb(fallback: T, block: () -> T): T {
        return try {
            block()
        } catch (error: Throwable) {
            absorbedFailures += 1
            fallback
        }
    }

    companion object {
        /**
         * The ring buffer's cap. See the class KDoc for why 2000.
         */
        const val DEFAULT_CAPACITY: Int = 2000

        /**
         * How much of a detail is kept.
         *
         * A camera exception can carry a full stack summary and a binder transaction can carry a
         * hex dump; either makes a line unreadable in a message preview, which is the only way this
         * document reaches the developer. 300 characters fits roughly two phone-width lines.
         */
        const val MAX_DETAIL_LENGTH: Int = 300

        /**
         * The identical-INFO suppression window.
         *
         * 100 ms is three frames at 30 fps: long enough that a per-frame callback collapses to ten
         * lines a second, short enough that a genuinely repeated user action half a second apart is
         * still visible as two events.
         */
        const val DEFAULT_THROTTLE_WINDOW_MS: Long = 100L

        private const val NANOS_PER_MILLI: Long = 1_000_000L
        private const val KEY_SEPARATOR: Char = '\u0000'
        private const val EXCEPTION_SEPARATOR: String = " | "
    }
}
