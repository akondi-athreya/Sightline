package app.sightline.library

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Tests for [ShotEntry] and [ShotIndex]: the row codec, the newest-first
 * ordering, and the cap. These run on a plain JVM with no Android runtime,
 * which is the whole point of hand-writing the JSON.
 */
class ShotIndexTest {

    // ---- row codec -------------------------------------------------------

    @Test
    fun rowRoundTripsWithEveryFieldIntact() {
        val original = ShotEntry(
            id = "8f3c1d2e",
            originalPath = "/files/originals/8f3c1d2e.jpg",
            galleryUri = "content://media/external/images/media/42",
            thumbnailPath = "/files/originals/thumbs/8f3c1d2e.jpg",
            recipeJson = "{\"version\":1,\"look\":\"warm\"}",
            capturedAt = 1_733_000_000_123L,
            width = 4032,
            height = 3024,
            cameraId = "0",
            deviceModel = "Pixel 8 Pro",
        )

        val decoded = ShotEntry.fromJson(original.toJson())

        assertEquals(original, decoded)
        assertEquals("8f3c1d2e", decoded.id)
        assertEquals("/files/originals/8f3c1d2e.jpg", decoded.originalPath)
        assertEquals("content://media/external/images/media/42", decoded.galleryUri)
        assertEquals("/files/originals/thumbs/8f3c1d2e.jpg", decoded.thumbnailPath)
        assertEquals("{\"version\":1,\"look\":\"warm\"}", decoded.recipeJson)
        assertEquals(1_733_000_000_123L, decoded.capturedAt)
        assertEquals(4032, decoded.width)
        assertEquals(3024, decoded.height)
        assertEquals("0", decoded.cameraId)
        assertEquals("Pixel 8 Pro", decoded.deviceModel)
    }

    @Test
    fun unknownFieldIsIgnored() {
        val text = """
            {
              "id": "a1",
              "originalPath": "/files/originals/a1.jpg",
              "capturedAt": 5,
              "lensFacing": "back",
              "futureField": {"nested": [1, 2, 3]}
            }
        """.trimIndent()

        val entry = ShotEntry.fromJson(text)

        assertEquals("a1", entry.id)
        assertEquals("/files/originals/a1.jpg", entry.originalPath)
        assertEquals(5L, entry.capturedAt)
    }

    @Test
    fun missingOptionalFieldsTakeDefaults() {
        val entry = ShotEntry.fromJson("{\"id\":\"a1\",\"originalPath\":\"/o/a1.jpg\"}")

        assertNull(entry.galleryUri)
        assertNull(entry.thumbnailPath)
        assertNull(entry.cameraId)
        assertNull(entry.deviceModel)
        assertEquals("", entry.recipeJson)
        assertEquals(0L, entry.capturedAt)
        assertEquals(0, entry.width)
        assertEquals(0, entry.height)
    }

    @Test
    fun missingIdThrowsWithAClearMessage() {
        try {
            ShotEntry.fromJson("{\"originalPath\":\"/o/a1.jpg\"}")
            fail("a row without an id must not parse")
        } catch (e: ShotFormatException) {
            val message = e.message ?: ""
            assertTrue("message was: $message", message.contains("missing required field"))
            assertTrue("message was: $message", message.contains("\"id\""))
        }
    }

    @Test
    fun missingOriginalPathThrowsWithAClearMessage() {
        try {
            ShotEntry.fromJson("{\"id\":\"a1\"}")
            fail("a row without an originalPath must not parse")
        } catch (e: ShotFormatException) {
            val message = e.message ?: ""
            assertTrue("message was: $message", message.contains("missing required field"))
            assertTrue("message was: $message", message.contains("\"originalPath\""))
        }
    }

    @Test
    fun idOfTheWrongTypeIsRejectedRatherThanCoerced() {
        try {
            ShotEntry.fromJson("{\"id\":17,\"originalPath\":\"/o/a1.jpg\"}")
            fail("a numeric id must not be coerced to a string")
        } catch (e: ShotFormatException) {
            val message = e.message ?: ""
            assertTrue("message was: $message", message.contains("\"id\""))
            assertTrue("message was: $message", message.contains("17"))
        }
    }

    @Test
    fun recipeJsonSurvivesQuotesBackslashesAndNewlines() {
        val recipe = "{\"version\":1,\"note\":\"line1\\nline2 \\\"quoted\\\" \\\\ path\"}"
        val entry = ShotEntry(id = "a1", originalPath = "/o/a1.jpg", recipeJson = recipe)

        val decoded = ShotEntry.fromJson(entry.toJson())

        assertEquals(recipe, decoded.recipeJson)
    }

    // ---- index ordering, cap and edits ----------------------------------

    @Test
    fun indexSortsNewestFirstOnLoad() {
        val oldest = entry("oldest", 1_000L)
        val middle = entry("middle", 2_000L)
        val newest = entry("newest", 3_000L)

        val index = ShotIndex.fromJson(
            "{\"entries\":[" + oldest.toJson() + "," + newest.toJson() + "," + middle.toJson() + "]}"
        )

        assertEquals(listOf("newest", "middle", "oldest"), index.entries.map { it.id })
    }

    @Test
    fun indexRoundTripsThroughJson() {
        val index = ShotIndex.of(listOf(entry("a", 10L), entry("b", 20L), entry("c", 30L)))

        val decoded = ShotIndex.fromJson(index.toJson())

        assertEquals(3, decoded.size)
        assertEquals(listOf("c", "b", "a"), decoded.entries.map { it.id })
        assertEquals(index.entries, decoded.entries)
    }

    @Test
    fun emptyIndexRoundTrips() {
        val decoded = ShotIndex.fromJson(ShotIndex.EMPTY.toJson())

        assertTrue(decoded.isEmpty())
        assertEquals("{\"entries\":[]}", decoded.toJson())
    }

    @Test
    fun capDropsTheOldestNotTheNewest() {
        val rows = (0..ShotIndex.MAX_ENTRIES).map { i -> entry("shot-$i", i.toLong()) }

        val index = ShotIndex.of(rows)

        assertEquals(ShotIndex.MAX_ENTRIES, index.size)
        assertNull("the oldest shot must be the one dropped", index.find("shot-0"))
        assertNotNull("the newest shot must be kept", index.find("shot-${ShotIndex.MAX_ENTRIES}"))
        assertEquals("shot-${ShotIndex.MAX_ENTRIES}", index.entries.first().id)
        assertEquals("shot-1", index.entries.last().id)
    }

    @Test
    fun capIsAppliedWhenLoadingFromJson() {
        val rows = (0..ShotIndex.MAX_ENTRIES).map { i -> entry("shot-$i", i.toLong()) }
        val text = "{\"entries\":" + rows.joinToString(separator = ",", prefix = "[", postfix = "]") { it.toJson() } + "}"

        val index = ShotIndex.fromJson(text)

        assertEquals(ShotIndex.MAX_ENTRIES, index.size)
        assertNull(index.find("shot-0"))
        assertNotNull(index.find("shot-${ShotIndex.MAX_ENTRIES}"))
    }

    @Test
    fun addRemoveUpdateAndFind() {
        val base = ShotIndex.EMPTY.add(entry("a", 10L))

        assertEquals(1, base.size)
        assertEquals("a", base.find("a")?.id)
        assertNull(base.find("missing"))

        val edited = base.update("a") { row -> row.copy(recipeJson = "{\"version\":1,\"look\":\"cool\"}") }
        assertEquals("{\"version\":1,\"look\":\"cool\"}", edited.find("a")?.recipeJson)

        val removed = edited.remove("a")
        assertTrue(removed.isEmpty())
        assertEquals("the original index is immutable", 1, edited.size)
    }

    @Test
    fun updateOfAnUnknownIdIsANoOp() {
        val index = ShotIndex.of(listOf(entry("a", 10L)))

        val result = index.update("ghost") { row -> row.copy(capturedAt = 99L) }

        assertEquals(listOf("a"), result.entries.map { it.id })
        assertEquals(10L, result.find("a")?.capturedAt)
    }

    @Test
    fun updateResortsWhenCapturedAtChanges() {
        val index = ShotIndex.of(listOf(entry("a", 10L), entry("b", 20L)))

        val result = index.update("a") { row -> row.copy(capturedAt = 30L) }

        assertEquals(listOf("a", "b"), result.entries.map { it.id })
    }

    @Test
    fun rowsCapturedInTheSameMillisecondKeepTheirOrder() {
        val index = ShotIndex.of(listOf(entry("first", 500L), entry("second", 500L)))

        assertEquals(listOf("first", "second"), index.entries.map { it.id })
        assertFalse(index.entries.isEmpty())
    }

    private fun entry(id: String, capturedAt: Long): ShotEntry = ShotEntry(
        id = id,
        originalPath = "/files/originals/$id.jpg",
        galleryUri = "content://media/external/images/media/$id",
        thumbnailPath = "/files/originals/thumbs/$id.jpg",
        recipeJson = "{\"version\":1}",
        capturedAt = capturedAt,
        width = 4032,
        height = 3024,
        cameraId = "0",
        deviceModel = "Pixel 8",
    )
}
