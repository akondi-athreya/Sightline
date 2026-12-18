package app.sightline.feature_develop.gl

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.opengl.GLES30
import android.opengl.GLUtils
import app.sightline.render.graph.RenderTarget
import java.io.InputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * The source image: a bitmap small enough to be a preview, plus the size it was decoded from.
 *
 * [fullWidth]/[fullHeight] are not decoration. Every pixel-denominated shader uniform (grain cell
 * size, blur radius, smear length) is expressed in *image* pixels, so the renderer has to know how
 * much the preview was shrunk in order to scale them: a preview at a quarter of the source's height
 * needs a quarter of the pixels, or the grain in the preview is four times too coarse and the export
 * does not match what the user approved. [RecipeUniforms] takes that ratio as `previewScale`.
 */
data class SourceImage(
    val bitmap: Bitmap,
    val fullWidth: Int = bitmap.width,
    val fullHeight: Int = bitmap.height
) {
    init {
        if (fullWidth <= 0 || fullHeight <= 0) {
            throw IllegalArgumentException(
                "SourceImage needs a positive source size, was ${fullWidth}x$fullHeight"
            )
        }
    }

    /** The preview's pixel size, which is the size of every render target the host allocates. */
    val previewWidth: Int
        get() = bitmap.width

    /** The preview's pixel height. */
    val previewHeight: Int
        get() = bitmap.height

    /** Preview height as a fraction of the source height. See the class KDoc for why it matters. */
    val previewScale: Float
        get() = bitmap.height.toFloat() / fullHeight.toFloat()
}

/**
 * Turns a photo on disk into a preview-sized bitmap off the main thread, and a preview-sized bitmap
 * into a GL texture on the render thread.
 *
 * WHY DECODING IS SAMPLED, AND WHY IT IS NOT ON THE MAIN THREAD
 *
 * A 12 MP capture decoded at full size as `ARGB_8888` is about 48 MB of pixels. Decoding that to show
 * a 1080-pixel-tall preview wastes 47 MB, allocates it on whichever thread asked, and takes long
 * enough to be a visible stall - and because the decode happens in a composition (a slider moved, a
 * recipe arrived), doing it on the main thread would drop frames at exactly the moment the user is
 * watching the picture. So:
 *
 *  - [decodeSampled] runs on [Dispatchers.IO], never on the main thread;
 *  - it decodes with `inSampleSize` chosen by [inSampleSizeFor] so the bitmap that comes back is
 *    already preview-sized, never the full 12 MP;
 *  - it decodes twice at most - once for the bounds, once for the pixels - and never full resolution
 *    "just to be safe".
 *
 * WHY THE UPLOAD IS SEPARATE, AND WHY IT IS ON THE RENDER THREAD
 *
 * A texture belongs to the EGL context that created it, and GL calls are only legal on the thread
 * that owns that context. So the bitmap is decoded anywhere and uploaded only from
 * [RenderHost]'s draw path. Splitting the two is what makes the expensive half (decode) parallel to
 * the cheap half (upload) instead of serialising both behind the render thread.
 *
 * WHY THE BITMAP IS KEPT
 *
 * After a context loss the texture is gone but the bitmap is not - it is plain heap memory. Keeping
 * the decoded preview is what lets the host re-upload the source and redraw the last recipe without
 * going back to disk, which is the difference between a preview that flickers back on resume and one
 * that shows a black rectangle until the user touches something.
 */
class TextureUploader {

    /**
     * Decodes the image behind [openStream] at approximately [targetLongEdgePx] on its long edge.
     *
     * [openStream] is a factory rather than a stream because the bounds pass and the pixel pass each
     * need their own, and an `InputStream` cannot be rewound. It is called at most twice and each
     * stream is closed. Returns null when the stream is missing or the image cannot be decoded - a
     * corrupt file is a user-visible error the caller should show, not an exception the render thread
     * has to catch.
     *
     * Suspends: this is the expensive call, and it belongs on [Dispatchers.IO].
     */
    suspend fun decodeSampled(openStream: () -> InputStream?, targetLongEdgePx: Int): SourceImage? =
        withContext(Dispatchers.IO) {
            val bounds = BitmapFactory.Options()
            bounds.inJustDecodeBounds = true
            val boundsStream = openStream() ?: return@withContext null
            boundsStream.use { stream ->
                BitmapFactory.decodeStream(stream, null, bounds)
            }
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
                return@withContext null
            }

            val options = BitmapFactory.Options()
            options.inSampleSize = inSampleSizeFor(bounds.outWidth, bounds.outHeight, targetLongEdgePx)
            // ARGB_8888 rather than HARDWARE on purpose: a HARDWARE bitmap lives only in the GPU's
            // memory for the context that decoded it, cannot be re-uploaded after a context loss, and
            // cannot be read by anything. This host re-uploads its source on every context loss, so a
            // hardware bitmap would turn "press Home and come back" into a black preview.
            options.inPreferredConfig = Bitmap.Config.ARGB_8888
            // Do not let the decoder scale by density: the sample size above is the only scaling
            // that should happen, so the result is predictable from the numbers in the file.
            options.inScaled = false
            options.inMutable = false

            val pixelsStream = openStream() ?: return@withContext null
            val bitmap = pixelsStream.use { stream ->
                BitmapFactory.decodeStream(stream, null, options)
            } ?: return@withContext null

            SourceImage(bitmap, bounds.outWidth, bounds.outHeight)
        }

    /**
     * The largest power-of-two `inSampleSize` that still leaves the long edge at or above
     * [targetLongEdgePx].
     *
     * Power-of-two because that is what every `BitmapFactory` implementation optimises for; at or
     * above rather than below because a preview that is slightly too big is a few megabytes, while one
     * that is slightly too small is visibly soft. Pure arithmetic, so the numbers are checkable
     * without a decoder.
     */
    fun inSampleSizeFor(sourceWidth: Int, sourceHeight: Int, targetLongEdgePx: Int): Int {
        if (sourceWidth <= 0 || sourceHeight <= 0 || targetLongEdgePx <= 0) {
            return 1
        }
        var sample = 1
        var longEdge = if (sourceWidth > sourceHeight) sourceWidth else sourceHeight
        while (longEdge / 2 >= targetLongEdgePx && sample < MAX_SAMPLE_SIZE) {
            longEdge /= 2
            sample *= 2
        }
        return sample
    }

    /**
     * Uploads [image]'s pixels into [target]'s texture. GL thread, context current.
     *
     * The sizes must match exactly: the target's storage was allocated by [RenderTarget.create] at a
     * fixed size, and `glTexSubImage2D` cannot resize it. A mismatch means the caller decoded for one
     * preview size and rendered at another, which is a bug worth naming rather than a stretched
     * preview worth shipping - a sub-image that half-fills the texture is a preview with a black
     * border and no error anywhere.
     *
     * This is a `texSubImage2D` rather than a `texImage2D` so the texture object, its parameters and
     * its attachment to the framebuffer all survive the upload: a re-upload after a rotation or a
     * second source does not invalidate the FBO the graph is rendering through.
     */
    fun upload(image: SourceImage, target: RenderTarget) {
        val bitmap = image.bitmap
        if (bitmap.isRecycled) {
            throw IllegalStateException(
                "The source bitmap for a ${target.width}x${target.height} preview has been recycled"
            )
        }
        if (bitmap.width != target.width || bitmap.height != target.height) {
            throw IllegalArgumentException(
                "Source bitmap is ${bitmap.width}x${bitmap.height} but the target is " +
                    "${target.width}x${target.height}; decode for the preview size with " +
                    "decodeSampled() and allocate the target from the bitmap, not the other way round"
            )
        }
        if (target.textureId == 0) {
            throw IllegalStateException(
                "The preview target was never created (or was released); create() it before uploading"
            )
        }
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, target.textureId)
        // RGBA rows are 4-byte aligned, so the default UNPACK_ALIGNMENT of 4 is already right; it is
        // set anyway because a previous upload elsewhere in the app may have left it at 1, and the
        // resulting skew is one of the least obvious corruption bugs in GL.
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 4)
        GLUtils.texSubImage2D(GLES30.GL_TEXTURE_2D, 0, 0, 0, bitmap)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
    }

    private companion object {
        /** Guards the loop against a pathological source size; 2^12 is already absurd. */
        const val MAX_SAMPLE_SIZE: Int = 4096
    }
}
