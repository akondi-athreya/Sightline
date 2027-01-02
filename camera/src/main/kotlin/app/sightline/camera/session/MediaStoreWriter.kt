package app.sightline.camera.session

import android.Manifest
import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.database.Cursor
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import androidx.exifinterface.media.ExifInterface
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.ArrayList
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.cancellation.CancellationException

/**
 * Publishes a captured JPEG into the shared gallery, with a documented fallback chain.
 *
 * Why this exists: a file in `filesDir/originals` is invisible to every other app on the device.
 * The shutter fires, the toast says "Saved", and the photo is nowhere in the gallery - that is the
 * defect this class closes. [MediaStore] is the only supported way to put an image where the
 * gallery, the share sheet and the user's file manager can see it.
 *
 * ## What changed after the vivo I2203 (Android 14) report
 *
 * The first version of this class treated a metadata problem as a publish failure: if the EXIF
 * segment could not be read, carried over or saved, it threw [MediaStoreWriteException] and the
 * photo never reached the gallery at all. On real hardware that is the wrong trade in the wrong
 * direction - the photo matters, the metadata is a bonus - and it is consistent with the report:
 * a toast, no photo. Three structural fixes follow from that:
 *
 *  1. **EXIF can no longer abort a publish.** The metadata copy is wrapped in its own handler and
 *     reports `exifCopied = false` on any failure, with a warning that names the exception class.
 *     Only the *write* is strict now.
 *  2. **Every step is on one log tag, [TAG].** `adb logcat -s SightlineCapture` shows the whole
 *     story for a single shutter press: attempt number, URI, absolute path, and the outcome of each
 *     step, including which attempt won.
 *  3. **A pending row is always released or deleted.** [MediaStore.Images.Media.IS_PENDING] is
 *     cleared in the success path and the row is deleted in a `finally` block on every other path.
 *     A row left at `IS_PENDING = 1` is invisible to the gallery forever, which is exactly the
 *     symptom the user reported - so it is now structurally impossible to leave one behind.
 *
 * ## The fallback chain
 *
 * The chain is pure data ([PublishPolicy.fallbackChain]) so it can be asserted in a JVM test, and
 * it is run in order:
 *
 *  - **Attempt 1 - [PublishAttempt.MediaStoreInsert]**. API 29+: insert with `IS_PENDING = 1`,
 *    stream the bytes, copy EXIF best-effort, then clear the flag. Below 29: insert with the
 *    `DATA` column and stage the bytes under a dot-prefixed name before renaming them into place.
 *  - **Attempt 2 - [PublishAttempt.DirectFileWithMediaScan]**. Write the JPEG to
 *    `Environment.getExternalStoragePublicDirectory(DIRECTORY_PICTURES)/Sightline` (on API 29+ the
 *    file is created through a MediaStore insert that carries `DATA`, because a plain `File` write
 *    into the public Pictures directory is refused under scoped storage; below 29 it is a direct
 *    `File` write), then call [MediaScannerConnection.scanFile] and wait for the scan callback
 *    before reporting success. vivo's gallery is one of the OEM galleries that indexes on a media
 *    scan rather than by observing MediaStore inserts, which is why this fallback exists at all.
 *  - **Both fail**: the returned [GalleryPublishResult] carries the failure of each attempt, named,
 *    with the second attached as a suppressed exception of the first.
 *
 * ## How to check this worked
 *
 *  - `adb shell ls -l /sdcard/Pictures/Sightline/` - the JPEG should be listed with a non-zero size.
 *  - `adb logcat -s SightlineCapture` - the whole publish, attempt by attempt.
 *  - A success line looks like: `Attempt 1: cleared IS_PENDING on content://media/external/images/media/1234; published (exifCopied=true)`.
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
 *    `android:maxSdkVersion="28"`.
 *
 * Threading: every method blocks on disk or on the content provider and must be called off the
 * main thread. [CaptureController] calls it inside `Dispatchers.IO`. The media-scan wait in attempt
 * 2 is a bounded [CountDownLatch] await on that same IO thread, never on the main thread.
 *
 * @param context any context; the application context is retained, so holding a writer does not
 *   hold an activity.
 * @param apiLevel the API level to write for. Injectable so the pre-Q branch can be exercised
 *   without a pre-Q device; defaults to the running platform.
 * @param timeZone the zone the file name's timestamp is rendered in. UTC by default so a name is
 *   reproducible from `capturedAt` alone; the *authoritative* capture time is the EXIF tag and the
 *   `DATE_TAKEN` column, not the name.
 * @param scanTimeoutSeconds how long attempt 2 waits for the media-scan callback. A scan that does
 *   not call back is not treated as a failure: the bytes are already in `Pictures/Sightline`, and
 *   most galleries index the directory on their next pass.
 */
class MediaStoreWriter(
    context: Context,
    private val apiLevel: Int = Build.VERSION.SDK_INT,
    private val timeZone: TimeZone = TimeZone.getTimeZone("UTC"),
    private val scanTimeoutSeconds: Long = DEFAULT_SCAN_TIMEOUT_SECONDS,
) : GalleryPublisher {

    private val appContext: Context = context.applicationContext ?: context

    /**
     * Makes the display name unique within this writer's lifetime. MediaStore appends its own
     * numeric suffix on collision (Q+), and the legacy paths claim the name on disk, so the sequence
     * only has to cover the same-millisecond case cheaply.
     */
    private val sequence = AtomicInteger(0)

    /**
     * Writes [source] into the gallery and returns what happened, in full.
     *
     * [source] is only read. The caller's private master is never moved, renamed or deleted - that
     * file is what the recipe model replays edits from.
     *
     * This method does not throw for a publish failure: it returns a [GalleryPublishResult] whose
     * `failure` is non-null and whose `attemptFailures` names each attempt that lost. Cancellation
     * of the calling coroutine is the one exception and propagates, after the pending row has been
     * deleted by the `finally` in [attemptMediaStoreInsert].
     *
     * [onRowInserted] is invoked with each row's URI as soon as the row exists and before any bytes
     * are streamed, so a caller that is cancelled mid-publish can delete a row that would otherwise
     * sit in the gallery as a permanently pending, empty image.
     */
    override fun publish(
        source: File,
        capturedAt: Long,
        onRowInserted: (Uri) -> Unit,
    ): GalleryPublishResult {
        // Last line of defence for the permission rule. [CaptureController] asks for the grant
        // before it calls this, but a writer that is driven directly (a test double, a future
        // export path, a caller that forgot) must not attempt a write the platform will refuse: on
        // API 28 the attempt would throw SecurityException inside the insert and the user would be
        // told "publish failed", which names the wrong problem and suggests nothing they can do.
        // Refusing here returns a result that says the storage grant is missing, so the
        // confirmation can say the same thing.
        if (MediaStoreNaming.needsLegacyWritePermission(apiLevel) && !hasLegacyWritePermission()) {
            val refusal = MediaStoreWriteException(LegacyWritePermission.refusalDetail(apiLevel))
            Log.w(
                TAG,
                "Publish skipped for ${source.name}: ${LegacyWritePermission.refusalDetail(apiLevel)}",
            )
            return GalleryPublishResult.storagePermissionRefused(refusal)
        }

        if (!source.isFile) {
            val failure = MediaStoreWriteException(
                "Cannot publish ${source.absolutePath}: the file does not exist or is not a file.",
            )
            Log.w(TAG, failure.message ?: "The captured file is missing; nothing to publish")
            return GalleryPublishResult.invalidSource(failure)
        }
        if (source.length() <= 0L) {
            val failure = MediaStoreWriteException(
                "Cannot publish ${source.name}: the file is empty, so there is no JPEG to publish.",
            )
            Log.w(TAG, failure.message ?: "The captured file is empty; nothing to publish")
            return GalleryPublishResult.invalidSource(failure)
        }

        val displayName = MediaStoreNaming.buildDisplayName(
            capturedAt = capturedAt,
            sequence = sequence.incrementAndGet(),
            timeZone = timeZone,
        )
        val chain = PublishPolicy.fallbackChain(apiLevel)
        Log.i(
            TAG,
            "Publish start: source=${source.absolutePath} (${source.length()} bytes), " +
                "capturedAt=$capturedAt, apiLevel=$apiLevel, displayName=$displayName, " +
                "chain=${chain.joinToString(" -> ") { it.logName }}",
        )

        val attemptFailures = ArrayList<AttemptFailure>(chain.size)
        for (attempt in chain) {
            Log.i(
                TAG,
                "Attempt ${attempt.ordinal + 1} of ${chain.size} (${attempt.logName}): " +
                    "${PublishPolicy.describeAttempt(attempt, apiLevel)}",
            )
            val outcome = try {
                when (attempt) {
                    PublishAttempt.MediaStoreInsert -> attemptMediaStoreInsert(
                        source = source,
                        capturedAt = capturedAt,
                        displayName = displayName,
                        onRowInserted = onRowInserted,
                    )

                    PublishAttempt.DirectFileWithMediaScan -> attemptDirectFileWithMediaScan(
                        source = source,
                        capturedAt = capturedAt,
                        displayName = displayName,
                        onRowInserted = onRowInserted,
                    )

                    PublishAttempt.GalleryOwnFile -> attemptGalleryOwnFile(source, capturedAt, onRowInserted)
                }
            } catch (cancellation: CancellationException) {
                // Structured concurrency: the row is already deleted by the attempt's own
                // finally block, so rethrowing here cannot leave a pending row behind.
                Log.w(TAG, "Attempt ${attempt.ordinal + 1} (${attempt.logName}) was cancelled")
                throw cancellation
            } catch (throwable: Throwable) {
                AttemptOutcome.Failed(
                    throwable = MediaStoreWriteException(
                        "Attempt ${attempt.ordinal + 1} (${attempt.logName}) threw unexpectedly: " +
                            describe(throwable),
                        throwable,
                    ),
                    absolutePath = null,
                )
            }

            when (outcome) {
                is AttemptOutcome.Published -> {
                    Log.i(
                        TAG,
                        "Attempt ${attempt.ordinal + 1} (${attempt.logName}) succeeded: " +
                            "uri=${outcome.uri}, path=${outcome.absolutePath}, " +
                            "exifCopied=${outcome.exifCopied}",
                    )
                    return GalleryPublishResult(
                        uri = outcome.uri,
                        absolutePath = outcome.absolutePath,
                        attempt = attempt,
                        exifCopied = outcome.exifCopied,
                        failure = null,
                        attemptFailures = ArrayList(attemptFailures),
                    )
                }

                is AttemptOutcome.Failed -> {
                    Log.w(
                        TAG,
                        "Attempt ${attempt.ordinal + 1} (${attempt.logName}) failed: " +
                            "${describe(outcome.throwable)} (path=${outcome.absolutePath})",
                        outcome.throwable,
                    )
                    attemptFailures.add(AttemptFailure(attempt = attempt, throwable = outcome.throwable))
                }
            }
        }

        val combined = MediaStoreWriteException(
            "Every publish attempt failed for $displayName. " +
                attemptFailures.joinToString(separator = " | ") { failed ->
                    "${failed.attempt.logName}: ${describe(failed.throwable)}"
                },
            attemptFailures.firstOrNull()?.throwable,
        )
        for (extra in attemptFailures.drop(1)) {
            combined.addSuppressed(extra.throwable)
        }
        Log.e(TAG, "Publish failed for $displayName after ${attemptFailures.size} attempts: ${combined.message}")
        return GalleryPublishResult(
            uri = null,
            absolutePath = null,
            attempt = null,
            exifCopied = false,
            failure = combined,
            attemptFailures = ArrayList(attemptFailures),
        )
    }

    /**
     * Whether `WRITE_EXTERNAL_STORAGE` is held right now.
     *
     * Only meaningful on the legacy levels; on API 29+ the permission is declared with
     * `maxSdkVersion="28"`, so the probe answers "denied" on every modern device and consulting it
     * there would produce a permanent false refusal. Callers must gate on
     * [MediaStoreNaming.needsLegacyWritePermission] first, as [publish] does.
     */
    private fun hasLegacyWritePermission(): Boolean = ContextCompat.checkSelfPermission(
        appContext,
        Manifest.permission.WRITE_EXTERNAL_STORAGE,
    ) == PackageManager.PERMISSION_GRANTED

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
    // Attempt 1 : MediaStore insert (+ IS_PENDING on API 29+)
    // ---------------------------------------------------------------------------------------

    private fun attemptMediaStoreInsert(
        source: File,
        capturedAt: Long,
        displayName: String,
        onRowInserted: (Uri) -> Unit,
    ): AttemptOutcome = if (MediaStoreNaming.isPendingSupported(apiLevel)) {
        attemptMediaStoreInsertWithPendingFlag(source, capturedAt, displayName, onRowInserted)
    } else {
        attemptMediaStoreInsertWithDataColumn(source, capturedAt, displayName, onRowInserted)
    }

    /**
     * API 29+: insert `IS_PENDING = 1`, stream, copy EXIF best-effort, clear the flag.
     *
     * The `finally` block is the single most important line in this file. [released] is set only
     * after `IS_PENDING = 0` has been accepted by the provider, so *every* other exit - a throw, an
     * unexpected error, a cancellation - deletes the row instead. A row left at `IS_PENDING = 1` is
     * invisible to the gallery forever and cannot be recovered by the user, which is exactly the
     * "shutter fired, no photo" report this change fixes.
     */
    @RequiresApi(Build.VERSION_CODES.Q)
    private fun attemptMediaStoreInsertWithPendingFlag(
        source: File,
        capturedAt: Long,
        displayName: String,
        onRowInserted: (Uri) -> Unit,
    ): AttemptOutcome {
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
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (throwable: Throwable) {
            return AttemptOutcome.Failed(
                MediaStoreWriteException(
                    "Attempt 1 could not insert a pending gallery row for $displayName: " +
                        describe(throwable),
                    throwable,
                ),
                absolutePath = null,
            )
        } ?: return AttemptOutcome.Failed(
            MediaStoreWriteException(
                "Attempt 1: MediaStore refused to insert a pending row for $displayName in " +
                    "${MediaStoreNaming.relativePathFor(apiLevel)}; the volume may be unavailable.",
            ),
            absolutePath = null,
        )

        Log.i(TAG, "Attempt 1: inserted pending row $uri for $displayName")

        var released = false
        try {
            // Reported from inside the try so a throwing callback cannot escape past the finally
            // below: the row would then stay at IS_PENDING = 1, invisible to the gallery forever.
            onRowInserted(uri)
            streamInto(resolver, uri, source)
            Log.i(TAG, "Attempt 1: streamed ${source.length()} bytes into $uri")
            val exifCopied = copyExifThroughDescriptorOrWarn(source, resolver, uri)
            clearPendingFlag(resolver, uri)
            released = true
            Log.i(TAG, "Attempt 1: cleared IS_PENDING on $uri; published (exifCopied=$exifCopied)")
            return AttemptOutcome.Published(uri = uri, absolutePath = null, exifCopied = exifCopied)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (throwable: Throwable) {
            return AttemptOutcome.Failed(
                MediaStoreWriteException(
                    "Attempt 1 could not publish $displayName to the gallery: ${describe(throwable)}",
                    throwable,
                ),
                absolutePath = null,
            )
        } finally {
            if (!released) {
                Log.w(
                    TAG,
                    "Attempt 1: releasing the pending row $uri so no invisible row is left behind " +
                        "(IS_PENDING was never cleared)",
                )
                deleteRowQuietly(resolver, uri)
            }
        }
    }

    /**
     * API 26-28: insert with the `DATA` column and write the bytes to that path.
     *
     * There is no `IS_PENDING` below Q, so nothing hides a half-written file: the bytes go to a
     * dot-prefixed sibling and are renamed into place, so a reader listing the album never sees a
     * partial JPEG under its final name. The `finally` block removes both the row and the file when
     * the attempt does not complete, which is the pre-Q equivalent of releasing the pending flag.
     */
    @Suppress("DEPRECATION")
    private fun attemptMediaStoreInsertWithDataColumn(
        source: File,
        capturedAt: Long,
        displayName: String,
        onRowInserted: (Uri) -> Unit,
    ): AttemptOutcome {
        val resolver = appContext.contentResolver
        val picturesRoot = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES)
        val album = MediaStoreNaming.legacyAlbumDirectory(picturesRoot)

        if (!album.isDirectory && !album.mkdirs() && !album.isDirectory) {
            return AttemptOutcome.Failed(
                MediaStoreWriteException(
                    "Attempt 1 could not create the gallery album at ${album.absolutePath}. " +
                        "Below API 29 this needs WRITE_EXTERNAL_STORAGE.",
                ),
                absolutePath = null,
            )
        }

        val destination = try {
            claimLegacyFile(album, displayName)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (throwable: Throwable) {
            return AttemptOutcome.Failed(
                MediaStoreWriteException(
                    "Attempt 1 could not claim a gallery file name in ${album.absolutePath}: " +
                        describe(throwable),
                    throwable,
                ),
                absolutePath = null,
            )
        }

        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, destination.name)
            put(MediaStore.Images.Media.MIME_TYPE, MIME_TYPE_JPEG)
            put(MediaStore.Images.Media.DATA, destination.absolutePath)
            put(MediaStore.Images.Media.DATE_TAKEN, capturedAt)
            put(MediaStore.Images.Media.DATE_ADDED, capturedAt / MILLIS_PER_SECOND)
        }

        val uri = try {
            resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
        } catch (cancellation: CancellationException) {
            deleteQuietly(destination)
            throw cancellation
        } catch (throwable: Throwable) {
            deleteQuietly(destination)
            return AttemptOutcome.Failed(
                MediaStoreWriteException(
                    "Attempt 1 could not insert a gallery row for ${destination.absolutePath}: " +
                        describe(throwable),
                    throwable,
                ),
                absolutePath = null,
            )
        } ?: run {
            deleteQuietly(destination)
            return AttemptOutcome.Failed(
                MediaStoreWriteException(
                    "Attempt 1: MediaStore refused to insert a row for ${destination.absolutePath}; " +
                        "the external volume may be unavailable.",
                ),
                absolutePath = null,
            )
        }

        Log.i(TAG, "Attempt 1: inserted legacy row $uri for ${destination.absolutePath}")

        var published = false
        try {
            // Inside the try for the same reason as the pending branch: the finally below is what
            // removes the row and the file when this attempt does not complete.
            onRowInserted(uri)
            val staging = File(album, STAGING_PREFIX + destination.name)
            val exifCopied: Boolean
            try {
                staging.outputStream().use { output ->
                    source.inputStream().use { input -> copyChunked(input, output) }
                }
                Log.i(TAG, "Attempt 1: staged ${staging.absolutePath}")
                // Read from the private master, never from the staging copy: the master is the file
                // that carries CameraX's EXIF, and it is not being rewritten here.
                exifCopied = copyExifThroughFileOrWarn(source, staging)
                if (!staging.renameTo(destination)) {
                    throw MediaStoreWriteException(
                        "Attempt 1 could not move the finished JPEG into place at " +
                            "${destination.absolutePath}.",
                    )
                }
            } catch (throwable: Throwable) {
                deleteQuietly(staging)
                throw throwable
            }
            published = true
            Log.i(
                TAG,
                "Attempt 1: wrote ${destination.absolutePath}; published (exifCopied=$exifCopied)",
            )
            return AttemptOutcome.Published(
                uri = uri,
                absolutePath = destination.absolutePath,
                exifCopied = exifCopied,
            )
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (throwable: Throwable) {
            return AttemptOutcome.Failed(
                MediaStoreWriteException(
                    "Attempt 1 could not publish $displayName to ${album.absolutePath}: " +
                        describe(throwable),
                    throwable,
                ),
                absolutePath = destination.absolutePath,
            )
        } finally {
            if (!published) {
                Log.w(TAG, "Attempt 1: removing the legacy row $uri and ${destination.absolutePath}")
                deleteRowQuietly(resolver, uri)
                deleteQuietly(destination)
            }
        }
    }

    // ---------------------------------------------------------------------------------------
    // Attempt 2 : direct file write + MediaScannerConnection
    // ---------------------------------------------------------------------------------------

    /**
     * Attempt 2: put the bytes in `Pictures/Sightline` without the `IS_PENDING` protocol, then ask
     * the media scanner to index the file, and wait for it to call back.
     *
     * Why this exists: some OEM galleries (vivo's among them) index on a media scan rather than by
     * observing MediaStore inserts, and some OEM providers refuse the `openFileDescriptor(uri, "rw")`
     * + `saveAttributes()` sequence on a pending row. Both failure modes are invisible from the
     * app's side except as "no photo in the gallery", so the fallback is a plain file in the public
     * album plus an explicit scan.
     *
     * On API 29+ the file is created through a MediaStore insert that carries `DATA`, because a
     * plain `File` write into the public Pictures directory is refused under scoped storage. Below
     * 29 it is a direct `File` write, which is what `WRITE_EXTERNAL_STORAGE` buys.
     *
     * A scan that does not call back within [scanTimeoutSeconds] is logged and *not* treated as a
     * failure: the bytes are already in the public album, so the photo is not lost.
     */
    @Suppress("DEPRECATION")
    private fun attemptDirectFileWithMediaScan(
        source: File,
        capturedAt: Long,
        displayName: String,
        onRowInserted: (Uri) -> Unit,
    ): AttemptOutcome {
        val resolver = appContext.contentResolver
        val picturesRoot = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES)
        val album = MediaStoreNaming.legacyAlbumDirectory(picturesRoot)

        if (!album.isDirectory && !album.mkdirs() && !album.isDirectory) {
            return AttemptOutcome.Failed(
                MediaStoreWriteException(
                    "Attempt 2 could not create ${album.absolutePath}; on API 29+ the public " +
                        "Pictures directory is only writable through MediaStore, and below 29 this " +
                        "needs WRITE_EXTERNAL_STORAGE.",
                ),
                absolutePath = null,
            )
        }

        val pendingSupport = MediaStoreNaming.isPendingSupported(apiLevel)
        val destination = if (pendingSupport) {
            chooseLegacyPath(album, displayName)
        } else {
            try {
                claimLegacyFile(album, displayName)
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (throwable: Throwable) {
                return AttemptOutcome.Failed(
                    MediaStoreWriteException(
                        "Attempt 2 could not create a file in ${album.absolutePath}: " +
                            describe(throwable),
                        throwable,
                    ),
                    absolutePath = null,
                )
            }
        }
        Log.i(TAG, "Attempt 2: target ${destination.absolutePath} (directFileWrite=${!pendingSupport})")

        var row: Uri? = null
        var published = false
        try {
            val exifCopied: Boolean
            var actualPath = destination.absolutePath
            if (pendingSupport) {
                val insertedRow = insertRowWithDataColumn(resolver, destination, capturedAt)
                row = insertedRow
                Log.i(TAG, "Attempt 2: inserted row $insertedRow for ${destination.absolutePath}")
                onRowInserted(insertedRow)
                streamInto(resolver, insertedRow, source)
                Log.i(TAG, "Attempt 2: streamed ${source.length()} bytes into $insertedRow")
                exifCopied = copyExifThroughDescriptorOrWarn(source, resolver, insertedRow)
                // MediaStore is free to place the bytes somewhere other than the requested DATA
                // path, so ask where they actually landed instead of assuming.
                actualPath = queryDataPath(resolver, insertedRow) ?: destination.absolutePath
                Log.i(TAG, "Attempt 2: bytes are at $actualPath")
            } else {
                source.inputStream().use { input ->
                    destination.outputStream().use { output -> copyChunked(input, output) }
                }
                exifCopied = copyExifThroughFileOrWarn(source, destination)
                Log.i(TAG, "Attempt 2: wrote ${destination.absolutePath}")
            }

            val scanned = scanAndAwait(actualPath)
            published = true
            Log.i(
                TAG,
                "Attempt 2: published at $actualPath (scannedUri=$scanned, exifCopied=$exifCopied)",
            )
            return AttemptOutcome.Published(
                uri = scanned ?: row,
                absolutePath = actualPath,
                exifCopied = exifCopied,
            )
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (throwable: Throwable) {
            return AttemptOutcome.Failed(
                MediaStoreWriteException(
                    "Attempt 2 could not write ${destination.absolutePath}: ${describe(throwable)}",
                    throwable,
                ),
                absolutePath = destination.absolutePath,
            )
        } finally {
            if (!published) {
                Log.w(
                    TAG,
                    "Attempt 2: removing the partial output (row=$row, path=${destination.absolutePath})",
                )
                row?.let { deleteRowQuietly(resolver, it) }
                deleteQuietly(destination)
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun insertRowWithDataColumn(
        resolver: ContentResolver,
        destination: File,
        capturedAt: Long,
    ): Uri {
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, destination.name)
            put(MediaStore.Images.Media.MIME_TYPE, MIME_TYPE_JPEG)
            put(MediaStore.Images.Media.DATA, destination.absolutePath)
            put(MediaStore.Images.Media.RELATIVE_PATH, MediaStoreNaming.relativePathFor(apiLevel))
            put(MediaStore.Images.Media.DATE_TAKEN, capturedAt)
            put(MediaStore.Images.Media.DATE_ADDED, capturedAt / MILLIS_PER_SECOND)
        }
        return try {
            resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (throwable: Throwable) {
            throw MediaStoreWriteException(
                "Attempt 2 could not insert a row for ${destination.absolutePath}: " +
                    describe(throwable),
                throwable,
            )
        } ?: throw MediaStoreWriteException(
            "Attempt 2: MediaStore refused to insert a row for ${destination.absolutePath}.",
        )
    }

    @Suppress("DEPRECATION")
    private fun queryDataPath(resolver: ContentResolver, uri: Uri): String? = try {
        resolver.query(uri, arrayOf(MediaStore.Images.Media.DATA), null, null, null)?.use { cursor: Cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        }
    } catch (cancellation: CancellationException) {
        throw cancellation
    } catch (throwable: Throwable) {
        Log.w(TAG, "Could not read the DATA column of $uri: ${describe(throwable)}")
        null
    }

    /**
     * Asks the media scanner to index [path] and blocks until it calls back or the timeout expires.
     *
     * The callback arrives on a scanner-owned thread, so the result is published through an
     * [AtomicReference] rather than a captured local. A timeout returns null instead of throwing:
     * the JPEG is already in the public album, and treating "the scanner was slow" as a publish
     * failure would throw away a photo that the user can already see in a file manager.
     */
    private fun scanAndAwait(path: String): Uri? {
        val latch = CountDownLatch(1)
        val scanned = AtomicReference<Uri?>(null)
        val listener = MediaScannerConnection.OnScanCompletedListener { _, uri ->
            scanned.set(uri)
            latch.countDown()
        }
        try {
            MediaScannerConnection.scanFile(
                appContext,
                arrayOf(path),
                arrayOf(MIME_TYPE_JPEG),
                listener,
            )
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (throwable: Throwable) {
            Log.w(TAG, "Attempt 2: the media scan of $path could not be started: ${describe(throwable)}")
            return null
        }

        val completed = try {
            latch.await(scanTimeoutSeconds, TimeUnit.SECONDS)
        } catch (interrupted: InterruptedException) {
            // Restore the flag rather than swallowing it: the IO thread that called this must not
            // silently lose an interrupt. Logged because the interrupt is the reason we stopped.
            Thread.currentThread().interrupt()
            Log.w(TAG, "Attempt 2: the media scan of $path was interrupted; not waiting further", interrupted)
            false
        }
        if (!completed) {
            Log.w(
                TAG,
                "Attempt 2: the media scan of $path did not call back within " +
                    "${scanTimeoutSeconds}s; the file is on disk and the gallery may index it later",
            )
            return null
        }
        val uri = scanned.get()
        Log.i(TAG, "Attempt 2: media scan of $path completed, uri=$uri")
        return uri
    }

    // ---------------------------------------------------------------------------------------
    // Byte and metadata transfer
    // ---------------------------------------------------------------------------------------

    /**
     * Attempt 3, only below API 29: no path at all. The gallery makes a file in `Pictures` and the
     * bytes go through it, so it works where this app can't write shared storage itself. That happens
     * when the storage grant came while the app was running and Android has not remounted it yet.
     */
    @Suppress("DEPRECATION")
    private fun attemptGalleryOwnFile(source: File, capturedAt: Long, onRowInserted: (Uri) -> Unit): AttemptOutcome {
        val resolver = appContext.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.MIME_TYPE, MIME_TYPE_JPEG)
            put(MediaStore.Images.Media.DATE_TAKEN, capturedAt)
            put(MediaStore.Images.Media.DATE_ADDED, capturedAt / MILLIS_PER_SECOND)
        }
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            ?: return AttemptOutcome.Failed(MediaStoreWriteException("Attempt 3: MediaStore made no row."), absolutePath = null)
        var published = false
        try {
            onRowInserted(uri)
            // The whole file goes over, so its EXIF does too.
            streamInto(resolver, uri, source)
            published = true
            return AttemptOutcome.Published(uri = uri, absolutePath = queryDataPath(resolver, uri), exifCopied = true)
        } finally {
            if (!published) deleteRowQuietly(resolver, uri)
        }
    }

    private fun streamInto(resolver: ContentResolver, uri: Uri, source: File) {
        val output = try {
            resolver.openOutputStream(uri)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (throwable: Throwable) {
            throw MediaStoreWriteException(
                "Could not open an output stream for $uri: ${describe(throwable)}",
                throwable,
            )
        } ?: throw MediaStoreWriteException("MediaStore returned no output stream for $uri.")

        output.use { out -> source.inputStream().use { input -> copyChunked(input, out) } }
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
     * cleared so the metadata is in place before any other app can read the photo - but a failure
     * here is a warning, not a publish failure (see [copyExifThroughDescriptorOrWarn]).
     *
     * @return true when at least one tag was carried over and saved, false when the source carried
     *   none of the tags this app reads.
     */
    private fun copyExifThroughDescriptor(source: File, resolver: ContentResolver, uri: Uri): Boolean {
        val sourceExif = openSourceExif(source)
        val descriptor = try {
            resolver.openFileDescriptor(uri, "rw")
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (throwable: Throwable) {
            throw MediaStoreWriteException(
                "Could not open $uri for EXIF writing: ${describe(throwable)}",
                throwable,
            )
        } ?: throw MediaStoreWriteException("MediaStore returned no file descriptor for $uri.")

        return descriptor.use { parcel ->
            val destinationExif = try {
                ExifInterface(parcel.fileDescriptor)
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (throwable: Throwable) {
                throw MediaStoreWriteException(
                    "Could not read the destination EXIF segment of $uri: ${describe(throwable)}",
                    throwable,
                )
            }
            transferExif(sourceExif, destinationExif, source, uri.toString())
        }
    }

    private fun copyExifThroughFile(source: File, destination: File): Boolean {
        val sourceExif = openSourceExif(source)
        val destinationExif = try {
            ExifInterface(destination.absolutePath)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (throwable: Throwable) {
            throw MediaStoreWriteException(
                "Could not read the destination EXIF segment of ${destination.absolutePath}: " +
                    describe(throwable),
                throwable,
            )
        }
        return transferExif(sourceExif, destinationExif, source, destination.absolutePath)
    }

    /**
     * The descriptor variant, with EXIF failure demoted to a warning.
     *
     * This is the change that makes the vivo report go away. The previous version let any EXIF
     * problem (zero tags, an unreadable source, a refused `saveAttributes`) throw, which aborted the
     * publish and left the photo in app-private storage - so a metadata quirk cost the user the
     * photograph. A missing tag is now classified by [PublishPolicy.classifyExifOutcome] as a
     * [PublishSeverity.WARNING]: logged with the exception class, reported as `exifCopied = false`,
     * and the publish continues.
     *
     * @return true when the metadata was carried over, false when it was skipped.
     */
    private fun copyExifThroughDescriptorOrWarn(
        source: File,
        resolver: ContentResolver,
        uri: Uri,
    ): Boolean = try {
        val copied = copyExifThroughDescriptor(source, resolver, uri)
        if (copied) {
            Log.i(TAG, "EXIF copied onto $uri")
        }
        copied
    } catch (cancellation: CancellationException) {
        throw cancellation
    } catch (throwable: Throwable) {
        logExifWarning(throwable, uri.toString())
        false
    }

    private fun copyExifThroughFileOrWarn(source: File, destination: File): Boolean = try {
        val copied = copyExifThroughFile(source, destination)
        if (copied) {
            Log.i(TAG, "EXIF copied onto ${destination.absolutePath}")
        }
        copied
    } catch (cancellation: CancellationException) {
        throw cancellation
    } catch (throwable: Throwable) {
        logExifWarning(throwable, destination.absolutePath)
        false
    }

    /**
     * Logs an EXIF failure at the severity the policy assigns to it.
     *
     * The exception class is logged explicitly because that is the one thing a logcat reader needs
     * to tell "this device's provider refuses `saveAttributes`" (a `SecurityException` or
     * `UnsupportedOperationException`) from "the captured file had no EXIF at all" (`IOException`).
     */
    private fun logExifWarning(throwable: Throwable, destinationDescription: String) {
        val severity = PublishPolicy.classifyExifOutcome(threw = true)
        Log.w(
            TAG,
            "EXIF copy onto $destinationDescription failed with ${throwable.javaClass.name} " +
                "(severity=$severity, photo still published): ${describe(throwable)}",
            throwable,
        )
    }

    private fun openSourceExif(source: File): ExifInterface = try {
        ExifInterface(source.absolutePath)
    } catch (cancellation: CancellationException) {
        throw cancellation
    } catch (throwable: Throwable) {
        throw MediaStoreWriteException(
            "Could not read the EXIF of the captured file ${source.name}: ${describe(throwable)}",
            throwable,
        )
    }

    /**
     * Copies the tags the app actually consumes. Values are copied as their original EXIF strings,
     * so a rational such as `1/125` is preserved exactly rather than round-tripped through a double.
     *
     * Every value is read before anything is written: an `ExifInterface` reads its segments lazily,
     * so a read issued after `saveAttributes` could come from a segment that had just been
     * rewritten. Reading the whole set first also means a half-copied tag set is never committed.
     *
     * @return false when the source carried none of [COPIED_EXIF_TAGS]. That is a warning, not a
     *   failure: a photo without specs is still the user's photo.
     */
    private fun transferExif(
        sourceExif: ExifInterface,
        destinationExif: ExifInterface,
        source: File,
        destinationDescription: String,
    ): Boolean {
        val copied = ArrayList<Pair<String, String>>(COPIED_EXIF_TAGS.size)
        for (tag in COPIED_EXIF_TAGS) {
            val value = try {
                sourceExif.getAttribute(tag)
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (throwable: Throwable) {
                throw MediaStoreWriteException(
                    "Could not read EXIF tag $tag from ${source.name}: ${describe(throwable)}",
                    throwable,
                )
            } ?: continue
            copied.add(tag to value)
        }
        if (copied.isEmpty()) {
            Log.w(
                TAG,
                "The captured JPEG ${source.name} carried none of the EXIF tags this app reads; " +
                    "$destinationDescription will be metadata-free (severity=" +
                    "${PublishPolicy.classifyExifOutcome(threw = true)}, publish continues)",
            )
            return false
        }
        for ((tag, value) in copied) {
            destinationExif.setAttribute(tag, value)
        }
        try {
            destinationExif.saveAttributes()
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (throwable: Throwable) {
            throw MediaStoreWriteException(
                "Could not write the copied EXIF to $destinationDescription: ${describe(throwable)}",
                throwable,
            )
        }
        return true
    }

    // ---------------------------------------------------------------------------------------
    // Naming helpers
    // ---------------------------------------------------------------------------------------

    private fun clearPendingFlag(resolver: ContentResolver, uri: Uri) {
        val published = ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, NOT_PENDING) }
        val updated = try {
            resolver.update(uri, published, null, null)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (throwable: Throwable) {
            throw MediaStoreWriteException(
                "Could not clear IS_PENDING on $uri; the photo would stay invisible: " +
                    describe(throwable),
                throwable,
            )
        }
        if (updated == 0) {
            throw MediaStoreWriteException(
                "The gallery row $uri disappeared before IS_PENDING could be cleared.",
            )
        }
    }

    /**
     * Claims [displayName] inside [album] with `createNewFile`, which is atomic on the filesystem,
     * and falls back to numbered names if the name is already taken.
     */
    private fun claimLegacyFile(album: File, displayName: String): File {
        val base = displayName.removeSuffix(MediaStoreNaming.JPEG_SUFFIX)
        repeat(MAX_NAME_ATTEMPTS) { attempt ->
            val candidate = File(
                album,
                if (attempt == 0) {
                    displayName
                } else {
                    "$base${MediaStoreNaming.DEDUPE_INFIX}$attempt${MediaStoreNaming.JPEG_SUFFIX}"
                },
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

    /**
     * Picks a path for [displayName] inside [album] *without* creating it.
     *
     * Used on API 29+, where the file is created by MediaStore from the `DATA` column: pre-creating
     * it would make MediaStore see a zero-byte file already sitting at the destination. The check is
     * a plain `exists()` rather than an atomic claim, which is acceptable here because MediaStore
     * de-duplicates the name itself on this path.
     */
    private fun chooseLegacyPath(album: File, displayName: String): File {
        val base = displayName.removeSuffix(MediaStoreNaming.JPEG_SUFFIX)
        repeat(MAX_NAME_ATTEMPTS) { attempt ->
            val candidate = File(
                album,
                if (attempt == 0) {
                    displayName
                } else {
                    "$base${MediaStoreNaming.DEDUPE_INFIX}$attempt${MediaStoreNaming.JPEG_SUFFIX}"
                },
            )
            if (!candidate.exists()) return candidate
        }
        return File(album, displayName)
    }

    // ---------------------------------------------------------------------------------------
    // Cleanup helpers
    // ---------------------------------------------------------------------------------------

    private fun deleteRowQuietly(resolver: ContentResolver, uri: Uri) {
        try {
            val deleted = resolver.delete(uri, null, null)
            if (deleted == 0) {
                Log.w(TAG, "No gallery row was deleted for $uri; it may already be gone")
            } else {
                Log.i(TAG, "Deleted gallery row $uri")
            }
        } catch (throwable: Throwable) {
            // Cleanup runs from a `finally` block, so nothing may propagate from here: a throw would
            // replace the attempt's own result. Logged, and left to MediaStore's own cleanup.
            Log.w(TAG, "Could not delete the gallery row $uri", throwable)
        }
    }

    private fun deleteQuietly(file: File) {
        try {
            if (file.exists() && !file.delete()) {
                Log.w(TAG, "Could not delete ${file.absolutePath}")
            }
        } catch (security: SecurityException) {
            Log.w(TAG, "Could not delete ${file.absolutePath}", security)
        }
    }

    private fun describe(throwable: Throwable): String =
        throwable.message ?: throwable::class.java.simpleName

    /** What one attempt produced. Never both. */
    private sealed class AttemptOutcome {

        /**
         * @param uri the row or scanned URI, null when only a file path is known (a scan that did
         *   not call back in time).
         * @param absolutePath the path the bytes landed at, null when only a MediaStore URI is known.
         */
        data class Published(
            val uri: Uri?,
            val absolutePath: String?,
            val exifCopied: Boolean,
        ) : AttemptOutcome()

        data class Failed(
            val throwable: Throwable,
            val absolutePath: String?,
        ) : AttemptOutcome()
    }

    private companion object {
        /**
         * One tag for the whole capture-and-publish story, so a single
         * `adb logcat -s SightlineCapture` shows the shutter, both attempts and the outcome.
         * [CaptureController] logs under the same tag for the same reason.
         */
        const val TAG = "SightlineCapture"
        const val MIME_TYPE_JPEG = "image/jpeg"
        const val PENDING = 1
        const val NOT_PENDING = 0
        const val MILLIS_PER_SECOND = 1_000L
        const val MAX_NAME_ATTEMPTS = 8

        /** How long attempt 2 waits for `MediaScannerConnection` to call back. */
        const val DEFAULT_SCAN_TIMEOUT_SECONDS = 10L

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
 * Thrown when a capture could not be published to the shared gallery, or when one step of a
 * publish failed and a later attempt had to cover for it.
 *
 * An [IOException] because it is a storage failure: callers that already handle I/O failures keep
 * working, and the message names the step that failed (insert, stream, EXIF, un-pend, scan) rather
 * than saying "publish failed". Note that an EXIF problem is *not* thrown from [MediaStoreWriter]
 * any more - it is a logged warning carried as `exifCopied = false` on [GalleryPublishResult].
 */
class MediaStoreWriteException(message: String, cause: Throwable? = null) : IOException(message, cause)

/** One attempt that lost, kept so the next failure explains itself. */
data class AttemptFailure(
    val attempt: PublishAttempt,
    val throwable: Throwable,
)

/**
 * Everything the caller needs to say something truthful about a publish.
 *
 * Why this is a value and not a thrown exception: a capture can be saved and still not be in the
 * gallery, can be in the gallery with incomplete metadata, or can be in neither place. Those are
 * three different things to tell the user, and a boolean "did it work" cannot distinguish them. The
 * per-attempt failures are kept because "both attempts failed" is useless in a bug report without
 * the two reasons.
 *
 * @param uri the `content://` URI of the published row, or null when only a file path is known.
 * @param absolutePath the path the bytes landed at, when one is known. Set on the fallback path even
 *   when the media scan did not call back, because the file is still there and still the user's.
 * @param attempt which attempt succeeded, or null when every attempt failed.
 * @param exifCopied whether the metadata was carried over. False is a warning, never a failure.
 * @param failure the combined failure when nothing was published, null on success.
 * @param attemptFailures each attempt that lost, in the order they ran.
 * @param storagePermissionRefused true when the publish was skipped because the storage grant an
 *   API 28 device needs was not held. Kept as its own flag rather than folded into [failure]
 *   because it changes what the user is told: "publish failed" is a dead end, "allow storage
 *   access" is something they can do.
 */
data class GalleryPublishResult(
    val uri: Uri?,
    val absolutePath: String?,
    val attempt: PublishAttempt?,
    val exifCopied: Boolean,
    val failure: Throwable?,
    val attemptFailures: List<AttemptFailure>,
    val storagePermissionRefused: Boolean = false,
) {

    /** True when the photo reached the gallery, by either route. */
    val succeeded: Boolean get() = attempt != null

    /** What the confirmation should say. See [PublishPolicy.confirmationFor]. */
    val confirmation: CaptureConfirmation
        get() = PublishPolicy.confirmationFor(
            published = succeeded,
            exifCopied = exifCopied,
            storagePermissionRefused = storagePermissionRefused,
        )

    /** One line for the log, so a single grep answers "what happened to this shot". */
    fun summary(): String = if (succeeded) {
        "published via ${attempt?.logName}: uri=$uri, path=$absolutePath, exifCopied=$exifCopied"
    } else {
        "not published: " + attemptFailures.joinToString(separator = " | ") { failed ->
            "${failed.attempt.logName}: ${failed.throwable.javaClass.name}: ${failed.throwable.message}"
        }
    }

    companion object {

        /** The source file was missing or empty: no attempt was made, so there is nothing to name. */
        fun invalidSource(failure: Throwable): GalleryPublishResult = GalleryPublishResult(
            uri = null,
            absolutePath = null,
            attempt = null,
            exifCopied = false,
            failure = failure,
            attemptFailures = emptyList(),
        )

        /**
         * No attempt was made because the storage grant an API 28 device needs is not held.
         *
         * Distinct from [invalidSource] only in the flag it sets, but that flag is the difference
         * between telling the user their photo is stuck and telling them how to unstick it.
         */
        fun storagePermissionRefused(failure: Throwable): GalleryPublishResult =
            GalleryPublishResult(
                uri = null,
                absolutePath = null,
                attempt = null,
                exifCopied = false,
                failure = failure,
                attemptFailures = emptyList(),
                storagePermissionRefused = true,
            )
    }
}

/**
 * The seam [CaptureController] uses to publish, so the controller can be tested without a
 * `ContentResolver` and so a future export target (a different album, an SD card, a share target)
 * is a second implementation rather than a rewrite.
 */
interface GalleryPublisher {

    /**
     * Publishes [source] and reports where it landed and why it did not.
     *
     * Never throws for a publish failure - the result carries it. Cancellation propagates.
     *
     * @param onRowInserted called with each row URI as soon as the row exists, before any bytes are
     *   streamed, so a cancelled caller can [abandon] it.
     */
    fun publish(source: File, capturedAt: Long, onRowInserted: (Uri) -> Unit): GalleryPublishResult

    /**
     * Deletes a row previously reported through [onRowInserted]. Default is a no-op so a test
     * double only has to implement [publish].
     */
    fun abandon(publishedUri: Uri) {
        // Nothing to undo for a publisher that does not create rows.
    }
}

// -----------------------------------------------------------------------------------------------
// PURE NAMING, PATH AND PUBLISH POLICY RULES - no android.* references, so MediaStoreNamingTest
// runs on a plain JVM. Kept in this file because the rules only make sense next to the writer that
// applies them.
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

/**
 * One step of the publish fallback chain, in the order it is tried.
 *
 * Why an enum and not a lambda list: the chain is a *policy*, and policy that can be asserted
 * without a device is policy that cannot silently regress. The writer executes
 * [PublishPolicy.fallbackChain] in order, so the order asserted in `MediaStoreNamingTest` is
 * literally the order the device runs.
 */
enum class PublishAttempt(val logName: String) {

    /**
     * Attempt 1: a MediaStore row with the pending protocol on API 29+ (insert pending, stream,
     * copy EXIF, clear the flag), or a `DATA`-column row plus a staged file write below 29.
     */
    MediaStoreInsert("attempt1:mediastore-insert"),

    /**
     * Attempt 2: a plain file in `Pictures/Sightline` followed by
     * `MediaScannerConnection.scanFile`, waited on before success is reported. Reaches galleries
     * that index on a media scan instead of observing MediaStore inserts.
     */
    DirectFileWithMediaScan("attempt2:direct-file+media-scan"),

    /** Attempt 3, below API 29 only: the gallery makes the file itself. */
    GalleryOwnFile("attempt3:gallery-own-file"),
}

/**
 * How bad a step failure is.
 *
 * The whole vivo fix is one line of policy: an EXIF problem is a [WARNING], a write problem is
 * [FATAL]. Encoding that as a decision function means the rule is checked by a test instead of
 * being a comment somebody can contradict later.
 */
enum class PublishSeverity {

    /** The step completed; nothing to report. */
    OK,

    /** The step failed but the photo can still be published. Logged, never thrown. */
    WARNING,

    /** The step failed and this publish cannot continue. Thrown or turned into a result failure. */
    FATAL,
}

/**
 * What the confirmation to the user should say.
 *
 * Three states, because "did the photo land" has three answers a user cares about, and the old
 * single boolean produced the misleading "Saved" toast that started this bug report.
 */
enum class CaptureConfirmation(val message: String) {

    /** The photo is in the gallery with its metadata. */
    SavedToGallery("Saved to gallery"),

    /** The photo is in the gallery but its EXIF could not be carried over. */
    SavedToGalleryMetadataIncomplete("Saved to gallery, metadata incomplete"),

    /** The photo exists in app storage only; the gallery has nothing. */
    SavedToAppOnly("Saved to app only"),

    /**
     * The photo exists in app storage only *and* the user can fix it.
     *
     * The gallery publish on Android 9 needs `WRITE_EXTERNAL_STORAGE`, and a refusal is not a
     * publish failure the user has to live with: it is a settings change they can make. Wording it
     * as "publish failed" would send them looking for a bug instead of a switch.
     */
    SavedToAppOnlyStoragePermissionRefused(LegacyWritePermission.refusalMessage()),
}

/**
 * The publish policy: which attempts run, in what order, and how severe each kind of failure is.
 *
 * Everything here is a pure function of its arguments, so `MediaStoreNamingTest` can assert the
 * fallback order and the severity classification on a plain JVM - the two decisions that, when they
 * were wrong, produced a shutter that fired with no photo to show for it.
 */
object PublishPolicy {

    /**
     * The attempts to run, in order, for [apiLevel]: the MediaStore protocol, then a file plus a media
     * scan, and below API 29 also a file the gallery makes itself.
     */
    fun fallbackChain(apiLevel: Int): List<PublishAttempt> =
        PublishAttempt.entries.filter { it != PublishAttempt.GalleryOwnFile || !MediaStoreNaming.isPendingSupported(apiLevel) }

    /**
     * How severe an EXIF copy failure is. Always [PublishSeverity.WARNING] when it threw, and
     * [PublishSeverity.OK] when it did not.
     *
     * This is the rule the previous implementation got backwards: it treated a metadata problem as
     * [PublishSeverity.FATAL], which aborted the publish and lost the photo.
     */
    fun classifyExifOutcome(threw: Boolean): PublishSeverity =
        if (threw) PublishSeverity.WARNING else PublishSeverity.OK

    /**
     * How severe a *write* failure is. Always [PublishSeverity.FATAL]: the bytes are the point, and
     * a write that did not happen cannot be downgraded to a warning.
     */
    fun classifyWriteOutcome(threw: Boolean): PublishSeverity =
        if (threw) PublishSeverity.FATAL else PublishSeverity.OK

    /**
     * The confirmation for a finished publish.
     *
     * @param published whether the photo reached the gallery by either attempt.
     * @param exifCopied whether the metadata came with it. Ignored when [published] is false.
     * @param storagePermissionRefused whether the publish was skipped because the storage grant an
     *   API 28 device needs was not held. Checked before the plain "app only" answer because it is
     *   the same outcome with a different next step for the user.
     */
    fun confirmationFor(
        published: Boolean,
        exifCopied: Boolean,
        storagePermissionRefused: Boolean = false,
    ): CaptureConfirmation = when {
        published && exifCopied -> CaptureConfirmation.SavedToGallery
        published -> CaptureConfirmation.SavedToGalleryMetadataIncomplete
        storagePermissionRefused -> CaptureConfirmation.SavedToAppOnlyStoragePermissionRefused
        else -> CaptureConfirmation.SavedToAppOnly
    }

    /**
     * A one-line description of what [attempt] does on [apiLevel], used as the log line that opens
     * each attempt so a logcat reader knows which mechanism was in play on this device.
     */
    fun describeAttempt(attempt: PublishAttempt, apiLevel: Int): String {
        val pendingSupported = MediaStoreNaming.isPendingSupported(apiLevel)
        return when (attempt) {
            PublishAttempt.MediaStoreInsert -> if (pendingSupported) {
                "MediaStore insert with IS_PENDING=1 into " + MediaStoreNaming.relativePathFor(apiLevel)
            } else {
                "MediaStore insert with DATA into " + MediaStoreNaming.relativePathFor(apiLevel)
            }

            PublishAttempt.DirectFileWithMediaScan -> if (pendingSupported) {
                "MediaStore insert with DATA + MediaScannerConnection scan of " +
                    MediaStoreNaming.relativePathFor(apiLevel)
            } else {
                "direct file write into " + MediaStoreNaming.relativePathFor(apiLevel) +
                    " + MediaScannerConnection scan"
            }

            PublishAttempt.GalleryOwnFile -> "MediaStore insert without a path into Pictures"
        }
    }
}
