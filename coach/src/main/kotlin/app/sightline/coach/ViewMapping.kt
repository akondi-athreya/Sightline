package app.sightline.coach

import app.sightline.coach.detect.DetectRect

/**
 * The one place where a box moves between the upright picture and the screen.
 *
 * The upright picture is the whole camera picture the way it is saved. The screen shows its middle
 * (the preview fills its area and the rest is cut off), and on the selfie camera shows it mirrored.
 *
 * @property contentAspect width / height of the upright camera picture.
 * @property viewAspect width / height of the area the preview fills.
 */
data class ViewMapping(
    val contentAspect: Float = 3f / 4f,
    val viewAspect: Float = 3f / 4f,
    val mirrored: Boolean = false,
) {
    init {
        require(contentAspect > 0f && contentAspect.isFinite()) { "contentAspect $contentAspect" }
        require(viewAspect > 0f && viewAspect.isFinite()) { "viewAspect $viewAspect" }
    }

    private val seenX = minOf(1f, viewAspect / contentAspect)
    private val seenY = minOf(1f, contentAspect / viewAspect)

    /** The part of the upright picture that is on screen. */
    val visible: DetectRect
        get() = DetectRect(0.5f - seenX / 2f, 0.5f - seenY / 2f, 0.5f + seenX / 2f, 0.5f + seenY / 2f)

    /** Upright picture to screen, both 0..1. Not cut off: a box may hang over the screen's edge. */
    fun toView(box: DetectRect): DetectRect {
        val b = if (mirrored) box.flippedHorizontally() else box
        return DetectRect(
            (b.left - 0.5f) / seenX + 0.5f,
            (b.top - 0.5f) / seenY + 0.5f,
            (b.right - 0.5f) / seenX + 0.5f,
            (b.bottom - 0.5f) / seenY + 0.5f,
        )
    }

    /** Screen to upright picture: the exact opposite of [toView]. */
    fun toPicture(view: DetectRect): DetectRect {
        val b = DetectRect(
            (view.left - 0.5f) * seenX + 0.5f,
            (view.top - 0.5f) * seenY + 0.5f,
            (view.right - 0.5f) * seenX + 0.5f,
            (view.bottom - 0.5f) * seenY + 0.5f,
        )
        return if (mirrored) b.flippedHorizontally() else b
    }
}
