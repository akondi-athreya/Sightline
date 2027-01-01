package app.sightline.coach.scene

import app.sightline.coach.detect.DetectRect
import kotlin.math.hypot

/**
 * How one picture maps onto another: a move, a zoom and a small turn, in pixels of the full-size
 * tracking picture, measured from the picture's centre.
 *
 * x' = a*x - b*y + tx,  y' = b*x + a*y + ty
 */
data class SceneShift(val a: Float, val b: Float, val tx: Float, val ty: Float) {

    val scale: Float get() = hypot(a, b)

    fun mapX(x: Float, y: Float): Float = a * x - b * y + tx

    fun mapY(x: Float, y: Float): Float = b * x + a * y + ty

    /** This shift followed by [next]. */
    fun then(next: SceneShift): SceneShift = SceneShift(
        a = next.a * a - next.b * b,
        b = next.b * a + next.a * b,
        tx = next.mapX(tx, ty),
        ty = next.mapY(tx, ty),
    )

    fun inverse(): SceneShift {
        val d = a * a + b * b
        val ia = a / d
        val ib = -b / d
        return SceneShift(ia, ib, -(ia * tx - ib * ty), -(ib * tx + ia * ty))
    }

    /** The same shift after the lens zooms by [factor] about the picture's centre. */
    fun zoomed(factor: Float): SceneShift = SceneShift(a * factor, b * factor, tx * factor, ty * factor)

    /**
     * Where a box of the first picture sits in the second. The box keeps its shape and stays level:
     * the turn moves its centre, but the saved photo is cut level.
     */
    fun map(box: DetectRect, width: Int, height: Int): DetectRect {
        val x = (box.cx - 0.5f) * width
        val y = (box.cy - 0.5f) * height
        val cx = mapX(x, y) / width + 0.5f
        val cy = mapY(x, y) / height + 0.5f
        val hw = box.width * scale / 2f
        val hh = box.height * scale / 2f
        return DetectRect(cx - hw, cy - hh, cx + hw, cy + hh)
    }

    companion object {
        val NONE = SceneShift(1f, 0f, 0f, 0f)
    }
}
