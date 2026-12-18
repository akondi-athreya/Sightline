package app.sightline.feature_camera

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.sightline.core_ui.theme.SightlineColors

/** Outer diameter of the shutter. Comfortably larger than MinTouchTarget, as the primary action. */
private val ShutterDiameter = 72.dp
private val ShutterRingWidth = 3.dp
private val ShutterRingWidthPressed = 6.dp

/** Accessible name required by the spec; also used as the click label. */
private const val TakePhotoDescription = "Take photo"

/**
 * The shutter.
 *
 * Three behaviours matter more than the drawing:
 *
 * 1. **Double-tap protection.** A capture is not instantaneous, and two rapid taps on a shutter are
 *    a mis-tap, not two photographs. When [enabled] is false the button is not clickable at all, so
 *    the second tap lands on nothing rather than queueing a second capture. The screen drives
 *    [enabled] from its own single-flight capture flag.
 * 2. **Haptic tick.** A camera needs to acknowledge the press physically; the user is looking at
 *    the subject, not at the button. [LocalHapticFeedback] is used so the system's haptic settings
 *    (including "haptics off") are respected. [HapticFeedbackType.LongPress] is the closest stable
 *    type to a tactile tick; the text-handle types are semantically wrong for a button and are not
 *    available on every Compose version.
 * 3. **TalkBack.** The button carries [TakePhotoDescription] as its content description. It draws
 *    no text, so without it the button would be announced as an unlabelled control.
 *
 * The press animation scales the disc and thickens the ring, which reads as the shutter being
 * squeezed. Both are driven from the interaction source rather than from onClick, so the animation
 * follows the finger down and back up even when the gesture is cancelled.
 *
 * @param enabled false while a capture is in flight, or when the camera is not ready.
 * @param onClick invoked at most once per press; the caller owns the single-flight guard.
 */
@Composable
fun ShutterButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val haptics = LocalHapticFeedback.current
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()

    val scale by animateFloatAsState(
        targetValue = if (pressed && enabled) 0.92f else 1f,
        animationSpec = tween(durationMillis = 110),
        label = "shutterScale",
    )
    val ringWidth by animateDpAsState(
        targetValue = if (pressed && enabled) ShutterRingWidthPressed else ShutterRingWidth,
        animationSpec = tween(durationMillis = 110),
        label = "shutterRing",
    )

    val ringColor = if (enabled) SightlineColors.Paper else SightlineColors.TextDisabled
    val discColor = if (enabled) SightlineColors.Paper else SightlineColors.TextDisabled

    Box(
        modifier = modifier
            .size(ShutterDiameter)
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
            }
            .semantics { contentDescription = TakePhotoDescription }
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                enabled = enabled,
                onClickLabel = TakePhotoDescription,
                role = Role.Button,
            ) {
                haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                onClick()
            },
        contentAlignment = Alignment.Center,
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val stroke = ringWidth.toPx()
            val radius = size.minDimension / 2f
            // Ring: inset by half the stroke so it sits inside the 72 dp box instead of being
            // clipped by it.
            drawCircle(
                color = ringColor,
                radius = radius - stroke / 2f,
                style = Stroke(width = stroke),
            )
            // Inner disc, the part that reads as "press me".
            drawCircle(color = discColor, radius = radius * 0.72f)
        }
    }
}
