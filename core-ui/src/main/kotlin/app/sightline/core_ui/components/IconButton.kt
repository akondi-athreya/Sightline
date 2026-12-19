package app.sightline.core_ui.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.sightline.core_ui.theme.SightlineColors
import app.sightline.core_ui.theme.SightlineTokens

/**
 * A chrome icon button: a 48 dp target, a 55% scrim, and a 24 dp icon drawn at 1.75 dp.
 *
 * Every text button in the viewfinder is meant to be replaced by one of these. The rules it
 * enforces:
 *
 * - **48 dp target, 24 dp glyph.** The target is never smaller than [SightlineTokens.IconButtonTargetDp]
 *   even though the glyph is half that; the icon itself is never scaled up from 24 dp, because a
 *   scaled path would render a heavier stroke.
 * - **A scrim, not a shadow.** The background is black at 55%, the spec's measured minimum, so
 *   white chrome stays above 4.5:1 over a blown highlight. 72% is available for a bar but is
 *   heavier than a floating control needs.
 * - **Accent means active, and only active.** Active state changes the tint to [SightlineColors.Accent]
 *   and nothing else; no filled variant, no second icon.
 * - **Disabled is 38%.** Dim, still present, not tappable.
 * - **A description is mandatory.** [contentDescription] must not be blank; it is both the
 *   accessible name and the click label. An icon button with no name is an unlabelled control to
 *   TalkBack, so this fails fast at composition rather than shipping silently.
 *
 * @param contentDescription the accessible name, e.g. "Flash auto". Must not be blank.
 * @param onClick invoked on tap and on the accessibility click action.
 * @param icon the glyph, given the tint to draw with. Pass a `SightlineIcons` function.
 * @param modifier applied outside the 48 dp box.
 * @param enabled false draws at 38% and takes no input.
 * @param active true tints the glyph with the accent and marks the control selected.
 * @param scrim which of the two permitted scrims to sit on.
 */
@Composable
fun SightlineIconButton(
    contentDescription: String,
    onClick: () -> Unit,
    icon: @Composable (tint: Color) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    active: Boolean = false,
    scrim: ScrimLevel = ScrimLevel.Chrome,
) {
    require(contentDescription.isNotBlank()) {
        "SightlineIconButton needs a non-empty contentDescription: an unlabelled icon button is " +
            "an unlabelled control to TalkBack."
    }

    val interactionSource = remember { MutableInteractionSource() }
    val tint = when {
        !enabled -> SightlineColors.OnChrome.copy(alpha = SightlineTokens.AlphaIconDisabled)
        active -> SightlineColors.Accent
        else -> SightlineColors.OnChrome
    }

    Box(
        modifier = modifier
            .size(SightlineTokens.IconButtonTargetDp.dp)
            .clip(CircleShape)
            .scrim(level = scrim, shape = CircleShape)
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                enabled = enabled,
                onClickLabel = contentDescription,
                role = Role.Button,
                onClick = onClick,
            )
            .semantics {
                this.contentDescription = contentDescription
                role = Role.Button
                if (active) selected = true
                if (!enabled) disabled()
            },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier.size(SightlineTokens.IconBoxDp.dp),
            contentAlignment = Alignment.Center,
        ) {
            icon(tint)
        }
    }
}
