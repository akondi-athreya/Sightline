package app.sightline.coach.loop

import app.sightline.coach.detect.DetectRect
import app.sightline.coach.scene.ScenePicture
import app.sightline.coach.scene.SceneShift
import app.sightline.coach.scene.Wall
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.sin

/**
 * A person with a phone: reads the word on screen a quarter second late, moves that way with shaky
 * hands, and the lens zooms with a delay. Plays whole sessions through the loop.
 */
class FakeHands(
    seed: Int,
    private val light: Float = 1f,
    private val mirrored: Boolean = false,
    maxZoom: Float = 8f,
    private val photosThatFail: Int = 0,
    private val motionSensor: Boolean = true,
    maxSharpZoom: Float = 2f,
) {
    private val wall = Wall(seed)
    private val width = 400f
    var x = 450f
    var y = 450f
    private var roll = 0f
    private var vx = 0f
    private var vy = 0f
    private var lens = 1f
    private var wanted = 1f
    private var reported = 1f
    private var zoomAt = 0L
    private var time = 0L
    private var frame = 0
    private val seen = ArrayDeque<Cue>()
    private var savedAt = -1L

    /** False for a person who ignores the words. */
    var follows = true
    var looks = 0

    /** What the last look was told to stay away from. */
    var avoided: List<DetectRect> = emptyList()
    var places = listOf(-0.12f to 0.10f, 0.12f to -0.08f, 0f to 0.12f, 0.1f to 0.05f)
    private var answer: (Int) -> DetectRect? = { n ->
        val (dx, dy) = places[(seed + n) % places.size]
        DetectRect(0.25f + dx, 0.25f + dy, 0.75f + dx, 0.75f + dy)
    }

    fun finds(box: DetectRect?) = apply { answer = { box } }

    val loop = FramingLoop(
        LoopConfig(
            visible = DetectRect(0.15f, 0f, 0.85f, 1f),
            mirrored = mirrored,
            maxZoom = maxZoom,
            maxSharpZoom = maxSharpZoom,
        ),
    ) { _, request ->
        avoided = request.avoid
        answer(looks++)
    }

    val tries = ArrayList<LoopEffect.Capture>()
    var saved = 0
    val zooms = ArrayList<Float>()

    /** How far the photo was from the promised box, in box widths. */
    var worstPhoto = 0f

    /** How much too big or small the box was drawn while the lens zoomed in. */
    var worstSize = 0f
    private var promised: FloatArray? = null
    private var promisedId = 0

    private fun onWall(b: DetectRect): FloatArray {
        val dx = (b.cx - 0.5f) * width / lens
        val dy = (b.cy - 0.5f) * width * 4 / 3 / lens
        return floatArrayOf(x + cos(roll) * dx - sin(roll) * dy, y + sin(roll) * dx + cos(roll) * dy, b.width * width / lens)
    }

    fun play(seconds: Float): FakeHands {
        repeat((seconds * 30).toInt()) { step() }
        return this
    }

    private fun step() {
        frame++
        time += 33
        val oldX = x
        val oldY = y
        val oldRoll = roll
        seen.addLast(loop.state.cue)
        val cue = if (seen.size > 8) seen.removeFirst() else Cue.NONE
        val pace = if (follows) width * 0.008f else 0f
        val right = if (mirrored) -pace else pace
        var ax = 0f
        var ay = 0f
        when (cue) {
            Cue.LEFT -> ax = -right
            Cue.RIGHT -> ax = right
            Cue.UP -> ay = -pace
            Cue.DOWN -> ay = pace
            Cue.NEARLY -> loop.state.box?.let {
                ax = (it.cx - 0.5f) * pace * 6
                ay = (it.cy - 0.5f) * pace * 7
            }
            else -> Unit
        }
        vx = vx * 0.8f + ax * 0.2f
        vy = vy * 0.8f + ay * 0.2f
        x += vx + width * 0.0012f / lens * sin(frame * 0.8f)
        y += vy + width * 0.0012f / lens * cos(frame * 0.63f)
        roll = 0.02f * sin(frame * 0.03f)
        if (time - zoomAt > 120 && lens != wanted) {
            lens = if (wanted > lens) minOf(wanted, lens * 1.09f) else max(wanted, lens / 1.09f)
        }

        val picture: ScenePicture = wall.look(x, y, width / lens, roll, light)
        val sensed = if (!motionSensor) null else SceneShift(
            cos(oldRoll - roll),
            sin(oldRoll - roll),
            (oldX - x) * 96 / width * lens,
            (oldY - y) * 96 / width * lens,
        )
        val scene = object : SceneView {
            override val gray = picture.image
            override val subject: DetectRect? = null
        }
        val effects = loop.onFrame(LoopFrame(picture, time, reported, scene, sensed))
        val state = loop.state
        if (state.boxId != promisedId) {
            promisedId = state.boxId
            promised = onWall(state.box!!)
        }
        val drawn = state.box
        if (drawn != null && state.phase == LoopPhase.LOCKED) {
            val at = onWall(drawn)
            val box = promised!!
            worstSize = maxOf(worstSize, kotlin.math.abs(at[2] / box[2] - 1f))
        }
        for (effect in effects) when (effect) {
            is LoopEffect.SetZoom -> {
                zooms.add(effect.ratio)
                wanted = effect.ratio
                reported = effect.ratio
                zoomAt = time
            }
            is LoopEffect.Capture -> {
                tries.add(effect)
                val photo = onWall(effect.box)
                val box = promised!!
                worstPhoto = maxOf(
                    worstPhoto,
                    hypot(photo[0] - box[0], photo[1] - box[1]) / box[2],
                    kotlin.math.abs(photo[2] / box[2] - 1f),
                )
                savedAt = time + 400
            }
        }
        if (savedAt in 1..time) {
            savedAt = -1
            val ok = tries.size > photosThatFail
            if (ok) saved++
            loop.onCaptured(ok)
        }
    }
}
