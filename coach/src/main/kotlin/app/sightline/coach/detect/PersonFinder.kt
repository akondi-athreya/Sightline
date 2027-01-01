package app.sightline.coach.detect

import android.content.Context
import android.graphics.Bitmap
import app.sightline.coach.loop.SceneView
import app.sightline.trace.Trace
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.framework.image.ByteBufferExtractor
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.core.Delegate
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.imagesegmenter.ImageSegmenter
import java.io.Closeable

/**
 * Finds people with MediaPipe's selfie segmenter, which ships inside the app and works offline.
 *
 * Runs on the caller's thread and takes some tens of milliseconds, so it is asked once per look and
 * not on every frame. Without the model the app still works; it just doesn't know about people.
 */
class PersonFinder(private val context: Context) : Closeable {

    private var segmenter: ImageSegmenter? = null
    private var broken = false

    /** False once the model could not be opened or run. */
    val works: Boolean get() = segmenter != null && !failed
    private var failed = false

    /** Everyone in [scene] as one box in the upright picture, or null. */
    fun find(scene: SceneView): DetectRect? {
        val pixels = scene.colour(INPUT) ?: return null
        val model = segmenter ?: create() ?: return null
        return try {
            val argb = IntArray(pixels.size) { pixels[it] or OPAQUE }
            val bitmap = Bitmap.createBitmap(argb, INPUT, INPUT, Bitmap.Config.ARGB_8888)
            val mask = model.segment(BitmapImageBuilder(bitmap).build()).confidenceMasks().orElse(null)?.firstOrNull()
                ?: return null
            PersonMask.box(ByteBufferExtractor.extract(mask).asFloatBuffer(), mask.width, mask.height)
        } catch (failure: RuntimeException) {
            Trace.error(Trace.AREA_COACH, "person.failed", failure)
            failed = true
            null
        }
    }

    private fun create(): ImageSegmenter? {
        if (broken) return null
        try {
            val options = ImageSegmenter.ImageSegmenterOptions.builder()
                .setBaseOptions(BaseOptions.builder().setModelAssetPath(MODEL).setDelegate(Delegate.CPU).build())
                .setRunningMode(RunningMode.IMAGE)
                .setOutputCategoryMask(false)
                .setOutputConfidenceMasks(true)
                .build()
            return ImageSegmenter.createFromOptions(context, options).also { segmenter = it }
        } catch (failure: RuntimeException) {
            Trace.error(Trace.AREA_COACH, "person.unavailable", failure)
        } catch (failure: LinkageError) {
            Trace.error(Trace.AREA_COACH, "person.unavailable", failure)
        }
        broken = true
        return null
    }

    override fun close() {
        segmenter?.close()
        segmenter = null
    }

    private companion object {
        const val MODEL = "selfie_segmenter.tflite"
        const val INPUT = 256
        const val OPAQUE = 0xFF shl 24
    }
}
