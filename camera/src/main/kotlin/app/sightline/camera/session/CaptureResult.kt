package app.sightline.camera.session

import android.net.Uri

/** Outcome of one still capture. */
sealed class CaptureResult {

    /**
     * @property uri the photo as framed, in app storage.
     * @property originalUri everything the camera saw, in app storage; the same file as [uri] when
     *   nothing was cut away.
     * @property width pixels of the upright photo.
     * @property galleryUri the copy in the phone's gallery, or null with [galleryPublishFailure].
     *   A failed copy is still a success: the photo itself is safe.
     * @property cutFailed true when the frame could not be cut out and the whole photo was kept.
     */
    data class Success(
        val uri: Uri,
        val originalUri: Uri = uri,
        val width: Int,
        val height: Int,
        val capturedAt: Long,
        val galleryUri: Uri? = null,
        val galleryPublishFailure: Throwable? = null,
        val cutFailed: Boolean = false,
    ) : CaptureResult() {
        val isInGallery: Boolean get() = galleryUri != null
    }

    data class Failure(val reason: String, val cause: Throwable? = null) : CaptureResult()
}
