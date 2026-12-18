package app.sightline.coach.detect

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Truth table for [FrameMapper].
 *
 * CONVENTION UNDER TEST (matches the KDoc on [FrameMapper]): rotations are CLOCKWISE rotations of
 * the image content about the centre of the unit square, applied as sensor rotation, then display
 * rotation, then horizontal mirroring for a front-facing camera, then the preview scale mapping.
 * "Top-left" therefore means low x and low y, and a clockwise quarter turn sends it to top-right.
 *
 * The expected numbers below are not produced by the implementation under test: they come from a
 * separately written float32 reference, so a change in the mapping has to be a deliberate change
 * in two places.
 */
class FrameMapperTest {

    // ---------------------------------------------------------------------------------------
    // Fixtures
    // ---------------------------------------------------------------------------------------

    private val sensorOrientations = intArrayOf(0, 90, 180, 270)
    private val displayRotations = intArrayOf(0, 90, 180, 270)
    private val facings = booleanArrayOf(false, true)
    private val scaleTypes = arrayOf(PreviewScaleType.FILL_CENTER, PreviewScaleType.FIT_CENTER)

    /** Off-centre, non-square, exactly representable in binary floating point. */
    private val mismatchedBounds = DetectRect(0.0625f, 0.125f, 0.4375f, 0.625f)

    /** A square sensor and a square view, so the scale step is the identity. */
    private val squareAspect = 1f

    /** A 4:3 sensor shown in a 9:16 view: the realistic mismatched case. */
    private val mismatchedSensorAspect = 4f / 3f
    private val mismatchedViewAspect = 9f / 16f

    /** Centred by construction: cx == cy == 0.5f. */
    private val centredBounds = DetectRect(0.25f, 0.25f, 0.75f, 0.75f)

    // ---------------------------------------------------------------------------------------
    // 1. The 64-combination matrix, against an independent reference table
    // ---------------------------------------------------------------------------------------

    /**
     * One row of four floats per combination, ordered by sensor orientation, then display
     * rotation, then facing (back before front), then scale type (fill before fit).
     */
    private val mismatchedTable: FloatArray = floatArrayOf(
        0f, 0.125f, 0.351851851f, 0.625f,
        0.0625f, 0.341796875f, 0.4375f, 0.552734375f,
        0.648148119f, 0.125f, 1f, 0.625f,
        0.5625f, 0.341796875f, 0.9375f, 0.552734375f,
        0.333333343f, 0.0625f, 1f, 0.4375f,
        0.375f, 0.171875f, 0.875f, 0.453125f,
        0f, 0.0625f, 0.666666687f, 0.4375f,
        0.125f, 0.171875f, 0.625f, 0.453125f,
        0.648148119f, 0.375f, 1f, 0.875f,
        0.5625f, 0.447265625f, 0.9375f, 0.658203125f,
        0f, 0.375f, 0.351851851f, 0.875f,
        0.0625f, 0.447265625f, 0.4375f, 0.658203125f,
        0f, 0.5625f, 0.666666687f, 0.9375f,
        0.125f, 0.546875f, 0.625f, 0.828125f,
        0.333333343f, 0.5625f, 1f, 0.9375f,
        0.375f, 0.546875f, 0.875f, 0.828125f,
        0.333333343f, 0.0625f, 1f, 0.4375f,
        0.375f, 0.171875f, 0.875f, 0.453125f,
        0f, 0.0625f, 0.666666687f, 0.4375f,
        0.125f, 0.171875f, 0.625f, 0.453125f,
        0.648148119f, 0.375f, 1f, 0.875f,
        0.5625f, 0.447265625f, 0.9375f, 0.658203125f,
        0f, 0.375f, 0.351851851f, 0.875f,
        0.0625f, 0.447265625f, 0.4375f, 0.658203125f,
        0f, 0.5625f, 0.666666687f, 0.9375f,
        0.125f, 0.546875f, 0.625f, 0.828125f,
        0.333333343f, 0.5625f, 1f, 0.9375f,
        0.375f, 0.546875f, 0.875f, 0.828125f,
        0f, 0.125f, 0.351851851f, 0.625f,
        0.0625f, 0.341796875f, 0.4375f, 0.552734375f,
        0.648148119f, 0.125f, 1f, 0.625f,
        0.5625f, 0.341796875f, 0.9375f, 0.552734375f,
        0.648148119f, 0.375f, 1f, 0.875f,
        0.5625f, 0.447265625f, 0.9375f, 0.658203125f,
        0f, 0.375f, 0.351851851f, 0.875f,
        0.0625f, 0.447265625f, 0.4375f, 0.658203125f,
        0f, 0.5625f, 0.666666687f, 0.9375f,
        0.125f, 0.546875f, 0.625f, 0.828125f,
        0.333333343f, 0.5625f, 1f, 0.9375f,
        0.375f, 0.546875f, 0.875f, 0.828125f,
        0f, 0.125f, 0.351851851f, 0.625f,
        0.0625f, 0.341796875f, 0.4375f, 0.552734375f,
        0.648148119f, 0.125f, 1f, 0.625f,
        0.5625f, 0.341796875f, 0.9375f, 0.552734375f,
        0.333333343f, 0.0625f, 1f, 0.4375f,
        0.375f, 0.171875f, 0.875f, 0.453125f,
        0f, 0.0625f, 0.666666687f, 0.4375f,
        0.125f, 0.171875f, 0.625f, 0.453125f,
        0f, 0.5625f, 0.666666687f, 0.9375f,
        0.125f, 0.546875f, 0.625f, 0.828125f,
        0.333333343f, 0.5625f, 1f, 0.9375f,
        0.375f, 0.546875f, 0.875f, 0.828125f,
        0f, 0.125f, 0.351851851f, 0.625f,
        0.0625f, 0.341796875f, 0.4375f, 0.552734375f,
        0.648148119f, 0.125f, 1f, 0.625f,
        0.5625f, 0.341796875f, 0.9375f, 0.552734375f,
        0.333333343f, 0.0625f, 1f, 0.4375f,
        0.375f, 0.171875f, 0.875f, 0.453125f,
        0f, 0.0625f, 0.666666687f, 0.4375f,
        0.125f, 0.171875f, 0.625f, 0.453125f,
        0.648148119f, 0.375f, 1f, 0.875f,
        0.5625f, 0.447265625f, 0.9375f, 0.658203125f,
        0f, 0.375f, 0.351851851f, 0.875f,
        0.0625f, 0.447265625f, 0.4375f, 0.658203125f,
    )

    /** Same ordering, but for a square sensor in a square view: all values are exact. */
    private val squareTable: FloatArray = floatArrayOf(
        0.0625f, 0.125f, 0.4375f, 0.625f,
        0.0625f, 0.125f, 0.4375f, 0.625f,
        0.5625f, 0.125f, 0.9375f, 0.625f,
        0.5625f, 0.125f, 0.9375f, 0.625f,
        0.375f, 0.0625f, 0.875f, 0.4375f,
        0.375f, 0.0625f, 0.875f, 0.4375f,
        0.125f, 0.0625f, 0.625f, 0.4375f,
        0.125f, 0.0625f, 0.625f, 0.4375f,
        0.5625f, 0.375f, 0.9375f, 0.875f,
        0.5625f, 0.375f, 0.9375f, 0.875f,
        0.0625f, 0.375f, 0.4375f, 0.875f,
        0.0625f, 0.375f, 0.4375f, 0.875f,
        0.125f, 0.5625f, 0.625f, 0.9375f,
        0.125f, 0.5625f, 0.625f, 0.9375f,
        0.375f, 0.5625f, 0.875f, 0.9375f,
        0.375f, 0.5625f, 0.875f, 0.9375f,
        0.375f, 0.0625f, 0.875f, 0.4375f,
        0.375f, 0.0625f, 0.875f, 0.4375f,
        0.125f, 0.0625f, 0.625f, 0.4375f,
        0.125f, 0.0625f, 0.625f, 0.4375f,
        0.5625f, 0.375f, 0.9375f, 0.875f,
        0.5625f, 0.375f, 0.9375f, 0.875f,
        0.0625f, 0.375f, 0.4375f, 0.875f,
        0.0625f, 0.375f, 0.4375f, 0.875f,
        0.125f, 0.5625f, 0.625f, 0.9375f,
        0.125f, 0.5625f, 0.625f, 0.9375f,
        0.375f, 0.5625f, 0.875f, 0.9375f,
        0.375f, 0.5625f, 0.875f, 0.9375f,
        0.0625f, 0.125f, 0.4375f, 0.625f,
        0.0625f, 0.125f, 0.4375f, 0.625f,
        0.5625f, 0.125f, 0.9375f, 0.625f,
        0.5625f, 0.125f, 0.9375f, 0.625f,
        0.5625f, 0.375f, 0.9375f, 0.875f,
        0.5625f, 0.375f, 0.9375f, 0.875f,
        0.0625f, 0.375f, 0.4375f, 0.875f,
        0.0625f, 0.375f, 0.4375f, 0.875f,
        0.125f, 0.5625f, 0.625f, 0.9375f,
        0.125f, 0.5625f, 0.625f, 0.9375f,
        0.375f, 0.5625f, 0.875f, 0.9375f,
        0.375f, 0.5625f, 0.875f, 0.9375f,
        0.0625f, 0.125f, 0.4375f, 0.625f,
        0.0625f, 0.125f, 0.4375f, 0.625f,
        0.5625f, 0.125f, 0.9375f, 0.625f,
        0.5625f, 0.125f, 0.9375f, 0.625f,
        0.375f, 0.0625f, 0.875f, 0.4375f,
        0.375f, 0.0625f, 0.875f, 0.4375f,
        0.125f, 0.0625f, 0.625f, 0.4375f,
        0.125f, 0.0625f, 0.625f, 0.4375f,
        0.125f, 0.5625f, 0.625f, 0.9375f,
        0.125f, 0.5625f, 0.625f, 0.9375f,
        0.375f, 0.5625f, 0.875f, 0.9375f,
        0.375f, 0.5625f, 0.875f, 0.9375f,
        0.0625f, 0.125f, 0.4375f, 0.625f,
        0.0625f, 0.125f, 0.4375f, 0.625f,
        0.5625f, 0.125f, 0.9375f, 0.625f,
        0.5625f, 0.125f, 0.9375f, 0.625f,
        0.375f, 0.0625f, 0.875f, 0.4375f,
        0.375f, 0.0625f, 0.875f, 0.4375f,
        0.125f, 0.0625f, 0.625f, 0.4375f,
        0.125f, 0.0625f, 0.625f, 0.4375f,
        0.5625f, 0.375f, 0.9375f, 0.875f,
        0.5625f, 0.375f, 0.9375f, 0.875f,
        0.0625f, 0.375f, 0.4375f, 0.875f,
        0.0625f, 0.375f, 0.4375f, 0.875f,
    )

    @Test
    fun everyCombinationMatchesTheReferenceTable() {
        var index = 0
        for (sensor in sensorOrientations) {
            for (display in displayRotations) {
                for (front in facings) {
                    for (scale in scaleTypes) {
                        val offset = index * 4
                        val expected = DetectRect(
                            mismatchedTable[offset],
                            mismatchedTable[offset + 1],
                            mismatchedTable[offset + 2],
                            mismatchedTable[offset + 3],
                        )
                        val actual = FrameMapper.sensorToScreen(
                            bounds = mismatchedBounds,
                            sensorOrientationDegrees = sensor,
                            displayRotationDegrees = display,
                            isFrontFacing = front,
                            scaleType = scale,
                            sensorAspect = mismatchedSensorAspect,
                            viewAspect = mismatchedViewAspect,
                        )
                        assertRectEquals(label(sensor, display, front, scale), expected, actual, TABLE_DELTA)
                        index++
                    }
                }
            }
        }
        assertTrue("the matrix must cover all 64 combinations, got $index", index == 64)
    }

    /**
     * The same 64 combinations with a square sensor in a square view. Every value here is a
     * dyadic rational, so the scale step is the exact identity and the whole result is asserted
     * with ZERO tolerance - no approximation anywhere in the rotation or the mirror.
     */
    @Test
    fun everyCombinationMatchesExactlyWhenAspectsAreSquare() {
        var index = 0
        for (sensor in sensorOrientations) {
            for (display in displayRotations) {
                for (front in facings) {
                    for (scale in scaleTypes) {
                        val offset = index * 4
                        val expected = DetectRect(
                            squareTable[offset],
                            squareTable[offset + 1],
                            squareTable[offset + 2],
                            squareTable[offset + 3],
                        )
                        val actual = FrameMapper.sensorToScreen(
                            bounds = mismatchedBounds,
                            sensorOrientationDegrees = sensor,
                            displayRotationDegrees = display,
                            isFrontFacing = front,
                            scaleType = scale,
                            sensorAspect = squareAspect,
                            viewAspect = squareAspect,
                        )
                        assertRectEquals(label(sensor, display, front, scale), expected, actual, 0f)
                        index++
                    }
                }
            }
        }
        assertTrue("the matrix must cover all 64 combinations, got $index", index == 64)
    }

    // ---------------------------------------------------------------------------------------
    // 2. The centred-rect invariant
    // ---------------------------------------------------------------------------------------

    /**
     * A centred rect must stay centred under all 64 combinations, including the ones where the
     * preview crops it in half. This is the assertion that catches a broken transform instantly:
     * any stray translation, a mirror applied about the wrong axis, or a crop offset with the
     * wrong sign moves the centre off 0.5f.
     */
    @Test
    fun centredRectStaysCentredInAllSixtyFourCombinations() {
        var checked = 0
        for (sensor in sensorOrientations) {
            for (display in displayRotations) {
                for (front in facings) {
                    for (scale in scaleTypes) {
                        val actual = FrameMapper.sensorToScreen(
                            bounds = centredBounds,
                            sensorOrientationDegrees = sensor,
                            displayRotationDegrees = display,
                            isFrontFacing = front,
                            scaleType = scale,
                            sensorAspect = mismatchedSensorAspect,
                            viewAspect = mismatchedViewAspect,
                        )
                        val message = label(sensor, display, front, scale)
                        assertEquals("$message cx", 0.5f, actual.cx, CENTRE_DELTA)
                        assertEquals("$message cy", 0.5f, actual.cy, CENTRE_DELTA)
                        checked++
                    }
                }
            }
        }
        assertTrue("expected 64 combinations, checked $checked", checked == 64)
    }

    /**
     * The centred invariant again, with an odd total rotation, FILL_CENTER and a 4:3 sensor in a
     * 9:16 view - the combination where the crop is most aggressive.
     */
    @Test
    fun oddRotationWithFillCenterAndMismatchedAspectsKeepsCentredRectCentred() {
        val cases = intArrayOf(0, 90, 180, 270)
        for (sensor in cases) {
            for (display in cases) {
                val actual = FrameMapper.sensorToScreen(
                    bounds = centredBounds,
                    sensorOrientationDegrees = sensor,
                    displayRotationDegrees = display,
                    isFrontFacing = true,
                    scaleType = PreviewScaleType.FILL_CENTER,
                    sensorAspect = 4f / 3f,
                    viewAspect = 9f / 16f,
                )
                val message = "sensor=$sensor display=$display"
                assertEquals("$message cx", 0.5f, actual.cx, CENTRE_DELTA)
                assertEquals("$message cy", 0.5f, actual.cy, CENTRE_DELTA)
                assertInsideUnitSquare(message, actual)
            }
        }
    }

    // ---------------------------------------------------------------------------------------
    // 3. Identity, mirroring and rotation
    // ---------------------------------------------------------------------------------------

    @Test
    fun identityForBackCameraWithZeroRotations() {
        val actual = FrameMapper.sensorToScreen(
            bounds = mismatchedBounds,
            sensorOrientationDegrees = 0,
            displayRotationDegrees = 0,
            isFrontFacing = false,
            scaleType = PreviewScaleType.FILL_CENTER,
            sensorAspect = squareAspect,
            viewAspect = squareAspect,
        )
        assertRectEquals("identity", mismatchedBounds, actual, 0f)
    }

    /**
     * A rect hugging the left edge stays on the left for the back camera and lands on the exactly
     * mirrored right edge for the front camera. Exact values, not "different from before".
     */
    @Test
    fun frontCameraMirrorsToExactFlippedValue() {
        val nearLeft = DetectRect(0.05f, 0.125f, 0.25f, 0.375f)

        val back = FrameMapper.sensorToScreen(
            bounds = nearLeft,
            sensorOrientationDegrees = 0,
            displayRotationDegrees = 0,
            isFrontFacing = false,
            scaleType = PreviewScaleType.FILL_CENTER,
            sensorAspect = squareAspect,
            viewAspect = squareAspect,
        )
        assertEquals("back left", 0.05f, back.left, 0f)
        assertEquals("back top", 0.125f, back.top, 0f)
        assertEquals("back right", 0.25f, back.right, 0f)
        assertEquals("back bottom", 0.375f, back.bottom, 0f)
        assertTrue("back camera keeps the rect on the left half", back.left < 0.5f)

        val front = FrameMapper.sensorToScreen(
            bounds = nearLeft,
            sensorOrientationDegrees = 0,
            displayRotationDegrees = 0,
            isFrontFacing = true,
            scaleType = PreviewScaleType.FILL_CENTER,
            sensorAspect = squareAspect,
            viewAspect = squareAspect,
        )
        assertEquals("front left", 0.75f, front.left, 0f)
        assertEquals("front top", 0.125f, front.top, 0f)
        assertEquals("front right", 0.95f, front.right, 0f)
        assertEquals("front bottom", 0.375f, front.bottom, 0f)
        assertTrue("front camera moves the rect to the right half", front.left > 0.5f)
    }

    /**
     * Convention check: a clockwise quarter turn sends the top-left corner to the top-right.
     * A rect at (0.0625, 0.125) - (0.25, 0.375) becomes (0.625, 0.0625) - (0.875, 0.25).
     */
    @Test
    fun sensorRotationOfNinetyDegreesMapsTopLeftToTopRight() {
        val topLeft = DetectRect(0.0625f, 0.125f, 0.25f, 0.375f)
        val actual = FrameMapper.sensorToScreen(
            bounds = topLeft,
            sensorOrientationDegrees = 90,
            displayRotationDegrees = 0,
            isFrontFacing = false,
            scaleType = PreviewScaleType.FILL_CENTER,
            sensorAspect = squareAspect,
            viewAspect = squareAspect,
        )
        assertRectEquals("90 degrees clockwise", DetectRect(0.625f, 0.0625f, 0.875f, 0.25f), actual, 0f)
        assertTrue("x moved right", actual.left > 0.5f)
        assertTrue("y stayed at the top", actual.top < 0.5f)
    }

    @Test
    fun sensorRotationOfOneHundredEightyDegreesMapsTopLeftToBottomRight() {
        val topLeft = DetectRect(0.0625f, 0.125f, 0.25f, 0.375f)
        val actual = FrameMapper.sensorToScreen(
            bounds = topLeft,
            sensorOrientationDegrees = 180,
            displayRotationDegrees = 0,
            isFrontFacing = false,
            scaleType = PreviewScaleType.FILL_CENTER,
            sensorAspect = squareAspect,
            viewAspect = squareAspect,
        )
        assertRectEquals("180 degrees", DetectRect(0.75f, 0.625f, 0.9375f, 0.875f), actual, 0f)
        assertTrue("x moved right", actual.left > 0.5f)
        assertTrue("y moved down", actual.top > 0.5f)
    }

    /**
     * Sensor and display rotations compose additively, which is what lets the mapper take them as
     * two separate Android-reported numbers.
     */
    @Test
    fun sensorAndDisplayRotationsComposeAdditively() {
        val pairs = arrayOf(
            intArrayOf(90, 90, 180, 0),
            intArrayOf(0, 90, 0, 90),
            intArrayOf(90, 270, 0, 0),
            intArrayOf(180, 180, 0, 0),
            intArrayOf(270, 90, 0, 0),
        )
        for (pair in pairs) {
            val left = FrameMapper.sensorToScreen(
                bounds = mismatchedBounds,
                sensorOrientationDegrees = pair[0],
                displayRotationDegrees = pair[1],
                isFrontFacing = false,
                scaleType = PreviewScaleType.FILL_CENTER,
                sensorAspect = squareAspect,
                viewAspect = squareAspect,
            )
            val right = FrameMapper.sensorToScreen(
                bounds = mismatchedBounds,
                sensorOrientationDegrees = pair[2],
                displayRotationDegrees = pair[3],
                isFrontFacing = false,
                scaleType = PreviewScaleType.FILL_CENTER,
                sensorAspect = squareAspect,
                viewAspect = squareAspect,
            )
            assertRectEquals("${pair[0]}+${pair[1]} vs ${pair[2]}+${pair[3]}", left, right, 0f)
        }
    }

    // ---------------------------------------------------------------------------------------
    // 4. Clamping and the scale types
    // ---------------------------------------------------------------------------------------

    @Test
    fun rectPartlyOutsideTheSensorIsClampedIntoRange() {
        val mostlyOutside = DetectRect(0.9f, 0.8f, 1.4f, 1.3f)
        for (scale in scaleTypes) {
            for (front in facings) {
                val actual = FrameMapper.sensorToScreen(
                    bounds = mostlyOutside,
                    sensorOrientationDegrees = 270,
                    displayRotationDegrees = 90,
                    isFrontFacing = front,
                    scaleType = scale,
                    sensorAspect = 4f / 3f,
                    viewAspect = 9f / 16f,
                )
                val message = "scale=$scale front=$front"
                assertInsideUnitSquare(message, actual)
                assertTrue("$message width must not be negative", actual.width >= 0f)
                assertTrue("$message height must not be negative", actual.height >= 0f)
            }
        }

        // Entirely outside the sensor frame: nothing of it can be seen, so there is no rect.
        val fullyOutside = DetectRect(1.2f, 1.1f, 1.5f, 1.4f)
        val gone = FrameMapper.sensorToScreen(
            bounds = fullyOutside,
            sensorOrientationDegrees = 0,
            displayRotationDegrees = 0,
            isFrontFacing = false,
            scaleType = PreviewScaleType.FILL_CENTER,
            sensorAspect = squareAspect,
            viewAspect = squareAspect,
        )
        assertFalse("a rect entirely off the sensor has no image", gone.isValid())
    }

    /**
     * Under FILL_CENTER the crop can push a rect entirely out of view; the answer is a zero-area
     * rect pinned to the edge, not a negative one and not an exception.
     */
    @Test
    fun rectCroppedOutOfViewUnderFillCollapsesToZeroAreaInsideRange() {
        val farLeft = DetectRect(0f, 0.4f, 0.1f, 0.6f)
        val actual = FrameMapper.sensorToScreen(
            bounds = farLeft,
            sensorOrientationDegrees = 0,
            displayRotationDegrees = 0,
            isFrontFacing = false,
            scaleType = PreviewScaleType.FILL_CENTER,
            sensorAspect = 4f / 3f,
            viewAspect = 9f / 16f,
        )
        assertEquals("pinned to the left edge", 0f, actual.left, 0f)
        assertEquals("collapsed to zero width", 0f, actual.right, 0f)
        assertEquals("zero width", 0f, actual.width, 0f)
        assertTrue("height survives the crop", actual.height > 0f)
        assertInsideUnitSquare("farLeft", actual)
    }

    /**
     * Under FIT_CENTER the whole sensor maps into a centred band of the view, so the full frame
     * leaves equal letterbox margins on the padded axis.
     */
    @Test
    fun fitCenterMapsTheFullFrameIntoACentredLetterboxBand() {
        val actual = FrameMapper.sensorToScreen(
            bounds = DetectRect.FULL,
            sensorOrientationDegrees = 0,
            displayRotationDegrees = 0,
            isFrontFacing = false,
            scaleType = PreviewScaleType.FIT_CENTER,
            sensorAspect = mismatchedSensorAspect,
            viewAspect = mismatchedViewAspect,
        )
        val topMargin = actual.top
        val bottomMargin = 1f - actual.bottom
        assertEquals("full width", 0f, actual.left, TABLE_DELTA)
        assertEquals("full width", 1f, actual.right, TABLE_DELTA)
        assertEquals("letterbox is symmetric", topMargin, bottomMargin, TABLE_DELTA)
        assertEquals("letterbox occupies the expected band", 0.2890625f, actual.top, TABLE_DELTA)
        assertEquals("letterbox occupies the expected band", 0.7109375f, actual.bottom, TABLE_DELTA)
    }

    // ---------------------------------------------------------------------------------------
    // 5. Robustness: bad input returns an invalid rect, never an exception
    // ---------------------------------------------------------------------------------------

    @Test
    fun zeroAreaInputReturnsInvalidRect() {
        val flat = arrayOf(
            DetectRect(0.3f, 0.3f, 0.3f, 0.7f),
            DetectRect(0.3f, 0.3f, 0.7f, 0.3f),
            DetectRect(0.5f, 0.5f, 0.5f, 0.5f),
            DetectRect(0.7f, 0.7f, 0.3f, 0.3f),
        )
        for (bounds in flat) {
            val actual = FrameMapper.sensorToScreen(
                bounds = bounds,
                sensorOrientationDegrees = 90,
                displayRotationDegrees = 90,
                isFrontFacing = true,
                scaleType = PreviewScaleType.FILL_CENTER,
                sensorAspect = squareAspect,
                viewAspect = squareAspect,
            )
            assertFalse("$bounds must map to an invalid rect", actual.isValid())
        }
    }

    @Test
    fun nanInputReturnsInvalidRect() {
        val broken = arrayOf(
            DetectRect(Float.NaN, 0.1f, 0.5f, 0.6f),
            DetectRect(0.1f, Float.NaN, 0.5f, 0.6f),
            DetectRect(0.1f, 0.1f, Float.NaN, 0.6f),
            DetectRect(0.1f, 0.1f, 0.5f, Float.NaN),
            DetectRect.INVALID,
        )
        for (bounds in broken) {
            val actual = FrameMapper.sensorToScreen(
                bounds = bounds,
                sensorOrientationDegrees = 0,
                displayRotationDegrees = 0,
                isFrontFacing = false,
                scaleType = PreviewScaleType.FIT_CENTER,
                sensorAspect = squareAspect,
                viewAspect = squareAspect,
            )
            assertFalse("$bounds must map to an invalid rect", actual.isValid())
        }
    }

    @Test
    fun nonQuarterTurnRotationReturnsInvalidRect() {
        val actual = FrameMapper.sensorToScreen(
            bounds = centredBounds,
            sensorOrientationDegrees = 45,
            displayRotationDegrees = 0,
            isFrontFacing = false,
            scaleType = PreviewScaleType.FILL_CENTER,
            sensorAspect = squareAspect,
            viewAspect = squareAspect,
        )
        assertFalse(actual.isValid())
    }

    @Test
    fun nonFiniteOrNonPositiveAspectsReturnInvalidRect() {
        val sensorAspects = floatArrayOf(Float.NaN, Float.POSITIVE_INFINITY, 0f, -1.5f)
        for (aspect in sensorAspects) {
            val actual = FrameMapper.sensorToScreen(
                bounds = centredBounds,
                sensorOrientationDegrees = 0,
                displayRotationDegrees = 0,
                isFrontFacing = false,
                scaleType = PreviewScaleType.FILL_CENTER,
                sensorAspect = aspect,
                viewAspect = squareAspect,
            )
            assertFalse("sensorAspect=$aspect", actual.isValid())
        }
        for (aspect in sensorAspects) {
            val actual = FrameMapper.sensorToScreen(
                bounds = centredBounds,
                sensorOrientationDegrees = 0,
                displayRotationDegrees = 0,
                isFrontFacing = false,
                scaleType = PreviewScaleType.FIT_CENTER,
                sensorAspect = squareAspect,
                viewAspect = aspect,
            )
            assertFalse("viewAspect=$aspect", actual.isValid())
        }
    }

    @Test
    fun allCombinationsProduceFiniteRectsInsideTheUnitSquare() {
        var checked = 0
        for (sensor in sensorOrientations) {
            for (display in displayRotations) {
                for (front in facings) {
                    for (scale in scaleTypes) {
                        val actual = FrameMapper.sensorToScreen(
                            bounds = mismatchedBounds,
                            sensorOrientationDegrees = sensor,
                            displayRotationDegrees = display,
                            isFrontFacing = front,
                            scaleType = scale,
                            sensorAspect = mismatchedSensorAspect,
                            viewAspect = mismatchedViewAspect,
                        )
                        val message = label(sensor, display, front, scale)
                        assertInsideUnitSquare(message, actual)
                        assertTrue("$message area must not be negative", actual.width >= 0f && actual.height >= 0f)
                        checked++
                    }
                }
            }
        }
        assertTrue("expected 64 combinations, checked $checked", checked == 64)
    }

    // ---------------------------------------------------------------------------------------
    // 6. DetectRect's own primitives
    // ---------------------------------------------------------------------------------------

    @Test
    fun quarterTurnsAreExactAndWrapAround() {
        val rect = DetectRect(0.0625f, 0.125f, 0.4375f, 0.625f)
        assertEquals("zero turns", rect, rect.rotatedQuarterTurns(0))
        assertEquals("one turn", DetectRect(0.375f, 0.0625f, 0.875f, 0.4375f), rect.rotatedQuarterTurns(1))
        assertEquals("two turns", DetectRect(0.5625f, 0.375f, 0.9375f, 0.875f), rect.rotatedQuarterTurns(2))
        assertEquals("three turns", DetectRect(0.125f, 0.5625f, 0.625f, 0.9375f), rect.rotatedQuarterTurns(3))
        assertEquals("four turns is the identity", rect, rect.rotatedQuarterTurns(4))
        assertEquals("five turns equals one", rect.rotatedQuarterTurns(1), rect.rotatedQuarterTurns(5))
        assertEquals("minus one turn equals three", rect.rotatedQuarterTurns(3), rect.rotatedQuarterTurns(-1))
    }

    /**
     * The flip is exact in both directions when the coordinates are dyadic rationals, which is
     * why the fixtures in this file use sixteenths.
     */
    @Test
    fun horizontalFlipIsItsOwnInverseForDyadicValues() {
        val rect = DetectRect(0.0625f, 0.125f, 0.25f, 0.375f)
        assertEquals("flipped", DetectRect(0.75f, 0.125f, 0.9375f, 0.375f), rect.flippedHorizontally())
        assertEquals("flipped twice", rect, rect.flippedHorizontally().flippedHorizontally())
        assertEquals("cx mirrors about the vertical centre line", 1f - rect.cx, rect.flippedHorizontally().cx, 0f)
        assertEquals("cy is untouched by a horizontal flip", rect.cy, rect.flippedHorizontally().cy, 0f)
    }

    /**
     * `0.05f` is not a dyadic rational, so `x -> 1 - (1 - x)` returns 0.050000012f rather than
     * 0.05f. The single flip is still exact; only the round trip accumulates float rounding, and
     * that is a property of the arithmetic, not of the mapper.
     */
    @Test
    fun repeatedFlipOfANonDyadicValueStaysWithinFloatRounding() {
        val rect = DetectRect(0.05f, 0.125f, 0.25f, 0.375f)
        assertEquals("single flip is exact", DetectRect(0.75f, 0.125f, 0.95f, 0.375f), rect.flippedHorizontally())
        val twice = rect.flippedHorizontally().flippedHorizontally()
        assertEquals("left round trip", rect.left, twice.left, ROUND_TRIP_DELTA)
        assertEquals("right round trip", rect.right, twice.right, ROUND_TRIP_DELTA)
        assertEquals("top is untouched", rect.top, twice.top, 0f)
        assertEquals("bottom is untouched", rect.bottom, twice.bottom, 0f)
    }

    @Test
    fun clampingForcesRangeAndKeepsCornersOrdered() {
        assertEquals(
            "outside on both axes",
            DetectRect(0f, 0.3f, 0.5f, 1f),
            DetectRect(-0.2f, 0.3f, 0.5f, 1.4f).clamped(),
        )
        assertEquals(
            "inverted corners are reordered",
            DetectRect(0.2f, 0.1f, 0.6f, 0.7f),
            DetectRect(0.6f, 0.7f, 0.2f, 0.1f).clamped(),
        )
        assertFalse("NaN cannot be clamped", DetectRect.INVALID.clamped().isValid())
    }

    @Test
    fun validityRequiresPositiveAreaInsideTheUnitSquare() {
        assertTrue("full frame is valid", DetectRect.FULL.isValid())
        assertTrue("interior rect is valid", mismatchedBounds.isValid())
        assertFalse("zero width is invalid", DetectRect(0.5f, 0.2f, 0.5f, 0.6f).isValid())
        assertFalse("zero height is invalid", DetectRect(0.2f, 0.5f, 0.6f, 0.5f).isValid())
        assertFalse("inverted is invalid", DetectRect(0.6f, 0.2f, 0.4f, 0.6f).isValid())
        assertFalse("outside is invalid", DetectRect(0.9f, 0.9f, 1.4f, 1.3f).isValid())
        assertFalse("NaN is invalid", DetectRect.INVALID.isValid())
        assertFalse("infinite is invalid", DetectRect(0f, 0f, Float.POSITIVE_INFINITY, 1f).isValid())
    }

    // ---------------------------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------------------------

    private fun label(sensor: Int, display: Int, front: Boolean, scale: PreviewScaleType): String =
        "sensor=$sensor display=$display front=$front scale=$scale"

    private fun assertRectEquals(message: String, expected: DetectRect, actual: DetectRect, delta: Float) {
        assertEquals("$message left", expected.left, actual.left, delta)
        assertEquals("$message top", expected.top, actual.top, delta)
        assertEquals("$message right", expected.right, actual.right, delta)
        assertEquals("$message bottom", expected.bottom, actual.bottom, delta)
    }

    private fun assertInsideUnitSquare(message: String, rect: DetectRect) {
        assertTrue("$message left is finite and inside 0..1", rect.left.isFinite() && rect.left in 0f..1f)
        assertTrue("$message top is finite and inside 0..1", rect.top.isFinite() && rect.top in 0f..1f)
        assertTrue("$message right is finite and inside 0..1", rect.right.isFinite() && rect.right in 0f..1f)
        assertTrue("$message bottom is finite and inside 0..1", rect.bottom.isFinite() && rect.bottom in 0f..1f)
        assertTrue("$message is not inverted", rect.left <= rect.right && rect.top <= rect.bottom)
    }

    private companion object {
        /** Tolerance for the mismatched-aspect table; the reference is float32, so this is tight. */
        const val TABLE_DELTA: Float = 1e-6f

        /** Tolerance for the centred-rect invariant, in normalised units. */
        const val CENTRE_DELTA: Float = 1e-6f

        /** Tolerance for a `1 - (1 - x)` round trip on a non-dyadic coordinate. */
        const val ROUND_TRIP_DELTA: Float = 1e-6f
    }
}
