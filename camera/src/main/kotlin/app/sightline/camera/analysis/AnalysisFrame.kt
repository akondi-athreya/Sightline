package app.sightline.camera.analysis

/**
 * One frame handed to the coach: an immutable snapshot of what the camera saw.
 *
 * Why this type exists at all: `ImageProxy` is a loan. The buffer behind it is owned by the camera
 * pipeline and is recycled the moment the analyser returns, so anything that stores it - or the
 * `ByteBuffer` it exposes - is holding a reference into memory that is about to be overwritten by
 * the next frame. The coach runs detection, drawing and scoring across several frames, so it must
 * be given a *copy* whose lifetime it controls. That copy is made once, on the analysis thread, in
 * [AnalysisController], before this object is constructed.
 *
 * ## Why this is not a `data class`
 *
 * A `data class` would generate `equals`/`hashCode` that compare [luma] by *reference* (arrays
 * inherit `Object` identity semantics), which is a trap: two frames with identical pixels would
 * compare unequal, and two references to the same array would compare equal while their metadata
 * disagreed. Identity equality is the honest answer here - a frame is a moment in time, not a
 * value - so the class is written out by hand with a [toString] that prints the shape of the frame
 * instead of the contents of the buffer.
 *
 * ## Contents
 *
 * - [width] / [height] are the pixel dimensions of the *analysis* stream, not the sensor. The
 *   analyser is bound at 640x480 on purpose (see [AnalysisController]), so a detector that assumes
 *   full resolution will be wrong about the scale of what it sees.
 * - [luma] is the Y plane, tightly packed, exactly `width * height` bytes, one unsigned byte per
 *   pixel: `0` black, `255` white. It carries no row padding, so index arithmetic is
 *   `y * width + x` and nothing else.
 * - [rotationDegrees] is `ImageProxy.imageInfo.rotationDegrees`: the clockwise rotation that must
 *   be applied to the buffer to make it upright for the *current display rotation*. It is the
 *   display-relative number the detector needs, and it changes when the phone is turned even though
 *   the buffer does not.
 * - [sensorOrientation] is the camera's `SENSOR_ORIENTATION`, which is a property of the hardware
 *   and never changes for a given lens. `FrameMapper` needs it because the mapping from sensor
 *   space to screen space is a function of the sensor's mounting angle, the display rotation and
 *   the lens facing - [rotationDegrees] alone is not enough to recover that composition. A value of
 *   `0` means the orientation could not be read (non-camera2 backend); treat mapping results as
 *   unverified in that case rather than assuming the sensor is mounted straight.
 * - [timestampMs] is the frame's capture timestamp in milliseconds (`ImageProxy` reports
 *   nanoseconds), monotonic, useful for throttling detection and for ordering results.
 *
 * Instances are immutable in the sense that matters: every field is a `val`, and [luma] is a
 * private copy that no other component holds a reference to. The array is exposed directly rather
 * than behind a getter that clones on every access, because a detector reads it per frame and
 * cloning there would double the allocation cost of the pipeline; the convention is that consumers
 * read it and never write to it.
 *
 * @property width frame width in pixels, `> 0` for a frame the analyser produced.
 * @property height frame height in pixels, `> 0` for a frame the analyser produced.
 * @property luma tightly packed Y plane, `width * height` bytes.
 * @property rotationDegrees clockwise rotation to upright the buffer for the current display.
 * @property timestampMs capture timestamp in milliseconds.
 * @property sensorOrientation the lens's sensor orientation in degrees, `0` when unknown.
 */
class AnalysisFrame(
    val width: Int,
    val height: Int,
    val luma: ByteArray,
    val rotationDegrees: Int,
    val timestampMs: Long,
    val sensorOrientation: Int,
    /** See [colour]. */
    private val readColour: (Int) -> IntArray? = { null },
) {

    /**
     * The upright picture squeezed to [size] x [size], packed 0xRRGGBB. Read from the camera's own
     * buffer, so it only works while the analyzer is running on this frame; null afterwards.
     */
    fun colour(size: Int): IntArray? = readColour(size)

    /** Number of pixels the frame covers, i.e. the expected size of [luma]. */
    val pixelCount: Int
        get() = width * height

    /**
     * True when the buffer holds exactly the pixels its dimensions promise.
     *
     * A short read leaves this false; consumers that index by `y * width + x` should check it
     * rather than reading past the end of the array.
     */
    val isComplete: Boolean
        get() = width > 0 && height > 0 && luma.size == pixelCount

    /** Width divided by height of the analysis buffer, unrotated. `0f` for a degenerate frame. */
    val aspectRatio: Float
        get() = if (width <= 0 || height <= 0) 0f else width.toFloat() / height.toFloat()

    override fun toString(): String =
        "AnalysisFrame(${width}x$height, luma=${luma.size}B, rotation=$rotationDegrees, " +
            "sensor=$sensorOrientation, ts=${timestampMs}ms)"
}
