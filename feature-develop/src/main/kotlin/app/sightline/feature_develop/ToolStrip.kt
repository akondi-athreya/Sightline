package app.sightline.feature_develop

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.sightline.core_ui.theme.MinTouchTarget
import app.sightline.core_ui.theme.Radius
import app.sightline.core_ui.theme.SightlineColors
import app.sightline.core_ui.theme.Space
import java.util.Locale

/**
 * The tool strip: one tab per panel, exactly one selected.
 *
 * WHY TEXT AND NOT ICONS: the app carries no icon dependency, and a glyph drawn by hand for "Looks"
 * or "Frame" would be a guess at a metaphor the user has to learn. The tool names are the labels
 * Adobe-style editors already use, so the words are the clearer control - and a drawn glyph that is
 * missing at runtime is a failure mode a text label cannot have.
 *
 * WHY IT SCROLLS: at a 2x font scale five labels plus their padding exceed the width of a small
 * phone. A strip that clipped the last tab would hide Frame completely; one that shrank the tabs
 * would push them below [MinTouchTarget]. Scrolling is the only option that keeps every tool
 * reachable and every target big enough, and it costs nothing when the labels fit - the row simply
 * does not scroll.
 *
 * WHY `selectable` AND NOT `clickable`: this is a single-choice group, so TalkBack should announce
 * "selected" on the current tab and treat the strip as one choice rather than five unrelated
 * buttons. `Role.RadioButton` is what gives that, and it is the same choice the viewfinder's aspect
 * chips make for the same reason.
 *
 * @param selected the panel currently showing. Always one of [Tool], never null: the screen lands on
 *   Light, so there is no "no tool" state to represent.
 * @param onSelect called with the tapped tool. Tapping the selected tool is allowed and is a no-op
 *   inside the state holder, so the caller needs no guard here.
 * @param modifier applied to the scrolling row.
 */
@Composable
fun ToolStrip(
    selected: Tool,
    onSelect: (Tool) -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .background(SightlineColors.Surface)
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = Space.md, vertical = Space.sm),
        horizontalArrangement = Arrangement.spacedBy(Space.xs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // The enum's declaration order is the strip order; there is no second list to maintain.
        Tool.entries.forEach { tool ->
            ToolTab(
                tool = tool,
                selected = tool == selected,
                onSelect = onSelect,
            )
        }
    }
}

/**
 * One tool tab.
 *
 * Height is a minimum, never a maximum, so a large font scale grows the tab instead of clipping the
 * label. Width has the same treatment: the label decides it, and [MinTouchTarget] is the floor.
 */
@Composable
private fun ToolTab(
    tool: Tool,
    selected: Boolean,
    onSelect: (Tool) -> Unit,
) {
    val shape = RoundedCornerShape(Radius.pill)
    val description = String.format(Locale.ROOT, "%s tool", tool.label)
    Box(
        modifier = Modifier
            .heightIn(min = MinTouchTarget)
            .widthIn(min = MinTouchTarget)
            .clip(shape)
            .background(
                if (selected) SightlineColors.SurfaceHigh else SightlineColors.Surface,
            )
            .border(
                width = 1.dp,
                color = if (selected) SightlineColors.Amber else SightlineColors.Hairline,
                shape = shape,
            )
            .selectable(
                selected = selected,
                role = Role.RadioButton,
                onClick = { onSelect(tool) },
            )
            .semantics { contentDescription = description }
            .padding(horizontal = Space.md),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = tool.label,
            style = MaterialTheme.typography.labelSmall,
            color = if (selected) SightlineColors.TextPrimary else SightlineColors.TextSecondary,
            maxLines = 1,
        )
    }
}
