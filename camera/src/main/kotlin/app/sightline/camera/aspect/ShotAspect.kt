package app.sightline.camera.aspect

/**
 * The shot aspect ratios Sightline offers in the capture UI.
 *
 * The ratio is stored as an integer pair rather than a single precomputed float
 * because the crop maths has to stay exact. A float such as 0.8 cannot represent
 * 4:5 exactly, and comparing `sourceWidth / sourceHeight == target.ratio` in
 * floating point is how "the source is already the right shape" cases end up
 * being cropped by one pixel. All geometry decisions are therefore made by
 * cross-multiplying the integers, and [ratio] exists only for display and for
 * approximate assertions.
 *
 * The pairs are width:height, so [RATIO_3_4] is a portrait 3:4 frame (0.75),
 * which is the shape the app labels "3:4" regardless of the sensor orientation.
 */
enum class ShotAspect(val widthRatio: Int, val heightRatio: Int) {

    /** Portrait three-by-four, the classic camera-app default. */
    RATIO_3_4(3, 4),

    /** Portrait four-by-five, slightly taller than 3:4; common for social posts. */
    RATIO_4_5(4, 5),

    /** Square. */
    RATIO_1_1(1, 1),

    /** Portrait nine-by-sixteen, the full-screen phone shape. */
    RATIO_9_16(9, 16);

    /**
     * Width divided by height, e.g. 0.75 for 3:4 and 0.5625 for 9:16.
     *
     * This is a convenience value for layout and for tolerance-based checks.
     * Do not use it to decide whether a source already matches the target;
     * compare the integer pairs instead, so that exact matches stay exact.
     */
    val ratio: Float get() = widthRatio.toFloat() / heightRatio.toFloat()

    /** Human readable label shown in the UI, e.g. "3:4" or "9:16". */
    fun label(): String = "$widthRatio:$heightRatio"
}
