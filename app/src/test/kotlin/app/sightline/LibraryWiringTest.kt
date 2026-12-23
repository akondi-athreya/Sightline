package app.sightline

import android.net.Uri
import app.sightline.camera.session.CaptureResult
import app.sightline.feature_develop.LoadStrategy
import app.sightline.feature_develop.loadStrategyFor
import app.sightline.feature_library.LibraryShot
import app.sightline.feature_library.openPathOf
import app.sightline.library.FileGateway
import app.sightline.library.FileStat
import app.sightline.library.ShotStore
import java.io.File
import java.nio.file.Files
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The library wiring, proved on a plain JVM.
 *
 * ## The gap these tests cover
 *
 * `:feature-library` had a complete screen and 44 tests and nothing in `:app` constructed a
 * [ShotStore], passed one to it, recorded a capture in it, or opened it. Every test in this file
 * pins one of the four links that were missing: the paths the store is built over, the row a
 * capture produces, the sweep that runs at startup, and the address a grid cell hands the editor.
 *
 * ## Why the store and the wiring are executed rather than mocked
 *
 * [ShotStore] is a plain-JVM class over a [FileGateway], so the wiring is exercised against a real
 * store over an in-memory file system: the row a capture produces really is written, really is
 * read back, and really is deleted with its thumbnail. A mocked store would prove that a function
 * was called, not that the library has content.
 *
 * ## What this test does not cover
 *
 * The Compose call site in `SightlineApp` - the destination, the route, the thumb's tap - cannot
 * be compiled or run without the Android and Compose toolchains. Everything that decision depends
 * on is here, but a shell that wired the same functions up to the wrong button would still pass.
 * `CaptureFlowTest` on a device is the other half of that guard.
 */
// Robolectric, because the wiring touches Uri and Bitmap: a plain JVM test gets Android's
// stub jar, whose methods throw "not mocked" instead of running.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LibraryWiringTest {

    /**
     * The sweep runs once at startup, and it does not run on the thread that started it.
     *
     * WHY THE SCHEDULER IS MODELLED AND NOT REAL: the property under test is not "a coroutine
     * exists", it is "the sweep was handed to somebody else and has not run yet when `startOnce`
     * returns". A queue stands in for the worker: while the work is queued, nothing has touched the
     * disk, which is exactly what a main-thread sweep would violate. The app's own implementation
     * is a single-threaded executor (see `SightlineApp`), so the model is faithful.
     */
    @Test
    fun theOrphanSweepIsQueuedOnceAtStartupAndNeverRunsOnTheCallersThread() {
        val harness = Harness()

        harness.wiring.startOnce()

        assertEquals(
            "startup must hand exactly one pass to the worker",
            1,
            harness.scheduler.queued.size,
        )
        assertEquals(
            "the sweep ran on the thread that called startOnce, which on a device is the main " +
                "thread: the masters directory is scanned and files are deleted there",
            0,
            harness.sweepsStarted(),
        )

        // Run what was queued, the way the worker eventually would.
        harness.scheduler.queued.single().invoke()

        assertEquals(
            "the queued pass did not sweep the masters directory",
            1,
            harness.sweepsStarted(),
        )

        // A second call - a configuration change re-running the LaunchedEffect - must not sweep
        // again. A directory scan per rotation is a cost with no benefit.
        harness.wiring.startOnce()
        assertEquals("startOnce is not idempotent", 1, harness.scheduler.queued.size)
        assertEquals(1, harness.sweepsStarted())
    }

    /**
     * A thumbnail is written inside the masters directory, which is what makes it reclaimable.
     *
     * WHY THIS IS THE ASSERTION AND NOT A COMMENT: `ShotStore.deleteShot` refuses to delete any
     * path outside `originalsDir`, and `sweepOrphans` lists only that directory. A thumbnail
     * anywhere else - a cache dir, an app-wide `thumbs/` beside the index - is a file that nothing
     * in the app can ever remove. The second half of this test proves the consequence by deleting
     * the shot through the real store and watching both files go.
     */
    @Test
    fun aThumbnailLivesInsideTheMastersDirectorySoDeleteShotReclaimsIt() {
        val harness = Harness()
        val masterPath = harness.masterPath("IMG_20261223_101500.jpg")

        val entry = requireNotNull(harness.wiring.recordNow(successAt(masterPath)))
        val thumbnailPath = requireNotNull(entry.thumbnailPath)

        assertTrue(
            "the thumbnail is outside the masters directory, so deleteShot and the sweep will " +
                "both refuse to remove it: $thumbnailPath",
            thumbnailPath.startsWith(harness.paths.originalsDir + File.separator),
        )
        assertNotEquals("the thumbnail is the master", masterPath, thumbnailPath)

        // The capture path writes the master and the thumbnail writer writes the thumbnail; here
        // both are placed by hand because this test is about the paths, not the encoder.
        harness.gateway.write(masterPath, "master bytes")
        harness.gateway.write(thumbnailPath, "thumb bytes")

        assertTrue("the store did not delete the shot", harness.store.deleteShot(entry.id))

        assertFalse(
            "the thumbnail survived deleteShot, so it is a leak: $thumbnailPath",
            harness.gateway.files.containsKey(thumbnailPath),
        )
        assertFalse(
            "the master survived deleteShot",
            harness.gateway.files.containsKey(masterPath),
        )
    }

    /** A successful capture becomes a row: a non-blank id, the master path, the thumbnail path. */
    @Test
    fun aSuccessfulCaptureIsRecordedWithAnIdAMasterAndAThumbnail() {
        val harness = Harness()
        val masterPath = harness.masterPath("IMG_20261223_101501.jpg")

        val entry = requireNotNull(harness.wiring.recordNow(successAt(masterPath)))

        assertTrue("the row has no id, so it cannot be deleted or reopened", entry.id.isNotBlank())
        assertEquals(masterPath, entry.originalPath)
        assertTrue(
            "the row names no thumbnail, so every cell in the grid draws a placeholder",
            !entry.thumbnailPath.isNullOrBlank(),
        )
        assertEquals(
            "the gallery address was not recorded, so the shot cannot be shared or re-saved",
            "content://media/external_primary/images/media/41",
            entry.galleryUri,
        )
        assertEquals(1_797_835_512_000L, entry.capturedAt)
        assertEquals(3024, entry.width)
        assertEquals(4032, entry.height)

        // And it is really in the index the grid will read, not just a value returned.
        val stored = harness.store.index().find(entry.id)
        assertEquals(entry, stored)
    }

    /**
     * A failed capture writes nothing at all.
     *
     * WHY IT MATTERS: a row for a shot that does not exist is a cell that opens nothing, and the
     * master it names can never be deleted, because the sweep treats a referenced name as live.
     */
    @Test
    fun aFailedCaptureProducesNoEntryAndWritesNoRow() {
        val harness = Harness()
        val failure = CaptureResult.Failure(reason = "the sensor was disconnected mid-exposure")

        val entry = harness.wiring.recordNow(failure)

        assertNull("a failed capture produced an index row", entry)
        assertTrue("a failed capture wrote a thumbnail", harness.thumbnails.isEmpty())
        assertEquals("a failed capture reached the index", 0, harness.store.index().entries.size)
        assertNull(shotEntryFor(failure, harness.paths, id = "shot-failure"))
    }

    /**
     * The row is recorded through the scheduler, so the shutter never waits for the disk.
     *
     * WHY: `record` runs inside the capture lambda that `ViewfinderScreen` keeps the shutter
     * disabled for. A JPEG decode, a thumbnail encode and an index write on that thread are a
     * visible stutter between two shots.
     */
    @Test
    fun aCaptureIsRecordedThroughTheSchedulerAndNotOnTheShutterThread() {
        val harness = Harness()
        val masterPath = harness.masterPath("IMG_20261223_101502.jpg")

        harness.wiring.record(successAt(masterPath))

        assertEquals("the record did not go through the worker", 1, harness.scheduler.queued.size)
        assertNull(
            "the record wrote the index on the caller's thread",
            harness.gateway.files[harness.paths.indexDir + File.separator + ShotStore.INDEX_FILE_NAME],
        )

        harness.scheduler.queued.single().invoke()

        assertEquals(1, harness.store.index().entries.size)
    }

    /**
     * Opening a cell hands the editor a `file://` address, and the editor opens it as a file.
     *
     * The address is built the way the grid builds it - `openPathOf` then `Uri.fromFile` - and then
     * run through the editor's own `loadStrategyFor`, so this pins the contract between the two
     * modules rather than a copy of it: a master opened as `content://` would go to the
     * `ContentResolver` and fail, and a bare path would be `UNSUPPORTED` and refuse to open at all.
     */
    @Test
    fun openingAShotFromTheGridYieldsAFileUriTheEditorOpensAsAFile() {
        val harness = Harness()
        val masterPath = harness.masterPath("IMG_20261223_101503.jpg")
        val entry = requireNotNull(shotEntryFor(successAt(masterPath), harness.paths, id = "shot-9"))

        val opened = Uri.fromFile(File(openPathOf(LibraryShot.of(entry))))

        assertEquals("file://" + masterPath, opened.toString())
        assertEquals(
            "the editor would not open the library's own master: " + opened,
            LoadStrategy.FILE,
            loadStrategyFor(opened.toString()),
        )
    }

    /**
     * The index and the masters sit under the one `filesDir` the app is given, in fixed directories.
     *
     * Fixed because both are on-disk contracts: the capture path already writes masters into
     * `originals/`, and a store pointed anywhere else would index nothing and sweep nothing.
     */
    @Test
    fun theStoreIsBuiltOverTheLibraryAndOriginalsDirectoriesUnderFilesDir() {
        val harness = Harness()
        val filesDir = harness.root.toString()

        assertEquals(filesDir + File.separator + "library", harness.paths.indexDir)
        assertEquals(filesDir + File.separator + "originals", harness.paths.originalsDir)
        assertEquals(
            harness.paths.indexDir + File.separator + ShotStore.INDEX_FILE_NAME,
            harness.store.indexPath,
        )
    }

    // region fixtures

    /** One wiring over a real store on an in-memory file system, with the worker replaced. */
    private class Harness {

        /** A real directory, because the store canonicalises paths before it deletes anything. */
        val root = Files.createTempDirectory("sightline-library-test")

        val paths: LibraryPaths = libraryPathsIn(root.toFile())

        val gateway = MemoryGateway()

        val scheduler = QueueingScheduler()

        /** Thumbnail writes the wiring asked for, as (master, thumbnail) pairs. */
        val thumbnails = mutableListOf<Pair<String, String>>()

        /** Every line the wiring logged. */
        val logged = mutableListOf<String>()

        val store = ShotStore(
            gateway = gateway,
            indexDir = paths.indexDir,
            originalsDir = paths.originalsDir,
        )

        val wiring = LibraryWiring(
            store = store,
            paths = paths,
            scheduler = scheduler,
            log = { line -> logged += line },
            deviceModel = "test-device",
            newId = { "shot-1" },
            thumbnailWriter = { master, thumbnail -> thumbnails += master to thumbnail },
        )

        /** A master path in the app's own originals directory. */
        fun masterPath(name: String): String = File(paths.originalsDir, name).path

        /** How many times the masters directory was listed, i.e. how many sweeps started. */
        fun sweepsStarted(): Int = gateway.listCalls.count { dir -> dir == paths.originalsDir }
    }

    /** A successful capture whose private master is at [masterPath]. */
    private fun successAt(masterPath: String): CaptureResult.Success = CaptureResult.Success(
        uri = Uri.fromFile(File(masterPath)),
        width = 3024,
        height = 4032,
        capturedAt = 1_797_835_512_000L,
        galleryUri = Uri.parse("content://media/external_primary/images/media/41"),
    )

    /** Records what was handed to the worker instead of running it, so "not yet" is assertable. */
    private class QueueingScheduler : LibraryWorkScheduler {

        val queued = mutableListOf<() -> Unit>()

        override fun schedule(work: () -> Unit) {
            queued += work
        }
    }

    /**
     * An in-memory file system with the four things these tests need to observe: the bytes written,
     * the paths deleted, the directories listed and the metadata the sweep reads.
     */
    private class MemoryGateway : FileGateway {

        val files = LinkedHashMap<String, String>()

        val deleted = mutableListOf<String>()

        val listCalls = mutableListOf<String>()

        override fun read(path: String): String? = files[path]

        override fun write(path: String, text: String) {
            files[path] = text
        }

        override fun delete(path: String): Boolean {
            deleted += path
            return files.remove(path) != null
        }

        override fun list(dir: String): List<String> {
            listCalls += dir
            val prefix = dir.trimEnd('/') + "/"
            return files.keys
                .filter { path -> path.startsWith(prefix) }
                .map { path -> path.removePrefix(prefix) }
                .filter { name -> !name.contains('/') }
        }

        override fun rename(from: String, to: String): Boolean {
            val text = files.remove(from) ?: return false
            files[to] = text
            return true
        }

        override fun stat(path: String): FileStat? {
            val text = files[path] ?: return null
            // A fixed, very old timestamp: the sweep's grace period is measured from it, and these
            // tests are about whether the sweep runs, not about which files it decides to keep.
            return FileStat(
                isDirectory = false,
                sizeBytes = text.length.toLong(),
                lastModifiedMs = 1_000L,
            )
        }
    }

    // endregion
}