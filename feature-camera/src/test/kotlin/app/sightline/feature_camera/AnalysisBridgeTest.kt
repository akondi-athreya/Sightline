package app.sightline.feature_camera

import app.sightline.camera.analysis.AnalysisFrame
import app.sightline.coach.CoachFrame
import app.sightline.coach.detect.DetectRect
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins [AnalysisBridge], the only place the camera's frame type and the coach's
 * frame type meet and the only place `FrameMapper` is applied.
 *
 * Every assertion here is about a failure that would be invisible in review and
 * obvious on a phone: a field that was silently dropped, a box rotated twice, a
 * selfie preview whose bracket is mirrored the wrong way, a box drawn off the
 * edge of the preview.
 */
class AnalysisBridgeTest {

    /**
     * Every field crosses the boundary, and the luma plane is an independent
     * copy rather than an alias into the pipeline's recycled buffer.
     */
    @Test
    fun toCoachFrameCopiesEveryFieldAndTheLumaPlane() {
        val luma = ByteArray(WIDTH * HEIGHT) { index -> (index % 251).toByte() }
        val source = AnalysisFrame(
            width = WIDTH,
            height = HEIGHT,
            luma = luma,
            rotationDegrees = 90,
            timestampMs = 1_700_000_000_123L,
            sensorOrientation = 270,
        )

        val coach = AnalysisBridge.toCoachFrame(source)

        assertEquals(WIDTH, coach.width)
        assertEquals(HEIGHT, coach.height)
        assertEquals(90, coach.rotationDegrees)
        assertEquals(270, coach.sensorOrientation)
        assertEquals(1_700_000_000_123L, coach.timestampMs)
        // Same bytes...
        assertArrayEquals(luma, coach.luma)
        // ...but not the same array: the pipeline may recycle its buffer as soon
        // as the analyser returns, and the coach holds a frame across several of
        // its own steps.
        assertNotSame(luma, coach.luma)
        assertTrue(coach.isComplete)
    }

    /**
     * The unrotated back-camera case: a centred box is returned unchanged.
     *
     * Sensor 0 with a buffer rotation of 0 means the display is also at 0, so
     * the mapper has nothing to rotate and nothing to mirror. The preview aspect
     * is the frame's own, so there is no crop to apply either - any movement
     * here would be a bug in the composition, not in the geometry.
     */
    @Test
    fun toScreenRectReturnsTheSameCentredRectForAnUprightBackCamera() {
        val frame = coachFrame(rotationDegrees = 0, sensorOrientation = 0)
        val centred = DetectRect(0.35f, 0.35f, 0.65f, 0.65f)

        val screen = AnalysisBridge.toScreenRect(
            rect = centred,
            frame = frame,
            viewAspect = 4f / 3f,
            isFrontFacing = false,
        )

        assertRect(0.35f, 0.35f, 0.65f, 0.65f, screen)
    }

    /**
     * Sensor mounted at 90 degrees, display at 0: the box is rotated exactly
     * once, by 90 degrees clockwise.
     *
     * The frame reports `rotationDegrees = 90` and `sensorOrientation = 90`,
     * which is the metadata a landscape sensor produces when the display is
     * upright. The expected corners are worked out by hand from the clockwise
     * unit-square map `(x, y) -> (1 - y, x)`:
     *
     * ```
     * (0.30, 0.40) -> (0.60, 0.30)      (0.70, 0.40) -> (0.60, 0.70)
     * (0.30, 0.60) -> (0.40, 0.30)      (0.70, 0.60) -> (0.40, 0.70)
     * ```
     *
     * so the result is left 0.40, top 0.30, right 0.60, bottom 0.70. A rect that
     * came back as 0.30/0.40/0.70/0.60 would mean the rotation was skipped; a
     * rect of 0.40/0.70/0.60/0.30 would mean it was applied twice.
     */
    @Test
    fun toScreenRectRotatesExactlyOnceWhenTheSensorIsAtNinetyDegrees() {
        val frame = coachFrame(rotationDegrees = 90, sensorOrientation = 90)

        val screen = AnalysisBridge.toScreenRect(
            rect = DetectRect(0.30f, 0.40f, 0.70f, 0.60f),
            frame = frame,
            // A 640x480 buffer rotated by 90 degrees is displayed 480x640.
            viewAspect = 0.75f,
            isFrontFacing = false,
        )

        assertRect(0.40f, 0.30f, 0.60f, 0.70f, screen)
    }

    /**
     * The front lens at zero rotation is mirrored horizontally.
     *
     * A selfie preview is flipped so the user sees themselves as in a mirror,
     * which means a box measured on the buffer has to be flipped with it or the
     * bracket sits on the opposite side of the face. `(left, right)` becomes
     * `(1 - right, 1 - left)`; the vertical edges are untouched.
     */
    @Test
    fun toScreenRectMirrorsAFrontCameraAtZeroRotation() {
        val frame = coachFrame(rotationDegrees = 0, sensorOrientation = 0)

        val screen = AnalysisBridge.toScreenRect(
            rect = DetectRect(0.20f, 0.30f, 0.50f, 0.60f),
            frame = frame,
            viewAspect = 4f / 3f,
            isFrontFacing = true,
        )

        assertRect(0.50f, 0.30f, 0.80f, 0.60f, screen)
    }

    /**
     * A box that hangs off the frame is clamped into `0..1`.
     *
     * A subject half out of shot is a normal measurement - the solver answers it
     * with "pan left", not with an error - so the bridge must hand the overlay
     * something drawable rather than a negative coordinate that would paint a
     * bracket outside the preview.
     */
    @Test
    fun toScreenRectClampsABoxThatLeavesTheFrame() {
        val frame = coachFrame(rotationDegrees = 0, sensorOrientation = 0)

        val screen = AnalysisBridge.toScreenRect(
            rect = DetectRect(-0.20f, 0.90f, 0.40f, 1.40f),
            frame = frame,
            viewAspect = 4f / 3f,
            isFrontFacing = false,
        )

        assertRect(0f, 0.90f, 0.40f, 1f, screen)
        assertTrue(screen.left >= 0f && screen.top >= 0f)
        assertTrue(screen.right <= 1f && screen.bottom <= 1f)
    }

    /**
     * The display rotation is recovered from the frame's metadata, not guessed.
     *
     * This is the number that keeps the mapper from applying the sensor angle
     * twice: for a back lens the buffer rotation is the mounting angle MINUS the
     * display rotation, and for the front lens it is the sum, because the
     * mirroring flips the sign. Both relations are pinned here so a change to
     * one of them cannot pass unnoticed.
     */
    @Test
    fun displayRotationIsRecoveredFromTheBufferRotation() {
        assertEquals(
            0,
            AnalysisBridge.displayRotationDegreesFor(
                coachFrame(rotationDegrees = 90, sensorOrientation = 90),
                isFrontFacing = false,
            ),
        )
        assertEquals(
            90,
            AnalysisBridge.displayRotationDegreesFor(
                coachFrame(rotationDegrees = 270, sensorOrientation = 0),
                isFrontFacing = false,
            ),
        )
        assertEquals(
            0,
            AnalysisBridge.displayRotationDegreesFor(
                coachFrame(rotationDegrees = 0, sensorOrientation = 0),
                isFrontFacing = true,
            ),
        )
        assertEquals(
            90,
            AnalysisBridge.displayRotationDegreesFor(
                coachFrame(rotationDegrees = 90, sensorOrientation = 0),
                isFrontFacing = true,
            ),
        )
    }

    /** A degenerate rect is rejected rather than mapped into a NaN. */
    @Test
    fun toScreenRectReturnsAnEmptyRectForANonFiniteBox() {
        val screen = AnalysisBridge.toScreenRect(
            rect = DetectRect(Float.NaN, 0.1f, 0.2f, 0.3f),
            frame = coachFrame(rotationDegrees = 0, sensorOrientation = 0),
            viewAspect = 4f / 3f,
            isFrontFacing = false,
        )

        assertEquals(0f, screen.width, DELTA)
        assertEquals(0f, screen.height, DELTA)
        assertFalse(screen.width > 0f)
    }

    private fun coachFrame(rotationDegrees: Int, sensorOrientation: Int): CoachFrame = CoachFrame(
        width = WIDTH,
        height = HEIGHT,
        luma = ByteArray(WIDTH * HEIGHT),
        rotationDegrees = rotationDegrees,
        sensorOrientation = sensorOrientation,
        timestampMs = 0L,
    )

    private fun assertRect(
        expectedLeft: Float,
        expectedTop: Float,
        expectedRight: Float,
        expectedBottom: Float,
        actual: DetectRect,
    ) {
        assertEquals("left", expectedLeft, actual.left, DELTA)
        assertEquals("top", expectedTop, actual.top, DELTA)
        assertEquals("right", expectedRight, actual.right, DELTA)
        assertEquals("bottom", expectedBottom, actual.bottom, DELTA)
    }

    private companion object {
        /** The analyser's bound size: small, fixed, and not the sensor's. */
        const val WIDTH = 640

        /** See [WIDTH]. */
        const val HEIGHT = 480

        /** Float tolerance: every value asserted is exact to well inside this. */
        const val DELTA = 0.0001f
    }
}
