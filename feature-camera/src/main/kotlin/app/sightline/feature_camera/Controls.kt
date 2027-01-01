package app.sightline.feature_camera

import android.graphics.Bitmap
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.draw.drawBehind
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.findRootCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import app.sightline.core_ui.hand.Hand
import app.sightline.core_ui.hand.HandButton
import app.sightline.core_ui.hand.HandText
import java.util.Locale
import kotlin.math.abs
import kotlin.math.log2
import kotlin.math.pow
import kotlin.math.roundToInt

/** The last photo, the shutter and flip in a row, with the zoom above the shutter: all where a thumb reaches them. */
@Composable
internal fun BottomRow(
    lastPhoto: Bitmap?,
    zoom: String?,
    enabled: Boolean,
    onPhotos: () -> Unit,
    onShutter: () -> Unit,
    zoomTouch: ZoomTouch,
    modifier: Modifier = Modifier,
    turns: Int = 0,
    onFlip: (() -> Unit)? = null,
) {
    Column(modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
        if (zoom != null) ZoomButton(zoom, zoomTouch, Modifier.turnedFor(turns), lying = turns % 2 != 0)
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val small = maxWidth < 360.dp
            val edge = if (small) 18.dp else 28.dp
            val side = if (small) 52.dp else 60.dp
            Box(
                Modifier
                    .align(Alignment.CenterStart)
                    .padding(start = edge)
                    .size(side)
                    .testTag(SightlineTestTags.THUMBNAIL)
                    .semantics {
                        contentDescription = "Your photos"
                        if (lastPhoto == null) stateDescription = "No new photo yet"
                    }
                    .clip(RoundedCornerShape(PHOTO_ROUND))
                    .clickable(role = Role.Button, onClick = onPhotos),
            ) {
                if (lastPhoto != null) {
                    Image(lastPhoto.asImageBitmap(), null, Modifier.fillMaxSize().turnedFor(turns), contentScale = ContentScale.Crop)
                }
                Canvas(Modifier.fillMaxSize()) { photoEdge(empty = lastPhoto == null) }
            }
            Shutter(onShutter, enabled, Modifier.align(Alignment.Center))
            if (onFlip != null) {
                Box(Modifier.align(Alignment.CenterEnd).padding(end = edge).size(side), contentAlignment = Alignment.Center) {
                    HandButton(
                        text = "Flip",
                        onClick = onFlip,
                        size = 32.dp,
                        align = Alignment.Center,
                        modifier = Modifier.fillMaxSize().turnedFor(turns).semantics { contentDescription = "Flip the camera" },
                    )
                }
            }
        }
    }
}

private val PHOTO_ROUND = 14.dp

/** What a thumb can do on the zoom button. */
internal interface ZoomTouch {
    fun tapped()

    /** There are [roomUp] and [roomDown] dp left for the thumb before the screen ends. */
    fun swipeStarted(roomUp: Float, roomDown: Float)

    /** The thumb went up by this many dp since the last call; down is negative. */
    fun swiped(up: Float)
    fun swipeEnded()
}

/** The zoom as a word, like "1x". Tap it, or put a thumb on it and go up or down; the thin line says so. */
@Composable
private fun ZoomButton(zoom: String, touch: ZoomTouch, modifier: Modifier, lying: Boolean) {
    val density = LocalDensity.current.density
    val now by rememberUpdatedState(touch)
    var swiping by remember { mutableStateOf(false) }
    var place by remember { mutableStateOf<LayoutCoordinates?>(null) }

    /** From [at] to the edge of the screen, the way the thumb sees it. */
    fun room(at: Offset, way: Float): Float {
        val here = place?.takeIf { it.isAttached } ?: return ZoomSwipe.PLENTY
        val from = here.localToRoot(at)
        val step = here.localToRoot(at + Offset(0f, way)) - from
        val root = here.findRootCoordinates().size
        val left = if (abs(step.y) > abs(step.x)) {
            if (step.y > 0) root.height - from.y else from.y
        } else {
            if (step.x > 0) root.width - from.x else from.x
        }
        return left / density - 16f
    }
    val reach by animateFloatAsState(if (swiping) 1f else 0f, tween(160), label = "zoom line")
    Box(
        modifier
            .size(if (lying) 84.dp else 104.dp, if (lying) 72.dp else 52.dp)
            .onGloballyPositioned { place = it }
            .testTag(SightlineTestTags.ZOOM)
            .semantics {
                contentDescription = "Zoom, now $zoom"
                fun step(up: Float): Boolean {
                    now.swipeStarted(ZoomSwipe.PLENTY, ZoomSwipe.PLENTY)
                    now.swiped(up)
                    now.swipeEnded()
                    return true
                }
                customActions = listOf(
                    CustomAccessibilityAction("Zoom in") { step(ZoomSwipe.DP_TO_DOUBLE / 2) },
                    CustomAccessibilityAction("Zoom out") { step(-ZoomSwipe.DP_TO_DOUBLE / 2) },
                )
            }
            .clickable(remember { MutableInteractionSource() }, null, role = Role.Button) { now.tapped() }
            .draggable(
                rememberDraggableState { down -> now.swiped(-down / density) },
                Orientation.Vertical,
                onDragStarted = { at -> swiping = true; now.swipeStarted(room(at, -1f), room(at, 1f)) },
                onDragStopped = { swiping = false; now.swipeEnded() },
            )
            .drawBehind {
                // A short pen line; it grows while the thumb is on it.
                val half = (14 + 16 * reach).dp.toPx()
                val x = size.width - (if (lying) 6 else 12).dp.toPx()
                val line = Path().apply {
                    moveTo(x, center.y - half)
                    cubicTo(x + 1.6.dp.toPx(), center.y - half / 3, x - 1.6.dp.toPx(), center.y + half / 3, x + 0.6.dp.toPx(), center.y + half)
                }
                drawPath(line, Color.Black.copy(alpha = 0.4f), style = Stroke(4.dp.toPx(), cap = StrokeCap.Round))
                drawPath(line, lerp(Hand.White.copy(alpha = 0.75f), Hand.Yellow, reach), style = Stroke(2.dp.toPx(), cap = StrokeCap.Round))
            },
        contentAlignment = Alignment.Center,
    ) {
        HandText(zoom, 34.dp, color = if (swiping) Hand.Yellow else Hand.White)
        // The thumb hides the button, so the number also shows above it.
        if (swiping) HandText(zoom, 56.dp, Modifier.wrapContentSize(unbounded = true).offset(y = (-84).dp), color = Hand.Yellow)
    }
}

/** A thin line around the last photo, so that a dark one is still seen; fainter while there is none. */
private fun androidx.compose.ui.graphics.drawscope.DrawScope.photoEdge(empty: Boolean) {
    val line = 2.dp.toPx()
    drawRoundRect(
        Hand.White.copy(alpha = if (empty) 0.6f else 0.9f),
        topLeft = Offset(line / 2, line / 2),
        size = Size(size.width - line, size.height - line),
        cornerRadius = CornerRadius(PHOTO_ROUND.toPx() - line / 2),
        style = Stroke(line),
    )
}

@Composable
private fun Shutter(onClick: () -> Unit, enabled: Boolean, modifier: Modifier) {
    val touch = remember { MutableInteractionSource() }
    val pressed by touch.collectIsPressedAsState()
    Canvas(
        modifier
            .size(92.dp)
            .testTag(SightlineTestTags.SHUTTER)
            .semantics { contentDescription = "Take the photo now" }
            .clickable(touch, null, enabled, role = Role.Button, onClick = onClick),
    ) {
        val white = if (enabled) Hand.White else Hand.Grey
        val radius = 39.dp.toPx() * if (pressed) 0.92f else 1f
        drawCircle(Color.Black.copy(alpha = 0.35f), 44.dp.toPx())
        drawCircle(white, 45.dp.toPx(), style = Stroke(2.dp.toPx()))
        drawCircle(white, radius)
    }
}

/** One line of the More panel: a setting with its [value], or something to do, which closes the panel. */
data class MoreItem(val name: String, val value: String? = null, val onClick: () -> Unit)

/** Everything that isn't needed for most photos, one tap away. Covers the camera while open. */
@Composable
internal fun MorePanel(items: List<MoreItem>, onClose: () -> Unit, modifier: Modifier = Modifier) {
    BackHandler(onBack = onClose)
    Box(
        modifier
            .fillMaxSize()
            .background(Hand.Night.copy(alpha = 0.55f))
            .clickable(remember { MutableInteractionSource() }, null, onClickLabel = "Close", onClick = onClose),
        contentAlignment = Alignment.BottomCenter,
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .background(Hand.Night)
                .testTag(SightlineTestTags.MORE_PANEL)
                .clickable(remember { MutableInteractionSource() }, null, enabled = false) { }
                .navigationBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(vertical = 16.dp),
        ) {
            for (item in items) {
                Box(
                    Modifier
                        .fillMaxWidth()
                        .clickable(role = Role.Button) {
                            item.onClick()
                            if (item.value == null) onClose()
                        }
                        .heightIn(min = 56.dp)
                        .padding(horizontal = 24.dp),
                ) {
                    HandText(item.name, 32.dp, Modifier.align(Alignment.CenterStart))
                    if (item.value != null) {
                        HandText(item.value, 32.dp, Modifier.align(Alignment.CenterEnd), color = Hand.Yellow)
                    }
                }
            }
            HandButton(
                "Close",
                onClose,
                Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(horizontal = 24.dp),
                size = 32.dp,
                color = Hand.Grey,
            )
        }
    }
}

internal object ZoomSteps {

    /** "1×", "0.6×", "2.4×". */
    fun label(ratio: Float): String {
        val tenths = (ratio * 10).roundToInt()
        return (if (tenths % 10 == 0) (tenths / 10).toString() else String.format(Locale.ROOT, "%.1f", tenths / 10f)) + "×"
    }

    /** One tap brings 1x back from anywhere; from 1x it goes to 2x. */
    fun tapped(now: Float, max: Float): Float = if (same(now, 1f)) minOf(2f, max) else 1f

    fun same(a: Float, b: Float): Boolean = abs(a - b) < 0.05f
}

/**
 * One swipe on the zoom button, from [start]. A small way does a lot, and it is always enough: where
 * the screen ends soon, as below the button, every dp does more. Coming back gives the same zoom again.
 */
internal class ZoomSwipe(private val start: Float, private val min: Float, private val max: Float, roomUp: Float, roomDown: Float) {
    private val upDoubles = log2(max / start).coerceAtLeast(0f)
    private val downDoubles = log2(start / min).coerceAtLeast(0f)
    private val upWay = way(upDoubles, roomUp)
    private val downWay = way(downDoubles, roomDown)
    private var at = 0f

    private fun way(doubles: Float, room: Float) = minOf(doubles * DP_TO_DOUBLE, room.coerceAtLeast(LEAST_ROOM))

    /** The zoom after the thumb went [up] by so many dp more; it stays a moment at 1x, 2x, 5x and the ends. */
    fun move(up: Float): Float {
        // What goes past the end is forgotten, so turning round answers at once.
        at = (at + up).coerceIn(-downWay, upWay)
        val perDp = if (at >= 0f) safe(upDoubles, upWay) else safe(downDoubles, downWay)
        val zoom = (start * 2f.pow(at * perDp)).coerceIn(min, maxOf(min, max))
        return STOPS.plus(listOf(min, max)).filter { it in min..max }
            .minByOrNull { abs(log2(zoom / it)) }
            ?.takeIf { abs(log2(zoom / it)) <= (if (it == 1f) 3.5f else 1.5f) * perDp } ?: zoom
    }

    private fun safe(doubles: Float, way: Float) = if (way <= 0f) 0f else doubles / way

    companion object {
        /** So far for twice as big: 1x to 10x in a centimetre and a half. */
        const val DP_TO_DOUBLE = 28f
        const val PLENTY = 400f
        private const val LEAST_ROOM = 24f
        val STOPS = listOf(1f, 2f, 5f)
    }
}
