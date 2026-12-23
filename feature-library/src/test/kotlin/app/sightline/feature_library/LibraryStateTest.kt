package app.sightline.feature_library

import app.sightline.library.ShotEntry
import app.sightline.library.ShotIndex
import java.time.Instant
import java.util.Locale
import java.util.TimeZone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The library screen's state machine, executed on a plain JVM.
 *
 * Every rule this file asserts is one the user can see: whether a first run says "no shots" or
 * "still reading", whether a corrupt index shows a grid, whether the newest shot is at the top,
 * whether a failed delete loses a photo. None of them needs Compose, a device or a file system, so
 * none of them is left to a manual check.
 */
class LibraryStateTest {

    // ---- fixtures ------------------------------------------------------------------------------

    private fun shot(
        id: String,
        capturedAt: Long,
        thumbnailPath: String? = "/thumbs/$id.jpg",
    ): LibraryShot = LibraryShot(
        id = id,
        masterPath = "/originals/$id.jpg",
        thumbnailPath = thumbnailPath,
        capturedAt = capturedAt,
        width = 3024,
        height = 4032,
        galleryUri = "content://media/external/images/media/$id",
    )

    private fun entry(id: String, capturedAt: Long): ShotEntry = ShotEntry(
        id = id,
        originalPath = "/originals/$id.jpg",
        capturedAt = capturedAt,
    )

    // ---- Loading is not Empty ------------------------------------------------------------------

    @Test
    fun aStoreStillBeingReadIsLoadingAndNotAnEmptyGrid() {
        val state = gridStateOf(StoreRead.Reading, emptyList())

        assertEquals(LibraryState.Loading, state)
        // The distinction the requirement is about: a read that has not answered is not a library
        // that has nothing in it.
        assertNotEquals(LibraryState.Empty, state)
    }

    @Test
    fun anEmptyStoreIsEmptyAndNotLoading() {
        val read = StoreRead.Loaded(ShotIndex.EMPTY)

        val state = gridStateOf(read, shotsOf(read))

        assertEquals(LibraryState.Empty, state)
        assertNotEquals(LibraryState.Loading, state)
    }

    @Test
    fun aStoreWithShotsIsReadyAndNeitherOfTheTwoEmptyStates() {
        val read = StoreRead.Loaded(ShotIndex.of(listOf(entry("a", 100L))))

        val state = gridStateOf(read, shotsOf(read))

        assertTrue(state is LibraryState.Ready)
        assertNotEquals(LibraryState.Empty, state)
        assertNotEquals(LibraryState.Loading, state)
    }

    // ---- Corrupt is its own state --------------------------------------------------------------

    @Test
    fun aCorruptIndexCarriesItsReasonAndIsNotAnEmptyGrid() {
        val read = StoreRead.Corrupt("shot index is missing required field \"entries\"", "/index.corrupt-1")

        val state = gridStateOf(read, emptyList())

        assertTrue(state is LibraryState.Corrupt)
        val corrupt = state as LibraryState.Corrupt
        assertEquals("shot index is missing required field \"entries\"", corrupt.reason)
        assertEquals("/index.corrupt-1", corrupt.quarantinePath)
        assertNotEquals(LibraryState.Empty, state)
        assertNotEquals(LibraryState.Loading, state)
    }

    @Test
    fun aCorruptIndexIsNotTalkedIntoShowingAShotsList() {
        // A caller that passes rows alongside a corrupt read must not get a grid: the rows are a
        // guess, and drawing them would be the "empty library plus one save" mistake in reverse.
        val read = StoreRead.Corrupt("unreadable", null)

        val state = gridStateOf(read, listOf(shot("a", 100L), shot("b", 200L)))

        assertTrue(state is LibraryState.Corrupt)
    }

    @Test
    fun aCorruptLibraryRefusesWritesWhileEveryOtherStateAllowsThem() {
        assertFalse(LibraryState.Corrupt("unreadable", null).allowsWrites())
        assertTrue(LibraryState.Empty.allowsWrites())
        assertTrue(LibraryState.Loading.allowsWrites())
        assertTrue(LibraryState.Ready(listOf(shot("a", 100L))).allowsWrites())
    }

    // ---- ordering ------------------------------------------------------------------------------

    @Test
    fun shotsAreOrderedNewestFirstWhateverOrderTheyArriveIn() {
        val read = StoreRead.Loaded(ShotIndex.EMPTY)
        val unsorted = listOf(shot("old", 100L), shot("newest", 300L), shot("middle", 200L))

        val state = gridStateOf(read, unsorted)

        assertTrue(state is LibraryState.Ready)
        val ids = (state as LibraryState.Ready).shots.map { cell -> cell.id }
        assertEquals(listOf("newest", "middle", "old"), ids)
    }

    @Test
    fun shotsCapturedInTheSameMillisecondKeepTheirOrder() {
        val read = StoreRead.Loaded(ShotIndex.EMPTY)
        val sameInstant = listOf(shot("first", 500L), shot("second", 500L))

        val state = gridStateOf(read, sameInstant)

        assertEquals(
            listOf("first", "second"),
            (state as LibraryState.Ready).shots.map { cell -> cell.id },
        )
    }

    // ---- delete --------------------------------------------------------------------------------

    @Test
    fun aSuccessfulDeleteRemovesTheRow() {
        val state = LibraryState.Ready(listOf(shot("a", 300L), shot("b", 200L)))

        val applied = state.afterDelete(DeleteOutcome.Deleted("a"))

        assertEquals(listOf("b"), (applied.state as LibraryState.Ready).shots.map { cell -> cell.id })
        assertNull(applied.notice)
    }

    @Test
    fun deletingTheLastShotLeavesTheEmptyState() {
        val state = LibraryState.Ready(listOf(shot("only", 100L)))

        val applied = state.afterDelete(DeleteOutcome.Deleted("only"))

        assertEquals(LibraryState.Empty, applied.state)
    }

    @Test
    fun aFailedDeleteKeepsTheRowAndCarriesTheReason() {
        val state = LibraryState.Ready(listOf(shot("a", 300L), shot("b", 200L)))

        val applied = state.afterDelete(
            DeleteOutcome.Failed("a", "ShotStoreException: the index could not be replaced"),
        )

        assertEquals(state, applied.state)
        assertEquals(
            listOf("a", "b"),
            (applied.state as LibraryState.Ready).shots.map { cell -> cell.id },
        )
        val notice = applied.notice
        assertTrue(notice != null && notice.contains("the index could not be replaced"))
    }

    @Test
    fun aDeleteOnACorruptLibraryChangesNothing() {
        val corrupt = LibraryState.Corrupt("unreadable", "/index.corrupt-1")

        val applied = corrupt.afterDelete(DeleteOutcome.Deleted("a"))

        assertEquals(corrupt, applied.state)
    }

    // ---- thumbnails ----------------------------------------------------------------------------

    @Test
    fun aShotWithNoThumbnailRecordedIsAPlaceholder() {
        assertEquals(
            ThumbnailSource.Placeholder,
            thumbnailSourceOf(null, exists = { true }),
        )
        assertEquals(
            ThumbnailSource.Placeholder,
            thumbnailSourceOf("   ", exists = { true }),
        )
    }

    @Test
    fun aShotWhoseThumbnailFileIsMissingIsAPlaceholderNotACrash() {
        val recorded = "/thumbs/gone.jpg"

        val source = thumbnailSourceOf(recorded, exists = { candidate -> candidate != recorded })

        assertEquals(ThumbnailSource.Placeholder, source)
        assertNull(sourcePathOf(source))
    }

    @Test
    fun aShotWhoseThumbnailFileExistsIsDecoded() {
        val recorded = "/thumbs/there.jpg"

        val source = thumbnailSourceOf(recorded, exists = { candidate -> candidate == recorded })

        assertEquals(ThumbnailSource.File(recorded), source)
        assertEquals(recorded, sourcePathOf(source))
    }

    @Test
    fun aDecodeThatThrowsBecomesAPlaceholderAndTheFailureIsReported() {
        val failures = ArrayList<Throwable>()

        val decoded = decodeOrNull<String>(
            decode = { throw IllegalStateException("truncated JPEG") },
            onFailure = { failure -> failures.add(failure) },
        )

        assertNull(decoded)
        assertEquals(1, failures.size)
        assertEquals("IllegalStateException", failures[0].javaClass.simpleName)
    }

    @Test
    fun aDecodeThatReturnsNothingBecomesAPlaceholder() {
        val failures = ArrayList<Throwable>()

        val decoded = decodeOrNull<String>(
            decode = { null },
            onFailure = { failure -> failures.add(failure) },
        )

        assertNull(decoded)
        // A decoder that answers null is not a failure; nothing is reported for it.
        assertTrue(failures.isEmpty())
    }

    // ---- the tap target ------------------------------------------------------------------------

    @Test
    fun aTapOpensThePrivateMasterAndNotTheGalleryCopy() {
        val cell = shot("a", 100L)

        assertEquals("/originals/a.jpg", openPathOf(cell))
        assertNotEquals(cell.galleryUri, openPathOf(cell))
    }

    // ---- the accessibility label ---------------------------------------------------------------

    @Test
    fun theCellLabelNamesTheDateAndBothGestures() {
        val captured = Instant.parse("2026-12-21T14:32:00Z").toEpochMilli()

        val label = cellDescription(shot("a", captured))

        assertTrue(label.contains("21 Dec 2026, 14:32"))
        assertTrue(label.contains("Tap to open"))
        assertTrue(label.contains("Press and hold to delete"))
    }

    @Test
    fun theStampIsFormattedInTheZoneItIsGiven() {
        val captured = Instant.parse("2026-12-21T14:32:00Z").toEpochMilli()

        assertEquals(
            "21 Dec 2026, 14:32",
            shotStamp(captured, Locale.UK, TimeZone.getTimeZone("UTC")),
        )
        assertEquals(
            "21 Dec 2026, 20:02",
            shotStamp(captured, Locale.UK, TimeZone.getTimeZone("Asia/Kolkata")),
        )
    }

    // ---- the decode size -----------------------------------------------------------------------

    @Test
    fun aCellIsNeverDecodedAtFullResolution() {
        // A 12 MP master, 3024 x 4032, for a cell whose long edge is 480 px.
        val sample = thumbnailSampleSizeFor(3024, 4032, 480)

        // 4032 / 480 is 8.4, so the smallest power of two that fits is 16: 252 px on the long edge.
        assertEquals(16, sample)
        assertTrue(4032 / sample <= 480)
        assertTrue(sample > 1)
    }

    @Test
    fun aThumbnailSmallerThanTheCellIsNotUpscaled() {
        assertEquals(1, thumbnailSampleSizeFor(160, 213, 480))
    }

    @Test
    fun aFailedBoundsDecodeDoesNotDriveTheLoop() {
        assertEquals(1, thumbnailSampleSizeFor(-1, -1, 480))
        assertEquals(1, thumbnailSampleSizeFor(0, 0, 0))
    }

    @Test
    fun theCellWidthLeavesRoomForTheGuttersAndPadding() {
        // 1080 px of screen, 3 columns, 2 dp gutters at 2.75x density = 6 px.
        val width = cellWidthPxOf(availableWidthPx = 1080, columns = 3, gutterPx = 6)

        assertEquals((1080 - 6 * 4) / 3, width)
    }

    @Test
    fun aZeroWidthGridStillProducesADecodableCell() {
        assertEquals(1, cellWidthPxOf(availableWidthPx = 0, columns = 3, gutterPx = 6))
        // A column count below one is treated as one rather than dividing by zero.
        assertEquals(1080 - 6 * 2, cellWidthPxOf(availableWidthPx = 1080, columns = 0, gutterPx = 6))
    }

    @Test
    fun theLongEdgeOfACellIsFourThirdsItsWidth() {
        assertEquals(183, thumbnailLongEdgePx(137))
    }
}
