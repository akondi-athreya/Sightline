package app.sightline.feature_camera

import android.graphics.Bitmap
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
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
import kotlin.math.roundToInt

/** The last photo, the shutter and the zoom: the only buttons on the camera. */
@Composable
internal fun BottomRow(
    lastPhoto: Bitmap?,
    zoom: String?,
    enabled: Boolean,
    onPhotos: () -> Unit,
    onShutter: () -> Unit,
    onZoom: () -> Unit,
    modifier: Modifier = Modifier,
    turns: Int = 0,
) {
    Box(modifier.fillMaxWidth().padding(horizontal = 24.dp)) {
        Box(
            Modifier
                .align(Alignment.CenterStart)
                .size(56.dp)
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
        if (zoom != null) {
            HandButton(
                text = zoom,
                onClick = onZoom,
                size = 34.dp,
                align = Alignment.Center,
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .size(64.dp, if (turns % 2 == 0) 56.dp else 64.dp)
                    .turnedFor(turns)
                    .testTag(SightlineTestTags.ZOOM)
                    .semantics { contentDescription = "Zoom, now $zoom" },
            )
        }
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

    /** The next zoom when the button is tapped: widest, 1, 2 and the sharpest the lens can do, round and round. */
    fun next(now: Float, min: Float, max: Float, sharp: Float): Float {
        val limit = minOf(max, maxOf(1f, sharp))
        val steps = listOf(min, 1f, 2f, limit).filter { it in min..limit }.distinctBy { (it * 10).roundToInt() }.sorted()
        if (steps.isEmpty()) return now
        return steps.firstOrNull { it > now + 0.05f } ?: steps.first()
    }

    fun same(a: Float, b: Float): Boolean = abs(a - b) < 0.05f
}
