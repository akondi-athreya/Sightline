package app.sightline.coach.find

import app.sightline.coach.detect.DetectRect
import app.sightline.coach.loop.FindRequest
import app.sightline.coach.loop.FrameShape
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Brings the chosen box close around what the phone points at.
 *
 * [FrameCandidates] only has a few sizes and places, and the model that rates them likes big boxes, so a branch
 * in the middle came out lost in nearly the whole screen. The model also outlines whatever is in the middle of
 * the view, known by name or not; here the box is fitted to that (project_docs/04).
 */
internal object SubjectFit {
    /** The outline is a square of [SIDE] x [SIDE] chances that this spot belongs to the thing in the middle. */
    const val SIDE = 32

    /** No spot surer than this: a view, a street or a wall without one clear thing in the middle. */
    const val CLEAR = 0.7f
    private const val PART_OF_IT = 0.15f

    /** Share of the outline that may fall off on each side: loose specks. */
    private const val SPECKS = 0.02f
    private const val SMALLEST = 0.02f

    /** How far off the middle of the screen a thing may be and still be what the phone points at. */
    private const val NEAR = 0.3f

    /** Air on each side, as a share of the thing. */
    private const val AIR = 0.2f

    /** What air missing around the thing costs against the size of the box. */
    private const val CUTTING_AIR = 0.5f

    /** A box this close to the chosen one in size is not worth the change. */
    private const val CLEARLY_SMALLER = 0.95f
    private const val AS_WHOLE = 0.01f

    /** The box around the outlined thing, or null when nothing stands out. */
    fun outline(middle: FloatArray): DetectRect? {
        if (middle.size != SIDE * SIDE || middle.none { it >= CLEAR }) return null
        val columns = FloatArray(SIDE)
        val rows = FloatArray(SIDE)
        for (i in middle.indices) if (middle[i] > PART_OF_IT) {
            columns[i % SIDE]++
            rows[i / SIDE]++
        }
        val (left, right) = ends(columns)
        val (top, bottom) = ends(rows)
        return DetectRect(left, top, right, bottom).takeIf { it.width * it.height >= SMALLEST }
    }

    private fun ends(counts: FloatArray): Pair<Float, Float> {
        val all = counts.sum()
        var sum = 0f
        var first = -1
        for (i in counts.indices) {
            sum += counts[i]
            if (first < 0 && sum >= SPECKS * all) first = i
            if (sum >= (1f - SPECKS) * all) return first / SIDE.toFloat() to (i + 1) / SIDE.toFloat()
        }
        return 0f to 1f
    }

    fun isAimedAt(thing: DetectRect, view: DetectRect): Boolean = thing.width * thing.height >= SMALLEST &&
        abs(thing.cx - view.cx) < NEAR * view.width && abs(thing.cy - view.cy) < NEAR * view.height

    /**
     * The smallest allowed box that holds [thing] with some air, as near to [chosen] as that allows, so a thing that
     * was off the middle of the photo stays there. Null when every smaller box would show less of the thing than
     * [chosen] does, or is not [fine]. Everything in shares of the picture as the camera gives it.
     */
    fun around(
        thing: DetectRect,
        chosen: DetectRect,
        request: FindRequest,
        pictureAspect: Float,
        fine: (DetectRect) -> Boolean,
    ): DetectRect? {
        val view = request.visible
        val left = max(view.left, thing.left - AIR * thing.width)
        val right = min(view.right, thing.right + AIR * thing.width)
        val top = max(max(view.top, FrameCandidates.EDGE), thing.top - AIR * thing.height)
        val bottom = min(min(view.bottom, 1f - FrameCandidates.EDGE), thing.bottom + AIR * thing.height)
        if (right <= left || bottom <= top) return null
        return (request.shape?.let(::listOf) ?: FrameShape.entries).map { shape ->
            val ratio = shape.ratio / pictureAspect
            val widths = FrameCandidates.widths(request, ratio)
            val width = max(right - left, (bottom - top) * ratio).coerceIn(widths)
            val height = width / ratio
            val x = place(left, right, width, chosen.cx)
            val y = place(top, bottom, height, chosen.cy)
            DetectRect(x, y, x + width, y + height)
        }.filter { box ->
            box.width * box.height < CLEARLY_SMALLER * chosen.width * chosen.height &&
                partInside(box, thing) >= partInside(chosen, thing) - AS_WHOLE && fine(box)
        }.minByOrNull { box ->
            box.width * box.height + CUTTING_AIR * (1f - partInside(box, DetectRect(left, top, right, bottom)))
        }
    }

    private fun partInside(box: DetectRect, thing: DetectRect): Float =
        max(0f, min(box.right, thing.right) - max(box.left, thing.left)) *
            max(0f, min(box.bottom, thing.bottom) - max(box.top, thing.top)) / (thing.width * thing.height)

    /** Where a side of length [size] starts so that it covers [from]..[to], with its middle as near to [wanted] as it can. */
    private fun place(from: Float, to: Float, size: Float, wanted: Float): Float {
        val start = if (to - from <= size) (wanted - size / 2).coerceIn(min(to - size, from), from) else (from + to - size) / 2
        return start.coerceIn(FrameCandidates.EDGE, max(FrameCandidates.EDGE, 1f - FrameCandidates.EDGE - size))
    }
}
