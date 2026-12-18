package app.sightline.library

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.nio.file.Paths

/**
 * Tests for [ShotStore]'s two data-loss guards and its path-escape guard.
 *
 * ## Why the fake gateway normalises paths
 *
 * [FakeGateway] resolves `.` and `..` the way a real file system does
 * (`Paths.get(path).normalize()`). That is the whole point of the L-1 tests: the shipped
 * `isInside` was a string prefix test, so a row holding
 * `<originalsDir>/../index/other.jpg` passed it, and the gateway - like `File.delete()` -
 * then resolved the `..` and deleted a file outside the library. A fake that compared raw
 * strings would have hidden the bug exactly as the shipped test suite did.
 *
 * ## The corrupt-index tests
 *
 * [aTwoHundredThousandDeepDocumentBlocksTheStoreAndLeavesTheFileUntouched] is the L-3
 * reproduction. The JSON parser is recursive, so the document raises `StackOverflowError`,
 * which is an `Error` and not an `Exception`. It must leave the store blocked with the file
 * byte-identical; the shipped code let it escape `load()` with the store still writable.
 */
class ShotStoreTest {

    private val indexDir = "/data/lib/index"
    private val originalsDir = "/data/lib/originals"

    // ---------------------------------------------------------------------------------------
    // L-1 / L-2: deleteShot must not escape originalsDir
    // ---------------------------------------------------------------------------------------

    /**
     * The QA report's exact reproduction. The row points at a file one level above the
     * library's originals directory. Nothing outside [originalsDir] may be deleted, whatever
     * the row says.
     */
    @Test
    fun deleteShotRefusesAParentTraversalInTheOriginalPath() {
        val gateway = FakeGateway()
        val outside = "/data/lib/index/other.jpg"
        gateway.put(outside, "not the library's file")
        val store = loadedStore(gateway)
        store.addShot(
            ShotEntry(id = "e1", originalPath = "$originalsDir/../index/other.jpg")
        )

        assertTrue("the row is removed from the index", store.deleteShot("e1"))

        assertEquals(
            "a file outside originalsDir must never be deleted",
            "not the library's file",
            gateway.read(outside),
        )
        assertTrue("nothing outside the library was deleted", gateway.deleted.isEmpty())
    }

    /** The same escape, spelled with an encoded slash. */
    @Test
    fun deleteShotRefusesAnEncodedTraversal() {
        val gateway = FakeGateway()
        val outside = "/data/lib/index/other.jpg"
        gateway.put(outside, "not the library's file")
        val store = loadedStore(gateway)
        store.addShot(
            ShotEntry(id = "e1", originalPath = "$originalsDir/..%2Findex/other.jpg")
        )

        store.deleteShot("e1")

        assertEquals("encoded traversal must not reach outside", "not the library's file", gateway.read(outside))
        assertTrue("no file was deleted at all", gateway.deleted.isEmpty())
    }

    /**
     * A sibling directory whose name starts with the same characters. The shipped prefix test
     * accepted `/data/lib/originals2/x.jpg` for `/data/lib/originals` only because the
     * character after the prefix happened to be checked - but the same test also accepted a
     * path that resolves through `..` into such a sibling, so the canonical comparison is what
     * has to hold.
     */
    @Test
    fun deleteShotRefusesASiblingDirectoryWithASharedPrefix() {
        val gateway = FakeGateway()
        val sibling = "/data/lib/originals2/photo.jpg"
        gateway.put(sibling, "sibling library")
        val store = loadedStore(gateway)
        store.addShot(ShotEntry(id = "e1", originalPath = sibling))

        store.deleteShot("e1")

        assertEquals("a shared name prefix is not containment", "sibling library", gateway.read(sibling))
        assertTrue(gateway.deleted.isEmpty())

        // ...and the traversal spelling of the same target.
        val viaTraversal = "$originalsDir/../originals2/photo.jpg"
        store.addShot(ShotEntry(id = "e2", originalPath = viaTraversal))
        store.deleteShot("e2")
        assertEquals("nor is it reachable through ..", "sibling library", gateway.read(sibling))
        assertTrue(gateway.deleted.isEmpty())
    }

    /**
     * L-2: `originalsDir + "/"` is the directory itself. The shipped guard returned true for
     * it, and `File.delete()` on an empty directory succeeds - so a corrupt row could have
     * removed the library's own directory.
     */
    @Test
    fun deleteShotRefusesTheDirectoryItself() {
        val gateway = FakeGateway()
        val store = loadedStore(gateway)
        store.addShot(ShotEntry(id = "e1", originalPath = originalsDir))
        store.addShot(ShotEntry(id = "e2", originalPath = "$originalsDir/"))

        store.deleteShot("e1")
        store.deleteShot("e2")

        assertTrue("the directory must never be handed to delete", gateway.deleted.isEmpty())
    }

    /** A gallery URI is the user's own file; it must never reach `delete`. */
    @Test
    fun deleteShotNeverTouchesAContentUri() {
        val gateway = FakeGateway()
        val store = loadedStore(gateway)
        store.addShot(
            ShotEntry(
                id = "e1",
                originalPath = "content://media/external/images/media/42",
                galleryUri = "content://media/external/images/media/42",
            )
        )

        store.deleteShot("e1")

        assertTrue("no delete at all", gateway.deleted.isEmpty())
    }

    /** A relative path resolves against the process working directory; it is not ours. */
    @Test
    fun deleteShotRefusesRelativePaths() {
        val gateway = FakeGateway()
        val store = loadedStore(gateway)
        store.addShot(ShotEntry(id = "e1", originalPath = "originals/photo.jpg"))
        store.addShot(ShotEntry(id = "e2", originalPath = "../originals/photo.jpg"))

        store.deleteShot("e1")
        store.deleteShot("e2")

        assertTrue("relative paths are refused", gateway.deleted.isEmpty())
    }

    /** An absolute path somewhere else entirely. */
    @Test
    fun deleteShotRefusesAnAbsolutePathOutsideTheLibrary() {
        val gateway = FakeGateway()
        val elsewhere = "/sdcard/DCIM/Camera/IMG_0001.jpg"
        gateway.put(elsewhere, "the user's own photo")
        val store = loadedStore(gateway)
        store.addShot(ShotEntry(id = "e1", originalPath = elsewhere))

        store.deleteShot("e1")

        assertEquals("untouched", "the user's own photo", gateway.read(elsewhere))
        assertTrue(gateway.deleted.isEmpty())
    }

    /**
     * The positive control: a file that really is inside the tree - including a thumbnail in
     * a subdirectory, which the KDoc explicitly allows - is still deleted. A guard that
     * refused everything would pass every test above and break the product.
     */
    @Test
    fun deleteShotDeletesFilesStrictlyInsideTheOriginalsTree() {
        val gateway = FakeGateway()
        val original = "$originalsDir/2026/photo.jpg"
        val thumbnail = "$originalsDir/thumbs/photo.jpg"
        gateway.put(original, "master")
        gateway.put(thumbnail, "thumb")
        val store = loadedStore(gateway)
        store.addShot(ShotEntry(id = "e1", originalPath = original, thumbnailPath = thumbnail))

        assertTrue(store.deleteShot("e1"))

        assertNull("the master is deleted", gateway.read(original))
        assertNull("the thumbnail is deleted", gateway.read(thumbnail))
        assertEquals(setOf(original, thumbnail), gateway.deleted.toSet())
    }

    /** The same, for a directory name that itself ends with a separator. */
    @Test
    fun deleteShotWorksWhenOriginalsDirHasATrailingSeparator() {
        val gateway = FakeGateway()
        val original = "$originalsDir/photo.jpg"
        gateway.put(original, "master")
        val store = ShotStore(gateway, indexDir, "$originalsDir/")
        store.load()
        store.addShot(ShotEntry(id = "e1", originalPath = original))

        assertTrue(store.deleteShot("e1"))
        assertNull(gateway.read(original))
    }

    // ---------------------------------------------------------------------------------------
    // L-3: an Error from the parser must block the store, not escape it
    // ---------------------------------------------------------------------------------------

    /**
     * 200,000 nested arrays. `JsonText`'s parser is recursive, so this raises
     * `StackOverflowError` - an `Error`, which the shipped `catch (e: ShotFormatException)`
     * could not see. It escaped `load()`, left the store writable with the previous index in
     * memory, and the next `addShot` wrote that stale snapshot over the user's file.
     */
    @Test
    fun aTwoHundredThousandDeepDocumentBlocksTheStoreAndLeavesTheFileUntouched() {
        val gateway = FakeGateway()
        val store = loadedStore(gateway)
        store.addShot(ShotEntry(id = "d1", originalPath = "$originalsDir/d1.jpg"))
        store.addShot(ShotEntry(id = "d2", originalPath = "$originalsDir/d2.jpg"))
        assertEquals(2, store.index().size)

        val corrupt = "{\"version\":1,\"entries\":" + "[".repeat(200_000)
        gateway.put(store.indexPath, corrupt)

        // No exception escapes: whatever the parser raises is handled at the boundary.
        val result = store.load()

        val corruptResult = result as? ShotLoadResult.Corrupt
        assertNotNull("a deep document is corruption, not a crash: $result", corruptResult)
        assertTrue("the store must block", store.isBlocked())
        assertNotNull("the bytes are preserved in a quarantine copy", corruptResult!!.quarantinePath)
        assertEquals(
            "the quarantined copy is the user's bytes",
            corrupt,
            gateway.read(corruptResult.quarantinePath!!),
        )
        assertEquals(
            "the live index must be byte-identical",
            corrupt,
            gateway.read(store.indexPath),
        )

        // And the store must refuse to write over it.
        assertThrows(CorruptIndexException::class.java) {
            store.addShot(ShotEntry(id = "d3", originalPath = "$originalsDir/d3.jpg"))
        }
        assertEquals(
            "still byte-identical after a refused write",
            corrupt,
            gateway.read(store.indexPath),
        )
        assertThrows(CorruptIndexException::class.java) { store.save() }
        assertThrows(CorruptIndexException::class.java) { store.deleteShot("d1") }
        assertThrows(CorruptIndexException::class.java) { store.index() }
    }

    /** The quarantine copy keeps the whole document, not a truncated prefix of it. */
    @Test
    fun theQuarantinedCopyHoldsEveryByteOfTheCorruptIndex() {
        val gateway = FakeGateway()
        val store = loadedStore(gateway)
        val corrupt = "{\"version\":1,\"entries\":" + "[".repeat(50_000)
        gateway.put(store.indexPath, corrupt)

        val result = store.load() as ShotLoadResult.Corrupt
        val copy = gateway.read(result.quarantinePath!!)
        assertEquals(corrupt.length, copy!!.length)
        assertEquals(corrupt, copy)
    }

    // ---------------------------------------------------------------------------------------
    // L-4: an I/O error on the read must block the store too
    // ---------------------------------------------------------------------------------------

    /**
     * "The index exists but I could not read it" is corruption, not absence. The shipped code
     * had `gateway.read(indexPath)` outside any `try`, so an `IOException` escaped `load()`,
     * `blockedReason` stayed null, and the next `addShot` rewrote the file from the stale
     * in-memory index - discarding everything the file held that memory did not.
     */
    @Test
    fun anIoErrorOnTheInitialReadBlocksTheStore() {
        val gateway = FakeGateway()
        val store = loadedStore(gateway)
        store.addShot(ShotEntry(id = "d1", originalPath = "$originalsDir/d1.jpg"))
        store.addShot(ShotEntry(id = "d2", originalPath = "$originalsDir/d2.jpg"))
        val onDisk = gateway.read(store.indexPath)!!

        gateway.failReadsOf = store.indexPath

        val result = store.load()

        assertTrue("load must report corruption, not throw: $result", result is ShotLoadResult.Corrupt)
        assertTrue("the store must block", store.isBlocked())
        assertNotNull("the reason names the failure", store.blockedReason())
        assertTrue(
            "the reason mentions the I/O failure: ${store.blockedReason()}",
            store.blockedReason()!!.contains("could not be read"),
        )

        gateway.failReadsOf = null
        assertThrows(CorruptIndexException::class.java) {
            store.addShot(ShotEntry(id = "d3", originalPath = "$originalsDir/d3.jpg"))
        }
        assertEquals(
            "the on-disk index is untouched",
            onDisk,
            gateway.read(store.indexPath),
        )
    }

    /** A read that fails on a first run also blocks: the store cannot know the library is empty. */
    @Test
    fun aReadFailureOnFirstRunBlocksRatherThanLoadingAnEmptyLibrary() {
        val gateway = FakeGateway()
        gateway.failReadsOf = "$indexDir/${ShotStore.INDEX_FILE_NAME}"
        val store = ShotStore(gateway, indexDir, originalsDir)

        val result = store.load()

        assertTrue(result is ShotLoadResult.Corrupt)
        assertTrue(store.isBlocked())
    }

    // ---------------------------------------------------------------------------------------
    // L-5: quarantine copies must not overwrite each other
    // ---------------------------------------------------------------------------------------

    /**
     * Two distinct corruptions within the same millisecond. The shipped name was
     * `<index>.corrupt-<clock>`, so the second copy landed on the first and destroyed the only
     * record of the earlier edits.
     */
    @Test
    fun twoCorruptionsInTheSameMillisecondKeepTwoQuarantineCopies() {
        val gateway = FakeGateway()
        val store = ShotStore(gateway, indexDir, originalsDir, clock = { 1_700_000_000_000L })
        store.load()

        val first = "{\"version\":1,\"entries\":[[[["
        gateway.put(store.indexPath, first)
        val firstResult = store.load() as ShotLoadResult.Corrupt

        val second = "{\"version\":1,\"entries\":[{\"id\":42}]}"
        gateway.put(store.indexPath, second)
        val secondResult = store.load() as ShotLoadResult.Corrupt

        assertNotNull(firstResult.quarantinePath)
        assertNotNull(secondResult.quarantinePath)
        assertTrue(
            "two corruptions must produce two distinct copies",
            firstResult.quarantinePath != secondResult.quarantinePath,
        )
        assertEquals(
            "the first copy survives",
            first,
            gateway.read(firstResult.quarantinePath!!),
        )
        assertEquals(
            "the second copy is its own file",
            second,
            gateway.read(secondResult.quarantinePath!!),
        )
    }

    /** The counter must also survive a restart that reuses the same clock value. */
    @Test
    fun aQuarantineCopyNeverOverwritesAnExistingFile() {
        val gateway = FakeGateway()
        val store = ShotStore(gateway, indexDir, originalsDir, clock = { 42L })
        store.load()

        // A copy left behind by a previous process, at the name this clock would produce first.
        val occupied = store.indexPath + ShotStore.CORRUPT_SUFFIX + "42-0"
        gateway.put(occupied, "earlier session")

        gateway.put(store.indexPath, "not json")
        val result = store.load() as ShotLoadResult.Corrupt

        assertEquals("the earlier copy is intact", "earlier session", gateway.read(occupied))
        assertTrue(
            "the new copy went somewhere else",
            result.quarantinePath != occupied,
        )
        assertEquals("not json", gateway.read(result.quarantinePath!!))
    }

    // ---------------------------------------------------------------------------------------
    // The happy path still works
    // ---------------------------------------------------------------------------------------

    /** Nothing above may have broken the normal round trip or the explicit recovery path. */
    @Test
    fun aCleanLibraryLoadsAndAnExplicitDiscardClearsTheBlock() {
        val gateway = FakeGateway()
        val store = loadedStore(gateway)
        store.addShot(ShotEntry(id = "e1", originalPath = "$originalsDir/e1.jpg"))

        val reloaded = ShotStore(gateway, indexDir, originalsDir)
        val result = reloaded.load()
        assertTrue(result is ShotLoadResult.Loaded)
        assertEquals(1, reloaded.index().size)
        assertFalse(reloaded.isBlocked())

        gateway.put(reloaded.indexPath, "{ truncated")
        assertTrue(reloaded.load() is ShotLoadResult.Corrupt)
        assertTrue(reloaded.isBlocked())

        assertTrue("discard is the one explicit recovery", reloaded.discardCorruptIndex())
        assertFalse(reloaded.isBlocked())
        assertEquals(0, reloaded.index().size)
    }

    // ---------------------------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------------------------

    private fun loadedStore(gateway: FakeGateway): ShotStore {
        val store = ShotStore(gateway, indexDir, originalsDir)
        store.load()
        return store
    }

    /**
     * An in-memory file system that resolves paths the way a real one does. Every path is
     * normalised before it is stored, read or deleted, which is what makes the `..` escapes in
     * the tests above real rather than cosmetic.
     */
    private class FakeGateway : FileGateway {

        private val files = LinkedHashMap<String, String>()

        /** Paths handed to [delete], in call order. */
        val deleted = ArrayList<String>()

        /** When set, a read of this exact path throws an [IOException]. */
        var failReadsOf: String? = null

        fun put(path: String, text: String) {
            files[normalise(path)] = text
        }

        override fun read(path: String): String? {
            val key = normalise(path)
            if (key == failReadsOf) throw IOException("EIO: simulated read failure")
            return files[key]
        }

        override fun write(path: String, text: String) {
            files[normalise(path)] = text
        }

        override fun delete(path: String): Boolean {
            val key = normalise(path)
            deleted.add(key)
            return files.remove(key) != null
        }

        override fun list(dir: String): List<String> {
            val prefix = normalise(dir).trimEnd('/') + "/"
            return files.keys
                .filter { it.startsWith(prefix) && !it.substring(prefix.length).contains('/') }
                .map { it.substring(prefix.length) }
        }

        override fun rename(from: String, to: String): Boolean {
            val source = normalise(from)
            val text = files.remove(source) ?: return false
            files[normalise(to)] = text
            return true
        }

        private fun normalise(path: String): String =
            Paths.get(path).normalize().toString()
    }
}
