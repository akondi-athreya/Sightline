package app.sightline.feature_camera

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.dp
import app.sightline.coach.detect.DetectRect
import app.sightline.core_ui.components.drawGuideLine
import app.sightline.core_ui.theme.SightlineColors
import kotlin.math.abs
import kotlin.math.atan2

/** Grid lines must read as an aid, never as content: thin, and dimmer than anything in the frame. */
private val GridStrokeWidth = 0.5.dp

/** Half a degree either side of level is where the eye stops noticing; 1.5 matches the spec. */
private const val LevelToleranceDegrees = 1.5f

/** The level is clamped so a phone held at 45 degrees does not throw the bar off the screen. */
private const val LevelMaxTiltDegrees = 25f

private val LevelBarWidth = 180.dp
private val LevelBarHeight = 24.dp
private val LevelStrokeWidth = 2.dp
private val LevelCentreGap = 28.dp
private val LevelEndTickHeight = 10.dp
private val LevelCentreMarkWidth = 2.dp
private val LevelCentreMarkHeight = 10.dp

/**
 * The target bracket's stroke, in dp.
 *
 * 1.5 dp is the spec's guide core: thin enough that it reads as a corner rather
 * than as a box drawn on the picture, heavy enough that the halo below it has
 * something to sit behind.
 */
private val BracketCoreWidth = 1.5.dp

/** Long enough to read as a frame corner, short enough not to box the subject in. */
private val BracketArmLength = 14.dp

/** Brackets appear with a 240 ms scale-and-fade, per the spec's motion table. */
private const val BracketAppearMs = 240

/** Alignment pulls the bracket in by 4 dp, over 160 ms, per the spec's motion table. */
private val BracketArmedInset = 4.dp
private const val BracketArmedMs = 160

/** The bracket arrives at 1.06x and settles at 1.00x: it drops into place, never springs. */
private const val BracketStartScale = 1.06f

/** The spec's emphasized.decelerate: fast in, slow out, no overshoot. */
private val EmphasizedDecelerate = CubicBezierEasing(0.05f, 0.7f, 0.1f, 1.0f)

/**
 * Everything drawn on top of the preview, inside the photo frame.
 *
 * Four layers, bottom to top: the rule-of-thirds grid (opt-in), the horizon
 * level (opt-in), and the coach's target bracket. Each is pure decoration, so
 * every canvas is wrapped in [clearAndSetSemantics] - TalkBack must not stop on
 * a grid line, and the level's continuous value would be an unusable
 * announcement. The caption is NOT here: it lives in the hint row in the black
 * dead space below the photo, because the spec forbids chrome over the frame.
 *
 * ## The bracket, and why it is drawn twice
 *
 * The target is accent yellow, and yellow is an identity colour rather than a
 * legible one: at 1.41:1 against a blown white sky it is invisible on its own.
 * Every arm is therefore drawn through [drawGuideLine], which lays a 55% black
 * halo first and the core on top at a smaller width. Core-against-halo never
 * drops below 4.7:1 on any background, so the corner is perceivable on a white
 * sky (the halo does the work) and in a dark room (the core does).
 *
 * The bracket geometry - four corner arms rather than a filled or outlined
 * rectangle - is the same shape `GuidanceOverlay` draws for the subject box:
 * an outline would compete with the subject's own edges, and a filled box would
 * hide the thing the user is trying to frame. That helper is private to
 * `GuidanceOverlay`, so the eight lines are restated here against
 * [drawGuideLine]; the shared visual language is the halo, and it is shared
 * rather than copied.
 *
 * @param gridVisible draws the rule-of-thirds grid.
 * @param levelVisible draws the horizon level. Off at rest: it sits over the
 *   middle of the photo, which the spec allows only while the user is being
 *   coached.
 * @param targetRect the coach's target, in normalised screen coordinates, or
 *   null when no guidance is running. It has already been rotated, mirrored,
 *   clamped into `0..1` and checked for a positive area by
 *   `AnalysisBridge.projectToScreen`, which reports a target it cannot draw as
 *   null rather than as an empty rect - so this composable has no silent
 *   "nothing to draw" path of its own. A non-null rect is always drawn.
 * @param armed true when the framing is aligned: the bracket tightens by 4 dp.
 */
@Composable
fun ViewfinderOverlay(
    modifier: Modifier = Modifier,
    gridVisible: Boolean = false,
    levelVisible: Boolean = false,
    targetRect: DetectRect? = null,
    armed: Boolean = false,
) {
    Box(modifier = modifier) {
        if (gridVisible) {
            RuleOfThirdsGrid(modifier = Modifier.fillMaxSize())
        }
        if (levelVisible) {
            HorizonLevel(modifier = Modifier.align(Alignment.Center))
        }
        TargetBracket(
            targetRect = targetRect,
            armed = armed,
            modifier = Modifier.fillMaxSize(),
        )
    }
}

/**
 * The coach's target: four accent corner arms, haloed.
 *
 * The appear animation is driven by the presence of a rect rather than by a
 * stored flag, so a target that changes (a re-scan) fades in at the new place
 * instead of sliding from the old one - a slide would claim the app had moved
 * the subject, which it has not.
 */
@Composable
private fun TargetBracket(
    targetRect: DetectRect?,
    armed: Boolean,
    modifier: Modifier = Modifier,
) {
    val appear by animateFloatAsState(
        targetValue = if (targetRect != null) 1f else 0f,
        animationSpec = tween(durationMillis = BracketAppearMs, easing = EmphasizedDecelerate),
        label = "bracketAppear",
    )
    val inset by animateDpAsState(
        targetValue = if (armed) BracketArmedInset else 0.dp,
        animationSpec = tween(durationMillis = BracketArmedMs, easing = EmphasizedDecelerate),
        label = "bracketArmedInset",
    )

    if (targetRect == null || appear <= 0f) return

    Canvas(modifier = modifier.clearAndSetSemantics { }) {
        drawTargetBrackets(
            rect = targetRect,
            appear = appear,
            insetPx = inset.toPx(),
        )
    }
}

/**
 * Draws four corner arms around [rect], clamped to the canvas and haloed.
 *
 * Clamping matters because a subject can legitimately be half outside the frame
 * - the solver answers that with "pan left", not with an error - and an
 * unclamped arm would be drawn off the surface. Each arm is also shortened so
 * that two arms on a very small box cannot overlap into what reads as a solid
 * outline.
 *
 * WHY the inset is clamped to a quarter of the box instead of being subtracted
 * outright: the armed state pulls the bracket in by 4 dp a side, and a target
 * can be smaller than 8 dp on screen - a face at the far end of a room, or a
 * crop of a distant subject. Subtracting a fixed inset turned such a box inside
 * out, the guard below returned, and a target that genuinely existed drew
 * nothing at all. A quarter of the box is the most the alignment animation may
 * eat, so the box always survives its own tightening.
 *
 * @param appear 0..1, used for both the fade and the 1.06 -> 1.00 settle.
 * @param insetPx how far the bracket is pulled in towards its centre, before the
 *   clamp that keeps the box from collapsing.
 */
private fun DrawScope.drawTargetBrackets(
    rect: DetectRect,
    appear: Float,
    insetPx: Float,
) {
    val outerLeft = rect.left.coerceIn(0f, 1f) * size.width
    val outerRight = rect.right.coerceIn(0f, 1f) * size.width
    val outerTop = rect.top.coerceIn(0f, 1f) * size.height
    val outerBottom = rect.bottom.coerceIn(0f, 1f) * size.height
    if (outerRight <= outerLeft || outerBottom <= outerTop) return

    val maxInset = minOf((outerRight - outerLeft) / 4f, (outerBottom - outerTop) / 4f)
    val inset = insetPx.coerceIn(0f, maxInset)

    val left = outerLeft + inset
    val right = outerRight - inset
    val top = outerTop + inset
    val bottom = outerBottom - inset
    if (right <= left || bottom <= top) return

    val centreX = (left + right) / 2f
    val centreY = (top + bottom) / 2f
    val scale = BracketStartScale - (BracketStartScale - 1f) * appear
    fun x(value: Float): Float = centreX + (value - centreX) * scale
    fun y(value: Float): Float = centreY + (value - centreY) * scale

    val leftPx = x(left)
    val rightPx = x(right)
    val topPx = y(top)
    val bottomPx = y(bottom)

    val arm = minOf(BracketArmLength.toPx(), (rightPx - leftPx) / 2f, (bottomPx - topPx) / 2f)
    if (arm <= 0f) return

    val core = SightlineColors.Accent.copy(alpha = SightlineColors.Accent.alpha * appear)
    val strokePx = BracketCoreWidth.toPx()

    // Top-left.
    drawGuideLine(Offset(leftPx, topPx), Offset(leftPx + arm, topPx), core, strokePx)
    drawGuideLine(Offset(leftPx, topPx), Offset(leftPx, topPx + arm), core, strokePx)
    // Top-right.
    drawGuideLine(Offset(rightPx, topPx), Offset(rightPx - arm, topPx), core, strokePx)
    drawGuideLine(Offset(rightPx, topPx), Offset(rightPx, topPx + arm), core, strokePx)
    // Bottom-left.
    drawGuideLine(Offset(leftPx, bottomPx), Offset(leftPx + arm, bottomPx), core, strokePx)
    drawGuideLine(Offset(leftPx, bottomPx), Offset(leftPx, bottomPx - arm), core, strokePx)
    // Bottom-right.
    drawGuideLine(Offset(rightPx, bottomPx), Offset(rightPx - arm, bottomPx), core, strokePx)
    drawGuideLine(Offset(rightPx, bottomPx), Offset(rightPx, bottomPx - arm), core, strokePx)
}

/**
 * Rule-of-thirds grid: two vertical and two horizontal hairlines at the thirds.
 *
 * Drawn across the whole photo frame, because the thirds are a property of the
 * image the sensor captures, not of the visible viewport.
 */
@Composable
private fun RuleOfThirdsGrid(modifier: Modifier = Modifier) {
    Canvas(modifier = modifier.clearAndSetSemantics { }) {
        val stroke = GridStrokeWidth.toPx()
        for (index in 1..2) {
            val x = size.width * index / 3f
            drawLine(
                color = SightlineColors.Hairline,
                start = Offset(x, 0f),
                end = Offset(x, size.height),
                strokeWidth = stroke,
            )
            val y = size.height * index / 3f
            drawLine(
                color = SightlineColors.Hairline,
                start = Offset(0f, y),
                end = Offset(size.width, y),
                strokeWidth = stroke,
            )
        }
    }
}

/**
 * Horizon level.
 *
 * The bar rotates with the phone's roll and turns to the accent when it is
 * within [LevelToleranceDegrees] of flat. A fixed centre mark stays upright so
 * there is always a reference to compare against.
 */
@Composable
private fun HorizonLevel(modifier: Modifier = Modifier) {
    val measuredRoll = rememberGravityRollDegrees()
    if (measuredRoll != null) {
        // Bound to a plain non-null val: the value below is read inside a graphicsLayer lambda, and
        // a nullable smart cast would not survive that closure.
        val rollDegrees: Float = measuredRoll
        val isLevel = abs(rollDegrees) <= LevelToleranceDegrees
        val barColor = if (isLevel) SightlineColors.Accent else SightlineColors.OnChrome
        Box(
            modifier = modifier
                .width(LevelBarWidth)
                .height(LevelBarHeight),
            contentAlignment = Alignment.Center,
        ) {
            Canvas(
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer {
                        rotationZ = rollDegrees.coerceIn(-LevelMaxTiltDegrees, LevelMaxTiltDegrees)
                    }
                    .clearAndSetSemantics { },
            ) {
                val centreX = size.width / 2f
                val y = size.height / 2f
                val stroke = LevelStrokeWidth.toPx()
                val halfGap = LevelCentreGap.toPx() / 2f
                val halfTick = LevelEndTickHeight.toPx() / 2f

                // Two bars either side of the centre mark, so the mark stays readable.
                drawLine(
                    color = barColor,
                    start = Offset(0f, y),
                    end = Offset(centreX - halfGap, y),
                    strokeWidth = stroke,
                    cap = StrokeCap.Round,
                )
                drawLine(
                    color = barColor,
                    start = Offset(centreX + halfGap, y),
                    end = Offset(size.width, y),
                    strokeWidth = stroke,
                    cap = StrokeCap.Round,
                )
                // End ticks make the roll visible even when the bar is close to level.
                drawLine(
                    color = barColor,
                    start = Offset(0f, y - halfTick),
                    end = Offset(0f, y + halfTick),
                    strokeWidth = stroke,
                    cap = StrokeCap.Round,
                )
                drawLine(
                    color = barColor,
                    start = Offset(size.width, y - halfTick),
                    end = Offset(size.width, y + halfTick),
                    strokeWidth = stroke,
                    cap = StrokeCap.Round,
                )
            }
            Canvas(
                modifier = Modifier
                    .width(LevelCentreMarkWidth)
                    .height(LevelCentreMarkHeight)
                    .clearAndSetSemantics { },
            ) {
                drawLine(
                    color = SightlineColors.OnChrome,
                    start = Offset(size.width / 2f, 0f),
                    end = Offset(size.width / 2f, size.height),
                    strokeWidth = 1.5.dp.toPx(),
                    cap = StrokeCap.Round,
                )
            }
        }
    }
}

/**
 * Current roll of the device in degrees, or null when it cannot be measured.
 *
 * Uses [Sensor.TYPE_GRAVITY] rather than the accelerometer: gravity is already fused and low-pass
 * filtered by the platform, so the bar does not jitter with hand shake, and it costs no extra work.
 *
 * The maths: in the device frame X points right, Y points up the screen and Z out of the screen.
 * A phone held perfectly upright in portrait reads gravity as almost all Y, so
 * `atan2(x, y)` is 0. Rolling the phone tips gravity from Y toward X, and `atan2(x, y)` grows with
 * that tilt, in degrees. Positive means the top of the phone went to the right. Because level is
 * symmetric, the indicator only compares the absolute value.
 *
 * The listener is registered in a DisposableEffect and unregistered in onDispose: a leaked sensor
 * registration keeps the sensor awake and burns battery long after the viewfinder is gone. When the
 * device has no gravity sensor the state stays null and the indicator is not drawn at all, rather
 * than showing a confident but invented reading.
 */
@Composable
private fun rememberGravityRollDegrees(): Float? {
    val context = LocalContext.current
    val sensorManager = remember(context) {
        context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
    }
    val gravitySensor = remember(sensorManager) {
        sensorManager?.getDefaultSensor(Sensor.TYPE_GRAVITY)
    }
    var rollDegrees by remember { mutableStateOf<Float?>(null) }

    DisposableEffect(sensorManager, gravitySensor) {
        // Local aliases so the null check below produces non-null values for the whole block
        // without relying on smart casts of values captured from the enclosing function.
        val manager = sensorManager
        val sensor = gravitySensor
        if (manager == null || sensor == null) {
            rollDegrees = null
            return@DisposableEffect onDispose { rollDegrees = null }
        }

        val listener = object : SensorEventListener {
            override fun onSensorChanged(event: SensorEvent) {
                val values = event.values
                if (values.size < 3) return
                val x = values[0].toDouble()
                val y = values[1].toDouble()
                if (x == 0.0 && y == 0.0) return
                rollDegrees = Math.toDegrees(atan2(x, y)).toFloat()
            }

            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {
                // Accuracy changes are irrelevant to a level reading; nothing to do.
            }
        }

        val registered = manager.registerListener(
            listener,
            sensor,
            SensorManager.SENSOR_DELAY_GAME,
        )
        onDispose {
            if (registered) {
                manager.unregisterListener(listener)
            }
            rollDegrees = null
        }
    }

    return rollDegrees
}

/**
 * Four L-shaped corner brackets filling the current canvas.
 *
 * Retained from the full-bleed layout for any surface that still wants a "frame
 * waiting for something" affordance; the viewfinder itself no longer draws it,
 * because the photo frame's own edges now say where the picture is and a second
 * set of corners over the image would be chrome on the photo.
 */
internal fun DrawScope.drawCornerBrackets(
    color: Color,
    armLength: Float,
    strokeWidth: Float,
) {
    val width = size.width
    val height = size.height
    val cap = StrokeCap.Round

    drawLine(color, Offset(0f, 0f), Offset(armLength, 0f), strokeWidth, cap)
    drawLine(color, Offset(0f, 0f), Offset(0f, armLength), strokeWidth, cap)

    drawLine(color, Offset(width, 0f), Offset(width - armLength, 0f), strokeWidth, cap)
    drawLine(color, Offset(width, 0f), Offset(width, armLength), strokeWidth, cap)

    drawLine(color, Offset(0f, height), Offset(armLength, height), strokeWidth, cap)
    drawLine(color, Offset(0f, height), Offset(0f, height - armLength), strokeWidth, cap)

    drawLine(color, Offset(width, height), Offset(width - armLength, height), strokeWidth, cap)
    drawLine(color, Offset(width, height), Offset(width, height - armLength), strokeWidth, cap)
}
