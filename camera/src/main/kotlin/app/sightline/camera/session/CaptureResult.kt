package app.sightline.camera.session

import android.net.Uri

/**
 * Outcome of a single still capture.
 *
 * Capture is the one operation in the camera pipeline that fails often and for reasons the user
 * cannot act on (storage full, camera disconnected mid-exposure, thermal shutdown). Modelling the
 * failure as a value instead of an exception keeps callers honest: they cannot accidentally let a
 * broken capture crash the viewfinder, and the UI has a reason string it can show.
 *
 * The captured file lives in app-private storage for now, so [Success.uri] is a `file://` URI.
 * Publishing to MediaStore (and therefore producing a `content://` URI) is a later phase, and
 * callers must not assume the scheme.
 */
sealed class CaptureResult {

    /**
     * A JPEG was written and is readable at [uri].
     *
     * [width] and [height] are the decoded pixel dimensions as stored on disk, which is what the
     * later develop/edit stages need; they are reported as 0 when the file could not be measured,
     * rather than failing an otherwise good capture.
     *
     * [capturedAt] is the wall-clock time the shutter ran, in epoch milliseconds from
     * `System.currentTimeMillis()`. It is taken before the file is written so a slow flush cannot
     * shift the shot into the wrong second, and it is the value the library sorts by.
     */
    data class Success(
        val uri: Uri,
        val width: Int,
        val height: Int,
        val capturedAt: Long,
    ) : CaptureResult()

    /**
     * No image was produced.
     *
     * [reason] is a short, already-human-readable explanation; [cause] keeps the underlying
     * CameraX or I/O exception for logging. [cause] is null for failures we detected ourselves
     * before touching the hardware (for example "the session is not started yet").
     */
    data class Failure(
        val reason: String,
        val cause: Throwable? = null,
    ) : CaptureResult()
}
