package app.sightline.feature_camera

import android.os.SystemClock
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.unit.dp
import app.sightline.camera.session.CameraLight
import app.sightline.core_ui.hand.Hand
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlinx.coroutines.delay

/** The spot the user tapped for its light, and how much brighter or darker they made it. */
@Stable
internal class LightSpot(private val reach: () -> Float) {
    /** On the preview, in pixels; null while the phone chooses the light by itself. */
    var at: Offset? by mutableStateOf(null)
        private set

    /** In stops; 0 is what the phone would do. */
    var stops: Float by mutableFloatStateOf(0f)
        private set

    /** True while it can be changed: for a moment after every touch. */
    var open: Boolean by mutableStateOf(false)

    /** Counts touches, to start the moment again. */
    var touches: Int by mutableIntStateOf(0)
        private set

    fun tap(place: Offset, near: Float) {
        val before = at
        if (before == null || (before - place).getDistance() > near) stops = 0f
        at = place
        open = true
        touches++
    }

    /** [up] is how far the finger went up as the user sees it, as a share of the way from 0 to the end. */
    fun drag(up: Float) {
        if (!open) return
        val most = reach()
        stops = (stops + up * most).coerceIn(-most, most)
        touches++
    }

    fun clear() {
        at = null
        stops = 0f
        open = false
    }

    val canChange: Boolean get() = reach() > 0f

    /** -1 to 1 along the line. */
    val share: Float get() = reach().let { if (it <= 0f) 0f else stops / it }
}

/** How much of a finger's way is up for someone holding the phone turned clockwise by [turns] quarters. */
internal fun Offset.upAsSeen(turns: Int): Float = when (Math.floorMod(turns, 4)) {
    0 -> -y
    1 -> -x
    2 -> y
    else -> x
}

/** Carries the spot over to the camera, holds the photo while it is changed, and lets go when the phone moves on. */
@Composable
internal fun LightKeeper(spot: LightSpot, light: CameraLight, driver: LoopDriver, lockable: Boolean) {
    LaunchedEffect(spot.at) {
        val at = spot.at
        if (at == null) light.reset() else light.measureAt(at.x, at.y)
    }
    LaunchedEffect(spot.at, spot.stops) { if (spot.at != null) light.change(spot.stops) }
    LaunchedEffect(spot.open) { driver.hold(LoopDriver.Hand.LIGHT, spot.open) }
    LaunchedEffect(spot.touches, spot.at) {
        if (spot.at == null) return@LaunchedEffect
        delay(OPEN_MS)
        spot.open = false
        if (lockable) light.keep()
    }
    LaunchedEffect(spot.at) {
        if (spot.at == null) return@LaunchedEffect
        // Aiming at the box takes a small turn; another scene takes a big one.
        var turnX = 0f
        var turnY = 0f
        var from = SystemClock.elapsedRealtimeNanos()
        val started = from
        var knows = false
        while (true) {
            delay(400)
            val now = SystemClock.elapsedRealtimeNanos()
            driver.turnedBetween(from, now)?.let {
                knows = true
                turnX += it.x
                turnY += it.y
            }
            from = now
            if (hypot(turnX, turnY) > MOVED_ON_RADIANS || (!knows && now - started > WITHOUT_GYROSCOPE_NS)) break
        }
        spot.clear()
    }
}

private const val OPEN_MS = 3_000L
private const val MOVED_ON_RADIANS = 0.6f
private const val WITHOUT_GYROSCOPE_NS = 45_000_000_000L

/** A ring around the spot, and a little sun on a line: up is brighter. */
@Composable
internal fun LightMark(spot: LightSpot, turns: Int, modifier: Modifier = Modifier) {
    val alpha by animateFloatAsState(if (spot.open) 1f else 0f, tween(if (spot.open) 120 else 500), label = "light")
    Canvas(modifier.fillMaxSize()) {
        val at = spot.at ?: return@Canvas
        if (alpha <= 0f) return@Canvas
        val u = 1.dp.toPx()
        // Room to the right as the user sees it? Otherwise the line goes on the left.
        val room = when (Math.floorMod(turns, 4)) {
            0 -> size.width - at.x
            1 -> at.y
            2 -> at.x
            else -> size.height - at.y
        }
        val side = if (room > 90 * u) 1f else -1f
        rotate(-90f * turns, at) {
            ring(at, alpha, u)
            // Some phones only measure the light there.
            if (spot.canChange) sunLine(Offset(at.x + side * 54 * u, at.y), spot.share, alpha, u)
        }
    }
}

private fun DrawScope.ring(at: Offset, alpha: Float, u: Float) {
    val r = 31 * u
    // Not quite round, and the ends cross: drawn by hand.
    val path = Path().apply {
        moveTo(at.x + 0.25f * r, at.y - 1.04f * r)
        cubicTo(at.x - 0.6f * r, at.y - 1.2f * r, at.x - 1.15f * r, at.y - 0.5f * r, at.x - 0.98f * r, at.y + 0.15f * r)
        cubicTo(at.x - 0.85f * r, at.y + 0.9f * r, at.x - 0.1f * r, at.y + 1.15f * r, at.x + 0.5f * r, at.y + 0.86f * r)
        cubicTo(at.x + 1.2f * r, at.y + 0.5f * r, at.x + 1.15f * r, at.y - 0.55f * r, at.x + 0.6f * r, at.y - 0.86f * r)
        cubicTo(at.x + 0.35f * r, at.y - 1.02f * r, at.x + 0.05f * r, at.y - 1.0f * r, at.x - 0.15f * r, at.y - 0.9f * r)
    }
    drawPath(path, Color.Black.copy(alpha = 0.4f * alpha), style = Stroke(4.5f * u, cap = StrokeCap.Round))
    drawPath(path, Hand.White.copy(alpha = alpha), style = Stroke(2.5f * u, cap = StrokeCap.Round))
}

private fun DrawScope.sunLine(middle: Offset, share: Float, alpha: Float, u: Float) {
    val half = LINE_HALF_DP * u
    val sun = Offset(middle.x, middle.y - share * half)
    fun line(from: Float, to: Float) {
        if (to <= from) return
        drawLine(Color.Black.copy(alpha = 0.4f * alpha), Offset(middle.x, from), Offset(middle.x, to), 4 * u, StrokeCap.Round)
        drawLine(Hand.White.copy(alpha = 0.9f * alpha), Offset(middle.x, from), Offset(middle.x, to), 2 * u, StrokeCap.Round)
    }
    line(middle.y - half, sun.y - 17 * u)
    line(sun.y + 17 * u, middle.y + half)
    for ((color, width) in listOf(Color.Black.copy(alpha = 0.4f * alpha) to 4.5f, Hand.Yellow.copy(alpha = alpha) to 2.5f)) {
        drawCircle(color, 5.5f * u + (width - 2.5f) * u / 2, sun)
        for (ray in 0 until 8) {
            val angle = ray * Math.PI.toFloat() / 4 + 0.12f
            val way = Offset(cos(angle), sin(angle))
            drawLine(color, sun + way * (9f * u), sun + way * ((if (ray % 2 == 0) 13f else 12f) * u), width * u, StrokeCap.Round)
        }
    }
}

/** Half the line, and how far a finger goes from the middle to the end. */
internal const val LINE_HALF_DP = 72f
