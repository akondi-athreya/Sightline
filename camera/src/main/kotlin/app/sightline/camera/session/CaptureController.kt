package app.sightline.camera.session

import android.content.Context
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Log
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.coroutineContext
import kotlin.coroutines.resume

/**
 * Runs still captures against the session's bound [ImageCapture] use case.
 *
 * Why it is separate from [CameraSession]: the session owns hardware lifecycle and can be rebound
 * (lens switch, display rotation) at any moment, while capture is a one-shot request that must
 * observe whatever use case is bound *at the instant it runs*. Taking a provider lambda instead of
 * a stored use case means a capture started during a lens switch sees the new binding or fails
 * cleanly, rather than writing through a released use case.
 *
 * Two writes per capture, in this order, and the order is the whole design:
 *  - **The private master first**, in `filesDir/originals`. The recipe model replays edits from
 *    that original, so it has to survive the user deleting the gallery copy. "Non-destructive or it
 *    doesn't count" is a project law, not a preference, so the master is written before anything
 *    else is attempted and is never moved, renamed or deleted by publishing. [uriForFile] decides
 *    how it is addressed: the default is a `file://` URI, which is fine for this app's own use but
 *    throws `FileUriExposedException` the moment it is handed to another app. Pass a
 *    FileProvider-backed factory (`FileProvider.getUriForFile`) before any code shares the master
 *    - share [CaptureResult.Success.galleryUri] instead.
 *  - **Then a copy to the gallery**, through [GalleryPublisher] ([MediaStoreWriter] by default),
 *    which is what makes the shot appear in `Pictures/Sightline`. This step can fail and the
 *    capture is still a success: the result carries the master plus a null
 *    [CaptureResult.Success.galleryUri], and the UI says "saved to app only". A publish failure
 *    must never cost the user the photo.
 *
 * [uriForFile] and [galleryPublisher] are parameters with defaults and the provider lambda stays
 * last, so the existing `CaptureController(context) { imageCapture }` call sites keep meaning what
 * they meant, and a test can substitute a publisher that throws.
 *
 * Separately: [capture] never throws a capture failure. Every failure path, including bugs inside
 * CameraX, comes back as [CaptureResult.Failure] so the viewfinder cannot be taken down by a failed
 * shutter press. Cancellation is the one exception, and it propagates.
 */
class CaptureController(
    private val context: Context,
    private val uriForFile: (File) -> Uri = Uri::fromFile,
    private val galleryPublisher: GalleryPublisher = MediaStoreWriter(context),
    private val imageCaptureProvider: () -> ImageCapture?,
) {

    private val mainExecutor: Executor = ContextCompat.getMainExecutor(context)
    private val sequence = AtomicInteger(0)

    /**
     * Distinguishes this instance's files from any other instance's, so two controllers (or a
     * restart within the same millisecond) cannot propose the same name.
     */
    private val instanceTag: String = UUID.randomUUID().toString().substring(0, 8)

    /**
     * Captures one JPEG and returns where it landed.
     *
     * Suspends until CameraX reports saved or failed. Safe to call repeatedly and safe to call
     * while the session is being rebound; it reports a failure instead of throwing in that case.
     * Cancellation of the calling coroutine is the only thing that propagates as an exception,
     * because swallowing it would break structured concurrency - and a cancelled capture deletes the
     * JPEG it had begun writing, so cancellation cannot leave an orphan file behind. The same holds
     * on the publish side: a cancellation that lands while the gallery row exists deletes that row
     * (see [publishToGallery]), because a pending row that is never un-pended is an invisible, empty
     * entry in the user's gallery forever.
     */
    suspend fun capture(): CaptureResult = try {
        captureInternal()
    } catch (cancellation: CancellationException) {
        throw cancellation
    } catch (throwable: Throwable) {
        CaptureResult.Failure("Capture failed unexpectedly: ${describe(throwable)}", throwable)
    }

    private suspend fun captureInternal(): CaptureResult {
        val providedUseCase = try {
            imageCaptureProvider()
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (throwable: Throwable) {
            return CaptureResult.Failure("Camera is not available: ${describe(throwable)}", throwable)
        }
        val imageCapture = providedUseCase
            ?: return CaptureResult.Failure("Camera is not ready yet; no image capture use case is bound.", null)

        val outputFile = try {
            withContext(Dispatchers.IO) { createOutputFile() }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (throwable: Throwable) {
            return CaptureResult.Failure("Could not create the output file: ${describe(throwable)}", throwable)
        }

        val capturedAt = System.currentTimeMillis()
        // Throws CancellationException if the caller is cancelled. takePicture's own cancellation
        // handler covers a cancel that lands while the request is in flight; this covers the window
        // before it - between claiming the file and registering that handler - which would otherwise
        // leave an empty orphan behind. deleteQuietly is idempotent, so the two cannot conflict.
        val outcome = try {
            takePicture(imageCapture, outputFile)
        } catch (cancellation: CancellationException) {
            deleteQuietly(outputFile)
            throw cancellation
        }

        val failure = outcome.error
        if (failure != null) {
            // Remove the empty file CameraX may have created before it gave up, so a failed shot
            // does not leave a zero-byte JPEG that the library later tries to decode. Deleted
            // directly rather than inside a coroutine context: a cleanup that can be cancelled is a
            // cleanup that does not happen.
            deleteQuietly(outputFile)
            return CaptureResult.Failure("Camera reported an error while saving: ${describe(failure)}", failure)
        }

        val dimensions = try {
            withContext(Dispatchers.IO) { readDimensions(outputFile) }
        } catch (cancellation: CancellationException) {
            deleteQuietly(outputFile)
            throw cancellation
        }
        if (dimensions == null) {
            // An unparseable JPEG is a corrupt file, not a 0x0 photo. Reporting Success here handed
            // the caller something that divides by zero in layout and cannot be displayed, so the
            // file is discarded and the capture fails instead.
            deleteQuietly(outputFile)
            return CaptureResult.Failure("The captured JPEG could not be read back; the file was discarded.", null)
        }

        // The master is on disk and readable. Publish a *copy* now; the master stays put whatever
        // happens below, which is why a publish failure is reported as a field and not as a
        // CaptureResult.Failure.
        val gallery = publishToGallery(outputFile, capturedAt)

        val uri = outcome.uri ?: uriForFile(outputFile)
        return CaptureResult.Success(
            uri = uri,
            width = dimensions.first,
            height = dimensions.second,
            capturedAt = capturedAt,
            galleryUri = gallery.uri,
            galleryPublishFailure = gallery.failure,
        )
    }

    /**
     * Publishes the private master as a copy in the shared gallery, returning where it landed or
     * why it did not.
     *
     * Never throws for a publish failure: the photo already exists on disk, and turning a failed
     * publish into a failed capture would delete a perfectly good JPEG because the gallery refused
     * a copy of it. Cancellation still propagates.
     *
     * Cancellation: [GalleryPublisher.publish] reports the row it inserted through a callback
     * before it streams any bytes, so the row is known here while the write is still in flight. The
     * handler registered on this block's job deletes that row if the job completes cancelled -
     * otherwise a cancelled capture would leave an `IS_PENDING` row that nothing ever un-pends. The
     * private master is not touched by any of this.
     */
    private suspend fun publishToGallery(source: File, capturedAt: Long): PublishOutcome {
        val insertedRow = AtomicReference<Uri?>(null)
        return try {
            val uri = withContext(Dispatchers.IO) {
                // Attached to the IO block's own job: that job completes only after the blocking
                // publish has returned or thrown, so the row is either finished (flag cleared, a
                // real gallery photo) or already deleted by the publisher's own failure handling.
                // A cancelled completion is the one case where nobody else will clean up.
                coroutineContext[Job]?.invokeOnCompletion { cause ->
                    if (cause is CancellationException) {
                        insertedRow.get()?.let { row ->
                            Log.w(TAG, "Capture cancelled while publishing; removing the gallery row $row")
                            galleryPublisher.abandon(row)
                        }
                    }
                }
                galleryPublisher.publish(source, capturedAt) { row -> insertedRow.set(row) }
            }
            PublishOutcome(uri = uri, failure = null)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (throwable: Throwable) {
            // Logged rather than surfaced: the caller's message is "saved to app only", and the
            // cause belongs in the log, not in a toast a user cannot act on.
            Log.w(TAG, "The capture was saved privately but could not be published to the gallery", throwable)
            PublishOutcome(uri = null, failure = throwable)
        }
    }

    /**
     * Bridges CameraX's callback API onto a coroutine.
     *
     * The callback is delivered on [mainExecutor] as CameraX requires; only the file work around it
     * moves to Dispatchers.IO.
     *
     * Exactly one resume: the outcome is only delivered while the continuation is still active. A
     * second callback invocation from a misbehaving driver therefore cannot resume twice, and
     * resuming an already-completed continuation would throw `IllegalStateException` on the main
     * looper rather than being ignored.
     *
     * Cancellation: the caller's cancellation is honoured in both orders. If it lands before CameraX
     * has written anything, [kotlinx.coroutines.CancellableContinuation.invokeOnCancellation] removes
     * the file. If it lands while CameraX is writing, the callback fires with an inactive
     * continuation and removes the file then. Either way the JPEG CameraX wrote is not leaked.
     */
    private suspend fun takePicture(imageCapture: ImageCapture, outputFile: File): SaveOutcome {
        val options = ImageCapture.OutputFileOptions.Builder(outputFile).build()

        return suspendCancellableCoroutine { continuation ->
            fun deliver(outcome: SaveOutcome) {
                if (continuation.isActive) {
                    continuation.resume(outcome)
                } else {
                    // Cancelled while CameraX was writing: nobody will consume this file.
                    deleteQuietly(outputFile)
                }
            }

            val callback = object : ImageCapture.OnImageSavedCallback {
                override fun onImageSaved(outputFileResults: ImageCapture.OutputFileResults) {
                    deliver(SaveOutcome(uri = outputFileResults.savedUri, error = null))
                }

                override fun onError(exception: ImageCaptureException) {
                    deliver(SaveOutcome(uri = null, error = exception))
                }
            }

            continuation.invokeOnCancellation { deleteQuietly(outputFile) }

            try {
                imageCapture.takePicture(options, mainExecutor, callback)
            } catch (illegalArgument: IllegalArgumentException) {
                // Thrown when the use case has been unbound or its target rotation is unusable.
                deliver(SaveOutcome(uri = null, error = illegalArgument))
            } catch (security: SecurityException) {
                // Thrown when the process lost camera access (another app grabbed it, or the
                // permission was revoked while running).
                deliver(SaveOutcome(uri = null, error = security))
            } catch (illegalState: IllegalStateException) {
                // Thrown by CameraX internals when the camera is closed underneath us.
                deliver(SaveOutcome(uri = null, error = illegalState))
            }
        }
    }

    /**
     * Creates `filesDir/originals` if needed and returns a file inside it whose name no other
     * capture holds. Runs on IO.
     *
     * The name carries a timestamp, a per-instance tag and a per-instance sequence number, and the
     * name is *claimed* with `createNewFile`, which is atomic on the filesystem. A retry loop covers
     * the remaining collision cases (a restart within the same millisecond, a second controller
     * instance, a leftover file from an earlier run), so a capture can never overwrite an earlier
     * photo.
     */
    private fun createOutputFile(): File {
        val directory = File(context.filesDir, ORIGINALS_DIRECTORY)
        if (!directory.isDirectory) {
            val created = directory.mkdirs()
            if (!created && !directory.isDirectory) {
                throw IOException("Could not create the originals directory at ${directory.absolutePath}")
            }
        }
        repeat(MAX_NAME_ATTEMPTS) {
            val candidate = File(
                directory,
                "IMG_${System.currentTimeMillis()}_${instanceTag}_${sequence.incrementAndGet()}.jpg",
            )
            if (candidate.createNewFile()) return candidate
        }
        throw IOException("Could not claim a unique output file name in ${directory.absolutePath}")
    }

    /**
     * Reads the stored pixel size from the JPEG header only.
     *
     * `inJustDecodeBounds` parses the header without allocating a bitmap, so this is cheap enough
     * to run on every capture and avoids the memory spike of a full decode on a 12 MP file.
     *
     * @return the width and height, or null when the header cannot be parsed or reports a
     *   non-positive size - a file that is not a usable JPEG.
     */
    private fun readDimensions(file: File): Pair<Int, Int>? {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, options)
        val width = options.outWidth
        val height = options.outHeight
        if (width <= 0 || height <= 0) return null
        return width to height
    }

    /**
     * Deletes [file] if it exists, logging a failure instead of throwing.
     *
     * Deliberately not a suspending call and not wrapped in a coroutine context: cleanup must run
     * even when the job that owns it is already cancelled, which is exactly when it matters.
     */
    private fun deleteQuietly(file: File) {
        try {
            if (file.exists() && !file.delete()) {
                Log.w(TAG, "Could not delete the temporary capture file ${file.name}")
            }
        } catch (security: SecurityException) {
            Log.w(TAG, "Could not delete the temporary capture file ${file.name}", security)
        }
    }

    private fun describe(throwable: Throwable): String =
        throwable.message ?: throwable::class.java.simpleName

    /** Internal carrier so the callback can report either a saved URI or an error. */
    private data class SaveOutcome(
        val uri: Uri?,
        val error: Throwable?,
    )

    /** Where the gallery copy went, or why it did not. Never both. */
    private data class PublishOutcome(
        val uri: Uri?,
        val failure: Throwable?,
    )

    private companion object {
        const val ORIGINALS_DIRECTORY = "originals"
        const val MAX_NAME_ATTEMPTS = 8
        const val TAG = "CaptureController"
    }
}
