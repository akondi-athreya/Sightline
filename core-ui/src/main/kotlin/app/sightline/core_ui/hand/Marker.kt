package app.sightline.core_ui.hand

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.PathMeasure
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.unit.dp

/** The marker pen strokes, drawn by hand once and stretched over whatever they go around. */
object Marker {

    // One point per pair, as fractions of the box: start, then three per curve.
    private val OUTER = listOf(
        floatArrayOf(
            0.05f, 0.012f, 0.32f, -0.014f, 0.66f, 0.016f, 0.985f, -0.002f,
            1.02f, 0.28f, 0.97f, 0.64f, 0.998f, 0.985f,
            0.67f, 1.016f, 0.31f, 0.976f, 0.008f, 1.002f,
            -0.026f, 0.69f, 0.028f, 0.33f, 0.002f, -0.018f,
        ),
    )
    private val INNER = listOf(
        floatArrayOf(-0.03f, 0.028f, 0.3f, 0.012f, 0.72f, -0.02f, 1.02f, 0.02f),
        floatArrayOf(0.962f, -0.02f, 0.985f, 0.36f, 1.022f, 0.68f, 0.972f, 1.018f),
        floatArrayOf(0.03f, 0.972f, 0.008f, 0.64f, -0.018f, 0.28f, 0.026f, 0.02f),
        floatArrayOf(0.016f, 0.984f, 0.3f, 1.018f, 0.5f, 0.99f, 0.72f, 1.008f),
    )

    private fun stretched(strokes: List<FloatArray>, box: Rect): Path {
        val path = Path()
        for (s in strokes) {
            fun x(i: Int) = box.left + s[i] * box.width
            fun y(i: Int) = box.top + s[i + 1] * box.height
            path.moveTo(x(0), y(0))
            for (i in 2 until s.size step 6) path.cubicTo(x(i), y(i), x(i + 2), y(i + 2), x(i + 4), y(i + 4))
        }
        return path
    }

    /** The first [share] of a pen stroke, as if it is still being drawn. */
    private fun drawn(path: Path, share: Float): Path {
        if (share >= 1f) return path
        val out = Path()
        val measure = PathMeasure()
        measure.setPath(path, false)
        measure.getSegment(0f, measure.length * share, out, true)
        return out
    }

    private fun DrawScope.pen(width: Float, dashed: Boolean = false) = Stroke(
        width.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round,
        pathEffect = if (dashed) PathEffect.dashPathEffect(floatArrayOf(12.dp.toPx(), 12.dp.toPx())) else null,
    )

    /**
     * The scribbled yellow box around [box]; [ink] runs 0 to 1 while it draws itself.
     *
     * @param thick 1 for the one box of the camera, less where several share a picture.
     * @param dashed for a photo that would be a little soft.
     */
    fun DrawScope.markerBox(box: Rect, ink: Float = 1f, color: Color = Hand.Yellow, thick: Float = 1f, dashed: Boolean = false) {
        if (ink <= 0f) return
        val outer = drawn(stretched(OUTER, box), ink)
        translate(1.dp.toPx(), 3.dp.toPx()) { drawPath(outer, Color.Black.copy(alpha = 0.4f), style = pen(8f * thick, dashed)) }
        drawPath(outer, color, style = pen(6.5f * thick, dashed))
        if (dashed) return
        // The quick second pass starts when the first is half way round.
        val second = ((ink - 0.5f) * 2f).coerceIn(0f, 1f)
        if (second > 0f) for (stroke in INNER) {
            drawPath(drawn(stretched(listOf(stroke), box), second), color, style = pen(3.5f * thick))
        }
    }

    /** Four white corners: where the yellow box has to go. */
    fun DrawScope.cornerMarks(box: Rect, alpha: Float = 1f) {
        if (alpha <= 0f) return
        val u = 1.dp.toPx()
        val path = Path()
        fun corner(x: Float, y: Float, a: Float, b: Float) {
            path.moveTo(x + a * 27 * u, y + u)
            path.cubicTo(x + a * 18 * u, y - u, x + a * 8 * u, y + u, x, y)
            path.cubicTo(x + u, y + b * 9 * u, x - u, y + b * 18 * u, x + u, y + b * 27 * u)
        }
        corner(box.left, box.top, 1f, 1f)
        corner(box.right, box.top, -1f, 1f)
        corner(box.left, box.bottom, 1f, -1f)
        corner(box.right, box.bottom, -1f, -1f)
        translate(u, u) { drawPath(path, Color.Black.copy(alpha = 0.45f * alpha), style = pen(4f)) }
        drawPath(path, Hand.White.copy(alpha = 0.95f * alpha), style = pen(3f))
    }

    /** A hand-drawn arrow filling the canvas, pointing right when [degrees] is 0, down at 90. */
    fun DrawScope.arrow(degrees: Float, color: Color = Hand.White) {
        val u = size.minDimension / 84f
        val path = Path().apply {
            moveTo(6 * u, 46 * u)
            cubicTo(26 * u, 37 * u, 52 * u, 38 * u, 77 * u, 42 * u)
            moveTo(57 * u, 22 * u)
            cubicTo(63 * u, 30 * u, 70 * u, 37 * u, 78 * u, 42 * u)
            cubicTo(69 * u, 48 * u, 62 * u, 56 * u, 58 * u, 64 * u)
        }
        rotate(degrees, Offset(42 * u, 42 * u)) {
            translate(0f, 2 * u) { drawPath(path, Color.Black.copy(alpha = 0.45f), style = Stroke(8 * u, cap = StrokeCap.Round, join = StrokeJoin.Round)) }
            drawPath(path, color, style = Stroke(6 * u, cap = StrokeCap.Round, join = StrokeJoin.Round))
        }
    }
}
