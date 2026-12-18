package app.sightline.edit.specs

import app.sightline.edit.recipe.ShotMeta
import kotlin.math.floor

/**
 * Renders EXIF-style capture metadata as the typographic "Specs" block printed on a
 * photo frame, for example `24mm · f/1.8 · 1/250 · ISO 100 · Sightline X1`.
 *
 * ## Why this exists
 *
 * A photograph may arrive with all seven metadata fields filled in, with three, or
 * with none at all (an image re-shared through a chat app loses its EXIF entirely).
 * The frame still has to look intentional in every one of those cases. The failure
 * mode this class is built to make impossible is printing "ISO null", "f/0.0" or a
 * dangling separator on someone's photograph.
 *
 * ## Absence policy
 *
 * [ShotMeta] defaults every field to `""` or `0`, so **`0` and `""` mean "not
 * known"** and never "zero". A field is printed only when it carries a value that can
 * be stated truthfully:
 *
 * - `focalLengthMm` must be finite and `> 0`; it must also survive rendering, so a
 *   value that would round to `0mm` (anything below 0.05 mm) is dropped instead.
 * - `fNumber` must be finite and `> 0`, and must render as at least `f/0.1`.
 * - `iso` must be `> 0`.
 * - `shutter` must parse as a plausible exposure time (see [formatShutter]).
 * - `lens` and `device` must be non-blank after whitespace normalisation.
 * - `capturedAt` is intentionally **not** rendered here: the date is drawn by a
 *   separate frame element, and this block is the exposure strip.
 *
 * When nothing survives, [format] returns the empty string. That is the signal to the
 * caller to draw no block at all; this class never invents filler such as
 * "Unknown camera", because filler is a claim about the photo that is not true.
 *
 * ## Determinism and locale
 *
 * Every method is pure: the output depends only on the arguments. There is no clock,
 * no randomness, no mutable state, and no `String.format`. Numbers are assembled from
 * integer arithmetic (see [renderTenths]), so the decimal mark is always `.` and a
 * German or French default locale cannot turn `f/1.8` into `f/1,8`.
 */
object SpecsFormatter {

    /**
     * Largest magnitude, in the field's own unit, that we are willing to print.
     *
     * Anything beyond this is corrupt metadata rather than a real capture, and
     * rendering it would either overflow the fixed-point conversion or produce a
     * number that cannot fit the frame.
     */
    private const val MAX_PLAUSIBLE_VALUE: Float = 100_000f

    /** Appended to a label that had to be shortened. */
    private const val ELLIPSIS: String = "\u2026"

    /**
     * Characters that must not sit immediately before the ellipsis, because they only
     * make sense in front of something: a bare `f/` or a trailing dash reads as a bug.
     */
    private val DANGLING_TAIL_CHARS: CharArray = charArrayOf(' ', '\u00B7', '/', '-', ',', '.')

    /** Matches one or more whitespace characters, for label normalisation. */
    private val WHITESPACE_RUN: Regex = Regex("\\s+")

    /**
     * A shutter speed we are prepared to echo: `1/250`, `2`, `0.5`, optionally with a
     * seconds unit. Anything else (empty, "null", "auto", "unknown") is not a fact we
     * can state, so it is treated as absent.
     */
    private val SHUTTER_PATTERN: Regex = Regex(
        pattern = "^([0-9]+(?:\\.[0-9]+)?)(?:\\s*/\\s*([0-9]+(?:\\.[0-9]+)?))?\\s*(?:s|sec|secs)?$",
        option = RegexOption.IGNORE_CASE,
    )

    /**
     * Renders [meta] in the given [style].
     *
     * @return the block's text with no leading, trailing or doubled separators, or the
     *   empty string when no field in [style] has a value. Lines that would be empty
     *   are omitted, so a [SpecsStyle.STACKED] block shrinks from three lines to two
     *   or one as metadata goes missing.
     */
    fun format(meta: ShotMeta, style: SpecsStyle = SpecsStyle.COMPACT): String {
        val renderedLines = ArrayList<String>(style.lines.size)
        for (fields in style.lines) {
            val tokens = ArrayList<String>(fields.size)
            for (field in fields) {
                val token = renderField(field, meta, style)
                // Guard the join: a blank token would produce a doubled separator.
                if (token.isNotEmpty()) {
                    tokens.add(token)
                }
            }
            if (tokens.isNotEmpty()) {
                renderedLines.add(tokens.joinToString(style.separator))
            }
        }
        return renderedLines.joinToString(style.lineSeparator)
    }

    /**
     * True when at least one fact in [meta] is renderable in *any* style.
     *
     * The caller uses this to reserve or release the frame's label area. It is
     * deliberately style-independent: the layout decision must not flicker as the user
     * switches between [SpecsStyle.COMPACT] and [SpecsStyle.MINIMAL].
     */
    fun hasContent(meta: ShotMeta): Boolean {
        return formatFocalLength(meta.focalLengthMm).isNotEmpty() ||
            formatAperture(meta.fNumber).isNotEmpty() ||
            formatShutter(meta.shutter).isNotEmpty() ||
            formatIso(meta.iso).isNotEmpty() ||
            meta.lens.isNotBlank() ||
            meta.device.isNotBlank()
    }

    /**
     * `24mm`, or `4.3mm` below 10 mm.
     *
     * Focal lengths of 10 mm and above are printed as whole millimetres because that
     * is the precision the number actually carries; below 10 mm a whole millimetre is
     * a large relative error, so one decimal is kept. A trailing `.0` is dropped, so
     * 8 mm prints as `8mm` and not `8.0mm`.
     *
     * No 35 mm equivalent is ever printed: the sensor size is not known here, and
     * inventing one would be a fabricated fact.
     *
     * @return the formatted token, or `""` when the value is absent, non-finite, or
     *   too small to render.
     */
    fun formatFocalLength(focalLengthMm: Float): String {
        if (!focalLengthMm.isFinite() || focalLengthMm <= 0f || focalLengthMm > MAX_PLAUSIBLE_VALUE) {
            return ""
        }
        if (focalLengthMm >= 10f) {
            val wholeMm = floor(focalLengthMm + 0.5f).toInt()
            if (wholeMm <= 0) {
                return ""
            }
            return "${wholeMm}mm"
        }
        val decimalMm = renderTenths(focalLengthMm)
        if (decimalMm.isEmpty()) {
            return ""
        }
        return "${decimalMm}mm"
    }

    /**
     * `f/1.8`, and `f/2` rather than `f/2.0` for a whole stop.
     *
     * Values are rounded half away from zero to one decimal, so 1.75 becomes `f/1.8`.
     * The trailing `.0` is dropped because a whole f-number is exact and the extra
     * digit implies precision the metadata does not have.
     *
     * @return the formatted token, or `""` when the value is absent, non-finite, or
     *   would round to `f/0`.
     */
    fun formatAperture(fNumber: Float): String {
        if (!fNumber.isFinite() || fNumber <= 0f || fNumber > MAX_PLAUSIBLE_VALUE) {
            return ""
        }
        val number = renderTenths(fNumber)
        if (number.isEmpty()) {
            return ""
        }
        return "f/$number"
    }

    /**
     * `ISO 100`, or `""` when the sensitivity is unknown.
     *
     * ISO is a positive integer in every real file; a zero or negative reading is a
     * missing-value sentinel, not a real sensitivity, so it is dropped.
     */
    fun formatIso(iso: Int): String {
        if (iso <= 0) {
            return ""
        }
        return "ISO $iso"
    }

    /**
     * Normalises an exposure-time string to `1/250` or `2s`.
     *
     * The value is echoed rather than recomputed, because the shooter's chosen display
     * form ("1/250" rather than "0.004") is part of the reading. Normalisation removes
     * surrounding whitespace and the space around the slash, converts a bare number to
     * seconds (`2` and `2 sec` become `2s`), and drops the unit on a fraction, where it
     * is redundant (`1/250s` becomes `1/250`).
     *
     * Anything that is not a positive number, or not a number at all ("auto", "null",
     * "unknown"), is treated as absent. A zero or negative duration is not an exposure
     * time, so `0.0` is dropped rather than printed.
     *
     * @return the formatted token, or `""` when the string holds no usable duration.
     */
    fun formatShutter(shutter: String): String {
        val trimmed = shutter.trim()
        if (trimmed.isEmpty()) {
            return ""
        }
        val match = SHUTTER_PATTERN.matchEntire(trimmed) ?: return ""
        val numeratorText = match.groupValues[1]
        val numerator = numeratorText.toDoubleOrNull() ?: return ""
        if (!numerator.isFinite() || numerator <= 0.0) {
            return ""
        }
        val denominatorText = match.groupValues[2]
        if (denominatorText.isEmpty()) {
            return "${numeratorText}s"
        }
        val denominator = denominatorText.toDoubleOrNull() ?: return ""
        if (!denominator.isFinite() || denominator <= 0.0) {
            return ""
        }
        return "$numeratorText/$denominatorText"
    }

    /**
     * Collapses whitespace, trims, and shortens [text] to at most [maxChars] characters.
     *
     * WHY: the block is set in a fixed-width column on the frame. A 40-character
     * marketing model name would otherwise overflow the frame or force the whole block
     * to re-flow, so labels are cut at the stated cap and marked with an ellipsis.
     *
     * The result is never longer than [maxChars]: the ellipsis is counted inside the
     * budget. The cut backs off to the last word boundary when that keeps at least half
     * the budget, because a mid-word cut can leave a meaningless stub such as
     * `Sightline Prime 24mm f/` on the frame. Trailing punctuation that would dangle
     * before the ellipsis is removed. A label that is one unbroken word still gets the
     * full budget rather than being cut down to nothing.
     *
     * @return the normalised label, or `""` when [text] is blank.
     */
    fun truncateLabel(text: String, maxChars: Int): String {
        val limit = if (maxChars < 1) 1 else maxChars
        val collapsed = text.trim().replace(WHITESPACE_RUN, " ")
        if (collapsed.isEmpty()) {
            return ""
        }
        if (collapsed.length <= limit) {
            return collapsed
        }
        if (limit == 1) {
            return ELLIPSIS
        }
        val budget = limit - 1
        val rawHead = collapsed.substring(0, budget)
        val lastSpace = rawHead.lastIndexOf(' ')
        val wordSafeHead = if (lastSpace >= budget / 2) rawHead.substring(0, lastSpace) else rawHead
        val head = wordSafeHead.trimEnd(*DANGLING_TAIL_CHARS)
        if (head.isEmpty()) {
            // Nothing but separators fitted the budget; fall back to a hard cut so the
            // label still carries at least one visible character.
            val hardHead = collapsed.substring(0, limit)
            return hardHead.trimEnd(*DANGLING_TAIL_CHARS)
        }
        return head + ELLIPSIS
    }

    /**
     * Formats a positive value as a decimal with at most one fractional digit,
     * dropping a trailing zero.
     *
     * WHY integer arithmetic instead of `String.format`: `String.format` is
     * locale-sensitive and would emit `f/1,8` under a German default locale, which is
     * not the design. Building the string from the rounded tenths makes the output
     * locale-proof and keeps the rounding rule in one place.
     *
     * Rounding is half up, written as `floor(v + 0.5)` on purpose: `kotlin.math.round`
     * rounds ties to even, which would turn 4.25 mm into `4.2mm` and 1.75 into `f/1.8`
     * by coincidence rather than by rule. Every value reaching here is positive, so
     * half up is the whole rule and no sign handling is needed.
     *
     * @return `"2"` for 2.0, `"1.8"` for 1.75, or `""` when the value cannot be
     *   rendered as a positive number.
     */
    private fun renderTenths(value: Float): String {
        val tenths = floor(value * 10f + 0.5f)
        if (!tenths.isFinite() || tenths > MAX_PLAUSIBLE_VALUE) {
            return ""
        }
        val scaled = tenths.toInt()
        // Zero means the value is below the printed resolution; printing "0" would
        // produce "f/0" or "0mm", so the field is treated as absent instead.
        if (scaled <= 0) {
            return ""
        }
        val whole = scaled / 10
        val fraction = scaled % 10
        if (fraction == 0) {
            return whole.toString()
        }
        return "$whole.$fraction"
    }

    /** Renders a single field, returning `""` when the field has no printable value. */
    private fun renderField(field: SpecsField, meta: ShotMeta, style: SpecsStyle): String {
        return when (field) {
            SpecsField.FOCAL_LENGTH -> formatFocalLength(meta.focalLengthMm)
            SpecsField.APERTURE -> formatAperture(meta.fNumber)
            SpecsField.SHUTTER -> formatShutter(meta.shutter)
            SpecsField.ISO -> formatIso(meta.iso)
            SpecsField.LENS -> truncateLabel(meta.lens, style.maxLensChars)
            SpecsField.DEVICE -> truncateLabel(meta.device, style.maxDeviceChars)
        }
    }
}
