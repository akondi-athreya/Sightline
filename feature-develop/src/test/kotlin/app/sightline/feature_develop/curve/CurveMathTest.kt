package app.sightline.feature_develop.curve

import app.sightline.edit.recipe.CurvePoint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Tests for the curve maths.
 *
 * The no-overshoot test is the reason this file exists: an overshooting curve is
 * the defect that shows up as a halo around dark edges in the exported image, and
 * it is invisible in the editor because the editor samples the same broken curve.
 */
class CurveMathTest {

    private val identity = listOf(CurvePoint(0f, 0f), CurvePoint(1f, 1f))
    private val tolerance = 1e-4f

    @Test
    fun identityInIdentityOut() {
        assertTrue(CurveMath.isIdentity(identity))
        assertTrue(CurveMath.isIdentity(emptyList()))

        var i = 0
        while (i <= 100) {
            val t = i / 100f
            assertEquals(t, CurveMath.sample(identity, t), tolerance)
            i += 1
        }
    }

    @Test
    fun identityIsFalseForAnEditedCurve() {
        val lifted = listOf(CurvePoint(0f, 0.1f), CurvePoint(1f, 1f))
        assertFalse(CurveMath.isIdentity(lifted))

        val midpoint = listOf(CurvePoint(0f, 0f), CurvePoint(0.5f, 0.7f), CurvePoint(1f, 1f))
        assertFalse(CurveMath.isIdentity(midpoint))
    }

    @Test
    fun addPointKeepsXSorted() {
        var points = CurveMath.addPoint(identity, 0.8f, 0.9f)
        points = CurveMath.addPoint(points, 0.3f, 0.1f)
        points = CurveMath.addPoint(points, 0.55f, 0.5f)

        assertEquals(5, points.size)
        assertEquals(
            listOf(0f, 0.3f, 0.55f, 0.8f, 1f),
            points.map { it.x },
        )
    }

    @Test
    fun addPointRejectsDuplicateXWithinThreshold() {
        val points = CurveMath.addPoint(identity, 0.5f, 0.5f)
        assertEquals(3, points.size)

        // 0.005 is inside the 0.01 window, so this is a duplicate.
        val rejected = CurveMath.addPoint(points, 0.505f, 0.3f)
        assertEquals(3, rejected.size)
        assertEquals(0.5f, rejected[1].y, tolerance)

        // 0.02 is outside it, so this is a new point.
        val accepted = CurveMath.addPoint(points, 0.52f, 0.3f)
        assertEquals(4, accepted.size)
    }

    @Test
    fun addPointEnforcesSixteenPointCap() {
        var points = identity
        var i = 1
        while (i <= 14) {
            points = CurveMath.addPoint(points, i / 16f, i / 16f)
            i += 1
        }
        assertEquals(CurveMath.MaxPoints, points.size)
        assertEquals(16, points.size)

        val overflow = CurveMath.addPoint(points, 0.999f, 0.5f)
        assertEquals(16, overflow.size)
        assertEquals(points, overflow)
    }

    @Test
    fun addPointClampsToUnitSquare() {
        val high = CurveMath.addPoint(identity, 0.5f, 7f)
        assertEquals(3, high.size)
        assertEquals(1f, high[1].y, tolerance)

        val low = CurveMath.addPoint(identity, 0.5f, -7f)
        assertEquals(3, low.size)
        assertEquals(0f, low[1].y, tolerance)

        // Clamping x to an end lands on the endpoint, which is a duplicate x, so
        // the point is refused rather than stacked on top of the endpoint.
        assertEquals(identity, CurveMath.addPoint(identity, -3f, 0.5f))
        assertEquals(identity, CurveMath.addPoint(identity, 9f, 0.5f))
    }

    @Test
    fun firstAndLastPointCannotBeRemoved() {
        val points = listOf(CurvePoint(0f, 0f), CurvePoint(0.4f, 0.2f), CurvePoint(1f, 1f))

        assertEquals(points, CurveMath.removePoint(points, 0))
        assertEquals(points, CurveMath.removePoint(points, points.lastIndex))
        assertEquals(points, CurveMath.removePoint(points, -1))
        assertEquals(points, CurveMath.removePoint(points, 99))

        val middle = CurveMath.removePoint(points, 1)
        assertEquals(2, middle.size)
        assertEquals(0f, middle[0].x, tolerance)
        assertEquals(1f, middle[1].x, tolerance)

        // A two-point curve has nothing left to remove.
        assertEquals(middle, CurveMath.removePoint(middle, 1))
    }

    @Test
    fun movePointCannotCrossItsNeighbour() {
        val points = listOf(CurvePoint(0f, 0.2f), CurvePoint(0.5f, 0.5f), CurvePoint(1f, 0.8f))

        val pushedUp = CurveMath.movePoint(points, 1, 0.95f)
        assertEquals(0.8f, pushedUp[1].y, tolerance)

        val pushedDown = CurveMath.movePoint(points, 1, -0.4f)
        assertEquals(0.2f, pushedDown[1].y, tolerance)

        val inRange = CurveMath.movePoint(points, 1, 0.65f)
        assertEquals(0.65f, inRange[1].y, tolerance)

        // The endpoints are bounded by their single neighbour, never by the frame.
        val firstUp = CurveMath.movePoint(points, 0, 0.9f)
        assertEquals(0.5f, firstUp[0].y, tolerance)
        val lastDown = CurveMath.movePoint(points, 2, 0.1f)
        assertEquals(0.5f, lastDown[2].y, tolerance)
    }

    @Test
    fun movePointLeavesXAndOtherPointsAlone() {
        val points = listOf(CurvePoint(0f, 0f), CurvePoint(0.5f, 0.5f), CurvePoint(1f, 1f))
        val moved = CurveMath.movePoint(points, 1, 0.7f)

        assertEquals(0.5f, moved[1].x, tolerance)
        assertEquals(points[0], moved[0])
        assertEquals(points[2], moved[2])
        // The input list is not mutated.
        assertEquals(0.5f, points[1].y, tolerance)
    }

    /**
     * The step curve from the acceptance criteria: two points share an x, which
     * is the hardest case for the interpolator because the secant slope there is
     * unbounded. Nothing may leave 0..1.
     */
    @Test
    fun stepLikeCurveNeverOvershoots() {
        val step = listOf(
            CurvePoint(0f, 0f),
            CurvePoint(0.5f, 0f),
            CurvePoint(0.5f, 1f),
            CurvePoint(1f, 1f),
        )
        assertSamplesStayInUnitInterval(step)
    }

    /**
     * A hard contrast curve: the two inner points are 0.1 apart in x and 0.96
     * apart in y. A Catmull-Rom spline overshoots this badly (down to about -0.1
     * and up to about 1.1); the monotone interpolant must not.
     */
    @Test
    fun hardContrastCurveNeverOvershoots() {
        val hard = listOf(
            CurvePoint(0f, 0f),
            CurvePoint(0.45f, 0.02f),
            CurvePoint(0.55f, 0.98f),
            CurvePoint(1f, 1f),
        )
        assertSamplesStayInUnitInterval(hard)
    }

    /** A single steep step between two neighbours, the shape a posterising edit makes. */
    @Test
    fun closelySpacedPointsNeverOvershoot() {
        val crowded = listOf(
            CurvePoint(0f, 0f),
            CurvePoint(0.2f, 0.1f),
            CurvePoint(0.21f, 0.9f),
            CurvePoint(0.22f, 0.1f),
            CurvePoint(1f, 1f),
        )
        assertSamplesStayInUnitInterval(crowded)
    }

    @Test
    fun monotoneCurveStaysMonotoneAfterSampling() {
        val points = listOf(
            CurvePoint(0f, 0f),
            CurvePoint(0.25f, 0.1f),
            CurvePoint(0.5f, 0.4f),
            CurvePoint(0.75f, 0.8f),
            CurvePoint(1f, 1f),
        )
        var previous = CurveMath.sample(points, 0f)
        var i = 1
        while (i <= 256) {
            val value = CurveMath.sample(points, i / 256f)
            assertTrue(
                "curve decreased at sample $i: $previous then $value",
                value >= previous - tolerance,
            )
            previous = value
            i += 1
        }
    }

    @Test
    fun monotoneCurveWithFlatRunStaysMonotone() {
        val points = listOf(
            CurvePoint(0f, 0f),
            CurvePoint(0.3f, 0.3f),
            CurvePoint(0.6f, 0.3f),
            CurvePoint(1f, 1f),
        )
        var previous = CurveMath.sample(points, 0f)
        var i = 1
        while (i <= 256) {
            val value = CurveMath.sample(points, i / 256f)
            assertTrue("curve decreased at sample $i", value >= previous - tolerance)
            previous = value
            i += 1
        }
    }

    @Test
    fun degenerateInputsReturnSaneValues() {
        // Empty: the identity.
        assertEquals(0.5f, CurveMath.sample(emptyList(), 0.5f), tolerance)
        assertEquals(0f, CurveMath.sample(emptyList(), 0f), tolerance)
        assertEquals(1f, CurveMath.sample(emptyList(), 1f), tolerance)

        // One point: that point's value, everywhere.
        val single = listOf(CurvePoint(0.5f, 0.3f))
        assertEquals(0.3f, CurveMath.sample(single, 0f), tolerance)
        assertEquals(0.3f, CurveMath.sample(single, 0.5f), tolerance)
        assertEquals(0.3f, CurveMath.sample(single, 1f), tolerance)

        // NaN in, sane out - no exception, no NaN out.
        assertEquals(0f, CurveMath.sample(identity, Float.NaN), tolerance)
        assertFalse(CurveMath.sample(identity, Float.NaN).isNaN())

        // Out of range in x: the nearest end.
        assertEquals(0f, CurveMath.sample(identity, -5f), tolerance)
        assertEquals(1f, CurveMath.sample(identity, 5f), tolerance)
        assertEquals(1f, CurveMath.sample(identity, Float.POSITIVE_INFINITY), tolerance)

        // NaN coordinates are dropped, not propagated.
        val withNaN = listOf(CurvePoint(0f, 0f), CurvePoint(Float.NaN, 0.5f), CurvePoint(1f, 1f))
        assertFalse(CurveMath.sample(withNaN, 0.5f).isNaN())
        assertEquals(0.5f, CurveMath.sample(withNaN, 0.5f), 0.05f)

        // The mutating operations are total too.
        assertEquals(identity, CurveMath.addPoint(identity, Float.NaN, 0.5f))
        assertEquals(identity, CurveMath.movePoint(identity, 0, Float.NaN))
        assertEquals(emptyList<CurvePoint>(), CurveMath.removePoint(emptyList(), 0))
        assertEquals(identity, CurveMath.movePoint(identity, 7, 0.5f))
    }

    /** Samples the curve densely and asserts every sample is a valid output level. */
    private fun assertSamplesStayInUnitInterval(points: List<CurvePoint>) {
        var i = 0
        while (i <= 256) {
            val value = CurveMath.sample(points, i / 256f)
            assertFalse("sample $i was NaN", value.isNaN())
            assertTrue("sample $i exceeded 1: $value", value <= 1f)
            assertTrue("sample $i dropped below 0: $value", value >= 0f)
            i += 1
        }
    }
}
