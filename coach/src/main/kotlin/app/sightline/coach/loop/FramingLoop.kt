package app.sightline.coach.loop

import app.sightline.coach.detect.DetectRect
import app.sightline.coach.scene.SceneMatcher
import app.sightline.coach.scene.ScenePicture
import app.sightline.coach.scene.SceneShift
import app.sightline.coach.scene.SceneTracker
import app.sightline.trace.Trace
import java.util.Locale
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max

/**
 * The whole app in one loop: hold still, find a photo, guide the phone to it, zoom, take one photo,
 * wait for a new scene.
 *
 * Plain Kotlin with no Android in it, so a computer can play a whole session through it. Every call
 * must come from one thread. Distances are in picture widths, so they mean the same up and sideways.
 */
class FramingLoop(
    private var config: LoopConfig,
    private val finder: FrameFinder,
) {
    var state: LoopState = LoopState()
        private set

    private val tracker = SceneTracker()

    /** The chosen photo, in the picture it was chosen on. */
    private var chosen: DetectRect? = null
    private var boxId = 0
    private var phaseSince = 0L
    private var now = 0L

    /** The zoom the user had, to go back to after the photo. */
    private var baseZoom: Float? = null
    private var wantedZoom: Float? = null

    private var previous: ScenePicture? = null
    private var previousTime = 0L
    private var lastBox: DetectRect? = null
    private var stillSince: Long? = null
    private var inMiddleSince: Long? = null
    private var lostSince: Long? = null

    private var failedLooks = 0
    private var lookAgainAt = 0L
    private var lookNow = false

    /** A box of this scene the user has already seen, and the picture it was found in. */
    private class Offered(val picture: ScenePicture, val box: DetectRect)
    private val offered = ArrayDeque<Offered>()
    private var foundIn: ScenePicture? = null

    private var rest = Rest.NEW
    private var restZoomAt: Long? = null
    private var finished: ScenePicture? = null

    /** The wide view just before the lens zoomed in: what "this scene" means after the photo. */
    private var centred: ScenePicture? = null
    private var captureTries = 0

    /** Set while steps towards the scene make the photo better. */
    private class Way(var subject: DetectRect?, val asked: Boolean, val zoom: Float, var startLeft: Float = 0f) {
        var steadyLeft = 0f
        var steadySince = 0L
        var asksLeft = 3
        var askAt = 0L
    }
    private var way: Way? = null

    private enum class Rest { NEW, SHOT, NOTHING, DISMISSED, FAILED }

    /** New preview size, camera or photo shape. A new camera starts over. */
    fun configure(next: LoopConfig) {
        val otherCamera = next.mirrored != config.mirrored
        config = next
        if (otherCamera) reset()
    }

    /** Forgets everything, as if the camera had just opened. */
    fun reset() {
        tracker.clear()
        chosen = null
        way = null
        baseZoom = null
        wantedZoom = null
        previous = null
        lastBox = null
        stillSince = null
        inMiddleSince = null
        lostSince = null
        failedLooks = 0
        lookAgainAt = 0L
        lookNow = false
        offered.clear()
        foundIn = null
        finished = null
        centred = null
        restZoomAt = null
        rest = Rest.NEW
        state = LoopState(boxId = boxId)
    }

    /** The user asked to look right now: no waiting, and the same scene is fine. */
    fun look() {
        if (state.phase == LoopPhase.CAPTURING) return
        finished = null
        lookNow = true
        failedLooks = 0
        if (state.phase != LoopPhase.SEARCHING) enterSearch()
    }

    /**
     * The user wants to walk up to [box], seen in [picture] at [zoom], and photograph it from there.
     * The phone may point anywhere by now. [subject] is what stands on the floor there, if that is known.
     */
    fun goCloser(box: DetectRect, picture: ScenePicture, zoom: Float, subject: DetectRect? = null): List<LoopEffect> {
        if (!box.hasFiniteCoordinates() || box.width <= 0f || box.height <= 0f) return emptyList()
        reset()
        chosen = box
        boxId++
        captureTries = 0
        baseZoom = zoom
        way = Way(subject, asked = true, zoom = zoom)
        tracker.begin(picture, zoom, anywhere = true, subject = box)
        log("closer", describe(box))
        setPhase(LoopPhase.GUIDING, Cue.NONE)
        state = state.copy(boxId = boxId, walk = Walk(subject, 1f, true))
        return listOf(LoopEffect.SetZoom(zoom))
    }

    /** The user pressed the shutter on the way: take the box as it is now. */
    fun takeBox(): List<LoopEffect> {
        val box = state.box ?: return emptyList()
        val seen = previous ?: return emptyList()
        if (way == null || (state.phase != LoopPhase.GUIDING && state.phase != LoopPhase.LOCKED)) return emptyList()
        if (state.phase == LoopPhase.GUIDING) centred = seen
        captureTries = MAX_TRIES
        log("capture", "by hand " + describe(box))
        setPhase(LoopPhase.CAPTURING, Cue.HOLD)
        return listOf(LoopEffect.Capture(box.clamped(), seen.image))
    }

    /** The user doesn't like this box. */
    fun dismiss(): List<LoopEffect> {
        if (state.phase != LoopPhase.GUIDING && state.phase != LoopPhase.LOCKED) return emptyList()
        finished = if (state.phase == LoopPhase.LOCKED) centred else previous
        log("dismissed", null)
        remember()
        enterRest(Rest.DISMISSED, Cue.NONE)
        return backToBaseZoom()
    }

    /** The user dragged the box to a new size; [box] is in the picture of the latest frame. */
    fun resize(box: DetectRect) {
        if (state.phase != LoopPhase.GUIDING) return
        val shift = tracker.shift ?: return
        val picture = previous ?: return
        if (!box.hasFiniteCoordinates() || box.width < MIN_SIDE || box.height < MIN_SIDE) return
        chosen = shift.inverse().map(box, picture.image.width, picture.image.height)
        lastBox = null
        inMiddleSince = null
        state = state.copy(box = box)
    }

    /** True while a finger is busy with the box, the zoom or the light: nothing is taken or looked for under it. */
    var held: Boolean = false

    /** The user pinched or tapped a zoom; that zoom is theirs, and the loop comes back to it. */
    fun onUserZoom(ratio: Float) {
        if (!ratio.isFinite() || ratio <= 0f) return
        baseZoom = ratio
        wantedZoom = null
        if (state.phase == LoopPhase.LOCKED) setPhase(LoopPhase.GUIDING, state.cue)
    }

    /** The user pressed the shutter for a normal photo. */
    fun onUserCapture() {
        centred = if (state.phase == LoopPhase.LOCKED) centred else previous
        setPhase(LoopPhase.CAPTURING, Cue.NONE)
        chosen = null
        way = null
        state = state.copy(box = null, walk = null)
    }

    /** The photo is saved, or it failed. */
    fun onCaptured(saved: Boolean): List<LoopEffect> {
        if (state.phase != LoopPhase.CAPTURING) return emptyList()
        if (!saved && chosen != null && captureTries < MAX_TRIES) {
            log("retry", "try=" + captureTries)
            setPhase(LoopPhase.LOCKED, Cue.HOLD)
            stillSince = null
            return emptyList()
        }
        if (!saved && way?.asked == true) {
            setPhase(LoopPhase.GUIDING, Cue.TRY_AGAIN)
            captureTries = 0
            return backToBaseZoom()
        }
        finished = centred
        if (saved) remember()
        enterRest(if (saved) Rest.SHOT else Rest.FAILED, if (saved) Cue.GOT_IT else Cue.TRY_AGAIN)
        return emptyList()
    }

    fun onFrame(frame: LoopFrame): List<LoopEffect> {
        now = frame.timeMs
        if (phaseSince == 0L) phaseSince = now
        if (baseZoom == null) baseZoom = frame.zoom
        val size = previous?.image
        if (size != null && (size.width != frame.picture.image.width || size.height != frame.picture.image.height)) reset()

        val effects = when (state.phase) {
            LoopPhase.SEARCHING -> search(frame)
            LoopPhase.GUIDING -> guide(frame)
            LoopPhase.LOCKED -> lock(frame)
            LoopPhase.CAPTURING -> {
                if (chosen != null) tracker.update(frame.picture, frame.zoom, frame.sensed)
                emptyList()
            }
            LoopPhase.RESTING -> rest(frame)
        }
        previous = frame.picture
        previousTime = now
        return effects
    }

    // region searching

    private fun search(frame: LoopFrame): List<LoopEffect> {
        val before = previous
        val moved = if (before == null) Float.MAX_VALUE else pace(before, frame)
        if (moved > STILL_PACE) stillSince = null else if (stillSince == null) stillSince = now
        val still = stillSince
        val ready = lookNow || (config.autoScan && !held && still != null && now - still >= STILL_MS && now >= lookAgainAt)
        if (!ready) return emptyList()

        val old = finished
        if (old != null && !lookNow && sameScene(old, frame.picture)) {
            tracker.begin(old, frame.zoom, anywhere = true)
            rest = Rest.DISMISSED
            setPhase(LoopPhase.RESTING, Cue.NONE)
            return emptyList()
        }
        finished = null

        val box = finder.find(frame.scene, FindRequest(config.visible, config.shape, asked = lookNow, avoid = alreadyOffered(frame.picture)))
        if (box != null && box.hasFiniteCoordinates() && box.width > 0f && box.height > 0f) {
            lookNow = false
            failedLooks = 0
            chosen = box
            boxId++
            captureTries = 0
            foundIn = frame.picture
            val fit = fit(box)
            val standing = if (fit < WALK_FROM) null else frame.scene.standing(box, fit)
            way = standing?.let { Way(it, asked = false, zoom = frame.zoom) }
            tracker.begin(frame.picture, frame.zoom, subject = standing)
            lostSince = null
            inMiddleSince = null
            lastBox = box
            baseZoom = frame.zoom
            log("found", describe(box))
            setPhase(LoopPhase.GUIDING, Cue.NONE)
            state = state.copy(box = box, boxId = boxId, cue = cueFor(box), walk = standing?.let { Walk(it, fit, false) })
            return emptyList()
        }
        failedLooks++
        lookAgainAt = now + LOOK_GAP_MS
        if (failedLooks >= LOOKS) {
            failedLooks = 0
            lookNow = false
            log("nothing", "after " + LOOKS + " looks")
            tracker.begin(frame.picture, frame.zoom)
            val dark = frame.picture.image.pixels.average() < DARK_LEVEL
            enterRest(Rest.NOTHING, if (dark) Cue.TOO_DARK else Cue.TRY_ELSEWHERE)
        }
        return emptyList()
    }

    private fun remember() {
        val picture = foundIn ?: return
        val box = chosen ?: return
        if (offered.size == MAX_OFFERED) offered.removeFirst()
        offered.addLast(Offered(picture, box))
    }

    /** Where the boxes offered before are in [now]; asking again should bring a different one. */
    private fun alreadyOffered(now: ScenePicture): List<DetectRect> {
        val size = now.image
        return offered.mapNotNull { old ->
            val match = SceneMatcher.match(old.picture, now, reach = 0.6f)?.takeIf { it.isReliable } ?: return@mapNotNull null
            match.shift.map(old.box, size.width, size.height)
        }
    }

    /** How fast the picture moves, in picture widths per 1/30 s. */
    private fun pace(before: ScenePicture, frame: LoopFrame): Float {
        val frames = ((now - previousTime) / FRAME_MS).coerceIn(0.5f, 6f)
        val sensed = frame.sensed
        val found = SceneMatcher.match(before, frame.picture, sensed ?: SceneShift.NONE, reach = 0.15f)
        val shift = found?.takeIf { it.isReliable }?.shift ?: sensed
        // A blank wall gives nothing to match. Judge it by how much the picture changes.
            ?: return if (difference(before, frame.picture) < SAME_PICTURE) 0f else Float.MAX_VALUE
        return hypot(shift.tx, shift.ty) / frame.picture.image.width / frames
    }

    private fun difference(a: ScenePicture, b: ScenePicture): Float {
        val p = a.image.pixels
        val q = b.image.pixels
        var sum = 0f
        for (i in p.indices) sum += abs(p[i] - q[i])
        return sum / p.size
    }

    private fun sameScene(old: ScenePicture, current: ScenePicture): Boolean {
        val match = SceneMatcher.match(old, current, reach = 0.6f)
        if (match != null && match.isReliable) return !isElsewhere(match.shift, current, NEW_SCENE_AT)
        return SceneMatcher.resembles(old, current, SAME_LOOK_WITHIN)
    }

    private fun isElsewhere(shift: SceneShift, picture: ScenePicture, limit: Float): Boolean =
        abs(shift.tx) > limit * picture.image.width || abs(shift.ty) > limit * picture.image.height ||
            shift.scale > 1.4f || shift.scale < 0.7f

    private fun enterSearch() {
        tracker.clear()
        chosen = null
        stillSince = null
        lastBox = null
        way = null
        setPhase(LoopPhase.SEARCHING, Cue.NONE)
        state = state.copy(box = null, walk = null)
    }

    // endregion

    // region guiding and locking

    /** The box in this frame, or null (after giving up, if it stays lost). */
    private fun follow(frame: LoopFrame): DetectRect? {
        val from = chosen ?: return null
        val shift = tracker.update(frame.picture, frame.zoom, frame.sensed)
        if (shift == null) {
            val since = lostSince ?: now.also { lostSince = it }
            if (now - since > LOST_MS) {
                if (way?.asked == true) {
                    // The user chose this one; wait until it is in sight again.
                    if (state.phase != LoopPhase.GUIDING || state.box != null) log("lost", "waiting for it")
                    setPhase(LoopPhase.GUIDING, Cue.FIND_AGAIN)
                    state = state.copy(box = null)
                    return null
                }
                log("lost", "for " + (now - since) + " ms")
                enterSearch()
            }
            return null
        }
        lostSince = null
        return shift.map(from, frame.picture.image.width, frame.picture.image.height)
    }

    private fun guide(frame: LoopFrame): List<LoopEffect> {
        val box = follow(frame)
        if (box == null) {
            inMiddleSince = null
            return if (state.phase == LoopPhase.SEARCHING) backToBaseZoom() else emptyList()
        }
        way?.let { return walk(frame, box, it) }
        val speed = speed(box)
        lastBox = box
        val off = distance(box)
        val middle = inMiddleSince
        if (off > (if (middle == null) MIDDLE_IN else MIDDLE_OUT) || speed > LOCK_PACE || held) {
            inMiddleSince = null
        } else if (middle == null) {
            inMiddleSince = now
        } else if (now - middle >= MIDDLE_MS) {
            return startLock(box, frame)
        }
        state = state.copy(box = box, cue = cueFor(box))
        return emptyList()
    }

    /** How much the lens must zoom in for [box] to fill the screen. */
    private fun fit(box: DetectRect): Float =
        minOf(config.visible.width * FILL_WIDTH / box.width, config.visible.height * FILL_HEIGHT / box.height)

    /** Like [guide], while steps towards the scene help: the photo waits for someone who is on the way. */
    private fun walk(frame: LoopFrame, box: DetectRect, way: Way): List<LoopEffect> {
        val speed = speed(box)
        lastBox = box
        val wanted = frame.zoom * fit(box)
        // Zooming in doesn't bring anyone closer, so it doesn't count.
        val left = wanted / way.zoom
        if (way.startLeft == 0f) way.startLeft = left
        if (way.steadyLeft == 0f || abs(left / way.steadyLeft - 1f) > STEP || held) {
            way.steadyLeft = left
            way.steadySince = now
        }
        val there = left <= THERE
        val sharp = wanted <= minOf(config.maxZoom, config.maxSharpZoom) * 1.02f
        val waits = now - way.steadySince >= STANDS_MS && (!way.asked || (sharp && way.startLeft / left >= CAME_CLOSER))
        val shift = tracker.shift
        val (w, h) = frame.picture.image.width to frame.picture.image.height
        if (way.asked && way.subject == null && way.asksLeft > 0 && now >= way.askAt && left >= WALK_FROM && shift != null) {
            way.asksLeft--
            way.askAt = now + ASK_GAP_MS
            way.subject = frame.scene.standing(box, left)?.let { shift.inverse().map(it, w, h) }
        }
        val subject = way.subject?.let { from -> shift?.map(from, w, h) }
        val off = distance(box)
        val middle = inMiddleSince
        if (off > (if (middle == null) MIDDLE_IN else MIDDLE_OUT) || speed > LOCK_PACE || held) {
            inMiddleSince = null
        } else if (middle == null) {
            inMiddleSince = now
        } else if (now - middle >= MIDDLE_MS && (there || waits)) {
            return startLock(box, frame, if (there) Cue.PERFECT else Cue.HOLD)
        }
        val aim = cueFor(box)
        val cue = when {
            aim != Cue.HOLD && (aim != Cue.NEARLY || there) -> aim
            there -> Cue.PERFECT
            sharp -> Cue.GOOD
            else -> Cue.CLOSER
        }
        state = state.copy(box = box, cue = cue, walk = Walk(subject, left, way.asked))
        return emptyList()
    }

    private fun startLock(box: DetectRect, frame: LoopFrame, cue: Cue = Cue.HOLD): List<LoopEffect> {
        setPhase(LoopPhase.LOCKED, cue)
        state = state.copy(box = box)
        stillSince = null
        centred = frame.picture
        val fit = fit(box)
        val limit = minOf(config.maxZoom, config.maxSharpZoom)
        val target = (frame.zoom * fit).coerceAtMost(limit).coerceAtLeast(config.minZoom)
        if (target <= frame.zoom * MIN_ZOOM_STEP) {
            wantedZoom = null
            log("locked", "no zoom needed, fit=" + number(fit))
            return emptyList()
        }
        wantedZoom = target
        log("locked", "zoom " + number(frame.zoom) + " to " + number(target))
        return listOf(LoopEffect.SetZoom(target))
    }

    private fun lock(frame: LoopFrame): List<LoopEffect> {
        val box = follow(frame)
        if (box == null) {
            stillSince = null
            return if (state.phase == LoopPhase.SEARCHING) backToBaseZoom() else emptyList()
        }
        val speed = speed(box)
        lastBox = box
        state = state.copy(box = box)
        val waited = now - phaseSince
        val target = wantedZoom
        val zoomDone = target == null || waited > ZOOM_GIVE_UP_MS ||
            (abs(frame.zoom / target - 1f) < 0.02f && pictureShows(frame.zoom))
        val inside = box.left >= -OVERHANG && box.top >= -OVERHANG && box.right <= 1f + OVERHANG && box.bottom <= 1f + OVERHANG

        if (zoomDone && (!inside || distance(box) > MIDDLE_LOST * max(1f, frame.zoom / (baseZoom ?: 1f)))) {
            log("drifted", describe(box))
            setPhase(LoopPhase.GUIDING, state.cue)
            state = state.copy(cue = cueFor(box))
            inMiddleSince = null
            return backToBaseZoom()
        }
        val calm = speed < if (waited > IMPATIENT_MS) SHAKY_PACE else STEADY_PACE
        if (!zoomDone || !calm || held) {
            stillSince = null
            return emptyList()
        }
        val since = stillSince ?: now.also { stillSince = it }
        if (now - since < STEADY_MS) return emptyList()

        captureTries++
        log("capture", describe(box) + " zoom=" + number(frame.zoom) + " waited=" + waited)
        setPhase(LoopPhase.CAPTURING, Cue.HOLD)
        return listOf(LoopEffect.Capture(box.clamped(), frame.picture.image))
    }

    /** The camera reports a zoom before the picture shows it; wait until the picture agrees. */
    private fun pictureShows(zoom: Float): Boolean {
        val scale = tracker.shift?.scale ?: return false
        return abs(scale / (zoom / (baseZoom ?: zoom)) - 1f) < 0.08f
    }

    private fun backToBaseZoom(): List<LoopEffect> {
        val base = baseZoom
        if (wantedZoom == null || base == null) return emptyList()
        wantedZoom = null
        return listOf(LoopEffect.SetZoom(base))
    }

    private fun speed(box: DetectRect): Float {
        val before = lastBox ?: return Float.MAX_VALUE
        val frames = ((now - previousTime) / FRAME_MS).coerceIn(0.5f, 6f)
        return hypot(box.cx - before.cx, (box.cy - before.cy) / aspect()) / frames
    }

    private fun aspect(): Float = previous?.image?.aspect ?: 0.75f

    private fun distance(box: DetectRect): Float = hypot(box.cx - 0.5f, (box.cy - 0.5f) / aspect())

    private fun cueFor(box: DetectRect): Cue {
        val dx = box.cx - 0.5f
        val dy = (box.cy - 0.5f) / aspect()
        val off = hypot(dx, dy)
        val current = state.cue
        val held = current in IN_THE_MIDDLE
        if (off <= if (held) MIDDLE_OUT else MIDDLE_IN) return Cue.HOLD
        if (off < if (current == Cue.NEARLY || held) NEARLY_OUT else NEARLY_IN) return Cue.NEARLY
        // Keep naming the same axis until the other one is clearly worse, so the word doesn't flicker.
        val sideways = when (current) {
            Cue.LEFT, Cue.RIGHT -> abs(dx) * AXIS_STICK >= abs(dy)
            Cue.UP, Cue.DOWN -> abs(dx) > abs(dy) * AXIS_STICK
            else -> abs(dx) >= abs(dy)
        }
        return if (sideways) {
            if ((dx > 0f) != config.mirrored) Cue.RIGHT else Cue.LEFT
        } else {
            if (dy > 0f) Cue.DOWN else Cue.UP
        }
    }

    // endregion

    // region resting

    private fun enterRest(why: Rest, cue: Cue) {
        rest = why
        restZoomAt = if (why == Rest.SHOT || why == Rest.FAILED) now + SHOW_RESULT_MS else null
        lostSince = null
        chosen = null
        way = null
        setPhase(LoopPhase.RESTING, cue)
        state = state.copy(box = null, walk = null)
        val from = finished
        if (why == Rest.DISMISSED && from != null) tracker.begin(from, baseZoom ?: 1f, anywhere = true)
    }

    private fun rest(frame: LoopFrame): List<LoopEffect> {
        val zoomAt = restZoomAt
        if (zoomAt != null) {
            // Leave "Got it!" up for a moment, then let the lens back out before comparing views.
            if (now >= zoomAt && state.cue != Cue.NONE) {
                state = state.copy(cue = Cue.NONE)
                return backToBaseZoom()
            }
            if (now < zoomAt + ZOOM_BACK_MS) return emptyList()
            restZoomAt = null
            finished?.let { tracker.begin(it, frame.zoom, anywhere = true) }
        }
        // Someone who keeps pointing at the photo they just got may think the app has stopped.
        if (rest == Rest.SHOT) {
            val waited = now - phaseSince
            val cue = if (waited in MOVE_ON_FROM_MS..MOVE_ON_UNTIL_MS) Cue.MOVE_ON else Cue.NONE
            if (cue != state.cue) state = state.copy(cue = cue)
        }
        if (rest == Rest.NOTHING && now - phaseSince > NOTHING_MS) {
            // The place is the same but the scene may not be. Keep the words up while looking.
            val cue = state.cue
            enterSearch()
            state = state.copy(cue = cue)
            return emptyList()
        }
        val shift = tracker.update(frame.picture, frame.zoom, frame.sensed)
        if (shift == null) {
            val since = lostSince ?: now.also { lostSince = it }
            val old = finished
            if (now - since > REST_LOST_MS && (old == null || !SceneMatcher.resembles(old, frame.picture, SAME_LOOK_WITHIN))) {
                enterSearch()
            }
            return emptyList()
        }
        lostSince = null
        val limit = if (rest == Rest.NOTHING) OTHER_ANGLE_AT else NEW_SCENE_AT
        if (isElsewhere(shift, frame.picture, limit)) enterSearch()
        return emptyList()
    }

    // endregion

    private fun setPhase(phase: LoopPhase, cue: Cue) {
        if (phase != state.phase) Trace.info(Trace.AREA_COACH, "loop.phase", state.phase.name + " to " + phase.name)
        phaseSince = now
        state = state.copy(phase = phase, cue = cue)
    }

    private fun log(event: String, detail: String?) = Trace.info(Trace.AREA_COACH, "loop." + event, detail)

    private fun number(value: Float) = String.format(Locale.ROOT, "%.2f", value)

    private fun describe(box: DetectRect) =
        number(box.left) + "," + number(box.top) + "," + number(box.right) + "," + number(box.bottom)

    companion object {
        /** Smallest side of a box, as a share of the picture. */
        const val MIN_SIDE = 0.2f

        /** Boxes of one scene remembered, so that asking again brings another one. */
        const val MAX_OFFERED = 6

        /** A box fills this much of the screen after the zoom; the height leaves room for the words. */
        const val FILL_WIDTH = 0.94f
        const val FILL_HEIGHT = 0.8f

        /** From this much zoom on, a few steps make a clearly better photo than the zoom does. */
        private const val WALK_FROM = 1.5f

        /** This close is as good as there. */
        private const val THERE = 1.12f
        private const val CAME_CLOSER = 1.25f

        /** Someone who stands still this long wants the photo from here. */
        private const val STANDS_MS = 2_500L
        private const val STEP = 0.05f
        private const val ASK_GAP_MS = 1_200L
        private val IN_THE_MIDDLE = setOf(Cue.HOLD, Cue.CLOSER, Cue.GOOD, Cue.PERFECT)

        private const val FRAME_MS = 1000f / 30f
        private const val STILL_PACE = 0.006f
        private const val STILL_MS = 450L
        private const val SAME_PICTURE = 3f
        private const val LOOKS = 3
        private const val LOOK_GAP_MS = 400L
        private const val DARK_LEVEL = 18.0

        private const val MIDDLE_IN = 0.04f

        /** How close [box] is to the middle of a picture [aspect] wide for its height: 1 is there, 0 is far off. */
        fun closeness(box: DetectRect, aspect: Float): Float =
            (1 - (hypot(box.cx - 0.5f, (box.cy - 0.5f) / aspect) - MIDDLE_IN) / 0.4f).coerceIn(0f, 1f)
        private const val MIDDLE_OUT = 0.06f
        private const val MIDDLE_MS = 180L
        private const val MIDDLE_LOST = 0.14f
        private const val NEARLY_IN = 0.11f
        private const val NEARLY_OUT = 0.14f
        private const val AXIS_STICK = 1.4f
        private const val LOCK_PACE = 0.015f

        private const val STEADY_PACE = 0.006f
        private const val SHAKY_PACE = 0.014f
        private const val STEADY_MS = 180L
        private const val IMPATIENT_MS = 2_500L
        private const val ZOOM_GIVE_UP_MS = 1_800L
        private const val MIN_ZOOM_STEP = 1.05f
        private const val OVERHANG = 0.01f
        private const val MAX_TRIES = 3

        private const val LOST_MS = 1_500L
        private const val REST_LOST_MS = 600L
        private const val SHOW_RESULT_MS = 1_400L
        private const val ZOOM_BACK_MS = 600L
        private const val NOTHING_MS = 4_000L
        private const val MOVE_ON_FROM_MS = 4_000L
        private const val MOVE_ON_UNTIL_MS = 10_000L
        private const val NEW_SCENE_AT = 0.3f
        private const val SAME_LOOK_WITHIN = 0.2f
        private const val OTHER_ANGLE_AT = 0.15f
    }
}
