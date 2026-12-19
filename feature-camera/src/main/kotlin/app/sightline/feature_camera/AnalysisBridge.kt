package app.sightline.feature_camera

import app.sightline.camera.analysis.AnalysisFrame
import app.sightline.coach.CoachConfig
import app.sightline.coach.CoachFrame
import app.sightline.coach.detect.DetectRect
import app.sightline.coach.detect.FrameMapper

/**
 * The one place the camera's frame type and the coach's frame type meet.
 *
 * WHY this file exists at all: `:camera` hands the analyser an
 * [AnalysisFrame] and `:coach` asks for a [CoachFrame], and neither module
 * may import the other - `:coach` is pure Kotlin precisely so the core loop
 * can be proven in a JVM test with no device, and `:camera` is an Android
 * module that would drag the framework into that test the moment the arrow
 * pointed that way. The two types therefore cross the boundary here, in the
 * module that is allowed to see both, and nowhere else. Every conversion is a
 * field-for-field copy or a single call into the coach's own geometry, so
 * there is nothing in this file to disagree with either side about.
 *
 * WHY the geometry lives here as well as the frame copy: the coach maps sensor
 * space to screen space with [FrameMapper], which is the only implementation of
 * that transform in the app. This class is the camera side of that call - it
 * owns the frame (and therefore the two angles the mapper needs) and it owns
 * the preview aspect the user is looking at. Applying the transform in one
 * function means the classic "the box is rotated the wrong way" bug has exactly
 * one place to live, and [AnalysisBridgeTest] pins all four of its cases
 * (identity, one rotation, front-camera mirror, clamping).
 */
object AnalysisBridge {

    /**
     * The preview scale type the coach is configured with.
     *
     * Read off a default [CoachConfig] rather than restated as a literal, so
     * this call and the controller's own internal mapping can never be told
     * different things about how the preview fills its view. The value is the
     * one the viewfinder actually uses: `PreviewView.ScaleType.FILL_CENTER`,
     * i.e. fill the box and crop the overflow.
     */
    private val previewScaleType = CoachConfig().previewScaleType

    /**
     * Copies an [AnalysisFrame] into the coach's [CoachFrame].
     *
     * The luma plane is COPIED, not aliased, even though [AnalysisFrame] already
     * documents its buffer as a private copy. WHY: the coach holds a frame
     * across several of its own steps (the scan scores the scene the analyser
     * delivered a moment ago), while the camera pipeline is free to recycle and
     * reuse buffers as soon as the analyser returns. A copy at the boundary
     * makes the frame's lifetime a property of this module instead of a promise
     * the pipeline has to keep, at the cost of one 300 KB `arraycopy` per frame -
     * negligible beside the full-buffer histogram the coach then runs over it,
     * and the alternative is a torn frame the scorer would happily score.
     *
     * @param frame the frame the analyser produced, owned by the camera module.
     * @return an independent coach frame carrying the same six values.
     */
    fun toCoachFrame(frame: AnalysisFrame): CoachFrame = CoachFrame(
        width = frame.width,
        height = frame.height,
        luma = frame.luma.copyOf(),
        rotationDegrees = frame.rotationDegrees,
        sensorOrientation = frame.sensorOrientation,
        timestampMs = frame.timestampMs,
    )

    /**
     * Maps a rect in normalised FRAME space to normalised SCREEN space.
     *
     * This is the app's single application of [FrameMapper]: it rotates the
     * sensor's rectangle once (never twice - the composition of the mounting
     * angle and the display rotation is the mapper's job, and
     * [displayRotationDegreesFor] is what makes the two numbers mean what the
     * mapper expects), mirrors it for a front lens, fits it to the preview's
     * aspect, and clamps the result into `0..1` so a subject that is half out of
     * frame still produces a drawable box rather than a negative coordinate.
     *
     * The clamping is done HERE rather than trusted from the mapper, because a
     * renderer that receives a rect outside `0..1` draws a bracket off the edge
     * of the preview; making the guarantee part of this function's contract is
     * what lets the overlay draw without its own sanitising pass.
     *
     * @param rect the box in normalised frame coordinates, as a detector or the
     *   scorer produced it.
     * @param frame the frame [rect] was measured on: it carries the two angles.
     * @param viewAspect width / height of the preview box the box will be drawn
     *   in. Must be `> 0`.
     * @param isFrontFacing true for the selfie lens, which is mirrored on
     *   screen.
     * @return the same box in normalised screen coordinates, inside `0..1`.
     */
    fun toScreenRect(
        rect: DetectRect,
        frame: CoachFrame,
        viewAspect: Float,
        isFrontFacing: Boolean,
    ): DetectRect {
        if (!rect.hasFiniteCoordinates()) return EMPTY_RECT
        val mapped = FrameMapper.sensorToScreen(
            bounds = rect,
            sensorOrientationDegrees = frame.sensorOrientation,
            displayRotationDegrees = displayRotationDegreesFor(frame, isFrontFacing),
            isFrontFacing = isFrontFacing,
            scaleType = previewScaleType,
            sensorAspect = frame.aspectRatio,
            viewAspect = viewAspect,
        )
        return clampToPreview(mapped)
    }

    /**
     * The display rotation implied by a frame's metadata, in degrees clockwise.
     *
     * WHY this inversion is needed: [CoachFrame.rotationDegrees] is the rotation
     * that makes the BUFFER upright for the current display, while
     * [FrameMapper] composes the display rotation with the lens's mounting angle
     * itself. Passing `rotationDegrees` straight in would subtract the mounting
     * angle from a number that already has it folded in - the box would be
     * rotated twice, which is the exact bug this file is arranged to prevent.
     * Recovering the display rotation first means the mapper applies the
     * rotation exactly once.
     *
     * The two CameraX relations are used, and they differ by the sign of the
     * mounting angle because the front lens is mirrored:
     *
     * - back:  `rotationDegrees = sensorOrientation - displayRotation`
     * - front: `rotationDegrees = sensorOrientation + displayRotation`
     *
     * Both are reduced into `0..359` so a negative intermediate cannot leak into
     * the mapper as a negative rotation.
     *
     * @param frame the frame whose metadata to read.
     * @param isFrontFacing which of the two relations applies.
     * @return the display rotation in `0..359`.
     */
    fun displayRotationDegreesFor(frame: CoachFrame, isFrontFacing: Boolean): Int {
        val raw = if (isFrontFacing) {
            frame.rotationDegrees - frame.sensorOrientation
        } else {
            frame.sensorOrientation - frame.rotationDegrees
        }
        return ((raw % FULL_TURN_DEGREES) + FULL_TURN_DEGREES) % FULL_TURN_DEGREES
    }

    /**
     * Normalises a mapped rect: corners in reading order, then into `0..1`.
     *
     * The mapper may hand back a rect whose corners crossed over (a rotation
     * through 90 or 270 degrees does that) or which extends past the preview
     * (a subject at the edge). Both are legal measurements and neither is
     * drawable, so they are folded into the one shape the overlay can use.
     */
    private fun clampToPreview(rect: DetectRect): DetectRect {
        if (!rect.hasFiniteCoordinates()) return EMPTY_RECT
        val left = minOf(rect.left, rect.right).coerceIn(0f, 1f)
        val right = maxOf(rect.left, rect.right).coerceIn(0f, 1f)
        val top = minOf(rect.top, rect.bottom).coerceIn(0f, 1f)
        val bottom = maxOf(rect.top, rect.bottom).coerceIn(0f, 1f)
        return DetectRect(left, top, right, bottom)
    }

    /** A rect with no area, used when there is nothing honest to draw. */
    private val EMPTY_RECT = DetectRect(0f, 0f, 0f, 0f)

    /** A full revolution, used to reduce a rotation into `0..359`. */
    private const val FULL_TURN_DEGREES = 360
}
