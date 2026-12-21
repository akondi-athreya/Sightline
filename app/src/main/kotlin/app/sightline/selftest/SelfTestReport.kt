package app.sightline.selftest

import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * The outcome of one check.
 *
 * WHY three states and not a boolean: "the phone was pointed at a wall" and "the detector is
 * broken" are different answers, and collapsing them into `false` is what makes a self-test
 * untrustworthy on a device the team does not control. [SKIP] means "this check could not reach a
 * verdict, and that is not evidence of a defect"; [FAIL] means "this check reached a verdict and
 * the verdict was no". A report that cannot tell those apart trains its reader to ignore it.
 */
enum class SelfTestState {
    PASS,
    FAIL,
    SKIP,
}

/**
 * One line of the report: which check ran, what it decided, why, and how long it took.
 *
 * @param id the stable check identifier (see `SelfTestIds`). Stable because a report from an old
 *   build is compared against the check list of a new one, and a renamed id silently becomes a
 *   missing check.
 * @param state PASS, FAIL or SKIP.
 * @param reason one line, written for a person: what was observed, not what threw.
 * @param durationMs wall-clock time the check took, including its own wait for a camera frame.
 * @param informational true for a check whose non-PASS state is never a defect (the phone may
 *   simply be facing a wall, or the feature it probes may not exist yet). Kept as a field rather
 *   than folded into the state so a reader can still see PASS/SKIP and the summary can count it
 *   honestly.
 */
data class SelfTestCheckResult(
    val id: String,
    val state: SelfTestState,
    val reason: String,
    val durationMs: Long = 0L,
    val informational: Boolean = false,
)

/**
 * The device the suite ran on.
 *
 * WHY this is a parameter and not read from `android.os.Build` inside the report builder: this file
 * has to be provable in a JVM unit test, and the moment it imports the Android framework that test
 * needs Robolectric or a device - which is the exact situation this whole feature exists to escape.
 * The runner fills this from `Build`; the test fills it with literals.
 */
data class SelfTestDevice(
    val versionName: String,
    val versionCode: Long,
    val model: String,
    val sdkInt: Int,
    val manufacturer: String = "",
)

/**
 * Everything one run produced, before it is serialised.
 *
 * @param checks in execution order. The order is part of the report: it is how a reader sees that
 *   `capture_writes` never ran because `camera_bind` failed.
 * @param startedAtMs wall-clock start, used for the file name and the header.
 * @param durationMs total wall-clock time of the suite.
 */
data class SelfTestRun(
    val checks: List<SelfTestCheckResult>,
    val startedAtMs: Long,
    val durationMs: Long,
)

/** The counts a reader looks at first. `passed + failed + skipped == total` always holds. */
data class SelfTestCounts(
    val total: Int,
    val passed: Int,
    val failed: Int,
    val skipped: Int,
)

/**
 * Serialises a run to JSON and to the plain text a person can paste into a message.
 *
 * WHY this is pure Kotlin with no Android imports and no `org.json`: the report is the only part of
 * the self-test that can be proven on the build machine, and `org.json` is a stub in a JVM unit
 * test that throws the moment it is touched. A hand-rolled writer is thirty lines, has no
 * dependency, produces exactly the shape below, and - unlike a reflection-driven serialiser - can
 * never start emitting a different document because a model class gained a field.
 *
 * The document is deliberately small: a user photographs nothing and sends nothing else, so the
 * whole report has to be readable in a messaging app preview. Reasons are truncated to
 * [MAX_REASON_LENGTH] characters for the same reason.
 *
 * ## Shape
 *
 * ```json
 * {
 *   "schema": 1,
 *   "app": "Sightline",
 *   "versionName": "0.9.3",
 *   "versionCode": 93,
 *   "manufacturer": "Google",
 *   "model": "Pixel 4a",
 *   "sdkInt": 33,
 *   "startedAt": "2026-12-21 06:45:12 UTC",
 *   "startedAtMs": 1797835512000,
 *   "durationMs": 12480,
 *   "summary": { "total": 14, "passed": 11, "failed": 2, "skipped": 1 },
 *   "checks": [
 *     { "id": "camera_bind", "state": "PASS", "reason": "bound", "durationMs": 812,
 *       "informational": false }
 *   ]
 * }
 * ```
 */
object SelfTestReport {

    /** Bumped only when a reader would have to change to keep parsing. */
    const val SCHEMA_VERSION: Int = 1

    /**
     * How much of a check's reason is kept.
     *
     * A camera error can carry a full CameraX stack summary; a reason that long makes the report
     * unreadable in a message preview, which is the only way this file reaches the developer. The
     * full text is still in logcat under `SightlineSelfTest`.
     */
    const val MAX_REASON_LENGTH: Int = 240

    private const val APP_NAME = "Sightline"
    private const val INDENT = "  "
    private const val REPORT_DIRECTORY = "selftest"
    private const val REPORT_PREFIX = "report-"

    private val fileStampFormat: DateTimeFormatter =
        DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss", Locale.ROOT)

    private val humanStampFormat: DateTimeFormatter =
        DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss", Locale.ROOT)

    /**
     * Counts by state.
     *
     * Informational checks are counted by their actual state, not excluded: a reader who sees
     * `skipped: 3` on a phone facing a wall should be able to reconcile that with the rows in front
     * of them, and an "adjusted" summary that does not add up is the first thing that makes someone
     * stop trusting a report.
     */
    fun counts(checks: List<SelfTestCheckResult>): SelfTestCounts = SelfTestCounts(
        total = checks.size,
        passed = checks.count { it.state == SelfTestState.PASS },
        failed = checks.count { it.state == SelfTestState.FAIL },
        skipped = checks.count { it.state == SelfTestState.SKIP },
    )

    /**
     * The report file name for a run: `report-<timestamp>.json`.
     *
     * UTC, not the device's zone: two reports from the same phone a week apart have to sort, and a
     * user who travels must not produce a file that looks older than the one it replaced.
     */
    fun fileName(startedAtMs: Long): String {
        val stamp = fileStampFormat.format(
            Instant.ofEpochMilli(startedAtMs).atOffset(ZoneOffset.UTC),
        )
        return REPORT_PREFIX + stamp + ".json"
    }

    /** The directory, relative to `filesDir`, that reports are written into. */
    fun directoryName(): String = REPORT_DIRECTORY

    /**
     * The whole report as JSON.
     *
     * One check per line, so `adb shell cat` and a phone-side text viewer both show the list
     * without wrapping every field onto its own line.
     *
     * @param device what the suite ran on.
     * @param run what it found.
     * @return a complete, valid JSON document, newline-terminated.
     */
    fun json(device: SelfTestDevice, run: SelfTestRun): String {
        val summary = counts(run.checks)
        val builder = StringBuilder(1024 + run.checks.size * 160)
        builder.append("{\n")
        field(builder, "schema", SCHEMA_VERSION.toString(), last = false)
        field(builder, "app", quote(APP_NAME), last = false)
        field(builder, "versionName", quote(device.versionName), last = false)
        field(builder, "versionCode", device.versionCode.toString(), last = false)
        field(builder, "manufacturer", quote(device.manufacturer), last = false)
        field(builder, "model", quote(device.model), last = false)
        field(builder, "sdkInt", device.sdkInt.toString(), last = false)
        field(builder, "startedAt", quote(humanStamp(run.startedAtMs) + " UTC"), last = false)
        field(builder, "startedAtMs", run.startedAtMs.toString(), last = false)
        field(builder, "durationMs", run.durationMs.toString(), last = false)
        builder.append(INDENT).append("\"summary\": {")
        builder.append("\"total\": ").append(summary.total).append(", ")
        builder.append("\"passed\": ").append(summary.passed).append(", ")
        builder.append("\"failed\": ").append(summary.failed).append(", ")
        builder.append("\"skipped\": ").append(summary.skipped).append("},\n")
        builder.append(INDENT).append("\"checks\": [")
        if (run.checks.isEmpty()) {
            builder.append("]\n")
        } else {
            builder.append('\n')
            run.checks.forEachIndexed { index, check ->
                builder.append(INDENT).append(INDENT).append('{')
                builder.append("\"id\": ").append(quote(check.id)).append(", ")
                builder.append("\"state\": ").append(quote(check.state.name)).append(", ")
                builder.append("\"reason\": ").append(quote(check.reason)).append(", ")
                builder.append("\"durationMs\": ").append(check.durationMs).append(", ")
                builder.append("\"informational\": ").append(check.informational)
                builder.append('}')
                if (index < run.checks.size - 1) builder.append(',')
                builder.append('\n')
            }
            builder.append(INDENT).append("]\n")
        }
        builder.append("}\n")
        return builder.toString()
    }

    /**
     * The plain text a person copies into a message.
     *
     * WHY both forms: the JSON is for a machine and for an `adb pull`; this is for the human who is
     * holding the phone. It is aligned on the id column so a screenshot of it is legible, it puts
     * the failures first in the summary line, and it names the report file so the developer can ask
     * for exactly that file rather than "the file".
     *
     * @param device what the suite ran on.
     * @param run what it found.
     * @param reportFileName the file the JSON was written to, or null when nothing was written.
     */
    fun text(
        device: SelfTestDevice,
        run: SelfTestRun,
        reportFileName: String? = null,
    ): String {
        val summary = counts(run.checks)
        val builder = StringBuilder(1024 + run.checks.size * 96)
        builder.append(APP_NAME).append(" self-test ")
        builder.append(device.versionName).append(" (").append(device.versionCode).append(")\n")
        builder.append(device.manufacturer).append(' ').append(device.model)
        builder.append(" - Android API ").append(device.sdkInt).append('\n')
        builder.append(humanStamp(run.startedAtMs)).append(" UTC, ")
        builder.append(formatSeconds(run.durationMs)).append(" total\n")
        if (reportFileName != null) {
            builder.append("Report: ").append(reportFileName).append('\n')
        }
        builder.append('\n')
        for (check in run.checks) {
            builder.append(check.state.name.padEnd(4))
            builder.append(' ').append(check.id.padEnd(ID_COLUMN_WIDTH))
            builder.append(' ').append(check.reason)
            builder.append(" (").append(check.durationMs).append(" ms)")
            if (check.informational) builder.append(" [info]")
            builder.append('\n')
        }
        builder.append('\n')
        builder.append("Summary: ").append(summary.total).append(" checks, ")
        builder.append(summary.passed).append(" pass, ")
        builder.append(summary.failed).append(" fail, ")
        builder.append(summary.skipped).append(" skip\n")
        val failed = run.checks.filter { it.state == SelfTestState.FAIL }
        if (failed.isEmpty()) {
            builder.append("Nothing failed.\n")
        } else {
            builder.append("Failed: ")
            builder.append(failed.joinToString(", ") { it.id })
            builder.append('\n')
        }
        return builder.toString()
    }

    /** Milliseconds as `12.4 s`, because a suite that takes 12 480 ms reads as a number nobody parses. */
    fun formatSeconds(durationMs: Long): String =
        String.format(Locale.ROOT, "%.1f s", durationMs / 1000.0)

    /**
     * A JSON string literal for [value], truncated to [MAX_REASON_LENGTH] first.
     *
     * Truncation happens on the raw text and before escaping, so a truncated string can never end
     * in the middle of an escape sequence and produce an invalid document. A reason that carried a
     * surrogate pair split by the cut is repaired by [quote] emitting it as an escape.
     */
    fun quote(value: String): String {
        val clipped = if (value.length > MAX_REASON_LENGTH) {
            value.substring(0, MAX_REASON_LENGTH - 3) + "..."
        } else {
            value
        }
        val builder = StringBuilder(clipped.length + 2)
        builder.append('"')
        for (character in clipped) {
            when (character) {
                '"' -> builder.append("\\\"")
                '\\' -> builder.append("\\\\")
                '\n' -> builder.append("\\n")
                '\r' -> builder.append("\\r")
                '\t' -> builder.append("\\t")
                '\b' -> builder.append("\\b")
                '\u000C' -> builder.append("\\f")
                else -> if (character < ' ') {
                    builder.append("\\u")
                    builder.append(String.format(Locale.ROOT, "%04x", character.code))
                } else {
                    builder.append(character)
                }
            }
        }
        builder.append('"')
        return builder.toString()
    }

    private fun humanStamp(epochMs: Long): String =
        humanStampFormat.format(Instant.ofEpochMilli(epochMs).atOffset(ZoneOffset.UTC))

    private fun field(builder: StringBuilder, name: String, rawValue: String, last: Boolean) {
        builder.append(INDENT).append(quote(name)).append(": ").append(rawValue)
        if (!last) builder.append(',')
        builder.append('\n')
    }

    /**
     * Width of the id column in the text form.
     *
     * Long enough for the longest check id (`detector_finds_subject`, 22 characters) so the reasons
     * line up in a screenshot; a wider column would push the reason off a phone-width message.
     */
    private const val ID_COLUMN_WIDTH = 24
}
