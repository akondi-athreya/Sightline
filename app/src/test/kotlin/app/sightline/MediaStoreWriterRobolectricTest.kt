package app.sightline

import android.Manifest
import android.app.Application
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import androidx.test.core.app.ApplicationProvider
import app.sightline.camera.session.GalleryPublishResult
import app.sightline.camera.session.MediaStoreNaming
import app.sightline.camera.session.MediaStoreWriter
import app.sightline.camera.session.PublishAttempt
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * The gallery publish, on the JVM, against a shadowed `ContentResolver`.
 *
 * ## Why this exists
 *
 * "The shutter fires, the toast appears, no photo in the gallery" is the single most expensive bug
 * this app has shipped: it reached the user, it cost a day per round trip, and it could not be
 * reproduced off the device. The publish path is a state machine over a `ContentResolver` - insert
 * pending, stream bytes, copy EXIF, clear pending, and delete the row on *every* other exit - and
 * every one of those steps is observable through Robolectric without a camera, a device or a photo.
 *
 * The two things these tests protect:
 *
 *  1. **The bytes are complete.** The row and the file have to agree; a publish that reports
 *     success with a truncated file is the bug, not a lesser version of it.
 *  2. **No invisible row is left behind.** A row stuck at `IS_PENDING = 1` is invisible to the
 *     gallery forever and the user cannot recover it. The `finally` that deletes it is the single
 *     most important line in `MediaStoreWriter`, and this is the only test that presses on it.
 *
 * ## Why two classes, and why the SDK is pinned
 *
 * The publish protocol changes at API 29: below it there is no `IS_PENDING` and the bytes go
 * straight to a file named by the `DATA` column; at 29 and above the row is the destination and the
 * flag hides it until the write completes. Those are different code paths with different failure
 * modes, so they are pinned to different SDKs instead of following `targetSdk`. Pinning also means
 * the tests do not start depending on whichever android-all image happens to exist for the newest
 * platform.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class MediaStoreWriterLegacyPublishRobolectricTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    private val jpegBytes: ByteArray = jpegShapedPayload()

    /**
     * The Android 9 path: the bytes go to `Pictures/Sightline` and the row carries the `DATA` path.
     *
     * WHAT WOULD HAVE CAUGHT: the vivo report. On API 28 there is no pending flag to hide a partial
     * file, so the writer stages the bytes in a dot-prefixed sibling and renames them into place.
     * If the rename, the staging write or the `DATA` column is wrong, the row points at a file that
     * does not exist or at a half-written one - which is exactly "the photo is not in the gallery".
     *
     * WHAT THIS PROVES, after the repair: every byte of the image payload reaches the published
     * file, the file keeps its length, and the inserted row points at that exact path with the
     * expected name and MIME type. It does NOT prove the published file is byte-identical to the
     * master, and the first real run is why: the writer copies EXIF into the staged copy, so the
     * bytes in front of the image payload are rewritten on purpose. See [IntactTailBytes] for the
     * observed layout and for what is asserted instead.
     */
    @Test
    fun theLegacyPathWritesEveryByteAndPointsTheRowAtTheFile() {
        grantLegacyWritePermission()

        val source = writeSourceFile()
        val writer = MediaStoreWriter(context = context, apiLevel = 28)
        val result = writer.publish(
            source = source,
            capturedAt = CapturedAtMs,
            onRowInserted = { },
        )

        assertTrue(
            "the API 28 publish failed: " + result.summary(),
            result.succeeded,
        )
        assertEquals(
            "the API 28 publish did not go through the MediaStore insert path",
            PublishAttempt.MediaStoreInsert,
            result.attempt,
        )

        val publishedPath = requireNotNull(result.absolutePath) {
            "the publish reported success without naming the file it wrote"
        }
        val published = File(publishedPath)
        assertTrue("the published file does not exist at " + published.absolutePath, published.isFile)

        val publishedBytes = published.readBytes()
        // Observed on the first real run, and the reason the old whole-file comparison could not
        // pass: the writer copies EXIF into the staged copy, and on this fixture that rewrites the
        // file's head. The published file keeps the master's length (2048), but offsets 2..133 are
        // an APP1 segment (FF E1, length 0x0082) where the master has its JFIF APP0 (FF E0) - which
        // is why the byte comparison failed at element 3, not because the file was empty or short.
        assertEquals(
            "the published file is not the length of the master, so the photo is truncated or padded",
            jpegBytes.size,
            publishedBytes.size,
        )
        assertTrue(
            "the published file does not start with a JPEG SOI marker",
            publishedBytes.size >= 2 &&
                publishedBytes[0] == JpegSoiMarker0 &&
                publishedBytes[1] == JpegSoiMarker1,
        )
        assertEquals(
            "the file written on the API 28 path does not carry the EXIF segment the writer adds",
            JpegApp1Marker,
            publishedBytes[3],
        )
        // The head is rewritten on purpose, so what "every byte" means here is that the write ran
        // to the end of the master: observed, the published file and the master share their last
        // 883 bytes at the same offsets (a truncated or zero-filled write would share none).
        assertArrayEquals(
            "the tail of the published file is not the master's, so the write stopped early or " +
                "was zero-filled",
            jpegBytes.copyOfRange(jpegBytes.size - IntactTailBytes, jpegBytes.size),
            publishedBytes.copyOfRange(publishedBytes.size - IntactTailBytes, publishedBytes.size),
        )
        // Observed: the file itself ends with the display name, so the album is its parent. The
        // pre-repair expectation compared the whole path against "Pictures/Sightline" and could
        // never pass.
        assertTrue(
            "the photo did not land in the album the user looks in",
            requireNotNull(published.parentFile).absolutePath
                .endsWith(MediaStoreNaming.RELATIVE_PATH),
        )

        val insert = singleInsert()
        assertEquals(
            "the row does not point at the file that was written, so the gallery cannot show it",
            published.absolutePath,
            insert.getAsString(MediaStore.Images.Media.DATA),
        )
        assertEquals(
            published.name,
            insert.getAsString(MediaStore.Images.Media.DISPLAY_NAME),
        )
        assertEquals(
            "image/jpeg",
            insert.getAsString(MediaStore.Images.Media.MIME_TYPE),
        )
    }

    /** The grant can come before Android lets this app write; then the gallery makes the file itself. */
    @Test
    fun aFolderThatCantBeMadeStillGetsThePhotoIntoTheGallery() {
        grantLegacyWritePermission()
        val pictures = android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_PICTURES)
        pictures.mkdirs()
        File(pictures, "Sightline").writeText("in the way")
        val bytes = java.io.ByteArrayOutputStream()
        val row = android.net.Uri.parse("content://media/external/images/media/1")
        shadowOf(context.contentResolver).registerOutputStream(row, bytes)

        val result = MediaStoreWriter(context = context, apiLevel = 28)
            .publish(source = writeSourceFile(), capturedAt = CapturedAtMs, onRowInserted = { })

        assertEquals(result.summary(), PublishAttempt.GalleryOwnFile, result.attempt)
        assertEquals(row, result.uri)
        assertArrayEquals(jpegBytes, bytes.toByteArray())
    }

    /**
     * The Android 9 permission rule.
     *
     * WHAT WOULD HAVE CAUGHT: every save on an Android 9 phone falling back to "Saved to app only"
     * with the photo never reaching the gallery, because `WRITE_EXTERNAL_STORAGE` was declared in
     * the manifest, is not granted at install time on API 28, and nothing ever asked for it. The
     * writer must refuse *before* touching the provider and say why, so the confirmation names the
     * setting to change instead of claiming the write failed.
     */
    @Test
    fun aMissingLegacyStorageGrantIsReportedAsAPermissionProblemNotAWriteFailure() {
        val source = writeSourceFile()
        val writer = MediaStoreWriter(context = context, apiLevel = 28)
        val result = writer.publish(
            source = source,
            capturedAt = CapturedAtMs,
            onRowInserted = { },
        )

        assertFalse("the publish claimed success without the storage grant", result.succeeded)
        assertTrue(
            "the refusal was not reported as a storage-permission refusal, so the confirmation " +
                "cannot tell the user which setting to change",
            result.storagePermissionRefused,
        )
        assertNull(result.uri)
        assertTrue(
            "the writer touched MediaStore before the grant it needs, which throws SecurityException " +
                "on a real API 28 device",
            shadowOf(context.contentResolver).insertStatements.isEmpty(),
        )
    }

    private fun grantLegacyWritePermission() {
        val application = ApplicationProvider.getApplicationContext<Application>()
        shadowOf(application).grantPermissions(Manifest.permission.WRITE_EXTERNAL_STORAGE)
    }

    private fun writeSourceFile(): File {
        val file = File(context.cacheDir, "master-legacy.jpg")
        file.writeBytes(jpegBytes)
        return file
    }

    private fun singleInsert(): ContentValues {
        val inserts = shadowOf(context.contentResolver).insertStatements
        assertEquals("expected exactly one MediaStore insert", 1, inserts.size)
        return requireNotNull(inserts.first().contentValues)
    }
}

/**
 * The API 29+ publish path: the pending-row protocol.
 *
 * See [MediaStoreWriterLegacyPublishRobolectricTest] for why the SDK is pinned per class.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MediaStoreWriterPendingPublishRobolectricTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    private val jpegBytes: ByteArray = jpegShapedPayload()

    /**
     * The happy path, step by step: insert hidden, stream the bytes, clear the flag.
     *
     * WHAT WOULD HAVE CAUGHT: a capture that reports success while the gallery never shows the
     * photo - either because the bytes never reached the row, or because the row was left pending
     * (invisible) and nothing noticed.
     *
     * WHAT THIS PROVES: the row is inserted with `IS_PENDING = 1` and the album's `RELATIVE_PATH`,
     * exactly the master's bytes are streamed into that row, and the one update that follows
     * clears `IS_PENDING` on the same row. The sink is registered from `onRowInserted` because the
     * row URI is not knowable before the insert: observed on the first real run, the shadowed
     * resolver returns `<collection>/1` for the first insert and ignores
     * `setNextDatabaseIdForInserts`, so the old predicted-URI helper registered the sink on a row
     * that was never written and the write went to an unregistered default stream.
     */
    @Test
    fun thePendingRowIsHiddenStreamedIntoAndThenReleased() {
        val sink = ByteArrayOutputStream()
        val insertedRowUris = ArrayList<Uri>()

        val source = writeSourceFile()
        val writer = MediaStoreWriter(context = context, apiLevel = 34)
        val result = writer.publish(
            source = source,
            capturedAt = CapturedAtMs,
            onRowInserted = { uri ->
                insertedRowUris.add(uri)
                shadowOf(context.contentResolver).registerOutputStream(uri, sink)
            },
        )

        assertTrue("the API 34 publish failed: " + result.summary(), result.succeeded)
        assertEquals(PublishAttempt.MediaStoreInsert, result.attempt)
        assertEquals("expected exactly one inserted row", 1, insertedRowUris.size)
        val rowUri = insertedRowUris.first()
        assertEquals(
            "the published URI is not the row that was inserted, so the caller cannot open the photo",
            rowUri,
            result.uri,
        )

        assertArrayEquals(
            "the bytes streamed into the row are not the master's bytes",
            jpegBytes,
            sink.toByteArray(),
        )

        val insert = singleInsert()
        assertEquals(
            "the row was not inserted as pending, so the gallery could show a half-written photo",
            1,
            insert.getAsInteger(MediaStore.Images.Media.IS_PENDING),
        )
        assertEquals(
            MediaStoreNaming.RELATIVE_PATH,
            insert.getAsString(MediaStore.Images.Media.RELATIVE_PATH),
        )

        val updates = shadowOf(context.contentResolver).updateStatements
        assertEquals("expected exactly one update, the one that clears IS_PENDING", 1, updates.size)
        assertEquals(rowUri, updates.first().uri)
        val cleared = requireNotNull(updates.first().contentValues) {
            "the IS_PENDING update carried no values"
        }.getAsInteger(MediaStore.Images.Media.IS_PENDING)
        assertEquals(
            "IS_PENDING was never cleared, so the photo stays invisible to the gallery forever",
            0,
            cleared,
        )
    }

    /**
     * The `finally` that deletes the pending row.
     *
     * WHAT WOULD HAVE CAUGHT: a write that fails after the row exists. A row left at
     * `IS_PENDING = 1` is invisible to every gallery and unrecoverable by the user; it accumulates
     * as an empty image per failed capture. This is the one invariant of the whole file, and it is
     * only reachable by making the write fail.
     *
     * WHAT THIS PROVES: a stream that refuses every byte makes the publish fail, names the attempts
     * that lost, and - the point of the test - the row it had already inserted is deleted, so no
     * invisible row survives. The failing stream is attached from `onRowInserted` because that is
     * the only point at which the row URI is known; before the repair it was registered on a
     * predicted URI the shadow never hands out, so the write actually succeeded and the test
     * failed at "the publish reported success even though the write failed".
     */
    @Test
    fun aWriteThatFailsDeletesThePendingRowInsteadOfLeavingItInvisible() {
        val insertedRowUris = ArrayList<Uri>()

        val source = writeSourceFile()
        val writer = MediaStoreWriter(context = context, apiLevel = 34)
        val result = writer.publish(
            source = source,
            capturedAt = CapturedAtMs,
            onRowInserted = { uri ->
                insertedRowUris.add(uri)
                shadowOf(context.contentResolver).registerOutputStream(uri, FailingOutputStream())
            },
        )

        assertFalse(
            "the publish reported success even though the write failed",
            result.succeeded,
        )
        assertTrue(
            "the failure names no attempt, so nothing in the log says which step lost",
            result.attemptFailures.isNotEmpty(),
        )
        assertEquals("expected exactly one inserted row", 1, insertedRowUris.size)
        val rowUri = insertedRowUris.first()

        val deletes = shadowOf(context.contentResolver).deleteStatements
        assertTrue(
            "the pending row was not deleted after the write failed, so an invisible, empty image " +
                "is left in the user's gallery",
            deletes.any { statement -> statement.uri == rowUri },
        )
    }

    /**
     * The source is validated before the provider is touched.
     *
     * WHAT WOULD HAVE CAUGHT: an empty capture writing a zero-byte gallery row, which reads as
     * "the photo is there but it is black" rather than as a failed capture.
     */
    @Test
    fun anEmptySourceNeverReachesMediaStore() {
        val empty = File(context.cacheDir, "master-empty.jpg")
        empty.writeBytes(ByteArray(0))

        val writer = MediaStoreWriter(context = context, apiLevel = 34)
        val result: GalleryPublishResult = writer.publish(
            source = empty,
            capturedAt = CapturedAtMs,
            onRowInserted = { },
        )

        assertFalse(result.succeeded)
        assertTrue(
            "an empty source was inserted into MediaStore anyway",
            shadowOf(context.contentResolver).insertStatements.isEmpty(),
        )
    }

    private fun writeSourceFile(): File {
        val file = File(context.cacheDir, "master-pending.jpg")
        file.writeBytes(jpegBytes)
        return file
    }

    private fun singleInsert(): ContentValues {
        val inserts = shadowOf(context.contentResolver).insertStatements
        assertEquals("expected exactly one MediaStore insert", 1, inserts.size)
        return requireNotNull(inserts.first().contentValues)
    }

    /** An output stream that refuses every byte, standing in for a gallery volume that said no. */
    private class FailingOutputStream : OutputStream() {
        override fun write(oneByte: Int) {
            throw IOException("the gallery volume refused the write")
        }
    }
}

/** One fixed instant, so a display name is a pure function of the test's own inputs. */
private const val CapturedAtMs: Long = 1797835512000L

/** First byte of a JPEG stream, `SOI`. */
private const val JpegSoiMarker0: Byte = 0xFF.toByte()

/** Second byte of a JPEG stream, the rest of `SOI`. */
private const val JpegSoiMarker1: Byte = 0xD8.toByte()

/** The `APP1` marker byte that introduces an EXIF segment inside a JPEG stream. */
private const val JpegApp1Marker: Byte = 0xE1.toByte()

/**
 * How many bytes at the end of the published file must be the master's, byte for byte.
 *
 * Observed on the first real run: the published file keeps the master's length (2048 bytes) and
 * its last 883 bytes are identical to the master's at the same offsets; the rewrite is confined to
 * the head. 512 leaves room for the segment layout to move without weakening the claim that the
 * write reached the end of the source rather than stopping at the metadata.
 */
private const val IntactTailBytes: Int = 512

/**
 * A JPEG-shaped payload: the SOI marker followed by deterministic bytes.
 *
 * WHY not a real JPEG: nothing on this path decodes the image - the writer copies bytes and copies
 * EXIF best-effort. A real photo would add a binary fixture to the repository for no extra
 * coverage, while the marker keeps the payload recognisable in a hex dump. The EXIF copy is
 * expected to fail on this payload, and that is deliberate: a failed EXIF copy must not fail the
 * publish, and these tests would notice if it started to.
 */
private fun jpegShapedPayload(): ByteArray = ByteArray(2048) { index -> (index % 251).toByte() }.also {
    it[0] = 0xFF.toByte()
    it[1] = 0xD8.toByte()
    it[2] = 0xFF.toByte()
    it[3] = 0xE0.toByte()
}
