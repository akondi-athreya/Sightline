package app.sightline.feature_develop

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import app.sightline.core_ui.theme.MinTouchTarget
import app.sightline.core_ui.theme.SightlineColors
import app.sightline.core_ui.theme.Space
import app.sightline.edit.recipe.LightRecipe
import java.util.Locale
import kotlin.math.abs

/**
 * The range every Light slider spans.
 *
 * The model does not clamp (see `LightRecipe`), and it is the UI that owns the range, so the range
 * lives here. -1..1 is symmetric and centred on the identity value 0, which is what makes "the
 * middle of the track" and "no change" the same place - a slider the user can return to by eye
 * without reading the number.
 */
private val LightValueRange = -1f..1f

/**
 * Values below this magnitude are formatted as zero.
 *
 * WHY: `String.format("%+.2f", -0.0004f)` produces "-0.00", which reads as a small negative
 * adjustment when the value is, for every visible purpose, nothing. Flicking between "+0.00" and
 * "-0.00" as a finger crosses the centre is a distracting artefact, so anything that rounds to zero
 * is normalised to a positive zero before formatting.
 */
private const val ZeroThreshold = 0.005f

/** The line shown for tools whose panel is not built yet. */
private const val PendingPanelTitle = "Not built yet"

/**
 * The slider panel: the controls for whichever tool is selected.
 *
 * ONLY THE LIGHT PANEL EXISTS IN THIS BUILD. Color, Effects, Looks and Frame are named on the tool
 * strip because they are part of the product, but their controls are not written, so selecting one
 * shows a plain statement that it is not built rather than an empty panel or, worse, a slider that
 * does nothing. The same reasoning as the preview's "preview pending" badge: an editor that pretends
 * to have a control it does not have is indistinguishable from a broken one.
 *
 * RECOMPOSITION DISCIPLINE. This composable is the only thing on the screen that changes while a
 * finger is on a slider, and it is deliberately the smallest such thing: it takes the [LightRecipe]
 * by value and hands each row a label and a [Float], so a drag re-runs nine cheap text-and-slider
 * rows and nothing else. The image is a sibling composable whose parameters do not change during a
 * drag, so Compose skips it. There is no copy of any value here - the thumb position and the number
 * beside it are both read from [light] on every frame, which is what keeps them from disagreeing
 * with the recipe that will be saved.
 *
 * @param tool the selected panel.
 * @param light the recipe's Light block. Never a local mirror of it: the caller passes
 *   `uiState.recipe.light` straight through.
 * @param onLightChange called with the field and its new value on every frame of a drag.
 * @param onGestureStart called once when a drag begins, before the first change, so the state
 *   holder can open one undo entry for the whole drag.
 * @param onGestureEnd called once when the drag finishes, so the next drag starts a new entry.
 * @param modifier applied to the scrolling column.
 */
@Composable
fun SliderPanel(
    tool: Tool,
    light: LightRecipe,
    onLightChange: (LightField, Float) -> Unit,
    onGestureStart: () -> Unit,
    onGestureEnd: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(SightlineColors.Surface)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = Space.lg, vertical = Space.sm),
    ) {
        when (tool) {
            Tool.LIGHT -> LightSliders(
                light = light,
                onLightChange = onLightChange,
                onGestureStart = onGestureStart,
                onGestureEnd = onGestureEnd,
            )

            Tool.COLOR, Tool.EFFECTS, Tool.LOOKS, Tool.FRAME -> PendingPanel(tool = tool)
        }
    }
}

/**
 * The nine tone sliders, in the order the recipe documents them.
 *
 * The order is [LightField]'s declaration order, which follows `LightRecipe`'s field order: the
 * tone controls first (exposure through blacks), then the film-like fade, then white balance. That
 * is the order photographers expect, and keeping it in one enum means the strip and the recipe
 * cannot drift.
 */
@Composable
private fun LightSliders(
    light: LightRecipe,
    onLightChange: (LightField, Float) -> Unit,
    onGestureStart: () -> Unit,
    onGestureEnd: () -> Unit,
) {
    LightField.entries.forEach { field ->
        LightSliderRow(
            label = field.label,
            value = field.read(light),
            onValueChange = { value -> onLightChange(field, value) },
            onGestureStart = onGestureStart,
            onGestureEnd = onGestureEnd,
        )
    }
}

/**
 * One labelled slider: the name on the left, the value on the right, the track underneath.
 *
 * WHY THE DRAG IS BRACKETED HERE. The state holder coalesces a gesture into one undo entry, but it
 * cannot know when a gesture starts - only the control does. `onValueChange` fires on the first
 * frame of a drag and on every frame after it, so the *first* call is where the gesture opens
 * ([dragging] is the flag that distinguishes first from subsequent). `onValueChangeFinished` closes
 * it. A cancelled pointer may never deliver that callback; the state holder closes a gesture on
 * undo, redo and reset for exactly that reason, and the flag here only prevents a double start. If
 * the callback is lost and this row is then dragged again, the two drags merge into one undo step -
 * the honest account of that residual cost is in `DevelopState`'s KDoc.
 *
 * WHY `dragging` IS NOT A PARALLEL COPY OF THE VALUE: it records the gesture, not the recipe. The
 * thumb and the number are read from [value] on every frame, so there is exactly one place the
 * current adjustment is stored.
 */
@Composable
private fun LightSliderRow(
    label: String,
    value: Float,
    onValueChange: (Float) -> Unit,
    onGestureStart: () -> Unit,
    onGestureEnd: () -> Unit,
) {
    var dragging by remember { mutableStateOf(false) }
    val formatted = formatLightValue(value)
    val description = String.format(Locale.ROOT, "%s, %s", label, formatted)

    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = Space.sm),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = SightlineColors.TextSecondary,
                maxLines = 1,
            )
            Text(
                text = formatted,
                style = MaterialTheme.typography.labelSmall,
                color = if (abs(value) < ZeroThreshold) {
                    SightlineColors.TextSecondary
                } else {
                    SightlineColors.TextPrimary
                },
                textAlign = TextAlign.End,
                maxLines = 1,
            )
        }
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = MinTouchTarget),
            contentAlignment = Alignment.Center,
        ) {
            Slider(
                // The thumb is clamped into the track because a recipe from another build may carry
                // a value outside this UI's range (the model deliberately does not clamp). The
                // *number* is not clamped: it shows what the recipe holds, because that is what
                // will be rendered and saved. The first drag writes a value inside the range.
                value = value.coerceIn(LightValueRange.start, LightValueRange.endInclusive),
                onValueChange = { next ->
                    if (!dragging) {
                        dragging = true
                        onGestureStart()
                    }
                    onValueChange(next)
                },
                onValueChangeFinished = {
                    if (dragging) {
                        dragging = false
                        onGestureEnd()
                    }
                },
                valueRange = LightValueRange,
                colors = SliderDefaults.colors(
                    thumbColor = SightlineColors.Amber,
                    activeTrackColor = SightlineColors.Amber,
                    inactiveTrackColor = SightlineColors.Hairline,
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .semantics { contentDescription = description },
            )
        }
    }
}

/**
 * Formats a Light value for display: always two decimals, always a sign.
 *
 * WHY [Locale.ROOT] AND WHY A SIGN. `Locale.ROOT` keeps the digits ASCII and the decimal separator a
 * dot on every device; the default locale would render Devanagari or Eastern Arabic numerals next
 * to English labels, and would use a comma separator in much of Europe. The explicit sign is what
 * makes the direction of an adjustment readable at a glance - "+0.15" and "-0.15" differ in one
 * character, and without it the eye has to find the minus.
 */
private fun formatLightValue(value: Float): String {
    val normalised = if (abs(value) < ZeroThreshold) 0f else value
    return String.format(Locale.ROOT, "%+.2f", normalised)
}

/**
 * What a tool with no controls yet shows instead of controls.
 *
 * Named and described rather than blank: an empty panel reads as a bug, and a panel with disabled
 * sliders would suggest the feature is one tap away. This says what is true - the panel is not built
 * - and which one is, so the user is not left guessing whether their tap registered.
 */
@Composable
private fun PendingPanel(tool: Tool) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = Space.lg),
        verticalArrangement = Arrangement.spacedBy(Space.xs),
    ) {
        Text(
            text = PendingPanelTitle,
            style = MaterialTheme.typography.labelSmall,
            color = SightlineColors.AmberDim,
            maxLines = 1,
        )
        Text(
            text = String.format(
                Locale.ROOT,
                "The %s controls are not in this build. Light is the only panel wired to the recipe so far.",
                tool.label,
            ),
            style = MaterialTheme.typography.bodyMedium,
            color = SightlineColors.TextSecondary,
        )
    }
}
