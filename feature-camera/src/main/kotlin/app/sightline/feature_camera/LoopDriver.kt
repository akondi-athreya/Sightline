package app.sightline.feature_camera

import android.content.Context
import android.graphics.Bitmap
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
import app.sightline.coach.detect.Found
import app.sightline.coach.detect.PersonFinder
import app.sightline.coach.find.CropModel
import app.sightline.coach.find.SceneFrameFinder
import app.sightline.coach.loop.Cue
import app.sightline.coach.loop.FrameShape
import app.sightline.coach.loop.FramingLoop
import app.sightline.coach.loop.LoopConfig
import app.sightline.coach.loop.LoopEffect
import app.sightline.coach.loop.LoopFrame
import app.sightline.coach.loop.LoopPhase
import app.sightline.coach.loop.LoopState
import app.sightline.coach.loop.SceneView
import app.sightline.coach.scene.GrayImage
import app.sightline.coach.scene.ScenePicture
import app.sightline.coach.scene.SceneShift
import app.sightline.trace.Trace
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.Locale
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * @property better something known stands there that looks better from nearer by.
 * @property pointing the next tap on the picture says what to walk to.
 * @property line what to tell the user.
 */
data class StandSays(val better: Boolean = false, val pointing: Boolean = false, val line: String? = null)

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
    private val tilt = TiltSensor(context)
    private val spot = StandSpot()
    private val pacing = Pacing()
    private val people = PersonFinder(context)
    private val model = CropModel(context)
    private val loop = FramingLoop(LoopConfig(), SceneFrameFinder(model))

    private val mutableState = MutableStateFlow(LoopState())
    val state: StateFlow<LoopState> = mutableState.asStateFlow()

    private val mutableStand = MutableStateFlow<Stand?>(null)

    /** Where on the floor to stand for a better photo, while that is known. */
    val stand: StateFlow<Stand?> = mutableStand.asStateFlow()

    private val mutableStandSays = MutableStateFlow(StandSays())

    /** What the camera has to say about that circle, while there is none. */
    val standSays: StateFlow<StandSays> = mutableStandSays.asStateFlow()

    /** False when the user doesn't want to be shown where to stand. */
    @Volatile
    var showsWhereToStand: Boolean = true

    private val mutableForgotten = MutableStateFlow(false)

    /** True when nobody has used the camera for minutes, so the screen need not be kept on. */
    val forgotten: StateFlow<Boolean> = mutableForgotten.asStateFlow()

    /** Shape of the area the preview fills, width / height. */
    @Volatile
    var viewAspect: Float = 0.5f

    /** The photo shape the user asked for, or null for whatever suits the scene. */
    @Volatile
    var shape: FrameShape? = null

    /** What lies over the camera, in a word for the log; no photo is taken behind it. Null when nothing does. */
    @Volatile
    var coveredBy: String? = null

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
    private var wasCovered: String? = null
    private var coveredAt = 0L
    private var paused = false
    private var warm = false

    fun start() {
        motion.start()
        hold.start()
        strain.start()
        tilt.start()
        session.setAnalyzer(::onFrame)
    }

    fun stop() {
        session.setAnalyzer(null)
        motion.stop()
        hold.stop()
        strain.stop()
        tilt.stop()
        letGo()
        askStand = null
        mutableStandSays.value = StandSays()
        mutableStand.value = null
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
    fun otherLens() {
        stopStanding()
        ask { it.reset(); emptyList() }
    }

    fun look() = ask { it.look(); emptyList() }

    fun dismiss() = ask { it.dismiss() }

    /** What a finger can be busy with; no photo is taken by itself meanwhile. */
    enum class Hand { BOX, ZOOM, LIGHT, SPOT }

    private val busy = java.util.Collections.synchronizedSet(HashSet<Hand>())

    /** True while the user zooms or sets the light. */
    var adjusting: Boolean by mutableStateOf(false)
        private set

    fun hold(hand: Hand, held: Boolean) {
        val changed = if (held) busy.add(hand) else busy.remove(hand)
        if (changed) Trace.info(Trace.AREA_COACH, "hand." + (if (held) "on" else "off"), hand.name.lowercase(Locale.ROOT))
        adjusting = Hand.ZOOM in busy || Hand.LIGHT in busy
        ask { it.held = busy.isNotEmpty(); emptyList() }
    }

    /** Nobody touches a camera that is not on screen, even if Android never said that the finger went up. */
    private fun letGo() = Hand.entries.forEach { if (it in busy) hold(it, false) }

    /** How far the phone turned between two moments of the system clock; null without a gyroscope. */
    fun turnedBetween(fromNs: Long, toNs: Long): PhoneTurn? = motion.turns.between(fromNs, toNs)

    fun resize(box: DetectRect) = ask {
        it.resize(box)
        resized = true
        emptyList()
    }

    /** The user wants to know where to stand. Without a known thing in sight, a tap on the ground says for what. */
    fun askWhereToStand() {
        askStand = Ask(null)
        ask { emptyList() }
    }

    /** A tap at [x], [y] of the picture, after [StandSays.pointing] asked for one. */
    fun standFor(x: Float, y: Float) {
        askStand = Ask(x to y)
        ask { emptyList() }
    }

    fun stopStanding() {
        val walking = mutableState.value.walk?.asked == true
        pointing(false)
        if (walking) dismiss()
    }

    /** The line has been up long enough to be read. */
    fun standLineRead() = mutableStandSays.update { if (it.pointing) it else it.copy(line = null) }

    /** No photo is taken by itself while the user looks for the place to tap. */
    private fun pointing(on: Boolean, line: String? = if (on) NoSpot.NOTHING_KNOWN.line else null) {
        mutableStandSays.value = StandSays(pointing = on, line = line)
        hold(Hand.SPOT, on)
    }

    private class Ask(val at: Pair<Float, Float>?)

    @Volatile
    private var askStand: Ask? = null
    private var resized = false

    private fun answer(ask: Ask, scene: Scene, picture: ScenePicture, zoom: Float): List<LoopEffect> {
        if (loop.state.phase == LoopPhase.CAPTURING) return emptyList()
        val hold = scene.held
        val focal = scene.focal
        val cannot = scene.cannotStand
        val goal = if (cannot != null || hold == null || focal == null) null else ask.at.let { at ->
            if (at == null) (if (mutableStandSays.value.better) spot.nearby(scene.all, hold, focal, mapping().visible, fullPhoto()) else spot.traffic(scene.all))
            else spot.tapped(scene.all, at.first, at.second, hold, focal, mapping().visible, fullPhoto())
        }
        val why = cannot ?: spot.why
        Trace.info(Trace.AREA_COACH, "stand.asked", (if (ask.at == null) "known" else "tapped") + (goal?.let { " fit=" + it.fit } ?: " no=$why") + " things=" + scene.all.joinToString { it.kind })
        if (goal == null || hold == null || focal == null) {
            // Another tap may do better, except where no tap can.
            val again = why !in HOPELESS
            // Nothing was pointed at yet, so nothing was wrong with it either.
            main.post { if (!closed) pointing(again, (if (again && ask.at == null) NoSpot.NOTHING_KNOWN else why)?.line) }
            return emptyList()
        }
        main.post { if (!closed) pointing(false) }
        val effects = loop.goCloser(goal.photo, picture, zoom, goal.subject)
        stoodBox = loop.state.boxId
        spot.start(goal, hold, focal)
        return effects
    }

    /** The size of a photo that fills the screen, as shares of the picture, in the shape the user wants. */
    private fun fullPhoto(): Pair<Float, Float> {
        val seen = mapping().visible
        val wide = seen.width * FramingLoop.FILL_WIDTH
        val high = seen.height * FramingLoop.FILL_HEIGHT
        val ratio = (shape?.ratio ?: PICTURE_ASPECT) / PICTURE_ASPECT
        return if (wide / ratio <= high) wide to wide / ratio else high * ratio to high
    }

    fun userZoom(ratio: Float) = ask { it.onUserZoom(ratio); emptyList() }

    fun userCapture() = ask { it.onUserCapture(); emptyList() }

    /** Take the box as it is now, while walking towards it. */
    fun takeBox() = ask { it.takeBox() }

    /**
     * Go back to the camera for the part [box] of an earlier [photo] and take it from closer.
     *
     * @param turned quarter turns the phone was held at for that photo.
     */
    fun goCloser(photo: Bitmap, box: DetectRect, zoom: Float, turned: Int) {
        wish = Wish(photo, box, zoom, turned)
    }

    private class Wish(val photo: Bitmap, val box: DetectRect, val zoom: Float, val turned: Int)

    /** Waits for the first picture, because the old photo must be made just as small. */
    @Volatile
    private var wish: Wish? = null

    private fun startWish(wish: Wish, gray: GrayImage): List<LoopEffect> {
        // The photo is upright for whoever took it; the camera's picture is upright for the screen.
        val back = (4 - wish.turned) % 4
        val photo = wish.photo
        val pixels = IntArray(photo.width * photo.height)
        photo.getPixels(pixels, 0, photo.width, 0, 0, photo.width, photo.height)
        val small = GrayImage.fromLuma(lumaOf(pixels), photo.width, photo.height, 0, maxOf(gray.width, gray.height))?.turned(back)
        if (small == null || small.width != gray.width || small.height != gray.height) {
            Trace.warn(Trace.AREA_COACH, "closer.refused", "photo " + photo.width + "x" + photo.height)
            return emptyList()
        }
        return loop.goCloser(wish.box.rotatedQuarterTurns(back), ScenePicture(small), wish.zoom)
    }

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
        val cover = coveredBy
        if (cover != wasCovered) {
            // Otherwise a long look at a menu reads like a camera that hangs.
            val until = SystemClock.elapsedRealtime()
            val before = wasCovered?.let { " after " + (until - coveredAt) + " ms of " + it }.orEmpty()
            Trace.info(Trace.AREA_COACH, if (cover == null) "loop.uncovered" else "loop.covered", (cover?.let { "by=$it" } ?: "looking again") + before)
            if (wasCovered == null) {
                loop.reset()
                mutableState.value = loop.state
            }
            wasCovered = cover
            coveredAt = until
        }
        if (cover != null) return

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

        wish?.let {
            wish = null
            carryOut(startWish(it, gray))
        }
        val zoom = session.zoomRatio.value ?: 1f
        val scene = Scene(frame, gray, pictureTurns)
        val sensed = sensedSince(lastTimeMs, frame.timestampMs, gray.width, zoom, front)
        // Times from the picture itself: when the app was held up, the loop must see the gap.
        lastTimeMs = frame.timestampMs
        clip?.frame(gray, frame.timestampMs, zoom, sensed)
        askStand?.let {
            askStand = null
            carryOut(answer(it, scene, ScenePicture(gray), zoom))
        }
        val effects = loop.onFrame(LoopFrame(ScenePicture(gray), frame.timestampMs, zoom, scene, sensed))
        if (scene.looked) {
            clip?.look(frame.colour(CropModel.SIDE), loop.state.box)
            Trace.info(Trace.AREA_COACH, "look.took", (SystemClock.elapsedRealtime() - scene.lookedAt).toString() + " ms")
        }
        if (scene.looked) hint(scene)
        mutableStand.value = whereToStand(scene)
        mutableState.value = loop.state
        carryOut(effects)
        reportPace()
    }

    private var stoodBox = 0
    private var saidAt = 0L

    /** After every look: is there something known that is worth walking up to? */
    private fun hint(scene: Scene) {
        if (!showsWhereToStand || loop.state.walk != null) return
        val hold = scene.held
        val focal = scene.focal
        val cannot = scene.cannotStand
        val goal = if (cannot != null || hold == null || focal == null) null else spot.nearby(scene.all, hold, focal, mapping().visible, fullPhoto())
        val why = if (goal != null) null else cannot ?: spot.why
        Trace.info(Trace.AREA_COACH, "stand.hint", (goal?.let { "fit=" + it.fit } ?: "no=$why") + " things=" + scene.all.joinToString { it.kind })
        mutableStandSays.update { it.copy(better = goal != null) }
    }

    private fun whereToStand(scene: Scene): Stand? {
        val state = loop.state
        val walk = state.walk
        if (walk == null || (state.phase != LoopPhase.GUIDING && state.phase != LoopPhase.LOCKED) || state.boxId != stoodBox) {
            if (walk == null) spot.clear()
            return null
        }
        val hold = scene.held ?: return null
        val focal = scene.focal ?: return null
        if (resized) {
            resized = false
            if (walk.asked) spot.aim(walk.left)
        }
        val stand = spot.now(walk.subject, hold, focal, mapping().visible)
        if (SystemClock.elapsedRealtime() - saidAt > SAY_EVERY_MS) {
            saidAt = SystemClock.elapsedRealtime()
            Trace.info(
                Trace.AREA_COACH, "stand.now",
                String.format(Locale.ROOT, "distance=%.2f walk=%.2f left=%.2f shown=%b below=%b", spot.distance, spot.walk, walk.left, stand != null, stand?.isBelow == true),
            )
        }
        return stand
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

    private val pace = PaceMeter()

    private fun reportPace() {
        val line = pace.frame(SystemClock.elapsedRealtime(), loop.state.box != null) ?: return
        Trace.info(Trace.AREA_COACH, "loop.pace", line)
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

        /** Null on a phone that can't feel its tilt. Asked at once: after a slow look the moment would be forgotten. */
        val held: Hold? = run {
            val offset = if (session.picturesUseSensorClock) 0L else SystemClock.elapsedRealtimeNanos() - System.nanoTime()
            tilt.at(frame.timestampMs * 1_000_000 + offset)
        }

        /** In picture widths; null where the phone says nothing believable about its lens. */
        val focal: Float? = session.lensReach?.takeIf { Lens.isSane(it / (session.wideRatio?.takeIf { session.isWide } ?: 1f)) }
            ?.times(session.zoomRatio.value ?: 1f)

        val all: List<Found> get() = seen?.all.orEmpty()

        /** What keeps this phone, held like this, from knowing where the floor is. */
        val cannotStand: NoSpot? get() = when {
            isFront() -> NoSpot.SELFIE
            turns != 0 || session.displayTurns != 0 -> NoSpot.SIDEWAYS
            held == null -> NoSpot.NO_SENSOR
            focal == null -> NoSpot.NO_LENS
            else -> null
        }

        override fun standing(box: DetectRect, fit: Float): DetectRect? {
            // Only for a phone held upright: on its side the floor is where the buttons are.
            if (!showsWhereToStand || cannotStand != null) return null
            val hold = held ?: return null
            val lens = focal ?: return null
            val found = spot.standing(all, box, fit, hold, lens)
            if (found == null) {
                Trace.info(Trace.AREA_COACH, "stand.none", "fit=" + fit + " no=" + spot.why)
                return null
            }
            stoodBox = loop.state.boxId + if (loop.state.walk == null) 1 else 0
            Trace.info(Trace.AREA_COACH, "stand.found", "fit=" + fit + " things=" + seen?.all?.joinToString { it.kind })
            return found
        }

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

        private val HOPELESS = setOf(NoSpot.NO_SENSOR, NoSpot.NO_LENS, NoSpot.SELFIE, NoSpot.SIDEWAYS, NoSpot.TRAFFIC)

        private const val SAY_EVERY_MS = 1_000L

        /** All three camera streams are 4:3, so upright pictures are 3:4. */
        const val PICTURE_ASPECT = 3f / 4f

        /** A photo zoomed past this size would be blown up from fewer real pixels. */
        const val SHARP_LONG_SIDE = 1440
        const val SHARP_SHORT_SIDE = 1080
    }
}
