package app.sightline.feature_develop.curve

import app.sightline.edit.recipe.CurvePoint
import app.sightline.edit.recipe.CurveSet
import app.sightline.edit.recipe.EditRecipe
import app.sightline.feature_develop.DevelopState

/**
 * The four editable curves of the Color tool.
 *
 * [key] is the short form used in undo coalescing keys, so it must stay stable
 * across releases - an undo stack is not persisted today, but the keys are
 * written into logs and tests as the identity of a curve.
 */
enum class CurveChannel(val key: String, val label: String, val description: String) {
    Rgb("rgb", "RGB", "RGB curve"),
    Red("r", "R", "Red curve"),
    Green("g", "G", "Green curve"),
    Blue("b", "B", "Blue curve"),
}

/** The control points that [this] curve set uses for [channel]. */
fun CurveSet.pointsFor(channel: CurveChannel): List<CurvePoint> = when (channel) {
    CurveChannel.Rgb -> rgb
    CurveChannel.Red -> r
    CurveChannel.Green -> g
    CurveChannel.Blue -> b
}

/**
 * A whole-channel replacement of one curve's control points.
 *
 * Curves are replaced rather than patched because a curve edit is already
 * computed by [CurveMath] as a new list - sending the list is cheaper and less
 * error prone than replaying an add/move/remove operation against a recipe the
 * change may not have seen.
 *
 * [pointIndex] is the control point the user is holding, or null when the change
 * did not come from a drag (a tap-to-add or a long-press-to-remove). It exists
 * only to build the coalesce key: dragging point 3 on the RGB curve must merge
 * with itself into one undo entry, but must not merge with a drag of point 4, and
 * an add or a remove must always be its own entry.
 */
data class CurveChange(
    val channel: CurveChannel,
    val points: List<CurvePoint>,
    val pointIndex: Int? = null,
) : DevelopState.RecipeChange {

    override val coalesceKey: String?
        get() = if (pointIndex == null) null else "curve:${channel.key}:$pointIndex"

    override fun applyTo(recipe: EditRecipe): EditRecipe {
        val curves = recipe.color.curves
        val updated = when (channel) {
            CurveChannel.Rgb -> curves.copy(rgb = points)
            CurveChannel.Red -> curves.copy(r = points)
            CurveChannel.Green -> curves.copy(g = points)
            CurveChannel.Blue -> curves.copy(b = points)
        }
        return recipe.copy(color = recipe.color.copy(curves = updated))
    }
}
