package app.sightline.feature_develop.panels

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import app.sightline.core_ui.theme.MinTouchTarget
import app.sightline.core_ui.theme.SightlineColors
import app.sightline.core_ui.theme.Space
import app.sightline.edit.frame.FrameStyle
import app.sightline.edit.recipe.FrameRecipe
import app.sightline.feature_develop.PanelChip
import app.sightline.feature_develop.PanelHeading
import app.sightline.feature_develop.PanelSlider
import app.sightline.feature_develop.RecipeChange
import java.util.Locale

/**
 * The range of the margin slider: 0 to a fifth of the shorter side.
 *
 * `FrameRecipe.margin` is a fraction of the shorter side, defaulting to 0.06. The ceiling is 0.20
 * because past that the border starts to dominate the picture - a fifth of the short edge on each
 * side already leaves the image at 60% of its width - and because [FrameStyle] scales the margin per
 * style ([FrameStyle.NEGATIVE] by 1.25), so a 0.20 recipe value is a quarter of the short side for
 * that frame. A wider track would only offer values nobody chooses.
 */
private val MarginRange = 0f..0.20f

/**
 * The date patterns the chooser offers.
 *
 * NOT SPECIFIED BY ANY PRODUCT SOURCE: this list is a minimal, unambiguous set rather than a
 * researched one. Each entry is a `SimpleDateFormat`-style pattern string, which is exactly what
 * `DateStamp.format` stores - the recipe keeps the pattern and the renderer compiles it, so a
 * recipe stays data-only and locale handling stays in one place. Three patterns cover the three
 * things people want on a stamp: a compact numeric date, a month-name date that reads as a print,
 * and a sortable ISO date. If the product later names a canonical set, this list is the one place
 * to change and existing recipes keep working, because an unknown pattern is the renderer's problem
 * to degrade rather than a file this panel refuses to open.
 */
private val DateFormats: List<String> = listOf("dd.MM.yyyy", "dd MMM yyyy", "yyyy-MM-dd")

/**
 * The Frame panel: six frame styles, a margin, and a burned-in date stamp.
 *
 * WHY "NONE" IS A CHIP AS WELL AS THE SIX STYLES. `FrameRecipe.id` defaults to `"none"` and
 * [FrameStyle.fromId] resolves that to null - there is deliberately no `FrameStyle` entry for it,
 * because there is nothing to draw. Without a "None" chip the panel could set a frame but never
 * remove one, which is the one action a user needs most often after trying a style.
 *
 * WHY THE STYLE IS A SEPARATE WRITE FROM THE MARGIN. Picking a style writes only `frame.id`, so the
 * margin and the date stamp survive it; the style then *scales* that margin (see
 * [FrameStyle.marginScale]) rather than overwriting it. That is what lets one margin slider behave
 * sensibly across all six frames instead of each frame needing its own private value.
 *
 * WHY THE FORMAT CHIPS ONLY APPEAR WHEN THE STAMP IS ON. The pattern has no effect on a disabled
 * stamp, and showing it would be four controls where two are enough. The stored format is not lost
 * by hiding it - it stays in the recipe, so re-enabling the stamp restores the user's choice.
 *
 * WHY THE TOGGLE IS A ROW AND NOT JUST A SWITCH. The switch alone is a 32 dp target with no label a
 * screen reader can tie it to. The whole row is `toggleable` with [Role.Switch], so the target is a
 * full [MinTouchTarget] tall and TalkBack announces one control named "Date stamp" with its state.
 * The `Switch` inside reports no click handler of its own for that reason - a second handler would
 * give the row two overlapping semantics nodes for one control.
 *
 * THE RECIPE IS THE ONLY SOURCE OF TRUTH: the selected chip is whichever id [frame] holds, the
 * switch shows `frame.dateStamp.enabled`, and no value is mirrored here.
 *
 * @param frame the recipe's Frame block, passed straight from `DevelopUiState.recipe.frame`.
 * @param onApply called with a change for every edit. Must be `DevelopState.apply`.
 * @param onGestureStart called once when the margin drag begins.
 * @param onGestureEnd called once when the margin drag finishes.
 * @param modifier applied to the column.
 */
@Composable
fun FramePanel(
    frame: FrameRecipe,
    onApply: (RecipeChange) -> Unit,
    onGestureStart: () -> Unit,
    onGestureEnd: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier.fillMaxWidth()) {
        PanelHeading(text = "Frame")

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(Space.xs),
        ) {
            // "None" first: it is the default state and the off switch, so it must not be the chip
            // that scrolls off the edge of a small screen.
            PanelChip(
                label = NoFrameLabel,
                selected = frame.id == FrameStyle.ID_NONE,
                description = String.format(Locale.ROOT, "%s frame", NoFrameLabel),
                onClick = { onApply(ChangeFactory.frameStyle(FrameStyle.ID_NONE)) },
            )

            FrameStyle.entries.forEach { style ->
                val label = styleLabel(style)
                PanelChip(
                    label = label,
                    selected = style.id == frame.id,
                    description = String.format(Locale.ROOT, "%s frame", label),
                    onClick = { onApply(ChangeFactory.frameStyle(style.id)) },
                )
            }
        }

        PanelHeading(text = "Margin")

        PanelSlider(
            label = "Margin",
            value = frame.margin,
            range = MarginRange,
            onValueChange = { value -> onApply(ChangeFactory.frameMargin(value)) },
            onGestureStart = onGestureStart,
            onGestureEnd = onGestureEnd,
        )

        PanelHeading(text = "Date stamp")

        DateStampToggle(
            enabled = frame.dateStamp.enabled,
            onEnabledChange = { enabled -> onApply(ChangeFactory.dateStampEnabled(enabled)) },
        )

        if (frame.dateStamp.enabled) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(Space.xs),
            ) {
                DateFormats.forEach { format ->
                    PanelChip(
                        label = format,
                        selected = format == frame.dateStamp.format,
                        description = String.format(Locale.ROOT, "Date format %s", format),
                        onClick = { onApply(ChangeFactory.dateStampFormat(format)) },
                    )
                }
            }
        }
    }
}

/** The word on the "no frame" chip. Named so the chip and its description cannot drift apart. */
private const val NoFrameLabel = "None"

/**
 * The label on a style's chip.
 *
 * Derived from the enum name rather than stored on [FrameStyle] because the enum is the render side's
 * contract and its ids are format constants; a display word is a UI decision. [FrameStyle.SPECS]
 * would read as "SPECS" in all caps, so the first letter is lowered and the rest kept, which gives
 * "Specs" while leaving "Paper" and "Negative" alone.
 */
private fun styleLabel(style: FrameStyle): String {
    val name = style.name
    if (name.length < 2) return name
    return name.substring(0, 1) + name.substring(1).lowercase(Locale.ROOT)
}

/**
 * One labelled switch, with the whole row as the touch target.
 *
 * See the panel KDoc for why the row and not the switch is the control.
 */
@Composable
private fun DateStampToggle(
    enabled: Boolean,
    onEnabledChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = MinTouchTarget)
            .toggleable(
                value = enabled,
                role = Role.Switch,
                onValueChange = onEnabledChange,
            )
            .semantics { contentDescription = DateStampDescription },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            text = DateStampLabel,
            style = MaterialTheme.typography.labelSmall,
            color = SightlineColors.TextSecondary,
            maxLines = 1,
        )
        Switch(
            checked = enabled,
            // Null because the row above already handles the tap; a handler here would create a
            // second, competing semantics node for the same control.
            onCheckedChange = null,
            colors = SwitchDefaults.colors(
                checkedThumbColor = SightlineColors.Ink,
                checkedTrackColor = SightlineColors.Amber,
                uncheckedThumbColor = SightlineColors.TextSecondary,
                uncheckedTrackColor = SightlineColors.SurfaceHigh,
            ),
        )
    }
}

/** The visible label of the date-stamp toggle. */
private const val DateStampLabel = "Burn in date"

/** What TalkBack reads for the date-stamp toggle. */
private const val DateStampDescription = "Burn in date stamp"
