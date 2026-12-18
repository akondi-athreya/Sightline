package app.sightline.feature_develop

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import app.sightline.core_ui.theme.MinTouchTarget
import app.sightline.core_ui.theme.Radius
import app.sightline.core_ui.theme.SightlineColors
import app.sightline.core_ui.theme.Space
import app.sightline.edit.recipe.EffectsRecipe
import app.sightline.edit.recipe.FrameRecipe
import app.sightline.edit.recipe.LightRecipe
import app.sightline.edit.recipe.LookRecipe
import app.sightline.feature_develop.curve.CurveEditor
import app.sightline.feature_develop.hsl.HslEditor
import app.sightline.feature_develop.panels.EffectsPanel
import app.sightline.feature_develop.panels.FramePanel
import app.sightline.feature_develop.panels.LooksPanel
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

/**
 * The panel host: the controls for whichever tool is selected.
 *
 * ALL FIVE PANELS ARE WIRED. Light draws its nine tone sliders here; Color hands the curve and HSL
 * editors the state holder; Effects, Looks and Frame are their own files under `panels/`. There is
 * no "not built yet" state left in this file, and the tool strip no longer needs one: every tool the
 * strip offers has controls behind it.
 *
 * THE RECIPE IS THE ONLY SOURCE OF TRUTH. Nothing here holds a copy of a value: each panel is
 * handed the recipe block it draws (`light`, `effects`, `look`, `frame`) and reads every thumb and
 * every readout out of it, so a slider cannot disagree with the recipe that Done reports. Writes go
 * up as a [RecipeChange] through [onApply], which is `DevelopState.apply` at the call site - the one
 * door into the recipe, so undo, redo and coalescing keep working without a panel knowing about
 * them.
 *
 * RECOMPOSITION DISCIPLINE. This composable is the only thing on the screen that changes while a
 * finger is on a slider, and it is deliberately the smallest such thing: it takes the recipe blocks
 * by value and hands each row a label and a [Float], so a drag re-runs a handful of cheap
 * text-and-slider rows and nothing else. The image is a sibling composable whose parameters do not
 * change during a drag, so Compose skips it.
 *
 * WHY THIS STILL TAKES THE WHOLE [DevelopState] AS WELL AS THE BLOCKS. [CurveEditor] and
 * [HslEditor] were written against the state holder and drive their own gestures from it; they
 * cannot be consumed any other way, and rewriting them is out of scope for this task. Passing
 * `state` only where those two need it, and primitives everywhere else, keeps the rest of the panel
 * on the cheap path. Because [DevelopState] is a plain mutable class, Compose treats it as unstable
 * and will not skip this composable - which is what lets the editors redraw on a curve drag even
 * though their own parameters never change.
 *
 * @param tool the selected panel.
 * @param state the develop state holder, needed by the curve and HSL editors only.
 * @param light the recipe's Light block. Never a local mirror of it.
 * @param effects the recipe's Effects block.
 * @param look the recipe's Look block.
 * @param frame the recipe's Frame block.
 * @param onApply called with a change for every edit a panel makes. Must be
 *   `DevelopState.apply`.
 * @param onGestureStart called once when a drag begins, before the first change, so the state
 *   holder can open one undo entry for the whole drag.
 * @param onGestureEnd called once when the drag finishes, so the next drag starts a new entry.
 * @param modifier applied to the scrolling column.
 */
@Composable
fun SliderPanel(
    tool: Tool,
    state: DevelopState,
    light: LightRecipe,
    effects: EffectsRecipe,
    look: LookRecipe,
    frame: FrameRecipe,
    onApply: (RecipeChange) -> Unit,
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
                onApply = onApply,
                onGestureStart = onGestureStart,
                onGestureEnd = onGestureEnd,
            )

            Tool.COLOR -> ColorPanel(state = state)

            Tool.EFFECTS -> EffectsPanel(
                effects = effects,
                onApply = onApply,
                onGestureStart = onGestureStart,
                onGestureEnd = onGestureEnd,
            )

            Tool.LOOKS -> LooksPanel(
                look = look,
                onApply = onApply,
                onGestureStart = onGestureStart,
                onGestureEnd = onGestureEnd,
            )

            Tool.FRAME -> FramePanel(
                frame = frame,
                onApply = onApply,
                onGestureStart = onGestureStart,
                onGestureEnd = onGestureEnd,
            )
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
    onApply: (RecipeChange) -> Unit,
    onGestureStart: () -> Unit,
    onGestureEnd: () -> Unit,
) {
    LightField.entries.forEach { field ->
        PanelSlider(
            label = field.label,
            value = field.read(light),
            range = LightValueRange,
            onValueChange = { value -> onApply(LightChange(field = field, value = value)) },
            onGestureStart = onGestureStart,
            onGestureEnd = onGestureEnd,
        )
    }
}

/**
 * The Color panel: the tone-curve editor, then the HSL mixer beneath it.
 *
 * WHY THE CURVE COMES FIRST. Curves are the coarse, whole-image correction and the HSL mixer is the
 * targeted one; a user reaching for Color is usually fixing overall tone before singling out a hue.
 * Putting the coarse control at the top of the scroll also means it is the one visible without
 * scrolling on a short screen.
 *
 * WHY THERE IS NO SEPARATE CHANNEL SELECTOR HERE. [CurveEditor] already owns one - RGB / R / G / B
 * tabs directly above its canvas - because the channel decides which of the four curves the canvas
 * is showing, and splitting that choice away from the canvas would put the control and its effect
 * on opposite sides of a scroll. Re-declaring a selector in this panel would give the user two
 * controls for one piece of state, and the second one would have to mirror the editor's private
 * `channel` state, which is exactly the parallel copy this screen avoids everywhere else.
 *
 * Both editors read and write the recipe through the state holder, so they get undo, redo and
 * gesture coalescing without either panel re-implementing it.
 */
@Composable
private fun ColorPanel(state: DevelopState) {
    Column(modifier = Modifier.fillMaxWidth()) {
        PanelHeading(text = "Tone curve")

        CurveEditor(state = state)

        Spacer(modifier = Modifier.height(Space.md))

        PanelHeading(text = "HSL mixer")

        HslEditor(state = state)
    }
}

/**
 * A section title inside a panel.
 *
 * WHY A SHARED LEAF: the Color, Looks and Frame panels each divide into named groups, and a heading
 * that differs in colour or spacing between them reads as a different kind of thing. One composable
 * keeps them identical. It is drawn in [SightlineColors.AmberDim] rather than a text colour because
 * it is a label, not content - it should be findable when scanning and quiet when reading.
 */
@Composable
fun PanelHeading(
    text: String,
    modifier: Modifier = Modifier,
) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelSmall,
        color = SightlineColors.AmberDim,
        maxLines = 1,
        modifier = modifier.padding(top = Space.sm, bottom = Space.xs),
    )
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
 *
 * WHY THE THUMB IS CLAMPED AND THE NUMBER IS NOT. A recipe from another build may carry a value
 * outside this UI's range (the model deliberately does not clamp). The thumb is clamped so it stays
 * on the track; the number shows what the recipe holds, because that is what will be rendered and
 * saved. The first drag writes a value inside the range.
 *
 * @param label the control's name, also the first half of its accessibility description.
 * @param value the current value, read from the recipe.
 * @param range the track's span. Owned by the UI, not the model.
 * @param onValueChange called with the new value on every frame of a drag.
 * @param onGestureStart called once, on the first frame of a drag.
 * @param onGestureEnd called once, when the drag finishes.
 */
@Composable
fun PanelSlider(
    label: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    onValueChange: (Float) -> Unit,
    onGestureStart: () -> Unit,
    onGestureEnd: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var dragging by remember { mutableStateOf(false) }
    val formatted = formatSigned(value)
    val description = String.format(Locale.ROOT, "%s, %s", label, formatted)

    Column(modifier = modifier.fillMaxWidth()) {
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
                value = value.coerceIn(range.start, range.endInclusive),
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
                valueRange = range,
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
 * One chip in a single-choice row: a look, a frame style, a date pattern.
 *
 * WHY `selectable` AND NOT `clickable`: these rows are single-choice groups, so TalkBack should
 * announce "selected" on the current chip and treat the row as one choice rather than a set of
 * unrelated buttons. [Role.RadioButton] is what gives that, and it matches the tool strip for the
 * same reason.
 *
 * The minimum size is a floor in both axes so the target never falls below [MinTouchTarget] while a
 * long label or a large font scale still grows the chip instead of clipping it.
 *
 * @param label the visible text.
 * @param selected whether this chip is the chosen one.
 * @param description what TalkBack reads. Passed in rather than built here because "P400 look" and
 *   "Paper frame" are different sentences about different things.
 * @param onClick called when the chip is tapped, including when it is already selected (the caller
 *   decides whether that is a no-op; the state holder already treats a repeat pick as a no-op).
 */
@Composable
fun PanelChip(
    label: String,
    selected: Boolean,
    description: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val shape = RoundedCornerShape(Radius.pill)
    Box(
        modifier = modifier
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
                onClick = onClick,
            )
            .semantics { contentDescription = description }
            .padding(horizontal = Space.md),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = if (selected) SightlineColors.TextPrimary else SightlineColors.TextSecondary,
            maxLines = 1,
        )
    }
}

/**
 * Formats a panel value for display: always two decimals, always a sign.
 *
 * WHY [Locale.ROOT] AND WHY A SIGN. `Locale.ROOT` keeps the digits ASCII and the decimal separator a
 * dot on every device; the default locale would render Devanagari or Eastern Arabic numerals next
 * to English labels, and would use a comma separator in much of Europe. The explicit sign is what
 * makes the direction of an adjustment readable at a glance - "+0.15" and "-0.15" differ in one
 * character, and without it the eye has to find the minus.
 *
 * WHY THE POSITIVE-ONLY AMOUNTS CARRY A SIGN TOO. Effects, look strength and margin never go
 * negative, so "+" is redundant there - but a panel where some readouts have a sign and others do
 * not looks like a bug, and a single formatter is the only way to guarantee the two never disagree
 * on decimals or on the zero normalisation above.
 */
fun formatSigned(value: Float): String {
    val normalised = if (abs(value) < ZeroThreshold) 0f else value
    return String.format(Locale.ROOT, "%+.2f", normalised)
}
