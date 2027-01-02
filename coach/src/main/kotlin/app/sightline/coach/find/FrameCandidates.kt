package app.sightline.coach.find

import app.sightline.coach.detect.DetectRect
import app.sightline.coach.loop.FindRequest
import app.sightline.coach.loop.FrameShape

/**
 * Every box the app is allowed to draw: a real photo shape, big enough to stay sharp, small enough
 * to fit the screen once it is in the middle, and close enough to see where it is.
 */
object FrameCandidates {

    /** A smaller box would throw away too much of the sensor. Share of the picture's width or height. */
    const val MIN_WIDTH = 0.4f
    const val MIN_HEIGHT = 0.36f

    /** Room left at the picture's edge, so the lens never has to invent a border. */
    const val EDGE = 0.01f

    private const val SIZES = 4
    private const val STEPS = 5

    /** How much of a box may hang over the edge of the screen. */
    private const val MAX_HIDDEN = 0.3f

    fun all(request: FindRequest, pictureAspect: Float): List<DetectRect> {
        val out = ArrayList<DetectRect>(SIZES * STEPS * STEPS * FrameShape.entries.size)
        for (shape in request.shape?.let(::listOf) ?: FrameShape.entries) {
            // Width over height as shares of the picture.
            val ratio = shape.ratio / pictureAspect
            val widths = widths(request, ratio)
            val widest = widths.endInclusive
            val narrowest = widths.start
            for (size in 0 until SIZES) {
                val width = widest + (narrowest - widest) * size / (SIZES - 1)
                val height = width / ratio
                addPlaces(out, request.visible, width, height)
                if (widest - narrowest < 0.01f) break
            }
        }
        return out
    }

    /** Narrowest to widest allowed box whose width is [ratio] times its height, both as shares of the picture. */
    fun widths(request: FindRequest, ratio: Float): ClosedFloatingPointRange<Float> {
        val widest = minOf(
            request.visible.width * 0.98f,
            request.visible.height * 0.86f * ratio,
            1f - 2 * EDGE,
            (1f - 2 * EDGE) * ratio,
        )
        return maxOf(MIN_WIDTH, MIN_HEIGHT * ratio).coerceAtMost(widest)..widest
    }

    private fun addPlaces(out: MutableList<DetectRect>, visible: DetectRect, width: Float, height: Float) {
        val lowX = maxOf(EDGE, visible.left - width * MAX_HIDDEN)
        val highX = minOf(1f - EDGE, visible.right + width * MAX_HIDDEN) - width
        val lowY = maxOf(EDGE, visible.top - height * MAX_HIDDEN)
        val highY = minOf(1f - EDGE, visible.bottom + height * MAX_HIDDEN) - height
        for (row in 0 until STEPS) for (column in 0 until STEPS) {
            val left = lowX + (highX - lowX) * column / (STEPS - 1)
            val top = lowY + (highY - lowY) * row / (STEPS - 1)
            out.add(DetectRect(left, top, left + width, top + height))
        }
    }
}
