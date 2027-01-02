package app.sightline.coach.find

import android.content.Context
import app.sightline.coach.detect.DetectRect
import app.sightline.coach.loop.SceneView
import app.sightline.trace.Trace
import org.tensorflow.lite.Interpreter
import java.io.Closeable
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel

/**
 * The trained model that looks at a picture once and says two things about each box: how well it is
 * framed, and whether it is worth a photo at all; it also outlines whatever is in the middle (see project_docs/04). Works offline, on the
 * caller's thread.
 */
class CropModel(private val context: Context) : CropRanker, Closeable {

    private var interpreter: Interpreter? = null
    private var broken = false
    private val picture = floats(3 * SIDE * SIDE)
    private val places = floats(BATCH * 4)
    private val ratings = floats(BATCH * 2)
    private val middle = floats(SubjectFit.SIDE * SubjectFit.SIDE)

    override fun rate(scene: SceneView, boxes: List<DetectRect>): Ratings? {
        if (boxes.isEmpty()) return Ratings(FloatArray(0), FloatArray(0))
        val pixels = scene.colour(SIDE) ?: return null
        val model = interpreter ?: create() ?: return null
        return CropModelInput.bothWays(pixels, boxes) { fill, places -> run(model, fill, places) }
    }

    /** Worth of a whole picture of [SIDE] x [SIDE], rated one way round: half the time of [rate]. */
    fun worth(pixels: IntArray): Float? {
        val model = interpreter ?: create() ?: return null
        return run(model, { CropModelInput.picture(pixels, false, it) }, listOf(DetectRect.FULL)).worth[0]
    }

    private fun run(model: Interpreter, fill: (java.nio.FloatBuffer) -> Unit, boxes: List<DetectRect>): Ratings {
        fill(picture.asFloatBuffer())
        val out = Ratings(FloatArray(boxes.size), FloatArray(boxes.size), FloatArray(SubjectFit.SIDE * SubjectFit.SIDE))
        for (start in boxes.indices step BATCH) {
            val places = places.asFloatBuffer()
            for (i in 0 until BATCH) {
                val box = boxes[minOf(start + i, boxes.lastIndex)]
                places.put(box.left).put(box.top).put(box.right).put(box.bottom)
            }
            val inputs = arrayOfNulls<Any>(2)
            inputs[pictureInput] = picture.also { it.rewind() }
            inputs[1 - pictureInput] = this.places.also { it.rewind() }
            ratings.rewind()
            middle.rewind()
            model.runForMultipleInputsOutputs(inputs, mapOf(ratingsOutput to ratings, 1 - ratingsOutput to middle))
            val rated = ratings.also { it.rewind() }.asFloatBuffer()
            for (i in start until minOf(start + BATCH, boxes.size)) {
                out.framing[i] = rated.get(2 * (i - start))
                out.worth[i] = rated.get(2 * (i - start) + 1)
            }
        }
        middle.also { it.rewind() }.asFloatBuffer().get(out.middle!!)
        return out
    }

    /** Which input takes the picture and which output has the ratings; the converter doesn't promise an order. */
    private var pictureInput = 0
    private var ratingsOutput = 0

    private fun create(): Interpreter? {
        if (broken) return null
        try {
            val model = context.assets.openFd(MODEL).use { asset ->
                FileInputStream(asset.fileDescriptor).use {
                    it.channel.map(FileChannel.MapMode.READ_ONLY, asset.startOffset, asset.declaredLength)
                }
            }
            val made = Interpreter(model, Interpreter.Options().setNumThreads(THREADS))
            pictureInput = if (made.getInputTensor(0).shape().size == 4) 0 else 1
            ratingsOutput = if (made.getOutputTensor(0).shape().size == 2) 0 else 1
            interpreter = made
            return made
        } catch (failure: RuntimeException) {
            Trace.error(Trace.AREA_COACH, "ranker.unavailable", failure)
        } catch (failure: java.io.IOException) {
            Trace.error(Trace.AREA_COACH, "ranker.unavailable", failure)
        } catch (failure: LinkageError) {
            Trace.error(Trace.AREA_COACH, "ranker.unavailable", failure)
        }
        broken = true
        return null
    }

    override fun close() {
        interpreter?.close()
        interpreter = null
    }

    private fun floats(count: Int): ByteBuffer = ByteBuffer.allocateDirect(count * 4).order(ByteOrder.nativeOrder())

    companion object {
        const val MODEL = "frame_picker.tflite"
        const val SIDE = 256
        /** As many boxes as [FrameCandidates] ever makes, so one look at the picture is enough. */
        const val BATCH = 400
        private const val THREADS = 4
    }
}

/** The picture the way the model was trained on it: red, green and blue planes, normalised. */
internal object CropModelInput {
    private val MEAN = floatArrayOf(0.485f, 0.456f, 0.406f)
    private val SPREAD = floatArrayOf(0.229f, 0.224f, 0.225f)

    fun picture(pixels: IntArray, mirrored: Boolean, out: java.nio.FloatBuffer) {
        val side = CropModel.SIDE
        for (channel in 0..2) {
            val shift = 16 - 8 * channel
            for (y in 0 until side) for (x in 0 until side) {
                val pixel = pixels[y * side + if (mirrored) side - 1 - x else x]
                out.put(((pixel shr shift and 0xFF) / 255f - MEAN[channel]) / SPREAD[channel])
            }
        }
    }

    /**
     * Rates the picture and its mirror image and takes the middle. A good photo is good both ways
     * round; what the two ratings don't share is noise (+0.03 of 5 on the rated photos).
     */
    fun bothWays(
        pixels: IntArray,
        boxes: List<DetectRect>,
        rate: (fill: (java.nio.FloatBuffer) -> Unit, boxes: List<DetectRect>) -> Ratings,
    ): Ratings {
        val straight = rate({ picture(pixels, false, it) }, boxes)
        val mirrored = rate({ picture(pixels, true, it) }, boxes.map { DetectRect(1f - it.right, it.top, 1f - it.left, it.bottom) })
        return Ratings(
            FloatArray(boxes.size) { (straight.framing[it] + mirrored.framing[it]) / 2f },
            FloatArray(boxes.size) { (straight.worth[it] + mirrored.worth[it]) / 2f },
            bothWays(straight.middle, mirrored.middle),
        )
    }

    private fun bothWays(straight: FloatArray?, mirrored: FloatArray?): FloatArray? {
        if (straight == null || mirrored == null) return null
        val side = SubjectFit.SIDE
        return FloatArray(straight.size) { (straight[it] + mirrored[it / side * side + side - 1 - it % side]) / 2f }
    }
}
