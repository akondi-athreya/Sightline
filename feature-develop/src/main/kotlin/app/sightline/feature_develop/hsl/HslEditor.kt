package app.sightline.feature_develop.hsl

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import app.sightline.core_ui.theme.MinTouchTarget
import app.sightline.core_ui.theme.SightlineColors
import app.sightline.core_ui.theme.Space
import app.sightline.feature_develop.DevelopState
import app.sightline.feature_develop.RecipeChange
import java.util.Locale
import kotlin.math.abs

/**
 * How close to zero a slider has to be before it snaps.
 *
 * WHY a detent at all: a band value of exactly 0 means "this colour is untouched",
 * and that is the state a user returns to constantly - compare with, then back to
 * neutral. Without a detent, dragging back to zero leaves 0.004 behind, the band
 * is still armed, the image is still very slightly shifted, and there is no way to
 * be sure the panel is clean. Snapping makes neutral reachable by hand; the reset
 * button makes it reachable in one tap.
 */
private const val DetentRadius: Float = 0.04f

/** Swatch edge length; also the touch target, so it never falls below 48.dp. */
private val SwatchSize = MinTouchTarget

/**
 * The eight-band HSL mixer.
 *
 * Layout is the one photographers already know: a row of colour swatches, and the
 * three axes of whichever band is selected. Only one band's sliders are on screen
 * at a time, because twenty-four sliders at once is unreadable on a phone, and
 * because it makes the undo story obvious - the user is always editing exactly
 * one band, and each axis of it is its own coalescing group.
 *
 * Every value is an offset in -1..1, not an absolute: -1 removes the hue or the
 * saturation entirely, +1 doubles it, 0 leaves the pixels alone. That is what
 * makes the panel non-destructive and safe to reset band by band.
 */
@Composable
fun HslEditor(
    state: DevelopState,
    modifier: Modifier = Modifier,
) {
    var selectedBand by remember { mutableStateOf(HslBandId.Red) }

    // A slider drag has no start callback, only a change callback and an
    // end-of-drag callback, so the gesture bracket is opened lazily on the first
    // change of a drag and closed in onValueChangeFinished. That keeps one drag
    // equal to one undo entry using only documented Slider API.
    var gestureOpen by remember { mutableStateOf(false) }

    val mixer = state.recipe.color.hsl
    val band = selectedBand.readFrom(mixer)

    Column(modifier = modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(Space.xs),
        ) {
            for (id in HslBandId.entries) {
                val isSelected = id == selectedBand
                val value = id.readFrom(mixer)
                val isNeutral = value.h == 0f && value.s == 0f && value.l == 0f
                Box(
                    modifier = Modifier
                        .size(SwatchSize)
                        .clip(RoundedCornerShape(Space.xs))
                        .background(swatchColor(id))
                        .border(
                            width = if (isSelected) 3.dp else 1.dp,
                            color = if (isSelected) {
                                SightlineColors.Paper
                            } else {
                                SightlineColors.Hairline
                            },
                            shape = RoundedCornerShape(Space.xs),
                        )
                        .selectable(
                            selected = isSelected,
                            role = Role.Tab,
                            onClick = {
                                selectedBand = id
                                gestureOpen = false
                            },
                        )
                        .semantics {
                            contentDescription = "${id.label} band"
                            stateDescription = if (isNeutral) "Neutral" else "Edited"
                        },
                )
            }
        }

        Spacer(modifier = Modifier.height(Space.md))

        Text(
            text = "${selectedBand.label} band",
            color = SightlineColors.TextPrimary,
            style = MaterialTheme.typography.titleSmall,
        )

        Spacer(modifier = Modifier.height(Space.sm))

        for (channel in HslChannel.entries) {
            BandSlider(
                label = channel.label,
                value = channel.read(band),
                onChange = { newValue ->
                    if (!gestureOpen) {
                        state.beginGesture()
                        gestureOpen = true
                    }
                    state.apply(HslChange(selectedBand, channel, newValue))
                },
                onGestureEnd = {
                    if (gestureOpen) {
                        state.commitGesture()
                        gestureOpen = false
                    }
                },
            )
        }

        Spacer(modifier = Modifier.height(Space.xs))

        TextButton(
            onClick = {
                if (gestureOpen) {
                    state.commitGesture()
                    gestureOpen = false
                }
                state.beginGesture()
                state.apply(HslBandReset(selectedBand))
                state.commitGesture()
            },
            modifier = Modifier.heightIn(min = MinTouchTarget),
        ) {
            Text(
                text = "Reset ${selectedBand.label}",
                color = SightlineColors.TextSecondary,
                style = MaterialTheme.typography.labelLarge,
            )
        }
    }
}

/** One -1..1 axis of the selected band, with a detent at zero and a signed readout. */
@Composable
private fun BandSlider(
    label: String,
    value: Float,
    onChange: (Float) -> Unit,
    onGestureEnd: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            modifier = Modifier.width(LabelWidth),
            color = SightlineColors.TextSecondary,
            style = MaterialTheme.typography.bodySmall,
        )
        Slider(
            value = value,
            onValueChange = { raw -> onChange(snapToDetent(raw)) },
            onValueChangeFinished = onGestureEnd,
            valueRange = -1f..1f,
            modifier = Modifier
                .weight(1f)
                .heightIn(min = MinTouchTarget)
                .semantics { contentDescription = "$label, ${formatSigned(value)}" },
        )
        Text(
            text = formatSigned(value),
            modifier = Modifier.width(ReadoutWidth),
            color = if (value == 0f) SightlineColors.TextDisabled else SightlineColors.TextPrimary,
            style = MaterialTheme.typography.bodySmall,
            textAlign = TextAlign.End,
        )
    }
}

private val LabelWidth = 88.dp
private val ReadoutWidth = 56.dp

/** Snaps to exactly zero inside [DetentRadius], so neutral is reachable by hand. */
private fun snapToDetent(value: Float): Float {
    if (value.isNaN()) return 0f
    return if (abs(value) < DetentRadius) 0f else value.coerceIn(-1f, 1f)
}

/** "+0.42" / "0.00" / "-0.30" - the sign matters, so it is always shown. */
private fun formatSigned(value: Float): String = String.format(Locale.US, "%+.2f", value)

/**
 * The band's actual colour, not a theme colour.
 *
 * These eight are the hue anchors of the mixer and must not follow the app's
 * palette: the whole point of the swatch is to say "this control moves the reds",
 * and a themed swatch would say nothing about colour at all.
 */
private fun swatchColor(band: HslBandId): Color = when (band) {
    HslBandId.Red -> Color(0xFFFF3B30)
    HslBandId.Orange -> Color(0xFFFF9500)
    HslBandId.Yellow -> Color(0xFFFFD60A)
    HslBandId.Green -> Color(0xFF34C759)
    HslBandId.Aqua -> Color(0xFF32D0D0)
    HslBandId.Blue -> Color(0xFF0A84FF)
    HslBandId.Purple -> Color(0xFFAF52DE)
    HslBandId.Magenta -> Color(0xFFFF2D95)
}
