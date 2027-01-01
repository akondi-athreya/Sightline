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
import androidx.compose.ui.graphics.Path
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
import kotlin.math.pow
import kotlin.math.roundToInt

/** The last photo, flip, the shutter and the zoom, all where a thumb reaches them. */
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
    BoxWithConstraints(modifier.fillMaxWidth()) {
        val edge = if (maxWidth < 360.dp) 14.dp else 24.dp
        Box(
            Modifier
                .align(Alignment.CenterStart)
                .padding(start = edge)
                .size(if (maxWidth < 360.dp) 48.dp else 56.dp)
                .testTag(SightlineTestTags.THUMBNAIL)
                .semantics {
                    contentDescription = "Your photos"
                    if (lastPhoto == null) stateDescription = "No new photo yet"
                }
                .clickable(role = Role.Button, onClick = onPhotos),
        ) {
            if (lastPhoto != null) {
                Image(lastPhoto.asImageBitmap(), null, Modifier.fillMaxSize().turnedFor(turns), contentScale = ContentScale.Crop)
            } else {
                Canvas(Modifier.fillMaxSize()) { emptyPhoto() }
            }
        }
        Shutter(onShutter, enabled, Modifier.align(Alignment.Center))
        if (onFlip != null) {
            // In the middle of the gap between the photo and the shutter.
            val from = edge + if (maxWidth < 360.dp) 48.dp else 56.dp
            val gap = maxWidth / 2 - 46.dp - from
            Box(Modifier.align(Alignment.CenterStart).padding(start = from).width(gap), contentAlignment = Alignment.Center) {
                HandButton(
                    text = "Flip",
                    onClick = onFlip,
                    size = if (gap < 64.dp) 26.dp else 30.dp,
                    align = Alignment.Center,
                    modifier = Modifier.turnedFor(turns).semantics { contentDescription = "Flip the camera" },
                )
            }
        }
        if (zoom != null) {
            ZoomButton(zoom, zoomTouch, Modifier.align(Alignment.CenterEnd).padding(end = edge - 8.dp).turnedFor(turns))
        }
    }
}

/** What a thumb can do on the zoom button. */
internal interface ZoomTouch {
    fun tapped()
    fun swipeStarted()

    /** The thumb went up by this many dp since the last call; down is negative. */
    fun swiped(up: Float)
    fun swipeEnded()
}

/** The zoom as a word, like "1x". Tap it, or put a thumb on it and go up or down; the thin line says so. */
@Composable
private fun ZoomButton(zoom: String, touch: ZoomTouch, modifier: Modifier) {
    val density = LocalDensity.current.density
    val now by rememberUpdatedState(touch)
    var swiping by remember { mutableStateOf(false) }
    val reach by animateFloatAsState(if (swiping) 1f else 0f, tween(160), label = "zoom line")
    Box(
        modifier
            .size(80.dp, 92.dp)
            .testTag(SightlineTestTags.ZOOM)
            .semantics {
                contentDescription = "Zoom, now $zoom"
                fun step(up: Float): Boolean {
                    now.swipeStarted()
                    now.swiped(up)
                    now.swipeEnded()
                    return true
                }
                customActions = listOf(
                    CustomAccessibilityAction("Zoom in") { step(ZoomSteps.DP_TO_DOUBLE / 2) },
                    CustomAccessibilityAction("Zoom out") { step(-ZoomSteps.DP_TO_DOUBLE / 2) },
                )
            }
            .clickable(remember { MutableInteractionSource() }, null, role = Role.Button) { now.tapped() }
            .draggable(
                rememberDraggableState { down -> now.swiped(-down / density) },
                Orientation.Vertical,
                onDragStarted = { swiping = true; now.swipeStarted() },
                onDragStopped = { swiping = false; now.swipeEnded() },
            )
            .drawBehind {
                // A short pen line; it grows while the thumb is on it.
                val half = (20 + 20 * reach).dp.toPx()
                val x = size.width - 9.dp.toPx()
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
        if (swiping) HandText(zoom, 56.dp, Modifier.wrapContentSize(unbounded = true).offset(y = (-96).dp), color = Hand.Yellow)
    }
}

private fun androidx.compose.ui.graphics.drawscope.DrawScope.emptyPhoto() {
    val inset = 4.dp.toPx()
    drawRect(
        Hand.White.copy(alpha = 0.6f),
        topLeft = androidx.compose.ui.geometry.Offset(inset, inset),
        size = Rect(0f, 0f, size.width - 2 * inset, size.height - 2 * inset).size,
        style = Stroke(2.dp.toPx()),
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

    /** How far a thumb goes to make everything twice as big. */
    const val DP_TO_DOUBLE = 64f

    /** One tap brings 1x back from anywhere; from 1x it goes to 2x. */
    fun tapped(now: Float, max: Float): Float = if (same(now, 1f)) minOf(2f, max) else 1f

    /** [from] after the thumb went up by [dp]. Every dp feels the same, near and far. */
    fun swiped(from: Float, dp: Float, min: Float, max: Float): Float = (from * 2f.pow(dp / DP_TO_DOUBLE)).coerceIn(min, maxOf(min, max))

    /** [wanted], or a round step it is nearly at, so that 1x is easy to hit. */
    fun settled(wanted: Float, min: Float, max: Float): Float =
        (listOf(min, max, 1f, 2f, 5f, 10f).filter { it in min..max }).firstOrNull { abs(wanted / it - 1f) < 0.045f } ?: wanted

    fun same(a: Float, b: Float): Boolean = abs(a - b) < 0.05f
}
