package app.sightline.feature_camera

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.foundation.shape.GenericShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.sightline.core_ui.hand.Hand
import app.sightline.core_ui.hand.HandText
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.log2
import kotlin.math.pow
import kotlin.math.sin
import kotlinx.coroutines.launch

/** What a finger can do on the half circle. */
internal interface ZoomTouch {
    /** A finger starts to slide, or lets go again. */
    fun sliding(on: Boolean)

    fun zoom(to: Float)
}

/** Above the numbers there is this much of the arc's own place. */
internal val ARC_ABOVE = 34.dp

/**
 * The zoom as a half circle around the shutter, like a rainbow. Slide right to come closer and left
 * to go wider, tap a number to jump there, tap the top for 1x. Its bottom edge lies on the middle of
 * the shutter, and nothing within [CLEAR] of that middle is touched, so the shutter never zooms.
 */
@Composable
internal fun RainbowZoom(zoom: ZoomNow, radius: Dp, touch: ZoomTouch, modifier: Modifier = Modifier, turns: Int = 0) {
    val arc = remember(zoom.min, zoom.max, radius) { ZoomArc(zoom.min, zoom.max, radius.value) }
    val current by rememberUpdatedState(zoom)
    val hand by rememberUpdatedState(touch)
    val text = rememberTextMeasurer()
    val scope = rememberCoroutineScope()

    var slide by remember { mutableStateOf<ZoomArc.Slide?>(null) }
    var angle by remember { mutableFloatStateOf(0f) }
    // After a slide or a jump the number glides back to the top and the others turn with it.
    val glide = remember { Animatable(1f) }
    var glideFrom by remember { mutableStateOf(1f to 0f) }

    fun settle(top: Float, from: Float) {
        glideFrom = top to from
        scope.launch {
            glide.snapTo(0f)
            glide.animateTo(1f, tween(260))
        }
    }

    fun jump(to: Float) {
        val before = current.now
        if (ZoomSteps.same(before, to)) return
        hand.zoom(to)
        settle(before, arc.angleOf(to, before))
    }

    Box(modifier) {
        val sliding = slide
        Canvas(Modifier.fillMaxSize()) {
            val top = sliding?.from ?: zoom.now
            val mix = if (sliding == null) glide.value else 1f
            val at = if (sliding != null) angle else glideFrom.second * (1f - mix)
            val places = arc.marks.map { mark ->
                val to = arc.angleOf(mark, top)
                mark to if (mix < 1f) arc.angleOf(mark, glideFrom.first).let { it + (to - it) * mix } else to
            }
            drawArc(radius.toPx(), places, at, zoom.label, sliding != null, arc.leftOf(top) > 0f, arc.rightOf(top) > 0f, turns, text)
        }
        Box(
            Modifier
                .fillMaxSize()
                .clip(Dome)
                .testTag(SightlineTestTags.ZOOM)
                .semantics {
                    contentDescription = "Zoom, now ${current.label}"
                    // The words above say it already; without this it would be read as a percentage too.
                    stateDescription = ""
                    val doubles = log2(zoom.max / zoom.min).coerceAtLeast(0.01f)
                    progressBarRangeInfo = ProgressBarRangeInfo(log2(zoom.now / zoom.min).coerceIn(0f, doubles), 0f..doubles)
                    setProgress { to -> hand.zoom((current.min * 2f.pow(to)).coerceIn(current.min, current.max)); true }
                    onClick("Jump to 1× or 2×") { jump(ZoomSteps.tapped(current.now, current.max)); true }
                    fun step(by: Float): Boolean {
                        jump((current.now * by).coerceIn(current.min, current.max))
                        return true
                    }
                    customActions = listOf(
                        CustomAccessibilityAction("Zoom in") { step(1.414f) },
                        CustomAccessibilityAction("Zoom out") { step(1 / 1.414f) },
                    )
                }
                .pointerInput(arc) {
                    awaitEachGesture {
                        val down = awaitFirstDown()
                        down.consume()
                        fun seen(at: Offset) = Offset((at.x - size.width / 2f) / density, (at.y - size.height) / density)
                        val start = seen(down.position)
                        if (start.getDistance() < CLEAR.value) {
                            // Just beside the shutter: most likely meant for it, so neither the zoom nor the picture gets it.
                            do { val event = awaitPointerEvent().also { all -> all.changes.forEach { it.consume() } } } while (event.changes.any { it.pressed })
                            return@awaitEachGesture
                        }
                        var last = start
                        var moving: ZoomArc.Slide? = null
                        try {
                            while (true) {
                                val finger = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                                val here = seen(finger.position)
                                if (!finger.pressed) {
                                    if (moving == null) arc.tapped(ZoomArc.angleAt(start), current.now)?.let(::jump)
                                    break
                                }
                                finger.consume()
                                if (moving == null) {
                                    if ((here - start).getDistance() < SLOP) continue
                                    moving = arc.Slide(current.now.coerceIn(current.min, current.max))
                                    hand.sliding(true)
                                }
                                val before = moving.zoom
                                val to = moving.move(last, here)
                                last = here
                                angle = moving.angle
                                slide = moving
                                if (to != before) hand.zoom(to)
                            }
                        } finally {
                            if (moving != null) {
                                hand.sliding(false)
                                slide = null
                                settle(moving.from, angle)
                            }
                        }
                    }
                },
        )
        // The finger hides the arc, so the number shows large above it.
        if (sliding != null) {
            Box(Modifier.align(Alignment.TopCenter).offset(y = (-72).dp).wrapContentSize(unbounded = true)) {
                HandText(zoom.label, 64.dp, Modifier.turnedFor(turns), color = Hand.Yellow)
            }
        }
    }
}

/** Closer to the middle of the shutter than this, nothing zooms. */
private val CLEAR = 52.dp
private const val SLOP = 6f

/** The part of the place that answers: round like the arc; outside it the picture gets the touch. */
private val Dome = GenericShape { size, _ -> addOval(Rect(Offset(size.width / 2, size.height), size.height)) }

private fun DrawScope.drawArc(
    radius: Float,
    marks: List<Pair<Float, Float>>,
    at: Float,
    label: String,
    sliding: Boolean,
    left: Boolean,
    right: Boolean,
    turns: Int,
    text: TextMeasurer,
) {
    val middle = Offset(size.width / 2, size.height)
    fun point(angle: Float, r: Float = radius) = middle + Offset(sin(angle) * r, -cos(angle) * r)

    /** A slightly wobbly pen line, with the same wobble every time. */
    fun line(from: Float, to: Float, color: Color, width: Dp, alpha: Float) {
        val steps = ceil((to - from) / 0.09f).toInt().coerceAtLeast(2)
        val path = Path()
        for (i in 0..steps) {
            val a = from + (to - from) * i / steps
            val p = point(a, radius + (sin(a * 3.1f + 0.6f) * 1.3f + sin(a * 7.3f) * 0.5f).dp.toPx())
            if (i == 0) path.moveTo(p.x, p.y) else path.lineTo(p.x, p.y)
        }
        drawPath(path, Color.Black, 0.45f * alpha, Stroke((width + 3.dp).toPx(), cap = StrokeCap.Round))
        drawPath(path, color, alpha, Stroke(width.toPx(), cap = StrokeCap.Round))
    }

    val deg = ZoomArc.DEGREE
    val long = label.length > 2
    val apart = if (sliding) 13 else if (long) 24 else 17
    val numbers = marks.filter { (_, a) -> abs(a - at) > apart * deg && abs(a) <= END }
    val gap = (if (sliding) 15 else if (turns % 2 != 0) 17 else if (long) 25 else 17).dp.toPx() / radius
    val holes = (numbers.map { (_, a) -> a - 9 * deg to a + 9 * deg } + (at - gap to at + gap)).sortedBy { it.first }

    fun pieces(from: Float, to: Float, color: Color, width: Dp, alpha: Float) {
        var x = from
        for ((start, end) in holes) {
            if (start - x > 5 * deg && x < to) line(x, minOf(start, to), color, width, alpha)
            x = maxOf(x, end)
        }
        if (to - x > 5 * deg) line(x, to, color, width, alpha)
    }
    pieces(-END, 0f, Hand.White, 3.5.dp, if (left) 0.95f else 0.28f)
    pieces(0f, END, Hand.White, 3.5.dp, if (right) 0.95f else 0.28f)
    if (sliding && abs(at) > gap) pieces(minOf(0f, at), maxOf(0f, at), Hand.Yellow, 5.dp, 1f)

    fun write(word: String, place: Offset, tall: Dp, color: Color) {
        val laid = text.measure(
            word,
            TextStyle(color = color, fontFamily = Hand.Font, fontSize = tall.toSp(), shadow = Shadow(Color.Black.copy(alpha = 0.7f), Offset.Zero, 8f)),
        )
        rotate(-90f * turns, place) { drawText(laid, topLeft = place - Offset(laid.size.width / 2f, laid.size.height / 2f)) }
    }
    for ((mark, a) in numbers) write(ZoomSteps.short(mark), point(a), 25.dp, Hand.White)
    if (sliding) {
        drawCircle(Color.Black.copy(alpha = 0.5f), 12.5.dp.toPx(), point(at))
        drawCircle(Hand.Yellow, 10.dp.toPx(), point(at))
    } else {
        write(label, point(at), 36.dp, Hand.Yellow)
    }
}

private const val END = 82 * ZoomArc.DEGREE
