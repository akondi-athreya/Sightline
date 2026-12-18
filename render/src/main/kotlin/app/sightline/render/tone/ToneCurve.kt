package app.sightline.render.tone

import kotlin.math.sqrt

/**
 * Turns a user-drawn tone curve into the 256-entry table the film engine uploads as a ramp texture.
 *
 * The curve is built with monotone cubic (Fritsch-Carlson) interpolation rather than Catmull-Rom.
 * A cubic spline that is only `C1`-continuous overshoots wherever the control points imply a sharp
 * change of slope, and in a tone curve that overshoot is not cosmetic: a point at `y = 0.02` next to
 * a point at `y = 0.9` will ring below zero and above one, clipping shadows to black and blowing
 * highlights while the user sees a smooth ramp in the editor. Limiting the tangents so the
 * interpolant can never leave the box spanned by its neighbouring control points keeps every output
 * inside `[0, 1]` and keeps the curve non-decreasing, which is what a tone curve must be to stay
 * invertible in the highlights.
 */
object ToneCurve {

    /** A 256-entry table matches one byte of precision, so the ramp texture never adds banding. */
    const val LUT_SIZE: Int = 256

    /**
     * Builds the 256-entry table for [points], where each pair is `(input, output)` in `[0, 1]`.
     *
     * Points outside `[0, 1]` are rejected instead of clamped: a control point the user dragged off
     * the graph is a bug in the editor, and silently moving it would make the preview disagree with
     * the handles on screen.
     *
     * When the points do not span the full range the curve is extended flat, which keeps pure black
     * and pure white at whatever the nearest control point says rather than inventing a slope.
     */
    fun buildLut(points: List<Pair<Float, Float>>): FloatArray {
        validate(points)
        val count = points.size
        val xs = FloatArray(count) { points[it].first }
        val ys = FloatArray(count) { points[it].second }
        val tangents = monotoneTangents(xs, ys)
        return FloatArray(LUT_SIZE) { index -> evaluate(xs, ys, tangents, index / (LUT_SIZE - 1).toFloat()) }
    }

    /** The table for a curve that changes nothing, used when a look has no tone curve applied. */
    fun identityLut(): FloatArray =
        FloatArray(LUT_SIZE) { index -> index / (LUT_SIZE - 1).toFloat() }

    private fun validate(points: List<Pair<Float, Float>>) {
        if (points.size < 2) {
            throw IllegalArgumentException(
                "A tone curve needs at least 2 control points, found ${points.size}"
            )
        }
        for (index in points.indices) {
            val x = points[index].first
            val y = points[index].second
            if (x.isNaN() || y.isNaN()) {
                throw IllegalArgumentException(
                    "Control point $index has a NaN coordinate: ($x, $y)"
                )
            }
            if (x < 0f || x > 1f) {
                throw IllegalArgumentException(
                    "Control point $index has x = $x outside [0, 1]"
                )
            }
            if (y < 0f || y > 1f) {
                throw IllegalArgumentException(
                    "Control point $index has y = $y outside [0, 1]"
                )
            }
            if (index > 0) {
                val previousX = points[index - 1].first
                if (x == previousX) {
                    throw IllegalArgumentException(
                        "Control points ${index - 1} and $index share x = $x; x must be strictly increasing"
                    )
                }
                if (x < previousX) {
                    throw IllegalArgumentException(
                        "Control points must be sorted by x, but x = $previousX at index " +
                            "${index - 1} is followed by x = $x at index $index"
                    )
                }
            }
        }
    }

    /**
     * Computes a slope at every control point that cannot make the interpolant overshoot.
     *
     * Interior slopes are the harmonic mean of the neighbouring secants, which is the choice that
     * keeps a flat region flat; the Fritsch-Carlson pass afterwards shrinks any pair of slopes whose
     * ratio would let the cubic leave the box between two points.
     */
    private fun monotoneTangents(xs: FloatArray, ys: FloatArray): FloatArray {
        val count = xs.size
        val intervals = FloatArray(count - 1) { xs[it + 1] - xs[it] }
        val secants = FloatArray(count - 1) { (ys[it + 1] - ys[it]) / intervals[it] }

        val tangents = FloatArray(count)
        tangents[0] = secants[0]
        tangents[count - 1] = secants[count - 2]
        for (index in 1..count - 2) {
            val before = secants[index - 1]
            val after = secants[index]
            if (before * after <= 0f) {
                // A local extremum or a plateau: any slope here would overshoot one of the neighbours.
                tangents[index] = 0f
            } else {
                val weightBefore = 2f * intervals[index] + intervals[index - 1]
                val weightAfter = intervals[index] + 2f * intervals[index - 1]
                tangents[index] = (weightBefore + weightAfter) /
                    (weightBefore / before + weightAfter / after)
            }
        }

        // Fritsch-Carlson limiting. A cubic on one interval stays monotone when both endpoint slopes,
        // measured in units of the secant, are non-negative and satisfy a^2 + b^2 <= 9. Shrinking a
        // slope can only help its neighbours, so a single left-to-right pass is enough.
        for (index in 0..count - 2) {
            val secant = secants[index]
            if (secant == 0f) {
                tangents[index] = 0f
                tangents[index + 1] = 0f
                continue
            }
            var startRatio = tangents[index] / secant
            var endRatio = tangents[index + 1] / secant
            if (startRatio < 0f) {
                tangents[index] = 0f
                startRatio = 0f
            }
            if (endRatio < 0f) {
                tangents[index + 1] = 0f
                endRatio = 0f
            }
            val magnitude = startRatio * startRatio + endRatio * endRatio
            if (magnitude > 9f) {
                val scale = 3f / sqrt(magnitude)
                tangents[index] = scale * startRatio * secant
                tangents[index + 1] = scale * endRatio * secant
            }
        }
        return tangents
    }

    /** Evaluates the cubic Hermite segment containing [x], clamping to the end points. */
    private fun evaluate(
        xs: FloatArray,
        ys: FloatArray,
        tangents: FloatArray,
        x: Float
    ): Float {
        val last = xs.size - 1
        if (x <= xs[0]) {
            return ys[0]
        }
        if (x >= xs[last]) {
            return ys[last]
        }
        var segment = 0
        while (segment < last - 1 && x > xs[segment + 1]) {
            segment++
        }
        val interval = xs[segment + 1] - xs[segment]
        val t = (x - xs[segment]) / interval
        val tSquared = t * t
        val tCubed = tSquared * t
        val h00 = 2f * tCubed - 3f * tSquared + 1f
        val h10 = tCubed - 2f * tSquared + t
        val h01 = -2f * tCubed + 3f * tSquared
        val h11 = tCubed - tSquared
        return h00 * ys[segment] +
            h10 * interval * tangents[segment] +
            h01 * ys[segment + 1] +
            h11 * interval * tangents[segment + 1]
    }
}
