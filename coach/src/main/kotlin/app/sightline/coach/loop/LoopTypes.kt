package app.sightline.coach.loop

import app.sightline.coach.detect.DetectRect
import app.sightline.coach.scene.GrayImage
import app.sightline.coach.scene.ScenePicture
import app.sightline.coach.scene.SceneShift

/** The photo shapes the app offers, as width / height of an upright photo. */
enum class FrameShape(val label: String, val ratio: Float) {
    THREE_FOUR("3:4", 3f / 4f),
    FOUR_FIVE("4:5", 4f / 5f),
    SQUARE("1:1", 1f),
    NINE_SIXTEEN("9:16", 9f / 16f),
}

/** What a [FrameFinder] may look at. Everything is upright and unmirrored. */
interface SceneView {
    val gray: GrayImage

    /** A person in the picture, if one was seen. */
    val subject: DetectRect?

    /** The main thing in the picture that isn't a person, if one was seen. */
    val thing: DetectRect? get() = null

    /** Things people photograph for themselves: a bottle, a cat, a flower vase. */
    val subjects: List<DetectRect> get() = emptyList()

    /** The whole picture in colour, squeezed to [size] x [size], packed 0xRRGGBB; null without colour. */
    fun colour(size: Int): IntArray? = null

    /**
     * Quarter turns clockwise from the camera's picture to this view. Not 0 when the phone is held
     * sideways: the loop keeps working on the picture as the screen shows it, a finder sees up as up.
     */
    val turns: Int get() = 0

    /**
     * Whoever or whatever stands on the floor in [box], when walking there would do better than zooming
     * in [fit] times and the spot to stand on can be shown; else null.
     */
    fun standing(box: DetectRect, fit: Float): DetectRect? = null
}

/**
 * @property visible the part of the picture that is on screen.
 * @property shape the shape the user asked for, or null to let the finder choose.
 * @property asked the user tapped for a photo here, so a plain scene still gets its best box.
 * @property avoid boxes of this same scene the user already turned down; the answer is a clearly
 *   different one, unless nothing else is left.
 */
data class FindRequest(val visible: DetectRect, val shape: FrameShape?, val asked: Boolean = false, val avoid: List<DetectRect> = emptyList())

/**
 * Chooses the part of a scene that makes the best photo, or null when nothing is good enough.
 * The request and the answer are in the camera's picture, whatever way the scene is turned.
 */
fun interface FrameFinder {
    fun find(scene: SceneView, request: FindRequest): DetectRect?
}

/** One camera frame for the loop. */
class LoopFrame(
    val picture: ScenePicture,
    val timeMs: Long,
    /** The lens zoom the camera reports. */
    val zoom: Float,
    val scene: SceneView,
    /** How far the picture should have moved since the last frame by the motion sensor, if known. */
    val sensed: SceneShift? = null,
)

enum class LoopPhase {
    /** Waiting for the phone to be held still, then looking for a photo. */
    SEARCHING,

    /** A box is on screen and the user is bringing it to the middle. */
    GUIDING,

    /** The box is in the middle: the lens zooms in and the picture settles. */
    LOCKED,

    /** The shutter was pressed and the photo is being saved. */
    CAPTURING,

    /** Done with this scene; waiting for the phone to point somewhere new. */
    RESTING,
}

/** The one word on screen. Directions are as the user sees them, also on the mirrored selfie view. */
enum class Cue { NONE, LEFT, RIGHT, UP, DOWN, NEARLY, HOLD, GOT_IT, TRY_ELSEWHERE, TOO_DARK, TRY_AGAIN, TOO_HOT, MOVE_ON, CLOSER, GOOD, PERFECT, FIND_AGAIN }

/**
 * The photo gets better with every step towards it.
 *
 * @property subject what stands on the floor there, in the latest picture; null when the user asked to
 *   go closer to something else.
 * @property left how many times bigger the box must still get.
 * @property asked the user chose to go closer, so the box stays until the photo is taken.
 */
data class Walk(val subject: DetectRect?, val left: Float, val asked: Boolean)

/**
 * @property box the chosen photo in the upright picture of the latest frame. It may hang over the edge.
 * @property boxId changes each time a new box is found, so the drawing animation runs once per box.
 */
data class LoopState(
    val phase: LoopPhase = LoopPhase.SEARCHING,
    val box: DetectRect? = null,
    val cue: Cue = Cue.NONE,
    val boxId: Int = 0,
    val walk: Walk? = null,
)

sealed interface LoopEffect {
    data class SetZoom(val ratio: Float) : LoopEffect

    /**
     * Take exactly one photo and save the part inside [box].
     *
     * @property seen the picture [box] was measured on, so the photo can be lined up with it exactly.
     */
    class Capture(val box: DetectRect, val seen: GrayImage) : LoopEffect
}

/**
 * @property maxSharpZoom past this the sensor has no more real detail (docs/ZOOM_LIMITS.md).
 * @property mirrored true for the selfie camera, whose preview is a mirror.
 */
data class LoopConfig(
    val visible: DetectRect = DetectRect.FULL,
    val mirrored: Boolean = false,
    val minZoom: Float = 1f,
    val maxZoom: Float = 1f,
    val maxSharpZoom: Float = Float.POSITIVE_INFINITY,
    val shape: FrameShape? = null,
    val autoScan: Boolean = true,
)
