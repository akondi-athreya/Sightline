package app.sightline.edit.frame

import java.util.Locale

/**
 * The six frames Sightline promises, and everything the compositor needs to know about each one.
 *
 * ## Why the style carries numbers, not just a colour
 *
 * A frame is not "a coloured border". It is a *proportion* plus a colour plus a rule about what
 * gets printed in the margin. Keeping those as data on the enum means [FrameLayout] can compute the
 * geometry from the style alone, with no `when (style)` branch anywhere that could drift out of step
 * with a sibling branch. Adding a seventh frame later is one entry here.
 *
 * ## Why [marginScale] is a multiplier and not the margin itself
 *
 * The margin is a *user* decision — `FrameRecipe.margin`, default 0.06 — and the style is a
 * *product* decision about how much of that margin that frame wants. Multiplying the two keeps one
 * slider in the UI that behaves sensibly across all six frames, instead of six private sliders that
 * the user never sees. [PLAIN] sets it to zero, which is what makes "plain" mean full-bleed no
 * matter what the recipe's margin says.
 *
 * ## Why [bottomMarginRatio] is the whole point of [PAPER]
 *
 * A real darkroom print is not evenly bordered: the paper is cut with a wider base so the image sits
 * optically centred and the mount can be signed. That asymmetry is the single visual cue that reads
 * as "print" rather than "phone screenshot with a white edge", which is why it is a first-class
 * field here and not a decoration the compositor invents.
 *
 * All geometry derived from these values is in **image pixels**, never in dp. See [FrameLayout].
 */
enum class FrameStyle(
    /**
     * Stable string written into `FrameRecipe.id`. Never change an existing one: recipes already
     * saved on disk refer to frames by this value.
     */
    val id: String,

    /** Border fill, as a packed ARGB int. `0x00000000` for [PLAIN], which draws no border at all. */
    val borderArgb: Int,

    /** Colour for burned-in text (Specs block, date stamp). Ignored by styles that print nothing. */
    val textArgb: Int,

    /**
     * Multiplier applied to the recipe's margin for this style.
     *
     * Zero means "this frame has no border": the canvas is the image.
     */
    val marginScale: Float,

    /**
     * How much wider the bottom margin is than the other three sides. `1f` is a symmetric border.
     *
     * This is the print signature. See [PAPER_BOTTOM_RATIO].
     */
    val bottomMarginRatio: Float,

    /** True when this frame reserves margin space for a Specs block. */
    val printsText: Boolean,

    /**
     * True when the border is filled with a tone derived from the photo (the negative) rather than a
     * fixed colour. Only [NEGATIVE] does this.
     */
    val fillsBorderFromInvertedTones: Boolean,
) {

    /**
     * No frame: full-bleed. `marginScale` is zero, so the canvas is exactly the image regardless of
     * what `FrameRecipe.margin` says, and the border colour is fully transparent as a second
     * guarantee that a bug in the margin path cannot paint a coloured edge onto an unframed export.
     */
    PLAIN(
        id = "plain",
        borderArgb = 0x00000000,
        textArgb = 0x00000000,
        marginScale = 0f,
        bottomMarginRatio = 1f,
        printsText = false,
        fillsBorderFromInvertedTones = false,
    ),

    /** The gallery border: an even white margin on all four sides. */
    WHITE(
        id = "white",
        borderArgb = 0xFFFFFFFF.toInt(),
        textArgb = 0xFF101010.toInt(),
        marginScale = 1f,
        bottomMarginRatio = 1f,
        printsText = false,
        fillsBorderFromInvertedTones = false,
    ),

    /**
     * A darkroom print: warm paper stock, and a base 1.6x wider than the other three sides.
     *
     * The warm tone is the app's `SightlineColors.Paper` (0xFFF4F1EA) rather than pure white,
     * because a true-white border on a photo reads as a screen, not as paper.
     */
    PAPER(
        id = "paper",
        borderArgb = 0xFFF4F1EA.toInt(),
        textArgb = 0xFF1A1A1A.toInt(),
        marginScale = 1f,
        bottomMarginRatio = PRINT_BOTTOM_RATIO,
        printsText = false,
        fillsBorderFromInvertedTones = false,
    ),

    /** Museum mount: the photo floats in black, evenly. */
    BLACK(
        id = "black",
        borderArgb = 0xFF000000.toInt(),
        textArgb = 0xFFEDEDEF.toInt(),
        marginScale = 1f,
        bottomMarginRatio = 1f,
        printsText = false,
        fillsBorderFromInvertedTones = false,
    ),

    /**
     * The negative: the border is filled with the photographic inverse of the photo's average tone
     * instead of a fixed colour, so the mount reads as one continuous exposure rather than a frame
     * dropped behind a picture.
     *
     * HOW IT DIFFERS, and why it needs its own margin:
     *  - the border colour is *derived* from the image ([fillsBorderFromInvertedTones]), so the
     *    compositor must sample the bitmap before it can paint; the constant [borderArgb] here is
     *    only the fallback for a bitmap it cannot read;
     *  - the margin is 1.25x every other style's, because an inverted band only reads as a
     *    deliberate mount once it is wide enough to show tone. A thin inverted line looks like a
     *    printing fault, which is the exact opposite of the intent;
     *  - it keeps the asymmetric base, so the inverted area has the same footprint as a print.
     */
    NEGATIVE(
        id = "negative",
        borderArgb = 0xFF000000.toInt(),
        textArgb = 0xFFEDEDEF.toInt(),
        marginScale = 1.25f,
        bottomMarginRatio = PRINT_BOTTOM_RATIO,
        printsText = false,
        fillsBorderFromInvertedTones = true,
    ),

    /**
     * The print that states how it was made: [PAPER] geometry plus a Specs block printed in the
     * wide bottom margin.
     *
     * [printsText] is what reserves that area; [FrameLayout.specsArea] returns an empty rect for
     * every other style, so the compositor cannot accidentally print metadata on a plain border.
     */
    SPECS(
        id = "specs",
        borderArgb = 0xFFFFFFFF.toInt(),
        textArgb = 0xFF101010.toInt(),
        marginScale = 1f,
        bottomMarginRatio = PRINT_BOTTOM_RATIO,
        printsText = true,
        fillsBorderFromInvertedTones = false,
    );

    /**
     * True when the border is wider at the bottom than at the sides and top.
     *
     * Derived rather than stored so it can never disagree with [bottomMarginRatio]. The tolerance
     * exists because ratios arrive as floats: `1.6f` is not exactly 1.6, and a strict `> 1f` would
     * turn a rounding artefact into a silently symmetric print.
     */
    val asymmetric: Boolean
        get() = bottomMarginRatio > 1f + ASYMMETRY_TOLERANCE

    /** Total vertical border as a fraction of the horizontal border: `1 + ratio`. */
    val verticalToHorizontalBorder: Float
        get() = 1f + bottomMarginRatio

    companion object {
        /** `FrameRecipe.id` meaning "no frame". Not a [FrameStyle], because there is nothing to draw. */
        const val ID_NONE: String = "none"

        /**
         * The print ratio: bottom margin is 1.6x each of the other three sides.
         *
         * Chosen because it is the proportion of a hand-cut 8x10 mount — enough base to look
         * deliberate and to hold a caption, not so much that the image looks lost on the paper.
         *
         * The value lives at file level ([PRINT_BOTTOM_RATIO]) because enum entries are constructed
         * before their companion object, so an entry cannot read a companion constant.
         */
        const val PAPER_BOTTOM_RATIO: Float = PRINT_BOTTOM_RATIO

        /** Slack when comparing float ratios to 1. */
        private const val ASYMMETRY_TOLERANCE: Float = 1e-4f

        /**
         * Resolves a stored recipe id to a style.
         *
         * @return the style, or `null` for [ID_NONE], a blank id, or an id this build does not know.
         *   Unknown ids resolve to "no frame" on purpose: a recipe written by a newer build that
         *   names a frame we have not shipped yet must render as the untouched photo, not as a
         *   wrong-but-plausible border. The recipe format's whole contract is that an
         *   unrecognised value degrades to the identity operation.
         */
        fun fromId(id: String): FrameStyle? {
            val key = id.trim().lowercase(Locale.ROOT)
            if (key.isEmpty() || key == ID_NONE) {
                return null
            }
            for (style in values()) {
                if (style.id == key) {
                    return style
                }
            }
            return null
        }
    }
}

/**
 * The shared print ratio, at file level so the enum entries can use it.
 *
 * Kept private and re-exported as [FrameStyle.PAPER_BOTTOM_RATIO] so callers still have one public
 * name for the number and the tests can assert against it.
 */
private const val PRINT_BOTTOM_RATIO: Float = 1.6f
