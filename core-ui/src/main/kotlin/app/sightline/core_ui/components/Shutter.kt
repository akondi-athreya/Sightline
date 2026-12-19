package app.sightline.core_ui.components

import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.sightline.core_ui.theme.SightlineColors
import app.sightline.core_ui.theme.SightlineTokens

/** Accessible name for the primary action. */
private const val CaptureDescription = "Take photo"

/**
 * Material's "emphasized.accelerate", used for the press.
 *
 * Written out rather than pulled from the Material motion tokens, because those live in an
 * internal package and this curve is part of the spec, not of the theme.
 */
private val EmphasizedAccelerate = CubicBezierEasing(0.3f, 0.0f, 0.8f, 0.15f)

/** Material's "emphasized.decelerate", used for the release. */
private val EmphasizedDecelerate = CubicBezierEasing(0.05f, 0.7f, 0.1f, 1.0f)

/**
 * The shutter: a circle with a concentric disc, 66 dp across, in an 88 dp touch target.
 *
 * Geometry, outermost first:
 * - 66 dp outer diameter.
 * - A 6 dp white ring at the outer edge (its centreline is at r = 30 dp).
 * - A 3 dp transparent gap.
 * - A 48 dp white disc.
 *
 * The spec quotes a 54 dp disc; 66 - 2 x 6 = 54 is the diameter *inside* the ring, and the 3 dp
 * gap has to come out of it, so the disc is painted at 54 - 2 x 3 = 48 dp. All four figures
 * (66 / 54 / 6 / 3) hold at once in that reading, and it is the only reading in which they do.
 * [SightlineTokens.shutterDrawnDiscDp] records the derivation and `DesignTokenTest` asserts it.
 *
 * Behaviour:
 * - **Press in 90 ms, release in 180 ms.** Fast in, slow out, no bounce: the disc scales to 0.88
 *   on the way down and back to 1.0 on the way up. The asymmetry is what makes a shutter feel
 *   mechanical rather than like a form button.
 * - **One callback per gesture.** The capture fires on pointer up, once, and only if the gesture
 *   began inside the active area and was not cancelled. Sliding off the shutter cancels it, the
 *   way a physical shutter button half-pressed and released does nothing.
 * - **3 dp edge rejection.** The active area is a circle of r = 30 dp, i.e. the drawn shape less
 *   3 dp. A thumb resting on the ring is a grip, not a press, and a grip must not take a photo.
 * - **One haptic.** [HapticFeedbackType.Confirm] on the same event that fires the callback, never
 *   on press-down as well. [LocalHapticFeedback] is used so the system's haptics setting is
 *   honoured.
 *
 * @param onCapture invoked at most once per gesture.
 * @param modifier applied to the 88 dp touch target.
 * @param enabled false while a capture is in flight; draws at 40% and takes no input.
 * @param aligned draws the 2 dp accent ring at r = 30 dp, over the ring's centreline. That ring is
 *   the app's only "you are level" signal, and it is the one place the accent appears at rest.
 */
@Composable
fun Shutter(
    onCapture: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    aligned: Boolean = false,
) {
    val haptics = LocalHapticFeedback.current
    val currentOnCapture by rememberUpdatedState(onCapture)
    var pressed by remember { mutableStateOf(false) }

    val scale by animateFloatAsState(
        targetValue = if (pressed && enabled) SightlineTokens.ShutterPressScale else 1f,
        animationSpec = if (pressed) {
            tween(durationMillis = SightlineTokens.ShutterPressMs, easing = EmphasizedAccelerate)
        } else {
            tween(durationMillis = SightlineTokens.ShutterReleaseMs, easing = EmphasizedDecelerate)
        },
        label = "shutterDiscScale",
    )

    val activeRadiusPx = with(LocalDensity.current) {
        (SightlineTokens.ShutterDiameterDp / 2f - SightlineTokens.ShutterEdgeRejectionDp).dp.toPx()
    }

    Box(
        modifier = modifier
            .size(SightlineTokens.ShutterTouchTargetDp.dp)
            .semantics {
                contentDescription = CaptureDescription
                role = Role.Button
                if (!enabled) disabled()
                onClick(label = CaptureDescription) {
                    if (enabled) {
                        currentOnCapture()
                        true
                    } else {
                        false
                    }
                }
            }
            .pointerInput(enabled) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val centre = Offset(size.width / 2f, size.height / 2f)
                    val inside = enabled && (down.position - centre).getDistance() <= activeRadiusPx
                    if (!inside) {
                        // Swallow the rest of the gesture so a rejected touch cannot fire later.
                        waitForUpOrCancellation()
                        return@awaitEachGesture
                    }
                    pressed = true
                    val up = waitForUpOrCancellation()
                    pressed = false
                    if (up != null) {
                        haptics.performHapticFeedback(HapticFeedbackType.Confirm)
                        currentOnCapture()
                    }
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Canvas(modifier = Modifier.size(SightlineTokens.ShutterDiameterDp.dp)) {
            val outerRadius = size.minDimension / 2f
            val ringWidth = SightlineTokens.ShutterRingDp.dp.toPx()
            val ringCenterRadius = outerRadius - ringWidth / 2f
            val discRadius = SightlineTokens.shutterDrawnDiscDp.dp.toPx() / 2f

            val chrome = if (enabled) {
                SightlineColors.OnChrome
            } else {
                SightlineColors.OnChrome.copy(alpha = SightlineTokens.AlphaShutterDisabled)
            }

            drawCircle(color = chrome, radius = discRadius * scale)
            drawCircle(
                color = chrome,
                radius = ringCenterRadius,
                style = Stroke(width = ringWidth),
            )
            if (aligned) {
                // Drawn after the ring so it reads as a band inside it rather than being covered.
                drawCircle(
                    color = SightlineColors.Accent,
                    radius = SightlineTokens.ShutterAccentRingRadiusDp.dp.toPx(),
                    style = Stroke(width = SightlineTokens.ShutterAccentRingWidthDp.dp.toPx()),
                )
            }
        }
    }
}
