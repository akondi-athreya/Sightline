package app.sightline.feature_develop.panels

import app.sightline.edit.recipe.EditRecipe
import app.sightline.edit.recipe.EffectsRecipe
import app.sightline.feature_develop.RecipeChange

/**
 * The one place that turns "a control moved" into a [RecipeChange].
 *
 * WHY A FACTORY AND NOT A CHANGE CLASS PER PANEL. Effects, Looks and Frame each draw a handful of
 * sliders and chips, and every one of them has to answer the same two questions: which field of the
 * recipe does this write, and what [RecipeChange.coalesceKey] does it carry? Answering that inside
 * each panel is how editors end up with two sliders sharing a coalescing key - dragging one then
 * the other inside a single gesture collapses both into one undo entry, so undo jumps back over an
 * edit the user never expected to lose. Concentrating both answers here means there is exactly one
 * list of keys to check, and the check is a unit test rather than a review reading three files.
 *
 * WHY THIS FILE HAS NO COMPOSE IMPORTS. Everything here is pure: an enum of fields, pure read/write
 * functions on [EffectsRecipe], and data classes that implement [RecipeChange]. That is deliberate.
 * The panels cannot be compiled without the Android and Compose toolchains, but this file can be
 * compiled and exercised with a plain JDK, so the part of the wiring most likely to be wrong - the
 * key uniqueness and the "a change touches only its own field" property - is covered by a test that
 * actually runs. See `ChangeFactoryTest`.
 *
 * WHAT A COALESCING KEY IS FOR. A slider drag emits one change per frame; [DevelopState] keeps one
 * undo entry per gesture and uses the key to tell "the next frame of the same drag" from "a
 * different control started moving". A key that repeats across two controls therefore silently
 * merges them, which is the failure this file exists to prevent. Keys are derived from the recipe
 * path they write (`effects.grain.amount`, `look.strength`, `frame.margin`) rather than from a
 * control's label, because the path is already unique by construction: two controls that write the
 * same path are the same control, and two that write different paths cannot collide.
 *
 * WHY DISCRETE CHANGES CARRY A NULL KEY. Picking a look, picking a frame and flipping the date
 * stamp are whole actions, not drags: every application is a separate thing the user did, so each
 * deserves its own undo entry even if one arrives in the middle of an open drag gesture. A null key
 * is exactly that instruction to [DevelopState].
 */

/** Section prefix of the keys that write `EditRecipe.effects`. */
private const val EffectsSection: String = "effects"

/**
 * Builds a coalescing key from a recipe section and the path inside it.
 *
 * WHY THIS IS A FUNCTION AND NOT A STRING LITERAL AT EACH CALL SITE: the shape of the key
 * (`section.path`) is the whole contract, and a test asserts that every key the panels can emit is
 * distinct. One function means the shape is decided once; if it ever needs a version prefix, that
 * is a single edit and every key moves together.
 *
 * @param section the recipe block, e.g. `effects`.
 * @param path the dotted path inside that block, e.g. `grain.amount`.
 */
fun coalesceKeyFor(section: String, path: String): String = section + "." + path

/**
 * Key of the Looks strength slider.
 *
 * Public because the test walks every key the panels can emit and needs to see this one; it is not
 * built by [EffectAmount] because the Looks strength is not an effect amount.
 */
const val LookStrengthKey: String = "look.strength"

/** Key of the Frame margin slider. Public for the same reason as [LookStrengthKey]. */
const val FrameMarginKey: String = "frame.margin"

/**
 * Every effect amount the Effects panel can move, as a nameable handle on one field of
 * [EffectsRecipe].
 *
 * WHY AN ENUM: the panel draws eight identical rows that differ only in which field they read and
 * write. Without this, the difference would live in eight copies of a lambda, and a copy-paste slip
 * (grain's row writing halation) would be invisible in review. Here the field is data, so [read]
 * and [write] are the only places a field is named, and a test can walk the enum and assert that
 * each control moves exactly one value.
 *
 * WHY ONLY THE AMOUNTS (plus grain size). The sub-parameters - halation radius and threshold, glow
 * radius, leak hue, the effect seeds, motion angle and length, vignette radius and feather - are
 * tuning knobs for the renderer, not decisions a user makes in an editor. Exposing them now would
 * be eight more rows of scroll for effects nobody can judge on an unrendered preview. They stay at
 * their recipe defaults, and the panel is honest about being amounts-only.
 *
 * WHY `path` MIRRORS THE RECIPE FIELD NAMES. The coalescing key is derived from it, so a rename in
 * the recipe should show up here as a rename too; and reading `grain.amount` next to
 * `GRAIN_AMOUNT` makes a mis-wired entry obvious at a glance.
 *
 * [write] uses `copy` rather than constructing an [EffectsRecipe] from scratch: the other seven
 * effects must survive a change to the eighth, which is exactly the property a positional
 * constructor call gets wrong the day a field is added.
 */
enum class EffectAmount(
    /** The word shown beside the slider. */
    val label: String,
    /** Dotted path inside [EffectsRecipe], also the tail of [coalesceKey]. */
    val path: String,
) {

    /** How much grain is mixed over the image. */
    GRAIN_AMOUNT("Grain", "grain.amount"),

    /** Grain cell size. The only non-"amount" control: grain size is a look, not a quantity. */
    GRAIN_SIZE("Grain size", "grain.size"),

    /** Red-orange bloom around highlights. */
    HALATION_AMOUNT("Halation", "halation.amount"),

    /** Diffused bloom over highlights. */
    GLOW_AMOUNT("Glow", "glow.amount"),

    /** Corner darkening. */
    VIGNETTE_AMOUNT("Vignette", "vignette.amount"),

    /** The coloured light-leak gradient. */
    LEAK_AMOUNT("Light leak", "leak.amount"),

    /** Emulated film scratches. */
    SCRATCHES_AMOUNT("Scratches", "scratches.amount"),

    /** Emulated dust and hairs. */
    DUST_AMOUNT("Dust", "dust.amount");

    /** The undo-coalescing key for this control. Unique by construction; see the file KDoc. */
    val coalesceKey: String
        get() = coalesceKeyFor(EffectsSection, path)

    /** The current value of this control in [effects]. */
    fun read(effects: EffectsRecipe): Float = when (this) {
        GRAIN_AMOUNT -> effects.grain.amount
        GRAIN_SIZE -> effects.grain.size
        HALATION_AMOUNT -> effects.halation.amount
        GLOW_AMOUNT -> effects.glow.amount
        VIGNETTE_AMOUNT -> effects.vignette.amount
        LEAK_AMOUNT -> effects.leak.amount
        SCRATCHES_AMOUNT -> effects.scratches.amount
        DUST_AMOUNT -> effects.dust.amount
    }

    /** A copy of [effects] with this control's field replaced by [value], everything else kept. */
    fun write(effects: EffectsRecipe, value: Float): EffectsRecipe = when (this) {
        GRAIN_AMOUNT -> effects.copy(grain = effects.grain.copy(amount = value))
        GRAIN_SIZE -> effects.copy(grain = effects.grain.copy(size = value))
        HALATION_AMOUNT -> effects.copy(halation = effects.halation.copy(amount = value))
        GLOW_AMOUNT -> effects.copy(glow = effects.glow.copy(amount = value))
        VIGNETTE_AMOUNT -> effects.copy(vignette = effects.vignette.copy(amount = value))
        LEAK_AMOUNT -> effects.copy(leak = effects.leak.copy(amount = value))
        SCRATCHES_AMOUNT -> effects.copy(scratches = effects.scratches.copy(amount = value))
        DUST_AMOUNT -> effects.copy(dust = effects.dust.copy(amount = value))
    }
}

/**
 * Moves one effect amount.
 *
 * The key is per field, not per panel, so two effect sliders can never be collapsed into one
 * another even if a future input device manages to drive both at once.
 */
data class EffectAmountChange(
    val control: EffectAmount,
    val value: Float,
) : RecipeChange {

    // An initialiser rather than a getter body: inside `get()`, the identifier `control` is fine,
    // but a property named `field` would be the soft keyword for the backing field and would
    // silently refer to itself. Naming the property `control` keeps that trap out of the file.
    override val coalesceKey: String = control.coalesceKey

    override fun applyTo(recipe: EditRecipe): EditRecipe =
        recipe.copy(effects = control.write(recipe.effects, value))
}

/**
 * Moves the Looks strength slider.
 *
 * Strength is a continuous 0..1 amount, so it coalesces; the look *id* does not (see
 * [LookIdChange]).
 */
data class LookStrengthChange(
    val value: Float,
) : RecipeChange {

    override val coalesceKey: String = LookStrengthKey

    override fun applyTo(recipe: EditRecipe): EditRecipe =
        recipe.copy(look = recipe.look.copy(strength = value))
}

/**
 * Picks a look by id.
 *
 * WHY THE KEY IS NULL: choosing a look is one tap that changes the whole picture. Every tap is its
 * own undo entry, even one that lands while a strength drag is still open - collapsing a look pick
 * into the preceding drag would make undo restore the strength but keep the look, which is not a
 * state the user ever chose.
 */
data class LookIdChange(
    val id: String,
) : RecipeChange {

    override val coalesceKey: String? = null

    override fun applyTo(recipe: EditRecipe): EditRecipe =
        recipe.copy(look = recipe.look.copy(id = id))
}

/**
 * Moves the frame margin slider.
 *
 * The margin is a fraction of the shorter side, so it coalesces like any other drag. The style and
 * the date stamp do not: they are picks and a switch.
 */
data class FrameMarginChange(
    val value: Float,
) : RecipeChange {

    override val coalesceKey: String = FrameMarginKey

    override fun applyTo(recipe: EditRecipe): EditRecipe =
        recipe.copy(frame = recipe.frame.copy(margin = value))
}

/**
 * Picks a frame style by its [app.sightline.edit.frame.FrameStyle.id], or
 * [app.sightline.edit.frame.FrameStyle.ID_NONE] for no frame.
 *
 * Only the id is written. Margin and date stamp survive a style change because they are separate
 * decisions the user made, and re-picking a frame must not silently reset them.
 */
data class FrameStyleChange(
    val id: String,
) : RecipeChange {

    override val coalesceKey: String? = null

    override fun applyTo(recipe: EditRecipe): EditRecipe =
        recipe.copy(frame = recipe.frame.copy(id = id))
}

/** Turns the burned-in date stamp on or off, keeping its font and format. */
data class DateStampEnabledChange(
    val enabled: Boolean,
) : RecipeChange {

    override val coalesceKey: String? = null

    override fun applyTo(recipe: EditRecipe): EditRecipe =
        recipe.copy(frame = recipe.frame.copy(dateStamp = recipe.frame.dateStamp.copy(enabled = enabled)))
}

/**
 * Picks the date stamp's pattern.
 *
 * The recipe stores the pattern string, not a compiled formatter, so this writes a string the
 * renderer will interpret. An unknown pattern in a recipe from a newer build is the renderer's
 * problem to degrade, not the UI's to validate.
 */
data class DateStampFormatChange(
    val format: String,
) : RecipeChange {

    override val coalesceKey: String? = null

    override fun applyTo(recipe: EditRecipe): EditRecipe =
        recipe.copy(frame = recipe.frame.copy(dateStamp = recipe.frame.dateStamp.copy(format = format)))
}

/**
 * The panels' single entry point for building changes.
 *
 * WHY AN OBJECT ON TOP OF THE DATA CLASSES: the panels call these functions, so the exact class
 * each control produces is a detail of this file. Swapping an implementation (say, a change that
 * writes several fields for a "grain preset") then touches one function instead of every panel.
 */
object ChangeFactory {

    /**
     * Every coalescing key the develop panels can emit.
     *
     * Exists so a test can assert the whole set is distinct without re-listing the controls: the
     * test compares this set against the keys it derives from [EffectAmount] plus the two named
     * keys, so a new control that forgets to appear here fails the test instead of shipping.
     */
    val coalescingKeys: Set<String> = buildSet {
        EffectAmount.entries.forEach { control -> add(control.coalesceKey) }
        add(LookStrengthKey)
        add(FrameMarginKey)
    }

    /** Moves one effect amount to [value]. */
    fun effect(control: EffectAmount, value: Float): RecipeChange =
        EffectAmountChange(control = control, value = value)

    /** Moves the look strength to [value]. */
    fun lookStrength(value: Float): RecipeChange = LookStrengthChange(value = value)

    /** Selects the look with [id], or [LookCatalog.NoneId] for no look. */
    fun look(id: String): RecipeChange = LookIdChange(id = id)

    /** Moves the frame margin to [value]. */
    fun frameMargin(value: Float): RecipeChange = FrameMarginChange(value = value)

    /** Selects the frame style with [id], or `FrameStyle.ID_NONE` for no frame. */
    fun frameStyle(id: String): RecipeChange = FrameStyleChange(id = id)

    /** Turns the date stamp on or off. */
    fun dateStampEnabled(enabled: Boolean): RecipeChange =
        DateStampEnabledChange(enabled = enabled)

    /** Selects the date stamp's pattern. */
    fun dateStampFormat(format: String): RecipeChange = DateStampFormatChange(format = format)
}
