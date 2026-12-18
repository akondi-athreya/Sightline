package app.sightline.edit.specs

/**
 * The individual facts a Specs block is allowed to state.
 *
 * The formatter never reads a field that is not named in a [SpecsStyle] line, so a
 * style is also the whitelist of what may appear on the frame.
 */
enum class SpecsField {
    /** `24mm`, or `4.3mm` below 10 mm. */
    FOCAL_LENGTH,

    /** `f/1.8`, or `f/2` when the value is a whole stop. */
    APERTURE,

    /** `1/250`, `2s`. */
    SHUTTER,

    /** `ISO 100`. */
    ISO,

    /** The lens name, truncated. */
    LENS,

    /** The body or camera name, truncated. */
    DEVICE,
}

/**
 * Describes the shape of the printed Specs block: which facts go on which line, how
 * items inside a line are separated, and how long a free-text label may be.
 *
 * WHY a style object instead of branching inside the formatter: the frame has three
 * layouts that differ only in *arrangement*, never in *content rules*. Keeping the
 * arrangement as data means the absence policy, the number formatting and the
 * separator hygiene are implemented exactly once and cannot drift between styles.
 *
 * Lines are ordered, and so are the fields inside each line, so the output is fully
 * determined by the style. A line whose fields are all absent is dropped entirely
 * rather than printed blank, which is what keeps a two-line layout from looking like
 * a broken three-line one.
 *
 * The defaults below are the shipped presets; a caller may build its own style (for
 * example a four-line layout for a tall frame) without touching the formatter.
 */
data class SpecsStyle(
    /** Ordered lines; each line is an ordered list of the fields allowed on it. */
    val lines: List<List<SpecsField>>,
    /** Text placed between two items on the same line. */
    val separator: String = MIDDLE_DOT,
    /** Text placed between two lines. */
    val lineSeparator: String = "\n",
    /** Hard cap, in characters, for a rendered device name. */
    val maxDeviceChars: Int = DEFAULT_LABEL_CHARS,
    /** Hard cap, in characters, for a rendered lens name. */
    val maxLensChars: Int = DEFAULT_LABEL_CHARS,
) {
    init {
        // A blank separator would silently glue two facts into one token ("ISO 1001/250"),
        // which is exactly the kind of unreadable output this formatter exists to prevent.
        require(separator.isNotEmpty()) { "separator must not be empty" }
        require(maxDeviceChars >= 1) { "maxDeviceChars must be at least 1" }
        require(maxLensChars >= 1) { "maxLensChars must be at least 1" }
    }

    companion object {
        /** Middle dot, spaced on both sides: the exposure-strip convention. */
        const val MIDDLE_DOT: String = " \u00B7 "

        /**
         * Longest free-text label we print, in characters.
         *
         * 24 characters fits the frame's label column at the smallest supported
         * print size. Real model names ("Pixel 8 Pro", "iPhone 15 Pro Max") fit
         * whole; marketing strings such as "SAMSUNG Galaxy S24 Ultra 5G (SM-S928B)"
         * do not, and are cut rather than allowed to push the block out of the frame.
         */
        const val DEFAULT_LABEL_CHARS: Int = 24

        /**
         * Everything on one line, middle-dot separated: `24mm · f/1.8 · 1/250 · ISO 100 · Sightline X1`.
         *
         * The default for the wide frame, and the layout used wherever vertical
         * space is tight.
         */
        val COMPACT: SpecsStyle = SpecsStyle(
            lines = listOf(
                listOf(
                    SpecsField.FOCAL_LENGTH,
                    SpecsField.APERTURE,
                    SpecsField.SHUTTER,
                    SpecsField.ISO,
                    SpecsField.LENS,
                    SpecsField.DEVICE,
                ),
            ),
        )

        /**
         * Up to three short lines: optics, exposure, body.
         *
         * ```
         * 24mm · f/1.8
         * 1/250 · ISO 100
         * Sightline X1
         * ```
         *
         * Grouping is semantic rather than positional: focal length and aperture
         * belong to the lens, shutter and ISO to the exposure, lens and device to the
         * body. A missing group disappears, so a body-only shot prints one line and
         * the block still reads as deliberate.
         */
        val STACKED: SpecsStyle = SpecsStyle(
            lines = listOf(
                listOf(SpecsField.FOCAL_LENGTH, SpecsField.APERTURE),
                listOf(SpecsField.SHUTTER, SpecsField.ISO),
                listOf(SpecsField.LENS, SpecsField.DEVICE),
            ),
        )

        /**
         * Optics only: focal length and aperture, nothing else.
         *
         * Used on small prints and thumbnails, where "how wide, how fast" is the only
         * question a viewer asks of the strip. Because it deliberately drops shutter,
         * ISO and the body, it can legitimately render nothing at all for a shot that
         * has only those facts; callers must honour the empty string.
         */
        val MINIMAL: SpecsStyle = SpecsStyle(
            lines = listOf(
                listOf(SpecsField.FOCAL_LENGTH, SpecsField.APERTURE),
            ),
        )
    }
}
