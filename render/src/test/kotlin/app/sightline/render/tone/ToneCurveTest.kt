package app.sightline.render.tone

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ToneCurveTest {

    /** Returns the message of the IllegalArgumentException [block] is expected to throw. */
    private fun failureMessage(block: () -> Unit): String {
        try {
            block()
        } catch (expected: IllegalArgumentException) {
            return expected.message ?: ""
        }
        throw AssertionError("Expected IllegalArgumentException, but nothing was thrown")
    }

    private fun points(vararg pairs: Pair<Float, Float>): List<Pair<Float, Float>> =
        pairs.toList()

    @Test
    fun identityControlPointsProduceALinearRamp() {
        val lut = ToneCurve.buildLut(points(0f to 0f, 1f to 1f))

        assertEquals(ToneCurve.LUT_SIZE, lut.size)
        for (index in 0 until ToneCurve.LUT_SIZE) {
            assertEquals(index / 255f, lut[index], 1e-6f)
        }
    }

    @Test
    fun identityLutMatchesTheIdentityCurve() {
        val identity = ToneCurve.identityLut()
        val built = ToneCurve.buildLut(points(0f to 0f, 1f to 1f))

        assertEquals(ToneCurve.LUT_SIZE, identity.size)
        for (index in 0 until ToneCurve.LUT_SIZE) {
            assertEquals(built[index], identity[index], 1e-6f)
        }
    }

    @Test
    fun monotoneStepCurveNeverDecreasesAndNeverExceedsOne() {
        val lut = ToneCurve.buildLut(
            points(
                0f to 0f,
                0.4f to 0.02f,
                0.45f to 0.9f,
                0.6f to 0.92f,
                1f to 1f
            )
        )

        for (index in 0 until ToneCurve.LUT_SIZE) {
            assertTrue("lut[$index] = ${lut[index]} is below 0", lut[index] >= -1e-6f)
            assertTrue("lut[$index] = ${lut[index]} is above 1", lut[index] <= 1f + 1e-6f)
        }
        for (index in 0 until ToneCurve.LUT_SIZE - 1) {
            assertTrue(
                "curve decreases between $index (${lut[index]}) and ${index + 1} (${lut[index + 1]})",
                lut[index + 1] >= lut[index] - 1e-6f
            )
        }
    }

    @Test
    fun sCurveStaysInsideTheUnitRangeAtEveryEntry() {
        val control = points(
            0f to 0f,
            0.25f to 0.05f,
            0.5f to 0.5f,
            0.75f to 0.95f,
            1f to 1f
        )

        val lut = ToneCurve.buildLut(control)

        assertEquals(ToneCurve.LUT_SIZE, lut.size)
        for (index in 0 until ToneCurve.LUT_SIZE) {
            // The steep segment between 0.25 and 0.5 is where a spline with unconstrained tangents
            // rings above 1.0 and below 0.0.
            assertTrue("lut[$index] = ${lut[index]} overshoots above 1", lut[index] <= 1f + 1e-6f)
            assertTrue("lut[$index] = ${lut[index]} overshoots below 0", lut[index] >= -1e-6f)
        }
        assertEquals(0f, lut[0], 1e-6f)
        assertEquals(1f, lut[ToneCurve.LUT_SIZE - 1], 1e-6f)
        assertEquals(0.5f, lut[128], 0.01f)
    }

    @Test
    fun curveThroughExtremeStepStaysBetweenItsNeighbours() {
        // A near-vertical step: any cubic without tangent limiting produces a visible halo here.
        val lut = ToneCurve.buildLut(
            points(
                0f to 0f,
                0.5f to 0f,
                0.51f to 1f,
                1f to 1f
            )
        )

        for (index in 0 until ToneCurve.LUT_SIZE) {
            assertTrue("lut[$index] = ${lut[index]} overshoots", lut[index] >= -1e-6f)
            assertTrue("lut[$index] = ${lut[index]} overshoots", lut[index] <= 1f + 1e-6f)
        }
        for (index in 0 until ToneCurve.LUT_SIZE - 1) {
            assertTrue(
                "curve decreases at $index",
                lut[index + 1] >= lut[index] - 1e-6f
            )
        }
    }

    @Test
    fun valuesOutsideTheControlPointRangeAreHeldFlat() {
        val lut = ToneCurve.buildLut(points(0.25f to 0.25f, 0.75f to 0.75f))

        assertEquals(0.25f, lut[0], 1e-6f)
        assertEquals(0.25f, lut[32], 1e-6f)
        assertEquals(0.75f, lut[ToneCurve.LUT_SIZE - 1], 1e-6f)
        // Entry 128 sits at x = 128/255, which is inside the identity stretch.
        assertEquals(128 / 255f, lut[128], 1e-6f)
    }

    @Test
    fun duplicateXIsRejected() {
        val message = failureMessage {
            ToneCurve.buildLut(points(0f to 0f, 0.5f to 0.2f, 0.5f to 0.8f, 1f to 1f))
        }

        assertTrue("message was: $message", message.contains("share x = 0.5"))
    }

    @Test
    fun unsortedXIsRejected() {
        val message = failureMessage {
            ToneCurve.buildLut(points(0f to 0f, 0.8f to 0.6f, 0.3f to 0.2f, 1f to 1f))
        }

        assertTrue("message was: $message", message.contains("sorted by x"))
    }

    @Test
    fun nanCoordinateIsRejected() {
        val message = failureMessage {
            ToneCurve.buildLut(points(0f to 0f, 0.5f to Float.NaN, 1f to 1f))
        }

        assertTrue("message was: $message", message.contains("NaN"))
        assertTrue("message was: $message", message.contains("Control point 1"))
    }

    @Test
    fun tooFewControlPointsIsRejected() {
        val message = failureMessage { ToneCurve.buildLut(points(0.5f to 0.5f)) }

        assertTrue("message was: $message", message.contains("at least 2"))
    }

    @Test
    fun controlPointOutsideTheUnitSquareIsRejected() {
        val message = failureMessage {
            ToneCurve.buildLut(points(0f to 0f, 0.5f to 1.4f, 1f to 1f))
        }

        assertTrue("message was: $message", message.contains("outside [0, 1]"))
    }
}
