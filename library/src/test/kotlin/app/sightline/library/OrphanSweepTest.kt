package app.sightline.library

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * The retention rule that reclaims the full-size JPEGs nothing else can delete.
 *
 * The leak this closes is invisible to the user: masters accumulate in `filesDir/originals` at
 * 3-6 MB a shot and the only code that ever deleted one was `ShotStore.deleteShot`, which needs an
 * index row. So the tests are split the same way the fix is: the *decision* is a pure function with
 * exact boundaries, and the *runner* is exercised over a real temporary directory.
 */
class OrphanSweepTest {

    @get:Rule
    val folder = TemporaryFolder()

    private val now = 1_700_000_000_000L
    private val grace = ShotStore.DEFAULT_ORPHAN_GRACE_MS

    private fun candidate(
        id: String,
        lastModifiedMs: Long?,
        sizeBytes: Long = 4_000_000L,
    ): OrphanCandidate = OrphanCandidate(
        id = id,
        path = "/data/user/0/app.sightline/files/originals/$id",
        sizeBytes = sizeBytes,
        lastModifiedMs = lastModifiedMs,
    )

    @Test
    fun aReferencedFileIsNeverReturnedHoweverOldItIs() {
        val ancient = candidate("IMG_1_a_1.jpg", lastModifiedMs = 0L + 1_000L)
        val result = orphansToDelete(
            files = listOf(ancient),
            referencedIds = setOf("IMG_1_a_1.jpg"),
            nowMs = now,
            graceMs = grace,
        )
        assertTrue("a referenced master is what an edit replays from", result.isEmpty())
    }

    @Test
    fun anUnreferencedFileInsideTheGraceWindowIsKept() {
        // Written a minute ago and not indexed yet: this is an in-flight capture, not an orphan.
        val inFlight = candidate("IMG_2_b_1.jpg", lastModifiedMs = now - 60_000L)
        val result = orphansToDelete(
            files = listOf(inFlight),
            referencedIds = emptySet(),
            nowMs = now,
            graceMs = grace,
        )
        assertTrue("an in-flight capture must never be swept", result.isEmpty())
    }

    @Test
    fun anUnreferencedFilePastTheGraceWindowIsReturned() {
        val abandoned = candidate("IMG_3_c_1.jpg", lastModifiedMs = now - grace - 1L)
        val result = orphansToDelete(
            files = listOf(abandoned),
            referencedIds = emptySet(),
            nowMs = now,
            graceMs = grace,
        )
        assertEquals(listOf(abandoned), result)
    }

    @Test
    fun theGraceBoundaryIsStrictSoTheLastSafeInstantIsKept() {
        val exactlyAtCutoff = candidate("IMG_4_d_1.jpg", lastModifiedMs = now - grace)
        val oneMillisecondOlder = candidate("IMG_5_e_1.jpg", lastModifiedMs = now - grace - 1L)
        val result = orphansToDelete(
            files = listOf(exactlyAtCutoff, oneMillisecondOlder),
            referencedIds = emptySet(),
            nowMs = now,
            graceMs = grace,
        )
        assertEquals(listOf(oneMillisecondOlder), result)
    }

    @Test
    fun anEmptyDirectoryIsFine() {
        val result = orphansToDelete(
            files = emptyList(),
            referencedIds = setOf("whatever.jpg"),
            nowMs = now,
            graceMs = grace,
        )
        assertTrue(result.isEmpty())
    }

    @Test
    fun aFileWithANullTimestampIsKept() {
        // Null means the age could not be established. An unknown age is not evidence of
        // staleness, and deleting a photo costs the photo.
        val unknown = candidate("IMG_6_f_1.jpg", lastModifiedMs = null)
        val result = orphansToDelete(
            files = listOf(unknown),
            referencedIds = emptySet(),
            nowMs = now,
            graceMs = grace,
        )
        assertTrue("an unreadable timestamp must never delete a master", result.isEmpty())
    }

    @Test
    fun aZeroTimestampIsAlsoTreatedAsUnknownRatherThanAs1970() {
        val zeroed = candidate("IMG_7_g_1.jpg", lastModifiedMs = 0L)
        val result = orphansToDelete(
            files = listOf(zeroed),
            referencedIds = emptySet(),
            nowMs = now,
            graceMs = grace,
        )
        assertTrue(result.isEmpty())
    }

    @Test
    fun aTimestampInTheFutureIsKept() {
        // A clock that moved backwards, or a file copied from another device: it cannot be shown
        // to be old, so it is not old.
        val future = candidate("IMG_8_h_1.jpg", lastModifiedMs = now + 60_000L)
        val result = orphansToDelete(
            files = listOf(future),
            referencedIds = emptySet(),
            nowMs = now,
            graceMs = grace,
        )
        assertTrue(result.isEmpty())
    }

    @Test
    fun aNegativeGraceIsTreatedAsZeroRatherThanDeletingTheFuture() {
        val justWritten = candidate("IMG_9_i_1.jpg", lastModifiedMs = now - 1L)
        val result = orphansToDelete(
            files = listOf(justWritten),
            referencedIds = emptySet(),
            nowMs = now,
            graceMs = -grace,
        )
        assertEquals(listOf(justWritten), result)
    }

    @Test
    fun runningTheDecisionTwiceDeletesNothingTheSecondTime() {
        val files = listOf(
            candidate("IMG_10_j_1.jpg", lastModifiedMs = now - grace - 5L),
            candidate("IMG_11_k_1.jpg", lastModifiedMs = now - 1_000L),
            candidate("IMG_12_l_1.jpg", lastModifiedMs = now - grace - 9L, sizeBytes = 1L),
        )
        val first = orphansToDelete(files, emptySet(), now, grace)
        assertEquals(2, first.size)

        val survivors = files.filterNot { it in first }
        val second = orphansToDelete(survivors, emptySet(), now, grace)
        assertTrue("a second sweep must find nothing to delete", second.isEmpty())
    }

    // ---------------------------------------------------------------------------------------
    // The runner, over a real directory.
    // ---------------------------------------------------------------------------------------

    private fun store(): ShotStore {
        val root = folder.newFolder("app-files")
        return ShotStore(
            gateway = FileSystemGateway(),
            indexDir = File(root, "library").absolutePath,
            originalsDir = File(root, "originals").absolutePath,
            clock = { now },
        )
    }

    private fun writeMaster(store: ShotStore, name: String, ageMs: Long): File {
        val directory = File(store.originalsDir)
        directory.mkdirs()
        val file = File(directory, name)
        file.writeText("jpeg-bytes")
        file.setLastModified(now - ageMs)
        return file
    }

    @Test
    fun theSweepReclaimsTheOldMasterAndKeepsTheFreshOne() {
        val store = store()
        store.load()
        val old = writeMaster(store, "IMG_20_m_1.jpg", ageMs = grace + 60_000L)
        val fresh = writeMaster(store, "IMG_21_n_1.jpg", ageMs = 1_000L)

        val report = store.sweepOrphans(nowMs = now, graceMs = grace)

        assertTrue(report.ran)
        assertEquals(1, report.deleted)
        assertEquals("jpeg-bytes".length.toLong(), report.bytesReclaimed)
        assertFalse("the abandoned master must be gone", old.exists())
        assertTrue("the in-flight capture must survive", fresh.exists())
    }

    @Test
    fun theSweepIsIdempotent() {
        val store = store()
        store.load()
        writeMaster(store, "IMG_22_o_1.jpg", ageMs = grace + 60_000L)

        val first = store.sweepOrphans(nowMs = now, graceMs = grace)
        val second = store.sweepOrphans(nowMs = now, graceMs = grace)

        assertEquals(1, first.deleted)
        assertEquals("a second sweep must delete nothing", 0, second.deleted)
        assertEquals(0L, second.bytesReclaimed)
    }

    @Test
    fun theSweepLogsWhatItReclaimed() {
        val store = store()
        store.load()
        writeMaster(store, "IMG_23_p_1.jpg", ageMs = grace + 60_000L)
        val lines = ArrayList<String>()

        store.sweepOrphans(nowMs = now, graceMs = grace, log = { line -> lines.add(line) })

        assertEquals(1, lines.size)
        assertTrue(lines[0].contains("deleted=1"))
        assertTrue(lines[0].contains("bytesReclaimed="))
    }

    @Test
    fun aStoreThatNeverLoadedDoesNotSweep() {
        // No index means no reference set, so every master would look unreferenced.
        val store = store()
        val master = writeMaster(store, "IMG_24_q_1.jpg", ageMs = grace + 60_000L)

        val report = store.sweepOrphans(nowMs = now, graceMs = grace)

        assertFalse(report.ran)
        assertNotNull(report.skippedReason)
        assertEquals(0, report.deleted)
        assertTrue(master.exists())
    }

    @Test
    fun anUnreadableIndexBlocksTheSweepInsteadOfDeletingEverything() {
        val store = store()
        File(store.indexDir).mkdirs()
        File(store.indexPath).writeText("this is not the shot index")
        val master = writeMaster(store, "IMG_25_r_1.jpg", ageMs = grace + 60_000L)

        assertTrue(store.load() is ShotLoadResult.Corrupt)
        val report = store.sweepOrphans(nowMs = now, graceMs = grace)

        assertFalse("a corrupt index must never authorise a sweep", report.ran)
        assertEquals(0, report.deleted)
        assertTrue("the library must survive an unreadable index", master.exists())
    }

    // ---------------------------------------------------------------------------------------
    // FIX 3: eviction is recorded, so the sweep can reclaim what the cap dropped.
    // ---------------------------------------------------------------------------------------

    private fun row(index: Int, capturedAt: Long): ShotEntry = ShotEntry(
        id = "shot-$index",
        originalPath = "/data/user/0/app.sightline/files/originals/IMG_$index.jpg",
        capturedAt = capturedAt,
    )

    @Test
    fun aRowDroppedByTheCapIsRecordedSoItsFileCanBeReclaimed() {
        val full = ShotIndex.of((0 until ShotIndex.MAX_ENTRIES).map { row(it, it.toLong()) })
        assertEquals(ShotIndex.MAX_ENTRIES, full.size)
        assertFalse(full.hasEvictions)

        val grown = full.add(row(9999, 9_999L))

        assertEquals(ShotIndex.MAX_ENTRIES, grown.size)
        assertEquals("exactly one row fell out", 1, grown.evicted.size)
        assertEquals("the oldest row is the one dropped", "shot-0", grown.evicted[0].id)
        assertTrue("the newest shot is kept", grown.find("shot-9999") != null)
        assertEquals(
            "the dropped row's master is what the sweep has to reclaim",
            "IMG_0.jpg",
            File(grown.evicted[0].originalPath).name,
        )
    }

    @Test
    fun aDocumentThatArrivesOverTheCapRecordsWhatTheConstructorDropped() {
        val oversized = (0..ShotIndex.MAX_ENTRIES).map { row(it, it.toLong()) }
        val index = ShotIndex.of(oversized)

        assertEquals(ShotIndex.MAX_ENTRIES, index.size)
        assertEquals(1, index.evicted.size)
        assertNull(index.find("shot-0"))
    }

    @Test
    fun clearingTheEvictionRecordLeavesTheRowsAlone() {
        val full = ShotIndex.of((0 until ShotIndex.MAX_ENTRIES).map { row(it, it.toLong()) })
        val grown = full.add(row(9999, 9_999L))

        val cleared = grown.clearedEvictions()

        assertFalse(cleared.hasEvictions)
        assertEquals(grown.size, cleared.size)
        assertEquals("reclaiming must not drop any live row", grown.entries, cleared.entries)
    }

    @Test
    fun aRowDroppedByTheCapIsDeletedFromDiskWithItsPayload() {
        val root = folder.newFolder("eviction")
        val originals = File(root, "originals")
        originals.mkdirs()
        val store = ShotStore(
            gateway = FileSystemGateway(),
            indexDir = File(root, "library").absolutePath,
            originalsDir = originals.absolutePath,
            clock = { now },
        )
        store.load()

        for (index in 0 until ShotIndex.MAX_ENTRIES) {
            val file = File(originals, "IMG_$index.jpg")
            file.writeText("jpeg")
            store.addShot(
                ShotEntry(
                    id = "shot-$index",
                    originalPath = file.absolutePath,
                    capturedAt = index.toLong(),
                )
            )
        }
        val oldestMaster = File(originals, "IMG_0.jpg")
        assertTrue(oldestMaster.exists())

        store.addShot(
            ShotEntry(
                id = "shot-overflow",
                originalPath = File(originals, "IMG_overflow.jpg").absolutePath,
                capturedAt = 9_999L,
            )
        )

        assertFalse("an evicted row's master must be deleted, not orphaned", oldestMaster.exists())
        assertNull(store.index().find("shot-0"))
        assertNotNull(store.index().find("shot-overflow"))
        assertFalse(store.index().hasEvictions)
    }
}
