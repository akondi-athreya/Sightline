package app.sightline.edit.specs

import app.sightline.edit.recipe.ShotMeta
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

/**
 * Tests for [SpecsFormatter] and [SpecsStyle].
 *
 * The heart of the suite is [presenceMatrix_*]: seven metadata fields, each present or
 * absent, gives 2^7 = 128 cases. Each matrix test loops all 128 and asserts a property
 * that must hold for every one of them, in all three shipped styles.
 */
class SpecsFormatterTest {

    private companion object {
        const val ISO_VALUE: Int = 100
        const val SHUTTER_VALUE: String = "1/250"
        const val F_NUMBER_VALUE: Float = 1.8f
        const val FOCAL_VALUE: Float = 24f
        const val LENS_VALUE: String = "Sightline 24mm f/1.8"
        const val DEVICE_VALUE: String = "Sightline X1"
        const val CAPTURED_AT_VALUE: String = "2026-12-18T09:15:00Z"

        const val MIDDLE_DOT: String = "\u00B7"
        const val CASE_COUNT: Int = 128

        /** Every string this formatter must never print, on any input. */
        val FORBIDDEN_LITERALS: List<String> = listOf("null", "NaN", "Infinity", "0.0")

        /**
         * A slash with no digit after it. Every legitimate slash in this block is either
         * the aperture mark (`f/1.8`) or a fraction (`1/250`), so a slash that is not
         * followed by a digit is a dangling separator.
         */
        val BARE_SLASH: Regex = Regex("/(?![0-9])")

        val ALL_STYLES: List<SpecsStyle> = listOf(
            SpecsStyle.COMPACT,
            SpecsStyle.STACKED,
            SpecsStyle.MINIMAL,
        )

        fun fullMeta(): ShotMeta = ShotMeta(
            capturedAt = CAPTURED_AT_VALUE,
            iso = ISO_VALUE,
            shutter = SHUTTER_VALUE,
            fNumber = F_NUMBER_VALUE,
            focalLengthMm = FOCAL_VALUE,
            lens = LENS_VALUE,
            device = DEVICE_VALUE,
        )

        /**
         * Builds the case for one bitmask. Bit 0 is capturedAt, bit 1 iso, bit 2 shutter,
         * bit 3 fNumber, bit 4 focalLengthMm, bit 5 lens, bit 6 device. A set bit means
         * the field carries a real value; a clear bit leaves the [ShotMeta] default,
         * which is exactly how an imported photo with missing EXIF arrives.
         */
        fun metaForMask(mask: Int): ShotMeta = ShotMeta(
            capturedAt = if (mask and 1 != 0) CAPTURED_AT_VALUE else "",
            iso = if (mask and 2 != 0) ISO_VALUE else 0,
            shutter = if (mask and 4 != 0) SHUTTER_VALUE else "",
            fNumber = if (mask and 8 != 0) F_NUMBER_VALUE else 0f,
            focalLengthMm = if (mask and 16 != 0) FOCAL_VALUE else 0f,
            lens = if (mask and 32 != 0) LENS_VALUE else "",
            device = if (mask and 64 != 0) DEVICE_VALUE else "",
        )

        /** Independent expectation for COMPACT, built without touching the formatter. */
        fun expectedCompact(mask: Int): String {
            val parts = ArrayList<String>()
            if (mask and 16 != 0) parts.add("24mm")
            if (mask and 8 != 0) parts.add("f/1.8")
            if (mask and 4 != 0) parts.add("1/250")
            if (mask and 2 != 0) parts.add("ISO 100")
            if (mask and 32 != 0) parts.add(LENS_VALUE)
            if (mask and 64 != 0) parts.add(DEVICE_VALUE)
            return parts.joinToString(" \u00B7 ")
        }

        /** Independent expectation for STACKED: optics, then exposure, then body. */
        fun expectedStacked(mask: Int): String {
            val lines = ArrayList<String>()
            val optics = ArrayList<String>()
            if (mask and 16 != 0) optics.add("24mm")
            if (mask and 8 != 0) optics.add("f/1.8")
            if (optics.isNotEmpty()) lines.add(optics.joinToString(" \u00B7 "))

            val exposure = ArrayList<String>()
            if (mask and 4 != 0) exposure.add("1/250")
            if (mask and 2 != 0) exposure.add("ISO 100")
            if (exposure.isNotEmpty()) lines.add(exposure.joinToString(" \u00B7 "))

            val body = ArrayList<String>()
            if (mask and 32 != 0) body.add(LENS_VALUE)
            if (mask and 64 != 0) body.add(DEVICE_VALUE)
            if (body.isNotEmpty()) lines.add(body.joinToString(" \u00B7 "))

            return lines.joinToString("\n")
        }

        /** Independent expectation for MINIMAL: focal length and aperture only. */
        fun expectedMinimal(mask: Int): String {
            val parts = ArrayList<String>()
            if (mask and 16 != 0) parts.add("24mm")
            if (mask and 8 != 0) parts.add("f/1.8")
            return parts.joinToString(" \u00B7 ")
        }
    }

    // ---------------------------------------------------------------- full metadata

    @Test
    fun compact_rendersFullMetadataOnOneLine() {
        assertEquals(
            "24mm \u00B7 f/1.8 \u00B7 1/250 \u00B7 ISO 100 \u00B7 Sightline 24mm f/1.8 \u00B7 Sightline X1",
            SpecsFormatter.format(fullMeta(), SpecsStyle.COMPACT),
        )
    }

    @Test
    fun stacked_rendersFullMetadataOnThreeSemanticLines() {
        assertEquals(
            "24mm \u00B7 f/1.8\n1/250 \u00B7 ISO 100\nSightline 24mm f/1.8 \u00B7 Sightline X1",
            SpecsFormatter.format(fullMeta(), SpecsStyle.STACKED),
        )
    }

    @Test
    fun minimal_rendersOnlyOptics() {
        assertEquals("24mm \u00B7 f/1.8", SpecsFormatter.format(fullMeta(), SpecsStyle.MINIMAL))
    }

    // ------------------------------------------------------------------ sparse input

    @Test
    fun onlyIso_printsOnCompactAndStackedButNotMinimal() {
        val meta = ShotMeta(iso = 400)
        assertEquals("ISO 400", SpecsFormatter.format(meta, SpecsStyle.COMPACT))
        assertEquals("ISO 400", SpecsFormatter.format(meta, SpecsStyle.STACKED))
        assertEquals("", SpecsFormatter.format(meta, SpecsStyle.MINIMAL))
        assertTrue(SpecsFormatter.hasContent(meta))
    }

    @Test
    fun onlyAperture_printsWithoutAnySeparator() {
        val meta = ShotMeta(fNumber = 1.8f)
        assertEquals("f/1.8", SpecsFormatter.format(meta, SpecsStyle.COMPACT))
        assertEquals("f/1.8", SpecsFormatter.format(meta, SpecsStyle.STACKED))
        assertEquals("f/1.8", SpecsFormatter.format(meta, SpecsStyle.MINIMAL))
    }

    @Test
    fun onlyDevice_printsAsTheWholeBlock() {
        val meta = ShotMeta(device = "Pixel 8 Pro")
        assertEquals("Pixel 8 Pro", SpecsFormatter.format(meta, SpecsStyle.COMPACT))
        assertEquals("Pixel 8 Pro", SpecsFormatter.format(meta, SpecsStyle.STACKED))
        assertEquals("", SpecsFormatter.format(meta, SpecsStyle.MINIMAL))
    }

    @Test
    fun allAbsent_returnsEmptyStringInEveryStyle() {
        val empty = ShotMeta()
        for (style in ALL_STYLES) {
            assertEquals("", SpecsFormatter.format(empty, style))
        }
        assertFalse(SpecsFormatter.hasContent(empty))
    }

    @Test
    fun capturedAtAlone_isNotPartOfTheSpecsBlock() {
        // The date is drawn by a separate frame element; the strip is exposure only.
        val meta = ShotMeta(capturedAt = CAPTURED_AT_VALUE)
        for (style in ALL_STYLES) {
            assertEquals("", SpecsFormatter.format(meta, style))
        }
        assertFalse(SpecsFormatter.hasContent(meta))
    }

    @Test
    fun stacked_dropsEmptyLinesSoTheBlockShrinksCleanly() {
        val meta = ShotMeta(iso = 100, device = "Sightline X1")
        assertEquals("ISO 100\nSightline X1", SpecsFormatter.format(meta, SpecsStyle.STACKED))
    }

    // --------------------------------------------------------------------- aperture

    @Test
    fun aperture_wholeStopDropsTrailingZero() {
        assertEquals("f/2", SpecsFormatter.formatAperture(2.0f))
        assertEquals("f/8", SpecsFormatter.formatAperture(8.0f))
    }

    @Test
    fun aperture_roundsHalfUpToOneDecimal() {
        assertEquals("f/1.8", SpecsFormatter.formatAperture(1.75f))
        assertEquals("f/1.4", SpecsFormatter.formatAperture(1.4f))
        assertEquals("f/2.8", SpecsFormatter.formatAperture(2.8f))
        assertEquals("f/11", SpecsFormatter.formatAperture(11f))
    }

    @Test
    fun aperture_zeroOrNegativeIsOmitted() {
        assertEquals("", SpecsFormatter.formatAperture(0f))
        assertEquals("", SpecsFormatter.formatAperture(-2.8f))
        assertEquals("", SpecsFormatter.format(ShotMeta(fNumber = 0f), SpecsStyle.COMPACT))
    }

    @Test
    fun aperture_belowPrintResolutionIsOmittedRatherThanRenderedAsZero() {
        // 0.04 would round to f/0, which is not a real aperture.
        assertEquals("", SpecsFormatter.formatAperture(0.04f))
    }

    // -------------------------------------------------------------------------- ISO

    @Test
    fun iso_positiveIsPrefixed() {
        assertEquals("ISO 100", SpecsFormatter.formatIso(100))
        assertEquals("ISO 6400", SpecsFormatter.formatIso(6400))
    }

    @Test
    fun iso_zeroOrNegativeIsOmitted() {
        assertEquals("", SpecsFormatter.formatIso(0))
        assertEquals("", SpecsFormatter.formatIso(-5))
        assertEquals("", SpecsFormatter.format(ShotMeta(iso = -5), SpecsStyle.COMPACT))
    }

    // ----------------------------------------------------------------- focal length

    @Test
    fun focalLength_atOrAboveTenRoundsToWholeMillimetres() {
        assertEquals("24mm", SpecsFormatter.formatFocalLength(24f))
        assertEquals("25mm", SpecsFormatter.formatFocalLength(24.6f))
        assertEquals("35mm", SpecsFormatter.formatFocalLength(35f))
    }

    @Test
    fun focalLength_belowTenKeepsOneDecimalAndDropsTrailingZero() {
        assertEquals("4.3mm", SpecsFormatter.formatFocalLength(4.25f))
        assertEquals("8mm", SpecsFormatter.formatFocalLength(8f))
        assertEquals("5.5mm", SpecsFormatter.formatFocalLength(5.5f))
    }

    @Test
    fun focalLength_zeroNegativeOrTinyIsOmitted() {
        assertEquals("", SpecsFormatter.formatFocalLength(0f))
        assertEquals("", SpecsFormatter.formatFocalLength(-24f))
        assertEquals("", SpecsFormatter.formatFocalLength(0.04f))
    }

    // ---------------------------------------------------------------------- shutter

    @Test
    fun shutter_passesThroughAndNormalises() {
        assertEquals("1/250", SpecsFormatter.formatShutter("1/250"))
        assertEquals("1/250", SpecsFormatter.formatShutter("  1/250 "))
        assertEquals("1/250", SpecsFormatter.formatShutter("1 / 250"))
        assertEquals("1/250", SpecsFormatter.formatShutter("1/250s"))
        assertEquals("2s", SpecsFormatter.formatShutter("2s"))
        assertEquals("2s", SpecsFormatter.formatShutter("2 sec"))
        assertEquals("2s", SpecsFormatter.formatShutter("2"))
        assertEquals("0.5s", SpecsFormatter.formatShutter("0.5"))
        assertEquals("1/2.5", SpecsFormatter.formatShutter("1/2.5"))
    }

    @Test
    fun shutter_emptyOrUnparseableIsOmitted() {
        assertEquals("", SpecsFormatter.formatShutter(""))
        assertEquals("", SpecsFormatter.formatShutter("   "))
        assertEquals("", SpecsFormatter.formatShutter("null"))
        assertEquals("", SpecsFormatter.formatShutter("auto"))
        assertEquals("", SpecsFormatter.formatShutter("unknown"))
        assertEquals("", SpecsFormatter.formatShutter("1/0"))
        assertEquals("", SpecsFormatter.formatShutter("0"))
        assertEquals("", SpecsFormatter.formatShutter("0.0"))
        assertEquals("", SpecsFormatter.formatShutter("1/250 1/500"))
    }

    // ------------------------------------------------------------ device and lens

    @Test
    fun device_sixtyCharacterNameIsTruncatedToTheStatedLimit() {
        val longName = "Sightline Ultra Pro Max Camera Module Special Edition 2026 X"
        assertEquals(60, longName.length)
        val rendered = SpecsFormatter.format(ShotMeta(device = longName), SpecsStyle.COMPACT)
        assertTrue(rendered.length <= SpecsStyle.DEFAULT_LABEL_CHARS)
        assertTrue(rendered.endsWith("\u2026"))
        // Cut back to a word boundary: 19 characters plus the ellipsis.
        assertEquals("Sightline Ultra Pro\u2026", rendered)
    }

    @Test
    fun lens_isTruncatedAndWhitespaceCollapsed() {
        val longLens = "Sightline   Prime    24mm   f/1.8   ASPH   Limited"
        val rendered = SpecsFormatter.format(ShotMeta(lens = longLens), SpecsStyle.COMPACT)
        // The cut must not leave a dangling "f/" in front of the ellipsis.
        assertEquals("Sightline Prime 24mm\u2026", rendered)
        assertTrue(rendered.length <= SpecsStyle.DEFAULT_LABEL_CHARS)
        assertFalse(rendered.endsWith("/\u2026"))
    }

    @Test
    fun singleUnbrokenWordStillGetsTheFullBudget() {
        val rendered = SpecsFormatter.truncateLabel("X".repeat(40), SpecsStyle.DEFAULT_LABEL_CHARS)
        assertEquals(SpecsStyle.DEFAULT_LABEL_CHARS, rendered.length)
        assertEquals("X".repeat(23) + "\u2026", rendered)
    }

    @Test
    fun shortLabelIsNotTouchedAndBlankLabelIsOmitted() {
        assertEquals("Pixel 8 Pro", SpecsFormatter.truncateLabel("  Pixel   8   Pro  ", 24))
        assertEquals("", SpecsFormatter.truncateLabel("   ", 24))
        assertEquals("", SpecsFormatter.format(ShotMeta(device = "   ", lens = ""), SpecsStyle.COMPACT))
    }

    // ------------------------------------------------------- NaN, Infinity, absurd

    @Test
    fun nanAndInfinityAreTreatedAsAbsent() {
        val nanMeta = ShotMeta(fNumber = Float.NaN, focalLengthMm = Float.NaN)
        for (style in ALL_STYLES) {
            assertEquals("", SpecsFormatter.format(nanMeta, style))
        }

        val infiniteMeta = ShotMeta(fNumber = Float.POSITIVE_INFINITY, focalLengthMm = Float.NEGATIVE_INFINITY)
        for (style in ALL_STYLES) {
            assertEquals("", SpecsFormatter.format(infiniteMeta, style))
        }

        assertEquals("", SpecsFormatter.formatAperture(Float.NaN))
        assertEquals("", SpecsFormatter.formatAperture(Float.POSITIVE_INFINITY))
        assertEquals("", SpecsFormatter.formatFocalLength(Float.NaN))
        assertEquals("", SpecsFormatter.formatFocalLength(Float.NEGATIVE_INFINITY))
    }

    @Test
    fun absurdMagnitudesAreDroppedInsteadOfOverflowingTheLayout() {
        assertEquals("", SpecsFormatter.formatAperture(1.0e9f))
        assertEquals("", SpecsFormatter.formatFocalLength(1.0e9f))
    }

    // -------------------------------------------------------------- 128-case matrix

    @Test
    fun presenceMatrix_neverPrintsForbiddenLiterals() {
        for (mask in 0 until CASE_COUNT) {
            val meta = metaForMask(mask)
            for (style in ALL_STYLES) {
                val output = SpecsFormatter.format(meta, style)
                for (literal in FORBIDDEN_LITERALS) {
                    assertFalse(
                        "mask=$mask style=$style printed '$literal': [$output]",
                        output.contains(literal),
                    )
                }
                assertFalse(
                    "mask=$mask style=$style printed a bare slash: [$output]",
                    BARE_SLASH.containsMatchIn(output),
                )
            }
        }
    }

    @Test
    fun presenceMatrix_hasNoLeadingTrailingOrDoubledSeparators() {
        for (mask in 0 until CASE_COUNT) {
            val meta = metaForMask(mask)
            for (style in ALL_STYLES) {
                val output = SpecsFormatter.format(meta, style)
                assertSeparatorHygiene(output, style, "mask=$mask")
            }
        }
    }

    @Test
    fun presenceMatrix_matchesIndependentlyBuiltExpectations() {
        for (mask in 0 until CASE_COUNT) {
            val meta = metaForMask(mask)
            assertEquals("COMPACT mask=$mask", expectedCompact(mask), SpecsFormatter.format(meta, SpecsStyle.COMPACT))
            assertEquals("STACKED mask=$mask", expectedStacked(mask), SpecsFormatter.format(meta, SpecsStyle.STACKED))
            assertEquals("MINIMAL mask=$mask", expectedMinimal(mask), SpecsFormatter.format(meta, SpecsStyle.MINIMAL))
        }
    }

    @Test
    fun presenceMatrix_isEmptyExactlyWhenNoRenderableFieldIsPresent() {
        for (mask in 0 until CASE_COUNT) {
            val meta = metaForMask(mask)
            // Only capturedAt carries no printed fact, so bit 0 alone must yield nothing.
            val anyRenderable = (mask and 0x7E) != 0
            for (style in ALL_STYLES) {
                val output = SpecsFormatter.format(meta, style)
                val hasAny = output.isNotEmpty()
                if (!anyRenderable) {
                    assertFalse("mask=$mask style=$style should be empty: [$output]", hasAny)
                }
                assertEquals("mask=$mask hasContent", anyRenderable, SpecsFormatter.hasContent(meta))
            }
            if (anyRenderable) {
                assertTrue("mask=$mask COMPACT should not be empty", SpecsFormatter.format(meta, SpecsStyle.COMPACT).isNotEmpty())
            }
        }
    }

    @Test
    fun presenceMatrix_isPureAcrossRepeatedCalls() {
        for (mask in 0 until CASE_COUNT) {
            val meta = metaForMask(mask)
            for (style in ALL_STYLES) {
                val first = SpecsFormatter.format(meta, style)
                val second = SpecsFormatter.format(meta, style)
                val third = SpecsFormatter.format(metaForMask(mask), style)
                assertEquals("mask=$mask style=$style", first, second)
                assertEquals("mask=$mask style=$style", first, third)
            }
        }
    }

    @Test
    fun presenceMatrix_stackedNeverExceedsThreeLines() {
        for (mask in 0 until CASE_COUNT) {
            val output = SpecsFormatter.format(metaForMask(mask), SpecsStyle.STACKED)
            if (output.isEmpty()) {
                continue
            }
            val lines = output.split("\n")
            assertTrue("mask=$mask produced ${lines.size} lines", lines.size <= 3)
            for (line in lines) {
                assertTrue("mask=$mask produced a blank line: [$output]", line.isNotBlank())
            }
        }
    }

    @Test
    fun presenceMatrix_neverPrintsFillerText() {
        val filler = listOf("Unknown camera", "Unknown", "No EXIF", "N/A", "---")
        for (mask in 0 until CASE_COUNT) {
            val output = SpecsFormatter.format(metaForMask(mask), SpecsStyle.COMPACT)
            for (text in filler) {
                assertFalse("mask=$mask printed filler '$text': [$output]", output.contains(text))
            }
        }
    }

    // ------------------------------------------------------------ locale and purity

    @Test
    fun outputIsLocaleIndependent() {
        val original = Locale.getDefault()
        try {
            Locale.setDefault(Locale.GERMANY)
            assertEquals("f/1.8", SpecsFormatter.formatAperture(1.8f))
            assertEquals("4.3mm", SpecsFormatter.formatFocalLength(4.25f))
            assertEquals(
                "24mm \u00B7 f/1.8 \u00B7 1/250 \u00B7 ISO 100 \u00B7 Sightline 24mm f/1.8 \u00B7 Sightline X1",
                SpecsFormatter.format(fullMeta(), SpecsStyle.COMPACT),
            )
            assertFalse(SpecsFormatter.format(fullMeta(), SpecsStyle.COMPACT).contains(","))
        } finally {
            Locale.setDefault(original)
        }
    }

    @Test
    fun formatDefaultsToCompact() {
        assertEquals(
            SpecsFormatter.format(fullMeta(), SpecsStyle.COMPACT),
            SpecsFormatter.format(fullMeta()),
        )
    }

    @Test
    fun styleRejectsAnEmptySeparator() {
        var threw = false
        try {
            SpecsStyle(lines = listOf(listOf(SpecsField.ISO)), separator = "")
        } catch (expected: IllegalArgumentException) {
            threw = true
        }
        assertTrue("a blank separator must be rejected", threw)
    }

    // -------------------------------------------------------------------- helpers

    /**
     * Asserts that [output] contains no leading, trailing or doubled separator, no
     * blank line, and no stray whitespace at either end.
     */
    private fun assertSeparatorHygiene(output: String, style: SpecsStyle, label: String) {
        if (output.isEmpty()) {
            return
        }
        assertFalse("$label leading whitespace: [$output]", output != output.trim())
        assertFalse("$label doubled space: [$output]", output.contains("  "))
        assertFalse("$label starts with separator: [$output]", output.startsWith(style.separator))
        assertFalse("$label ends with separator: [$output]", output.endsWith(style.separator))
        assertFalse("$label doubled separator: [$output]", output.contains(style.separator + style.separator))
        assertFalse("$label starts with a line separator: [$output]", output.startsWith(style.lineSeparator))
        assertFalse("$label ends with a line separator: [$output]", output.endsWith(style.lineSeparator))

        for (line in output.split(style.lineSeparator)) {
            assertTrue("$label blank line: [$output]", line.isNotBlank())
            assertFalse("$label line starts with dot: [$line]", line.startsWith(MIDDLE_DOT))
            assertFalse("$label line ends with dot: [$line]", line.endsWith(MIDDLE_DOT))
            val parts = line.split(style.separator)
            for (part in parts) {
                assertTrue("$label empty token: [$line]", part.isNotEmpty())
                assertEquals("$label padded token: [$line]", part.trim(), part)
            }
        }
    }
}
