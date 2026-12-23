package app.sightline.feature_library

import app.sightline.library.FileGateway
import app.sightline.library.ShotEntry
import app.sightline.library.ShotStore
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The screen's behaviour against a real [ShotStore] over an in-memory file system.
 *
 * This is the part of the library screen that can actually lose a photograph: a delete that removes
 * the row but not the master, a delete that reports success and removed nothing, a read that turns a
 * corrupt index into an empty grid. `ShotStore` is a plain-JVM class by design, so all three can be
 * executed here with no device, no Android SDK and no real disk - the gateway below is the only
 * stand-in, and it fails on demand.
 */
class LibraryModelTest {

    private val indexDir = "/data/app/files/index"
    private val originalsDir = "/data/app/files/originals"

    /**
     * A [FileGateway] over a map of path to text, with two failure switches.
     *
     * The switch that matters is [failRename]: `ShotStore` commits an index by renaming a temporary
     * over the live file, so a gateway that refuses the rename is exactly the "the store could not
     * write" case a delete has to survive.
     */
    private class MemoryGateway : FileGateway {

        val files = LinkedHashMap<String, String>()
        var failRename = false
        var failWrites = false

        override fun read(path: String): String? = files[path]

        override fun write(path: String, text: String) {
            if (failWrites) throw IOException("no space left on device")
            files[path] = text
        }

        override fun delete(path: String): Boolean = files.remove(path) != null

        override fun list(dir: String): List<String> {
            val prefix = dir.trimEnd('/') + "/"
            return files.keys
                .filter { path -> path.startsWith(prefix) && !path.removePrefix(prefix).contains('/') }
                .map { path -> path.removePrefix(prefix) }
        }

        override fun rename(from: String, to: String): Boolean {
            if (failRename) return false
            val text = files.remove(from) ?: return false
            files[to] = text
            return true
        }
    }

    private fun modelOver(gateway: MemoryGateway): Pair<LibraryModel, ShotStore> {
        val store = ShotStore(gateway, indexDir = indexDir, originalsDir = originalsDir)
        return LibraryModel(store) to store
    }

    private fun entry(id: String, capturedAt: Long): ShotEntry = ShotEntry(
        id = id,
        originalPath = "$originalsDir/$id.jpg",
        thumbnailPath = "$originalsDir/thumbs/$id.jpg",
        capturedAt = capturedAt,
        width = 3024,
        height = 4032,
    )

    /** Adds a shot to the store and puts its two files on the fake disk. */
    private fun seed(gateway: MemoryGateway, store: ShotStore, id: String, capturedAt: Long) {
        gateway.files["$originalsDir/$id.jpg"] = "master-$id"
        gateway.files["$originalsDir/thumbs/$id.jpg"] = "thumb-$id"
        // The store must be loaded before it can be written; the screen does this by reading.
        store.load()
        store.addShot(entry(id, capturedAt))
    }

    // ---- reading -------------------------------------------------------------------------------

    @Test
    fun aFirstRunReadsAsEmptyNotAsLoading() {
        val gateway = MemoryGateway()
        val (model, _) = modelOver(gateway)

        // Before the read the model has no answer, which is Loading and not Empty.
        assertEquals(LibraryState.Loading, model.state)

        val state = model.read()

        assertEquals(LibraryState.Empty, state)
        assertNotEquals(LibraryState.Loading, state)
    }

    @Test
    fun aStoreWithShotsReadsAsReadyNewestFirst() {
        val gateway = MemoryGateway()
        val (model, store) = modelOver(gateway)
        seed(gateway, store, "older", 1_000L)
        seed(gateway, store, "newest", 3_000L)
        seed(gateway, store, "middle", 2_000L)

        val state = model.read()

        assertTrue(state is LibraryState.Ready)
        assertEquals(
            listOf("newest", "middle", "older"),
            (state as LibraryState.Ready).shots.map { shot -> shot.id },
        )
    }

    @Test
    fun anUnreadableIndexReadsAsCorruptWithItsReasonAndNotAsEmpty() {
        val gateway = MemoryGateway()
        val (model, store) = modelOver(gateway)
        gateway.files[store.indexPath] = "{\"entries\": [ this is not json"

        val state = model.read()

        assertTrue(state is LibraryState.Corrupt)
        val reason = (state as LibraryState.Corrupt).reason
        assertTrue(reason.isNotBlank())
        assertNotEquals(LibraryState.Empty, state)
        // The store is now blocked, and the screen's state says so.
        assertTrue(store.isBlocked())
    }

    // ---- deleting ------------------------------------------------------------------------------

    @Test
    fun aDeleteRemovesTheRowAndReclaimsTheMasterAndTheThumbnail() {
        val gateway = MemoryGateway()
        val (model, store) = modelOver(gateway)
        seed(gateway, store, "keep", 1_000L)
        seed(gateway, store, "doomed", 2_000L)
        assertTrue(model.read() is LibraryState.Ready)

        val applied = model.delete("doomed")

        assertNull(applied.notice)
        assertEquals(
            listOf("keep"),
            (applied.state as LibraryState.Ready).shots.map { shot -> shot.id },
        )
        // The master and the thumbnail are gone from the disk, not just from the grid.
        assertFalse(gateway.files.containsKey("$originalsDir/doomed.jpg"))
        assertFalse(gateway.files.containsKey("$originalsDir/thumbs/doomed.jpg"))
        // The row is gone from the persisted index too.
        assertFalse(gateway.files.getValue(store.indexPath).contains("doomed"))
        // And the other shot is untouched.
        assertTrue(gateway.files.containsKey("$originalsDir/keep.jpg"))
        assertEquals(applied.state, model.state)
    }

    @Test
    fun aFailedDeleteKeepsTheRowAndCarriesTheReason() {
        val gateway = MemoryGateway()
        val (model, store) = modelOver(gateway)
        seed(gateway, store, "doomed", 2_000L)
        model.read()

        // The index can no longer be committed: the rename the store needs fails.
        gateway.failRename = true

        val applied = model.delete("doomed")

        val notice = applied.notice
        assertTrue(notice != null && notice.contains("could not replace the shot index"))
        // The row is still on screen...
        assertEquals(
            listOf("doomed"),
            (applied.state as LibraryState.Ready).shots.map { shot -> shot.id },
        )
        // ...and the photograph is still on disk, so the next read shows it again rather than
        // losing it silently.
        assertTrue(gateway.files.containsKey("$originalsDir/doomed.jpg"))
        assertEquals(applied.state, model.state)
    }

    @Test
    fun aDeleteOnACorruptLibraryWritesNothing() {
        val gateway = MemoryGateway()
        val (model, store) = modelOver(gateway)
        gateway.files[store.indexPath] = "{ this is not json"
        val unreadable = gateway.files.getValue(store.indexPath)
        model.read()

        val applied = model.delete("anything")

        assertTrue(applied.state is LibraryState.Corrupt)
        val notice = applied.notice
        assertTrue(notice != null && notice.isNotBlank())
        // The one file the store could not read is byte-for-byte unchanged: no write, no save, no
        // fresh empty index over the user's history.
        assertEquals(unreadable, gateway.files[store.indexPath])
    }

    @Test
    fun aDeleteOfAnIdThatIsNotThereReportsWhyAndChangesNothing() {
        val gateway = MemoryGateway()
        val (model, store) = modelOver(gateway)
        seed(gateway, store, "real", 1_000L)
        model.read()

        val applied = model.delete("ghost")

        val notice = applied.notice
        assertTrue(notice != null && notice.contains("no longer in the library"))
        assertEquals(
            listOf("real"),
            (applied.state as LibraryState.Ready).shots.map { shot -> shot.id },
        )
    }

    @Test
    fun deletingTheOnlyShotLeavesTheEmptyState() {
        val gateway = MemoryGateway()
        val (model, store) = modelOver(gateway)
        seed(gateway, store, "only", 1_000L)
        model.read()

        val applied = model.delete("only")

        assertEquals(LibraryState.Empty, applied.state)
    }
}
