package app.sightline.trace

import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * The device a trace was recorded on.
 *
 * WHY this is an injected parameter and not read from `android.os.Build` inside the report: the
 * report has to be provable in a JVM unit test, and the moment this file imports the Android
 * framework that test needs Robolectric or a phone - which is the exact situation the session
 * recorder exists to escape. This mirrors `SelfTestDevice` in `app/selftest/SelfTestReport.kt`,
 * which the caller fills from `Build`; a test fills it with literals.
 *
 * @param versionName the app version, e.g. `0.9.3`. The trace is only useful beside the build it
 *   came from.
 * @param versionCode the integer version code, so two reports from the same `versionName` (a debug
 *   build and a release build) can still be told apart.
 * @param model the device model as the platform reports it.
 * @param sdkInt the API level, which decides which of the camera behaviours are even expected.
 * @param manufacturer the device manufacturer.
 */
data class TraceDevice(
    val versionName: String,
    val versionCode: Long,
    val model: String,
    val sdkInt: Int,
    val manufacturer: String = "",
    /** The OS release string, e.g. "14". Empty when the caller did not supply it. */
    val release: String = "",
    val screenWidthPx: Int = 0,
    val screenHeightPx: Int = 0,
    val screenWidthDp: Int = 0,
    val screenHeightDp: Int = 0,
    val minSdk: Int = 0,
)

/**
 * The counts a reader needs to know how much to trust the lines that follow.
 *
 * WHY these travel together instead of being read off the recorder: [TraceReport] must be pure, so
 * it takes facts and returns text. The recorder hands over a summary with [TraceRecorder.summary];
 * a test writes one by hand. A renderer that reached back into the live buffer could render a
 * document whose header disagrees with its own body.
 *
 * @param recorded how many events the buffer still holds.
 * @param dropped how many were discarded because the buffer was full. Non-zero is not a defect -
 *   it is the ring buffer doing its job - but it does mean the trace does not start at the start.
 * @param throttled how many repeated identical [Level.INFO] events were suppressed.
 * @param failures how many times a recorder method caught a `Throwable` and carried on. Non-zero
 *   means the trace is incomplete, and it is the only signal that the logger itself misbehaved.
 * @param capacity the ring buffer's cap, so a reader can judge [dropped].
 * @param startedAtMs wall-clock creation time of the recorder.
 * @param durationMs how long the recorder has been alive at the moment of the summary.
 */
data class TraceSummary(
    val recorded: Int = 0,
    val dropped: Int = 0,
    val throttled: Int = 0,
    val failures: Int = 0,
    val capacity: Int = TraceRecorder.DEFAULT_CAPACITY,
    val startedAtMs: Long = 0L,
    val durationMs: Long = 0L,
)

/**
 * Renders events as one aligned line each, as a plain-text document, and as JSON.
 *
 * WHY this is pure Kotlin with no Android imports and no `org.json`: the report is the only part of
 * the recorder that can be proven on the build machine, and `org.json` is a stub in a JVM unit test
 * that throws the moment it is touched. A hand-rolled writer is short, has no dependency, produces
 * exactly the documented shape, and - unlike a reflection-driven serialiser - can never start
 * emitting a different document because [TraceEvent] gained a field. The tests parse the output
 * with the real `org.json`, which is the check that the escaping is right.
 *
 * ## The line
 *
 * ```
 * +  12.345s  INFO  camera   bind                  detail
 * ```
 *
 * Fixed columns, in this order, with no trailing whitespace:
 *
 * | offset | width | field |
 * |---|---|---|
 * | 0 | 1 | sign, `+` or `-` |
 * | 1 | 7 | `sinceStartMs / 1000` at three decimals, right aligned |
 * | 8 | 1 | `s` |
 * | 9 | 2 | two spaces |
 * | 11 | 5 | level name, padded |
 * | 16 | 1 | space |
 * | 17 | 8 | area, padded |
 * | 25 | 1 | space |
 * | 26 | 21 | event, padded |
 * | 47 | 1 | space |
 * | 48 | - | detail, or nothing |
 */
object TraceReport {

    /** Bumped only when a reader would have to change to keep parsing. */
    const val SCHEMA_VERSION: Int = 1

    /** Width of the level column. `ERROR` is the longest level name, so five is exact. */
    const val LEVEL_COLUMN_WIDTH: Int = 5

    /**
     * Width of the area column.
     *
     * Eight is the width the `Trace.AREA_*` constants are written to (`selftest` and `analysis` are
     * exactly eight). A longer area is clipped rather than allowed to push the event column right,
     * because a report whose columns move is a report nobody can diff.
     */
    const val AREA_COLUMN_WIDTH: Int = 8

    /**
     * Width of the event column.
     *
     * Twenty-one fits the longest event name the instrumented call sites use (`capture_request`)
     * with room to spare, and keeps the detail column inside a phone-width monospace view at 9 px
     * per character.
     */
    const val EVENT_COLUMN_WIDTH: Int = 21

    /** Characters before the detail column: sign + number + `s` + 2 + level + 1 + area + 1 + event + 1. */
    const val LINE_PREFIX_WIDTH: Int = 48

    /** Starts the optional self-test section of [document]. */
    const val SELF_TEST_MARKER: String = "--- SELF-TEST ---"

    /** Starts the JSON section of [document]. */
    const val JSON_MARKER: String = "--- JSON ---"

    private const val APP_NAME = "Sightline"
    private const val INDENT = "  "
    private const val ELLIPSIS = "..."

    private val humanStampFormat: DateTimeFormatter =
        DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss", Locale.ROOT)

    /**
     * One event as one fixed-width line.
     *
     * WHY the sign is its own character instead of being part of the number: `%7.3f` reserves seven
     * characters for the value, and letting the sign consume one of them would make a negative
     * offset one character wider than a positive one and move every column. [TraceEvent.sinceStartMs]
     * is normally positive; it can be negative only if the injected elapsed clock steps backwards,
     * and that case still has to render without tearing the table.
     *
     * The detail is appended only when it is non-null, and the whole line is then stripped of
     * trailing whitespace, so a line with no detail ends at the event column instead of carrying
     * seventeen invisible spaces.
     */
    fun formatLine(event: TraceEvent): String {
        val negative = event.sinceStartMs < 0L
        val seconds = if (negative) -event.sinceStartMs else event.sinceStartMs
        val builder = StringBuilder(LINE_PREFIX_WIDTH + 64)
        builder.append(if (negative) '-' else '+')
        builder.append(String.format(Locale.ROOT, "%7.3f", seconds / 1000.0))
        builder.append('s')
        builder.append("  ")
        builder.append(pad(event.level.name, LEVEL_COLUMN_WIDTH))
        builder.append(' ')
        builder.append(pad(event.area, AREA_COLUMN_WIDTH))
        builder.append(' ')
        builder.append(pad(event.event, EVENT_COLUMN_WIDTH))
        builder.append(' ')
        if (event.detail != null) {
            builder.append(event.detail)
        }
        return builder.toString().trimEnd()
    }

    /**
     * The three lines that say where this trace came from.
     *
     * WHY the counts are in the header and not a footer: the reader sees the header first, and
     * "0 dropped" versus "1880 dropped" changes how the whole document should be read. Burying it
     * at the end of a 2000-line file is the same as not printing it.
     */
    fun header(device: TraceDevice, summary: TraceSummary = TraceSummary()): String {
        val builder = StringBuilder(256)
        builder.append(APP_NAME).append(" trace ")
        builder.append(device.versionName).append(" (").append(device.versionCode).append(")\n")
        builder.append(device.manufacturer).append(' ').append(device.model)
        builder.append(" - Android ")
        if (device.release.isEmpty()) {
            // No release string supplied: keep the original wording rather than "Android (API 33)".
            builder.append("API ").append(device.sdkInt)
        } else {
            builder.append(device.release).append(" (API ").append(device.sdkInt).append(')')
        }
        builder.append('\n')
        if (device.screenWidthPx > 0 && device.screenHeightPx > 0) {
            builder.append("screen ").append(device.screenWidthPx).append('x')
            builder.append(device.screenHeightPx).append(" px")
            if (device.screenWidthDp > 0 && device.screenHeightDp > 0) {
                builder.append(" (").append(device.screenWidthDp).append('x')
                builder.append(device.screenHeightDp).append(" dp)")
            }
            builder.append('\n')
        }
        if (device.minSdk > 0) builder.append("minSdk ").append(device.minSdk).append('\n')
        builder.append(humanStamp(summary.startedAtMs)).append(" UTC, ")
        builder.append(formatSeconds(summary.durationMs))
        builder.append(", ").append(summary.recorded).append(" events")
        builder.append(", cap ").append(summary.capacity)
        builder.append(", ").append(summary.dropped).append(" dropped")
        builder.append(", ").append(summary.throttled).append(" throttled")
        builder.append(", ").append(summary.failures).append(" absorbed")
        builder.append('\n')
        return builder.toString()
    }

    /**
     * The header and the event lines: the form a person pastes into a message.
     *
     * @param device what the trace was recorded on.
     * @param events in buffer order, oldest first. The order is part of the report; it is the only
     *   way a reader can see that `capture_request` came before `capture_result` or that it did not.
     * @param summary the counts to print in the header.
     */
    fun text(
        device: TraceDevice,
        events: List<TraceEvent>,
        summary: TraceSummary = TraceSummary(),
    ): String {
        val builder = StringBuilder(256 + events.size * 96)
        builder.append(header(device, summary))
        for (event in events) {
            builder.append(formatLine(event)).append('\n')
        }
        return builder.toString()
    }

    /**
     * The whole trace as a JSON document.
     *
     * One event per line, so `adb shell cat` and a phone-side text viewer both show the list without
     * wrapping every field onto its own line. The document is newline-terminated.
     *
     * [TraceEvent.detail] is emitted as `null` when it is absent, never as an empty string, so a
     * consumer can tell the two apart.
     *
     * @param device what the trace was recorded on.
     * @param events in buffer order, oldest first.
     * @param summary the counts to print beside the events.
     * @return a complete, valid JSON document, newline-terminated.
     */
    fun json(
        device: TraceDevice,
        events: List<TraceEvent>,
        summary: TraceSummary = TraceSummary(),
    ): String {
        val builder = StringBuilder(512 + events.size * 160)
        builder.append("{\n")
        field(builder, "schema", SCHEMA_VERSION.toString(), last = false)
        field(builder, "app", quote(APP_NAME), last = false)
        field(builder, "versionName", quote(device.versionName), last = false)
        field(builder, "versionCode", device.versionCode.toString(), last = false)
        field(builder, "manufacturer", quote(device.manufacturer), last = false)
        field(builder, "model", quote(device.model), last = false)
        field(builder, "sdkInt", device.sdkInt.toString(), last = false)
        field(builder, "startedAt", quote(humanStamp(summary.startedAtMs) + " UTC"), last = false)
        field(builder, "startedAtMs", summary.startedAtMs.toString(), last = false)
        field(builder, "durationMs", summary.durationMs.toString(), last = false)
        field(builder, "capacity", summary.capacity.toString(), last = false)
        field(builder, "recorded", summary.recorded.toString(), last = false)
        field(builder, "dropped", summary.dropped.toString(), last = false)
        field(builder, "throttled", summary.throttled.toString(), last = false)
        field(builder, "failures", summary.failures.toString(), last = false)
        builder.append(INDENT).append("\"events\": [")
        if (events.isEmpty()) {
            builder.append("]\n")
        } else {
            builder.append('\n')
            events.forEachIndexed { index, event ->
                builder.append(INDENT).append(INDENT).append('{')
                builder.append("\"atMs\": ").append(event.atMs).append(", ")
                builder.append("\"sinceStartMs\": ").append(event.sinceStartMs).append(", ")
                builder.append("\"level\": ").append(quote(event.level.name)).append(", ")
                builder.append("\"area\": ").append(quote(event.area)).append(", ")
                builder.append("\"event\": ").append(quote(event.event)).append(", ")
                builder.append("\"detail\": ")
                if (event.detail == null) {
                    builder.append("null")
                } else {
                    builder.append(quote(event.detail))
                }
                builder.append('}')
                if (index < events.size - 1) builder.append(',')
                builder.append('\n')
            }
            builder.append(INDENT).append("]\n")
        }
        builder.append("}\n")
        return builder.toString()
    }

    /**
     * The single file that goes back to the developer: header, an optional self-test block, the
     * event lines, then the JSON.
     *
     * WHY one file with the JSON appended rather than two files: the person sending this is holding
     * a phone, not a terminal. One attachment they can mail, whose top half is readable in a preview
     * and whose bottom half a script can parse, beats two attachments where the wrong one gets sent.
     *
     * The self-test section is skipped entirely when [selfTestBlock] is null or blank, so a trace
     * with no self-test does not grow an empty heading that looks like a lost result.
     *
     * @param device what the trace was recorded on.
     * @param events in buffer order, oldest first.
     * @param selfTestBlock the already-rendered self-test text, or null when the suite did not run.
     * @param summary the counts to print in the header and in the JSON.
     */
    /**
     * The document, from the raw counters the exporter holds.
     *
     * WHY an overload rather than one wide signature: the exporter knows the start time and the
     * drop count but not the throttle or absorb counts, and a caller should not have to fabricate
     * a summary to render a report. This builds the summary it can and delegates.
     */
    fun document(
        device: TraceDevice,
        events: List<TraceEvent>,
        startedAtMs: Long,
        droppedEvents: Int,
        selfTestText: String? = null,
    ): String = document(
        device = device,
        events = events,
        selfTestBlock = selfTestText,
        summary = TraceSummary(
            recorded = events.size,
            dropped = droppedEvents,
            startedAtMs = startedAtMs,
            durationMs = if (events.isEmpty()) 0L else events.last().sinceStartMs,
        ),
    )

    fun document(
        device: TraceDevice,
        events: List<TraceEvent>,
        selfTestBlock: String? = null,
        summary: TraceSummary = TraceSummary(),
    ): String {
        val builder = StringBuilder(768 + events.size * 128)
        builder.append(header(device, summary))
        if (selfTestBlock != null && selfTestBlock.isNotBlank()) {
            builder.append(SELF_TEST_MARKER).append('\n')
            builder.append(selfTestBlock.trimEnd()).append('\n')
            builder.append('\n')
        }
        for (event in events) {
            builder.append(formatLine(event)).append('\n')
        }
        builder.append(JSON_MARKER).append('\n')
        builder.append(json(device, events, summary))
        return builder.toString()
    }

    /**
     * A JSON string literal for [value].
     *
     * WHY hand-rolled escaping and not a library: `org.json` is an Android stub under a JVM unit
     * test, so the writer cannot depend on it, and the writer is what the test checks against the
     * real library. Escaping happens after the recorder has already folded and clipped the detail,
     * so a truncated detail can never end mid-escape-sequence and produce an invalid document.
     *
     * A surrogate that is not part of a valid pair is escaped as `\uXXXX`. Left raw it would be
     * replaced with `?` by the UTF-8 encoder, which silently changes the text; escaped, it survives
     * the round trip and `org.json` gives back exactly what was recorded.
     */
    fun quote(value: String): String {
        val builder = StringBuilder(value.length + 2)
        builder.append('"')
        var index = 0
        while (index < value.length) {
            val character = value[index]
            when (character) {
                '"' -> builder.append("\\\"")
                '\\' -> builder.append("\\\\")
                '\n' -> builder.append("\\n")
                '\r' -> builder.append("\\r")
                '\t' -> builder.append("\\t")
                '\b' -> builder.append("\\b")
                '\u000C' -> builder.append("\\f")
                else -> if (character < ' ' || isUnpairedSurrogate(value, index)) {
                    builder.append("\\u")
                    builder.append(String.format(Locale.ROOT, "%04x", character.code))
                } else {
                    builder.append(character)
                }
            }
            index += 1
        }
        builder.append('"')
        return builder.toString()
    }

    /** Milliseconds as `12.4 s`, because a trace that lasted 12 480 ms reads as a number nobody parses. */
    fun formatSeconds(durationMs: Long): String =
        String.format(Locale.ROOT, "%.1f s", durationMs / 1000.0)

    /**
     * [value] padded to [width] with spaces, or clipped to exactly [width].
     *
     * Clipping rather than widening is deliberate: the columns are the contract, so an over-long
     * area or event loses its tail, not its alignment. Areas are `Trace.AREA_*` constants and are
     * written to fit, so the clip is a guard, not a routine path.
     */
    private fun pad(value: String, width: Int): String =
        if (value.length >= width) value.substring(0, width) else value.padEnd(width)

    private fun isUnpairedSurrogate(value: String, index: Int): Boolean {
        val character = value[index]
        if (Character.isHighSurrogate(character)) {
            return index + 1 >= value.length || !Character.isLowSurrogate(value[index + 1])
        }
        if (Character.isLowSurrogate(character)) {
            return index == 0 || !Character.isHighSurrogate(value[index - 1])
        }
        return false
    }

    private fun humanStamp(epochMs: Long): String =
        humanStampFormat.format(Instant.ofEpochMilli(epochMs).atOffset(ZoneOffset.UTC))

    private fun field(builder: StringBuilder, name: String, rawValue: String, last: Boolean) {
        builder.append(INDENT).append(quote(name)).append(": ").append(rawValue)
        if (!last) builder.append(',')
        builder.append('\n')
    }

    /** Truncates [value] to [maxLength] characters, ending in an ellipsis when anything was cut. */
    fun clip(value: String, maxLength: Int): String {
        if (value.length <= maxLength) return value
        if (maxLength <= ELLIPSIS.length) return value.substring(0, maxLength)
        return value.substring(0, maxLength - ELLIPSIS.length) + ELLIPSIS
    }
}
