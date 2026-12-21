package app.sightline.selftest

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Proves the report layer - the only part of the self-test that can be proven off a device.
 *
 * WHY these tests exist: the report is what replaces the user's description of a bug, and it is
 * read by a machine in a state the developer cannot reproduce. A malformed document is worse than
 * no document, because it arrives looking like evidence and is thrown away an hour later. So the
 * JSON is parsed back here with an independent parser rather than string-matched: a test that
 * asserts on its own builder's string cannot tell a valid document from an invalid one.
 *
 * The parser below is deliberately dumb and lives only in this file. It is not a general JSON
 * library; it exists so that "the document is valid" is a real assertion, and it rejects trailing
 * garbage and unquoted keys, which is what a truncated write would produce.
 */
class SelfTestReportTest {

    private val device = SelfTestDevice(
        versionName = "0.9.3",
        versionCode = 93L,
        model = "Pixel 4a",
        sdkInt = 33,
        manufacturer = "Google",
    )

    private val startedAtMs = 1797835512000L

    @Test
    fun jsonIsValidAndRoundTrips() {
        val run = SelfTestRun(
            checks = listOf(
                SelfTestCheckResult("camera_bind", SelfTestState.PASS, "bound in 812 ms", 812L),
                SelfTestCheckResult("analysis_frames", SelfTestState.FAIL, "no frame in 5000 ms", 5003L),
                SelfTestCheckResult(
                    "detector_finds_subject",
                    SelfTestState.SKIP,
                    "no subject in view",
                    1204L,
                    informational = true,
                ),
            ),
            startedAtMs = startedAtMs,
            durationMs = 12_480L,
        )

        val document = MiniJson.parse(SelfTestReport.json(device, run))
        assertTrue("the document must parse to an object", document is Map<*, *>)
        val root = document as Map<*, *>

        assertEquals(SelfTestReport.SCHEMA_VERSION, MiniJson.int(root["schema"]))
        assertEquals("Sightline", MiniJson.string(root["app"]))
        assertEquals("0.9.3", MiniJson.string(root["versionName"]))
        assertEquals(93L, MiniJson.long(root["versionCode"]))
        assertEquals("Google", MiniJson.string(root["manufacturer"]))
        assertEquals("Pixel 4a", MiniJson.string(root["model"]))
        assertEquals(33, MiniJson.int(root["sdkInt"]))
        assertEquals(startedAtMs, MiniJson.long(root["startedAtMs"]))
        assertEquals(12_480L, MiniJson.long(root["durationMs"]))
        assertEquals("2026-12-21 06:45:12 UTC", MiniJson.string(root["startedAt"]))

        val checks = MiniJson.array(root["checks"])
        assertEquals(3, checks.size)
        val first = MiniJson.obj(checks[0])
        assertEquals("camera_bind", MiniJson.string(first["id"]))
        assertEquals("PASS", MiniJson.string(first["state"]))
        assertEquals("bound in 812 ms", MiniJson.string(first["reason"]))
        assertEquals(812L, MiniJson.long(first["durationMs"]))
        assertEquals(false, MiniJson.bool(first["informational"]))

        val third = MiniJson.obj(checks[2])
        assertEquals("detector_finds_subject", MiniJson.string(third["id"]))
        assertEquals("SKIP", MiniJson.string(third["state"]))
        assertEquals(true, MiniJson.bool(third["informational"]))
    }

    @Test
    fun failedCheckCarriesItsReason() {
        val reason = "camera bound but capabilities never resolved"
        val run = SelfTestRun(
            checks = listOf(SelfTestCheckResult("camera_bind", SelfTestState.FAIL, reason, 20_001L)),
            startedAtMs = startedAtMs,
            durationMs = 20_001L,
        )

        val root = MiniJson.parse(SelfTestReport.json(device, run)) as Map<*, *>
        val check = MiniJson.obj(MiniJson.array(root["checks"])[0])
        assertEquals("FAIL", MiniJson.string(check["state"]))
        assertEquals(reason, MiniJson.string(check["reason"]))
        assertEquals(20_001L, MiniJson.long(check["durationMs"]))

        // And the text form, which is what the user actually pastes, must say the same thing.
        val text = SelfTestReport.text(device, run)
        assertTrue("text form must name the failing id", text.contains("camera_bind"))
        assertTrue("text form must carry the reason", text.contains(reason))
        assertTrue("text form must list the failure", text.contains("Failed: camera_bind"))
    }

    @Test
    fun skipIsDistinctFromFail() {
        val skipped = SelfTestCheckResult("gl_surface", SelfTestState.SKIP, "no GLES 3.0", 40L)
        val failed = SelfTestCheckResult("gl_surface", SelfTestState.FAIL, "no GLES 3.0", 40L)
        assertNotEquals("SKIP and FAIL must not be the same value", skipped, failed)
        assertNotEquals(skipped.state, failed.state)

        val run = SelfTestRun(listOf(skipped), startedAtMs, 40L)
        val root = MiniJson.parse(SelfTestReport.json(device, run)) as Map<*, *>
        val check = MiniJson.obj(MiniJson.array(root["checks"])[0])
        assertEquals("SKIP", MiniJson.string(check["state"]))

        val summary = MiniJson.obj(root["summary"])
        assertEquals(0, MiniJson.int(summary["failed"]))
        assertEquals(1, MiniJson.int(summary["skipped"]))
        // A skipped informational check must not be reported as a failure anywhere in the text.
        val text = SelfTestReport.text(device, run)
        assertTrue("a skipped check must not be listed as failed", text.contains("Nothing failed."))
    }

    @Test
    fun countsAddUp() {
        val checks = listOf(
            SelfTestCheckResult("camera_bind", SelfTestState.PASS, "ok"),
            SelfTestCheckResult("analysis_frames", SelfTestState.PASS, "ok"),
            SelfTestCheckResult("detector_runs", SelfTestState.FAIL, "threw"),
            SelfTestCheckResult("coach_scan", SelfTestState.SKIP, "no driver"),
            SelfTestCheckResult("gl_surface", SelfTestState.SKIP, "unsupported", informational = true),
        )
        val counts = SelfTestReport.counts(checks)
        assertEquals(5, counts.total)
        assertEquals(2, counts.passed)
        assertEquals(1, counts.failed)
        assertEquals(2, counts.skipped)
        assertEquals(counts.total, counts.passed + counts.failed + counts.skipped)

        val root = MiniJson.parse(SelfTestReport.json(device, SelfTestRun(checks, startedAtMs, 1L)))
            as Map<*, *>
        val summary = MiniJson.obj(root["summary"])
        assertEquals(5, MiniJson.int(summary["total"]))
        assertEquals(2, MiniJson.int(summary["passed"]))
        assertEquals(1, MiniJson.int(summary["failed"]))
        assertEquals(2, MiniJson.int(summary["skipped"]))

        // An empty run must still be a valid document with a zeroed summary.
        val empty = MiniJson.parse(
            SelfTestReport.json(device, SelfTestRun(emptyList(), startedAtMs, 0L)),
        ) as Map<*, *>
        assertEquals(0, MiniJson.array(empty["checks"]).size)
        assertEquals(0, MiniJson.int(MiniJson.obj(empty["summary"])["total"]))
    }

    @Test
    fun checkThatThrewStillSerialises() {
        // What a runner records when a check throws: the class name and a message that can contain
        // anything a vendor's exception contains - quotes, newlines, a backslash, a tab, an emoji
        // and a very long CameraX stack summary.
        val hostile = "IllegalStateException: \"Camera is in use\"\n\tat camera2\\impl.java:42 " +
            "\uD83D\uDCF7 " + "x".repeat(600)
        val run = SelfTestRun(
            checks = listOf(SelfTestCheckResult("capture_writes", SelfTestState.FAIL, hostile, 1L)),
            startedAtMs = startedAtMs,
            durationMs = 1L,
        )

        val json = SelfTestReport.json(device, run)
        val root = MiniJson.parse(json) as Map<*, *>
        val reason = MiniJson.string(MiniJson.obj(MiniJson.array(root["checks"])[0])["reason"])

        assertNotNull(reason)
        assertTrue("the reason must be kept, not dropped", reason.startsWith("IllegalStateException"))
        assertTrue("the quote must survive escaping", reason.contains("\"Camera is in use\""))
        assertTrue("the newline must survive escaping", reason.contains("\n"))
        assertTrue("the backslash must survive escaping", reason.contains("\\impl"))
        assertTrue(
            "a runaway reason must be truncated to keep the report small",
            reason.length <= SelfTestReport.MAX_REASON_LENGTH,
        )
        assertTrue("truncation must be marked", reason.endsWith("..."))
    }

    @Test
    fun textFormContainsEveryCheckId() {
        // The full, ordered id list of the suite. Kept here as literals on purpose: if a check is
        // renamed in SelfTest without a matching update here, the text form and the test disagree,
        // and the report the user sends no longer matches the list the developer is reading.
        val ids = listOf(
            "camera_bind",
            "analysis_frames",
            "analysis_frame_shape",
            "detector_model",
            "detector_runs",
            "detector_finds_subject",
            "geometry_projection",
            "coach_scan",
            "coach_aligns",
            "zoom_range",
            "capture_writes",
            "gallery_publish",
            "storage_permission",
            "gl_surface",
        )
        val checks = ids.mapIndexed { index, id ->
            SelfTestCheckResult(
                id = id,
                state = if (index % 3 == 0) SelfTestState.PASS else SelfTestState.SKIP,
                reason = "reason for $id",
                durationMs = index.toLong() * 10L,
            )
        }
        val text = SelfTestReport.text(device, SelfTestRun(checks, startedAtMs, 1234L))
        for (id in ids) {
            assertTrue("the text form must contain $id", text.contains(id))
        }
        assertEquals(ids.size, SelfTestReport.counts(checks).total)
        assertTrue(text.contains("14 checks"))
        assertTrue(text.contains("0.9.3"))
        assertTrue(text.contains("Android API 33"))
    }

    @Test
    fun fileNameIsStampedAndSortable() {
        val name = SelfTestReport.fileName(startedAtMs)
        assertEquals("report-20261221-064512.json", name)
        assertTrue("the report must be a .json file", name.endsWith(".json"))
        assertTrue("the report must live in the selftest directory", SelfTestReport.directoryName() == "selftest")
        // Same instant, same name: a re-run a second later must not overwrite the previous report.
        val later = SelfTestReport.fileName(startedAtMs + 1000L)
        assertNotEquals(name, later)
    }

    @Test
    fun quoteRejectsUnescapedControlCharacters() {
        assertEquals("\"a\\\"b\"", SelfTestReport.quote("a\"b"))
        assertEquals("\"a\\\\b\"", SelfTestReport.quote("a\\b"))
        assertEquals("\"a\\nb\"", SelfTestReport.quote("a\nb"))
        assertEquals("\"\\u0001\"", SelfTestReport.quote("\u0001"))
        // Round trip through the parser: the escaped forms must decode to the originals.
        val original = "tab\there \"quoted\" \\ slash and \u00e9 accent"
        assertEquals(original, MiniJson.parse(SelfTestReport.quote(original)) as String)
    }
}

/**
 * A minimal, strict JSON reader used only by these tests.
 *
 * WHY not `org.json`: in a JVM unit test the Android stub `org.json` throws "not mocked", and the
 * fix for that is a build flag this change is not allowed to add. WHY strict: the failure mode this
 * guards against is a truncated or unquoted document, and a lenient parser would accept one.
 */
private object MiniJson {

    fun parse(text: String): Any? = Parser(text).document()

    @Suppress("UNCHECKED_CAST")
    fun obj(value: Any?): Map<String, Any?> = value as Map<String, Any?>

    @Suppress("UNCHECKED_CAST")
    fun array(value: Any?): List<Any?> = value as List<Any?>

    fun string(value: Any?): String = value as String

    fun bool(value: Any?): Boolean = value as Boolean

    fun int(value: Any?): Int = long(value).toInt()

    fun long(value: Any?): Long = when (value) {
        is Long -> value
        is Int -> value.toLong()
        is Double -> value.toLong()
        else -> throw AssertionError("expected a number, got $value")
    }

    private class Parser(private val source: String) {
        private var index = 0

        fun document(): Any? {
            val value = value()
            skipWhitespace()
            if (index != source.length) {
                error("trailing content at offset $index")
            }
            return value
        }

        private fun value(): Any? {
            skipWhitespace()
            if (index >= source.length) error("unexpected end of document")
            return when (val character = source[index]) {
                '{' -> objectValue()
                '[' -> arrayValue()
                '"' -> stringValue()
                't' -> literal("true", true)
                'f' -> literal("false", false)
                'n' -> literal("null", null)
                else -> if (character == '-' || character.isDigit()) {
                    numberValue()
                } else {
                    error("unexpected character '$character' at offset $index")
                }
            }
        }

        private fun objectValue(): Map<String, Any?> {
            expect('{')
            val result = LinkedHashMap<String, Any?>()
            skipWhitespace()
            if (peek() == '}') {
                index++
                return result
            }
            while (true) {
                skipWhitespace()
                val key = stringValue()
                skipWhitespace()
                expect(':')
                val entry = value()
                if (result.put(key, entry) != null) error("duplicate key '$key'")
                skipWhitespace()
                when (peek()) {
                    ',' -> index++
                    '}' -> {
                        index++
                        return result
                    }
                    else -> error("expected ',' or '}' at offset $index")
                }
            }
        }

        private fun arrayValue(): List<Any?> {
            expect('[')
            val result = ArrayList<Any?>()
            skipWhitespace()
            if (peek() == ']') {
                index++
                return result
            }
            while (true) {
                result.add(value())
                skipWhitespace()
                when (peek()) {
                    ',' -> index++
                    ']' -> {
                        index++
                        return result
                    }
                    else -> error("expected ',' or ']' at offset $index")
                }
            }
        }

        private fun stringValue(): String {
            expect('"')
            val builder = StringBuilder()
            while (true) {
                if (index >= source.length) error("unterminated string")
                when (val character = source[index++]) {
                    '"' -> return builder.toString()
                    '\\' -> {
                        if (index >= source.length) error("unterminated escape")
                        when (val escaped = source[index++]) {
                            '"' -> builder.append('"')
                            '\\' -> builder.append('\\')
                            '/' -> builder.append('/')
                            'b' -> builder.append('\b')
                            'f' -> builder.append('\u000C')
                            'n' -> builder.append('\n')
                            'r' -> builder.append('\r')
                            't' -> builder.append('\t')
                            'u' -> {
                                if (index + 4 > source.length) error("truncated \\u escape")
                                val hex = source.substring(index, index + 4)
                                index += 4
                                builder.append(hex.toInt(16).toChar())
                            }
                            else -> error("invalid escape '\\$escaped'")
                        }
                    }
                    else -> {
                        if (character < ' ') error("raw control character in string")
                        builder.append(character)
                    }
                }
            }
        }

        private fun numberValue(): Any {
            val start = index
            if (peek() == '-') index++
            while (index < source.length && source[index].isDigit()) index++
            var fractional = false
            if (index < source.length && source[index] == '.') {
                fractional = true
                index++
                while (index < source.length && source[index].isDigit()) index++
            }
            if (index < source.length && (source[index] == 'e' || source[index] == 'E')) {
                fractional = true
                index++
                if (index < source.length && (source[index] == '+' || source[index] == '-')) index++
                while (index < source.length && source[index].isDigit()) index++
            }
            val literal = source.substring(start, index)
            if (literal.isEmpty() || literal == "-") error("malformed number at offset $start")
            return if (fractional) literal.toDouble() else literal.toLong()
        }

        private fun <T> literal(text: String, value: T): T {
            if (!source.startsWith(text, index)) error("expected '$text' at offset $index")
            index += text.length
            return value
        }

        private fun expect(character: Char) {
            if (peek() != character) error("expected '$character' at offset $index")
            index++
        }

        private fun peek(): Char = if (index < source.length) source[index] else '\u0000'

        private fun skipWhitespace() {
            while (index < source.length && source[index].isWhitespace()) index++
        }

        private fun error(message: String): Nothing =
            throw IllegalArgumentException("invalid JSON: $message in ${source.take(120)}")
    }
}
