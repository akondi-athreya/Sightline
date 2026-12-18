package app.sightline.feature_develop.panels

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import app.sightline.edit.recipe.EffectsRecipe
import app.sightline.feature_develop.PanelHeading
import app.sightline.feature_develop.PanelSlider
import app.sightline.feature_develop.RecipeChange

/**
 * The range every effect amount spans.
 *
 * 0..1 rather than -1..1 because these are *quantities*, not adjustments: there is no such thing as
 * negative grain. 0 is the identity the recipe documents for every effect, so the left end of every
 * track means "off" and the panel needs no reset button to be safe to leave alone.
 */
private val AmountRange = 0f..1f

/**
 * The Effects panel: the amount of every optical effect the recipe already models.
 *
 * WHY AMOUNTS ONLY. The recipe carries eight effects with sub-parameters - halation radius and
 * threshold, glow radius, leak hue, the reproducible seeds, motion angle and length, vignette radius
 * and feather - and exposing all of them would be twenty rows of scroll in a panel capped at five.
 * A user judges grain by how much of it there is, not by its cell size in normalised units, so the
 * panel offers the decisions a person actually makes and leaves the rest at their defaults. The one
 * exception is grain size: it is the difference between "fine 35mm grain" and "coarse push-processed
 * grain", which is a look the user can see, not a tuning constant.
 *
 * WHY EVERY CONTROL GOES THROUGH [ChangeFactory]. The coalescing key that decides which undo entry a
 * drag belongs to is built there, from the field path, so two effect sliders cannot accidentally
 * share one and collapse into a single undo step. This panel knows the order of the controls and
 * nothing about keys.
 *
 * THE RECIPE IS THE ONLY SOURCE OF TRUTH. The values are read out of [effects] on every frame and
 * written back through [onApply]; the panel holds no copy, so a thumb cannot sit somewhere the
 * recipe does not.
 *
 * @param effects the recipe's Effects block, passed straight from `DevelopUiState.recipe.effects`.
 * @param onApply called with a change for every edit. Must be `DevelopState.apply`.
 * @param onGestureStart called once when a drag begins, before the first change.
 * @param onGestureEnd called once when the drag finishes.
 * @param modifier applied to the column.
 */
@Composable
fun EffectsPanel(
    effects: EffectsRecipe,
    onApply: (RecipeChange) -> Unit,
    onGestureStart: () -> Unit,
    onGestureEnd: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier.fillMaxWidth()) {
        PanelHeading(text = "Film effects")

        // Declaration order of EffectAmount: grain, then the two blooms, then the frame-edge and
        // analogue artefacts. That is the order a film emulation is usually built in - texture
        // first, then the optics, then the damage.
        EffectAmount.entries.forEach { control ->
            PanelSlider(
                label = control.label,
                value = control.read(effects),
                range = AmountRange,
                onValueChange = { value -> onApply(ChangeFactory.effect(control, value)) },
                onGestureStart = onGestureStart,
                onGestureEnd = onGestureEnd,
            )
        }
    }
}
