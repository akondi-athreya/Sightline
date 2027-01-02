package app.sightline.feature_camera

import android.graphics.Bitmap
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.PointerEventTimeoutCancellationException
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import app.sightline.core_ui.hand.Hand
import app.sightline.core_ui.hand.HandButton
import app.sightline.core_ui.hand.HandText
import java.util.Locale
import kotlinx.coroutines.delay
import kotlin.math.abs
import kotlin.math.roundToInt

/** The last photo, the shutter and flip in a row, with the zoom around the shutter: all where a thumb reaches them. */
@Composable
internal fun BottomRow(
    lastPhoto: Bitmap?,
    zoom: ZoomNow?,
    enabled: Boolean,
    onPhotos: () -> Unit,
    onShutter: () -> Unit,
    onHold: () -> Unit,
    zoomTouch: ZoomTouch,
    modifier: Modifier = Modifier,
    turns: Int = 0,
    onFlip: (() -> Unit)? = null,
) {
    BoxWithConstraints(modifier.fillMaxWidth(), contentAlignment = Alignment.BottomCenter) {
        val small = maxWidth < 360.dp
        val edge = if (small) 18.dp else 28.dp
        val side = if (small) 52.dp else 60.dp
        val beside = Modifier.padding(horizontal = edge).padding(bottom = (SHUTTER - side) / 2).size(side)
        if (zoom != null) {
            val radius = if (maxWidth < 380.dp) 68.dp else 78.dp
            // Its lower edge is the middle of the shutter, and it ends before the photo and flip begin.
            val wide = minOf(maxWidth - (edge + side) * 2 - 6.dp, (radius + ARC_ABOVE) * 2)
            RainbowZoom(zoom, radius, zoomTouch, Modifier.padding(bottom = SHUTTER / 2).size(wide, radius + ARC_ABOVE), turns)
        }
        Box(
            Modifier
                .align(Alignment.BottomStart)
                .then(beside)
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
            } else {
                Canvas(Modifier.fillMaxSize()) { noPhotoYet() }
            }
        }
        Shutter(onShutter, onHold, enabled, Modifier)
        if (onFlip != null) {
            Box(Modifier.align(Alignment.BottomEnd).then(beside), contentAlignment = Alignment.Center) {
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

private val SHUTTER = 92.dp

/** Holding the shutter this long asks for the photos inside the photo. */
private const val HOLD_MS = 500L
private val PHOTO_ROUND = 14.dp

/** An empty place for the last photo. The photo itself has no edge: it should be seen bare. */
private fun androidx.compose.ui.graphics.drawscope.DrawScope.noPhotoYet() {
    val line = 2.dp.toPx()
    drawRoundRect(
        Hand.White.copy(alpha = 0.6f),
        topLeft = Offset(line / 2, line / 2),
        size = Size(size.width - line, size.height - line),
        cornerRadius = CornerRadius(PHOTO_ROUND.toPx() - line / 2),
        style = Stroke(line),
    )
}

@Composable
private fun Shutter(onClick: () -> Unit, onHold: () -> Unit, enabled: Boolean, modifier: Modifier) {
    var pressed by remember { mutableStateOf(false) }
    val ring = remember { Animatable(0f) }
    LaunchedEffect(pressed) {
        if (!pressed) ring.snapTo(0f) else {
            // A tap shouldn't flash a ring.
            delay(HOLD_MS / 4)
            ring.animateTo(1f, tween((HOLD_MS * 3 / 4).toInt(), easing = LinearEasing))
        }
    }
    val tap by rememberUpdatedState(onClick)
    val hold by rememberUpdatedState(onHold)
    Canvas(
        modifier
            .size(SHUTTER)
            // Round for the finger too: the zoom is right next to it.
            .clip(CircleShape)
            .testTag(SightlineTestTags.SHUTTER)
            .semantics {
                contentDescription = "Take the photo now"
                role = Role.Button
                if (!enabled) disabled()
                onClick { enabled.also { if (it) tap() } }
                onLongClick("Take it and find more photos in it") { enabled.also { if (it) hold() } }
            }
            .pointerInput(enabled) {
                if (!enabled) return@pointerInput
                awaitEachGesture {
                    awaitFirstDown().consume()
                    pressed = true
                    try {
                        var isHeld = false
                        val up = try {
                            withTimeout(HOLD_MS) { waitForUpOrCancellation() }
                        } catch (_: PointerEventTimeoutCancellationException) {
                            isHeld = true
                            null
                        }
                        if (isHeld) hold() else if (up != null) {
                            up.consume()
                            tap()
                        }
                    } finally {
                        pressed = false
                    }
                }
            },
    ) {
        val white = if (enabled) Hand.White else Hand.Grey
        val radius = 39.dp.toPx() * if (pressed) 0.92f else 1f
        drawCircle(Color.Black.copy(alpha = 0.35f), 44.dp.toPx())
        drawCircle(white, 45.dp.toPx(), style = Stroke(2.dp.toPx()))
        drawCircle(white, radius)
        if (ring.value > 0f) {
            val line = 7.dp.toPx()
            val edge = 42.dp.toPx()
            drawArc(
                Hand.Yellow, -90f, 360f * ring.value, false, center - Offset(edge, edge), Size(edge * 2, edge * 2),
                style = Stroke(line, cap = StrokeCap.Round),
            )
        }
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

    /** For the numbers on the arc: "2", ".6". */
    fun short(ratio: Float): String = label(ratio).dropLast(1).removePrefix("0")

    /** One tap brings 1x back from anywhere; from 1x it goes to 2x. */
    fun tapped(now: Float, max: Float): Float = if (same(now, 1f)) minOf(2f, max) else 1f

    fun same(a: Float, b: Float): Boolean = abs(a - b) < 0.05f
}
