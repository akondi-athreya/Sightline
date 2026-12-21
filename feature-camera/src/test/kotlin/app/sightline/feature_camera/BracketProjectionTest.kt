package app.sightline.feature_camera

import app.sightline.coach.CoachFrame
import app.sightline.coach.detect.DetectRect
import app.sightline.coach.detect.PreviewScaleType
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

/**
 * Pins the projection that draws the yellow bracket.
 *
 * WHY this test exists: the product's core feature failed on a real device with
 * no box on screen and no error anywhere - the coach had a target, the captions
 * were correct, and `CoachUiState.targetRect` was null. The whole chain from the
 * coach's frame-space target to the overlay's pixels is one pure function,
 * [AnalysisBridge.projectToScreen], so the only way to keep that from happening
 * silently again is to pin every input it can be handed:
 *
 * - a frame the sensor did not rotate (identity),
 * - a frame it did (one quarter turn clockwise, applied exactly once),
 * - a mirrored front lens,
 * - an aspect that cannot be used (null/zero/NaN/infinite) reported as null
 *   rather than as a rect full of NaN,
 * - a target at the frame edge clamped inside the preview,
 * - a target the FILL_CENTER crop removes entirely reported as null.
 *
 * The frame geometry used throughout is the common phone one: a 640x480
 * landscape analysis buffer (`sensorAspect` 4:3) shown in a 3:4 portrait preview
 * (`viewAspect` 0.75), so the content and the view agree and the only thing a
 * test can be measuring is the rotation, the mirror or the crop.
 */
class BracketProjectionTest {

    @Test
    @DisplayName("identity: sensor 0, display 0, back camera maps the target onto itself")
    fun identityAtSensorZeroAndDisplayZero() {
        val frame = coachFrame(rotationDegrees = 0, sensorOrientation = 0)
        val target = DetectRect(0.1f, 0.2f, 0.4f, 0.5f)

        // viewAspect == sensorAspect, so the preview shows the whole buffer and
        // nothing may be rotated, mirrored or cropped.
        val projected = AnalysisBridge.projectToScreen(
            target = target,
            frame = frame,
            viewAspect = SENSOR_ASPECT,
            scaleType = PreviewScaleType.FILL_CENTER,
            isFrontFacing = false,
        )

        assertRect(expected = target, actual = projected)
    }

    @Test
    @DisplayName("90 degree sensor rotation moves a top-left target to the top-right, once")
    fun ninetyDegreeSensorRotationIsAppliedExactlyOnce() {
        val frame = coachFrame(rotationDegrees = 90, sensorOrientation = 90)
        val target = DetectRect(0.1f, 0.2f, 0.4f, 0.5f)

        // A quarter turn clockwise maps (x, y) to (1 - y, x): the top-left corner
        // of the buffer lands in the TOP-RIGHT of the portrait preview.
        val projected = AnalysisBridge.projectToScreen(
            target = target,
            frame = frame,
            viewAspect = 0.75f,
            scaleType = PreviewScaleType.FILL_CENTER,
            isFrontFacing = false,
        )

        assertRect(expected = DetectRect(0.5f, 0.1f, 0.8f, 0.4f), actual = projected)
        assertNotNull(projected, "a rotated target must still be drawable")
        projected?.let { rect ->
            assertTrue(rect.cx > 0.5f, "the box moved right, not left: cx=${rect.cx}")
            assertTrue(rect.cy < 0.5f, "the box stayed at the top: cy=${rect.cy}")
        }
    }

    @Test
    @DisplayName("front camera mirrors the target horizontally")
    fun frontCameraMirrorsHorizontally() {
        // Front sensors mount at 270 degrees on almost every phone; in portrait
        // the buffer rotation is 270 as well, so the display rotation is 0.
        val frame = coachFrame(rotationDegrees = 270, sensorOrientation = 270)
        val target = DetectRect(0.1f, 0.2f, 0.4f, 0.5f)

        val mirrored = AnalysisBridge.projectToScreen(
            target = target,
            frame = frame,
            viewAspect = 0.75f,
            scaleType = PreviewScaleType.FILL_CENTER,
            isFrontFacing = true,
        )
        val unmirrored = AnalysisBridge.projectToScreen(
            target = target,
            frame = frame,
            viewAspect = 0.75f,
            scaleType = PreviewScaleType.FILL_CENTER,
            isFrontFacing = false,
        )

        // Three quarter turns, then the mirror the selfie preview applies.
        assertRect(expected = DetectRect(0.5f, 0.6f, 0.8f, 0.9f), actual = mirrored)
        assertRect(expected = DetectRect(0.2f, 0.6f, 0.5f, 0.9f), actual = unmirrored)

        // The mirror is about the vertical centre line of the preview, and the
        // vertical axis is untouched - which is what makes a selfie bracket sit
        // on the same side of the screen as the face the user can see.
        assertNotNull(mirrored, "a mirrored target must still be drawable")
        assertNotNull(unmirrored, "a non-mirrored target must still be drawable")
        mirrored?.let { front ->
            unmirrored?.let { back ->
                assertEquals(1f - back.right, front.left, DELTA, "mirror: left = 1 - back.right")
                assertEquals(1f - back.left, front.right, DELTA, "mirror: right = 1 - back.left")
                assertEquals(back.top, front.top, DELTA, "the mirror must not move the box vertically")
                assertEquals(back.bottom, front.bottom, DELTA, "the mirror must not move the box vertically")
            }
        }
    }

    @Test
    @DisplayName("an unusable viewAspect returns null, never a rect of NaN")
    fun unusableViewAspectReturnsNull() {
        val frame = coachFrame(rotationDegrees = 90, sensorOrientation = 90)
        val target = DetectRect(0.1f, 0.1f, 0.5f, 0.5f)

        // NaN is the one that actually shipped: a pre-layout measure of 0 x 0
        // computes 0f / 0f, and `NaN <= 0f` is FALSE, so a plain sign check does
        // not catch it. Infinity arrives the same way, from 0 height.
        val unusable = listOf(
            0f,
            -0.75f,
            Float.NaN,
            Float.POSITIVE_INFINITY,
            Float.NEGATIVE_INFINITY,
        )

        for (aspect in unusable) {
            assertNull(
                AnalysisBridge.projectToScreen(
                    target = target,
                    frame = frame,
                    viewAspect = aspect,
                    scaleType = PreviewScaleType.FILL_CENTER,
                    isFrontFacing = false,
                ),
                "viewAspect=$aspect must report null, not an unmappable rect",
            )
        }

        // The total-function wrapper must degrade to an empty rect whose
        // coordinates are finite: the overlay multiplies them by its own size,
        // so a NaN here is a Canvas that draws nothing and logs nothing.
        val legacy = AnalysisBridge.toScreenRect(target, frame, Float.NaN, false)
        assertTrue(legacy.hasFiniteCoordinates(), "toScreenRect must never leak NaN")
        assertEquals(0f, legacy.width, DELTA, "an unusable aspect leaves no drawable area")
        assertEquals(0f, legacy.height, DELTA, "an unusable aspect leaves no drawable area")
    }

    @Test
    @DisplayName("a target at the frame edge is clamped inside the preview, not dropped")
    fun targetAtFrameEdgeClampsInside() {
        val frame = coachFrame(rotationDegrees = 0, sensorOrientation = 0)
        // Overhangs the sensor on the left and the bottom: a subject half out of
        // frame, which the solver answers with "pan", not with an error.
        val target = DetectRect(-0.2f, 0.5f, 0.3f, 1.4f)

        val projected = AnalysisBridge.projectToScreen(
            target = target,
            frame = frame,
            viewAspect = 0.75f,
            scaleType = PreviewScaleType.FILL_CENTER,
            isFrontFacing = false,
        )

        assertNotNull(projected, "an overhanging target is still drawable")
        projected?.let { rect ->
            assertTrue(rect.left >= 0f && rect.right <= 1f, "x must be inside 0..1: $rect")
            assertTrue(rect.top >= 0f && rect.bottom <= 1f, "y must be inside 0..1: $rect")
            assertTrue(rect.width > 0f, "clamping must not collapse the width: $rect")
            assertTrue(rect.height > 0f, "clamping must not collapse the height: $rect")
            assertEquals(0f, rect.left, DELTA, "the overhanging edge is clamped to the frame edge")
            assertEquals(1f, rect.bottom, DELTA, "the overhanging edge is clamped to the frame edge")
        }
    }

    @Test
    @DisplayName("a target the FILL_CENTER crop removes entirely is reported as null")
    fun fullyCroppedTargetIsReportedAsNull() {
        val frame = coachFrame(rotationDegrees = 0, sensorOrientation = 0)
        // A 4:3 buffer shown in a 3:4 view keeps only the middle 56% of the
        // width, so a subject in the far-left sliver of the buffer is outside the
        // visible band. That is a legal measurement and an undrawable rect.
        val target = DetectRect(0f, 0.45f, 0.1f, 0.55f)

        assertNull(
            AnalysisBridge.projectToScreen(
                target = target,
                frame = frame,
                viewAspect = 0.75f,
                scaleType = PreviewScaleType.FILL_CENTER,
                isFrontFacing = false,
            ),
            "a rect cropped out of view must be reported, not silently drawn at zero size",
        )

        // The same target IS drawable under FIT_CENTER, which proves the scale
        // type is honoured rather than assumed - the old code read it off a
        // default CoachConfig and no caller could vary it.
        assertNotNull(
            AnalysisBridge.projectToScreen(
                target = target,
                frame = frame,
                viewAspect = 0.75f,
                scaleType = PreviewScaleType.FIT_CENTER,
                isFrontFacing = false,
            ),
            "a letterboxed preview shows the whole buffer, so the same target is visible",
        )
    }

    @Test
    @DisplayName("a degenerate or non-finite target is rejected before it is mapped")
    fun degenerateTargetIsRejected() {
        val frame = coachFrame(rotationDegrees = 0, sensorOrientation = 0)
        val degenerate = listOf(
            DetectRect(0.5f, 0.5f, 0.5f, 0.5f),
            DetectRect(0.4f, 0.5f, 0.4f, 0.6f),
            DetectRect(0.4f, 0.6f, 0.6f, 0.4f),
            DetectRect(Float.NaN, 0.1f, 0.2f, 0.2f),
        )
        for (target in degenerate) {
            assertNull(
                AnalysisBridge.projectToScreen(
                    target = target,
                    frame = frame,
                    viewAspect = SENSOR_ASPECT,
                    scaleType = PreviewScaleType.FILL_CENTER,
                    isFrontFacing = false,
                ),
                "target=$target must not be projected",
            )
        }
    }

    @Test
    @DisplayName("the composed rotation equals the buffer rotation for all 16 sensor/display cases")
    fun composedRotationEqualsTheBufferRotationEverywhere() {
        val target = DetectRect(0.1f, 0.2f, 0.4f, 0.5f)
        val quarterTurns = listOf(0, 90, 180, 270)

        for (sensorOrientation in quarterTurns) {
            for (displayRotation in quarterTurns) {
                for (isFrontFacing in listOf(false, true)) {
                    // The CameraX relation: the buffer rotation the analyser
                    // reports for this lens at this display rotation.
                    val rotationDegrees = if (isFrontFacing) {
                        (sensorOrientation + displayRotation) % FULL_TURN
                    } else {
                        ((sensorOrientation - displayRotation) + FULL_TURN) % FULL_TURN
                    }
                    val frame = coachFrame(
                        rotationDegrees = rotationDegrees,
                        sensorOrientation = sensorOrientation,
                    )

                    // 1. The inversion AnalysisBridge performs recovers exactly
                    //    the display rotation it was given.
                    assertEquals(
                        displayRotation,
                        AnalysisBridge.displayRotationDegreesFor(frame, isFrontFacing),
                        "display rotation must round-trip: sensor=$sensorOrientation " +
                            "display=$displayRotation front=$isFrontFacing",
                    )

                    // 2. The projection therefore rotates the target by the
                    //    buffer rotation and nothing else - once, not twice. The
                    //    aspect is chosen so the crop is neutral, which isolates
                    //    the rotation from the scale step.
                    val turns = rotationDegrees / 90
                    val neutralAspect = if (turns % 2 == 0) SENSOR_ASPECT else 1f / SENSOR_ASPECT
                    var expected = target.rotatedQuarterTurns(turns)
                    if (isFrontFacing) expected = expected.flippedHorizontally()

                    assertRect(
                        expected = expected,
                        actual = AnalysisBridge.projectToScreen(
                            target = target,
                            frame = frame,
                            viewAspect = neutralAspect,
                            scaleType = PreviewScaleType.FILL_CENTER,
                            isFrontFacing = isFrontFacing,
                        ),
                    )
                }
            }
        }
    }

    @Test
    @DisplayName("the failure log names every geometry input of the failed projection")
    fun geometryDescriptionCarriesTheInputs() {
        val frame = coachFrame(rotationDegrees = 90, sensorOrientation = 90)
        val text = AnalysisBridge.geometryDescription(
            target = DetectRect(0.1f, 0.1f, 0.2f, 0.2f),
            frame = frame,
            viewAspect = Float.NaN,
            isFrontFacing = false,
        )

        assertTrue(text.contains("viewAspect=NaN"), "the offending aspect must be in the line: $text")
        assertTrue(text.contains("sensorOrientation=90"), "the mounting angle must be in the line: $text")
        assertTrue(text.contains("rotationDegrees=90"), "the buffer rotation must be in the line: $text")
        assertTrue(text.contains("displayRotation=0"), "the derived display rotation must be in the line: $text")
        assertTrue(text.contains("facing=back"), "the facing must be in the line: $text")
        assertTrue(text.contains("scaleType=FILL_CENTER"), "the scale type must be in the line: $text")
        assertFalse(text.contains("\n"), "the log line must stay on one line: $text")
    }

    @Test
    @DisplayName("the fallback aspect is usable even when the frame does not know its size")
    fun fallbackViewAspectIsAlwaysUsable() {
        assertTrue(AnalysisBridge.fallbackViewAspect(coachFrame()) > 0f)

        val sizeless = CoachFrame(
            width = 0,
            height = 0,
            luma = ByteArray(0),
            rotationDegrees = 0,
            sensorOrientation = 0,
            timestampMs = 0L,
        )
        val fallback = AnalysisBridge.fallbackViewAspect(sizeless)
        assertTrue(fallback.isFinite() && fallback > 0f, "fallback=$fallback")
        assertNotNull(
            AnalysisBridge.projectToScreen(
                target = DetectRect(0.3f, 0.3f, 0.7f, 0.7f),
                frame = coachFrame(),
                viewAspect = fallback,
                scaleType = PreviewScaleType.FILL_CENTER,
                isFrontFacing = false,
            ),
            "a fallback aspect must still produce a drawable bracket",
        )
    }

    /** A 640x480 landscape analysis buffer, i.e. `sensorAspect` 4:3. */
    private fun coachFrame(
        rotationDegrees: Int = 0,
        sensorOrientation: Int = 0,
    ): CoachFrame = CoachFrame(
        width = FRAME_WIDTH,
        height = FRAME_HEIGHT,
        luma = ByteArray(0),
        rotationDegrees = rotationDegrees,
        sensorOrientation = sensorOrientation,
        timestampMs = 0L,
    )

    private fun assertRect(
        expected: DetectRect,
        actual: DetectRect?,
        delta: Float = DELTA,
    ) {
        assertNotNull(actual, "expected $expected but the projection returned null")
        val rect = actual ?: return
        assertEquals(expected.left, rect.left, delta, "left")
        assertEquals(expected.top, rect.top, delta, "top")
        assertEquals(expected.right, rect.right, delta, "right")
        assertEquals(expected.bottom, rect.bottom, delta, "bottom")
    }

    private companion object {
        /** Width of the analysis buffer the tests project from. */
        const val FRAME_WIDTH = 640

        /** Height of the analysis buffer the tests project from. */
        const val FRAME_HEIGHT = 480

        /** The buffer's own width / height, i.e. 4:3. */
        const val SENSOR_ASPECT = 640f / 480f

        /** A full revolution, for the CameraX rotation relation. */
        const val FULL_TURN = 360

        /**
         * Float tolerance. Quarter turns and the neutral-aspect cases are exact
         * up to one float rounding of `1 / (640 / 480)`, so anything looser
         * would hide a real half-pixel error and anything tighter would fail on
         * that rounding.
         */
        const val DELTA = 1e-4f
    }
}
