package app.sightline.feature_camera

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.dp
import app.sightline.core_ui.components.drawGuideLine
import app.sightline.core_ui.components.drawGuideRoundRect
import app.sightline.core_ui.theme.SightlineColors
import app.sightline.core_ui.theme.SightlineTokens
import app.sightline.feature_camera.frame.FrameCornerRadiusDp
import app.sightline.feature_camera.frame.FrameHandleDiameterDp
import app.sightline.feature_camera.frame.FrameRect
import app.sightline.feature_camera.frame.FrameStrokeDp
import app.sightline.feature_camera.frame.drawnFrame
import app.sightline.feature_camera.frame.drawnFrameAlpha
import app.sightline.feature_camera.frame.handleCentre
import app.sightline.feature_camera.frame.horizonLine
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

/** The frame appears with a 240 ms scale-and-fade, per the spec's motion table. */
private const val FrameAppearMs = SightlineTokens.MotionFrameAppearMs

/** Alignment pulls the frame in by 4 dp, over 160 ms, per the spec's motion table. */
private val FrameArmedInset = SightlineTokens.FrameArmedInsetDp.dp
private const val FrameArmedMs = SightlineTokens.MotionFrameArmedMs

/** The frame arrives at 1.06x and settles at 1.00x: it drops into place, never springs. */
private const val FrameStartScale = SightlineTokens.FrameStartScale

/** The spec's emphasized.decelerate: fast in, slow out, no overshoot. */
private val EmphasizedDecelerate = CubicBezierEasing(0.05f, 0.7f, 0.1f, 1.0f)

/**
 * How much wider the corner dot's black halo is than the dot itself: the spec's 2 dp, total.
 *
 * The same figure `drawGuideStroke` applies to every guide line, restated here because the dot is a
 * filled shape and the halo is therefore drawn by hand rather than by that helper.
 */
private val HandleHaloExtraDp = 2.dp

/**
 * Everything drawn on top of the preview, inside the photo frame.
 *
 * Three layers, bottom to top: the rule-of-thirds grid (opt-in), the horizon level (opt-in), and the
 * yellow guidance frame. Each is pure decoration, so every canvas is wrapped in
 * [clearAndSetSemantics] - TalkBack must not stop on a grid line, and the level's continuous value
 * would be an unusable announcement. The caption is NOT here: it lives in the black dead space below
 * the photo, because the spec forbids chrome over the frame.
 *
 * ## The yellow frame, and why it is drawn twice
 *
 * The frame is accent yellow, and yellow is an identity colour rather than a legible one: at 1.41:1
 * against a blown white sky it is invisible on its own. Every part of it is therefore drawn through
 * the guide helpers in `core-ui`, which lay a 55% black halo first and the core on top at a smaller
 * width. Core-against-halo never drops below 4.7:1 on any background, so the shape is perceivable on
 * a white sky (the halo does the work) and in a dark room (the core does).
 *
 * ## What the frame is, and what it is not
 *
 * It is the rectangle the coach's analysis says would make an aesthetic photograph, at whatever size
 * and position the analysis reports - see [app.sightline.feature_camera.frame.frameRectOf]. It is not a
 * design constant: a frame covering a third of the preview and a frame covering a twelfth are both
 * drawn correctly, because this composable is handed a rect and draws it. The corner dot is a handle
 * the user may drag to refine that rectangle; it is not how the rectangle gets its size.
 *
 * The rounded rectangle replaces the four corner arms this overlay used to draw. Both marked the same
 * target, and drawing both would double-draw one rect - the arms inside a box that already has edges.
 * The arms' appear animation and their 4 dp alignment inset are kept, so the motion language is
 * unchanged; only the shape is.
 *
 * @param gridVisible draws the rule-of-thirds grid.
 * @param levelVisible draws the horizon level. Off at rest: it sits over the middle of the photo,
 *   which the spec allows only while the user is being coached.
 * @param frameRect the guidance frame in preview pixels, or null when there is no frame to draw. It is
 *   the resolved rect - the analysis's, or the user's manual adjustment - and this composable does not
 *   decide between them; see `resolveFrame`.
 * @param armed true when the framing is aligned: the frame tightens by 4 dp.
 */
@Composable
fun ViewfinderOverlay(
    modifier: Modifier = Modifier,
    gridVisible: Boolean = false,
    levelVisible: Boolean = false,
    frameRect: FrameRect? = null,
    armed: Boolean = false,
) {
    Box(modifier = modifier) {
        if (gridVisible) {
            RuleOfThirdsGrid(modifier = Modifier.fillMaxSize())
        }
        if (levelVisible) {
            HorizonLevel(modifier = Modifier.align(Alignment.Center))
        }
        if (frameRect != null) {
            GuidanceFrame(
                rect = frameRect,
                armed = armed,
                modifier = Modifier.fillMaxSize(),
            )
        }
    }
}

/**
 * The guidance frame: a rounded yellow rectangle, a filled corner dot, and a horizon line.
 *
 * The appear animation is driven by composition - the caller composes this only while there is a frame
 * - rather than by a stored flag, so a frame that disappears and comes back fades in at its new place
 * instead of sliding from the old one. A slide would claim the app had moved the subject, which it has
 * not: the subject moved and the analysis followed it.
 *
 * Nothing here animates the rect itself. The coach publishes a new rectangle on every analysis frame
 * while the user pans, and interpolating between two of them would lag the frame behind the scene it is
 * supposed to be anchored to - the one property this mark must have is that it stays over the thing it
 * measured.
 */
@Composable
private fun GuidanceFrame(
    rect: FrameRect,
    armed: Boolean,
    modifier: Modifier = Modifier,
) {
    val appear = remember { Animatable(0f) }
    LaunchedEffect(Unit) {
        appear.animateTo(
            targetValue = 1f,
            animationSpec = tween(durationMillis = FrameAppearMs, easing = EmphasizedDecelerate),
        )
    }
    val inset by animateDpAsState(
        targetValue = if (armed) FrameArmedInset else 0.dp,
        animationSpec = tween(durationMillis = FrameArmedMs, easing = EmphasizedDecelerate),
        label = "frameArmedInset",
    )

    Canvas(modifier = modifier.clearAndSetSemantics { }) {
        drawGuidanceFrame(
            rect = rect,
            appear = appear.value,
            insetPx = inset.toPx(),
            startScale = FrameStartScale,
        )
    }
}

/**
 * Draws [rect] as the yellow frame, haloed, with its corner handle and its horizon line.
 *
 * ## WHY the drawn rect is inset but the logical one is not
 *
 * `insetPx` is the alignment tightening: when the framing is aligned the frame is drawn 4 dp smaller on
 * every side, which reads as "the app is holding still". It must never be subtracted from the rect the
 * gestures and the analysis use - the user's frame would jump under their fingers and the reported
 * target would stop matching the picture. So the inset lives here, in the drawing, and is clamped to a
 * quarter of the box so a small analysed rect cannot be turned inside out by it (the same defect the
 * old bracket had: a face at the far end of a room is only a few dp wide, and a fixed 4 dp inset ate
 * it).
 *
 * @param appear 0..1, used for both the fade and the 1.06 -> 1.00 settle.
 * @param insetPx how far the frame is drawn inwards, before the clamp that keeps the box alive.
 * @param startScale the scale the frame starts at before settling at 1.00.
 */
private fun DrawScope.drawGuidanceFrame(
    rect: FrameRect,
    appear: Float,
    insetPx: Float,
    startScale: Float,
) {
    // All of the geometry - the clamp on the alignment inset, the scale about the frame's own centre,
    // and the case where there is nothing drawable left - lives in `drawnFrame`, where it is compiled
    // and tested. This function only paints what it returns.
    val drawn = drawnFrame(
        rect = rect,
        appear = appear,
        insetPx = insetPx,
        startScale = startScale,
    ) ?: return

    val core = SightlineColors.Accent.copy(alpha = drawnFrameAlpha(appear, SightlineColors.Accent.alpha))
    val strokePx = FrameStrokeDp.dp.toPx()
    val radiusPx = FrameCornerRadiusDp.dp.toPx()
    val handleRadiusPx = (FrameHandleDiameterDp / 2f).dp.toPx()

    // The frame itself: an outline with no fill, so the picture inside it is the only thing that
    // changes when the user grows it.
    drawGuideRoundRect(
        left = drawn.left,
        top = drawn.top,
        right = drawn.right,
        bottom = drawn.bottom,
        cornerRadiusPx = radiusPx,
        coreColor = core,
        coreWidthPx = strokePx,
    )

    // The level reference: at the frame's vertical centre, outside its right edge. It is derived from
    // the drawn rect, so it follows whatever height the analysis placed the frame at.
    val (horizonStart, horizonEnd) = horizonLine(drawn, size.width)
    drawGuideLine(
        start = Offset(horizonStart.x, horizonStart.y),
        end = Offset(horizonEnd.x, horizonEnd.y),
        coreColor = core,
        coreWidthPx = strokePx,
    )

    // The corner handle: a filled dot centred on the bottom-right corner, haloed like everything else.
    // It is drawn even though it is only usable while the frame is unlocked, because it is also the
    // affordance that says "this frame can be adjusted" - a handle that appeared and vanished with the
    // state would read as a rendering glitch.
    //
    // Drawn as two filled circles rather than through `drawGuideCircle`: that helper strokes a path, and
    // a stroke wide enough to fill a circle also paints a ring of half that width outside it, which would
    // draw a dot twice the spec's size. The halo is the same 55% black the helper uses, applied by hand.
    val centre = handleCentre(drawn, handleRadiusPx)
    val dotCentre = Offset(centre.x, centre.y)
    val haloExtraPx = HandleHaloExtraDp.toPx()
    drawCircle(
        color = SightlineColors.GuideHalo,
        radius = handleRadiusPx + haloExtraPx / 2f,
        center = dotCentre,
    )
    drawCircle(
        color = core,
        radius = handleRadiusPx,
        center = dotCentre,
    )
}

/**
 * Rule-of-thirds grid: two vertical and two horizontal hairlines at the thirds.
 *
 * Drawn across the whole photo frame, because the thirds are a property of the image the sensor
 * captures, not of the visible viewport.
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
 * The bar rotates with the phone's roll and turns to the accent when it is within
 * [LevelToleranceDegrees] of flat. A fixed centre mark stays upright so there is always a reference to
 * compare against.
 */
@Composable
private fun HorizonLevel(modifier: Modifier = Modifier) {
    val measuredRoll = rememberGravityRollDegrees()
    if (measuredRoll != null) {
        // Bound to a plain non-null val: the value below is read inside a graphicsLayer lambda, and a
        // nullable smart cast would not survive that closure.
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
 * The maths: in the device frame X points right, Y points up the screen and Z out of the screen. A
 * phone held perfectly upright in portrait reads gravity as almost all Y, so `atan2(x, y)` is 0.
 * Rolling the phone tips gravity from Y toward X, and `atan2(x, y)` grows with that tilt, in degrees.
 * Positive means the top of the phone went to the right. Because level is symmetric, the indicator
 * only compares the absolute value.
 *
 * The listener is registered in a DisposableEffect and unregistered in onDispose: a leaked sensor
 * registration keeps the sensor awake and burns battery long after the viewfinder is gone. When the
 * device has no gravity sensor the state stays null and the indicator is not drawn at all, rather than
 * showing a confident but invented reading.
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
        // Local aliases so the null check below produces non-null values for the whole block without
        // relying on smart casts of values captured from the enclosing function.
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
