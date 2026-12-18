package app.sightline.feature_develop.panels

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import app.sightline.core_ui.theme.Space
import app.sightline.edit.recipe.LookRecipe
import app.sightline.feature_develop.PanelChip
import app.sightline.feature_develop.PanelHeading
import app.sightline.feature_develop.PanelSlider
import app.sightline.feature_develop.RecipeChange
import java.util.Locale

/**
 * The strength range of a look. 0 is "no look applied", 1 is the look at full strength.
 *
 * 0..1 rather than the symmetric range the Light sliders use, because strength is an amount: there
 * is no negative amount of a look, and the recipe documents 1 as the identity when the id is
 * "none".
 */
private val LookStrengthRange = 0f..1f

/**
 * The four looks the product names, plus "none", as the ids a recipe stores.
 *
 * WHY THERE IS NO LUT DATA HERE, AND WHY THAT IS CORRECT FOR NOW. Sightline has no LUT catalogue in
 * the codebase yet: no `.cube` files, no bundled look assets, no renderer path that resolves an id
 * to pixels. What the recipe stores is a *string* - `LookRecipe.id` - and the renderer resolves that
 * string later, when the catalogue exists. This object is the UI's list of the ids the product has
 * named (N1600, P400, RELIC, MONO) so the user can pick one and the recipe can record the choice.
 *
 * Inventing LUT files or shader presets to make the chips "do something" would be the wrong fix: it
 * would put a look in the saved recipe that the renderer cannot resolve, and the picture would
 * silently differ from the recipe that describes it. The ids are the contract; the pixels arrive
 * with the catalogue. Until then the panel is honest - it records the choice, and the preview
 * already says the render pipeline is not wired.
 *
 * WHY IDS ARE LOWERCASE AND STABLE. `LookRecipe.id` is written into saved files, so an id is a
 * format constant: renaming "p400" would orphan every recipe that names it. Labels are free to
 * change; ids are not.
 */
object LookCatalog {

    /** The id meaning "no look". Matches `LookRecipe`'s default, so an untouched shot is clean. */
    const val NoneId: String = "none"

    /**
     * One selectable look: the stable id the recipe stores, and the word on the chip.
     *
     * The label is product copy ("RELIC" is a name, not an acronym to expand), so it is kept
     * separate from the id rather than derived from it by capitalising.
     */
    data class Look(
        val id: String,
        val label: String,
    )

    /**
     * The chips, in the order the panel draws them.
     *
     * "None" is first because it is the state every fresh shot is in and the one a user returns to;
     * putting it at the end of a scrolling row would hide the off switch behind the looks.
     */
    val looks: List<Look> = listOf(
        Look(id = NoneId, label = "None"),
        Look(id = "n1600", label = "N1600"),
        Look(id = "p400", label = "P400"),
        Look(id = "relic", label = "RELIC"),
        Look(id = "mono", label = "MONO"),
    )

    /**
     * The label for [id], or the raw id when this build does not know it.
     *
     * A recipe written by a newer build can name a look we have not shipped. Showing the id verbatim
     * tells the user which look their file asks for instead of pretending the shot has none, and it
     * keeps the chip row from silently dropping the current selection.
     */
    fun labelFor(id: String): String =
        looks.firstOrNull { look -> look.id == id }?.label ?: id
}

/**
 * The Looks panel: a row of look chips and a strength slider.
 *
 * WHY THE STRENGTH SLIDER IS SHOWN EVEN FOR "NONE". Hiding it would make the panel jump as the user
 * steps along the row, and the value is still part of the recipe - it is simply ignored while the id
 * is "none", exactly as `LookRecipe` documents. Leaving it in place means the user can set strength
 * first and then pick a look, which is the order people actually work in.
 *
 * WHY THE CHIPS SCROLL. Five chips at a 2x font scale exceed the width of a small phone, and a
 * clipped row would hide "MONO" - or, worse, "None" if it were last. Scrolling keeps every choice
 * reachable and every target at [app.sightline.core_ui.theme.MinTouchTarget]; it costs nothing when
 * the chips fit.
 *
 * THE RECIPE IS THE ONLY SOURCE OF TRUTH. The selected chip is whichever id [look] holds, so a
 * recipe reopened from disk shows its own look selected with no extra wiring.
 *
 * @param look the recipe's Look block, passed straight from `DevelopUiState.recipe.look`.
 * @param onApply called with a change for every edit. Must be `DevelopState.apply`.
 * @param onGestureStart called once when the strength drag begins.
 * @param onGestureEnd called once when the strength drag finishes.
 * @param modifier applied to the column.
 */
@Composable
fun LooksPanel(
    look: LookRecipe,
    onApply: (RecipeChange) -> Unit,
    onGestureStart: () -> Unit,
    onGestureEnd: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier.fillMaxWidth()) {
        PanelHeading(text = "Look")

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(Space.xs),
        ) {
            LookCatalog.looks.forEach { entry ->
                PanelChip(
                    label = entry.label,
                    selected = entry.id == look.id,
                    description = String.format(Locale.ROOT, "%s look", entry.label),
                    onClick = { onApply(ChangeFactory.look(entry.id)) },
                )
            }
        }

        PanelHeading(text = "Strength")

        PanelSlider(
            label = "Strength",
            value = look.strength,
            range = LookStrengthRange,
            onValueChange = { value -> onApply(ChangeFactory.lookStrength(value)) },
            onGestureStart = onGestureStart,
            onGestureEnd = onGestureEnd,
        )
    }
}
