package app.sightline.coach.detect

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure JVM tests for the detection maths.
 *
 * WHY these live in a plain JUnit test and not an instrumented one: the three functions
 * under test take numbers and return numbers. They do not touch Android, ML Kit, a clock or
 * a camera, so they can be proven with kotlinc and JUnit on a laptop in a second - and they
 * are the part of the detector that a real device would make hardest to debug, because a
 * wrong box looks like a badly drawn overlay rather than a maths error.
 *
 * The class that wraps them, `MlKitSubjectDetector`, needs Android plus a model and is not
 * covered here; see its KDoc.
 */
class DetectionMathTest {

    // ---------------------------------------------------------------- largestRegionToRect

    @Test
    fun largestRegionToRect_picksTheLargestByArea() {
        val small = box(left = 0f, top = 0f, right = 10f, bottom = 10f, confidence = 0.9f)
        val large = box(left = 0f, top = 0f, right = 40f, bottom = 40f, confidence = 0.1f)
        val medium = box(left = 0f, top = 0f, right = 20f, bottom = 20f, confidence = 0.5f)

        val chosen = largestRegionToRect(listOf(small, large, medium))

        assertSame(large, chosen)
    }

    @Test
    fun largestRegionToRect_equalAreas_prefersHigherConfidence() {
        val lowConfidence = box(left = 0f, top = 0f, right = 20f, bottom = 20f, confidence = 0.2f)
        val highConfidence = box(left = 50f, top = 50f, right = 70f, bottom = 70f, confidence = 0.8f)

        val chosen = largestRegionToRect(listOf(lowConfidence, highConfidence))

        assertSame(highConfidence, chosen)
    }

    @Test
    fun largestRegionToRect_equalAreaAndConfidence_prefersFirstIndex() {
        val first = box(left = 0f, top = 0f, right = 20f, bottom = 20f, confidence = 0.5f)
        val second = box(left = 30f, top = 30f, right = 50f, bottom = 50f, confidence = 0.5f)
        val third = box(left = 60f, top = 60f, right = 80f, bottom = 80f, confidence = 0.5f)

        val chosen = largestRegionToRect(listOf(first, second, third))

        assertSame(first, chosen)
    }

    @Test
    fun largestRegionToRect_equalAreaAndConfidence_isDeterministicAcrossOrder() {
        val a = box(left = 0f, top = 0f, right = 20f, bottom = 20f, confidence = 0.5f)
        val b = box(left = 30f, top = 30f, right = 50f, bottom = 50f, confidence = 0.5f)

        assertSame(a, largestRegionToRect(listOf(a, b)))
        assertSame(b, largestRegionToRect(listOf(b, a)))
    }

    @Test
    fun largestRegionToRect_emptyList_returnsNull() {
        assertNull(largestRegionToRect(emptyList()))
    }

    // -------------------------------------------------------------------------- normalise

    @Test
    fun normalise_centredHalfSizeBox_mapsToQuarterToThreeQuarters() {
        val centred = box(left = 50f, top = 25f, right = 150f, bottom = 75f)

        val rect = normalise(centred, imageWidth = 200, imageHeight = 100)

        // Exact, not approximate: 50/200, 150/200, 25/100 and 75/100 are all exact in
        // binary floating point, so a zero delta is the honest assertion.
        assertEquals(0.25f, rect.left, 0f)
        assertEquals(0.25f, rect.top, 0f)
        assertEquals(0.75f, rect.right, 0f)
        assertEquals(0.75f, rect.bottom, 0f)
        assertTrue(rect.isValid())
    }

    @Test
    fun normalise_boxPartlyOutside_clampsToUnitSquare() {
        val overflowing = box(left = -20f, top = 10f, right = 120f, bottom = 90f)

        val rect = normalise(overflowing, imageWidth = 100, imageHeight = 100)

        assertEquals(0f, rect.left, 0f)
        assertEquals(0.1f, rect.top, 1e-6f)
        assertEquals(1f, rect.right, 0f)
        assertEquals(0.9f, rect.bottom, 1e-6f)
        assertTrue(rect.isValid())
    }

    @Test
    fun normalise_boxEntirelyOutside_collapsesToZeroArea() {
        val outside = box(left = 200f, top = 200f, right = 300f, bottom = 300f)

        val rect = normalise(outside, imageWidth = 100, imageHeight = 100)

        assertEquals(0f, rect.width, 0f)
        assertEquals(0f, rect.height, 0f)
        assertFalse(rect.isValid())
    }

    @Test
    fun normalise_zeroWidth_returnsInvalid() {
        val rect = normalise(box(0f, 0f, 10f, 10f), imageWidth = 0, imageHeight = 100)

        assertFalse(rect.isValid())
        assertFalse(rect.hasFiniteCoordinates())
    }

    @Test
    fun normalise_zeroHeight_returnsInvalid() {
        val rect = normalise(box(0f, 0f, 10f, 10f), imageWidth = 100, imageHeight = 0)

        assertFalse(rect.isValid())
        assertFalse(rect.hasFiniteCoordinates())
    }

    // ------------------------------------------------------------------- normaliseUpright

    @Test
    fun normaliseUpright_quarterTurn_swapsTheDimensions() {
        // A buffer 200 wide and 100 tall, rotated 90 degrees, is 100 wide and 200 tall
        // upright - so a box covering half of each upright axis is 0.25..0.75 either way,
        // but only if the dimensions were swapped.
        val halfOfUpright = box(left = 25f, top = 50f, right = 75f, bottom = 150f)

        val rect = normaliseUpright(halfOfUpright, 200, 100, rotationDegrees = 90)

        assertEquals(0.25f, rect.left, 0f)
        assertEquals(0.25f, rect.top, 0f)
        assertEquals(0.75f, rect.right, 0f)
        assertEquals(0.75f, rect.bottom, 0f)
    }

    @Test
    fun normaliseUpright_uprightRotation_doesNotSwap() {
        val rect = normaliseUpright(box(50f, 25f, 150f, 75f), 200, 100, rotationDegrees = 0)

        assertEquals(0.25f, rect.left, 0f)
        assertEquals(0.75f, rect.right, 0f)
    }

    @Test
    fun normaliseUpright_halfTurn_doesNotSwap() {
        assertEquals(
            normalise(box(50f, 25f, 150f, 75f), 200, 100),
            normaliseUpright(box(50f, 25f, 150f, 75f), 200, 100, rotationDegrees = 180),
        )
    }

    @Test
    fun normaliseUpright_negativeQuarterTurn_swapsLikeItsPositiveEquivalent() {
        // -90 degrees is 270 degrees once normalised modulo a full turn, so it swaps.
        assertEquals(
            normaliseUpright(box(25f, 50f, 75f, 150f), 200, 100, rotationDegrees = 270),
            normaliseUpright(box(25f, 50f, 75f, 150f), 200, 100, rotationDegrees = -90),
        )
        assertEquals(0.25f, normaliseUpright(box(25f, 50f, 75f, 150f), 200, 100, -90).left, 0f)
    }

    // --------------------------------------------------------------------------- shouldRun

    @Test
    fun shouldRun_atExactBoundary_runs() {
        assertTrue(shouldRun(lastRunMs = 1_000L, nowMs = 1_100L, minIntervalMs = 100L))
    }

    @Test
    fun shouldRun_beforeBoundary_doesNotRun() {
        assertFalse(shouldRun(lastRunMs = 1_000L, nowMs = 1_099L, minIntervalMs = 100L))
    }

    @Test
    fun shouldRun_afterBoundary_runs() {
        assertTrue(shouldRun(lastRunMs = 1_000L, nowMs = 1_250L, minIntervalMs = 100L))
    }

    @Test
    fun shouldRun_backwardsClock_runs() {
        // A restarted frame stream must not freeze the detector forever.
        assertTrue(shouldRun(lastRunMs = 5_000L, nowMs = 10L, minIntervalMs = 100L))
    }

    @Test
    fun shouldRun_neverRunSentinel_runs() {
        assertTrue(shouldRun(lastRunMs = Long.MIN_VALUE, nowMs = 0L, minIntervalMs = 100L))
        assertTrue(shouldRun(lastRunMs = Long.MIN_VALUE, nowMs = Long.MAX_VALUE, minIntervalMs = 100L))
    }

    @Test
    fun shouldRun_zeroInterval_alwaysRuns() {
        assertTrue(shouldRun(lastRunMs = 1_000L, nowMs = 1_000L, minIntervalMs = 0L))
    }

    // -------------------------------------------------------------------------------- box()

    /** Builds a [DetectionBox] without repeating the four field names at every call site. */
    private fun box(
        left: Float,
        top: Float,
        right: Float,
        bottom: Float,
        confidence: Float = DetectionBox.UNSCORED,
    ): DetectionBox = DetectionBox(
        left = left,
        top = top,
        right = right,
        bottom = bottom,
        confidence = confidence,
    )
}
