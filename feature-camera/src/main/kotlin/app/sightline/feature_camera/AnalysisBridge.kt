package app.sightline.feature_camera

import app.sightline.camera.analysis.AnalysisFrame
import app.sightline.coach.CoachConfig
import app.sightline.coach.CoachFrame
import app.sightline.coach.detect.DetectRect
import app.sightline.coach.detect.FrameMapper
import app.sightline.coach.detect.PreviewScaleType
import java.util.Locale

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
 * one place to live, and [BracketProjectionTest] pins all of its cases
 * (identity, one rotation, front-camera mirror, unusable aspect, edge clamp).
 *
 * ## WHY [projectToScreen] reports failure instead of returning an empty rect
 *
 * The previous shape of this file had one entry point, `toScreenRect`, which
 * returned a `DetectRect` - never null - and answered "I cannot map this" with
 * [EMPTY_RECT]. That is the wrong contract for the caller that matters. The
 * overlay draws from `CoachUiState.targetRect`, and `CoachViewModel.publish()`
 * turns any zero-area rect into `null`, so *six different failures* (a
 * non-finite target, a degenerate target, an unusable view aspect, an unusable
 * sensor aspect, an angle that is not a quarter turn, a target cropped
 * entirely out of view) all arrived at the overlay as the same value as "the
 * coach has no target". The bracket silently did not appear and nothing in the
 * app could say why. A `null` return makes "there is nothing honest to draw"
 * explicit and lets the caller log the geometry once; see
 * [geometryDescription]. [toScreenRect] is kept for callers that genuinely want
 * an empty rect, and is now a thin wrapper over this function.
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
     *
     * Public so a caller that has to build its own projection (the view model
     * does, once per published frame) does not have to invent the value or
     * reach into the coach module for it.
     */
    val scaleType: PreviewScaleType = CoachConfig().previewScaleType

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
     * Maps a rect in normalised FRAME space to normalised SCREEN space, or
     * returns null when that mapping is not possible or not drawable.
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
     * WHY this is a separate, pure function with the scale type as a parameter:
     * it is the whole bug class in one signature. Every input that can be
     * wrong - the target, the two frame angles, the sensor aspect, the view
     * aspect, the facing and the scale type - is an argument, so a JVM test can
     * pin every one of them without a camera, a view or a device, and so the
     * caller can log exactly which of them was unusable. It touches no state,
     * reads no field and allocates nothing, which is what makes it provable.
     *
     * @param target the box in normalised frame coordinates, as a detector or
     *   the scorer produced it.
     * @param frame the frame [target] was measured on: it carries the two
     *   angles and the sensor aspect.
     * @param viewAspect width / height of the preview box the box will be drawn
     *   in. Must be finite and `> 0`; anything else returns null rather than a
     *   rect full of NaN.
     * @param scaleType how the preview fills its view, i.e. whether the
     *   overflow is cropped or the content is letterboxed.
     * @param isFrontFacing true for the selfie lens, which is mirrored on
     *   screen.
     * @return the same box in normalised screen coordinates, inside `0..1` and
     *   with strictly positive area, or null when there is nothing drawable.
     */
    fun projectToScreen(
        target: DetectRect,
        frame: CoachFrame,
        viewAspect: Float,
        scaleType: PreviewScaleType,
        isFrontFacing: Boolean,
    ): DetectRect? {
        // Every guard below is a value a real device can actually deliver, and
        // each one used to end as an invisible empty rect. They are ordered
        // from the cheapest to the most expensive so a bad frame costs nothing.
        if (!target.hasFiniteCoordinates()) return null
        if (target.width <= 0f || target.height <= 0f) return null
        // NaN and Infinity are the interesting cases: a layout that measures
        // 0 x 0 before the first pass computes `0f / 0f`, which is NaN, and
        // `NaN <= 0f` is false - so a plain sign check does NOT catch it. It
        // has to be rejected here as well as at the setter, because this
        // function is also called with values that never went through it.
        if (!viewAspect.isFinite() || viewAspect <= 0f) return null
        val sensorAspect = frame.aspectRatio
        if (!sensorAspect.isFinite() || sensorAspect <= 0f) return null
        // FrameMapper can only represent axis-aligned rotations; an angle that
        // is not a multiple of 90 is corrupt metadata, not a scene.
        if (!isQuarterTurnMultiple(frame.sensorOrientation)) return null
        if (!isQuarterTurnMultiple(frame.rotationDegrees)) return null

        val mapped = FrameMapper.sensorToScreen(
            bounds = target,
            sensorOrientationDegrees = frame.sensorOrientation,
            displayRotationDegrees = displayRotationDegreesFor(frame, isFrontFacing),
            isFrontFacing = isFrontFacing,
            scaleType = scaleType,
            sensorAspect = sensorAspect,
            viewAspect = viewAspect,
        )
        val clamped = clampToPreview(mapped)
        if (!clamped.hasFiniteCoordinates()) return null
        // Zero area is a real answer from the mapper (a target cropped entirely
        // out of the FILL_CENTER band) and it is not drawable, but it is NOT
        // the same thing as "the coach has no target". Reporting it as null is
        // what lets the caller tell the two apart.
        if (clamped.width <= 0f || clamped.height <= 0f) return null
        return clamped
    }

    /**
     * Maps a rect in normalised FRAME space to normalised SCREEN space.
     *
     * Kept for callers that want a total function; [projectToScreen] is the one
     * that can report failure and is what the view model uses. Everything the
     * old KDoc said about this transform still holds - it is the app's single
     * application of [FrameMapper] and it clamps into `0..1`.
     *
     * @param rect the box in normalised frame coordinates.
     * @param frame the frame [rect] was measured on.
     * @param viewAspect width / height of the preview box.
     * @param isFrontFacing true for the selfie lens.
     * @return the box in normalised screen coordinates, or [EMPTY_RECT] when
     *   there is nothing drawable. Use [projectToScreen] to learn which.
     */
    fun toScreenRect(
        rect: DetectRect,
        frame: CoachFrame,
        viewAspect: Float,
        isFrontFacing: Boolean,
    ): DetectRect = projectToScreen(
        target = rect,
        frame = frame,
        viewAspect = viewAspect,
        scaleType = scaleType,
        isFrontFacing = isFrontFacing,
    ) ?: EMPTY_RECT

    /**
     * The aspect to assume when the preview has not been measured yet.
     *
     * The frame's own aspect, i.e. "the preview shows the whole buffer". That is
     * not the true geometry of a FILL_CENTER preview, so the box it produces is
     * placed approximately - but a bracket in the right corner of the screen is
     * a far better failure than no bracket at all, and it is what makes the
     * feature observable while the layout is still settling.
     *
     * @param frame the frame being projected.
     * @return a finite, positive aspect, falling back to
     *   [CoachFrame.DEFAULT_ASPECT] when even the frame does not know its size.
     */
    fun fallbackViewAspect(frame: CoachFrame): Float {
        val aspect = frame.aspectRatio
        if (!aspect.isFinite() || aspect <= 0f) return CoachFrame.DEFAULT_ASPECT
        return aspect
    }

    /**
     * One line describing every input of a projection, for a failure log.
     *
     * WHY: "the bracket does not appear" is unactionable, and the geometry is
     * the only thing that can explain it. This is the single line that settles
     * whether the aspect was the placeholder, whether the angles were corrupt,
     * or whether the target was cropped away - printed once, when the coach has
     * a target and the screen does not, which is a bug rather than a state.
     *
     * @param target the frame-space box that failed to project.
     * @param frame the frame it was measured on.
     * @param viewAspect the aspect that was used for the attempt.
     * @param isFrontFacing the facing that was used for the attempt.
     * @return a single-line, locale-independent description.
     */
    fun geometryDescription(
        target: DetectRect,
        frame: CoachFrame,
        viewAspect: Float,
        isFrontFacing: Boolean,
    ): String = String.format(
        Locale.ROOT,
        "target=(%.4f,%.4f,%.4f,%.4f) frame=%dx%d sensorAspect=%s " +
            "sensorOrientation=%d rotationDegrees=%d displayRotation=%d " +
            "viewAspect=%s facing=%s scaleType=%s",
        target.left,
        target.top,
        target.right,
        target.bottom,
        frame.width,
        frame.height,
        frame.aspectRatio.toString(),
        frame.sensorOrientation,
        frame.rotationDegrees,
        displayRotationDegreesFor(frame, isFrontFacing),
        viewAspect.toString(),
        if (isFrontFacing) "front" else "back",
        scaleType.name,
    )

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
     * Note the useful consequence, which is why this round trip is safe: fed
     * back into [FrameMapper], the back relation gives
     * `sensorTurns - displayTurns == rotationTurns` and the front one gives
     * `sensorTurns + displayTurns == rotationTurns`, so the composed rotation is
     * exactly [CoachFrame.rotationDegrees] for both lenses. The inversion is
     * self-cancelling by construction, and [BracketProjectionTest] pins it for
     * all sixteen sensor/display combinations.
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
     * True when [degrees] is an angle [FrameMapper] can represent.
     *
     * A rotation that is not a multiple of 90 is not a rotation of a pixel grid,
     * so it is corrupt metadata; the mapper answers such a value with
     * [DetectRect.INVALID], and the caller needs to know that before it logs a
     * failed projection as a layout problem.
     */
    private fun isQuarterTurnMultiple(degrees: Int): Boolean = degrees % 90 == 0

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
