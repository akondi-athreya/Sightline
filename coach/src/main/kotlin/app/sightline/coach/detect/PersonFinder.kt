package app.sightline.coach.detect

import android.content.Context
import android.graphics.Bitmap
import app.sightline.coach.loop.SceneView
import app.sightline.trace.Trace
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.core.Delegate
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.objectdetector.ObjectDetector
import java.io.Closeable
import kotlin.math.sqrt

/**
 * What stands out in a picture, as fractions of it.
 *
 * @property people one box around everyone who matters.
 * @property thing the main thing that isn't a person: a bird, a cup, a bike, or a few of them together.
 * @property subjects things people do photograph for themselves, so not a fridge or a keyboard.
 * @property all everything by name.
 */
class Seen(val people: DetectRect?, val thing: DetectRect?, val subjects: List<DetectRect>, val all: List<Found> = emptyList())

/**
 * Finds people and everyday things with Google's EfficientDet-Lite0 (Apache 2.0), which ships inside the app and works
 * offline. The selfie segmenter it replaces saw somebody in more than half of all pictures without
 * people (project_docs/04).
 *
 * Runs on the caller's thread and takes some tens of milliseconds, so it is asked once per look and
 * not on every frame. Without the model the app still works; it just doesn't know about people.
 */
class PersonFinder(private val context: Context) : Closeable {

    private var detector: ObjectDetector? = null
    private var broken = false

    /** False once the model could not be opened or run. */
    val works: Boolean get() = detector != null && !failed
    private var failed = false

    /** Everyone in [scene] as one box in the upright picture, or null. */
    fun find(scene: SceneView): DetectRect? = look(scene)?.people

    /** Null when it can't look at this picture. */
    fun look(scene: SceneView): Seen? {
        val pixels = scene.colour(INPUT) ?: return null
        val model = detector ?: create() ?: return null
        return try {
            val argb = IntArray(pixels.size) { pixels[it] or OPAQUE }
            val bitmap = Bitmap.createBitmap(argb, INPUT, INPUT, Bitmap.Config.ARGB_8888)
            val found = model.detect(BitmapImageBuilder(bitmap).build()).detections().mapNotNull {
                val kind = it.categories().firstOrNull() ?: return@mapNotNull null
                val box = it.boundingBox()
                Found(
                    kind.categoryName(),
                    kind.score(),
                    DetectRect(box.left / INPUT, box.top / INPUT, box.right / INPUT, box.bottom / INPUT),
                )
            }
            Seen(
                people = MainThing.together(found.filter { it.kind == PERSON }.map { it.box }),
                thing = MainThing.of(found.filter { it.kind != PERSON }),
                subjects = MainThing.subjects(found.filter { it.kind != PERSON }),
                all = found,
            )
        } catch (failure: RuntimeException) {
            Trace.error(Trace.AREA_COACH, "person.failed", failure)
            failed = true
            null
        }
    }

    private fun create(): ObjectDetector? {
        if (broken) return null
        try {
            val options = ObjectDetector.ObjectDetectorOptions.builder()
                .setBaseOptions(BaseOptions.builder().setModelAssetPath(MODEL).setDelegate(Delegate.CPU).build())
                .setRunningMode(RunningMode.IMAGE)
                .setScoreThreshold(SURE)
                .setMaxResults(MOST)
                .build()
            return ObjectDetector.createFromOptions(context, options).also { detector = it }
        } catch (failure: RuntimeException) {
            Trace.error(Trace.AREA_COACH, "person.unavailable", failure)
        } catch (failure: LinkageError) {
            Trace.error(Trace.AREA_COACH, "person.unavailable", failure)
        }
        broken = true
        return null
    }

    override fun close() {
        detector?.close()
        detector = null
    }

    private companion object {
        const val MODEL = "person_detector.tflite"
        const val PERSON = "person"
        const val INPUT = 320
        const val OPAQUE = 0xFF shl 24

        /** Sees 96 of 100 people who fill 2-10% of a photo, and one in 1 of 100 photos without people. */
        const val SURE = 0.4f
        const val MOST = 20
    }
}

/** One thing the detector knows by name; [kind] is a COCO class such as "person" or "potted plant". */
class Found(val kind: String, val score: Float, val box: DetectRect)

internal object MainThing {
    /** What other things stand on or in, rarely what a photo is about. */
    private val FURNITURE = setOf("chair", "couch", "bed", "dining table")

    private val HOUSEHOLD = setOf(
        "toilet", "tv", "laptop", "mouse", "remote", "keyboard", "cell phone", "microwave", "oven", "toaster", "sink",
        "refrigerator", "traffic light", "fire hydrant", "stop sign", "parking meter",
    )
    private const val CLEAR = 0.5f

    fun subjects(found: List<Found>): List<DetectRect> =
        found.filter { it.score >= CLEAR && it.kind !in FURNITURE && it.kind !in HOUSEHOLD }.map { it.box }

    /** The clearest, biggest thing, with others of its kind near its size; or null. */
    fun of(found: List<Found>): DetectRect? {
        val things = found.filter { it.kind !in FURNITURE }
        val main = things.maxByOrNull { it.score * sqrt(it.box.width * it.box.height) } ?: return null
        return together(things.filter { it.kind == main.kind }.map { it.box })
    }

    /** A person is at least this much of the picture; less is too far away to frame. */
    private const val MIN_SHARE = 0.008f

    /** Someone this big next to the biggest one is in the same photo; smaller ones are passers-by. */
    private const val ALSO_IN_IT = 0.25f

    /** One box around everyone who matters, inside the picture, or null. */
    fun together(people: List<DetectRect>): DetectRect? {
        val seen = people.map {
            DetectRect(it.left.coerceIn(0f, 1f), it.top.coerceIn(0f, 1f), it.right.coerceIn(0f, 1f), it.bottom.coerceIn(0f, 1f))
        }.filter { it.width * it.height >= MIN_SHARE }
        val biggest = seen.maxOfOrNull { it.width * it.height } ?: return null
        return seen.filter { it.width * it.height >= ALSO_IN_IT * biggest }.reduce { a, b ->
            DetectRect(minOf(a.left, b.left), minOf(a.top, b.top), maxOf(a.right, b.right), maxOf(a.bottom, b.bottom))
        }
    }
}
