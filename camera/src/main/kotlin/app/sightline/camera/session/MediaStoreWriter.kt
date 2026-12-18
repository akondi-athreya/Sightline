package app.sightline.camera.session

import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.exifinterface.media.ExifInterface
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.atomic.AtomicInteger

/**
 * Publishes a captured JPEG into the shared gallery.
 *
 * Why this exists: a file in `filesDir/originals` is invisible to every other app on the device.
 * The shutter fired, the toast said "Saved ...", and the photo was nowhere in the gallery - that is
 * the defect this class closes. [MediaStore] is the only supported way to put an image where the
 * gallery, the share sheet and the user's file manager can see it.
 *
 * Two protocol details matter more than the plumbing:
 *
 *  - **`IS_PENDING`** (API 29+). The row is inserted with `IS_PENDING = 1`, the bytes are streamed
 *    into it, the EXIF is written, and only then is the flag cleared to `0`. While it is `1` no
 *    other app sees the row, so nothing can read a half-written JPEG. Clearing the flag is the
 *    publish: it is the last statement of the success path, never earlier.
 *  - **EXIF is copied, not dropped.** Streaming the bytes is not enough: the gallery copy has to
 *    carry orientation, capture time, ISO, exposure, f-number, focal length and the device model,
 *    because the Specs frame reads them back. A publish that cannot carry the metadata fails
 *    loudly ([MediaStoreWriteException]) instead of quietly producing a photo with no metadata.
 *    The caller ([CaptureController]) treats that failure as "saved to app only", so a photo is
 *    never lost to it - but it is never silently de-specced either.
 *
 * API levels:
 *  - **29+ (Q and above)**: [MediaStore.Images.Media.getContentUri] on
 *    [MediaStore.VOLUME_EXTERNAL_PRIMARY] with [MediaStore.Images.Media.RELATIVE_PATH] set to
 *    `Pictures/Sightline`. No storage permission is required at all - the app writes only rows it
 *    owns, through MediaStore. There is deliberately no runtime-permission flow here.
 *  - **26-28 (below Q)**: [MediaStore.Images.Media.EXTERNAL_CONTENT_URI] with
 *    [MediaStore.Images.Media.DATA] pointing at a real file in the public `Pictures/Sightline`
 *    directory, which is created first. This path *does* need
 *    `android.permission.WRITE_EXTERNAL_STORAGE`, declared in the manifest with
 *    `android:maxSdkVersion="28"`. For this build that permission is granted at install time; if a
 *    device refuses it, [publish] throws and the caller still returns the private original. Adding
 *    a permission-request UI is out of scope for this change, on purpose: it would put a dialog in
 *    front of the shutter for the small pre-Q slice of devices.
 *
 * Threading: every method blocks on disk or on the content provider and must be called off the
 * main thread. [CaptureController] calls it inside `Dispatchers.IO`.
 *
 * @param context any context; the application context is retained, so holding a writer does not
 *   hold an activity.
 * @param apiLevel the API level to write for. Injectable so the pre-Q branch can be exercised
 *   without a pre-Q device; defaults to the running platform.
 * @param timeZone the zone the file name's timestamp is rendered in. UTC by default so a name is
 *   reproducible from `capturedAt` alone; the *authoritative* capture time is the EXIF tag and the
 *   `DATE_TAKEN` column, not the name.
 */
class MediaStoreWriter(
    context: Context,
    private val apiLevel: Int = Build.VERSION.SDK_INT,
    private val timeZone: TimeZone = TimeZone.getTimeZone("UTC"),
) : GalleryPublisher {

    private val appContext: Context = context.applicationContext ?: context

    /**
     * Makes the display name unique within this writer's lifetime. MediaStore appends its own
     * numeric suffix on collision (Q+), and [claimLegacyFile] claims the name atomically (pre-Q),
     * so the sequence only has to cover the same-millisecond case cheaply.
     */
    private val sequence = AtomicInteger(0)

    /**
     * Writes [source] into the gallery and returns the `content://` URI of the new row.
     *
     * [source] is only read. The caller's private master is never moved, renamed or deleted - that
     * file is what the recipe model replays edits from.
     *
     * [onRowInserted] is invoked with the new row's URI as soon as the row exists and before any
     * bytes are streamed, so a caller that is cancelled mid-publish can delete a row that would
     * otherwise sit in the gallery as a permanently pending, empty image.
     *
     * @throws MediaStoreWriteException when the row cannot be created, the bytes cannot be
     *   streamed, the EXIF cannot be carried over, or the pending flag cannot be cleared. The row
     *   is deleted before the exception is thrown, so a failed publish leaves nothing behind.
     */
    override fun publish(source: File, capturedAt: Long, onRowInserted: (Uri) -> Unit): Uri {
        if (!source.isFile) {
            throw MediaStoreWriteException(
                "Cannot publish ${source.absolutePath}: the file does not exist or is not a file.",
            )
        }
        if (source.length() <= 0L) {
            throw MediaStoreWriteException(
                "Cannot publish ${source.name}: the file is empty, so there is no JPEG to publish.",
            )
        }
        val displayName = MediaStoreNaming.buildDisplayName(
            capturedAt = capturedAt,
            sequence = sequence.incrementAndGet(),
            timeZone = timeZone,
        )
        return if (MediaStoreNaming.isPendingSupported(apiLevel)) {
            publishWithPendingFlag(source, capturedAt, displayName, onRowInserted)
        } else {
            publishWithDataColumn(source, capturedAt, displayName, onRowInserted)
        }
    }

    /**
     * Deletes a row this writer inserted, for a caller that was cancelled after the insert.
     *
     * Quiet on failure by design: this runs from a cancellation handler, where throwing would mask
     * the cancellation itself. A row that cannot be deleted is logged and left to MediaStore's own
     * cleanup.
     */
    override fun abandon(publishedUri: Uri) {
        deleteRowQuietly(appContext.contentResolver, publishedUri)
    }

    // ---------------------------------------------------------------------------------------
    // API 29+ : RELATIVE_PATH + IS_PENDING
    // ---------------------------------------------------------------------------------------

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun publishWithPendingFlag(
        source: File,
        capturedAt: Long,
        displayName: String,
        onRowInserted: (Uri) -> Unit,
    ): Uri {
        val resolver = appContext.contentResolver
        val collection = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)

        val pendingValues = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, displayName)
            put(MediaStore.Images.Media.MIME_TYPE, MIME_TYPE_JPEG)
            put(MediaStore.Images.Media.RELATIVE_PATH, MediaStoreNaming.relativePathFor(apiLevel))
            put(MediaStore.Images.Media.DATE_TAKEN, capturedAt)
            put(MediaStore.Images.Media.DATE_ADDED, capturedAt / MILLIS_PER_SECOND)
            put(MediaStore.Images.Media.IS_PENDING, PENDING)
        }

        val uri = try {
            resolver.insert(collection, pendingValues)
        } catch (throwable: Throwable) {
            throw MediaStoreWriteException(
                "Could not insert a pending gallery row for $displayName: ${describe(throwable)}",
                throwable,
            )
        } ?: throw MediaStoreWriteException(
            "MediaStore refused to insert a pending row for $displayName in " +
                "${MediaStoreNaming.relativePathFor(apiLevel)}; the volume may be unavailable.",
        )

        onRowInserted(uri)

        try {
            streamInto(resolver, uri, source)
            copyExifThroughDescriptor(source, resolver, uri)
            val published = ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, NOT_PENDING) }
            val updated = try {
                resolver.update(uri, published, null, null)
            } catch (throwable: Throwable) {
                throw MediaStoreWriteException(
                    "Could not clear IS_PENDING on $uri; the photo would stay invisible: ${describe(throwable)}",
                    throwable,
                )
            }
            if (updated == 0) {
                throw MediaStoreWriteException(
                    "The gallery row $uri disappeared before IS_PENDING could be cleared.",
                )
            }
        } catch (throwable: Throwable) {
            // A half-written or still-pending row is worse than no row: it is invisible but present,
            // and it blocks the name. Remove it before reporting the failure.
            deleteRowQuietly(resolver, uri)
            throw asWriteException("Could not publish $displayName to the gallery", throwable)
        }

        return uri
    }

    // ---------------------------------------------------------------------------------------
    // API 26-28 : EXTERNAL_CONTENT_URI + DATA
    // ---------------------------------------------------------------------------------------

    @Suppress("DEPRECATION")
    private fun publishWithDataColumn(
        source: File,
        capturedAt: Long,
        displayName: String,
        onRowInserted: (Uri) -> Unit,
    ): Uri {
        val resolver = appContext.contentResolver
        val picturesRoot = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES)
        val album = MediaStoreNaming.legacyAlbumDirectory(picturesRoot)

        if (!album.isDirectory && !album.mkdirs() && !album.isDirectory) {
            throw MediaStoreWriteException(
                "Could not create the gallery album at ${album.absolutePath}. " +
                    "Below API 29 this needs WRITE_EXTERNAL_STORAGE; without it the photo stays in " +
                    "app-private storage only.",
            )
        }

        val destination = claimLegacyFile(album, displayName)

        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, destination.name)
            put(MediaStore.Images.Media.MIME_TYPE, MIME_TYPE_JPEG)
            put(MediaStore.Images.Media.DATA, destination.absolutePath)
            put(MediaStore.Images.Media.DATE_TAKEN, capturedAt)
            put(MediaStore.Images.Media.DATE_ADDED, capturedAt / MILLIS_PER_SECOND)
        }

        val uri = try {
            resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
        } catch (throwable: Throwable) {
            deleteQuietly(destination)
            throw MediaStoreWriteException(
                "Could not insert a gallery row for ${destination.absolutePath}: ${describe(throwable)}",
                throwable,
            )
        } ?: run {
            deleteQuietly(destination)
            throw MediaStoreWriteException(
                "MediaStore refused to insert a row for ${destination.absolutePath}; " +
                    "the external volume may be unavailable.",
            )
        }

        onRowInserted(uri)

        try {
            // On this path there is no pending flag to hide a partial file, so the bytes are
            // written to a dot-prefixed sibling and renamed into place. A reader that lists the
            // album can then never see a half-written JPEG under its final name.
            val staging = File(album, STAGING_PREFIX + destination.name)
            try {
                staging.outputStream().use { output ->
                    source.inputStream().use { input -> copyChunked(input, output) }
                }
                // Read from the private master, never from the staging copy: the master is the
                // file that carries CameraX's EXIF, and it is not being rewritten here.
                copyExifThroughFile(source, staging)
                if (!staging.renameTo(destination)) {
                    throw MediaStoreWriteException(
                        "Could not move the finished JPEG into place at ${destination.absolutePath}.",
                    )
                }
            } catch (throwable: Throwable) {
                deleteQuietly(staging)
                deleteQuietly(destination)
                throw throwable
            }
        } catch (throwable: Throwable) {
            deleteRowQuietly(resolver, uri)
            deleteQuietly(destination)
            throw asWriteException("Could not publish $displayName to ${album.absolutePath}", throwable)
        }

        return uri
    }

    /**
     * Claims [displayName] inside [album] with `createNewFile`, which is atomic on the filesystem,
     * and falls back to numbered names if the name is already taken. Mirrors
     * [CaptureController]'s own claiming loop so a publish can never overwrite an earlier photo.
     */
    private fun claimLegacyFile(album: File, displayName: String): File {
        val base = displayName.removeSuffix(MediaStoreNaming.JPEG_SUFFIX)
        repeat(MAX_NAME_ATTEMPTS) { attempt ->
            val candidate = File(
                album,
                if (attempt == 0) displayName else "$base${MediaStoreNaming.DEDUPE_INFIX}$attempt${MediaStoreNaming.JPEG_SUFFIX}",
            )
            try {
                if (candidate.createNewFile()) return candidate
            } catch (throwable: IOException) {
                throw MediaStoreWriteException(
                    "Could not create ${candidate.absolutePath}: ${describe(throwable)}",
                    throwable,
                )
            } catch (throwable: SecurityException) {
                throw MediaStoreWriteException(
                    "Could not create ${candidate.absolutePath}; WRITE_EXTERNAL_STORAGE is missing " +
                        "or the volume is read-only: ${describe(throwable)}",
                    throwable,
                )
            }
        }
        throw MediaStoreWriteException(
            "Could not claim a unique gallery file name for $displayName in ${album.absolutePath}.",
        )
    }

    // ---------------------------------------------------------------------------------------
    // Byte and metadata transfer
    // ---------------------------------------------------------------------------------------

    private fun streamInto(resolver: ContentResolver, uri: Uri, source: File) {
        val output = try {
            resolver.openOutputStream(uri)
        } catch (throwable: Throwable) {
            throw MediaStoreWriteException("Could not open an output stream for $uri: ${describe(throwable)}", throwable)
        } ?: throw MediaStoreWriteException("MediaStore returned no output stream for $uri.")

        output.use { out ->
            source.inputStream().use { input -> copyChunked(input, out) }
        }
    }

    /**
     * Copies [input] to [output] in fixed-size chunks.
     *
     * Deliberately not `readBytes()`: a 12 MP JPEG is several megabytes, and materialising it in a
     * byte array on top of the decode buffers is how capture dies with an OOM on a mid-range phone.
     * Both streams are closed by the caller's `use { }`.
     */
    private fun copyChunked(input: InputStream, output: OutputStream) {
        val buffer = ByteArray(COPY_BUFFER_BYTES)
        var total = 0L
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            if (read == 0) continue
            output.write(buffer, 0, read)
            total += read
        }
        output.flush()
        if (total == 0L) {
            throw MediaStoreWriteException("The source JPEG was empty; nothing was written to the gallery.")
        }
    }

    /**
     * Copies the source's EXIF onto the destination row, through a writable file descriptor.
     *
     * The descriptor is opened `rw` and closed by `use { }`. This runs *before* `IS_PENDING` is
     * cleared, because `saveAttributes` rewrites the file; publishing first and patching the
     * metadata afterwards would expose a moment where another app can read the photo without its
     * orientation and capture time.
     */
    private fun copyExifThroughDescriptor(source: File, resolver: ContentResolver, uri: Uri) {
        val sourceExif = openSourceExif(source)
        val descriptor = try {
            resolver.openFileDescriptor(uri, "rw")
        } catch (throwable: Throwable) {
            throw MediaStoreWriteException("Could not open $uri for EXIF writing: ${describe(throwable)}", throwable)
        } ?: throw MediaStoreWriteException("MediaStore returned no file descriptor for $uri.")

        descriptor.use { parcel ->
            val destinationExif = try {
                ExifInterface(parcel.fileDescriptor)
            } catch (throwable: Throwable) {
                throw MediaStoreWriteException(
                    "Could not read the destination EXIF segment of $uri: ${describe(throwable)}",
                    throwable,
                )
            }
            transferExif(sourceExif, destinationExif, source, uri.toString())
        }
    }

    private fun copyExifThroughFile(source: File, destination: File) {
        val sourceExif = openSourceExif(source)
        val destinationExif = try {
            ExifInterface(destination.absolutePath)
        } catch (throwable: Throwable) {
            throw MediaStoreWriteException(
                "Could not read the destination EXIF segment of ${destination.absolutePath}: ${describe(throwable)}",
                throwable,
            )
        }
        transferExif(sourceExif, destinationExif, source, destination.absolutePath)
    }

    private fun openSourceExif(source: File): ExifInterface = try {
        ExifInterface(source.absolutePath)
    } catch (throwable: Throwable) {
        throw MediaStoreWriteException(
            "Could not read the EXIF of the captured file ${source.name}: ${describe(throwable)}. " +
                "Publishing a copy without its metadata would break the Specs frame.",
            throwable,
        )
    }

    /**
     * Copies the tags the app actually consumes. Values are copied as their original EXIF strings,
     * so a rational such as `1/125` is preserved exactly rather than round-tripped through a double.
     *
     * Every value is read before anything is written: an `ExifInterface` reads its segments lazily,
     * so a read issued after `saveAttributes` could come from a segment that had just been rewritten.
     * Reading the whole set first also means a half-copied tag set is never committed.
     */
    private fun transferExif(
        sourceExif: ExifInterface,
        destinationExif: ExifInterface,
        source: File,
        destinationDescription: String,
    ) {
        val copied = ArrayList<Pair<String, String>>(COPIED_EXIF_TAGS.size)
        for (tag in COPIED_EXIF_TAGS) {
            val value = try {
                sourceExif.getAttribute(tag)
            } catch (throwable: Throwable) {
                throw MediaStoreWriteException(
                    "Could not read EXIF tag $tag from ${source.name}: ${describe(throwable)}",
                    throwable,
                )
            } ?: continue
            copied.add(tag to value)
        }
        if (copied.isEmpty()) {
            throw MediaStoreWriteException(
                "The captured JPEG carried none of the EXIF tags this app needs (orientation, " +
                    "capture time, ISO, exposure, f-number, focal length, model), so the gallery " +
                    "copy would be metadata-free. Refusing to publish it to $destinationDescription.",
            )
        }
        for ((tag, value) in copied) {
            destinationExif.setAttribute(tag, value)
        }
        try {
            destinationExif.saveAttributes()
        } catch (throwable: Throwable) {
            throw MediaStoreWriteException(
                "Could not write the copied EXIF to $destinationDescription: ${describe(throwable)}",
                throwable,
            )
        }
    }

    // ---------------------------------------------------------------------------------------
    // Cleanup helpers
    // ---------------------------------------------------------------------------------------

    private fun deleteRowQuietly(resolver: ContentResolver, uri: Uri) {
        try {
            val deleted = resolver.delete(uri, null, null)
            if (deleted == 0) {
                Log.w(TAG, "No gallery row was deleted for $uri; it may already be gone")
            }
        } catch (throwable: Throwable) {
            Log.w(TAG, "Could not delete the gallery row $uri", throwable)
        }
    }

    private fun deleteQuietly(file: File) {
        try {
            if (file.exists() && !file.delete()) {
                Log.w(TAG, "Could not delete ${file.absolutePath}")
            }
        } catch (throwable: SecurityException) {
            Log.w(TAG, "Could not delete ${file.absolutePath}", throwable)
        }
    }

    private fun asWriteException(message: String, throwable: Throwable): MediaStoreWriteException =
        throwable as? MediaStoreWriteException
            ?: MediaStoreWriteException("$message: ${describe(throwable)}", throwable)

    private fun describe(throwable: Throwable): String =
        throwable.message ?: throwable::class.java.simpleName

    private companion object {
        const val TAG = "MediaStoreWriter"
        const val MIME_TYPE_JPEG = "image/jpeg"
        const val PENDING = 1
        const val NOT_PENDING = 0
        const val MILLIS_PER_SECOND = 1_000L
        const val MAX_NAME_ATTEMPTS = 8

        /** 64 KiB: large enough to keep the syscall count low, small enough to stay off the heap. */
        const val COPY_BUFFER_BYTES = 64 * 1024

        /** Prefix for the pre-Q staging file, so a partial JPEG is never visible under its real name. */
        const val STAGING_PREFIX = "."

        /**
         * The EXIF tags the gallery copy must carry. Orientation and the three timestamps keep the
         * photo upright and correctly dated; the exposure triangle and focal length are what the
         * Specs frame reports; the model is how a photo is attributed to a device.
         */
        val COPIED_EXIF_TAGS = arrayOf(
            ExifInterface.TAG_ORIENTATION,
            ExifInterface.TAG_DATETIME,
            ExifInterface.TAG_DATETIME_ORIGINAL,
            ExifInterface.TAG_DATETIME_DIGITIZED,
            ExifInterface.TAG_SUBSEC_TIME_ORIGINAL,
            ExifInterface.TAG_MAKE,
            ExifInterface.TAG_MODEL,
            ExifInterface.TAG_LENS_MODEL,
            // Both spellings of the ISO tag: 0x8827 is written under its legacy name by CameraX on
            // some devices and under the modern one on others, and the Specs frame reads whichever
            // is present. TAG_ISO_SPEED_RATINGS is deprecated in androidx but is still the tag a
            // large share of real captures carry.
            @Suppress("DEPRECATION")
            ExifInterface.TAG_ISO_SPEED_RATINGS,
            ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY,
            ExifInterface.TAG_EXPOSURE_TIME,
            ExifInterface.TAG_F_NUMBER,
            ExifInterface.TAG_APERTURE_VALUE,
            ExifInterface.TAG_FOCAL_LENGTH,
            ExifInterface.TAG_FLASH,
            ExifInterface.TAG_WHITE_BALANCE,
            ExifInterface.TAG_IMAGE_WIDTH,
            ExifInterface.TAG_IMAGE_LENGTH,
            ExifInterface.TAG_PIXEL_X_DIMENSION,
            ExifInterface.TAG_PIXEL_Y_DIMENSION,
        )
    }
}

/**
 * Thrown when a capture could not be published to the shared gallery.
 *
 * An [IOException] because it is a storage failure: callers that already handle I/O failures keep
 * working, and the message names the step that failed (insert, stream, EXIF, un-pend) rather than
 * saying "publish failed".
 */
class MediaStoreWriteException(message: String, cause: Throwable? = null) : IOException(message, cause)

/**
 * The seam [CaptureController] uses to publish, so the controller can be tested without a
 * `ContentResolver` and so a future export target (a different album, an SD card, a share target)
 * is a second implementation rather than a rewrite.
 */
interface GalleryPublisher {

    /**
     * Publishes [source] and returns the new gallery URI.
     *
     * @param onRowInserted called with the row URI as soon as the row exists, before any bytes are
     *   streamed, so a cancelled caller can [abandon] it.
     * @throws MediaStoreWriteException when the copy could not be published. The row is removed
     *   before the exception is thrown.
     */
    fun publish(source: File, capturedAt: Long, onRowInserted: (Uri) -> Unit): Uri

    /**
     * Deletes a row previously reported through [onRowInserted]. Default is a no-op so a test
     * double only has to implement [publish].
     */
    fun abandon(publishedUri: Uri) {
        // Nothing to undo for a publisher that does not create rows.
    }
}

// -----------------------------------------------------------------------------------------------
// PURE NAMING AND PATH RULES - no android.* references, so MediaStoreNamingTest runs on a plain JVM.
// Kept in this file because the rules only make sense next to the writer that applies them.
// -----------------------------------------------------------------------------------------------

/**
 * The naming and path rules for a gallery publish, as pure functions.
 *
 * Why separate from [MediaStoreWriter]: every rule that decides *where a photo lands and what it is
 * called* is decidable from an API level, a timestamp and a sequence number - no device, no
 * `ContentResolver`, no `Environment`. Expressing them as pure functions is what makes them
 * testable in `src/test` without Robolectric, and it is the only part of this file that can be
 * compiled on a plain JVM.
 */
object MediaStoreNaming {

    /** `Environment.DIRECTORY_PICTURES`, duplicated so this object needs no Android class. */
    const val PICTURES_DIRECTORY = "Pictures"

    /** The album this app owns. One album, so a user can find every Sightline photo at once. */
    const val ALBUM_DIRECTORY = "Sightline"

    /** The only suffix this writer produces: the source is always a CameraX JPEG. */
    const val JPEG_SUFFIX = ".jpg"

    /** Inserted before the dedupe counter on the pre-Q path, e.g. `IMG_..._0003-2.jpg`. */
    const val DEDUPE_INFIX = "-"

    /** The first API level that has `RELATIVE_PATH` and `IS_PENDING`. */
    const val MIN_PENDING_API = 29

    /**
     * The album, relative to the top of shared storage.
     *
     * On API 29+ this string is assigned to `MediaStore.Images.Media.RELATIVE_PATH` verbatim. Below
     * 29 the same album is reached by building an absolute path from the external storage root
     * (see [legacyAlbumDirectory]); the location is identical, only the way it is expressed differs,
     * so there is one answer to "where does a Sightline photo live".
     */
    const val RELATIVE_PATH: String = "$PICTURES_DIRECTORY/$ALBUM_DIRECTORY"

    /** The album directory, relative to the top of shared storage, for [apiLevel]. */
    fun relativePathFor(apiLevel: Int): String = RELATIVE_PATH

    /** True when the platform has the `IS_PENDING` protocol, i.e. API 29 and above. */
    fun isPendingSupported(apiLevel: Int): Boolean = apiLevel >= MIN_PENDING_API

    /**
     * True when the publish has to go through the legacy `DATA` column and therefore needs
     * `WRITE_EXTERNAL_STORAGE`. The exact inverse of [isPendingSupported], named separately because
     * it is the permission rule, not the protocol rule.
     */
    fun needsLegacyWritePermission(apiLevel: Int): Boolean = !isPendingSupported(apiLevel)

    /**
     * The file name a published photo gets.
     *
     * Format: `IMG_yyyyMMdd_HHmmss_SSS_<sequence>.jpg`, e.g. `IMG_20261218_091530_412_0001.jpg`.
     *
     *  - **Unique in the same millisecond.** The timestamp alone is not enough: a burst or a
     *    double-tap can land two captures in the same millisecond, and MediaStore would then be the
     *    only thing keeping them apart. [sequence] is appended, so two calls with the same
     *    [capturedAt] never produce the same name.
     *  - **Filesystem-safe.** Only `[A-Za-z0-9_.-]`: no `/` (a path separator would silently write
     *    into a subdirectory or fail), no `:` (illegal on FAT/exFAT SD cards and on Windows when the
     *    album is copied off the phone), and no spaces (they survive on Android but break the name
     *    the moment it reaches a shell, a URL or a Windows folder).
     *  - **[Locale.ROOT] throughout.** The digits and the separators are formatted with `Locale.ROOT`
     *    because the default locale would render the date in Devanagari or Eastern Arabic numerals
     *    on a device set to those locales, producing a name that sorts wrongly and is unreadable to
     *    every other tool.
     *
     * @param capturedAt epoch milliseconds, taken when the shutter ran.
     * @param sequence a per-writer counter; negative values are clamped to 0 rather than producing a
     *   name with a minus sign.
     * @param timeZone the zone the timestamp is rendered in. UTC by default, so the name is a pure
     *   function of [capturedAt]. The real capture instant is carried by EXIF and `DATE_TAKEN`.
     */
    fun buildDisplayName(
        capturedAt: Long,
        sequence: Int,
        timeZone: TimeZone = TimeZone.getTimeZone("UTC"),
    ): String {
        // A formatter per call: SimpleDateFormat is not thread-safe, and two captures can publish
        // concurrently from different coroutines.
        val formatter = SimpleDateFormat(NAME_TIMESTAMP_PATTERN, Locale.ROOT)
        formatter.timeZone = timeZone
        val stamp = formatter.format(Date(capturedAt))
        val ordinal = sequence.coerceAtLeast(0)
        return String.format(Locale.ROOT, "%s%s_%04d%s", NAME_PREFIX, stamp, ordinal, JPEG_SUFFIX)
    }

    /**
     * The album directory for the pre-Q path: `<picturesRoot>/Sightline`.
     *
     * Takes the root as a parameter instead of calling
     * `Environment.getExternalStoragePublicDirectory` so the rule can be checked on a JVM.
     */
    fun legacyAlbumDirectory(picturesRoot: File): File = File(picturesRoot, ALBUM_DIRECTORY)

    /**
     * The absolute path handed to the legacy `DATA` column: `<picturesRoot>/Sightline/<name>`.
     *
     * The separator is always `/` because that is what `DATA` stores, on every device.
     */
    fun legacyDataPath(picturesRoot: File, displayName: String): String =
        legacyAlbumDirectory(picturesRoot).path + "/" + displayName

    /** `IMG_` prefix on every name, so a Sightline photo is identifiable in any file list. */
    private const val NAME_PREFIX = "IMG_"

    /** Millisecond resolution: `yyyyMMdd_HHmmss_SSS`, the smallest stamp `SimpleDateFormat` gives. */
    private const val NAME_TIMESTAMP_PATTERN = "yyyyMMdd_HHmmss_SSS"
}
