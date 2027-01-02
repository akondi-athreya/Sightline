package app.sightline.spot

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.sightline.core_ui.hand.Hand
import app.sightline.core_ui.hand.HandButton
import app.sightline.core_ui.hand.HandText
import app.sightline.feature_camera.LoopDriver
import app.sightline.feature_camera.MoreItem
import app.sightline.trace.Trace
import java.util.Locale
import kotlin.math.roundToInt

/**
 * A trial, in test builds only: tap where someone's feet touch the floor, and an orange circle shows
 * where to stand for a better photo. To take it out again, delete this folder, its stub in
 * `src/release` and the lines in `MainActivity` that name it.
 */
object SpotTrial {
    private var driver: LoopDriver? by mutableStateOf(null)

    val isOpen: Boolean get() = driver != null

    fun moreItem(from: LoopDriver): MoreItem? = MoreItem("Where to stand (trial)") { driver = from }

    @Composable
    fun Screen() {
        val from = driver ?: return
        BackHandler { driver = null }
        DisposableEffect(from) {
            from.bare = true
            onDispose { from.bare = false }
        }
        val hold = rememberHold()
        val turned = LocalView.current.display?.rotation ?: 0
        SpotLayer(
            hold = hold,
            lens = { width ->
                // Only phones that say believable things about their lens, held upright, on the back camera.
                val map = from.mapping()
                val reach = from.lensReach
                if (!Lens.isSane(reach) || map.mirrored || turned != 0) null else {
                    val whole = width / map.visible.width
                    Lens(reach!! * from.zoom * whole, width / 2, width / from.viewAspect / 2)
                }
            },
            viewAspect = from.viewAspect,
            zoom = { from.zoom },
            onClose = { driver = null },
        )
    }
}

private const val ASK = "Tap where the feet touch the floor"
private val Orange = Color(0xFFFF8A1F)

@Composable
internal fun SpotLayer(hold: Hold?, lens: (Float) -> Lens?, viewAspect: Float, zoom: () -> Float, onClose: () -> Unit) {
    var share by remember { mutableFloatStateOf(0.5f) }
    var feet by remember { mutableStateOf<Vec?>(null) }
    // How far away the feet were at the first tap; the goal is a share of that, also after walking.
    var first by remember { mutableStateOf<Float?>(null) }
    var taps by remember { mutableStateOf(0) }
    var says by remember { mutableStateOf(ASK) }
    // Where the buttons begin: the circle can't be seen below that, nor below the picture.
    var barTop by remember { mutableFloatStateOf(Float.MAX_VALUE) }
    val now by androidx.compose.runtime.rememberUpdatedState(hold)

    fun answer(): Floor.Answer? {
        val held = now ?: return null
        return feet?.let { Floor.spot(held.seen(it), held.up, share, first?.times(share)) }
    }

    fun tell(at: Offset?, by: Lens?) {
        val answer = answer()
        if (first == null && answer is Floor.Answer.Spot) first = answer.distance
        says = when (answer) {
            null -> says
            Floor.Answer.NotFloor -> "That isn't on the floor. Tap lower"
            is Floor.Answer.TooFar -> "Too far away for this"
            is Floor.Answer.Spot -> (answer.walk / Floor.STEP_M).roundToInt().let {
                if (answer.walk <= Floor.STEP_M / 2) "You're there" else "About ${maxOf(it, 1)} step${if (it <= 1) "" else "s"}, then tap the feet again"
            }
        }
        val up = now?.up
        Trace.info(
            Trace.AREA_UI, "spot.tapped",
            String.format(
                Locale.ROOT, "at=%.0f,%.0f focal=%.0f up=%.3f,%.3f,%.3f share=%.2f distance=%.2f walk=%.2f goal=%.2f tap=%d zoom=%.2f",
                at?.x ?: -1f, at?.y ?: -1f, by?.focal ?: -1f, up?.x ?: 0f, up?.y ?: 0f, up?.z ?: 0f, share,
                (answer as? Floor.Answer.Spot)?.distance ?: (answer as? Floor.Answer.TooFar)?.distance ?: -1f,
                (answer as? Floor.Answer.Spot)?.walk ?: -1f, first?.times(share) ?: -1f, taps, zoom(),
            ),
        )
    }

    /** True when the circle is there, but lower than the screen shows. */
    fun isBelow(width: Float): Boolean {
        val spot = answer() as? Floor.Answer.Spot ?: return false
        if (spot.walk <= Floor.STEP_M / 2) return false
        val by = lens(width) ?: return false
        val middle = by.show(spot.middle) ?: return true
        return middle.second > minOf(barTop, width / viewAspect)
    }

    Box(
        Modifier.fillMaxSize().semantics { contentDescription = "Where to stand" }.pointerInput(Unit) {
            detectTapGestures { at ->
                val by = lens(size.width.toFloat())
                val held = now
                when {
                    by == null -> says = "This phone or lens can't do this. Step closer until it looks sharp"
                    held == null -> says = "This phone can't feel its tilt. Step closer until it looks sharp"
                    at.y > size.width / viewAspect -> Unit
                    else -> {
                        // Kept as a way to look in a world that stays still, so the phone may turn.
                        feet = held.world(by.ray(at.x, at.y))
                        taps++
                        tell(at, by)
                    }
                }
            }
        },
    ) {
        Canvas(Modifier.fillMaxSize()) {
            val spot = answer() as? Floor.Answer.Spot ?: return@Canvas
            val by = lens(size.width) ?: return@Canvas
            val points = spot.ring.map { by.show(it) ?: return@Canvas }
            val path = Path()
            points.forEachIndexed { i, (x, y) -> if (i == 0) path.moveTo(x, y) else path.lineTo(x, y) }
            path.close()
            drawPath(path, Orange.copy(alpha = 0.35f))
            drawPath(path, Color.Black.copy(alpha = 0.4f), style = Stroke(7.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
            drawPath(path, Orange, style = Stroke(4.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
        }
        Column(Modifier.fillMaxWidth().background(Hand.Night.copy(alpha = 0.7f)).statusBarsPadding().padding(horizontal = 20.dp, vertical = 8.dp)) {
            HandText(says, 30.dp, maxLines = 3)
            if (isBelow(LocalView.current.width.toFloat())) HandText("Tip the phone down to see the circle", 30.dp, color = Hand.Yellow, maxLines = 2)
            HandText("Look around first. Don't walk backwards", 24.dp, color = Orange, maxLines = 2)
        }
        Row(
            Modifier.align(Alignment.BottomCenter).onGloballyPositioned { barTop = it.positionInParent().y }.fillMaxWidth().background(Hand.Night).navigationBarsPadding().padding(horizontal = 20.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            HandButton("Close", onClose, size = 28.dp)
            if (feet != null) HandButton("New subject", size = 28.dp, onClick = {
                feet = null
                first = null
                taps = 0
                says = ASK
            })
            HandButton(
                size = 28.dp,
                text = if (share == 0.5f) "Go halfway" else if (share > 0.5f) "Go a third" else "Go two thirds",
                onClick = {
                    share = if (share == 0.5f) 1 / 3f else if (share < 0.5f) 2 / 3f else 0.5f
                    if (feet != null) tell(null, null)
                },
            )
        }
    }
}

/** From the phone's own sense of turning; without one, from its weight alone, and then the circle can't follow a turn to the side. */
@Composable
private fun rememberHold(): Hold? {
    val context = LocalContext.current
    var hold by remember { mutableStateOf<Hold?>(null) }
    DisposableEffect(context) {
        val sensors = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
        val sensor = listOf(Sensor.TYPE_GAME_ROTATION_VECTOR, Sensor.TYPE_GRAVITY, Sensor.TYPE_ACCELEROMETER)
            .firstNotNullOfOrNull { sensors?.getDefaultSensor(it) }
        val listener = object : SensorEventListener {
            override fun onSensorChanged(event: SensorEvent) {
                val matrix = FloatArray(9)
                if (event.sensor.type == Sensor.TYPE_GAME_ROTATION_VECTOR) {
                    SensorManager.getRotationMatrixFromVector(matrix, event.values)
                } else if (!levelled(event.values, matrix)) {
                    return
                }
                hold = Hold(matrix)
            }

            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
        }
        if (sensor != null) sensors?.registerListener(listener, sensor, SensorManager.SENSOR_DELAY_GAME)
        Trace.info(Trace.AREA_UI, "spot.sensor", sensor?.stringType ?: "none")
        onDispose { sensors?.unregisterListener(listener) }
    }
    return hold
}

/** A turn that only knows which way is up; the sides follow the phone. False when it is in free fall. */
internal fun levelled(weight: FloatArray, into: FloatArray): Boolean {
    val up = Vec(weight[0], weight[1], weight[2])
    if (up.length < 5f) return false
    val z = up.unit()
    // The phone's own right side, laid flat; on its side, the phone's top instead.
    val flat = Vec(1f, 0f, 0f) - z * z.x
    val x = (if (flat.length > 0.1f) flat else Vec(0f, 1f, 0f) - z * z.y).unit()
    val y = z.cross(x)
    for ((row, v) in listOf(x, y, z).withIndex()) {
        into[row * 3] = v.x
        into[row * 3 + 1] = v.y
        into[row * 3 + 2] = v.z
    }
    return true
}
