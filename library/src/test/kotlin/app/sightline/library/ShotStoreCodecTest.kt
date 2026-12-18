package app.sightline.library

import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Tests for [ShotStoreCodec] and [ShotStore].
 *
 * The store tests live in this file because the library's test surface is
 * deliberately two files: the codec and the store are one layer (what reaches
 * the disk and what comes back), and splitting them would mean shipping a
 * third file whose only content is a fake file system. The failure paths below
 * are the point of the layer: version gating, atomic replacement, and the
 * refusal to overwrite an index that could not be read.
 */
class ShotStoreCodecTest {

    // ---- schema version gate --------------------------------------------

    @Test
    fun absentVersionDefaultsToOne() {
        val index = ShotStoreCodec.decode("{\"entries\":[" + sample("a").toJson() + "]}")

        assertEquals(1, index.size)
        assertEquals("a", index.find("a")?.id)
    }

    @Test
    fun encodeWritesTheCurrentVersion() {
        val text = ShotStoreCodec.encode(ShotIndex.of(listOf(sample("a"))))

        assertTrue("encoded: $text", text.startsWith("{\"version\":${ShotStoreCodec.CURRENT_VERSION},"))
        assertTrue("encoded: $text", text.contains("\"entries\":["))
        assertEquals(1, ShotStoreCodec.decode(text).size)
    }

    @Test
    fun emptyIndexRoundTripsThroughTheEnvelope() {
        val text = ShotStoreCodec.encode(ShotIndex.EMPTY)

        assertEquals("{\"version\":1,\"entries\":[]}", text)
        assertTrue(ShotStoreCodec.decode(text).isEmpty())
    }

    @Test
    fun quotedVersionThrowsAndNamesTheValue() {
        assertFormatFailure("{\"version\":\"2\",\"entries\":[]}", "JSON integer", "\"2\"")
    }

    @Test
    fun fractionalVersionThrows() {
        assertFormatFailure("{\"version\":1.5,\"entries\":[]}", "JSON integer", "1.5")
    }

    @Test
    fun explicitNullVersionThrows() {
        assertFormatFailure("{\"version\":null,\"entries\":[]}", "JSON integer", "null")
    }

    @Test
    fun versionNewerThanThisBuildThrowsInsteadOfDowngrading() {
        assertFormatFailure("{\"version\":99,\"entries\":[]}", "99", "newer")
    }

    @Test
    fun versionZeroIsRejected() {
        assertFormatFailure("{\"version\":0,\"entries\":[]}", "0", "not a valid version")
    }

    @Test
    fun truncatedDocumentThrows() {
        assertFormatFailure("{\"version\":1,\"entries\":[{\"id\":\"a\",\"originalPath\":")
    }

    @Test
    fun entriesArrayOfTheWrongTypeThrows() {
        assertFormatFailure("{\"version\":1,\"entries\":{}}", "\"entries\"", "array")
    }

    // ---- store: first run ------------------------------------------------

    @Test
    fun missingIndexLoadsAsAnEmptyWritableLibrary() {
        val gateway = FakeGateway()
        val store = newStore(gateway)

        val result = store.load()

        assertTrue("a first run must not be treated as corruption", result is ShotLoadResult.Loaded)
        assertEquals(0, (result as ShotLoadResult.Loaded).index.size)
        assertFalse(store.isBlocked())

        store.addShot(sample("a"))

        val reopened = newStore(gateway)
        reopened.load()
        assertEquals(1, reopened.index().size)
    }

    // ---- store: atomic writes -------------------------------------------

    @Test
    fun saveNeverWritesTheLiveIndexInPlace() {
        val gateway = FakeGateway()
        val store = newStore(gateway)
        store.load()

        store.addShot(sample("a"))

        assertFalse(
            "the live index must only ever appear via rename, never via write",
            gateway.directWrites.contains(store.indexPath),
        )
        assertEquals(1, gateway.renameCalls)
        assertEquals(1, ShotStoreCodec.decode(gateway.files[store.indexPath] ?: "").size)
    }

    @Test
    fun failedRenameLeavesThePreviousIndexIntact() {
        val gateway = FakeGateway()
        val store = newStore(gateway)
        store.load()
        store.addShot(sample("keep-me"))
        val before = gateway.files[store.indexPath]
        assertNotNull(before)

        gateway.failRename = true
        var failure: IOException? = null
        try {
            store.addShot(sample("never-saved"))
        } catch (e: IOException) {
            failure = e
        }

        assertNotNull("the rename failure must surface, not be swallowed", failure)
        assertEquals("the old index must be byte-identical", before, gateway.files[store.indexPath])
        assertEquals("the old index must still parse", 1, ShotStoreCodec.decode(before ?: "").size)

        assertEquals("in-memory state must not run ahead of the disk", 1, store.index().size)
        assertNull(store.index().find("never-saved"))
        assertNotNull(
            "the abandoned temporary stays behind, as it would after a real crash",
            gateway.files[store.indexPath + ShotStore.TEMP_SUFFIX],
        )

        gateway.failRename = false
        store.load()
        assertNull(
            "a later load must clear the abandoned temporary",
            gateway.files[store.indexPath + ShotStore.TEMP_SUFFIX],
        )
        assertEquals(1, store.index().size)
    }

    @Test
    fun anAbandonedTemporaryIsRemovedOnLoadAndNeverRead() {
        val gateway = FakeGateway()
        val store = newStore(gateway)
        store.load()
        store.addShot(sample("a"))
        val committed = gateway.files[store.indexPath]
        gateway.write(store.indexPath + ShotStore.TEMP_SUFFIX, "{\"version\":1,\"entries\":[BROKEN")

        val result = store.load()

        assertTrue(result is ShotLoadResult.Loaded)
        assertEquals(1, (result as ShotLoadResult.Loaded).index.size)
        assertNull(gateway.files[store.indexPath + ShotStore.TEMP_SUFFIX])
        assertEquals(committed, gateway.files[store.indexPath])
    }

    // ---- store: delete semantics ----------------------------------------

    @Test
    fun deleteShotRemovesEntryOriginalAndThumbnailButNeverTheGalleryCopy() {
        val gateway = FakeGateway()
        val store = newStore(gateway)
        store.load()

        val original = "$ORIGINALS_DIR/shot-1.jpg"
        val thumbnail = "$ORIGINALS_DIR/thumbs/shot-1.jpg"
        gateway.write(original, "jpeg-bytes")
        gateway.write(thumbnail, "thumb-bytes")
        val entry = sample("shot-1").copy(
            originalPath = original,
            thumbnailPath = thumbnail,
            galleryUri = GALLERY_URI,
        )
        store.addShot(entry)

        assertTrue(store.deleteShot("shot-1"))

        assertNull("the private master must be gone", gateway.files[original])
        assertNull("the thumbnail must be gone", gateway.files[thumbnail])
        assertNull("the index row must be gone", store.index().find("shot-1"))
        assertFalse(
            "the gallery copy belongs to the user and must never be deleted",
            gateway.deleted.any { it == GALLERY_URI || it.startsWith("content://") },
        )
        assertEquals(GALLERY_URI, entry.galleryUri)

        val reloaded = newStore(gateway)
        reloaded.load()
        assertNull("the removal must be persisted", reloaded.index().find("shot-1"))
    }

    @Test
    fun deleteShotOfAnUnknownIdChangesNothing() {
        val gateway = FakeGateway()
        val store = newStore(gateway)
        store.load()
        store.addShot(sample("a"))
        val before = gateway.files[store.indexPath]

        assertFalse(store.deleteShot("ghost"))

        assertEquals(1, store.index().size)
        assertEquals(before, gateway.files[store.indexPath])
        assertTrue(gateway.deleted.isEmpty())
    }

    @Test
    fun deleteShotRefusesToDeleteFilesOutsideThePrivateOriginalsDirectory() {
        val gateway = FakeGateway()
        val store = newStore(gateway)
        store.load()
        val userFile = "/storage/emulated/0/DCIM/Camera/user-owned.jpg"
        gateway.write(userFile, "user photo")
        store.addShot(sample("a").copy(originalPath = userFile))

        assertTrue("the row is removed even though the file is spared", store.deleteShot("a"))

        assertEquals(
            "the library must never delete a path it cannot prove it owns",
            "user photo",
            gateway.files[userFile],
        )
        assertNull(store.index().find("a"))
    }

    @Test
    fun aPathThatMerelySharesAPrefixIsNotConsideredOwned() {
        val gateway = FakeGateway()
        val store = newStore(gateway)
        store.load()
        val sneaky = "$ORIGINALS_DIR-sibling/photo.jpg"
        gateway.write(sneaky, "not ours")
        store.addShot(sample("a").copy(originalPath = sneaky))

        store.deleteShot("a")

        assertEquals("not ours", gateway.files[sneaky])
    }

    // ---- store: corrupt index -------------------------------------------

    @Test
    fun corruptIndexIsReportedAndNeverSilentlyReplaced() {
        val gateway = FakeGateway()
        val store = newStore(gateway)
        val truncated = "{\"version\":1,\"entries\":[{\"id\":\"a\",\"originalPath\":"
        gateway.write(store.indexPath, truncated)
        gateway.directWrites.clear()

        val result = store.load()

        assertTrue("expected Corrupt, got $result", result is ShotLoadResult.Corrupt)
        assertTrue(store.isBlocked())
        assertEquals("the unreadable bytes must be left exactly as they were", truncated, gateway.files[store.indexPath])

        var saveBlocked = false
        try {
            store.save()
        } catch (e: CorruptIndexException) {
            saveBlocked = true
        }
        assertTrue("save must refuse while blocked", saveBlocked)

        var addBlocked = false
        try {
            store.addShot(sample("new"))
        } catch (e: CorruptIndexException) {
            addBlocked = true
        }
        assertTrue("addShot must refuse while blocked", addBlocked)

        var readBlocked = false
        try {
            store.index()
        } catch (e: CorruptIndexException) {
            readBlocked = true
        }
        assertTrue("the store must not present the corruption as an empty library", readBlocked)

        assertEquals(
            "nothing may have written over the corrupt index",
            truncated,
            gateway.files[store.indexPath],
        )
        assertFalse(gateway.directWrites.contains(store.indexPath))
    }

    @Test
    fun corruptIndexIsQuarantinedSoTheBytesAreNotLost() {
        val gateway = FakeGateway()
        val store = newStore(gateway)
        val truncated = "{\"version\":1,\"entries\":["
        gateway.write(store.indexPath, truncated)

        val result = store.load() as ShotLoadResult.Corrupt

        val quarantinePath = result.quarantinePath
        assertNotNull("the unreadable bytes must be copied aside", quarantinePath)
        assertEquals(truncated, gateway.files[quarantinePath ?: ""])
        assertTrue(
            "the reason must explain the failure, was: ${result.reason}",
            result.reason.contains("JSON") || result.reason.contains("shot index"),
        )
    }

    @Test
    fun aNewerSchemaOnDiskBlocksTheStore() {
        val gateway = FakeGateway()
        val store = newStore(gateway)
        gateway.write(store.indexPath, "{\"version\":99,\"entries\":[]}")

        val result = store.load()

        assertTrue(result is ShotLoadResult.Corrupt)
        assertTrue((result as ShotLoadResult.Corrupt).reason.contains("99"))
        assertTrue(store.isBlocked())
        assertEquals("{\"version\":99,\"entries\":[]}", gateway.files[store.indexPath])
    }

    @Test
    fun discardCorruptIndexIsTheOnlyWayOutOfTheBlockedState() {
        val gateway = FakeGateway()
        val store = newStore(gateway)
        gateway.write(store.indexPath, "{ not json at all")
        assertTrue(store.load() is ShotLoadResult.Corrupt)

        assertTrue(store.discardCorruptIndex())

        assertFalse(store.isBlocked())
        assertTrue(store.index().isEmpty())
        store.addShot(sample("a"))
        assertEquals(1, ShotStoreCodec.decode(gateway.files[store.indexPath] ?: "").size)
        assertFalse("discarding twice must not claim a second recovery", store.discardCorruptIndex())
    }

    @Test
    fun quarantineFailureStillBlocksTheStore() {
        val gateway = FakeGateway()
        val store = newStore(gateway)
        gateway.write(store.indexPath, "{ broken")
        gateway.failWritesTo = ".corrupt-"

        val result = store.load()

        assertTrue(result is ShotLoadResult.Corrupt)
        val corrupt = result as ShotLoadResult.Corrupt
        assertNull(corrupt.quarantinePath)
        assertTrue("the reason must report the failed copy", corrupt.reason.contains("quarantine copy failed"))
        assertTrue(store.isBlocked())
        assertEquals("{ broken", gateway.files[store.indexPath])
    }

    // ---- helpers ---------------------------------------------------------

    private fun assertFormatFailure(text: String, vararg fragments: String) {
        try {
            ShotStoreCodec.decode(text)
            fail("expected ShotFormatException for: $text")
        } catch (e: ShotFormatException) {
            val message = e.message ?: ""
            for (fragment in fragments) {
                assertTrue("message \"$message\" should mention $fragment", message.contains(fragment))
            }
        }
    }

    private fun newStore(gateway: FileGateway): ShotStore =
        ShotStore(gateway, INDEX_DIR, ORIGINALS_DIR, { 0L })

    private fun sample(id: String): ShotEntry = ShotEntry(
        id = id,
        originalPath = "$ORIGINALS_DIR/$id.jpg",
        galleryUri = GALLERY_URI,
        thumbnailPath = "$ORIGINALS_DIR/thumbs/$id.jpg",
        recipeJson = "{\"version\":1}",
        capturedAt = 1_700_000_000_000L,
        width = 4032,
        height = 3024,
        cameraId = "0",
        deviceModel = "Pixel 8",
    )

    /**
     * An in-memory stand-in for the disk. It records what it was asked to do,
     * so the tests can assert on the *shape* of the access - that the live
     * index only ever appears through a rename, that no `content://` path is
     * ever deleted - and not only on the final contents.
     */
    private class FakeGateway : FileGateway {

        val files: MutableMap<String, String> = LinkedHashMap()
        val directWrites: MutableList<String> = ArrayList()
        val deleted: MutableList<String> = ArrayList()
        var failRename: Boolean = false
        var renameCalls: Int = 0
        var failWritesTo: String? = null

        override fun read(path: String): String? = files[path]

        override fun write(path: String, text: String) {
            val forbidden = failWritesTo
            if (forbidden != null && path.contains(forbidden)) {
                throw IOException("simulated write failure for $path")
            }
            directWrites.add(path)
            files[path] = text
        }

        override fun delete(path: String): Boolean {
            deleted.add(path)
            return files.remove(path) != null
        }

        override fun list(dir: String): List<String> {
            val parent = dir.trimEnd('/')
            val prefix = "$parent/"
            return files.keys
                .filter { it.startsWith(prefix) }
                .map { it.substring(prefix.length) }
                .filter { !it.contains('/') }
        }

        override fun rename(from: String, to: String): Boolean {
            renameCalls++
            if (failRename) throw IOException("simulated process death before rename")
            val value = files.remove(from) ?: return false
            files[to] = value
            return true
        }
    }

    private companion object {
        const val INDEX_DIR = "/data/user/0/app.sightline/files/library"
        const val ORIGINALS_DIR = "/data/user/0/app.sightline/files/originals"
        const val GALLERY_URI = "content://media/external/images/media/42"
    }
}
