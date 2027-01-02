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
 * @property worth how much it is worth a photo at all, comparable between pictures. Bare walls come out
 *   near -1, see [SceneFrameFinder.WORTH_A_PHOTO] for what is good.
 * @property middle the outline of whatever is in the middle of the picture, see [SubjectFit.outline]; null when not asked for.
 */
class Ratings(val framing: FloatArray, val worth: FloatArray, val middle: FloatArray? = null)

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

        val view = request.visible.rotatedQuarterTurns(scene.turns)
        val totals = FloatArray(boxes.size) {
            total(boxes[it], it, ratings, person, thing) - if (person == null) AIM_WEIGHT * offAim(boxes[it], view) else 0f
        }
        val first = boxes.indices.maxByOrNull { totals[it] } ?: return null
        fun needed(index: Int) = when {
            person != null -> WORTH_WITH_A_PERSON
            scene.subjects.any { isSubjectOf(boxes[index], it) } -> WORTH_WITH_A_SUBJECT
            else -> WORTH_A_PHOTO
        }
        fun good(index: Int) = ratings == null || ratings.worth[index] >= needed(index)
        // The best view of the whole scene can be dull while a tighter one of the bottle in it is not.
        val best = when {
            good(first) -> first
            person != null -> null
            else -> boxes.indices
                .filter { box -> scene.subjects.any { isSubjectOf(boxes[box], it) } && good(box) }
                .maxByOrNull { totals[it] }
        } ?: first.takeIf { request.asked }
        val told = best ?: first
        val chosen = best?.let { boxes[it].rotatedQuarterTurns(-scene.turns) }
        val closer = if (chosen == null || person != null || ratings == null) null else closer(chosen, told, scene, boxes, ratings, request, pictureAspect)
        Trace.info(
            Trace.AREA_COACH,
            "finder.best",
            String.format(
                Locale.ROOT, "of %d boxes, framing=%s worth=%s needs=%.2f asked=%s person=%s second=%s closer=%s",
                boxes.size, ratings?.framing?.get(told), ratings?.worth?.get(told), needed(told), request.asked, person != null,
                best != null && best != first, closer != null,
            ),
        )
        return closer ?: chosen
    }

    /**
     * [chosen], which is box [index], brought close around what the phone points at. Null when nothing stands out,
     * they don't want that box again, or the model finds the nearest box it rated clearly worse framed.
     */
    private fun closer(
        chosen: DetectRect,
        index: Int,
        scene: SceneView,
        boxes: List<DetectRect>,
        ratings: Ratings,
        request: FindRequest,
        pictureAspect: Float,
    ): DetectRect? {
        val thing = ratings.middle?.let(SubjectFit::outline)?.rotatedQuarterTurns(-scene.turns)
            ?.takeIf { SubjectFit.isAimedAt(it, request.visible) } ?: return null
        return SubjectFit.around(thing, chosen, request, pictureAspect) { box ->
            val seen = box.rotatedQuarterTurns(scene.turns)
            val nearest = boxes.indices.maxBy { alike(boxes[it], seen) }
            ratings.framing[nearest] >= ratings.framing[index] - WORSE_FRAMED && request.avoid.none { alike(box, it) > SAME_BOX }
        }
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

    /**
     * How far [box] is from where the phone points, the middle of the screen. The detector doesn't know a branch
     * or a wall flower, but the person pointing at one does.
     */
    private fun offAim(box: DetectRect, view: DetectRect): Float {
        val x = (box.cx - view.cx) / view.width
        val y = (box.cy - view.cy) / view.height
        return x * x + y * y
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
         * With the two limits below: turns down 83 of 100 dull internet photos and keeps 93 of 100 good ones
         * (project_docs/04). Lower shows boxes more often; someone who asks gets one anyway.
         */
        const val WORTH_A_PHOTO = 0.5f

        /** A single bottle or cat on a plain background is a photo, though the model finds it a bit plain. */
        const val WORTH_WITH_A_SUBJECT = 0.2f

        /** People are worth a photo in plain places too; all 28 good test photos of people pass. */
        const val WORTH_WITH_A_PERSON = 0f

        private const val WORTH_WEIGHT = 0.5f
        private const val THING_WEIGHT = 4f

        /** A box a quarter of the screen off the middle loses 1, about what separates a good frame from a fair one. */
        private const val AIM_WEIGHT = 16f

        /** A thing that fills this much of the photo is clearly what it is about. */
        private const val ENOUGH_OF_IT = 0.35f
        private const val FILLS = 0.95f
        private const val PERSON_WEIGHT = 2f

        /** Between two boxes that look equally good, the bigger one keeps more of the sensor. */
        private const val SIZE_WEIGHT = 0.2f

        /** Coming closer may cost this much framing. At 0.5 people's ratings don't drop (project_docs/04); 1 is tighter but they do. */
        private const val WORSE_FRAMED = 0.5f

        /** Boxes more alike than this are the same photo to the eye. */
        private const val SAME_BOX = 0.55f
    }
}
