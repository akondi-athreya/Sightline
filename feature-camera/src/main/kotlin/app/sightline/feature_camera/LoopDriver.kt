package app.sightline.feature_camera

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.camera.core.CameraSelector
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.sightline.camera.analysis.AnalysisFrame
import app.sightline.camera.session.CameraSession
import app.sightline.coach.ViewMapping
import app.sightline.coach.detect.DetectRect
import app.sightline.coach.detect.PersonFinder
import app.sightline.coach.find.CropModel
import app.sightline.coach.find.SceneFrameFinder
import app.sightline.coach.loop.Cue
import app.sightline.coach.loop.FrameShape
import app.sightline.coach.loop.FramingLoop
import app.sightline.coach.loop.LoopConfig
import app.sightline.coach.loop.LoopEffect
import app.sightline.coach.loop.LoopFrame
import app.sightline.coach.loop.LoopState
import app.sightline.coach.loop.SceneView
import app.sightline.coach.scene.GrayImage
import app.sightline.coach.scene.ScenePicture
import app.sightline.coach.scene.SceneShift
import app.sightline.trace.Trace
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * Joins the camera, the motion sensor and [FramingLoop].
 *
 * The loop lives on the camera's analysis thread. Everything the screen asks for waits in [asks]
 * until the next picture arrives there; everything the loop asks for comes back on the main thread.
 *
 * @param onCapture take one photo of this box. Answer with [captured].
 */
class LoopDriver(
    context: Context,
    private val session: CameraSession,
    private val onCapture: (LoopEffect.Capture) -> Unit,
) {
    private val main = Handler(Looper.getMainLooper())
    private val asks = ConcurrentLinkedQueue<(FramingLoop) -> List<LoopEffect>>()
    private val motion = MotionSensor(context)
    private val hold = PhoneHold(context, { session.displayTurns }) { turns = it }
    private val strain = PhoneStrain(context)
    private val pacing = Pacing()
    private val people = PersonFinder(context)
    private val model = CropModel(context)
    private val loop = FramingLoop(LoopConfig(), SceneFrameFinder(model))

    private val mutableState = MutableStateFlow(LoopState())
    val state: StateFlow<LoopState> = mutableState.asStateFlow()

    private val mutableForgotten = MutableStateFlow(false)

    /** True when nobody has used the camera for minutes, so the screen need not be kept on. */
    val forgotten: StateFlow<Boolean> = mutableForgotten.asStateFlow()

    /** Shape of the area the preview fills, width / height. */
    @Volatile
    var viewAspect: Float = 0.5f

    /** The photo shape the user asked for, or null for whatever suits the scene. */
    @Volatile
    var shape: FrameShape? = null

    /** False while something covers the camera, so no photo is taken behind it. */
    @Volatile
    var active: Boolean = true

    /** Quarter turns clockwise the phone is held at, compared with its screen. */
    var turns: Int by mutableIntStateOf(0)
        private set

    /** The same for the camera's picture, which the selfie camera sees from the other side. */
    val pictureTurns: Int get() = if (isFront()) (4 - turns) % 4 else turns

    /** Set while a test clip is being recorded. */
    var clip: ClipWriter? by mutableStateOf(null)

    @Volatile
    private var closed = false
    private var config: LoopConfig? = null
    private var lastTimeMs = 0L
    private var wasActive = true
    private var paused = false
    private var warm = false

    fun start() {
        motion.start()
        hold.start()
        strain.start()
        session.setAnalyzer(::onFrame)
    }

    fun stop() {
        session.setAnalyzer(null)
        motion.stop()
        hold.stop()
        strain.stop()
        mutableForgotten.value = false
        asks.add { it.reset(); emptyList() }
        mutableState.value = LoopState(boxId = mutableState.value.boxId)
    }

    /** Stops for good. The models are freed on the analysis thread's next idle moment or here. */
    fun close() {
        stop()
        closed = true
        clip?.close()
        synchronized(frameLock) {
            people.close()
            model.close()
        }
    }

    /** Another lens: nothing seen so far still holds. */
    fun otherLens() = ask { it.reset(); emptyList() }

    fun look() = ask { it.look(); emptyList() }

    fun dismiss() = ask { it.dismiss() }

    /** What a finger can be busy with; no photo is taken by itself meanwhile. */
    enum class Hand { BOX, ZOOM, LIGHT }

    private val busy = java.util.Collections.synchronizedSet(HashSet<Hand>())

    /** Only the picture, no buttons or words: a trial in a test build puts its own there. */
    var bare: Boolean by mutableStateOf(false)

    /** True while the user zooms or sets the light. */
    var adjusting: Boolean by mutableStateOf(false)
        private set

    fun hold(hand: Hand, held: Boolean) {
        if (held) busy.add(hand) else busy.remove(hand)
        adjusting = Hand.ZOOM in busy || Hand.LIGHT in busy
        ask { it.held = busy.isNotEmpty(); emptyList() }
    }

    /** How far the phone turned between two moments of the system clock; null without a gyroscope. */
    fun turnedBetween(fromNs: Long, toNs: Long): PhoneTurn? = motion.turns.between(fromNs, toNs)

    fun resize(box: DetectRect) = ask { it.resize(box); emptyList() }

    fun userZoom(ratio: Float) = ask { it.onUserZoom(ratio); emptyList() }

    fun userCapture() = ask { it.onUserCapture(); emptyList() }

    fun captured(saved: Boolean) = ask { it.onCaptured(saved) }

    fun mapping(): ViewMapping = ViewMapping(PICTURE_ASPECT, viewAspect, isFront())

    /** Focal length as a share of the upright picture's width at 1x; null when the phone doesn't say. */
    val lensReach: Float? get() = session.lensReach

    val zoom: Float get() = session.zoomRatio.value ?: 1f

    private fun isFront() = session.activeLensFacing == CameraSelector.LENS_FACING_FRONT

    private fun ask(what: (FramingLoop) -> List<LoopEffect>) {
        asks.add(what)
    }

    private val frameLock = Any()

    private fun onFrame(frame: AnalysisFrame): Unit = synchronized(frameLock) {
        if (closed) return
        while (true) {
            val ask = asks.poll() ?: break
            pacing.busy(frame.timestampMs)
            carryOut(ask(loop))
        }
        if (!active) {
            if (wasActive) {
                loop.reset()
                mutableState.value = loop.state
            }
            wasActive = false
            return
        }
        wasActive = true

        val todo = pacing.next(frame.timestampMs, loop.state.phase, loop.state.boxId, strain.now)
        mutableForgotten.value = pacing.isForgotten(frame.timestampMs)
        if (todo == Pacing.Do.SKIP) return
        if (todo == Pacing.Do.PAUSE) {
            if (!paused) {
                Trace.warn(Trace.AREA_COACH, "loop.paused", "the phone is hot")
                loop.reset()
            }
            paused = true
            mutableState.value = loop.state.copy(cue = Cue.TOO_HOT)
            return
        }
        paused = false

        val gray = GrayImage.fromLuma(frame.luma, frame.width, frame.height, frame.rotationDegrees) ?: return
        if (!warm) {
            warm = true
            warmUp(Scene(frame, gray, 0))
            return
        }
        val front = isFront()
        val capabilities = session.capabilities.value
        val range = session.zoomRange
        val next = LoopConfig(
            visible = mapping().visible,
            mirrored = front,
            minZoom = range?.start ?: 1f,
            maxZoom = range?.endInclusive ?: 1f,
            maxSharpZoom = capabilities?.safeZoomFor(SHARP_LONG_SIDE, SHARP_SHORT_SIDE) ?: 1f,
            shape = shape,
        )
        if (next != config) {
            config = next
            loop.configure(next)
        }

        val zoom = session.zoomRatio.value ?: 1f
        val scene = Scene(frame, gray, pictureTurns)
        val sensed = sensedSince(lastTimeMs, frame.timestampMs, gray.width, zoom, front)
        // Times from the picture itself: when the app was held up, the loop must see the gap.
        lastTimeMs = frame.timestampMs
        clip?.frame(gray, frame.timestampMs, zoom, sensed)
        val effects = loop.onFrame(LoopFrame(ScenePicture(gray), frame.timestampMs, zoom, scene, sensed))
        if (scene.looked) {
            clip?.look(frame.colour(CropModel.SIDE), loop.state.box)
            Trace.info(Trace.AREA_COACH, "look.took", (SystemClock.elapsedRealtime() - scene.lookedAt).toString() + " ms")
        }
        mutableState.value = loop.state
        carryOut(effects)
        reportPace()
    }

    /** Loads both models before they are needed, so the first look is as quick as the next ones. */
    private fun warmUp(scene: SceneView) {
        val from = SystemClock.elapsedRealtime()
        people.find(scene)
        model.rate(scene, listOf(DetectRect.FULL))
        Trace.info(Trace.AREA_COACH, "models.ready", (SystemClock.elapsedRealtime() - from).toString() + " ms")
    }

    private fun sensedSince(fromMs: Long, toMs: Long, width: Int, zoom: Float, front: Boolean): SceneShift? {
        val reach = session.lensReach ?: return null
        if (fromMs == 0L) return null
        val offset = if (session.picturesUseSensorClock) 0L else SystemClock.elapsedRealtimeNanos() - System.nanoTime()
        val turn = motion.turns.between(fromMs * 1_000_000 + offset, toMs * 1_000_000 + offset) ?: return null
        return turn.shift(reach * width * zoom, front)
    }

    private fun carryOut(effects: List<LoopEffect>) {
        for (effect in effects) when (effect) {
            is LoopEffect.SetZoom -> session.applyGestureZoom(effect.ratio)
            is LoopEffect.Capture -> main.post { if (!closed) onCapture(effect) }
        }
    }

    private var paceSince = 0L
    private var paceFrames = 0

    /** One line every ten seconds: pictures a second through the loop. */
    private fun reportPace() {
        val now = SystemClock.elapsedRealtime()
        if (paceSince == 0L) paceSince = now
        paceFrames++
        if (now - paceSince >= 10_000) {
            Trace.info(Trace.AREA_COACH, "loop.pace", String.format(java.util.Locale.ROOT, "%.1f a second", paceFrames * 1000f / (now - paceSince)))
            paceSince = now
            paceFrames = 0
        }
    }

    private inner class Scene(private val frame: AnalysisFrame, picture: GrayImage, override val turns: Int) : SceneView {
        override val gray: GrayImage by lazy { picture.turned(turns) }
        private val colours = HashMap<Int, IntArray?>()
        var looked = false
            private set
        var lookedAt = 0L
            private set

        private val seen by lazy {
            looked = true
            lookedAt = SystemClock.elapsedRealtime()
            people.look(this)
        }
        override val subject: DetectRect? get() = seen?.people
        override val thing: DetectRect? get() = seen?.thing
        override val subjects: List<DetectRect> get() = seen?.subjects.orEmpty()

        override fun colour(size: Int): IntArray? = colours.getOrPut(size) { frame.colour(size)?.let { turnedSquare(it, size, turns) } }
    }

    internal companion object {
        /** A [side] x [side] picture turned clockwise by [quarters]. */
        fun turnedSquare(pixels: IntArray, side: Int, quarters: Int): IntArray = when (Math.floorMod(quarters, 4)) {
            0 -> pixels
            1 -> IntArray(pixels.size) { pixels[(side - 1 - it % side) * side + it / side] }
            2 -> IntArray(pixels.size) { pixels[pixels.size - 1 - it] }
            else -> IntArray(pixels.size) { pixels[it % side * side + side - 1 - it / side] }
        }

        /** All three camera streams are 4:3, so upright pictures are 3:4. */
        const val PICTURE_ASPECT = 3f / 4f

        /** A photo zoomed past this size would be blown up from fewer real pixels. */
        const val SHARP_LONG_SIDE = 1440
        const val SHARP_SHORT_SIDE = 1080
    }
}
