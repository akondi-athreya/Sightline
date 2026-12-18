package app.sightline.feature_develop.hsl

import app.sightline.edit.recipe.EditRecipe
import app.sightline.edit.recipe.HslBand
import app.sightline.edit.recipe.HslMixer
import app.sightline.feature_develop.DevelopState

/**
 * The eight bands of the HSL mixer.
 *
 * The order is the order the user sees them in, and it follows the colour wheel
 * so that neighbouring swatches are perceptually adjacent. [key] is the short
 * form used in undo coalescing keys and must stay stable.
 */
enum class HslBandId(val key: String, val label: String) {
    Red("red", "Red"),
    Orange("orange", "Orange"),
    Yellow("yellow", "Yellow"),
    Green("green", "Green"),
    Aqua("aqua", "Aqua"),
    Blue("blue", "Blue"),
    Purple("purple", "Purple"),
    Magenta("magenta", "Magenta");

    /** The band's current values in [mixer]. */
    fun readFrom(mixer: HslMixer): HslBand = when (this) {
        Red -> mixer.red
        Orange -> mixer.orange
        Yellow -> mixer.yellow
        Green -> mixer.green
        Aqua -> mixer.aqua
        Blue -> mixer.blue
        Purple -> mixer.purple
        Magenta -> mixer.magenta
    }

    /**
     * [mixer] with this band replaced by [value], and every other band untouched.
     *
     * Written as one exhaustive `when` so that adding a ninth band to the recipe
     * is a compile error here rather than a silently ignored control.
     */
    fun writeInto(mixer: HslMixer, value: HslBand): HslMixer = when (this) {
        Red -> mixer.copy(red = value)
        Orange -> mixer.copy(orange = value)
        Yellow -> mixer.copy(yellow = value)
        Green -> mixer.copy(green = value)
        Aqua -> mixer.copy(aqua = value)
        Blue -> mixer.copy(blue = value)
        Purple -> mixer.copy(purple = value)
        Magenta -> mixer.copy(magenta = value)
    }
}

/** The three axes of a band, in the order they are shown. */
enum class HslChannel(val key: String, val label: String) {
    Hue("h", "Hue"),
    Saturation("s", "Saturation"),
    Luminance("l", "Luminance");

    /** The band's value on this axis. */
    fun read(band: HslBand): Float = when (this) {
        Hue -> band.h
        Saturation -> band.s
        Luminance -> band.l
    }

    /** [band] with only this axis changed. */
    fun write(band: HslBand, value: Float): HslBand = when (this) {
        Hue -> band.copy(h = value)
        Saturation -> band.copy(s = value)
        Luminance -> band.copy(l = value)
    }
}

/**
 * One slider move inside one band.
 *
 * [coalesceKey] is `"hsl:<band>:<axis>"`, for example `"hsl:red:s"`. A drag on
 * the red saturation slider produces hundreds of these and they all share that
 * key, so the undo stack folds them into a single entry; a drag on the green
 * saturation slider has a different key and therefore starts a new entry even if
 * it happens in the same gesture, which is what makes undo feel like it is
 * undoing the control the user actually touched.
 *
 * [value] is clamped to -1..1 here rather than at the call site: the recipe's
 * contract is that a band value is a normalised offset, and a slider that
 * overshoots its own range because of a fling must not be able to write an
 * out-of-contract value into the recipe.
 */
data class HslChange(
    val band: HslBandId,
    val channel: HslChannel,
    val value: Float,
) : DevelopState.RecipeChange {

    override val coalesceKey: String
        get() = "hsl:${band.key}:${channel.key}"

    override fun applyTo(recipe: EditRecipe): EditRecipe {
        val clamped = if (value.isNaN()) 0f else value.coerceIn(-1f, 1f)
        val mixer = recipe.color.hsl
        val current = band.readFrom(mixer)
        val updated = channel.write(current, clamped)
        return recipe.copy(color = recipe.color.copy(hsl = band.writeInto(mixer, updated)))
    }
}

/**
 * Puts one band back to neutral, as a single undoable step.
 *
 * This is a separate change type rather than three [HslChange]s because a reset
 * must be one undo entry and must not coalesce with a drag that happens to have
 * the same key - [coalesceKey] is null for exactly that reason.
 */
data class HslBandReset(
    val band: HslBandId,
) : DevelopState.RecipeChange {

    override val coalesceKey: String?
        get() = null

    override fun applyTo(recipe: EditRecipe): EditRecipe {
        val mixer = recipe.color.hsl
        return recipe.copy(color = recipe.color.copy(hsl = band.writeInto(mixer, NeutralBand)))
    }

    private companion object {
        val NeutralBand = HslBand(h = 0f, s = 0f, l = 0f)
    }
}
