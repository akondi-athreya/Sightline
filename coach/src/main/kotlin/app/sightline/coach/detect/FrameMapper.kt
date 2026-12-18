package app.sightline.coach.detect

/**
 * Pure conversion between the three coordinate spaces Sightline has to reconcile: the detector's
 * SENSOR space, the on-screen PREVIEW space the guidance arrow is drawn in, and the frame the
 * saved photo ends up in (which is neither rotated nor mirrored relative to sensor space).
 *
 * ## Rotation convention
 *
 * **Every rotation here is a CLOCKWISE rotation of the image content about the centre of the unit
 * square, applied in the order sensor rotation, then display rotation, then horizontal mirroring
 * for a front-facing camera, and finally the preview scale mapping.**
 *
 * Read that sentence as the contract for every other comment in this file. Concretely, one
 * quarter turn clockwise maps a corner `(x, y)` to `(1 - y, x)`, so a rect in the top-left of the
 * sensor ends up in the TOP-RIGHT of the screen for a 90 degree sensor orientation.
 *
 * ## Spaces and inputs
 *
 * - `bounds` is in SENSOR space: normalised `0f..1f`, origin at the top-left of the buffer the
 *   detector produced, in that buffer's own orientation.
 * - The result is in PREVIEW space: normalised `0f..1f`, origin at the top-left of the preview
 *   view as drawn on the display in its current rotation.
 * - `sensorAspect` is the sensor buffer's width/height BEFORE any rotation.
 * - `viewAspect` is the preview view's width/height as laid out on screen, i.e. AFTER the display
 *   rotation has been applied. The two rotations therefore change the aspect ratio seen by the
 *   scale step by swapping it when the total rotation is odd.
 *
 * ## Guarantees
 *
 * - The output is always clamped to `0f..1f` and always finite, for any valid input.
 * - The output can legitimately have zero area: under [PreviewScaleType.FILL_CENTER] a rect can
 *   be cropped entirely out of view.
 * - A centred input rect maps to a centred output rect under every one of the 64 combinations of
 *   rotation, facing and scale type. This is the invariant the tests lean on hardest.
 * - A rect that pokes out of the sensor frame is intersected with the sensor frame first, so a
 *   partly-visible detection still produces a usable answer.
 * - Invalid input never throws; it returns [DetectRect.INVALID].
 */
object FrameMapper {

    /**
     * Maps [bounds] from sensor space to preview space.
     *
     * @param bounds rect in sensor space, normalised, origin top-left of the sensor buffer. A rect
     *   that extends past the sensor frame is intersected with it first; one that lies entirely
     *   outside returns [DetectRect.INVALID].
     * @param sensorOrientationDegrees the camera sensor's rotation relative to the device's
     *   natural orientation, exactly as Android's `CameraCharacteristics.SENSOR_ORIENTATION`
     *   reports it. Must be a multiple of 90 (0/90/180/270); anything else returns
     *   [DetectRect.INVALID].
     * @param displayRotationDegrees how far the display is rotated from its natural orientation,
     *   exactly as Android's `Display.getRotation()` reports it in degrees. Must be a multiple of
     *   90; anything else returns [DetectRect.INVALID].
     * @param isFrontFacing true when the active camera is front-facing, in which case the preview
     *   is mirrored horizontally but the saved photo is not.
     * @param scaleType whether the preview fills (crops) or fits (letterboxes) the view.
     * @param sensorAspect sensor buffer width/height, unrotated. Must be finite and positive.
     * @param viewAspect preview view width/height on screen. Must be finite and positive.
     * @return the rect in preview space, clamped to the unit square.
     */
    fun sensorToScreen(
        bounds: DetectRect,
        sensorOrientationDegrees: Int,
        displayRotationDegrees: Int,
        isFrontFacing: Boolean,
        scaleType: PreviewScaleType,
        sensorAspect: Float,
        viewAspect: Float,
    ): DetectRect {
        if (!bounds.hasFiniteCoordinates() || bounds.width <= 0f || bounds.height <= 0f) {
            return DetectRect.INVALID
        }
        // Detectors do emit boxes that overhang the buffer they were run on; the sensor has no
        // pixels out there, so intersect with the frame before doing anything else.
        val visibleBounds = bounds.clamped()
        if (visibleBounds.width <= 0f || visibleBounds.height <= 0f) {
            return DetectRect.INVALID
        }
        if (!sensorAspect.isFinite() || sensorAspect <= 0f) {
            return DetectRect.INVALID
        }
        if (!viewAspect.isFinite() || viewAspect <= 0f) {
            return DetectRect.INVALID
        }
        val sensorTurns = quarterTurnsOf(sensorOrientationDegrees) ?: return DetectRect.INVALID
        val displayTurns = quarterTurnsOf(displayRotationDegrees) ?: return DetectRect.INVALID

        // Android composes these as (sensor - display) for a back camera and (sensor + display)
        // for a front one. Getting the back-camera sign wrong is invisible in portrait (display
        // rotation 0) and inverts every coordinate the moment the phone is turned, so the whole
        // guidance cue points the wrong way in landscape. Verified against the platform formula.
        val totalTurns = if (isFrontFacing) {
            (sensorTurns + displayTurns) % DetectRect.QUARTER_TURNS
        } else {
            (sensorTurns - displayTurns + DetectRect.QUARTER_TURNS) % DetectRect.QUARTER_TURNS
        }

        var rect = visibleBounds.rotatedQuarterTurns(totalTurns)
        if (isFrontFacing) {
            rect = rect.flippedHorizontally()
        }

        // An odd number of quarter turns swaps the content's width and height, so the aspect the
        // scale step must reason about is the rotated one, while `viewAspect` is already expressed
        // in the display's rotated frame.
        val contentAspect = if (totalTurns % 2 == 0) sensorAspect else 1f / sensorAspect
        val aspectRatio = contentAspect / viewAspect
        val contentIsWider = aspectRatio > 1f

        // Fraction of the content that is visible along each axis, in content-normalised units.
        // Exactly one axis is fully visible; the other is cropped (FILL) or padded (FIT).
        val fills = scaleType == PreviewScaleType.FILL_CENTER
        val visibleFractionX = when {
            fills && contentIsWider -> 1f / aspectRatio
            fills -> 1f
            contentIsWider -> 1f
            else -> aspectRatio
        }
        val visibleFractionY = when {
            fills && contentIsWider -> 1f
            fills -> aspectRatio
            contentIsWider -> 1f / aspectRatio
            else -> 1f
        }

        if (!visibleFractionX.isFinite() || visibleFractionX <= 0f) {
            return DetectRect.INVALID
        }
        if (!visibleFractionY.isFinite() || visibleFractionY <= 0f) {
            return DetectRect.INVALID
        }

        val mapped = DetectRect(
            mapAxis(rect.left, visibleFractionX, scaleType),
            mapAxis(rect.top, visibleFractionY, scaleType),
            mapAxis(rect.right, visibleFractionX, scaleType),
            mapAxis(rect.bottom, visibleFractionY, scaleType),
        )
        return mapped.clamped()
    }

    /**
     * Maps one axis of a rect from content-normalised units into view-normalised units.
     *
     * `visibleFraction` is the fraction of the content visible along this axis and the visible
     * band is centred, so the mapping is symmetric about `0.5f` - which is why a centred rect
     * stays centred under every scale type.
     */
    private fun mapAxis(value: Float, visibleFraction: Float, scaleType: PreviewScaleType): Float {
        val offset = (1f - visibleFraction) * 0.5f
        return when (scaleType) {
            // Content overflows the view: the visible band is cropped out of the content.
            PreviewScaleType.FILL_CENTER -> (value - offset) / visibleFraction
            // Content fits inside the view: it occupies a centred band of the view.
            PreviewScaleType.FIT_CENTER -> value * visibleFraction + offset
        }
    }

    /**
     * Converts an angle in degrees to quarter turns, or null when the angle is not a multiple of
     * 90 and therefore not representable as an axis-aligned rotation.
     */
    private fun quarterTurnsOf(degrees: Int): Int? {
        if (degrees % 90 != 0) {
            return null
        }
        val normalised = ((degrees % 360) + 360) % 360
        return normalised / 90
    }
}
