package app.sightline.feature_camera

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.os.Handler
import android.os.Looper
import android.view.View
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import app.sightline.coach.detect.DetectRect
import app.sightline.coach.loop.Cue
import app.sightline.coach.loop.LoopPhase
import app.sightline.coach.loop.LoopState
import app.sightline.core_ui.hand.Hand
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.android.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.time.Duration
import kotlin.math.abs

/**
 * Draws the camera screen with real pixels and looks at them. Every picture is also written to
 * `build/looks`, so a person can look too. Set LOOKS_PHOTO to a jpg to see it over a real photo.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35])
class CameraLooksTest {

    private val guiding = DetectRect(0.3f, 0.25f, 0.82f, 0.66f)

    @Test
    fun `outside the box is grey and inside keeps its colour`() {
        val shot = draw("guiding", LoopState(LoopPhase.GUIDING, guiding, Cue.RIGHT, 1))
        val area = (shot.height * PREVIEW_HEIGHT).toInt()
        val outside = shot.getPixel((shot.width * 0.08f).toInt(), (area * 0.45f).toInt())
        val inside = shot.getPixel((shot.width * 0.56f).toInt(), (area * 0.45f).toInt())
        assertTrue("outside is coloured: " + Integer.toHexString(outside), colour(outside) < 12)
        assertTrue("inside lost its colour: " + Integer.toHexString(inside), colour(inside) > 40)
    }

    @Test
    fun `at the photo the colour runs out of the box over the whole screen`() {
        val locked = LoopState(LoopPhase.LOCKED, guiding, Cue.HOLD, 1)
        val taking = LoopState(LoopPhase.CAPTURING, guiding, Cue.HOLD, 1)
        fun Bitmap.at(x: Float) = colour(getPixel((width * x).toInt(), (height * PREVIEW_HEIGHT * 0.45f).toInt()))

        val before = steps("flood-0", locked)
        assertTrue("${before.at(0.24f)}", before.at(0.24f) < 12)
        // A screen shows two seconds, so this is soon after the photo began.
        val early = steps("flood-1", locked, 1_750L to taking)
        assertTrue("next to the box ${early.at(0.24f)}", early.at(0.24f) > 40)
        assertTrue("the edge ${early.at(0.02f)}", early.at(0.02f) < 12)
        val done = steps("flood-2", locked, 1_000L to taking)
        assertTrue("the edge ${done.at(0.02f)}", done.at(0.02f) > 40)
    }

    @Test
    fun `a photo from the shutter doesn't bring an old box back`() {
        val guided = LoopState(LoopPhase.GUIDING, guiding, Cue.RIGHT, 1)
        val shot = steps(
            "shutter-gotit", guided,
            1_000L to LoopState(LoopPhase.CAPTURING, null, Cue.NONE, 1), 300L to LoopState(LoopPhase.RESTING, null, Cue.GOT_IT, 1),
        )
        val yellow = (0 until (shot.height * 0.6f).toInt() step 3).sumOf { y -> (0 until shot.width step 3).count { shot.getPixel(it, y) == 0xFFFFD60A.toInt() } }
        assertEquals(0, yellow)
    }

    /** What the screen shows two seconds after [first], with each of [then] following after a while. */
    private fun steps(name: String, first: LoopState, vararg then: Pair<Long, LoopState>) = screen(name) {
        val states = remember { mutableStateOf(first) }
        val root = LocalView.current.rootView
        LaunchedEffect(Unit) {
            for ((wait, state) in then) {
                // By the clock of the animations; a delay would run on the real one.
                val start = withFrameNanos { it }
                while (withFrameNanos { it } - start < wait * 1_000_000) Unit
                // Nothing is drawn in these tests unless asked, and the box is remembered while drawing.
                root.draw(Canvas(Bitmap.createBitmap(root.width, root.height, Bitmap.Config.ARGB_8888)))
                states.value = state
            }
        }
        Stage(states)
    }

    @Test
    fun `nothing is grey while searching`() {
        val shot = draw("searching", LoopState())
        assertTrue(colour(shot.getPixel((shot.width * 0.08f).toInt(), (shot.height * 0.4f).toInt())) > 40)
    }

    @Test
    fun `words are readable on a white wall`() {
        val white = Bitmap.createBitmap(300, 400, Bitmap.Config.ARGB_8888).apply { eraseColor(android.graphics.Color.WHITE) }
        for ((name, qualifiers) in SCREENS + ("phone" to PHONE)) {
            val shot = screen("white-$name", qualifiers) { Stage(remember { mutableStateOf(LoopState(cue = Cue.HOLD)) }, white) }
            val dp = shot.width / qualifiers.substringAfter('w').substringBefore("dp").toFloat()
            // Just left of "More", and just right of the top of the big word.
            val spots = mapOf("more" to (shot.width - 84 * dp to 24 * dp), "word" to (shot.width - 30 * dp to shot.height - 205 * dp))
            for ((what, at) in spots) {
                val level = (shot.getPixel(at.first.toInt(), at.second.toInt()) and 255) / 255.0
                val light = Math.pow((level + 0.055) / 1.055, 2.4)
                val contrast = 1.05 / (light + 0.05)
                assertTrue("$what on $name: $contrast", contrast >= 3.0)
            }
        }
    }

    @Test
    fun `every word fits on every screen`() {
        for ((name, qualifiers) in SCREENS) {
            for (cue in listOf(Cue.RIGHT, Cue.TRY_ELSEWHERE)) {
                draw("$name-$cue", LoopState(LoopPhase.GUIDING, guiding, cue, 1), qualifiers)
            }
        }
    }

    @Test
    fun `the half circle zooms, and the shutter never does`() {
        for ((name, qualifiers) in SCREENS + ("phone" to PHONE)) {
            val zoom = mutableStateOf(ZoomNow(1f, 1f, 10f))
            val asked = ArrayList<Float>()
            var picture = 0
            val touch = object : ZoomTouch {
                override fun sliding(on: Boolean) = Unit
                override fun zoom(to: Float) {
                    asked += to
                    zoom.value = zoom.value.copy(now = to)
                }
            }
            screen("zoom-$name", qualifiers, during = { view, dp ->
                val radius = if (view.width / dp < 380) 68f else 78f
                // The middle of the shutter: 20 dp of room and half of its 92 dp.
                fun at(degrees: Float, r: Float = radius) = (degrees * ZoomArc.DEGREE).let {
                    Offset(view.width / 2 + kotlin.math.sin(it) * r * dp, view.height - 66 * dp - kotlin.math.cos(it) * r * dp)
                }
                finger(view, at(0f, 0f), at(0f, 0f))
                finger(view, at(10f, 40f), at(80f, 70f))
                for (beside in listOf(48f, 51f)) finger(view, at(-20f, beside), at(-20f, beside))
                assertEquals("the picture behind was touched on $name", 0, picture)
                assertEquals("the shutter zoomed on $name", emptyList<Float>(), asked)

                finger(view, at(0f), at(80f)) { look("$name-sliding", view) }
                assertEquals(name, 10f, zoom.value.now, 0f)
                look("$name-10x", view)
                finger(view, at(0f), at(-80f))
                assertEquals(name, 1f, zoom.value.now, 0f)
                val arc = ZoomArc(1f, 10f, radius)
                for (mark in listOf(5f, 2f, 10f, 1f)) {
                    at(arc.angleOf(mark, zoom.value.now) / ZoomArc.DEGREE).let { finger(view, it, it) }
                    assertEquals("$name, tapped", mark, zoom.value.now, 0f)
                }
            }) { Box(Modifier.clickable { picture++ }) { Stage(remember { mutableStateOf(LoopState()) }, zoom = zoom.value, touch = touch) } }
        }
        screen("zoom-wide") { Stage(remember { mutableStateOf(LoopState()) }, zoom = ZoomNow(1f, 0.6f, 10f)) }
        screen("zoom-between") { Stage(remember { mutableStateOf(LoopState(LoopPhase.GUIDING, guiding, Cue.RIGHT, 1)) }, zoom = ZoomNow(2.4f, 1f, 8f)) }
        for (turns in 1..3 step 2) screen("zoom-side$turns") { Stage(remember { mutableStateOf(LoopState()) }, turns = turns, zoom = ZoomNow(2.4f, 0.6f, 10f)) }
    }

    /** One finger from [a] to [b], with [before] it lets go. */
    private fun finger(view: View, a: Offset, b: Offset, before: () -> Unit = {}) {
        val start = android.os.SystemClock.uptimeMillis()
        fun send(action: Int, at: Offset) {
            val event = android.view.MotionEvent.obtain(start, android.os.SystemClock.uptimeMillis(), action, at.x, at.y, 0)
            view.dispatchTouchEvent(event)
            event.recycle()
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(20))
        }
        send(android.view.MotionEvent.ACTION_DOWN, a)
        if (a != b) for (i in 1..20) send(android.view.MotionEvent.ACTION_MOVE, a + (b - a) * (i / 20f))
        settle()
        before()
        send(android.view.MotionEvent.ACTION_UP, b)
        settle()
    }

    private fun settle() = repeat(12) { tick() }

    // Compose's own clock dies with the first test in a process, so these tests bring one.
    private val clock = BroadcastFrameClock()
    private var time = 0L

    /** 50 ms later. */
    private fun tick() = repeat(5) {
        time += 10
        // Outside a running app nobody else tells Compose that a state has changed.
        Snapshot.sendApplyNotifications()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(10))
        clock.sendFrame(time * 1_000_000)
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun `holding the shutter asks for more photos, a tap takes one`() {
        var taps = 0
        var holds = 0
        screen("holding", during = { view, dp ->
            val at = Offset(view.width / 2f, view.height - 66 * dp)
            val start = android.os.SystemClock.uptimeMillis()
            fun send(action: Int) = view.dispatchTouchEvent(android.view.MotionEvent.obtain(start, android.os.SystemClock.uptimeMillis(), action, at.x, at.y, 0))
            send(android.view.MotionEvent.ACTION_DOWN)
            tick()
            send(android.view.MotionEvent.ACTION_UP)
            settle()
            assertEquals(1 to 0, taps to holds)
            send(android.view.MotionEvent.ACTION_DOWN)
            repeat(7) { tick() }
            look("holding-half", view)
            repeat(8) { tick() }
            send(android.view.MotionEvent.ACTION_UP)
            settle()
            assertEquals(1 to 1, taps to holds)
        }) { Stage(remember { mutableStateOf(LoopState()) }, onShutter = { taps++ }, onHold = { holds++ }) }
    }

    @Test
    fun `where to stand, and the corner button`() {
        val ring = (0 until 40).map { (it * 2 * Math.PI / 40).let { a -> 0.55f + 0.12f * kotlin.math.cos(a).toFloat() to 0.72f + 0.03f * kotlin.math.sin(a).toFloat() } }
        for ((name, qualifiers) in SCREENS + ("phone" to PHONE)) screen("stand-$name", qualifiers) {
            Stage(remember { mutableStateOf(LoopState(LoopPhase.GUIDING, guiding, Cue.GOOD, 1)) }, stand = Stand(ring, 3, name == "small"), extra = "Find more" to {})
        }
        for ((name, qualifiers) in SCREENS + ("phone" to PHONE)) screen("stand-ask-$name", qualifiers) {
            Stage(remember { mutableStateOf(LoopState()) }, best = "Stop" to {}, line = NoSpot.TRAFFIC.line)
        }
        screen("stand-better") { Stage(remember { mutableStateOf(LoopState(cue = Cue.TRY_ELSEWHERE)) }, best = "Stand here" to {}, extra = "Find more" to {}) }
        for (turns in listOf(1, 3)) screen("more-side$turns") { Stage(remember { mutableStateOf(LoopState()) }, turns = turns, extra = "Find more" to {}) }
        screen("closer") {
            Stage(remember { mutableStateOf(LoopState(LoopPhase.GUIDING, null, Cue.FIND_AGAIN, 1)) })
            Wanted(picture(), guiding, {})
        }
    }

    @Test
    fun `the photos inside a photo`() {
        val boxes = listOf(DetectRect(0.05f, 0.1f, 0.5f, 0.5f), DetectRect(0.55f, 0.2f, 0.95f, 0.42f), DetectRect(0.3f, 0.6f, 0.56f, 0.9f))
        fun state(step: FramesState.Step) = FramesState(File("none"), 1f).apply {
            width = 3000
            height = 4000
            found(boxes)
            this.step = step
        }
        for ((name, qualifiers, text) in listOf(Triple("phone", PHONE, 1f), Triple("small", SCREENS.getValue("small"), 1.6f), Triple("tablet", SCREENS.getValue("tablet"), 1f))) {
            val photo = picture()
            fun frames(step: String, state: FramesState, during: (View, Float) -> Unit = { _, _ -> }) =
                screen("frames-$name-$step", qualifiers, text, { view, dp -> look("frames-$name-$step-first", view); during(view, dp) }) { FramesLayout(state, photo, { it.size }, {}, {}) }
            val found = state(FramesState.Step.FOUND)
            assertEquals(listOf(0, 1), found.toSave())
            frames("found", found) { view, dp ->
                // The first box is in the photo's upper left, wherever this screen puts it.
                for (down in listOf(0.25f, 0.15f, 0.1f)) if (found.step == FramesState.Step.FOUND) {
                    Offset(view.width * 0.35f, view.height * down).let { finger(view, it, it) }
                }
                assertEquals("$name ${view.height / dp}", FramesState.Step.BIG, found.step)
            }
            frames("soft", state(FramesState.Step.BIG).apply { show(2) })
            frames("kept", state(FramesState.Step.BIG).apply { show(0); toggle(0) })
            frames("picked", state(FramesState.Step.FOUND).apply { toggle(0); tookCloser(2) })
            frames("saved", state(FramesState.Step.SAVED).apply { savedCount = 2 })
            frames("one", FramesState(File("none"), 1f).apply { found(emptyList()) })
            frames("looking", FramesState(File("none"), 1f))
        }
    }

    @Test
    fun `the rest of the looks`() {
        val middle = DetectRect(0.24f, 0.3f, 0.76f, 0.7f)
        draw("hold", LoopState(LoopPhase.LOCKED, middle, Cue.HOLD, 1))
        steps(
            "gotit", LoopState(LoopPhase.LOCKED, middle, Cue.HOLD, 1),
            1_000L to LoopState(LoopPhase.CAPTURING, middle, Cue.HOLD, 1), 300L to LoopState(LoopPhase.RESTING, null, Cue.GOT_IT, 1),
        )
        for (turns in 1..3) for (cue in listOf(Cue.RIGHT, Cue.TRY_ELSEWHERE)) {
            screen("held$turns-$cue") {
                Stage(remember { mutableStateOf(LoopState(LoopPhase.GUIDING, DetectRect(0.06f, 0.2f, 0.9f, 0.75f), cue, 1)) }, turns = turns)
            }
        }
        for ((name, turns, at) in listOf(Triple("light", 0, Offset(300f, 900f)), Triple("light-edge", 0, Offset(980f, 600f)), Triple("light-side", 1, Offset(500f, 700f)))) {
            screen(name) {
                val spot = remember { LightSpot { 2f }.apply { tap(at, 1f); drag(-0.5f) } }
                Stage(remember { mutableStateOf(LoopState()) }, turns = turns, spot = spot)
            }
        }
        screen("intro") { Intro({}) }
        screen("intro-bigtext", "w360dp-h640dp-xhdpi", 2f) { Intro({}) }
        for ((name, text) in listOf("" to 1f, "-bigtext" to 2f)) {
            val size = if (text > 1f) "w360dp-h640dp-xhdpi" else PHONE
            screen("camera-refused$name", size, text) { CameraRefused(true, false, {}) }
            screen("camera-off$name", size, text) { CameraRefused(false, true, {}) }
        }
        screen("more") {
            Stage(LoopState())
            MorePanel(
                listOf(MoreItem("Flash", "Off") {}, MoreItem("Use the selfie camera") {}, MoreItem("Shape", "Auto") {}, MoreItem("Grid", "Off") {}),
                {},
            )
        }
    }

    @Test
    fun `choosing a shutter fits every screen`() {
        for ((name, qualifiers) in SCREENS + ("phone" to PHONE)) {
            val style = mutableStateOf(ShutterStyle.PETALS)
            screen("shutters-$name", qualifiers) { CustomizeShutter(style.value, { style.value = it }, {}) }
        }
        screen("shutters-large-text", PHONE, text = 1.5f) { CustomizeShutter(ShutterStyle.LINE, {}, {}) }
    }

    private fun draw(name: String, state: LoopState, qualifiers: String = PHONE) = screen(name, qualifiers) { Stage(state) }

    @Composable
    private fun Stage(state: LoopState) = Stage(remember { mutableStateOf(state) })

    @Composable
    private fun Stage(loop: State<LoopState>, behind: Bitmap? = null, turns: Int = 0, spot: LightSpot? = null, zoom: ZoomNow = ZoomNow(1f, 1f, 10f), touch: ZoomTouch = NoTouch, stand: Stand? = null, extra: Pair<String, () -> Unit>? = null, best: Pair<String, () -> Unit>? = "Best spot" to {}, line: String? = null, onShutter: () -> Unit = {}, onHold: () -> Unit = {}) {
        val photo = remember { behind ?: picture() }
        val state = loop.value
        CameraLayout(state.cue, if (turns == 0 && spot == null) remember { Bitmap.createBitmap(160, 120, Bitmap.Config.ARGB_8888).apply { eraseColor(0xFF6A8CA8.toInt()) } } else null, zoom, true, {}, onShutter, touch, ShutterLook(ShutterStyle.PETALS, remember { ShutterMotion() }), {}, {}, turns, onHold, extra, best) {
            Box(Modifier.fillMaxWidth().fillMaxHeight(PREVIEW_HEIGHT)) {
                Image(photo.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                Spotlight(loop, { loop.value.box }, false, Modifier.fillMaxSize())
                StandCircle({ stand }, { app.sightline.coach.ViewMapping(0.75f, 0.75f) }, Modifier.fillMaxSize())
                if (spot != null) LightMark(spot, turns)
            }
        }
        if (stand != null) StandWords(stand, Modifier.statusBarsPadding().padding(start = 24.dp, end = 96.dp, top = 8.dp))
        if (line != null) StandLine(line, Modifier.statusBarsPadding().padding(start = 24.dp, end = 96.dp, top = 8.dp))
    }

    private fun screen(name: String, qualifiers: String = PHONE, text: Float = 1f, during: (View, Float) -> Unit = { _, _ -> }, content: @Composable () -> Unit): Bitmap {
        RuntimeEnvironment.setQualifiers(qualifiers)
        RuntimeEnvironment.setFontScale(text)
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val scope = CoroutineScope(Handler(Looper.getMainLooper()).asCoroutineDispatcher() + clock)
        val recomposer = Recomposer(scope.coroutineContext)
        scope.launch { recomposer.runRecomposeAndApplyChanges() }
        controller.get().setContent(recomposer) { Box(Modifier.fillMaxSize().background(Hand.Night)) { content() } }
        repeat(40) { tick() }
        val view: View = controller.get().findViewById(android.R.id.content)
        during(view, view.resources.displayMetrics.density)
        val shot = look(name, view)
        controller.destroy()
        recomposer.cancel()
        scope.cancel()
        return shot
    }

    private fun look(name: String, view: View): Bitmap {
        val shot = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        view.draw(Canvas(shot))
        File("build/looks").apply { mkdirs() }.resolve("$name.png").outputStream().use { shot.compress(Bitmap.CompressFormat.PNG, 100, it) }
        return shot
    }

    /** How far a pixel is from grey. */
    private fun colour(pixel: Int): Int {
        val (r, g, b) = Triple(pixel shr 16 and 255, pixel shr 8 and 255, pixel and 255)
        return maxOf(r, g, b) - minOf(r, g, b)
    }

    private fun picture(): Bitmap = System.getenv("LOOKS_PHOTO")?.let(BitmapFactory::decodeFile)
        ?: Bitmap.createBitmap(300, 400, Bitmap.Config.ARGB_8888).apply {
            for (y in 0 until 400) for (x in 0 until 300) {
                setPixel(x, y, android.graphics.Color.rgb(200 - y / 4, 90 + x / 4, 60 + abs(x - y) / 4))
            }
        }

    private object NoTouch : ZoomTouch {
        override fun sliding(on: Boolean) = Unit
        override fun zoom(to: Float) = Unit
    }

    private companion object {
        const val PHONE = "w393dp-h851dp-440dpi"
        val SCREENS = mapOf("small" to "w320dp-h568dp-xhdpi", "tall" to "w411dp-h960dp-420dpi", "tablet" to "w800dp-h1280dp-xhdpi")
    }
}
