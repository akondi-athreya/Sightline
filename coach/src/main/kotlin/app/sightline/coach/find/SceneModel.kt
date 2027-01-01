package app.sightline.coach.find

import android.content.Context
import app.sightline.coach.loop.SceneView
import app.sightline.trace.Trace
import java.io.Closeable
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import org.tensorflow.lite.Interpreter

/** Says how nice a scene is as a whole, 1 to 10. Null when it can't tell. */
fun interface SceneJudge {
    fun rate(scene: SceneView): Float?
}

/**
 * The other half of choosing: [CropModel] knows which part of a scene is best, not whether the scene
 * is worth a photo at all. This is idealo's NIMA model (MobileNet, Apache 2.0), trained on photos
 * that hundreds of people rated. Works offline, on the caller's thread.
 */
class SceneModel(private val context: Context) : SceneJudge, Closeable {
    private var interpreter: Interpreter? = null
    private var broken = false
    private val picture = ByteBuffer.allocateDirect(3 * SIDE * SIDE * 4).order(ByteOrder.nativeOrder())
    private val rating = ByteBuffer.allocateDirect(4).order(ByteOrder.nativeOrder())

    override fun rate(scene: SceneView): Float? {
        val pixels = scene.colour(SIDE) ?: return null
        val model = interpreter ?: create() ?: return null
        val out = picture.asFloatBuffer()
        for (shift in intArrayOf(16, 8, 0)) for (pixel in pixels) out.put((pixel shr shift and 0xFF) / 127.5f - 1f)
        picture.rewind()
        rating.rewind()
        model.run(picture, rating)
        return rating.getFloat(0)
    }

    private fun create(): Interpreter? {
        if (broken) return null
        try {
            val model = context.assets.openFd(MODEL).use { asset ->
                FileInputStream(asset.fileDescriptor).use {
                    it.channel.map(FileChannel.MapMode.READ_ONLY, asset.startOffset, asset.declaredLength)
                }
            }
            return Interpreter(model, Interpreter.Options().setNumThreads(4)).also { interpreter = it }
        } catch (failure: RuntimeException) {
            Trace.error(Trace.AREA_COACH, "judge.unavailable", failure)
        } catch (failure: java.io.IOException) {
            Trace.error(Trace.AREA_COACH, "judge.unavailable", failure)
        } catch (failure: LinkageError) {
            Trace.error(Trace.AREA_COACH, "judge.unavailable", failure)
        }
        broken = true
        return null
    }

    override fun close() {
        interpreter?.close()
        interpreter = null
    }

    companion object {
        const val MODEL = "scene_rater.tflite"
        const val SIDE = 224
    }
}
