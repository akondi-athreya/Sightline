package app.sightline.coach.detect

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Truth table for [FrameMapper], checked against the PLATFORM's rotation convention.
 *
 * ## The convention under test
 *
 * Rotations are CLOCKWISE rotations of the image content about the centre of the unit square,
 * applied as (sensor composed with display), then horizontal mirroring for a front-facing camera,
 * then the preview scale mapping. "Top-left" therefore means low x and low y, and a clockwise
 * quarter turn sends it to top-right.
 *
 * The composition is **not** the same for the two lens facings. Android composes a camera buffer
 * with the display rotation like this (CameraX, `CameraOrientationUtil.getRelativeImageRotation`
 * — `destRotationDegrees` is `Display.getRotation()`, `sourceRotationDegrees` is
 * `CameraCharacteristics.SENSOR_ORIENTATION`, `isOppositeFacing` is true for a back camera):
 *
 * ```java
 * if (isOppositeFacing) {          // back camera: SUBTRACT
 *     result = (sourceRotationDegrees - destRotationDegrees + 360) % 360;
 * } else {                         // front camera: ADD
 *     result = (sourceRotationDegrees + destRotationDegrees) % 360;
 * }
 * ```
 *
 * In quarter turns that is `(sensor - display + 4) % 4` for a back camera and
 * `(sensor + display) % 4` for a front one. The same rule is stated in the Android camera
 * orientation guide ("Camera preview orientation"): the sensor-to-display delta is a *difference*
 * for a camera that looks away from the screen, and a *sum* for one that looks at it, because the
 * front-camera preview is mirrored and the mirror inverts the direction the display rotation
 * turns the image.
 *
 * ## Why this file exists in this shape
 *
 * The first version of this file encoded `(sensor + display)` for BOTH facings, copied from a
 * docstring that was wrong in the same way. It agreed with the implementation perfectly and could
 * therefore never fail: 22 green tests, every coordinate on a back camera inverted in landscape.
 * The reference tables below are regenerated from the platform formula, and
 * [regressionM1_backCameraInLandscapeMustNotRotateATopLeftRect] pins the specific case the old
 * convention got wrong, by name, so it cannot be quietly deleted.
 *
 * The expected numbers are not produced by the implementation under test: they come from a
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

    /** Small box in the top-left quadrant, the QA report's M-1 reproduction fixture. */
    private val topLeftBox = DetectRect(0.0625f, 0.125f, 0.25f, 0.375f)

    // ---------------------------------------------------------------------------------------
    // 1. The 64-combination matrix, against an independent reference table
    // ---------------------------------------------------------------------------------------

    /**
     * One row of four floats per combination, ordered by sensor orientation, then display
     * rotation, then facing (back before front), then scale type (fill before fit).
     *
     * Generated from the platform composition: `totalTurns = front ? (s + d) % 4 : (s - d + 4) % 4`.
     * 16 of these 64 rows differ from the table the first version of this file shipped - exactly
     * the 8 back-camera rotation pairs with a non-zero display rotation, times 2 scale types, each
     * shifted by 180 degrees.
     */
    private val mismatchedTable: FloatArray = floatArrayOf(
        0f, 0.125f, 0.351851851f, 0.625f,
        0.0625f, 0.341796875f, 0.4375f, 0.552734375f,
        0.648148119f, 0.125f, 1f, 0.625f,
        0.5625f, 0.341796875f, 0.9375f, 0.552734375f,
        0f, 0.5625f, 0.666666687f, 0.9375f,
        0.125f, 0.546875f, 0.625f, 0.828125f,
        0f, 0.0625f, 0.666666687f, 0.4375f,
        0.125f, 0.171875f, 0.625f, 0.453125f,
        0.648148119f, 0.375f, 1f, 0.875f,
        0.5625f, 0.447265625f, 0.9375f, 0.658203125f,
        0f, 0.375f, 0.351851851f, 0.875f,
        0.0625f, 0.447265625f, 0.4375f, 0.658203125f,
        0.333333343f, 0.0625f, 1f, 0.4375f,
        0.375f, 0.171875f, 0.875f, 0.453125f,
        0.333333343f, 0.5625f, 1f, 0.9375f,
        0.375f, 0.546875f, 0.875f, 0.828125f,
        0.333333343f, 0.0625f, 1f, 0.4375f,
        0.375f, 0.171875f, 0.875f, 0.453125f,
        0f, 0.0625f, 0.666666687f, 0.4375f,
        0.125f, 0.171875f, 0.625f, 0.453125f,
        0f, 0.125f, 0.351851851f, 0.625f,
        0.0625f, 0.341796875f, 0.4375f, 0.552734375f,
        0f, 0.375f, 0.351851851f, 0.875f,
        0.0625f, 0.447265625f, 0.4375f, 0.658203125f,
        0f, 0.5625f, 0.666666687f, 0.9375f,
        0.125f, 0.546875f, 0.625f, 0.828125f,
        0.333333343f, 0.5625f, 1f, 0.9375f,
        0.375f, 0.546875f, 0.875f, 0.828125f,
        0.648148119f, 0.375f, 1f, 0.875f,
        0.5625f, 0.447265625f, 0.9375f, 0.658203125f,
        0.648148119f, 0.125f, 1f, 0.625f,
        0.5625f, 0.341796875f, 0.9375f, 0.552734375f,
        0.648148119f, 0.375f, 1f, 0.875f,
        0.5625f, 0.447265625f, 0.9375f, 0.658203125f,
        0f, 0.375f, 0.351851851f, 0.875f,
        0.0625f, 0.447265625f, 0.4375f, 0.658203125f,
        0.333333343f, 0.0625f, 1f, 0.4375f,
        0.375f, 0.171875f, 0.875f, 0.453125f,
        0.333333343f, 0.5625f, 1f, 0.9375f,
        0.375f, 0.546875f, 0.875f, 0.828125f,
        0f, 0.125f, 0.351851851f, 0.625f,
        0.0625f, 0.341796875f, 0.4375f, 0.552734375f,
        0.648148119f, 0.125f, 1f, 0.625f,
        0.5625f, 0.341796875f, 0.9375f, 0.552734375f,
        0f, 0.5625f, 0.666666687f, 0.9375f,
        0.125f, 0.546875f, 0.625f, 0.828125f,
        0f, 0.0625f, 0.666666687f, 0.4375f,
        0.125f, 0.171875f, 0.625f, 0.453125f,
        0f, 0.5625f, 0.666666687f, 0.9375f,
        0.125f, 0.546875f, 0.625f, 0.828125f,
        0.333333343f, 0.5625f, 1f, 0.9375f,
        0.375f, 0.546875f, 0.875f, 0.828125f,
        0.648148119f, 0.375f, 1f, 0.875f,
        0.5625f, 0.447265625f, 0.9375f, 0.658203125f,
        0.648148119f, 0.125f, 1f, 0.625f,
        0.5625f, 0.341796875f, 0.9375f, 0.552734375f,
        0.333333343f, 0.0625f, 1f, 0.4375f,
        0.375f, 0.171875f, 0.875f, 0.453125f,
        0f, 0.0625f, 0.666666687f, 0.4375f,
        0.125f, 0.171875f, 0.625f, 0.453125f,
        0f, 0.125f, 0.351851851f, 0.625f,
        0.0625f, 0.341796875f, 0.4375f, 0.552734375f,
        0f, 0.375f, 0.351851851f, 0.875f,
        0.0625f, 0.447265625f, 0.4375f, 0.658203125f,
    )

    /** Same ordering, but for a square sensor in a square view: all values are exact. */
    private val squareTable: FloatArray = floatArrayOf(
        0.0625f, 0.125f, 0.4375f, 0.625f,
        0.0625f, 0.125f, 0.4375f, 0.625f,
        0.5625f, 0.125f, 0.9375f, 0.625f,
        0.5625f, 0.125f, 0.9375f, 0.625f,
        0.125f, 0.5625f, 0.625f, 0.9375f,
        0.125f, 0.5625f, 0.625f, 0.9375f,
        0.125f, 0.0625f, 0.625f, 0.4375f,
        0.125f, 0.0625f, 0.625f, 0.4375f,
        0.5625f, 0.375f, 0.9375f, 0.875f,
        0.5625f, 0.375f, 0.9375f, 0.875f,
        0.0625f, 0.375f, 0.4375f, 0.875f,
        0.0625f, 0.375f, 0.4375f, 0.875f,
        0.375f, 0.0625f, 0.875f, 0.4375f,
        0.375f, 0.0625f, 0.875f, 0.4375f,
        0.375f, 0.5625f, 0.875f, 0.9375f,
        0.375f, 0.5625f, 0.875f, 0.9375f,
        0.375f, 0.0625f, 0.875f, 0.4375f,
        0.375f, 0.0625f, 0.875f, 0.4375f,
        0.125f, 0.0625f, 0.625f, 0.4375f,
        0.125f, 0.0625f, 0.625f, 0.4375f,
        0.0625f, 0.125f, 0.4375f, 0.625f,
        0.0625f, 0.125f, 0.4375f, 0.625f,
        0.0625f, 0.375f, 0.4375f, 0.875f,
        0.0625f, 0.375f, 0.4375f, 0.875f,
        0.125f, 0.5625f, 0.625f, 0.9375f,
        0.125f, 0.5625f, 0.625f, 0.9375f,
        0.375f, 0.5625f, 0.875f, 0.9375f,
        0.375f, 0.5625f, 0.875f, 0.9375f,
        0.5625f, 0.375f, 0.9375f, 0.875f,
        0.5625f, 0.375f, 0.9375f, 0.875f,
        0.5625f, 0.125f, 0.9375f, 0.625f,
        0.5625f, 0.125f, 0.9375f, 0.625f,
        0.5625f, 0.375f, 0.9375f, 0.875f,
        0.5625f, 0.375f, 0.9375f, 0.875f,
        0.0625f, 0.375f, 0.4375f, 0.875f,
        0.0625f, 0.375f, 0.4375f, 0.875f,
        0.375f, 0.0625f, 0.875f, 0.4375f,
        0.375f, 0.0625f, 0.875f, 0.4375f,
        0.375f, 0.5625f, 0.875f, 0.9375f,
        0.375f, 0.5625f, 0.875f, 0.9375f,
        0.0625f, 0.125f, 0.4375f, 0.625f,
        0.0625f, 0.125f, 0.4375f, 0.625f,
        0.5625f, 0.125f, 0.9375f, 0.625f,
        0.5625f, 0.125f, 0.9375f, 0.625f,
        0.125f, 0.5625f, 0.625f, 0.9375f,
        0.125f, 0.5625f, 0.625f, 0.9375f,
        0.125f, 0.0625f, 0.625f, 0.4375f,
        0.125f, 0.0625f, 0.625f, 0.4375f,
        0.125f, 0.5625f, 0.625f, 0.9375f,
        0.125f, 0.5625f, 0.625f, 0.9375f,
        0.375f, 0.5625f, 0.875f, 0.9375f,
        0.375f, 0.5625f, 0.875f, 0.9375f,
        0.5625f, 0.375f, 0.9375f, 0.875f,
        0.5625f, 0.375f, 0.9375f, 0.875f,
        0.5625f, 0.125f, 0.9375f, 0.625f,
        0.5625f, 0.125f, 0.9375f, 0.625f,
        0.375f, 0.0625f, 0.875f, 0.4375f,
        0.375f, 0.0625f, 0.875f, 0.4375f,
        0.125f, 0.0625f, 0.625f, 0.4375f,
        0.125f, 0.0625f, 0.625f, 0.4375f,
        0.0625f, 0.125f, 0.4375f, 0.625f,
        0.0625f, 0.125f, 0.4375f, 0.625f,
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
    // 2. M-1: the back-camera sign. Regression tests, by name, on the bug that shipped.
    // ---------------------------------------------------------------------------------------

    /**
     * **M-1 regression.** Back camera, sensor orientation 90 (the typical phone), held in
     * landscape (`Display.getRotation()` == 90), FILL_CENTER: the platform composition is
     * `(90 - 90) = 0` quarter turns, so a subject in the top-left of the sensor stays in the
     * top-left of the preview and every guidance instruction points where the subject is.
     *
     * The shipped code composed `(sensor + display)` for both facings and produced 2 quarter
     * turns here, putting the same subject in the BOTTOM-RIGHT - a box drawn diagonally opposite
     * the subject, with every "move left / move up" instruction inverted. Against that code this
     * test fails on its first assertion with
     * `back, sensor 90, display 90 (0 turns) left expected:<0.0625> but was:<0.75>`.
     *
     * Asserted exactly, with a square sensor in a square view so no scale step can mask it.
     */
    @Test
    fun regressionM1_backCameraInLandscapeMustNotRotateATopLeftRect() {
        val actual = FrameMapper.sensorToScreen(
            bounds = topLeftBox,
            sensorOrientationDegrees = 90,
            displayRotationDegrees = 90,
            isFrontFacing = false,
            scaleType = PreviewScaleType.FILL_CENTER,
            sensorAspect = squareAspect,
            viewAspect = squareAspect,
        )
        // totalTurns must be exactly 0, so the rect is unchanged, coordinate for coordinate.
        assertRectEquals("back, sensor 90, display 90 (0 turns)", topLeftBox, actual, 0f)
        assertTrue("the subject is still on the left", actual.left < 0.5f)
        assertTrue("the subject is still at the top", actual.top < 0.5f)
        assertTrue("the subject is still in the top-left quadrant", actual.cx < 0.5f && actual.cy < 0.5f)
    }

    /**
     * The same case as it actually reaches the guidance solver: a 4:3 sensor in a 9:16 view under
     * FILL_CENTER, which crops the sides. The QA report's M-1 reproduction used
     * `(0.05, 0.05) - (0.20, 0.20)`; with the wrong sign the output was
     * `(0.80, 0.80) - (0.95, 0.95)` - the diagonally opposite corner of the preview.
     *
     * The crop may legitimately clip the box, but it must never move it to the other half of the
     * frame: `left` stays below 0.5 and `top` stays below 0.5 under the platform composition.
     */
    @Test
    fun regressionM1_backCameraInLandscapeKeepsTheGuidanceBoxInTheTopLeftQuadrant() {
        val subject = DetectRect(0.05f, 0.05f, 0.20f, 0.20f)
        val actual = FrameMapper.sensorToScreen(
            bounds = subject,
            sensorOrientationDegrees = 90,
            displayRotationDegrees = 90,
            isFrontFacing = false,
            scaleType = PreviewScaleType.FILL_CENTER,
            sensorAspect = mismatchedSensorAspect,
            viewAspect = mismatchedViewAspect,
        )
        // Platform-correct, from an independent reference: zero turns, so the y axis is untouched
        // (0.05 .. 0.20, top of the frame) and the 4:3 sensor is cropped away at the left edge by
        // the 9:16 view under FILL_CENTER. The buggy composition put the same box at
        // (1.0, 0.80) - (1.0, 0.95): pinned to the RIGHT edge and at the BOTTOM.
        assertRectEquals(
            "back, sensor 90, display 90, 4:3 in 9:16 FILL_CENTER",
            DetectRect(0f, 0.05f, 0f, 0.2f),
            actual,
            TABLE_DELTA,
        )
        assertTrue("top must stay in the top half, was ${actual.top}", actual.top < 0.5f)
        assertTrue("the box must not be drawn in the bottom half", actual.cy < 0.5f)
        assertInsideUnitSquare("m1 landscape", actual)

        // The value the buggy composition produced for this exact input, asserted NOT to happen.
        assertNotEquals(
            "the box must not be reflected through the centre",
            DetectRect(1f, 0.8f, 1f, 0.95f),
            actual,
        )
    }

    /**
     * The mirror half of the M-1 pair. Back camera with the display at its natural rotation
     * (sensor 90, display 0) has `(90 - 0) = 1` quarter turn under the platform rule - the same
     * answer the old additive code gave, because subtracting zero changes nothing.
     *
     * This is the test that proves the fix is surgical: it changed the back-landscape case and
     * nothing else. If somebody "fixes" the sign by inverting the whole composition, or by
     * changing the rotation direction, this value moves and the test fails.
     */
    @Test
    fun regressionM1_companionBackCameraSensor90Display0StillTurnsClockwiseOnce() {
        val actual = FrameMapper.sensorToScreen(
            bounds = topLeftBox,
            sensorOrientationDegrees = 90,
            displayRotationDegrees = 0,
            isFrontFacing = false,
            scaleType = PreviewScaleType.FILL_CENTER,
            sensorAspect = squareAspect,
            viewAspect = squareAspect,
        )
        // One clockwise quarter turn: (x, y) -> (1 - y, x). Top-left becomes top-right.
        assertRectEquals(
            "back, sensor 90, display 0 (1 turn)",
            DetectRect(0.625f, 0.0625f, 0.875f, 0.25f),
            actual,
            0f,
        )
        assertTrue("x moved right", actual.left > 0.5f)
        assertTrue("y stayed at the top", actual.top < 0.5f)
    }

    /**
     * The full sign matrix, asserted on the composition rather than on a single fixture: for a
     * back camera the total is `(sensor - display)`, for a front camera `(sensor + display)`.
     *
     * Each case is checked by comparing against the equivalent single-rotation call, so the test
     * states the rule without re-implementing the transform.
     */
    @Test
    fun backCameraSubtractsTheDisplayRotationAndFrontCameraAddsIt() {
        for (sensor in sensorOrientations) {
            for (display in displayRotations) {
                val backTurns = ((sensor - display) / 90 + 4) % 4
                val frontTurns = ((sensor + display) / 90) % 4

                val back = FrameMapper.sensorToScreen(
                    bounds = mismatchedBounds,
                    sensorOrientationDegrees = sensor,
                    displayRotationDegrees = display,
                    isFrontFacing = false,
                    scaleType = PreviewScaleType.FILL_CENTER,
                    sensorAspect = squareAspect,
                    viewAspect = squareAspect,
                )
                val backEquivalent = FrameMapper.sensorToScreen(
                    bounds = mismatchedBounds,
                    sensorOrientationDegrees = backTurns * 90,
                    displayRotationDegrees = 0,
                    isFrontFacing = false,
                    scaleType = PreviewScaleType.FILL_CENTER,
                    sensorAspect = squareAspect,
                    viewAspect = squareAspect,
                )
                assertRectEquals(
                    "back sensor=$sensor display=$display must equal ${backTurns * 90} turns",
                    backEquivalent,
                    back,
                    0f,
                )

                val front = FrameMapper.sensorToScreen(
                    bounds = mismatchedBounds,
                    sensorOrientationDegrees = sensor,
                    displayRotationDegrees = display,
                    isFrontFacing = true,
                    scaleType = PreviewScaleType.FILL_CENTER,
                    sensorAspect = squareAspect,
                    viewAspect = squareAspect,
                )
                val frontEquivalent = FrameMapper.sensorToScreen(
                    bounds = mismatchedBounds,
                    sensorOrientationDegrees = frontTurns * 90,
                    displayRotationDegrees = 0,
                    isFrontFacing = true,
                    scaleType = PreviewScaleType.FILL_CENTER,
                    sensorAspect = squareAspect,
                    viewAspect = squareAspect,
                )
                assertRectEquals(
                    "front sensor=$sensor display=$display must equal ${frontTurns * 90} turns",
                    frontEquivalent,
                    front,
                    0f,
                )
            }
        }
    }

    /**
     * Pins the blast radius of the M-1 fix in one place: across all 16 sensor/display pairs, the
     * platform composition differs from the old additive one for exactly 8 back-camera pairs -
     * every pair with a non-zero display rotation - and every one of those differs by exactly 180
     * degrees. Front-facing pairs never differ.
     *
     * A rect reflected through the centre of the unit square is the only transform that maps
     * `(l, t, r, b)` to `(1 - r, 1 - b, 1 - l, 1 - t)`, so the 180 degree claim is asserted
     * structurally rather than numerically.
     */
    @Test
    fun onlyBackCameraLandscapeCasesChangedUnderTheFix() {
        var differing = 0
        for (sensor in sensorOrientations) {
            for (display in displayRotations) {
                val platformTurns = ((sensor - display) / 90 + 4) % 4
                val oldTurns = ((sensor + display) / 90) % 4

                val actual = FrameMapper.sensorToScreen(
                    bounds = topLeftBox,
                    sensorOrientationDegrees = sensor,
                    displayRotationDegrees = display,
                    isFrontFacing = false,
                    scaleType = PreviewScaleType.FILL_CENTER,
                    sensorAspect = squareAspect,
                    viewAspect = squareAspect,
                )
                val oldAnswer = topLeftBox.rotatedQuarterTurns(oldTurns)
                val platformAnswer = topLeftBox.rotatedQuarterTurns(platformTurns)

                assertRectEquals(
                    "back sensor=$sensor display=$display",
                    platformAnswer,
                    actual,
                    0f,
                )
                if (platformAnswer != oldAnswer) {
                    differing++
                    assertEquals(
                        "back sensor=$sensor display=$display must differ from the old additive " +
                            "answer by exactly 180 degrees",
                        oldAnswer.rotatedQuarterTurns(2),
                        platformAnswer,
                    )
                    assertEquals(
                        "the change is only ever a non-zero display rotation",
                        true,
                        display != 0,
                    )
                }
            }
        }
        assertEquals("exactly 8 back-camera pairs change sign", 8, differing)
    }

    // ---------------------------------------------------------------------------------------
    // 3. The centred-rect invariant
    // ---------------------------------------------------------------------------------------

    /**
     * A centred rect must stay centred under all 64 combinations, including the ones where the
     * preview crops it in half. This is the assertion that catches a broken transform instantly:
     * any stray translation, a mirror applied about the wrong axis, or a crop offset with the
     * wrong sign moves the centre off 0.5f.
     *
     * Note what this test cannot do: it is invariant under a 180 degree error, which is exactly
     * why M-1 survived a suite full of centred-rect checks.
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
    // 4. Identity, mirroring and rotation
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
        val actual = FrameMapper.sensorToScreen(
            bounds = topLeftBox,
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
        val actual = FrameMapper.sensorToScreen(
            bounds = topLeftBox,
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

    // ---------------------------------------------------------------------------------------
    // 5. Clamping and the scale types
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
    // 6. Robustness: bad input returns an invalid rect, never an exception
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
    // 7. DetectRect's own primitives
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
