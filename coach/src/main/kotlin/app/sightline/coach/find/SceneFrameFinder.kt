package app.sightline.coach.find

import app.sightline.coach.detect.DetectRect
import app.sightline.coach.loop.FindRequest
import app.sightline.coach.loop.FrameFinder
import app.sightline.coach.loop.SceneView
import app.sightline.trace.Trace
import java.util.Locale
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min

/**
 * What the model thinks of each box of one picture; higher is better.
 *
 * @property framing how well the box is framed, compared with other boxes of the same picture.
 * @property worth how much it is worth a photo at all, comparable between pictures. 0 is an
 *   ordinary snapshot.
 */
class Ratings(val framing: FloatArray, val worth: FloatArray)

/** Rates boxes of one picture. Null when it cannot look at this picture. */
fun interface CropRanker {
    fun rate(scene: SceneView, boxes: List<DetectRect>): Ratings?
}

/**
 * Chooses the photo: [FrameCandidates] says what is allowed, the trained [ranker] says what looks
 * good in any scene and whether it is worth a photo, and a few rules protect a person from being
 * cut in half.
 *
 * Without a ranker the rules alone still frame people.
 */
class SceneFrameFinder(private val ranker: CropRanker? = null) : FrameFinder {

    override fun find(scene: SceneView, request: FindRequest): DetectRect? {
        val person = scene.subject?.clamped()
            ?.takeIf { it.width > 0.02f && it.height > 0.02f }
            // Someone who fills the whole picture can't be framed inside it; the model alone decides.
            ?.takeIf { it.width < FILLS || it.height < FILLS }
        val thing = if (person == null) scene.thing?.clamped()?.takeIf { it.width > 0.02f && it.height > 0.02f } else null
        val pictureAspect = if (scene.turns % 2 == 0) scene.gray.aspect else 1f / scene.gray.aspect
        val allowed = FrameCandidates.all(request, pictureAspect)
        val fresh = allowed.filter { box -> request.avoid.none { alike(box, it) > SAME_BOX } }
        val boxes = fresh.ifEmpty { allowed }.map { it.rotatedQuarterTurns(scene.turns) }
        if (boxes.isEmpty()) return null
        val ratings = try {
            ranker?.rate(scene, boxes)?.takeIf { it.framing.size == boxes.size && it.worth.size == boxes.size }
        } catch (failure: RuntimeException) {
            Trace.error(Trace.AREA_COACH, "ranker.failed", failure, "using the rules alone")
            null
        }
        if (ratings == null && person == null) return null

        val best = boxes.indices.maxByOrNull { total(boxes[it], it, ratings, person, thing) } ?: return null
        val worth = ratings?.worth?.get(best)
        val needed = when {
            person != null -> WORTH_WITH_A_PERSON
            scene.subjects.any { isSubjectOf(boxes[best], it) } -> WORTH_WITH_A_SUBJECT
            else -> WORTH_A_PHOTO
        }
        Trace.info(
            Trace.AREA_COACH,
            "finder.best",
            String.format(
                Locale.ROOT, "of %d boxes, framing=%s worth=%s needs=%.2f asked=%s person=%s",
                boxes.size, ratings?.framing?.get(best), worth, needed, request.asked, person != null,
            ),
        )
        if (worth != null && worth < needed && !request.asked) return null
        return boxes[best].rotatedQuarterTurns(-scene.turns)
    }

    private fun total(box: DetectRect, index: Int, ratings: Ratings?, person: DetectRect?, thing: DetectRect?): Float {
        var sum = SIZE_WEIGHT * ln(box.width * box.height)
        if (ratings != null) sum += ratings.framing[index] + WORTH_WEIGHT * ratings.worth[index]
        if (person != null) sum += PERSON_WEIGHT * PersonRules.score(box, person)
        if (thing != null) sum += THING_WEIGHT * showing(box, thing)
        return sum
    }

    /** 0..1: the thing is whole, and big enough in the photo to be what it is about. */
    private fun showing(box: DetectRect, thing: DetectRect): Float {
        val shared = shared(box, thing)
        val whole = shared / (thing.width * thing.height)
        return 0.5f * whole * whole + 0.5f * (shared / (box.width * box.height) / ENOUGH_OF_IT).coerceAtMost(1f)
    }

    /** Nearly whole in the photo and not lost in it. */
    private fun isSubjectOf(box: DetectRect, thing: DetectRect): Boolean {
        val shared = shared(box, thing)
        return thing.width > 0f && thing.height > 0f &&
            shared > 0.85f * thing.width * thing.height && shared >= 0.1f * box.width * box.height
    }

    private fun shared(a: DetectRect, b: DetectRect): Float =
        max(0f, min(a.right, b.right) - max(a.left, b.left)) * max(0f, min(a.bottom, b.bottom) - max(a.top, b.top))

    /** Shared area over joint area: 1 for the same box, 0 for boxes that don't touch. */
    private fun alike(a: DetectRect, b: DetectRect): Float {
        val shared = shared(a, b)
        return shared / (a.width * a.height + b.width * b.height - shared)
    }

    companion object {
        /**
         * Turns down 84 of 100 dull pictures and keeps 83 of 100 good ones (project_docs/04). Lower shows
         * boxes more often; someone who asks gets one anyway.
         */
        const val WORTH_A_PHOTO = -0.1f

        /** A single bottle or cat on a plain background is a photo, though the model finds it a bit plain. */
        const val WORTH_WITH_A_SUBJECT = -0.7f

        /** People are worth a photo in plain places too; about nine in ten snapshots of people pass. */
        const val WORTH_WITH_A_PERSON = -1f

        private const val WORTH_WEIGHT = 0.5f
        private const val THING_WEIGHT = 1f

        /** A thing that fills this much of the photo is clearly what it is about. */
        private const val ENOUGH_OF_IT = 0.35f
        private const val FILLS = 0.95f
        private const val PERSON_WEIGHT = 2f

        /** Between two boxes that look equally good, the bigger one keeps more of the sensor. */
        private const val SIZE_WEIGHT = 0.2f

        /** Boxes more alike than this are the same photo to the eye. */
        private const val SAME_BOX = 0.55f
    }
}
