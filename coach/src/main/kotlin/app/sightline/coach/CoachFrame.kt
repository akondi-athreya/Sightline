package app.sightline.coach

/**
 * One frame handed to the coach: the pixels and the metadata it needs, and
 * nothing else.
 *
 * ## WHY this type exists instead of the camera's own frame
 *
 * The camera module has a richer frame type, `AnalysisFrame` in
 * `app.sightline.camera.analysis`, which is the honest record of what the
 * analyser captured: it owns a copy of the Y plane, it knows the sensor
 * mounting angle, and it is produced on the analysis thread right after the
 * `ImageProxy` loan is copied.
 *
 * The coach module cannot import it. The `:coach` module is pure Kotlin - no
 * Android, no CameraX - because that is what lets the entire core loop (scan,
 * guide, zoom, capture) be proven in a JVM unit test with no device and no
 * emulator. `:camera` is an Android module, and `:coach` must not depend on it,
 * or the dependency arrow reverses and the coach can no longer be tested
 * without the framework. So the frame crosses the boundary as *this* type: a
 * plain Kotlin value that carries exactly the four numbers and the one buffer
 * the controller actually reads.
 *
 * The mapping happens once, at the boundary, in the camera module:
 *
 * ```
 * val coachFrame = CoachFrame(
 *     width = analysisFrame.width,
 *     height = analysisFrame.height,
 *     luma = analysisFrame.luma,
 *     rotationDegrees = analysisFrame.rotationDegrees,
 *     sensorOrientation = analysisFrame.sensorOrientation,
 *     timestampMs = analysisFrame.timestampMs,
 * )
 * ```
 *
 * That mapping is a field-for-field copy with no conversion logic, which is
 * deliberate: there is nothing in it to get wrong, and it is the only place
 * the two frame types meet. It lives in the camera module (a later task); this
 * file defines the type it maps to.
 *
 * ## WHY this is not a `data class`
 *
 * [luma] is a `ByteArray`. A `data class` would generate `equals`/`hashCode`
 * that compare arrays by *reference* - arrays inherit identity semantics from
 * `Object` - which would be a lie in both directions: two frames with identical
 * pixels would compare unequal, and two references to the same array would
 * compare equal while their dimensions disagreed. Identity equality is the
 * honest answer for a frame anyway: a frame is a moment in time, not a value.
 * So the class is written out by hand, with a [toString] that prints the shape
 * of the frame rather than the contents of the buffer.
 *
 * ## Contents
 *
 * - [width] / [height] are the pixel dimensions of the *analysis* stream, not
 *   the sensor. The analyser is bound at a fixed small resolution, so a
 *   detector or a histogram that assumes full resolution will be wrong about
 *   the scale of what it sees.
 * - [luma] is the Y plane, tightly packed, exactly `width * height` bytes, one
 *   unsigned byte per pixel: `0` black, `255` white. It carries no row padding,
 *   so index arithmetic is `y * width + x` and nothing else. Read it through
 *   `and 0xFF` - a Kotlin `Byte` is signed, and `255` reads back as `-1`.
 * - [rotationDegrees] is `ImageProxy.imageInfo.rotationDegrees`: the clockwise
 *   rotation that must be applied to the buffer to make it upright for the
 *   *current display rotation*. It is display-relative, and it changes when the
 *   phone is turned even though the buffer does not.
 * - [sensorOrientation] is the camera's `SENSOR_ORIENTATION`, a property of the
 *   hardware that never changes for a given lens. `0` means it could not be
 *   read; treat geometry derived from it as unverified rather than assuming the
 *   sensor is mounted straight.
 * - [timestampMs] is the frame's capture timestamp in milliseconds,
 *   monotonic. It is the coach's only clock: the duplicate-frame guard, the
 *   auto-capture dwell and the solver's persistence window all advance on it.
 *
 * Instances are immutable in the sense that matters: every field is a `val`,
 * and [luma] is a copy that the camera module made and no other component
 * writes to. The array is exposed directly rather than behind a getter that
 * clones on every access, because the histogram reads it once per frame and
 * cloning there would double the allocation cost of the pipeline; the
 * convention, as with the camera module's own frame, is that consumers read it
 * and never write to it.
 *
 * @property width frame width in pixels, `> 0` for a frame the analyser
 *   produced.
 * @property height frame height in pixels, `> 0` for a frame the analyser
 *   produced.
 * @property luma tightly packed Y plane, `width * height` unsigned bytes.
 * @property rotationDegrees clockwise rotation to upright the buffer for the
 *   current display, from `ImageProxy.imageInfo`.
 * @property sensorOrientation the lens's sensor orientation in degrees, `0`
 *   when unknown.
 * @property timestampMs capture timestamp in milliseconds, monotonic.
 */
class CoachFrame(
    val width: Int,
    val height: Int,
    val luma: ByteArray,
    val rotationDegrees: Int,
    val sensorOrientation: Int,
    val timestampMs: Long,
) {

    /** Number of pixels the frame covers, i.e. the expected size of [luma]. */
    val pixelCount: Int
        get() = width * height

    /**
     * True when the buffer holds exactly the pixels its dimensions promise.
     *
     * A short read leaves this false; consumers that index by `y * width + x`
     * should check it rather than reading past the end of the array.
     */
    val isComplete: Boolean
        get() = width > 0 && height > 0 && luma.size == pixelCount

    /**
     * Width divided by height of the buffer, unrotated, or
     * [DEFAULT_ASPECT] for a degenerate frame.
     *
     * The fallback exists because a zero or negative aspect would divide by
     * zero inside the frame scorer, which asks for `width / height` to convert
     * between a normalised rect and a pixel rect.
     */
    val aspectRatio: Float
        get() = if (width <= 0 || height <= 0) DEFAULT_ASPECT else width.toFloat() / height.toFloat()

    override fun toString(): String =
        "CoachFrame(${width}x$height, luma=${luma.size}B, rotation=$rotationDegrees, " +
            "sensor=$sensorOrientation, ts=${timestampMs}ms)"

    companion object {

        /** Aspect reported for a frame whose dimensions are not usable. */
        const val DEFAULT_ASPECT: Float = 4f / 3f
    }
}
