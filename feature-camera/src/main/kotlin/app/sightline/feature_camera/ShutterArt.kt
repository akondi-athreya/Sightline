package app.sightline.feature_camera

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import app.sightline.core_ui.hand.Hand
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.pow
import kotlin.math.sign
import kotlin.math.sin
import kotlin.math.sqrt

/** The looks of the big button. The names are what gets saved. */
enum class ShutterStyle(val label: String) {
    PETALS("Paper petals"), DOTS("Dot planet"), LINE("Living line"), SHIFTER("Shape shifter");

    internal fun art(): ShutterArt = when (this) {
        PETALS -> PaperPetals()
        DOTS -> DotPlanet()
        LINE -> LivingLine()
        SHIFTER -> ShapeShifter()
    }
}

/** Everything a shutter shows. Shares go from 0 to 1. [ShutterMotion] moves them. */
internal class ShutterState {
    /** Seconds of idle movement. */
    var t = REST_T

    /** A finger is down. */
    var press = 0f

    /** The yellow ring that fills while it stays down. */
    var hold = 0f

    /** Searching for frames, and [n] of them found. */
    var look = 0f
    var found = 0f
    var n = 0

    /** A yellow box is on screen; [aim] is how close it is to the middle, [dx] and [dy] (-1 to 1) where it lies. */
    var lock = 0f
    var aim = 0f
    var dx = 0f
    var dy = 0f

    /** Shut, for the photo, and the ripple after it (-1 when there is none). */
    var snap = 0f
    var wave = -1f

    fun rest() {
        t = REST_T
        press = 0f; hold = 0f; look = 0f; found = 0f; n = 0; lock = 0f; aim = 0f; dx = 0f; dy = 0f; snap = 0f; wave = -1f
    }

    companion object {
        const val REST_T = 1.2f
    }
}

/**
 * One look of the shutter: a pure drawing of a [ShutterState], in dp around 0, 0, never past [EDGE]. Ported
 * line by line from the design's own code, so the many numbers are its, not ours.
 */
internal abstract class ShutterArt {
    /** Quarter turns clockwise the phone is held at; only a number has to follow. */
    var turns = 0
    private var white = Color.White
    protected val path = Path()

    fun draw(scope: DrawScope, s: ShutterState, white: Color = Hand.White) = with(scope) {
        this@ShutterArt.white = white
        withTransform({
            translate(center.x, center.y)
            scale(size.width / (2 * EDGE), size.width / (2 * EDGE), Offset.Zero)
        }) {
            drawCircle(BACK, EDGE, Offset.Zero)
            paint(s)
            // On top of every look while the finger stays down.
            if (s.hold > 0f) arc(Hand.Yellow, 44.5f, 3f, 360f * share(s.hold))
        }
    }

    protected abstract fun DrawScope.paint(s: ShutterState)

    /** From white to the yellow of the box. */
    protected fun lit(k: Float): Color = when {
        k <= 0f -> white
        k >= 1f -> Hand.Yellow
        else -> Color(mix(white.red, Hand.Yellow.red, k), mix(white.green, Hand.Yellow.green, k), mix(white.blue, Hand.Yellow.blue, k))
    }

    protected fun DrawScope.arc(color: Color, radius: Float, width: Float, sweep: Float = 360f) = drawArc(
        color, -90f, sweep, false, Offset(-radius, -radius), androidx.compose.ui.geometry.Size(radius * 2, radius * 2),
        style = Stroke(width, cap = StrokeCap.Round),
    )

    companion object {
        const val EDGE = 46f
        private val BACK = Color.Black.copy(alpha = 0.5f)
        const val TAU = (PI * 2).toFloat()

        fun mix(a: Float, b: Float, k: Float) = a + (b - a) * k
        fun share(x: Float) = x.coerceIn(0f, 1f)
        fun ease(x: Float) = share(x).let { it * it * (3 - 2 * it) }

        /** The same "random" number for the same [n], as in the design. */
        fun hash(n: Double): Float {
            val x = sin(n * 127.1 + 11.7) * 43758.5453
            return (x - floor(x)).toFloat()
        }

        /** True when place [i] of [of] is one of [n] places spread evenly. */
        fun isHit(i: Int, n: Int, of: Int): Boolean = (0 until n).any { floor(it * of / n.toFloat() + 0.5f).toInt() % of == i }
    }
}

/** Eleven uneven cut-outs, moved by hand like stop motion. */
internal class PaperPetals : ShutterArt() {
    private val angles = FloatArray(COUNT) { it / COUNT.toFloat() * TAU + (hash(it.toDouble()) - 0.5f) * 0.16f }
    private val skew = FloatArray(COUNT) { (hash(it.toDouble()) - 0.5f) * 5 }

    /** How rough the scissors were: three versions, petals, two sides, points. */
    private val rough = Array(3) { f ->
        Array(COUNT) { i ->
            FloatArray(POINTS * 2) { k ->
                val j = k % POINTS
                (if (k < POINTS) hash(i * 31.0 + j + f * 0.37) else hash(i * 57.0 + j + f * 0.53)) - 0.5f
            }
        }
    }
    private val widen = FloatArray(POINTS) { (it / (POINTS - 1f)).pow(0.8f) }
    private val xs = FloatArray(POINTS * 2)
    private val ys = FloatArray(POINTS * 2)

    override fun DrawScope.paint(s: ShutterState) {
        val shot = ease(s.snap)
        val f = floor(s.t * 7).toInt()
        val noise = rough[Math.floorMod(f, 3)]
        val lights = s.lock * s.aim * 12
        val even = maxOf(s.lock * s.aim, shot)
        val towards = atan2(s.dx, -s.dy)
        for (i in 0 until COUNT) {
            val a0 = mix(angles[i], i / COUNT.toFloat() * TAU, even)
            val run = maxOf(0f, cos(a0 - s.t * 6)).let { it * it }
            val near = maxOf(0f, cos(a0 - towards))
            val hit = if (isHit(i, s.n, COUNT)) 1f else 0f
            var long = LENGTHS[i] + sin(f * 0.55f + i * 2.1f) * 1.6f
            long = mix(long, 24 + 20 * run, s.look)
            long = mix(long, mix(27 + 17 * near * near, 43f, s.aim), s.lock)
            // The frames found: that many long yellow petals, evenly spread.
            long = mix(long, if (hit > 0f) 44f else 25f, s.found)
            long = mix(long, 43f, shot) - s.press * 3
            val inner = mix(mix(13f, 15 + s.press * 2, s.press), 1f, shot)
            val wide = mix(mix(WIDTHS[i], 8.2f, even), 13.2f, shot)
            val twist = shot * 0.95f
            val jitter = (1 - shot * 0.8f) * 1.15f * 2
            for (k in 0 until POINTS * 2) {
                val right = k >= POINTS
                val j = if (right) POINTS * 2 - 1 - k else k
                val q = j / (POINTS - 1f)
                val half = mix(1.5f, wide, widen[j])
                val x = (if (right) half else -half) + noise[i][if (right) POINTS + j else j] * jitter
                val y = mix(inner, (if (right) long + skew[i] * (1 - even) else long) - 1, q)
                val b = a0 + twist * (1 - y / 46) + x / maxOf(9f, y) * shot * 0.35f
                val px = cos(b) * x + sin(b) * y
                val py = sin(b) * x - cos(b) * y
                val d = hypot(px, py)
                val m = if (d > 45) 45 / d else 1f
                xs[k] = px * m
                ys[k] = py * m
            }
            smooth()
            drawPath(path, lit(maxOf(s.found * hit, share(lights - i) * s.lock)))
        }
    }

    private fun smooth() {
        val n = xs.size
        path.rewind()
        path.moveTo((xs[n - 1] + xs[0]) / 2, (ys[n - 1] + ys[0]) / 2)
        for (i in 0 until n) {
            val next = (i + 1) % n
            path.quadraticTo(xs[i], ys[i], (xs[i] + xs[next]) / 2, (ys[i] + ys[next]) / 2)
        }
        path.close()
    }

    private companion object {
        const val COUNT = 11
        const val POINTS = 7
        val LENGTHS = floatArrayOf(43f, 34f, 42f, 32f, 44f, 35f, 41f, 33f, 43f, 36f, 39f)
        val WIDTHS = floatArrayOf(6.2f, 6.8f, 7.4f, 5.6f, 7.6f, 6f, 7.8f, 5.8f, 7f, 6.4f, 7.2f)
    }
}

/** One grid of dots that can be a lit ball, a turning globe, a number or a full disc. */
internal class DotPlanet : ShutterArt() {
    override fun DrawScope.paint(s: ShutterState) {
        val shot = ease(s.snap)
        val look = ease(s.look)
        val found = ease(s.found)
        val hx = mix(cos(s.t * 0.7f) * 13, s.dx * 26, s.lock)
        val hy = mix(sin(s.t * 0.7f) * 13, s.dy * 26, s.lock)
        for (gy in -4..4) for (gx in -4..4) {
            if (gx * gx + gy * gy > 18) continue
            val x = gx * GAP
            val y = gy * GAP
            val d = hypot(x, y)
            val q = hypot(x - hx, y - hy)
            // A soft light on a ball.
            var r = mix(6.3f, 1.3f, ease(q / 50))
            if (look > 0f) {
                // Land and sea go round.
                val la = asin(share(abs(y) / 46) * sign(y))
                val lo = asin((x / sqrt(46 * 46 - y * y)).coerceIn(-1f, 1f))
                r = mix(r, if (land(lo + s.t * 2.2f, la) > 0.1f) 4.7f else 1.2f, look)
            }
            var yellow = s.lock * share((mix(8f, 58f, s.aim) - q) / 8)
            r = mix(r, maxOf(r, mix(r, 6.9f, s.aim * s.aim)), s.lock)
            val on = isLit(s.n, gx, gy)
            r = mix(r, if (on) 5.1f else 1f, found)
            if (on) yellow = maxOf(yellow, s.found)
            r *= 1 - s.press * 0.28f
            r = mix(r, 7.2f, shot)
            if (s.wave >= 0f) {
                val z = (d - s.wave * 64) / 8
                r *= 1 - 0.85f * exp(-z * z) * (1 - shot)
            }
            r = minOf(r, EDGE - d + 0.6f)
            if (r >= 0.15f) drawCircle(lit(if (yellow > 0.5f) 1f else 0f), r, Offset(x, y))
        }
    }

    /** Is the dot at [x], [y] part of the number [n], read upright by someone who holds the phone turned? */
    private fun isLit(n: Int, x: Int, y: Int): Boolean {
        val digit = DIGITS.getOrNull(n - 1) ?: return false
        var gx = x
        var gy = y
        repeat(Math.floorMod(turns, 4)) {
            val old = gx
            gx = -gy
            gy = old
        }
        return abs(gx) <= 1 && abs(gy) <= 2 && digit[(gy + 2) * 3 + gx + 1] == '1'
    }

    private fun land(lo: Float, la: Float) = sin(lo * 2 + la * 1.3f) + 0.8f * sin(lo * 3 - la * 2.6f + 1.2f) + 0.5f * sin(lo + la * 4 + 0.4f)

    private companion object {
        const val GAP = 9.6f
        val DIGITS = listOf("010110010010111", "111001111100111", "111001111001111", "101101111001001", "111100111001111", "111100111101111")
    }
}

/** One closed pen line: a tangle that comes undone into a clean circle as the box gets closer. */
internal class LivingLine : ShutterArt() {
    private val xs = FloatArray(COUNT)
    private val ys = FloatArray(COUNT)

    override fun DrawScope.paint(s: ShutterState) {
        val shot = ease(s.snap)
        val calm = maxOf(s.lock * ease(s.aim), shot)
        val sp = s.t * 0.5f
        val n = maxOf(1, s.n)
        val near = atan2(s.dx, -s.dy)
        val found = ease(s.found)
        for (i in 0 until COUNT) {
            val u = i / COUNT.toFloat() * TAU
            val a = (1 - calm) * (1 + 0.12f * sin(u * 2 + s.t * 1.3f))
            val ph = 6 * u + 0.7f * sin(u * 2 + sp * 1.1f)
            var th = u + 0.21f * a * sin(2 * ph) + 0.13f * a * sin(3 * u + sp * 1.7f)
            var r = mix(27f, 37f, calm) + 13 * a * cos(ph) * (1 + 0.25f * sin(u + sp * 1.6f)) + 2.6f * a * sin(4 * u - sp * 2.2f)
            r += s.lock * (1 - calm) * (5 * maxOf(0f, cos(th - near)) - 3)
            th += s.look * s.t * 1.6f
            var x = sin(th) * r
            var y = -cos(th) * r
            if (found > 0f) {
                // The frames found: that many loops.
                val lr = if (n == 1) 26f else 23 + 19 * cos(n * u)
                val lt = if (n == 1) u else u + 0.34f * sin(n * u)
                x = mix(x, sin(lt) * lr, found)
                y = mix(y, -cos(lt) * lr, found)
            }
            val k = mix(1f, 0.52f, shot) * (1 - s.press * 0.1f)
            x *= k
            y *= k
            val d = hypot(x, y)
            val m = if (d > 43.5f) 43.5f / d else 1f
            xs[i] = x * m
            ys[i] = y * m
        }
        val head = s.t * 0.42f % 1
        for (i in 0 until COUNT) {
            val next = (i + 1) % COUNT
            val u = i / COUNT.toFloat()
            var w = mix(3.1f + 1.3f * sin(u * TAU * 3 + 1) + 0.5f * sin(u * TAU * 8), 5f, maxOf(calm, s.found * 0.5f))
            w = mix(w, 39f, shot)
            val tail = (head - u + 1) % 1
            var yellow = maxOf(s.found, s.lock * share((s.aim * 1.05f - u) * 40))
            if (tail < TAIL) {
                yellow = maxOf(yellow, s.look * (1 - s.found))
                w += s.look * (1 - tail / TAIL) * 2.6f
            }
            drawLine(lit(yellow), Offset(xs[i], ys[i]), Offset(xs[next], ys[next]), w, StrokeCap.Round)
        }
        if (s.wave in 0f..<1f && shot < 0.5f) arc(lit(0f).copy(alpha = (1 - s.wave) * 0.9f), mix(20f, 44f, ease(s.wave)), 2.5f)
    }

    private companion object {
        const val COUNT = 210
        const val TAIL = 0.22f
    }
}

/** A folded flower that becomes a twisted wheel, a flower with lit petals, or a solid ring. */
internal class ShapeShifter : ShutterArt() {
    override fun DrawScope.paint(s: ShutterState) {
        val shot = ease(s.snap)
        val look = ease(s.look) * (1 - shot)
        val twist = s.lock * (1 - ease(s.aim)) * (1 - shot)
        val fan = maxOf(look, twist)
        val breathe = sin(s.t * 1.6f) * 0.5f + 0.5f
        val open = mix(mix(0.86f + 0.1f * breathe, 1f, s.found), 1f, s.lock) * (1 - s.press * 0.1f)
        val spin = (s.t * 0.14f + look * s.t * 3.2f) * (1 - s.found) * (1 - s.lock) * (1 - shot)
        val lean = s.lock * (1 - s.aim)
        val ink = (1 - fan) * (1 - shot)
        withTransform({
            translate(s.dx * 5 * lean, s.dy * 5 * lean)
            scale(1 - lean * 0.1f, 1 - lean * 0.1f, Offset.Zero)
        }) {
            val outer = mix(mix(11.4f * open, 2.7f, fan), 9.5f, shot)
            val far = mix(mix(32.5f * open, 41.5f, fan), 33.5f, shot)
            val inner = mix(mix(3.4f, 0.9f, fan), 9f, shot)
            val close = mix(mix(9f, 21f, fan), 26f, shot)
            for (i in 0 until 24) {
                val g = i / 3
                val a = mix(g / 8f * TAU, i / 24f * TAU, maxOf(fan, shot)) + spin
                drop(a, close, inner, far, outer, fan * mix(0.55f, 0.95f, twist))
                drawPath(path, lit(s.lock * share((s.aim * 9 - g) * 3)))
            }
            if (ink > 0.02f) {
                for (g in 0 until 8) {
                    drop(g / 8f * TAU + spin, mix(20f, 10f, ink), 1.3f * ink, 32.5f * open, 7.7f * ink * open, 0f)
                    drawPath(path, if (s.found > 0.4f && isHit(g, s.n, 8)) Hand.Yellow else Hand.Night)
                }
                val heart = lit(s.lock * share((s.aim - 0.9f) * 12))
                for (g in 0 until 4) {
                    drop(g / 4f * TAU + TAU / 16 - spin * 2, 1f, 2.4f * ink, mix(6f, 15 + 1.5f * breathe, ink), 5 * ink, 0f)
                    drawPath(path, heart)
                }
            }
            if (s.wave in 0f..<1f && shot < 0.95f) for (k in 0 until 3) {
                arc(Hand.Night.copy(alpha = 1 - s.wave), 19 + k * 8 + s.wave * 5, 2.4f * (1 - s.wave))
            }
        }
    }

    /** A petal: a small circle near the middle and a big one further out, joined. */
    private fun drop(a: Float, r0: Float, w0: Float, r1: Float, w1: Float, twist: Float) {
        path.rewind()
        if (w1 < 0.15f) return
        val x0 = sin(a + twist) * r0
        val y0 = -cos(a + twist) * r0
        val x1 = sin(a) * r1
        val y1 = -cos(a) * r1
        val apart = hypot(x1 - x0, y1 - y0)
        if (apart <= abs(w1 - w0) + 0.01f) {
            path.addOval(Rect(Offset(x1, y1), w1))
            return
        }
        val g = atan2(y1 - y0, x1 - x0) * DEGREES
        val h = acos((w0 - w1) / apart) * DEGREES
        path.arcTo(Rect(Offset(x1, y1), w1), g + h, -2 * h, true)
        path.arcTo(Rect(Offset(x0, y0), w0), g - h, 2 * h - 360, false)
        path.close()
    }

    private companion object {
        const val DEGREES = (180 / PI).toFloat()
    }
}
