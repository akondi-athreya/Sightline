package app.sightline.feature_camera.guidance

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.sightline.coach.guidance.GuidanceState
import app.sightline.coach.guidance.NormRect
import app.sightline.core_ui.theme.MinTouchTarget
import app.sightline.core_ui.theme.Radius
import app.sightline.core_ui.theme.SightlineColors
import app.sightline.core_ui.theme.Space

/** Target brackets must sit on top of the image without competing with it. */
private val BracketStrokeWidth = 1.5.dp

/** Long enough to read as a frame corner, short enough not to box the subject in. */
private val BracketArmLength = 14.dp

/** The scrim behind the prompt bar: readable over a bright sky, still see-through over a face. */
private const val BarScrimAlpha = 0.72f

private val ArrowGlyphSize = 20.dp
private val ArrowStrokeWidth = 2.dp
private val ShutterRingDiameter = 26.dp
private val ShutterRingStrokeWidth = 2.dp

/**
 * The subject box to bracket, in NORMALISED SCREEN coordinates.
 *
 * `left = 0f` is the left edge of the viewfinder as the user sees it and `bottom = 1f` is its
 * bottom edge, so this can be multiplied straight by the overlay's pixel size.
 *
 * WHY a wrapper around [NormRect] instead of a bare rect: the solver's rects are in *frame*
 * coordinates, and the two spaces are not the same — the preview is centre-cropped and may be
 * rotated. Passing a frame rect where a screen rect is expected draws the bracket in the wrong
 * place, and a named type makes that mistake a compile error rather than a bug report. The caller
 * applies `FrameMapper` and hands the result here; this file does no mapping.
 */
data class GuideBox(val rect: NormRect)

/**
 * The guidance overlay: the bracket on the subject, the one instruction, and the armed shutter.
 *
 * Three layers, all drawn over the preview:
 *
 * 1. **The target bracket** — four thin corner arms around [GuideBox], never a filled or outlined
 *    rectangle. A filled box would hide the subject the user is trying to frame, which is the
 *    opposite of the job; a full outline competes with the subject's own edges. Corners read as
 *    "put the subject here" and leave the picture visible.
 * 2. **The prompt bar** — one caption, one arrow, in a pill at the bottom centre. The caption comes
 *    from [VerbCopy] via [GuidancePresenter], so it is already translated from the solver's
 *    subject-travel vocabulary into phone motion; this file must never build a string from a
 *    [app.sightline.coach.guidance.GuidanceVerb] itself.
 * 3. **The armed state** — when the framing is aligned the brackets, the bar border, the caption and
 *    the shutter ring all turn [SightlineColors.Armed] on the same frame, and one haptic tick fires.
 *    The change is deliberately redundant across four surfaces: a green ring alone is invisible to a
 *    user looking at the subject, and the caption alone is invisible in bright sun.
 *
 * The presenter does the deciding (which verb is on screen, whether it is armed, whether the box is
 * drawn at all); this composable only draws what it is given.
 *
 * @param state the latest solver output, or null when there is none yet.
 * @param guideBox the subject box in screen coordinates, or null to draw no bracket. The caller is
 *   responsible for mapping the solver's frame coordinates with `FrameMapper` first.
 * @param modifier applied to the root box, which fills its parent.
 * @param presenter the pure decision layer. Hoist it if the host needs to read the same state, or
 *   keep the default and let the overlay own it.
 */
@Composable
fun GuidanceOverlay(
    state: GuidanceState?,
    guideBox: GuideBox?,
    modifier: Modifier = Modifier,
    presenter: GuidancePresenter = remember { GuidancePresenter() },
) {
    // Keyed on the state instance: the presenter advances its hold counter once per frame, so it
    // must be called once per frame and not once per recomposition.
    val ui = remember(state) { presenter.present(state) }

    val accent by animateColorAsState(
        targetValue = if (ui.isArmed) SightlineColors.Armed else SightlineColors.Amber,
        label = "guidanceAccent",
    )

    ArmedHaptic(isArmed = ui.isArmed)

    Box(modifier = modifier.fillMaxSize()) {
        TargetBrackets(
            guideBox = guideBox,
            color = accent,
            modifier = Modifier.fillMaxSize(),
        )

        InstructionBar(
            ui = ui,
            accent = accent,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = Space.lg, vertical = Space.lg),
        )
    }
}

/**
 * Four corner arms around the subject box.
 *
 * Pure decoration, so it is wrapped in [clearAndSetSemantics]: TalkBack must not stop on it, and the
 * instruction bar already says everything the box implies. A non-finite or empty box draws nothing
 * rather than a garbage rectangle — the solver publishes a placeholder rect for a frame it could not
 * measure, and a NaN would make every draw call a no-op at best.
 */
@Composable
private fun TargetBrackets(
    guideBox: GuideBox?,
    color: Color,
    modifier: Modifier = Modifier,
) {
    if (guideBox == null) return
    val rect: NormRect = guideBox.rect
    if (!rect.hasFiniteCorners()) return

    Canvas(modifier = modifier.clearAndSetSemantics { }) {
        drawTargetBrackets(
            rect = rect,
            color = color,
            armLength = BracketArmLength.toPx(),
            strokeWidth = BracketStrokeWidth.toPx(),
        )
    }
}

/**
 * The single caption, its arrow and the armed ring.
 *
 * The caption is one line and never wraps: [VerbCopy.MAX_INSTRUCTION_LENGTH] exists so that it fits
 * at a 2x font scale, and letting it wrap would push the bar up over the subject. The bar's height is
 * a minimum, never a maximum, so a large font scale grows the bar instead of clipping it.
 *
 * `liveRegion` is set so TalkBack announces a new instruction when it appears, instead of the user
 * having to swipe to the bar to hear it. The presenter's hold rule is what keeps that from
 * announcing on every frame.
 */
@Composable
private fun InstructionBar(
    ui: GuidanceUiState,
    accent: Color,
    modifier: Modifier = Modifier,
) {
    val shape = RoundedCornerShape(Radius.pill)
    Row(
        modifier = modifier,
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            modifier = Modifier
                .heightIn(min = MinTouchTarget)
                .clip(shape)
                .background(SightlineColors.Surface.copy(alpha = BarScrimAlpha))
                .border(width = 1.dp, color = if (ui.isArmed) accent else SightlineColors.Hairline, shape = shape)
                .padding(horizontal = Space.lg, vertical = Space.md)
                .semantics { liveRegion = LiveRegionMode.Polite },
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Space.md),
        ) {
            if (ui.arrow != ArrowDirection.NONE) {
                ArrowGlyph(direction = ui.arrow, color = accent)
            }

            Column(verticalArrangement = Arrangement.Center) {
                Text(
                    text = ui.instruction,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = if (ui.isArmed) accent else SightlineColors.TextPrimary,
                    maxLines = 1,
                    softWrap = false,
                )
                if (ui.progressHint != null) {
                    Text(
                        text = ui.progressHint,
                        style = MaterialTheme.typography.labelSmall,
                        color = SightlineColors.TextSecondary,
                        maxLines = 1,
                        softWrap = false,
                    )
                }
            }

            // The armed affordance sits at the trailing edge of the bar so it is in the same glance
            // as the caption. It is not clickable here: the real shutter lives in the viewfinder
            // controls and takes `armed` from the same presenter, so this is an indicator only.
            ShutterRing(armed = ui.isArmed)
        }
    }
}

/**
 * An arrow pointing where the PHONE must move.
 *
 * The direction comes from [VerbCopy.arrowDirection], which has already inverted the solver's
 * subject-travel verb. This composable never sees a verb, so it cannot re-invert it by accident.
 * Drawn as a chevron rather than shipped as an asset: the app carries no icon dependency, and a
 * glyph we draw cannot be missing at runtime.
 */
@Composable
private fun ArrowGlyph(
    direction: ArrowDirection,
    color: Color,
    modifier: Modifier = Modifier,
) {
    Canvas(
        modifier = modifier
            .size(ArrowGlyphSize)
            .clearAndSetSemantics { },
    ) {
        drawChevronArrow(
            direction = direction,
            color = color,
            strokeWidth = ArrowStrokeWidth.toPx(),
        )
    }
}

/**
 * The shutter ring, green when the framing is aligned.
 *
 * Public because the wiring task owns the real shutter button: it should draw this ring in the
 * control bar with `armed` read from the same [GuidanceUiState] the prompt bar uses, so the two can
 * never disagree. Pass [onClick] to make it the shutter itself; with the default null it is an
 * indicator and is hidden from TalkBack, because a ring that announces "Take photo" but cannot take
 * one is worse than silence.
 *
 * @param armed true when the shutter is armed: the ring turns [SightlineColors.Armed] and grows.
 * @param modifier applied to the 48 dp touch target.
 * @param onClick the capture action, or null for a non-interactive indicator.
 */
@Composable
fun ShutterRing(
    armed: Boolean,
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
) {
    val ringColor by animateColorAsState(
        targetValue = if (armed) SightlineColors.Armed else SightlineColors.TextSecondary,
        label = "shutterRingColor",
    )
    val ringScale by animateFloatAsState(
        targetValue = if (armed) 1f else 0.82f,
        label = "shutterRingScale",
    )
    val description = if (armed) ArmedShutterDescription else ShutterDescription

    val target = modifier.size(MinTouchTarget)
    val nodeModifier = if (onClick != null) {
        target
            .clip(CircleShape)
            .clickable(
                role = Role.Button,
                onClickLabel = description,
                onClick = onClick,
            )
            .semantics { contentDescription = description }
    } else {
        target.clearAndSetSemantics { }
    }

    Box(modifier = nodeModifier, contentAlignment = Alignment.Center) {
        Canvas(
            modifier = Modifier
                .size(ShutterRingDiameter)
                .scale(ringScale)
                .clearAndSetSemantics { },
        ) {
            val stroke = ShutterRingStrokeWidth.toPx()
            drawCircle(
                color = ringColor,
                radius = size.minDimension / 2f - stroke / 2f,
                style = Stroke(width = stroke),
            )
        }
    }
}

/**
 * Fires one haptic tick on the frame the shutter arms, and none on any other frame.
 *
 * Keyed on [isArmed] rather than on the frame count: the presenter already guarantees the value only
 * changes on a real transition, and a per-frame tick would turn the phone into a buzzer. This is the
 * feedback that reaches a user who is looking at their subject rather than at the screen.
 */
@Composable
private fun ArmedHaptic(isArmed: Boolean) {
    val haptics = LocalHapticFeedback.current
    LaunchedEffect(isArmed) {
        if (isArmed) {
            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
        }
    }
}

/**
 * Draws four corner arms around [rect], clamped to the canvas.
 *
 * Clamping matters because a subject can legitimately be half outside the frame — the solver does
 * not reject that, it asks the user to pan — and an unclamped arm would be drawn off-screen or, on
 * some devices, as a line across the whole surface. Each arm is also shortened so that two arms on a
 * very small box cannot overlap into what looks like a solid outline.
 */
private fun DrawScope.drawTargetBrackets(
    rect: NormRect,
    color: Color,
    armLength: Float,
    strokeWidth: Float,
) {
    val left = (minOf(rect.left, rect.right)).coerceIn(0f, 1f) * size.width
    val right = (maxOf(rect.left, rect.right)).coerceIn(0f, 1f) * size.width
    val top = (minOf(rect.top, rect.bottom)).coerceIn(0f, 1f) * size.height
    val bottom = (maxOf(rect.top, rect.bottom)).coerceIn(0f, 1f) * size.height

    if (right <= left || bottom <= top) return

    val arm = minOf(armLength, (right - left) / 2f, (bottom - top) / 2f)

    // Top-left.
    drawLine(color, Offset(left, top), Offset(left + arm, top), strokeWidth, StrokeCap.Round)
    drawLine(color, Offset(left, top), Offset(left, top + arm), strokeWidth, StrokeCap.Round)
    // Top-right.
    drawLine(color, Offset(right, top), Offset(right - arm, top), strokeWidth, StrokeCap.Round)
    drawLine(color, Offset(right, top), Offset(right, top + arm), strokeWidth, StrokeCap.Round)
    // Bottom-left.
    drawLine(color, Offset(left, bottom), Offset(left + arm, bottom), strokeWidth, StrokeCap.Round)
    drawLine(color, Offset(left, bottom), Offset(left, bottom - arm), strokeWidth, StrokeCap.Round)
    // Bottom-right.
    drawLine(color, Offset(right, bottom), Offset(right - arm, bottom), strokeWidth, StrokeCap.Round)
    drawLine(color, Offset(right, bottom), Offset(right, bottom - arm), strokeWidth, StrokeCap.Round)
}

/**
 * Draws a chevron arrow pointing in [direction], filling the current canvas bounds.
 *
 * Built from a direction vector rather than four hand-written cases, so the shaft and the head can
 * never disagree about which way the arrow points.
 */
private fun DrawScope.drawChevronArrow(
    direction: ArrowDirection,
    color: Color,
    strokeWidth: Float,
) {
    val dx: Float
    val dy: Float
    when (direction) {
        ArrowDirection.LEFT -> {
            dx = -1f
            dy = 0f
        }

        ArrowDirection.RIGHT -> {
            dx = 1f
            dy = 0f
        }

        ArrowDirection.UP -> {
            dx = 0f
            dy = -1f
        }

        ArrowDirection.DOWN -> {
            dx = 0f
            dy = 1f
        }

        ArrowDirection.NONE -> return
    }

    val centreX = size.width / 2f
    val centreY = size.height / 2f
    val half = size.minDimension / 2f
    val tip = Offset(centreX + dx * half, centreY + dy * half)
    val tail = Offset(centreX - dx * half * 0.7f, centreY - dy * half * 0.7f)
    drawLine(
        color = color,
        start = tail,
        end = tip,
        strokeWidth = strokeWidth,
        cap = StrokeCap.Round,
    )

    // The head: two lines back from the tip, symmetric about the shaft.
    val headLength = half * 0.7f
    val spread = half * 0.6f
    val backX = tip.x - dx * headLength
    val backY = tip.y - dy * headLength
    val perpendicularX = -dy
    val perpendicularY = dx
    drawLine(
        color = color,
        start = tip,
        end = Offset(backX + perpendicularX * spread, backY + perpendicularY * spread),
        strokeWidth = strokeWidth,
        cap = StrokeCap.Round,
    )
    drawLine(
        color = color,
        start = tip,
        end = Offset(backX - perpendicularX * spread, backY - perpendicularY * spread),
        strokeWidth = strokeWidth,
        cap = StrokeCap.Round,
    )
}

/** TalkBack label for the shutter when the framing is not yet aligned. */
private const val ShutterDescription = "Take photo"

/** TalkBack label for the shutter when the framing is aligned: the state is part of the label. */
private const val ArmedShutterDescription = "Take photo. Ready."
