package app.sightline.edit

import java.util.Locale

enum class EditGroup { LIGHT, COLOUR, FILM }

/** Everything the user can turn. 0 changes nothing; [signed] knobs also go down to -1. */
enum class Knob(val label: String, val group: EditGroup, val signed: Boolean = true) {
    BRIGHTNESS("Brightness", EditGroup.LIGHT),
    CONTRAST("Contrast", EditGroup.LIGHT),
    HIGHLIGHTS("Bright parts", EditGroup.LIGHT),
    SHADOWS("Dark parts", EditGroup.LIGHT),

    COLOUR("Colour", EditGroup.COLOUR),
    WARMTH("Warmth", EditGroup.COLOUR),
    TINT("Green to pink", EditGroup.COLOUR),
    REDS("Reds", EditGroup.COLOUR),
    YELLOWS("Yellows", EditGroup.COLOUR),
    GREENS("Greens", EditGroup.COLOUR),
    BLUES("Blues", EditGroup.COLOUR),

    FADE("Faded", EditGroup.FILM, signed = false),
    GRAIN("Grain", EditGroup.FILM, signed = false),
    GLOW("Glow", EditGroup.FILM, signed = false),
    EDGES("Dark edges", EditGroup.FILM, signed = false);

    val least: Float get() = if (signed) -1f else 0f
}

/** A ready-made style: a starting point for every knob. */
enum class Look(val label: String, val knobs: Map<Knob, Float>) {
    NONE("As taken", emptyMap()),
    GOLDEN("Golden", mapOf(Knob.WARMTH to 0.45f, Knob.BRIGHTNESS to 0.08f, Knob.CONTRAST to 0.12f, Knob.YELLOWS to 0.2f, Knob.GLOW to 0.25f)),
    BOLD("Bold", mapOf(Knob.CONTRAST to 0.35f, Knob.COLOUR to 0.35f, Knob.SHADOWS to 0.1f, Knob.BLUES to 0.15f)),
    SOFT("Soft", mapOf(Knob.CONTRAST to -0.25f, Knob.SHADOWS to 0.35f, Knob.HIGHLIGHTS to -0.25f, Knob.COLOUR to -0.1f, Knob.GLOW to 0.35f)),
    FILM("Old film", mapOf(Knob.FADE to 0.55f, Knob.WARMTH to 0.18f, Knob.COLOUR to -0.2f, Knob.GREENS to -0.25f, Knob.GRAIN to 0.45f, Knob.EDGES to 0.25f)),
    COOL("Cool", mapOf(Knob.WARMTH to -0.35f, Knob.CONTRAST to 0.15f, Knob.COLOUR to -0.1f, Knob.BLUES to 0.2f)),
    NIGHT("Night", mapOf(Knob.SHADOWS to 0.3f, Knob.HIGHLIGHTS to -0.45f, Knob.WARMTH to -0.15f, Knob.CONTRAST to 0.15f, Knob.COLOUR to 0.15f, Knob.EDGES to 0.2f)),
    GREY("Black & white", mapOf(Knob.COLOUR to -1f, Knob.CONTRAST to 0.25f, Knob.GRAIN to 0.2f));
}

/**
 * What was done to one photo. The original file is never touched, so an edit can always be changed
 * or taken back.
 */
data class PhotoEdit(val look: Look = Look.NONE, val turned: Map<Knob, Float> = emptyMap()) {

    /** What the user turned [knob] to, on top of the look. */
    fun turnedTo(knob: Knob): Float = turned[knob] ?: 0f

    /** The look and the user's own turn together. */
    operator fun get(knob: Knob): Float =
        ((look.knobs[knob] ?: 0f) + turnedTo(knob)).coerceIn(knob.least, 1f)

    fun with(knob: Knob, value: Float): PhotoEdit {
        val safe = if (value.isFinite()) value.coerceIn(-1f, 1f) else 0f
        return copy(turned = if (safe == 0f) turned - knob else turned + (knob to safe))
    }

    val changesNothing: Boolean get() = Knob.entries.all { this[it] == 0f }

    /** One line of text, kept with the photo. */
    fun toText(): String = buildString {
        append("look=").append(look.name.lowercase(Locale.ROOT))
        for ((knob, value) in turned.toSortedMap()) {
            append(' ').append(knob.name.lowercase(Locale.ROOT)).append('=').append(String.format(Locale.ROOT, "%.3f", value))
        }
    }

    companion object {
        /** Reads [toText]; words it doesn't know are skipped, so a bad line never loses a photo. */
        fun fromText(text: String): PhotoEdit {
            var edit = PhotoEdit()
            for (part in text.trim().split(' ')) {
                val name = part.substringBefore('=').uppercase(Locale.ROOT)
                val value = part.substringAfter('=', "")
                if (name == "LOOK") {
                    Look.entries.firstOrNull { it.name == value.uppercase(Locale.ROOT) }?.let { edit = edit.copy(look = it) }
                } else {
                    val knob = Knob.entries.firstOrNull { it.name == name } ?: continue
                    value.toFloatOrNull()?.let { edit = edit.with(knob, it) }
                }
            }
            return edit
        }
    }
}
