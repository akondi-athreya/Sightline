package app.sightline.feature_camera

import android.provider.Settings.Global
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import app.sightline.core_ui.hand.Hand
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Moves a [ShutterState]. Every change starts from where things are, so anything may interrupt anything.
 * All calls come from the main thread; times are in seconds.
 */
internal class ShutterMotion(t: Float = ShutterState.REST_T) {
    val state = ShutterState().also { it.t = t }
    val art = ShutterStyle.entries.map { lazy(LazyThreadSafetyMode.NONE) { it.art() } }

    /** Changes when there is something new to draw. Read it only while drawing. */
    var frame by mutableIntStateOf(0)
        private set
    private val woken = Channel<Unit>(Channel.CONFLATED)

    private var now = 0f
    private var isDown = false
    private var downAt = 0f
    private var snapAt = NEVER
    private var looking = false
    private var found = false
    private var locked = false
    private var keepsLockUntil = NEVER
    private var aim = 0f
    private var dx = 0f
    private var dy = 0f
    private var drawn = -1

    private fun wake() {
        woken.trySend(Unit)
    }

    fun press(down: Boolean) {
        if (down && !isDown) downAt = now
        isDown = down
        wake()
    }

    /** The photo is being taken; [auto] when the app decided so, which keeps the yellow a moment longer. */
    fun snap(auto: Boolean = false) {
        snapAt = now
        if (auto) {
            keepsLockUntil = now + LOCK_AFTER_S
            aim = 1f
            dx = 0f
            dy = 0f
        }
        wake()
    }

    fun look(on: Boolean) {
        looking = on
        if (on) found = false
        wake()
    }

    /** Looking is over; none found is rest. */
    fun found(n: Int) {
        looking = false
        found = n > 0
        if (n > 0) state.n = n.coerceAtMost(6)
        wake()
    }

    fun aimAt(aim: Float, dx: Float, dy: Float) {
        if (locked && abs(aim - this.aim) < 0.004f && abs(dx - this.dx) < 0.01f && abs(dy - this.dy) < 0.01f) return
        locked = true
        this.aim = aim.coerceIn(0f, 1f)
        this.dx = dx.coerceIn(-1f, 1f)
        this.dy = dy.coerceIn(-1f, 1f)
        wake()
    }

    fun noAim() {
        if (!locked) return
        locked = false
        wake()
    }

    /** As if nothing ever happened, at once. */
    fun rest() {
        val t = state.t
        state.rest()
        state.t = t
        isDown = false
        snapAt = NEVER
        keepsLockUntil = NEVER
        looking = false
        found = false
        locked = false
        frame++
    }

    /** One step of [dt] seconds. True while more than the idle movement is going on. */
    fun step(dt: Float, still: Boolean): Boolean {
        now += dt
        val s = state
        if (still) s.t = ShutterState.REST_T else s.t += dt
        val lock = locked || now < keepsLockUntil
        var moving = false
        fun go(from: Float, to: Float, rate: Float): Float {
            if (still || abs(to - from) < 0.002f) return to
            moving = true
            return from + (to - from) * (1 - exp(-dt * rate))
        }
        s.press = go(s.press, if (isDown) 1f else 0f, 20f)
        s.hold = if (isDown) ((now - downAt - RING_FROM_S) / (HOLD_S - RING_FROM_S)).coerceIn(0f, 1f) else 0f
        s.look = go(s.look, if (looking) 1f else 0f, 9f)
        s.found = go(s.found, if (found) 1f else 0f, 9f)
        s.lock = go(s.lock, if (lock) 1f else 0f, 9f)
        if (lock) {
            s.aim = go(s.aim, if (still) (aim * 3).roundToInt() / 3f else aim, 12f)
            s.dx = go(s.dx, if (still) 0f else dx, 12f)
            s.dy = go(s.dy, if (still) 0f else dy, 12f)
        }
        val since = now - snapAt
        s.snap = when {
            since < 0 || since > SNAP_S -> 0f
            still -> if (since < STILL_SNAP_S) 1f else 0f
            since < 0.1f -> since / 0.1f
            since < 0.2f -> 1f
            else -> 1 - (since - 0.2f) / 0.42f
        }
        s.wave = if (!still && since > 0.2f && since < WAVE_END_S) (since - 0.2f) / (WAVE_END_S - 0.2f) else -1f
        return moving || isDown || looking || since < WAVE_END_S || now < keepsLockUntil
    }

    /** Draws as often as [style] needs: every frame in the thick of it, a few times a second at rest. */
    suspend fun run(style: ShutterStyle, still: Boolean) {
        var last = withFrameNanos { it }
        frame++
        while (true) {
            val time = withFrameNanos { it }
            // After a pause the clock goes on from there, without a jump.
            val dt = ((time - last) / 1e9f).coerceIn(0f, LONGEST_STEP_S)
            last = time
            val busy = step(dt, still)
            val cut = floor(state.t * 7).toInt()
            if (busy || style != ShutterStyle.PETALS || cut != drawn) {
                drawn = cut
                frame++
            }
            if (!busy) {
                if (still) woken.receive() else withTimeoutOrNull(if (style == ShutterStyle.PETALS) 70 else 33) { woken.receive() }
            }
        }
    }

    private companion object {
        const val NEVER = -99f
        const val RING_FROM_S = 0.125f
        const val HOLD_S = 0.5f
        const val SNAP_S = 0.62f
        const val STILL_SNAP_S = 0.25f
        const val WAVE_END_S = 0.85f
        const val LOCK_AFTER_S = 0.9f
        const val LONGEST_STEP_S = 0.15f
    }
}

/** True when the user switched animations off in Android. */
@Composable
internal fun rememberStill(): Boolean {
    val context = LocalContext.current
    return remember(context) { Global.getFloat(context.contentResolver, Global.ANIMATOR_DURATION_SCALE, 1f) == 0f }
}

/** The drawing alone. It stands still while not [running]. */
@Composable
internal fun ShutterPicture(
    style: ShutterStyle,
    motion: ShutterMotion,
    modifier: Modifier = Modifier,
    running: Boolean = true,
    grey: Boolean = false,
    turns: Int = 0,
) {
    val still = rememberStill()
    val goes = running && !grey
    LaunchedEffect(motion, style, goes, still) {
        if (goes) motion.run(style, still) else if (!running) motion.rest()
    }
    Canvas(modifier.aspectRatio(1f).clip(CircleShape)) {
        motion.frame
        val art = motion.art[style.ordinal].value
        art.turns = turns
        art.draw(this, motion.state, if (grey) Hand.Grey else Hand.White)
    }
}
