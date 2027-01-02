package app.sightline.coach.find

import app.sightline.coach.detect.DetectRect
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/** The old photographers' rules for a person in a photo. Boxes are fractions of the picture. */
internal object PersonRules {
    private const val THIRD = 1f / 3f
    private const val GOLDEN = 0.382f

    /** 0..1: how well [box] treats [person]: whole, with air above the head, near a third line. */
    fun score(box: DetectRect, person: DetectRect): Float {
        val kept = overlap(box, person) / (person.width * person.height)
        // A person cut by the picture itself can't be shown whole; only the sides we cut count.
        val headCut = box.top > person.top + 0.02f
        return 0.45f * kept * kept +
            0.20f * placement(box, person) +
            0.15f * headroom(box, person.top) +
            0.10f * sideSpace(box, person) +
            0.10f * ((overlap(box, person) / (box.width * box.height) - 0.05f) / 0.10f).coerceIn(0f, 1f) -
            if (headCut) 0.4f else 0f
    }

    /** Near a third line or golden line crossing. */
    private fun placement(box: DetectRect, person: DetectRect): Float {
        val x = (person.cx - box.left) / box.width
        val y = (person.cy - box.top) / box.height
        val sideways = if (x > 0.5f) 1f - x else x
        val down = if (y > 0.5f) 1f - y else y
        val off = min(hypot(sideways - THIRD, down - THIRD), hypot(sideways - GOLDEN, down - GOLDEN)) / 0.15f
        return exp(-off * off)
    }

    /** Some air above the head, not a whole sky. */
    private fun headroom(box: DetectRect, head: Float): Float {
        val gap = (head - box.top) / box.height
        return when {
            gap <= 0f -> 0f
            gap < 0.06f -> gap / 0.06f
            gap <= 0.20f -> 1f
            else -> max(0f, 1f - (gap - 0.20f) / 0.40f)
        }
    }

    /** Not squeezed against one side, nor lost at the far end of an empty photo. */
    private fun sideSpace(box: DetectRect, person: DetectRect): Float {
        val left = (person.left - box.left) / box.width
        val right = (box.right - person.right) / box.width
        val squeezed = max(0f, 0.04f - min(left, right)) / 0.04f
        val empty = max(0f, max(left, right) - 0.55f) / 0.45f
        return (1f - squeezed * 0.7f - empty * 0.9f).coerceIn(0f, 1f)
    }

    private fun overlap(a: DetectRect, b: DetectRect): Float =
        max(0f, min(a.right, b.right) - max(a.left, b.left)) * max(0f, min(a.bottom, b.bottom) - max(a.top, b.top))
}
