package app.sightline.feature_camera

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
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
import app.sightline.core_ui.theme.SightlineColors
import app.sightline.core_ui.theme.Space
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

private val SafeFrameArmLength = 18.dp
private val SafeFrameStrokeWidth = 1.dp

/**
 * Everything drawn on top of the preview.
 *
 * Layers, bottom to top: safe-area corner brackets (always), the rule-of-thirds grid (opt-in), the
 * horizon level (opt-in, on by default). All three are pure decoration, so each canvas is wrapped in
 * [clearAndSetSemantics] - TalkBack must not stop on a grid line, and the level's continuous value
 * would otherwise be an unusable announcement.
 *
 * Why the level defaults to on while the grid defaults to off: a tilted horizon is the one framing
 * error a photographer cannot fix in post and cannot reliably see on a phone screen, so the level
 * earns its place by default. The grid is a style choice and would be visual noise for anyone who
 * does not want it.
 */
@Composable
fun ViewfinderOverlay(
    modifier: Modifier = Modifier,
    gridVisible: Boolean = false,
    levelVisible: Boolean = true,
) {
    Box(modifier = modifier) {
        SafeAreaFrame(modifier = Modifier.fillMaxSize())
        if (gridVisible) {
            RuleOfThirdsGrid(modifier = Modifier.fillMaxSize())
        }
        if (levelVisible) {
            HorizonLevel(modifier = Modifier.align(Alignment.Center))
        }
    }
}

/**
 * Corner brackets inset to the area that is not covered by the status bar, the navigation bar or a
 * display cutout.
 *
 * Why bother: the preview is edge-to-edge, so its outer edges are partly unreachable and partly
 * hidden behind system UI. The brackets show where a frame's content will actually be seen, which
 * is the difference between a subject placed at the edge and a subject placed under the clock.
 *
 * Insets are applied as layout padding rather than converted to pixels inside the canvas, so this
 * cannot drift on devices with unusual cutouts or with the navigation bar on the side.
 */
@Composable
private fun SafeAreaFrame(modifier: Modifier = Modifier) {
    Box(
        modifier = modifier
            .windowInsetsPadding(WindowInsets.safeDrawing)
            .padding(Space.lg),
    ) {
        Canvas(modifier = Modifier.fillMaxSize().clearAndSetSemantics { }) {
            drawCornerBrackets(
                color = SightlineColors.Hairline,
                armLength = SafeFrameArmLength.toPx(),
                strokeWidth = SafeFrameStrokeWidth.toPx(),
            )
        }
    }
}

/**
 * Rule-of-thirds grid: two vertical and two horizontal hairlines at the thirds.
 *
 * Drawn full-bleed rather than inside the safe area, because the thirds are a property of the image
 * the sensor captures, not of the visible viewport.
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
 * The bar rotates with the phone's roll and turns green when it is within [LevelToleranceDegrees] of
 * flat. A fixed centre mark stays upright so there is always a reference to compare against.
 */
@Composable
private fun HorizonLevel(modifier: Modifier = Modifier) {
    val measuredRoll = rememberGravityRollDegrees()
    if (measuredRoll != null) {
        // Bound to a plain non-null val: the value below is read inside a graphicsLayer lambda, and
        // a nullable smart cast would not survive that closure.
        val rollDegrees: Float = measuredRoll
        val isLevel = abs(rollDegrees) <= LevelToleranceDegrees
        val barColor = if (isLevel) SightlineColors.Armed else SightlineColors.TextSecondary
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
                    color = SightlineColors.Paper,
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
 * Four L-shaped corner brackets.
 *
 * Shared by the safe-area frame and the (disabled) scan slot so both read as the same visual
 * language: a frame that is waiting for something inside it.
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
