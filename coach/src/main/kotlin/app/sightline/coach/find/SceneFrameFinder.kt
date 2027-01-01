package app.sightline.coach.find

import app.sightline.coach.detect.DetectRect
import app.sightline.coach.loop.FindRequest
import app.sightline.coach.loop.FrameFinder
import app.sightline.coach.loop.SceneView
import app.sightline.trace.Trace
import java.util.Locale
import kotlin.math.ln

/** Rates boxes of one picture; higher is better. Null when it cannot look at this picture. */
fun interface CropRanker {
    fun rate(scene: SceneView, boxes: List<DetectRect>): FloatArray?
}

/**
 * Chooses the photo: [FrameCandidates] says what is allowed, the trained [ranker] says what looks
 * good in any scene, and a few rules protect a person from being cut in half.
 *
 * Without a ranker the rules alone still frame people.
 */
class SceneFrameFinder(private val ranker: CropRanker? = null, private val judge: SceneJudge? = null) : FrameFinder {

    override fun find(scene: SceneView, request: FindRequest): DetectRect? {
        val person = scene.subject?.clamped()
            ?.takeIf { it.width > 0.02f && it.height > 0.02f }
            // Someone who fills the whole picture can't be framed inside it; the model alone decides.
            ?.takeIf { it.width < FILLS || it.height < FILLS }
        val pictureAspect = if (scene.turns % 2 == 0) scene.gray.aspect else 1f / scene.gray.aspect
        val boxes = FrameCandidates.all(request, pictureAspect).map { it.rotatedQuarterTurns(scene.turns) }
        if (boxes.isEmpty()) return null
        if (person == null && !request.asked && !isWorthIt(scene)) return null
        val ratings = try {
            ranker?.rate(scene, boxes)?.takeIf { it.size == boxes.size }
        } catch (failure: RuntimeException) {
            Trace.error(Trace.AREA_COACH, "ranker.failed", failure, "using the rules alone")
            null
        }
        if (ratings == null && person == null) return null

        val best = boxes.indices.maxByOrNull { total(boxes[it], ratings?.get(it), person) } ?: return null
        val rating = ratings?.get(best)
        Trace.info(
            Trace.AREA_COACH,
            "finder.best",
            String.format(Locale.ROOT, "of %d boxes, rating=%s person=%s", boxes.size, rating, person != null),
        )
        if (rating != null && person == null && rating < GOOD_ENOUGH) return null
        return boxes[best].rotatedQuarterTurns(-scene.turns)
    }

    private fun isWorthIt(scene: SceneView): Boolean {
        val rating = try {
            judge?.rate(scene)
        } catch (failure: RuntimeException) {
            Trace.error(Trace.AREA_COACH, "judge.failed", failure, "every scene is good enough")
            null
        } ?: return true
        Trace.info(Trace.AREA_COACH, "scene.rated", String.format(Locale.ROOT, "%.2f, needs %.2f", rating, WORTH_A_PHOTO))
        return rating >= WORTH_A_PHOTO
    }

    private fun total(box: DetectRect, rating: Float?, person: DetectRect?): Float {
        var sum = (rating ?: 0f) + SIZE_WEIGHT * ln(box.width * box.height)
        if (person != null) sum += PERSON_WEIGHT * PersonRules.score(box, person)
        return sum
    }

    companion object {
        /** Below this rating a scene without people gets "Try another spot" instead of a poor box. */
        const val GOOD_ENOUGH = -0.35f

        /**
         * Turns down a plain doorway from the first real phone (4.03) and a flat wall (3.88); three of
         * four photos by photographers pass, and someone who taps gets a box anyway.
         */
        const val WORTH_A_PHOTO = 4.1f

        private const val FILLS = 0.95f
        private const val PERSON_WEIGHT = 2f

        /** Between two boxes that look equally good, the bigger one keeps more of the sensor. */
        private const val SIZE_WEIGHT = 0.4f
    }
}
