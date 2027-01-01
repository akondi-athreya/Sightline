package app.sightline.coach

import app.sightline.coach.detect.DetectRect
import app.sightline.coach.scene.GrayImage
import app.sightline.coach.scene.SceneMatcher
import app.sightline.coach.scene.ScenePicture
import app.sightline.coach.scene.SceneShift
import kotlin.math.abs

/**
 * The phone moves a little between deciding and exposing, and the photo's lens view is not exactly
 * the preview's. This finds the promised box again in the photo that was really taken.
 */
object PhotoAligner {

    /** More than this is a wrong match, not a shaky hand. Shares of the picture. */
    private const val MAX_MOVE = 0.15f
    private const val MAX_ZOOM = 0.12f

    /**
     * @param box the box in [seen], the small picture it was decided on.
     * @param taken the finished photo, made as small as [seen].
     * @return the box in [taken]; [box] itself when the two pictures can't be lined up.
     */
    fun align(box: DetectRect, seen: GrayImage, taken: GrayImage): DetectRect {
        if (seen.width != taken.width || seen.height != taken.height) return box
        val match = SceneMatcher.match(ScenePicture(seen), ScenePicture(taken), SceneShift.NONE, reach = MAX_MOVE)
            ?.takeIf { it.isReliable } ?: return box
        val shift = match.shift
        if (abs(shift.tx) > MAX_MOVE * seen.width || abs(shift.ty) > MAX_MOVE * seen.height) return box
        if (abs(shift.scale - 1f) > MAX_ZOOM) return box
        return shift.map(box, seen.width, seen.height)
    }
}
