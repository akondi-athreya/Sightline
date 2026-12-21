package app.sightline.trace

import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Proves the recorder and the report on a plain JVM: no Android, no Robolectric, no device.
 *
 * WHY the tests are shaped this way: the recorder's contract is three promises - the buffer is
 * bounded and drops the *oldest* first, concurrent writers lose nothing and tear nothing, and no
 * method ever throws - and each of those is a claim that is only worth anything if a test can make
 * it fail. The formatting tests assert exact character offsets rather than `contains`, because the
 * columns are the contract the report is read against.
 */
class TraceRecorderTest {

    /** A clock a test can move by hand, so `12.345 s` is reproducible. */
    private class FakeClock {
        var wall: Long = 1_700_000_000_000L
        var elapsed: Long = 0L
    }

    private fun recorderOf(
        clock: FakeClock,
        capacity: Int = TraceRecorder.DEFAULT_CAPACITY,
        throttleWindowMs: Long = 0L,
    ): TraceRecorder = TraceRecorder(
        capacity = capacity,
        throttleWindowMs = throttleWindowMs,
        wallClockMs = { clock.wall },
        elapsedClockMs = { clock.elapsed },
    )

    private val device = TraceDevice(
        versionName = "0.9.3",
        versionCode = 93L,
        model = "Pixel 4a",
        sdkInt = 33,
        manufacturer = "Google",
    )

    // ---------------------------------------------------------------- ring buffer

    @Test
    fun capDiscardsOldestAndKeepsNewest() {
        val clock = FakeClock()
        val recorder = recorderOf(clock, capacity = 5)
        for (index in 0 until 8) {
            clock.elapsed = index * 10L
            recorder.info("camera", "e$index")
        }
        val events = recorder.snapshot()
        assertEquals(5, events.size)
        assertEquals(listOf("e3", "e4", "e5", "e6", "e7"), events.map { it.event })
        assertEquals(3, recorder.droppedCount())
        assertEquals(0, recorder.failureCount)
    }

    @Test
    fun capIsHonouredExactlyAtTheBoundary() {
        val clock = FakeClock()
        val recorder = recorderOf(clock, capacity = 3)
        for (index in 0 until 3) {
            clock.elapsed = index.toLong()
            recorder.info("camera", "e$index")
        }
        assertEquals(3, recorder.eventCount)
        assertEquals(0, recorder.droppedCount())
        recorder.info("camera", "e3")
        assertEquals(3, recorder.eventCount)
        assertEquals(1, recorder.droppedCount())
    }

    @Test
    fun defaultCapacityIsTwoThousand() {
        assertEquals(2000, TraceRecorder.DEFAULT_CAPACITY)
        assertEquals(2000, TraceRecorder().capacity)
    }

    @Test
    fun zeroCapacityIsRaisedToOneInsteadOfThrowing() {
        assertEquals(1, TraceRecorder(capacity = 0).capacity)
    }

    @Test
    fun snapshotIsOrderedOldestFirst() {
        val clock = FakeClock()
        val recorder = recorderOf(clock)
        for (index in 0 until 50) {
            clock.wall += 7L
            clock.elapsed += 7L
            recorder.info("camera", "e$index")
        }
        val events = recorder.snapshot()
        assertEquals(50, events.size)
        for (index in 1 until events.size) {
            assertTrue(
                "sinceStartMs must not decrease at $index",
                events[index].sinceStartMs > events[index - 1].sinceStartMs,
            )
            assertTrue(
                "atMs must not decrease at $index",
                events[index].atMs > events[index - 1].atMs,
            )
        }
        assertEquals("e0", events.first().event)
        assertEquals("e49", events.last().event)
    }

    @Test
    fun snapshotIsACopyThatLaterWritesDoNotChange() {
        val clock = FakeClock()
        val recorder = recorderOf(clock)
        recorder.info("camera", "first")
        val taken = recorder.snapshot()
        clock.elapsed = 5L
        recorder.info("camera", "second")
        assertEquals(1, taken.size)
        assertEquals(2, recorder.snapshot().size)
    }

    // ---------------------------------------------------------------- concurrency

    @Test
    fun eightThreadsOfTwoHundredFiftyAppendsLoseNothingAndTearNothing() {
        // Capacity equals the total number of appends, so any loss is a lost event and not a
        // deliberate eviction. The throttle is off: this test is about the lock, not the throttle.
        val recorder = TraceRecorder(capacity = 2000, throttleWindowMs = 0L)
        val threadCount = 8
        val perThread = 250
        val start = CountDownLatch(1)
        val finished = CountDownLatch(threadCount)
        val failures = AtomicInteger(0)

        val workers = ArrayList<Thread>(threadCount)
        for (thread in 0 until threadCount) {
            val worker = Thread {
                try {
                    start.await()
                    for (index in 0 until perThread) {
                        recorder.info("cam$thread", "e$index", "d$index")
                    }
                } catch (interrupted: InterruptedException) {
                    failures.incrementAndGet()
                    Thread.currentThread().interrupt()
                } finally {
                    finished.countDown()
                }
            }
            worker.name = "trace-writer-$thread"
            workers.add(worker)
        }
        for (worker in workers) worker.start()
        start.countDown()
        assertTrue("workers did not finish in 30 s", finished.await(30, TimeUnit.SECONDS))
        for (worker in workers) worker.join(TimeUnit.SECONDS.toMillis(5))

        assertEquals("a worker was interrupted", 0, failures.get())
        assertEquals("the recorder absorbed an exception", 0, recorder.failureCount)
        assertEquals("the recorder dropped an event it had room for", 0, recorder.droppedCount())

        val events = recorder.snapshot()
        assertEquals(threadCount * perThread, events.size)

        // Nothing torn: every field of every event still belongs to the event it was written with.
        var checked = 0
        for (event in events) {
            assertTrue("area was torn: " + event.area, event.area.startsWith("cam"))
            assertTrue("event name was torn: " + event.event, event.event.startsWith("e"))
            assertNotNull("detail was lost: " + event.event, event.detail)
            assertEquals(
                "detail does not match its own event name",
                "d" + event.event.removePrefix("e"),
                event.detail,
            )
            assertEquals(Level.INFO, event.level)
            checked += 1
        }
        assertEquals(threadCount * perThread, checked)

        // Nothing lost: each thread's own sequence is intact and complete, in insertion order.
        for (thread in 0 until threadCount) {
            val mine = events.filter { it.area == "cam$thread" }.map { it.event.removePrefix("e").toInt() }
            assertEquals("thread $thread lost events", perThread, mine.size)
            assertEquals(
                "thread $thread lost events",
                (0 until perThread).toSet(),
                mine.toSet(),
            )
            for (index in 1 until mine.size) {
                assertTrue("thread $thread interleaved its own events", mine[index] > mine[index - 1])
            }
        }
    }

    @Test
    fun snapshotTakenDuringWritesNeverThrowsAndStaysOrdered() {
        val recorder = TraceRecorder(capacity = 64, throttleWindowMs = 0L)
        val stop = CountDownLatch(1)
        val writer = Thread {
            var index = 0
            while (stop.count > 0L) {
                recorder.info("camera", "e" + (index % 200), null)
                index += 1
            }
        }
        writer.start()
        try {
            repeat(200) {
                val events = recorder.snapshot()
                for (index in 1 until events.size) {
                    assertTrue(
                        "snapshot is not ordered",
                        events[index].sinceStartMs >= events[index - 1].sinceStartMs,
                    )
                }
            }
        } finally {
            stop.countDown()
            writer.join(TimeUnit.SECONDS.toMillis(5))
        }
        assertEquals(0, recorder.failureCount)
    }

    // ---------------------------------------------------------------- detail handling

    @Test
    fun detailIsFoldedToOneLine() {
        val recorder = recorderOf(FakeClock())
        recorder.info("camera", "bind", "first\nsecond\r\nthird\tfourth\rfifth")
        val detail = recorder.snapshot().single().detail.orEmpty()
        assertEquals("first second third fourth fifth", detail)
        assertFalse("detail kept a line break", detail.contains('\n'))
        assertFalse("detail kept a carriage return", detail.contains('\r'))
    }

    @Test
    fun detailIsClippedToThreeHundredCharacters() {
        val recorder = recorderOf(FakeClock())
        val long = "x".repeat(400)
        recorder.info("camera", "bind", long)
        val detail = recorder.snapshot().single().detail
        assertNotNull(detail)
        assertEquals(TraceRecorder.MAX_DETAIL_LENGTH, detail.orEmpty().length)
        assertTrue("clip did not mark the truncation", detail.orEmpty().endsWith("..."))
    }

    @Test
    fun blankDetailBecomesNullAndAbsentDetailStaysNull() {
        val recorder = recorderOf(FakeClock())
        recorder.info("camera", "a", null)
        recorder.info("camera", "b", "   ")
        val events = recorder.snapshot()
        assertNull(events[0].detail)
        assertNull(events[1].detail)
    }

    @Test
    fun oneLinePerEventWithNoTrailingWhitespace() {
        val clock = FakeClock()
        val recorder = recorderOf(clock)
        clock.elapsed = 12_345L
        recorder.info("camera", "bind", "lens 0")
        clock.elapsed = 20_000L
        recorder.warn("analysis", "slow")
        clock.elapsed = 21_000L
        recorder.error("capture", "write_failed", "no space")
        val events = recorder.snapshot()
        val text = TraceReport.text(device, events, recorder.summary())
        val lines = text.split("\n").dropLast(1)
        assertEquals("header is three lines plus one per event", 3 + events.size, lines.size)
        for (line in lines) {
            assertFalse("a line contains a carriage return", line.contains('\r'))
            assertEquals("a line has trailing whitespace", line.trimEnd(), line)
        }
        assertEquals(1, lines.size - 3 - 2)
    }

    @Test
    fun eachEventRendersExactlyOneLine() {
        val event = TraceEvent(
            atMs = 1_700_000_000_000L,
            sinceStartMs = 812L,
            level = Level.WARN,
            area = "camera",
            event = "bind_slow",
            detail = "812 ms on lens 0",
        )
        val line = TraceReport.formatLine(event)
        assertEquals(1, line.split("\n").size)
        assertEquals(line, line.trimEnd())
    }

    // ---------------------------------------------------------------- exact columns

    @Test
    fun lineHasTheExactDocumentedColumns() {
        val event = TraceEvent(
            atMs = 1_700_000_000_000L,
            sinceStartMs = 12_345L,
            level = Level.INFO,
            area = "camera",
            event = "bind",
            detail = "lens 0",
        )
        val line = TraceReport.formatLine(event)

        assertEquals("sign", '+', line[0])
        assertEquals("seconds column", " 12.345", line.substring(1, 8))
        assertEquals("unit", 's', line[8])
        assertEquals("gap", "  ", line.substring(9, 11))
        assertEquals("level column", "INFO ", line.substring(11, 16))
        assertEquals("gap", " ", line.substring(16, 17))
        assertEquals("area column", "camera  ", line.substring(17, 25))
        assertEquals("gap", " ", line.substring(25, 26))
        assertEquals("event column", "bind                 ", line.substring(26, 47))
        assertEquals("gap", " ", line.substring(47, 48))
        assertEquals("detail column", "lens 0", line.substring(48))
        assertEquals("prefix width", 48, TraceReport.LINE_PREFIX_WIDTH)
        assertEquals("total width", 48 + "lens 0".length, line.length)
    }

    @Test
    fun everyLevelPadsToFiveCharacters() {
        for (level in listOf(Level.INFO, Level.WARN, Level.ERROR)) {
            val line = TraceReport.formatLine(
                TraceEvent(0L, 0L, level, "camera", "e", null),
            )
            assertEquals(
                "level column for " + level.name,
                level.name.padEnd(5),
                line.substring(11, 16),
            )
        }
        assertEquals("ERROR", TraceReport.formatLine(
            TraceEvent(0L, 0L, Level.ERROR, "camera", "e", null),
        ).substring(11, 16))
    }

    @Test
    fun aLineWithNoDetailEndsAtTheEventColumn() {
        val line = TraceReport.formatLine(
            TraceEvent(0L, 1_000L, Level.INFO, "camera", "bind", null),
        )
        assertEquals("+  1.000s  INFO  camera   bind", line)
        // 26 characters of prefix, then the four-character event and no padding: the trailing
        // spaces of the event column are stripped, which is the no-trailing-whitespace rule.
        assertEquals(30, line.length)
    }

    @Test
    fun aNegativeOffsetKeepsTheColumnsAligned() {
        val negative = TraceReport.formatLine(
            TraceEvent(0L, -1_500L, Level.WARN, "camera", "bind", "back"),
        )
        val positive = TraceReport.formatLine(
            TraceEvent(0L, 1_500L, Level.WARN, "camera", "bind", "back"),
        )
        assertEquals("sign", '-', negative[0])
        assertEquals("seconds column", "  1.500", negative.substring(1, 8))
        assertEquals("same width either way", positive.length, negative.length)
        assertEquals("detail still starts at 48", "back", negative.substring(48))
    }

    @Test
    fun anOverLongAreaOrEventIsClippedNotShifted() {
        val line = TraceReport.formatLine(
            TraceEvent(
                0L,
                0L,
                Level.INFO,
                "a_very_long_area_name",
                "an_event_name_far_longer_than_the_column",
                "detail",
            ),
        )
        assertEquals("area column", "a_very_l", line.substring(17, 25))
        assertEquals("event column", "an_event_name_far_lon", line.substring(26, 47))
        assertEquals("detail still starts at 48", "detail", line.substring(48))
    }

    // ---------------------------------------------------------------- JSON

    @Test
    fun jsonRoundTripsThroughOrgJsonIncludingHostileCharacters() {
        val hostile = "he said \"hi\"\nline 2\tcol\\end\u0001\u000c back"
        val events = listOf(
            TraceEvent(1L, 0L, Level.ERROR, "capture", "write_failed", hostile),
            TraceEvent(2L, 1L, Level.INFO, "camera", "bind", null),
        )
        val summary = TraceSummary(
            recorded = 2,
            dropped = 3,
            throttled = 4,
            failures = 5,
            capacity = 2000,
            startedAtMs = 1_700_000_000_000L,
            durationMs = 12_480L,
        )
        val document = TraceReport.json(device, events, summary)
        assertTrue("document is not newline terminated", document.endsWith("\n"))

        val root = JSONObject(document)
        assertEquals(TraceReport.SCHEMA_VERSION, root.getInt("schema"))
        assertEquals("Sightline", root.getString("app"))
        assertEquals("0.9.3", root.getString("versionName"))
        assertEquals(93L, root.getLong("versionCode"))
        assertEquals("Google", root.getString("manufacturer"))
        assertEquals("Pixel 4a", root.getString("model"))
        assertEquals(33, root.getInt("sdkInt"))
        assertEquals(1_700_000_000_000L, root.getLong("startedAtMs"))
        assertEquals(12_480L, root.getLong("durationMs"))
        assertEquals(2000, root.getInt("capacity"))
        assertEquals(2, root.getInt("recorded"))
        assertEquals(3, root.getInt("dropped"))
        assertEquals(4, root.getInt("throttled"))
        assertEquals(5, root.getInt("failures"))
        assertTrue(root.getString("startedAt").endsWith("UTC"))

        val parsed = root.getJSONArray("events")
        assertEquals(2, parsed.length())
        val first = parsed.getJSONObject(0)
        assertEquals(1L, first.getLong("atMs"))
        assertEquals(0L, first.getLong("sinceStartMs"))
        assertEquals("ERROR", first.getString("level"))
        assertEquals("capture", first.getString("area"))
        assertEquals("write_failed", first.getString("event"))
        assertEquals("a hostile detail did not survive the round trip", hostile, first.getString("detail"))
        assertTrue("detail must be null, not empty", parsed.getJSONObject(1).isNull("detail"))
    }

    @Test
    fun emptyJsonIsStillAValidDocument() {
        val root = JSONObject(TraceReport.json(device, emptyList(), TraceSummary()))
        assertEquals(0, root.getJSONArray("events").length())
    }

    @Test
    fun quoteEscapesEveryCharacterThatWouldBreakAJsonString() {
        val cases = listOf(
            "\"" to "\"\\\"\"",
            "\\" to "\"\\\\\"",
            "\n" to "\"\\n\"",
            "\r" to "\"\\r\"",
            "\t" to "\"\\t\"",
            "\b" to "\"\\b\"",
            "\u000c" to "\"\\f\"",
            "\u0001" to "\"\\u0001\"",
        )
        for (pair in cases) {
            assertEquals("escaping " + pair.first, pair.second, TraceReport.quote(pair.first))
        }
    }

    @Test
    fun anUnpairedSurrogateIsEscapedSoItSurvivesUtf8() {
        val lone = "\ud83d"
        val quoted = TraceReport.quote(lone)
        assertEquals("\"\\ud83d\"", quoted)
        val root = JSONObject("{\"d\": " + quoted + "}")
        assertEquals(lone, root.getString("d"))
    }

    @Test
    fun jsonEscapesRatherThanDropsAMultiByteCharacter() {
        val text = "caf\u00e9 \u2014 \u0938\u0902\u0917\u0940\u0924"
        val root = JSONObject(TraceReport.json(device, listOf(
            TraceEvent(0L, 0L, Level.INFO, "camera", "bind", text),
        )))
        assertEquals(text, root.getJSONArray("events").getJSONObject(0).getString("detail"))
    }

    // ---------------------------------------------------------------- errors

    @Test
    fun errorCarriesTheExceptionClass() {
        val recorder = recorderOf(FakeClock())
        recorder.error("camera", "bind_failed", IllegalStateException("camera in use"))
        val event = recorder.snapshot().single()
        assertEquals(Level.ERROR, event.level)
        assertNotNull(event.detail)
        val detail = event.detail.orEmpty()
        assertTrue(
            "detail does not name the exception class: " + detail,
            detail.contains("IllegalStateException"),
        )
        assertTrue(
            "detail does not carry the message: " + detail,
            detail.contains("camera in use"),
        )
    }

    @Test
    fun errorWithOnlyAThrowableUsesTheOverloadAndKeepsTheClass() {
        val recorder = recorderOf(FakeClock())
        recorder.error("capture", "write_failed", RuntimeException("no space left"))
        val detail = recorder.snapshot().single().detail
        assertNotNull(detail)
        assertEquals("RuntimeException: no space left", detail)
    }

    @Test
    fun aLiteralNullThirdArgumentResolvesAndRecordsNoException() {
        // Proves the two error() overloads do not make the obvious call ambiguous: Kotlin binds the
        // literal null to the Throwable overload and the event simply carries no detail.
        val recorder = recorderOf(FakeClock())
        recorder.error("camera", "bind", null)
        val event = recorder.snapshot().single()
        assertEquals(Level.ERROR, event.level)
        assertNull(event.detail)
        assertEquals(0, recorder.failureCount)
    }

    @Test
    fun errorKeepsBothTheContextAndTheException() {
        val recorder = recorderOf(FakeClock())
        recorder.error("capture", "write_failed", IllegalArgumentException("bad uri"), "output: /dcim/a.jpg")
        val detail = recorder.snapshot().single().detail
        assertNotNull(detail)
        assertTrue(detail.orEmpty().startsWith("output: /dcim/a.jpg"))
        assertTrue(detail.orEmpty().contains("IllegalArgumentException"))
        assertTrue(detail.orEmpty().contains("bad uri"))
    }

    @Test
    fun aThrowableWithNoMessageStillNamesItsClass() {
        val recorder = recorderOf(FakeClock())
        recorder.error("camera", "bind_failed", NullPointerException())
        val detail = recorder.snapshot().single().detail
        assertEquals("NullPointerException", detail)
    }

    @Test
    fun aFoldedExceptionDetailIsStillOneLineAndClipped() {
        val recorder = recorderOf(FakeClock())
        val deep = IllegalStateException("line one\nline two\n" + "z".repeat(400))
        recorder.error("camera", "bind_failed", deep)
        val detail = recorder.snapshot().single().detail
        assertNotNull(detail)
        assertFalse(detail.orEmpty().contains('\n'))
        assertTrue(detail.orEmpty().length <= TraceRecorder.MAX_DETAIL_LENGTH)
    }

    // ---------------------------------------------------------------- clear

    @Test
    fun clearEmptiesTheBufferAndTheCounters() {
        val clock = FakeClock()
        val recorder = recorderOf(clock, capacity = 2)
        for (index in 0 until 4) {
            clock.elapsed = index.toLong()
            recorder.info("camera", "e$index")
        }
        assertEquals(2, recorder.droppedCount())
        recorder.clear()
        assertEquals(0, recorder.eventCount)
        assertEquals(0, recorder.snapshot().size)
        assertEquals(0, recorder.droppedCount())
        assertEquals(0, recorder.throttledCount)
        assertEquals(0, recorder.failureCount)
        recorder.info("camera", "after")
        assertEquals(listOf("after"), recorder.snapshot().map { it.event })
    }

    // ---------------------------------------------------------------- flushTo

    @Test
    fun flushToAppendsOnlyNewEvents() {
        val directory = Files.createTempDirectory("sightline-trace").toFile()
        val file = File(directory, "nested/trace.txt")
        val clock = FakeClock()
        val recorder = recorderOf(clock)

        clock.elapsed = 1_000L
        recorder.info("camera", "a")
        clock.elapsed = 2_000L
        recorder.info("camera", "b")
        assertEquals(2, recorder.flushTo(file))
        val afterFirst = file.readLines(StandardCharsets.UTF_8)
        assertEquals(2, afterFirst.size)
        assertTrue(afterFirst[0].endsWith("a"))
        assertTrue(afterFirst[1].endsWith("b"))

        clock.elapsed = 3_000L
        recorder.info("camera", "c")
        assertEquals(1, recorder.flushTo(file))
        val afterSecond = file.readLines(StandardCharsets.UTF_8)
        assertEquals(3, afterSecond.size)
        assertTrue(afterSecond[2].endsWith("c"))

        // A third flush with nothing new must write nothing at all, not repeat the last two.
        assertEquals(0, recorder.flushTo(file))
        assertEquals(3, file.readLines(StandardCharsets.UTF_8).size)

        // The same via the path overload, for a call site that holds a String.
        assertEquals(0, recorder.flushTo(file.absolutePath))
        directory.deleteRecursively()
    }

    @Test
    fun flushToStillWritesPendingEventsAfterAnEviction() {
        val directory = Files.createTempDirectory("sightline-trace-evict").toFile()
        val file = File(directory, "trace.txt")
        val clock = FakeClock()
        val recorder = recorderOf(clock, capacity = 4)

        clock.elapsed = 1_000L
        recorder.info("camera", "a")
        recorder.info("camera", "b")
        assertEquals(2, recorder.flushTo(file))

        // Two more events fit; the fifth evicts "a" from the head, so the flushed offset must
        // follow it or the next flush repeats "b" and skips "e".
        clock.elapsed = 2_000L
        recorder.info("camera", "c")
        clock.elapsed = 3_000L
        recorder.info("camera", "d")
        assertEquals(2, recorder.flushTo(file))
        clock.elapsed = 4_000L
        recorder.info("camera", "e")
        assertEquals(1, recorder.droppedCount())
        assertEquals(1, recorder.flushTo(file))

        val written = file.readLines(StandardCharsets.UTF_8).map { it.substringAfterLast(' ') }
        assertEquals(listOf("a", "b", "c", "d", "e"), written)
        directory.deleteRecursively()
    }

    @Test
    fun flushToNeverThrowsOnAnImpossiblePath() {
        val directory = Files.createTempDirectory("sightline-trace-bad").toFile()
        val blocker = File(directory, "blocker")
        blocker.writeText("this is a file, not a directory", StandardCharsets.UTF_8)
        val impossible = File(blocker, "trace.txt")

        val recorder = recorderOf(FakeClock())
        recorder.info("camera", "a")

        val written = recorder.flushTo(impossible)
        assertEquals("a failed write must report zero", 0, written)
        assertEquals("the absorbed failure must be counted", 1, recorder.failureCount)
        // The events are still pending: a failed write loses nothing.
        assertEquals(1, recorder.eventCount)
        assertFalse(impossible.exists())
        directory.deleteRecursively()
    }

    @Test
    fun flushToOnAnEmptyBufferWritesNothing() {
        val directory = Files.createTempDirectory("sightline-trace-empty").toFile()
        val file = File(directory, "trace.txt")
        val recorder = recorderOf(FakeClock())
        assertEquals(0, recorder.flushTo(file))
        assertFalse(file.exists())
        assertEquals(0, recorder.failureCount)
        directory.deleteRecursively()
    }

    // ---------------------------------------------------------------- never throw

    @Test
    fun aThrowingClockIsAbsorbedAndCountedRatherThanPropagated() {
        var broken = false
        val recorder = TraceRecorder(
            wallClockMs = {
                if (broken) throw IllegalStateException("clock died") else 1_700_000_000_000L
            },
            elapsedClockMs = { 0L },
        )
        recorder.info("camera", "before")
        broken = true
        recorder.info("camera", "after")
        recorder.warn("camera", "after-warn")
        recorder.error("camera", "after-error", IllegalStateException("x"))
        assertEquals("the healthy event must survive", 1, recorder.eventCount)
        assertEquals("three absorbed failures", 3, recorder.failureCount)
        assertEquals(listOf("before"), recorder.snapshot().map { it.event })
    }

    // ---------------------------------------------------------------- throttle

    @Test
    fun identicalInfoInsideTheWindowIsThrottledAndCounted() {
        val clock = FakeClock()
        val recorder = recorderOf(clock, throttleWindowMs = 100L)

        recorder.info("analysis", "frame", "ok")
        clock.wall += 10L
        recorder.info("analysis", "frame", "ok")
        clock.wall += 10L
        recorder.info("analysis", "frame", "ok")
        assertEquals(1, recorder.eventCount)
        assertEquals(2, recorder.throttledCount)

        // Outside the window the event is recorded again, so a stuck callback still leaves a
        // periodic marker instead of going silent.
        clock.wall += 100L
        recorder.info("analysis", "frame", "ok")
        assertEquals(2, recorder.eventCount)

        // A different detail is a different event and is never suppressed.
        clock.wall += 1L
        recorder.info("analysis", "frame", "different")
        assertEquals(3, recorder.eventCount)
    }

    @Test
    fun warnAndErrorAreNeverThrottled() {
        val clock = FakeClock()
        val recorder = recorderOf(clock, throttleWindowMs = 10_000L)
        repeat(3) {
            clock.wall += 1L
            recorder.warn("camera", "retry")
        }
        repeat(3) {
            clock.wall += 1L
            recorder.error("camera", "failed", IllegalStateException("x"))
        }
        assertEquals(6, recorder.eventCount)
        assertEquals(0, recorder.throttledCount)
    }

    @Test
    fun aThrottleWindowOfZeroDisablesTheThrottle() {
        val clock = FakeClock()
        val recorder = recorderOf(clock, throttleWindowMs = 0L)
        repeat(5) { recorder.info("camera", "same", "same") }
        assertEquals(5, recorder.eventCount)
        assertEquals(0, recorder.throttledCount)
    }

    // ---------------------------------------------------------------- summary and document

    @Test
    fun summaryReportsTheCountsTheHeaderPrints() {
        val clock = FakeClock()
        val recorder = recorderOf(clock, capacity = 2, throttleWindowMs = 100L)
        clock.elapsed = 0L
        recorder.info("camera", "a")
        recorder.info("camera", "a")
        clock.elapsed = 500L
        recorder.info("camera", "b")
        clock.elapsed = 900L
        recorder.info("camera", "c")
        val summary = recorder.summary()
        assertEquals(2, summary.recorded)
        assertEquals(1, summary.dropped)
        assertEquals(1, summary.throttled)
        assertEquals(0, summary.failures)
        assertEquals(2, summary.capacity)
        assertEquals(recorder.startMs, summary.startedAtMs)
        assertEquals(900L, summary.durationMs)
    }

    @Test
    fun headerNamesTheDeviceAndTheCounts() {
        val header = TraceReport.header(
            device,
            TraceSummary(
                recorded = 137,
                dropped = 0,
                throttled = 4,
                failures = 0,
                capacity = 2000,
                startedAtMs = 1_700_000_000_000L,
                durationMs = 12_480L,
            ),
        )
        val lines = header.split("\n").dropLast(1)
        assertEquals(3, lines.size)
        assertTrue(lines[0].contains("Sightline trace 0.9.3 (93)"))
        assertTrue(lines[1].contains("Google Pixel 4a"))
        assertTrue(lines[1].contains("Android API 33"))
        assertTrue(lines[2].contains("12.5 s"))
        assertTrue(lines[2].contains("137 events"))
        assertTrue(lines[2].contains("cap 2000"))
        assertTrue(lines[2].contains("0 dropped"))
        assertTrue(lines[2].contains("4 throttled"))
        assertTrue(lines[2].contains("UTC"))
        for (line in lines) {
            assertEquals(line.trimEnd(), line)
        }
    }

    @Test
    fun documentIsHeaderThenOptionalSelfTestThenLinesThenJson() {
        val clock = FakeClock()
        val recorder = recorderOf(clock)
        clock.elapsed = 1_000L
        recorder.info("camera", "bind", "lens 0")
        val events = recorder.snapshot()
        val summary = recorder.summary()

        val document = TraceReport.document(device, events, "PASS camera_bind\nFAIL capture_write", summary)
        val selfTestAt = document.indexOf(TraceReport.SELF_TEST_MARKER)
        val lineAt = document.indexOf(TraceReport.formatLine(events.single()))
        val jsonAt = document.indexOf(TraceReport.JSON_MARKER)
        assertTrue("self-test section missing", selfTestAt >= 0)
        assertTrue("self-test must precede the events", selfTestAt < lineAt)
        assertTrue("the events must precede the JSON", lineAt < jsonAt)
        assertTrue("the document must start with the header", document.startsWith("Sightline trace"))
        assertTrue("the document must be newline terminated", document.endsWith("\n"))
        assertTrue(document.contains("PASS camera_bind"))

        // The JSON half is still a parseable document on its own.
        val jsonHalf = document.substring(jsonAt + TraceReport.JSON_MARKER.length).trim()
        val root = JSONObject(jsonHalf)
        assertEquals(1, root.getJSONArray("events").length())
        assertEquals(1, root.getInt("recorded"))
    }

    @Test
    fun documentOmitsTheSelfTestSectionWhenThereIsNoBlock() {
        val recorder = recorderOf(FakeClock())
        recorder.info("camera", "bind")
        val document = TraceReport.document(device, recorder.snapshot(), null, recorder.summary())
        assertFalse(document.contains(TraceReport.SELF_TEST_MARKER))
        assertTrue(document.contains(TraceReport.JSON_MARKER))
        assertFalse(document.contains("\n\n"))

        val blank = TraceReport.document(device, recorder.snapshot(), "   ", recorder.summary())
        assertFalse("a blank block must not grow an empty heading", blank.contains(TraceReport.SELF_TEST_MARKER))
    }

    @Test
    fun textHasNoTrailingWhitespaceAndOneLinePerEvent() {
        val clock = FakeClock()
        val recorder = recorderOf(clock)
        clock.elapsed = 0L
        recorder.info("camera", "a")
        clock.elapsed = 1L
        recorder.warn("camera", "b", "note")
        clock.elapsed = 2L
        recorder.error("camera", "c")
        val text = TraceReport.text(device, recorder.snapshot(), recorder.summary())
        val lines = text.split("\n").dropLast(1)
        assertEquals(6, lines.size)
        for (line in lines) {
            assertEquals("trailing whitespace in: [" + line + "]", line.trimEnd(), line)
        }
    }

    @Test
    fun clipMarksATruncationAndLeavesShortTextAlone() {
        assertEquals("short", TraceReport.clip("short", 300))
        val clipped = TraceReport.clip("x".repeat(400), 300)
        assertEquals(300, clipped.length)
        assertTrue(clipped.endsWith("..."))
        assertEquals("ab", TraceReport.clip("abcdef", 2))
    }

    @Test
    fun formatSecondsIsOneDecimal() {
        assertEquals("12.5 s", TraceReport.formatSeconds(12_480L))
        assertEquals("0.0 s", TraceReport.formatSeconds(0L))
        try {
            TraceReport.formatLine(TraceEvent(0L, 0L, Level.INFO, "camera", "bind", null))
        } catch (unexpected: RuntimeException) {
            fail("formatLine threw: " + unexpected.message)
        }
    }
}
