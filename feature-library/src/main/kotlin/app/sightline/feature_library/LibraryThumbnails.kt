package app.sightline.feature_library

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Log tag for a thumbnail that could not be decoded. */
private const val TAG = "LibraryThumbnails"

/**
 * Decodes one grid thumbnail, off the main thread, at the size the grid actually needs.
 *
 * ## Why a thumbnail is never decoded at full resolution
 *
 * The masters are 12 MP JPEGs in `filesDir/originals`. Decoding one whole is about 48 MB of
 * ARGB_8888 for a 3024 x 4032 shot, for a cell that is roughly 137 x 183 dp: the grid would allocate
 * the entire library's worth of full-resolution pixels as the user scrolls, and a phone with a
 * 192 MB heap dies somewhere around the fourth cell. So the decode is two passes: one bounds-only
 * pass that allocates nothing, then one pass subsampled by the power of two that lands the long edge
 * just above the cell's (see [thumbnailSampleSizeFor]). That turns 48 MB per cell into about 0.7 MB
 * and it is the difference between a grid that scrolls and a grid that is killed.
 *
 * ## What a failure means
 *
 * Nothing on disk is touched here, and a failure is not an error the user needs to act on: the shot
 * is a row in the index and its master is intact, so the cell draws a placeholder. The failure is
 * still logged with its class, because a thumbnail that never decodes is a bug worth seeing in
 * logcat even though it is not worth a dialog.
 */
object LibraryThumbnailLoader {

    /**
     * Decodes the thumbnail at [path] so its long edge is about [targetLongEdgePx] pixels.
     *
     * Returns null when there is nothing to draw - the file is gone, the JPEG is truncated, the
     * decoder refuses it - and the caller draws a placeholder.
     *
     * Suspends onto [Dispatchers.IO]: this is a file read plus a JPEG decode and must never run on
     * the thread that is laying out the grid.
     */
    suspend fun decode(path: String, targetLongEdgePx: Int): Bitmap? = withContext(Dispatchers.IO) {
        decodeOrNull(
            decode = { decodeThumbnail(path, targetLongEdgePx) },
            onFailure = { failure ->
                Log.w(
                    TAG,
                    "thumbnail decode failed for $path: " +
                        "${failure.javaClass.simpleName}: ${failure.message}",
                )
            },
        )
    }

    /**
     * The two-pass decode. A missing or unreadable file makes `BitmapFactory` answer null rather
     * than throw, and null is exactly the placeholder signal the caller already handles.
     */
    private fun decodeThumbnail(path: String, targetLongEdgePx: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, bounds)

        val options = BitmapFactory.Options().apply {
            inSampleSize = thumbnailSampleSizeFor(bounds.outWidth, bounds.outHeight, targetLongEdgePx)
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        return BitmapFactory.decodeFile(path, options)
    }
}
