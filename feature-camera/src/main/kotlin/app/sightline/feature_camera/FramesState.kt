package app.sightline.feature_camera

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.sightline.coach.detect.DetectRect
import java.io.File

/**
 * One photo and the frames found inside it. It outlives the screen, so someone can go closer for one
 * frame with the camera and come back to the others.
 *
 * @property photo the whole photo, already saved.
 * @property takenAtZoom the lens zoom of the photo; null when another camera app took it.
 * @property takenTurned quarter turns the phone was held at.
 */
@Stable
class FramesState(val photo: File, val takenAtZoom: Float?, val takenTurned: Int = 0) {
    enum class Step { LOOKING, FOUND, NOTHING, BIG, SAVED }

    var step: Step by mutableStateOf(Step.LOOKING)
        internal set
    var boxes: List<DetectRect> by mutableStateOf(emptyList())
        internal set

    /** Size of the photo in pixels. */
    var width: Int by mutableIntStateOf(0)
        internal set
    var height: Int by mutableIntStateOf(0)
        internal set

    /** The frame that is open, in [Step.BIG]. */
    var open: Int by mutableIntStateOf(0)
        internal set
    var kept: Set<Int> by mutableStateOf(emptySet())
        internal set

    /** Frames already photographed again from closer; those photos are saved by the camera. */
    var fresh: Set<Int> by mutableStateOf(emptySet())
        internal set
    var savedCount: Int by mutableIntStateOf(0)
        internal set

    fun isSharp(i: Int): Boolean = boxes[i].width * width >= SHARP_PIXELS

    /** What "Save" keeps: the ones picked, or without a pick every sharp one. Fresh ones are saved already. */
    fun toSave(): List<Int> = (kept.ifEmpty { boxes.indices.filter(::isSharp).toSet() } - fresh).sorted()

    internal fun found(boxes: List<DetectRect>) {
        this.boxes = boxes
        step = if (boxes.isEmpty()) Step.NOTHING else Step.FOUND
    }

    internal fun show(i: Int) {
        open = Math.floorMod(i, boxes.size)
        step = Step.BIG
    }

    internal fun toggle(i: Int) {
        kept = if (i in kept) kept - i else kept + i
    }

    /** The camera took frame [i] again from closer. */
    fun tookCloser(i: Int) {
        fresh = fresh + i
        kept = kept - i
        step = Step.FOUND
    }

    companion object {
        /** Narrower than this, a photo looks soft on today's screens. */
        const val SHARP_PIXELS = 1080
    }
}

/** A frame to photograph again from closer. */
class CloserWish(val state: FramesState, val frame: Int)
