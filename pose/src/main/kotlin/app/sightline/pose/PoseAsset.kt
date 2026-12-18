package app.sightline.pose

/**
 * A normalised point inside a cropped silhouette PNG.
 *
 * Coordinates are 0..1 with the origin at the top-left of the cropped image, exactly as
 * `manifest.schema.json` defines them, so nothing downstream has to know the pixel size.
 * They are stored as [Float] because the only consumer is the overlay geometry, which is
 * float all the way down; a [Double] here would just be widened back on every frame.
 */
data class PoseAnchor(val x: Float, val y: Float) {

    /**
     * Whether the point lies inside the image box.
     *
     * The registry rejects anything outside 0..1 at load time rather than clamping it: an
     * out-of-range anchor means the crop and the anchors disagree, and pinning a wrong
     * anchor to the detected person's box would silently misplace the overlay. Better to
     * drop the pose and count it than to draw it in the wrong place.
     */
    fun isNormalised(): Boolean = x >= 0f && x <= 1f && y >= 0f && y <= 1f
}

/**
 * The four alignment anchors the overlay needs.
 *
 * Semantics come straight from the manifest contract and are worth restating, because
 * "left" is the classic source of a mirrored overlay:
 *  - [leftHand] / [rightHand] are **image space**: the leftmost and rightmost hand in the
 *    picture, not the figure's anatomical hands.
 *  - [feet] is the midpoint of the ankles on the foot line. After the pipeline's tight crop
 *    that line is the bottom row, so its y is ~1.0, and the overlay pins it to the bottom of
 *    the detected person's bounding box.
 */
data class PoseAnchors(
    val head: PoseAnchor,
    val leftHand: PoseAnchor,
    val rightHand: PoseAnchor,
    val feet: PoseAnchor,
)

/**
 * Direction the figure faces on the viewfinder.
 *
 * [UNKNOWN] exists so a manifest written by a newer pipeline does not crash an older build.
 * Unlike [PoseCategory] an unknown facing is *not* a reason to drop the pose: facing only
 * informs the copy on the card, it does not decide which section the pose belongs to, so a
 * pose with an unreadable facing is still correctly placed and still safe to overlay.
 */
enum class PoseFacing(val manifestName: String) {
    FRONT("front"),
    LEFT("left"),
    RIGHT("right"),
    BACK("back"),
    UNKNOWN("");

    companion object {

        /** Maps a manifest string to a facing, falling back to [UNKNOWN] rather than throwing. */
        fun fromManifest(value: String?): PoseFacing {
            if (value == null) return UNKNOWN
            for (facing in entries) {
                if (facing != UNKNOWN && facing.manifestName == value) return facing
            }
            return UNKNOWN
        }
    }
}

/**
 * One usable silhouette, mirroring a single entry of `tools/poses/poses.json`.
 *
 * Instances are only ever built by [PoseRegistry] after the entry has been validated, so
 * every field here is known-good: the category is one of the six real sections, the
 * dimensions are positive, the anchors are inside the image box and the provenance strings
 * are non-empty. That is why the overlay code can read [width], [height] and [anchors]
 * without re-checking them on every draw.
 *
 * @property id stable identifier, also the PNG's filename stem; the key favourites and
 *   analytics are stored against, so it is never reused for a different pose.
 * @property category the pose browser section this silhouette belongs to.
 * @property facing direction the figure faces, informational only.
 * @property file path to the PNG relative to the manifest, kept as written by the pipeline.
 * @property width pixel width of the tightly cropped PNG.
 * @property height pixel height of the tightly cropped PNG.
 * @property anchors normalised head / hands / feet points used to align the overlay.
 * @property licence SPDX identifier or short licence name; never empty.
 * @property source provenance specific enough for a reviewer to check the licence claim.
 * @property devOnly true for generated placeholders, which must never reach a release build.
 *   [PoseRegistry] filters on this; see the gate documented there.
 * @property figureCount how many people are in the silhouette, so the app can pick the
 *   matching detector before aligning.
 */
data class PoseAsset(
    val id: String,
    val category: PoseCategory,
    val facing: PoseFacing,
    val file: String,
    val width: Int,
    val height: Int,
    val anchors: PoseAnchors,
    val licence: String,
    val source: String,
    val devOnly: Boolean,
    val figureCount: Int,
) {

    /** Aspect ratio of the crop; the overlay needs it to scale without distorting the figure. */
    val aspectRatio: Float
        get() = if (height == 0) 1f else width.toFloat() / height.toFloat()
}
