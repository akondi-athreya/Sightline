package app.sightline.camera.session

import android.content.Context
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicInteger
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
 * Two deliberate limits, both temporary:
 *  - Files are written to `filesDir/originals` only. Publishing to MediaStore so the shot appears
 *    in the gallery is a later phase; until then the file is app-private and addressed by a
 *    `file://` URI, which is why callers must not assume a `content://` scheme.
 *  - [capture] never throws. Every failure path, including bugs inside CameraX, comes back as
 *    [CaptureResult.Failure] so the viewfinder cannot be taken down by a failed shutter press.
 */
class CaptureController(
    private val context: Context,
    private val imageCaptureProvider: () -> ImageCapture?,
) {

    private val mainExecutor: Executor = ContextCompat.getMainExecutor(context)
    private val sequence = AtomicInteger(0)

    /**
     * Captures one JPEG and returns where it landed.
     *
     * Suspends until CameraX reports saved or failed. Safe to call repeatedly and safe to call
     * while the session is being rebound; it reports a failure instead of throwing in that case.
     * Cancellation of the calling coroutine is the only thing that propagates as an exception,
     * because swallowing it would break structured concurrency.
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
        val outcome = takePicture(imageCapture, outputFile)

        val failure = outcome.error
        if (failure != null) {
            // Remove the empty file CameraX may have created before it gave up, so a failed shot
            // does not leave a zero-byte JPEG that the library later tries to decode.
            withContext(Dispatchers.IO) { outputFile.delete() }
            return CaptureResult.Failure("Camera reported an error while saving: ${describe(failure)}", failure)
        }

        val dimensions = withContext(Dispatchers.IO) { readDimensions(outputFile) }
        val uri = outcome.uri ?: Uri.fromFile(outputFile)
        return CaptureResult.Success(
            uri = uri,
            width = dimensions.first,
            height = dimensions.second,
            capturedAt = capturedAt,
        )
    }

    /**
     * Bridges CameraX's callback API onto a coroutine.
     *
     * The callback is delivered on [mainExecutor] as CameraX requires; only the file work around it
     * moves to Dispatchers.IO. A second callback invocation would resume an already completed
     * continuation, which the coroutine machinery ignores, so a misbehaving driver cannot crash us.
     */
    private suspend fun takePicture(imageCapture: ImageCapture, outputFile: File): SaveOutcome {
        val options = ImageCapture.OutputFileOptions.Builder(outputFile).build()

        return suspendCancellableCoroutine { continuation ->
            val callback = object : ImageCapture.OnImageSavedCallback {
                override fun onImageSaved(outputFileResults: ImageCapture.OutputFileResults) {
                    continuation.resume(SaveOutcome(uri = outputFileResults.savedUri, error = null))
                }

                override fun onError(exception: ImageCaptureException) {
                    continuation.resume(SaveOutcome(uri = null, error = exception))
                }
            }

            try {
                imageCapture.takePicture(options, mainExecutor, callback)
            } catch (illegalArgument: IllegalArgumentException) {
                // Thrown when the use case has been unbound or its target rotation is unusable.
                continuation.resume(SaveOutcome(uri = null, error = illegalArgument))
            } catch (security: SecurityException) {
                // Thrown when the process lost camera access (another app grabbed it, or the
                // permission was revoked while running).
                continuation.resume(SaveOutcome(uri = null, error = security))
            } catch (illegalState: IllegalStateException) {
                // Thrown by CameraX internals when the camera is closed underneath us.
                continuation.resume(SaveOutcome(uri = null, error = illegalState))
            }
        }
    }

    /** Creates `filesDir/originals` if needed and returns a unique file inside it. Runs on IO. */
    private fun createOutputFile(): File {
        val directory = File(context.filesDir, ORIGINALS_DIRECTORY)
        if (!directory.isDirectory) {
            val created = directory.mkdirs()
            if (!created && !directory.isDirectory) {
                throw IOException("Could not create the originals directory at ${directory.absolutePath}")
            }
        }
        val suffix = sequence.incrementAndGet()
        return File(directory, "IMG_${System.currentTimeMillis()}_$suffix.jpg")
    }

    /**
     * Reads the stored pixel size from the JPEG header only.
     *
     * `inJustDecodeBounds` parses the header without allocating a bitmap, so this is cheap enough
     * to run on every capture and avoids the memory spike of a full decode on a 12 MP file. A file
     * whose header cannot be parsed reports 0x0 instead of failing the capture.
     */
    private fun readDimensions(file: File): Pair<Int, Int> {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, options)
        return options.outWidth.coerceAtLeast(0) to options.outHeight.coerceAtLeast(0)
    }

    private fun describe(throwable: Throwable): String =
        throwable.message ?: throwable::class.java.simpleName

    /** Internal carrier so the callback can report either a saved URI or an error. */
    private data class SaveOutcome(
        val uri: Uri?,
        val error: Throwable?,
    )

    private companion object {
        const val ORIGINALS_DIRECTORY = "originals"
    }
}
