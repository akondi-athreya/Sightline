package app.sightline.core_ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.sightline.core_ui.theme.SightlineColors
import app.sightline.core_ui.theme.SightlineTokens

/**
 * A pill chip: lens, aspect and mode selection.
 *
 * Shape and spacing are fixed so the three chip rows in the app line up: full radius (a true pill,
 * not a 20 dp corner), 12 dp of horizontal padding, 6 dp of vertical padding around a 32 dp
 * minimum height, and 4 dp between a leading icon and the label. The height is a *minimum*, so at
 * a 2x font scale the chip grows with its label instead of clipping it, and the row that holds it
 * scrolls rather than truncating.
 *
 * Colour: the fill is [SightlineColors.SurfaceRaised] in both states; selection is carried by the
 * accent on the label and icon, and by nothing else. That is the spec's one-accent rule — a
 * selected chip is not a different shape, a filled variant, or a second colour.
 *
 * The label is the accessible name; the chip also reports `selected` so TalkBack announces
 * "selected" for the active lens or mode, and uses [Role.RadioButton] because a chip row is a
 * single-select group. There is no separate `contentDescription` parameter: a chip whose label
 * does not describe it is a copy problem, not an API gap.
 *
 * Note the tap target is the chip's own bounds. A 32 dp chip is 16 dp under the 48 dp guideline;
 * it is accepted here because the spec fixes the mode strip at 32 dp and the chips are wide, so
 * the target is comfortably larger than a fingertip on its long axis. Do not use a chip as the
 * only way to reach a frequent, time-critical action.
 *
 * @param label the visible text, and the accessible name.
 * @param selected true when this chip is the current choice; tints label and icon with the accent.
 * @param onClick invoked on tap and on the accessibility click action.
 * @param modifier applied outside the pill.
 * @param enabled false dims the label to 38% and takes no input.
 * @param leadingIcon optional glyph, drawn at 24 dp and tinted with the label's colour.
 */
@Composable
fun SightlineChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    leadingIcon: (@Composable (tint: Color) -> Unit)? = null,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val contentColor = when {
        !enabled -> SightlineColors.OnChrome.copy(alpha = SightlineTokens.AlphaIconDisabled)
        selected -> SightlineColors.Accent
        else -> SightlineColors.OnChromeMuted
    }

    Row(
        modifier = modifier
            .heightIn(min = SightlineTokens.ChipHeightDp.dp)
            .clip(CircleShape)
            .background(color = SightlineColors.SurfaceRaised, shape = CircleShape)
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                enabled = enabled,
                onClickLabel = label,
                role = Role.RadioButton,
                onClick = onClick,
            )
            .semantics {
                this.selected = selected
                if (!enabled) disabled()
            }
            .padding(
                horizontal = SightlineTokens.ChipHorizontalPaddingDp.dp,
                vertical = SightlineTokens.ChipVerticalPaddingDp.dp,
            ),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(SightlineTokens.ChipIconGapDp.dp),
    ) {
        if (leadingIcon != null) {
            Box(
                modifier = Modifier.size(SightlineTokens.IconBoxDp.dp),
                contentAlignment = Alignment.Center,
            ) {
                leadingIcon(contentColor)
            }
        }
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = contentColor,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
