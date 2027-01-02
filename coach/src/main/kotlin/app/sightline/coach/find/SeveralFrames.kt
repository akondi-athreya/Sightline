package app.sightline.coach.find

import app.sightline.coach.detect.DetectRect
import app.sightline.coach.detect.Found
import app.sightline.trace.Trace
import java.util.Locale
import kotlin.math.max
import kotlin.math.min

/** A finished photo, as the models want to see it. */
interface WholePhoto {
    /** Width over height. */
    val aspect: Float

    /** The part inside [area] in colour, squeezed to [size] x [size], packed 0xRRGGBB. */
    fun colour(area: DetectRect, size: Int): IntArray
}

/** What [SeveralFrames] asks the models. */
interface PhotoJudge {
    /** Everything the detector knows by name in the photo. */
    fun things(photo: WholePhoto): List<Found>

    /** Framing and worth of each box, seen within the whole photo; null when the model can't run. */
    fun rate(photo: WholePhoto, boxes: List<DetectRect>): Ratings?

    /** Worth of one box looked at on its own, as the photo it would become. */
    fun worth(photo: WholePhoto, box: DetectRect): Float?
}

/**
 * Finds the good photos inside one photo: up to [MOST] that show different things.
 *
 * Two looks. The first rates a few hundred boxes within the whole photo and keeps a dozen that don't
 * overlap much. The second looks at each of those as a photo of its own, because a box next to
 * something beautiful also gets a good mark in the first look (project_docs/04).
 */
class SeveralFrames(private val judge: PhotoJudge) {

    /** The best first. Empty when nothing but the whole photo is worth keeping. */
    fun find(photo: WholePhoto, stopped: () -> Boolean = { false }): List<DetectRect> {
        val things = judge.things(photo)
        val boxes = boxes(photo.aspect)
        val ratings = judge.rate(photo, boxes)?.takeIf { it.worth.size == boxes.size } ?: return emptyList()
        val harm = FloatArray(boxes.size) { harm(boxes[it], things) }
        val first = FloatArray(boxes.size) { 0.5f * ratings.framing[it] + ratings.worth[it] - harm[it] }

        class Look(val box: DetectRect, val value: Float)
        val looks = ArrayList<Look>()
        for (i in boxes.indices.sortedByDescending { first[it] }) {
            if (looks.size == LOOKS || stopped()) break
            if (looks.any { alike(it.box, boxes[i]) > SAME_PLACE }) continue
            val worth = judge.worth(photo, boxes[i]) ?: return emptyList()
            looks.add(Look(boxes[i], worth - HARM_AGAIN * harm[i]))
        }

        val out = ArrayList<DetectRect>()
        for (look in looks.sortedByDescending { it.value }) {
            if (look.value < GOOD || out.size == MOST) break
            if (out.none { alike(it, look.box) > OVERLAP || within(it, look.box) > SHARED }) out.add(look.box)
        }
        Trace.info(
            Trace.AREA_COACH,
            "frames.found",
            String.format(
                Locale.ROOT, "%d of %d looks, %d boxes, %d things, values=%s", out.size, looks.size, boxes.size, things.size,
                looks.map { it.value }.sortedDescending().joinToString(" ") { String.format(Locale.ROOT, "%.2f", it) },
            ),
        )
        return out
    }

    companion object {
        const val MOST = 4
        private const val LOOKS = 12
        private const val SAME_PLACE = 0.3f
        private const val OVERLAP = 0.2f
        private const val SHARED = 0.45f
        private const val HARM_AGAIN = 0.7f

        /** Worth a photo of its own. Stricter than [SceneFrameFinder.WORTH_A_PHOTO]: most parts of a photo are not (project_docs/04). */
        internal const val GOOD = 1.2f

        /** Bigger than this, it is nearly the photo they already have. */
        private const val BIGGEST_AREA = 0.5f
        private val SIZES = floatArrayOf(0.8f, 0.667f, 0.533f, 0.422f)
        private const val STEPS = 5
        private const val EDGE = 0.01f
        private val SHAPES = floatArrayOf(3f / 4f, 4f / 5f, 1f, 9f / 16f, 4f / 3f)

        /** Living things must not be cut in half; the rest may be, though it is not as nice. */
        private val LIVING = setOf("person", "bird", "cat", "dog", "horse", "sheep", "cow", "elephant", "bear", "zebra", "giraffe")

        internal fun boxes(aspect: Float): List<DetectRect> {
            val out = ArrayList<DetectRect>()
            for (shape in SHAPES) {
                val ratio = shape / aspect
                val widest = min(1f - 2 * EDGE, (1f - 2 * EDGE) * ratio)
                for (size in SIZES) {
                    val width = widest * size
                    val height = width / ratio
                    if (width * height > BIGGEST_AREA) continue
                    for (row in 0 until STEPS) for (column in 0 until STEPS) {
                        val left = EDGE + (1f - 2 * EDGE - width) * column / (STEPS - 1)
                        val top = EDGE + (1f - 2 * EDGE - height) * row / (STEPS - 1)
                        out.add(DetectRect(left, top, left + width, top + height))
                    }
                }
            }
            return out
        }

        /** How badly [box] cuts through things. */
        internal fun harm(box: DetectRect, things: List<Found>): Float {
            var sum = 0f
            for (found in things) {
                val it = found.box
                val area = it.width * it.height
                if (area < 0.003f) continue
                val inside = shared(box, it) / area
                if (found.kind in LIVING) {
                    if (inside in 0.03f..0.92f && !(found.kind == "person" && isHalfLength(box, it))) sum += 5f
                } else if (inside in 0.08f..0.9f && shared(box, it) > 0.05f * box.width * box.height) {
                    sum += 0.4f
                }
            }
            return sum
        }

        /** Head and shoulders, or down to the waist: the one good way to cut a person. */
        private fun isHalfLength(box: DetectRect, person: DetectRect): Boolean =
            person.top >= box.top && person.left >= box.left - 0.01f && person.right <= box.right + 0.01f &&
                (box.bottom - person.top) / person.height in 0.35f..0.7f

        private fun shared(a: DetectRect, b: DetectRect): Float =
            max(0f, min(a.right, b.right) - max(a.left, b.left)) * max(0f, min(a.bottom, b.bottom) - max(a.top, b.top))

        private fun alike(a: DetectRect, b: DetectRect): Float {
            val shared = shared(a, b)
            return shared / (a.width * a.height + b.width * b.height - shared)
        }

        /** How much of the smaller one lies in the other. */
        private fun within(a: DetectRect, b: DetectRect): Float = shared(a, b) / min(a.width * a.height, b.width * b.height)
    }
}
