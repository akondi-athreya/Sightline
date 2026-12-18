package app.sightline.feature_develop.curve

import app.sightline.edit.recipe.CurvePoint
import kotlin.math.abs

/**
 * Pure geometry for the tone-curve editor.
 *
 * Every function here is a total function of its arguments: no exceptions, no
 * mutation of the caller's list, no dependence on Android or Compose. That is
 * deliberate - the same code runs under unit test on the JVM, and it is the only
 * place curve shape is decided, so a bug can be reproduced without a device.
 *
 * WHY monotone-cubic interpolation (Fritsch-Carlson / Fritsch-Butland tangent
 * limiting) rather than a Catmull-Rom or natural spline:
 *
 * A tone curve is a transfer function. Its whole job is to map an input level to
 * an output level. A natural or Catmull-Rom spline will happily swing past the
 * value of its own control points when the points sit close together in x and
 * far apart in y - which is exactly what a user produces when they pull a
 * contrast point hard. Overshoot means that an input level which the user set to
 * pure black comes out at -0.08 and an input they set to white comes out at
 * 1.06. On the render side that is a clipped channel that stays clipped through
 * every later stage, and on the display side it is a halo: bright rings around
 * dark edges, or crushed black blobs in the shadows, from an edit the user never
 * asked for. Monotone-cubic interpolation cannot overshoot by construction - the
 * limited tangents keep each segment monotone between its own endpoints - so
 * sampling stays inside the 0..1 box whenever the control points do.
 *
 * The renderer and the preview both sample through this object, so what the user
 * sees while dragging is bit-for-bit what the export applies.
 */
object CurveMath {

    /** Hard cap on control points per channel. */
    const val MaxPoints: Int = 16

    /** Minimum x distance between two control points. */
    const val MinPointSpacing: Float = 0.01f

    /** Tolerance used by [isIdentity] when deciding a point sits on y = x. */
    private const val IdentityTolerance: Float = 1e-4f

    /**
     * Smallest x step the interpolator will accept between two control points.
     *
     * Two points may legitimately share an x (a step curve). A zero-width
     * segment would divide by zero in the secant slope, so the later point is
     * nudged right by this amount instead. It is far below one screen pixel and
     * far below the 1/256 sampling used by the preview, so the segment renders
     * as a vertical step, which is what the user drew.
     */
    private const val MinDx: Double = 1e-4

    /** Floor for the denominator of a secant slope; belt and braces on top of [MinDx]. */
    private const val MinDxFloor: Double = 1e-9

    /**
     * Inserts a control point, keeping the list sorted by x.
     *
     * Returns the input list unchanged when the edit is not allowed: the curve is
     * already at [MaxPoints], a point already exists within [MinPointSpacing] of
     * [x] (two points at the same x cannot both be dragged and make the curve
     * non-functional), or an argument is NaN. Returning the input unchanged
     * rather than throwing keeps the caller - a pointer-input handler that cannot
     * usefully react to an exception - simple.
     *
     * @param x horizontal position in 0..1, clamped.
     * @param y vertical position in 0..1, clamped.
     */
    fun addPoint(points: List<CurvePoint>, x: Float, y: Float): List<CurvePoint> {
        if (points.size >= MaxPoints) return points
        if (x.isNaN() || y.isNaN()) return points
        if (x.isInfinite() || y.isInfinite()) return points
        val clampedX = x.coerceIn(0f, 1f)
        val clampedY = y.coerceIn(0f, 1f)
        for (point in points) {
            if (abs(point.x - clampedX) < MinPointSpacing) return points
        }
        val inserted = ArrayList<CurvePoint>(points.size + 1)
        inserted.addAll(points)
        inserted.add(CurvePoint(clampedX, clampedY))
        inserted.sortBy { it.x }
        return inserted
    }

    /**
     * Removes the point at [index].
     *
     * The first and the last point are never removable: a curve without its
     * endpoints has no defined value for the black or the white end of the
     * range, and the renderer would have to invent one. The editor therefore
     * keeps the endpoints pinned and lets the user move them in y only.
     *
     * Out-of-range indices return the input unchanged.
     */
    fun removePoint(points: List<CurvePoint>, index: Int): List<CurvePoint> {
        if (index <= 0 || index >= points.lastIndex) return points
        val updated = ArrayList<CurvePoint>(points.size - 1)
        for (i in points.indices) {
            if (i != index) updated.add(points[i])
        }
        return updated
    }

    /**
     * Moves the point at [index] to [y], leaving its x alone.
     *
     * x is fixed on purpose: the points stay sorted, and the curve stays a
     * function of x. y is clamped to 0..1 and then to the y range spanned by the
     * two neighbours, so a point can never cross them. Crossing would make the
     * curve run backwards in y, which is not a function, and the monotone
     * interpolant would be handed a decreasing secant it cannot honour without
     * producing exactly the overshoot described in the class comment.
     *
     * If the input is not sorted, the neighbour bounds can invert; in that case
     * the input is returned unchanged rather than forcing an arbitrary clamp.
     */
    fun movePoint(points: List<CurvePoint>, index: Int, y: Float): List<CurvePoint> {
        if (index < 0 || index > points.lastIndex) return points
        if (y.isNaN() || y.isInfinite()) return points
        val lowerBound = if (index > 0) points[index - 1].y else 0f
        val upperBound = if (index < points.lastIndex) points[index + 1].y else 1f
        if (lowerBound > upperBound) return points
        val clampedY = y.coerceIn(lowerBound, upperBound).coerceIn(0f, 1f)
        val updated = ArrayList<CurvePoint>(points.size)
        for (i in points.indices) {
            updated.add(if (i == index) CurvePoint(points[i].x, clampedY) else points[i])
        }
        return updated
    }

    /**
     * True when the point list draws the identity transfer function.
     *
     * An empty list means "the user has not touched this channel", which is the
     * identity. Otherwise every point must sit on y = x: the monotone interpolant
     * through points on the diagonal is the diagonal itself, so the test is exact
     * without having to sample.
     */
    fun isIdentity(points: List<CurvePoint>): Boolean {
        if (points.isEmpty()) return true
        for (point in points) {
            if (!point.x.isFinite() || !point.y.isFinite()) return false
            if (abs(point.y - point.x) > IdentityTolerance) return false
        }
        return true
    }

    /**
     * Evaluates the curve at [t], with [t] clamped to 0..1.
     *
     * Total by design: an empty list samples the identity, a single point samples
     * that point's value (there is no curve to interpolate), NaN samples the
     * black end, and an out-of-range t samples the nearest end. A UI that calls
     * this from a pointer handler must never be able to crash the editor.
     *
     * The result is clamped to the y range of the segment that contains [t].
     * With correctly limited tangents that clamp never engages; it is kept as a
     * last line of defence so that no future change to the tangent code can put
     * an out-of-range value into the render pipeline.
     */
    fun sample(points: List<CurvePoint>, t: Float): Float {
        val x = if (t.isNaN()) 0f else t.coerceIn(0f, 1f)
        val sanitized = sanitize(points)
        val xs = sanitized.first
        val ys = sanitized.second
        if (xs.isEmpty()) return x
        if (xs.size == 1) return ys[0].toFloat()
        if (x <= xs[0]) return ys[0].toFloat()
        if (x >= xs[xs.size - 1]) return ys[ys.size - 1].toFloat()

        val m = tangents(xs, ys)
        val xd = x.toDouble()
        val segment = segmentIndex(xs, xd)
        val y0 = ys[segment]
        val y1 = ys[segment + 1]
        val value = hermite(
            x0 = xs[segment],
            x1 = xs[segment + 1],
            y0 = y0,
            y1 = y1,
            m0 = m[segment],
            m1 = m[segment + 1],
            x = xd,
        )
        val low = if (y0 < y1) y0 else y1
        val high = if (y0 < y1) y1 else y0
        return value.coerceIn(low, high).toFloat()
    }

    /**
     * Drops non-finite points, clamps the rest into the unit square, sorts by x
     * and guarantees a strictly increasing x axis.
     */
    private fun sanitize(points: List<CurvePoint>): Pair<DoubleArray, DoubleArray> {
        if (points.isEmpty()) return DoubleArray(0) to DoubleArray(0)
        val finite = ArrayList<CurvePoint>(points.size)
        for (point in points) {
            if (!point.x.isFinite() || !point.y.isFinite()) continue
            finite.add(CurvePoint(point.x.coerceIn(0f, 1f), point.y.coerceIn(0f, 1f)))
        }
        if (finite.isEmpty()) return DoubleArray(0) to DoubleArray(0)
        finite.sortBy { it.x }
        val xs = DoubleArray(finite.size)
        val ys = DoubleArray(finite.size)
        for (i in finite.indices) {
            xs[i] = finite[i].x.toDouble()
            ys[i] = finite[i].y.toDouble()
        }
        for (i in 1 until xs.size) {
            if (xs[i] - xs[i - 1] < MinDx) xs[i] = xs[i - 1] + MinDx
        }
        return xs to ys
    }

    /** Index of the segment whose x range contains [x]; the caller has checked the ends. */
    private fun segmentIndex(xs: DoubleArray, x: Double): Int {
        var low = 0
        var high = xs.size - 1
        while (low < high - 1) {
            val mid = (low + high) / 2
            if (xs[mid] <= x) low = mid else high = mid
        }
        return low
    }

    /**
     * Fritsch-Carlson / Fritsch-Butland tangents.
     *
     * Interior tangents are the weighted harmonic mean of the neighbouring
     * secants, which is always between them, and are zeroed where the secants
     * change sign, which pins a local extremum exactly at the control point
     * instead of letting the curve loop past it. Endpoint tangents are limited to
     * three times the adjacent secant, the classic bound above which a cubic
     * Hermite segment is no longer guaranteed monotone.
     */
    private fun tangents(xs: DoubleArray, ys: DoubleArray): DoubleArray {
        val n = xs.size
        val m = DoubleArray(n)
        if (n < 2) return m
        val h = DoubleArray(n - 1)
        val d = DoubleArray(n - 1)
        for (i in 0 until n - 1) {
            h[i] = (xs[i + 1] - xs[i]).coerceAtLeast(MinDxFloor)
            d[i] = (ys[i + 1] - ys[i]) / h[i]
        }
        m[0] = limitEndpointTangent(d[0], d[0])
        m[n - 1] = limitEndpointTangent(d[n - 2], d[n - 2])
        for (i in 1 until n - 1) {
            val previous = d[i - 1]
            val next = d[i]
            if (previous * next <= 0.0) {
                m[i] = 0.0
            } else {
                val w1 = 2.0 * h[i] + h[i - 1]
                val w2 = h[i] + 2.0 * h[i - 1]
                m[i] = (w1 + w2) / (w1 / previous + w2 / next)
            }
        }
        return m
    }

    /** Clamps an endpoint tangent to the monotonicity-safe band around its secant. */
    private fun limitEndpointTangent(tangent: Double, secant: Double): Double {
        if (secant == 0.0) return 0.0
        val limit = 3.0 * secant
        return if (secant > 0.0) tangent.coerceIn(0.0, limit) else tangent.coerceIn(limit, 0.0)
    }

    /** Cubic Hermite basis evaluated on one segment, in normalised segment time u. */
    private fun hermite(
        x0: Double,
        x1: Double,
        y0: Double,
        y1: Double,
        m0: Double,
        m1: Double,
        x: Double,
    ): Double {
        val h = x1 - x0
        if (h <= 0.0) return y0
        val u = ((x - x0) / h).coerceIn(0.0, 1.0)
        val u2 = u * u
        val u3 = u2 * u
        val h00 = 2.0 * u3 - 3.0 * u2 + 1.0
        val h10 = u3 - 2.0 * u2 + u
        val h01 = -2.0 * u3 + 3.0 * u2
        val h11 = u3 - u2
        return h00 * y0 + h10 * h * m0 + h01 * y1 + h11 * h * m1
    }
}
