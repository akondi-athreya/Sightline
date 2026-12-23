package app.sightline.camera.session

import android.net.Uri
import app.sightline.camera.aspect.AspectApplication

/**
 * Outcome of a single still capture.
 *
 * Capture is the one operation in the camera pipeline that fails often and for reasons the user
 * cannot act on (storage full, camera disconnected mid-exposure, thermal shutdown). Modelling the
 * failure as a value instead of an exception keeps callers honest: they cannot accidentally let a
 * broken capture crash the viewfinder, and the UI has a reason string it can show.
 *
 * A successful capture now has two addresses, and the difference between them is a project law:
 *  - [Success.uri] is the **private master** in `filesDir/originals`, a `file://` URI. It is the
 *    file the recipe model replays edits from, so it must outlive the gallery copy. It is never
 *    deleted when the photo is published, and the user deleting the gallery copy does not touch it.
 *  - [Success.galleryUri] is the **published copy** in `MediaStore` (`content://`, in
 *    `Pictures/Sightline`), the one the gallery and the share sheet see. It is null when publishing
 *    failed, which is not a failed capture: the photo still exists privately.
 *
 * Callers must therefore not assume a URI scheme, and must not assume [Success.galleryUri] is
 * present. Code that shares a photo uses [Success.galleryUri]; code that edits one uses
 * [Success.uri].
 */
sealed class CaptureResult {

    /**
     * A JPEG was written and is readable at [uri].
     *
     * [width] and [height] are the pixel dimensions of the file as the user sees it, i.e. *after* the
     * EXIF orientation tag is taken into account. That is the number the confirmation prints, and it
     * is why a portrait shot no longer reports a landscape size. Two consequences worth knowing:
     *  - When the shot aspect was applied, the pixels on disk are already upright and carry an
     *    orientation tag of 1, so [width] and [height] are literally the stored size.
     *  - When nothing was cropped, the file is exactly as CameraX wrote it, so a portrait capture
     *    still stores a landscape pixel grid plus an orientation tag; [width] and [height] are the
     *    upright size, and a decoder that ignores EXIF has to swap them back.
     *
     * They are reported as 0 when the file could not be measured, rather than failing an otherwise
     * good capture.
     *
     * [capturedAt] is the wall-clock time the shutter ran, in epoch milliseconds from
     * `System.currentTimeMillis()`. It is taken before the file is written so a slow flush cannot
     * shift the shot into the wrong second, and it is the value the library sorts by.
     *
     * @param uri the private master in app storage. Always present on a success.
     * @param galleryUri the published copy in `MediaStore`, or null when the publish failed. The
     *   capture is still a success in that case - see [isInGallery] and [galleryPublishSkipped].
     * @param galleryPublishFailure why the gallery copy is missing, when [galleryUri] is null
     *   because publishing was attempted and failed. Null when publishing succeeded, and null when
     *   no publisher was configured. Carried so the UI can say "saved to app only" and a log has the
     *   cause; it is never shown raw to the user.
     * @param aspectApplication what happened to the shot aspect the user picked, or null when the
     *   capture path was not given one by a caller that predates this field. [hasChosenAspect] and
     *   [aspectFailureReason] are the two answers a confirmation needs from it.
     */
    data class Success(
        val uri: Uri,
        val width: Int,
        val height: Int,
        val capturedAt: Long,
        val galleryUri: Uri? = null,
        val galleryPublishFailure: Throwable? = null,
        val aspectApplication: AspectApplication? = null,
    ) : CaptureResult() {

        /**
         * True when the file on disk actually has the shape the user chose.
         *
         * WHY this is derived rather than assumed: the chip, the confirmation and this result all
         * have to agree, and "the user picked 4:5" is not the same fact as "the file is 4:5". When
         * this is false for a shot whose aspect was requested, the confirmation must say "full
         * frame" rather than printing the ratio beside a full-frame photo.
         */
        val hasChosenAspect: Boolean
            get() = when (val application = aspectApplication) {
                null -> false
                is AspectApplication.NotRequested -> false
                is AspectApplication.AlreadyMatching -> true
                is AspectApplication.Cropped -> true
                is AspectApplication.Failed -> false
            }

        /**
         * Why the chosen shape is not in the file, or null when it is (or none was chosen).
         *
         * A short, already-human-readable sentence: the crop failed and the uncropped frame was
         * kept, or the frame was too small to hold the shape. Never a raw exception message.
         */
        val aspectFailureReason: String?
            get() = (aspectApplication as? AspectApplication.Failed)?.reason

        /**
         * True when the photo is visible to the gallery. The one flag the UI needs: when it is
         * false the confirmation must say "saved to app only" instead of "saved".
         */
        val isInGallery: Boolean get() = galleryUri != null

        /**
         * The URI to hand to another app. The private master is a `file://` URI and would throw
         * `FileUriExposedException` if it were shared, so this is the gallery copy or nothing.
         */
        val shareableUri: Uri? get() = galleryUri
    }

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
