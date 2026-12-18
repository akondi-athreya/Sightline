package app.sightline.edit.frame

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * Proofs for the frame geometry.
 *
 * These run on a plain JVM with no Android SDK, which is the whole reason [FrameLayout] is pure: the
 * export geometry is the part of the frame feature that a reviewer cannot check by looking at a
 * phone. A border that is 24 dp in the preview and 24 px in the export is invisible to the eye and
 * obvious to a test.
 */
class FrameLayoutTest {

    /** The reference capture: 12 MP, the most common Android sensor output. */
    private val wideWidth = 4032
    private val wideHeight = 3024

    /**
     * WHITE at the recipe default margin, computed by hand.
     *
     * shortEdge = 3024, margin 0.06, style scale 1.0
     *   side   = 3024 * 0.06 = 181.44 -> 181 (round half up)
     *   canvas = 4032 + 2*181 = 4394 wide, 3024 + 181 + 181 = 3386 tall
     *   image  = (181, 181) to (181+4032, 181+3024) = (4213, 3205)
     */
    @Test
    fun whiteFrameAt4032x3024HasHandComputedGeometry() {
        val layout = FrameLayout.compute(wideWidth, wideHeight, FrameStyle.WHITE, 0.06f)

        assertEquals(4394, layout.canvasWidth)
        assertEquals(3386, layout.canvasHeight)
        assertEquals(181, layout.sideMargin)
        assertEquals(181, layout.bottomMargin)
        assertEquals(181, layout.image.left)
        assertEquals(181, layout.image.top)
        assertEquals(4213, layout.image.right)
        assertEquals(3205, layout.image.bottom)
        assertEquals(4032, layout.image.width)
        assertEquals(3024, layout.image.height)
    }

    /**
     * THE PIXELS-NOT-DP TEST.
     *
     * Doubling the image doubles the border in pixels. If the margin were expressed in dp this test
     * could not even be written, because dp has no relation to the image at all.
     *
     * A one-pixel tolerance is deliberate: 3024 * 0.06 rounds to 181 and 6048 * 0.06 rounds to 363,
     * and 363 is 2*181 + 1. The rounding is the point — the ratio is exact, the pixels are whole.
     */
    @Test
    fun marginScalesWithImageSizeNotScreenDensity() {
        val single = FrameLayout.compute(wideWidth, wideHeight, FrameStyle.WHITE, 0.06f)
        val doubled = FrameLayout.compute(wideWidth * 2, wideHeight * 2, FrameStyle.WHITE, 0.06f)

        assertEquals(181, single.sideMargin)
        assertEquals(363, doubled.sideMargin)
        assertTrue(
            "doubled border must be twice the single one within one rounding pixel",
            abs(doubled.sideMargin - 2 * single.sideMargin) <= 1,
        )

        // The ratio to the shorter edge is what is actually constant.
        val singleRatio = single.sideMargin.toFloat() / wideHeight
        val doubledRatio = doubled.sideMargin.toFloat() / (wideHeight * 2)
        assertEquals(0.06f, singleRatio, 0.001f)
        assertEquals(0.06f, doubledRatio, 0.001f)
    }

    /**
     * The print signature: PAPER's base is wider than its top, by exactly the stated ratio.
     *
     * side = 181, bottom = round(181 * 1.6) = round(289.6) = 290.
     */
    @Test
    fun paperHasWiderBottomMarginThanTopByStatedRatio() {
        val layout = FrameLayout.compute(wideWidth, wideHeight, FrameStyle.PAPER, 0.06f)

        assertEquals(181, layout.sideMargin)
        assertEquals(290, layout.bottomMargin)
        assertTrue(
            "the bottom margin must exceed the top margin",
            layout.bottomMargin > layout.image.top,
        )
        val ratio = layout.bottomMargin.toFloat() / layout.sideMargin
        assertEquals(FrameStyle.PAPER_BOTTOM_RATIO, ratio, 0.02f)
        assertTrue(FrameStyle.PAPER.asymmetric)

        // The canvas grows by exactly the extra base, nothing else.
        assertEquals(wideHeight + 181 + 290, layout.canvasHeight)
        assertEquals(wideWidth + 2 * 181, layout.canvasWidth)
    }

    /** SPECS is a print too, so it must share PAPER's geometry exactly. */
    @Test
    fun specsStyleUsesTheSameAsymmetricBaseAsPaper() {
        val paper = FrameLayout.compute(wideWidth, wideHeight, FrameStyle.PAPER, 0.06f)
        val specs = FrameLayout.compute(wideWidth, wideHeight, FrameStyle.SPECS, 0.06f)

        assertEquals(paper.canvasWidth, specs.canvasWidth)
        assertEquals(paper.canvasHeight, specs.canvasHeight)
        assertEquals(paper.image, specs.image)
        assertEquals(paper.sideMargin, specs.sideMargin)
        assertEquals(paper.bottomMargin, specs.bottomMargin)
    }

    /** The symmetric styles must stay symmetric, or the "print" look stops being special. */
    @Test
    fun symmetricStylesHaveEqualMarginsOnAllFourSides() {
        for (style in listOf(FrameStyle.WHITE, FrameStyle.BLACK)) {
            val layout = FrameLayout.compute(wideWidth, wideHeight, style, 0.06f)
            assertFalse("$style must not be asymmetric", style.asymmetric)
            assertEquals("$style top", layout.sideMargin, layout.image.top)
            assertEquals("$style left", layout.sideMargin, layout.image.left)
            assertEquals(
                "$style right",
                layout.sideMargin,
                layout.canvasWidth - layout.image.right,
            )
            assertEquals(
                "$style bottom",
                layout.sideMargin,
                layout.canvasHeight - layout.image.bottom,
            )
        }
    }

    /**
     * Every style, every shape: the photo is fully inside the canvas, in whole pixels, and the
     * canvas is exactly the photo plus the border on each side.
     */
    @Test
    fun everyStyleKeepsImageFullyInsideCanvasInWholePixels() {
        val shapes = listOf(wideWidth to wideHeight, 3000 to 3000, 2160 to 3840, 100 to 4000)
        for (style in FrameStyle.values()) {
            for ((width, height) in shapes) {
                val layout = FrameLayout.compute(width, height, style, 0.06f)
                val label = "$style ${width}x$height"

                assertFalse("$label must not be degenerate", layout.isZero)
                assertTrue("$label image starts at or after 0,0", layout.image.left >= 0 && layout.image.top >= 0)
                assertTrue(
                    "$label image ends inside the canvas",
                    layout.image.right <= layout.canvasWidth &&
                        layout.image.bottom <= layout.canvasHeight,
                )
                assertTrue("$label image is inside the canvas rect", layout.image.isInside(layout.canvas))

                // Whole pixels: the canvas is the sum of the photo and the integer borders, with
                // nothing left over. A fractional border would show up here as an off-by-one.
                assertEquals(
                    "$label horizontal pixels balance",
                    layout.canvasWidth,
                    layout.image.width + layout.image.left + (layout.canvasWidth - layout.image.right),
                )
                assertEquals(
                    "$label vertical pixels balance",
                    layout.canvasHeight,
                    layout.image.height + layout.image.top + (layout.canvasHeight - layout.image.bottom),
                )
                // The photo keeps its exact pixel size; framing must never resample the image.
                assertEquals("$label photo width preserved", width, layout.image.width)
                assertEquals("$label photo height preserved", height, layout.image.height)
            }
        }
    }

    /**
     * THE OVERLAP TEST.
     *
     * For all six styles and all three recipe aspect labels, the Specs area must sit clear of the
     * photo. This is the property that a fixed `sp` offset would break: the band is derived from the
     * photo's own bottom edge, so it moves with the frame instead of with the screen.
     */
    @Test
    fun specsAreaNeverOverlapsImageForAnyStyleOrAspect() {
        val shapes = listOf(
            "3:4" to (3000 to 4000),
            "1:1" to (3000 to 3000),
            "9:16" to (2160 to 3840),
        )
        for (style in FrameStyle.values()) {
            for ((aspect, size) in shapes) {
                val layout = FrameLayout.compute(size.first, size.second, style, 0.06f)
                val area = layout.specsArea(style)
                val label = "$style $aspect"

                if (area.isEmpty) {
                    // Only legitimate when the style prints nothing or the band is a hairline.
                    assertTrue(
                        "$label: an empty specs area is only allowed when nothing is printed",
                        !style.printsText || layout.bottomMargin < 4,
                    )
                    continue
                }
                assertFalse("$label specs area must not touch the photo", area.overlaps(layout.image))
                assertTrue("$label specs area sits below the photo", area.top >= layout.image.bottom)
                assertTrue("$label specs area is inside the canvas", area.isInside(layout.canvas))
            }
        }
    }

    /** Only the style that prints text may reserve a text area. */
    @Test
    fun nonPrintingStylesReserveNoSpecsArea() {
        for (style in FrameStyle.values()) {
            val layout = FrameLayout.compute(wideWidth, wideHeight, style, 0.06f)
            val area = layout.specsArea(style)
            if (style.printsText) {
                assertFalse("$style prints text and must reserve room", area.isEmpty)
            } else {
                assertTrue("$style prints nothing and must reserve nothing", area.isEmpty)
            }
        }
    }

    /** The date stamp shares the same band, so it is subject to the same no-overlap rule. */
    @Test
    fun textAreaSitsBelowThePhotoForStylesWithABottomBand() {
        for (style in listOf(FrameStyle.PAPER, FrameStyle.SPECS, FrameStyle.NEGATIVE)) {
            val layout = FrameLayout.compute(wideWidth, wideHeight, style, 0.06f)
            val area = layout.textArea(style, layout.canvasWidth, layout.canvasHeight)
            assertFalse("$style must have room for text", area.isEmpty)
            assertFalse("$style text must not touch the photo", area.overlaps(layout.image))
            assertTrue("$style text is inside the canvas", area.isInside(layout.canvas))
        }
    }

    /** A zero-size image cannot be framed, and must not throw. */
    @Test
    fun zeroSizedImageReturnsZeroLayout() {
        for (style in FrameStyle.values()) {
            val layout = FrameLayout.compute(0, 0, style, 0.06f)
            assertEquals(FrameLayout.ZERO, layout)
            assertTrue(layout.isZero)
            assertEquals(0, layout.canvasWidth)
            assertEquals(0, layout.canvasHeight)
            assertTrue(layout.image.isEmpty)
            assertTrue(layout.specsArea(style).isEmpty)
        }
    }

    /** A negative, NaN or infinite margin is a gesture in progress, not a crash. */
    @Test
    fun invalidMarginsReturnZeroLayout() {
        for (style in FrameStyle.values()) {
            assertEquals("$style negative", FrameLayout.ZERO, FrameLayout.compute(wideWidth, wideHeight, style, -0.06f))
            assertEquals("$style NaN", FrameLayout.ZERO, FrameLayout.compute(wideWidth, wideHeight, style, Float.NaN))
            assertEquals(
                "$style infinite",
                FrameLayout.ZERO,
                FrameLayout.compute(wideWidth, wideHeight, style, Float.POSITIVE_INFINITY),
            )
        }
        // One bad dimension is enough.
        assertEquals(FrameLayout.ZERO, FrameLayout.compute(0, 3024, FrameStyle.WHITE, 0.06f))
        assertEquals(FrameLayout.ZERO, FrameLayout.compute(4032, -1, FrameStyle.WHITE, 0.06f))
    }

    /** PLAIN ignores the recipe margin entirely: full bleed, always. */
    @Test
    fun plainStyleIsAlwaysFullBleed() {
        for (margin in listOf(0f, 0.06f, 0.5f)) {
            val layout = FrameLayout.compute(wideWidth, wideHeight, FrameStyle.PLAIN, margin)
            assertEquals(wideWidth, layout.canvasWidth)
            assertEquals(wideHeight, layout.canvasHeight)
            assertEquals(0, layout.sideMargin)
            assertEquals(0, layout.bottomMargin)
            assertEquals(Rect(0, 0, wideWidth, wideHeight), layout.image)
        }
    }

    /** A zero margin on a bordered style is full bleed too, but still a valid layout. */
    @Test
    fun zeroMarginProducesFullBleedLayout() {
        val layout = FrameLayout.compute(wideWidth, wideHeight, FrameStyle.WHITE, 0f)
        assertEquals(wideWidth, layout.canvasWidth)
        assertEquals(wideHeight, layout.canvasHeight)
        assertEquals(Rect(0, 0, wideWidth, wideHeight), layout.image)
        assertFalse(layout.isZero)
        assertTrue(layout.specsArea(FrameStyle.SPECS).isEmpty)
    }

    /**
     * A margin far too large for the image is clamped to half the short edge.
     *
     * Past that point the border would be wider than the photo itself and the export becomes a mat
     * with a stamp in it. The clamp is what keeps a slider dragged to its maximum from producing a
     * 1900 px canvas around a 100 px thumbnail.
     */
    @Test
    fun oversizedMarginIsClampedToHalfTheShortEdge() {
        val layout = FrameLayout.compute(100, 100, FrameStyle.WHITE, 0.9f)
        assertFalse(layout.isZero)
        assertEquals(49, layout.sideMargin)
        assertEquals(100, layout.image.width)
        assertEquals(100, layout.image.height)
        assertEquals(198, layout.canvasWidth)
        assertTrue(layout.image.isInside(layout.canvas))
    }

    /** NEGATIVE asks for more room than WHITE, because an inverted band needs width to read. */
    @Test
    fun negativeStyleReservesMoreMarginThanWhite() {
        val negative = FrameLayout.compute(wideWidth, wideHeight, FrameStyle.NEGATIVE, 0.06f)
        val white = FrameLayout.compute(wideWidth, wideHeight, FrameStyle.WHITE, 0.06f)

        assertTrue(negative.sideMargin > white.sideMargin)
        assertEquals(1.25f, FrameStyle.NEGATIVE.marginScale, 0f)
        assertEquals(1.25f, negative.sideMargin.toFloat() / white.sideMargin.toFloat(), 0.02f)
        assertTrue(FrameStyle.NEGATIVE.fillsBorderFromInvertedTones)
        assertTrue(FrameStyle.NEGATIVE.asymmetric)
    }

    /** A portrait image uses its short edge (the width) as the margin basis, not its height. */
    @Test
    fun portraitImageTakesItsMarginFromTheShortEdge() {
        val layout = FrameLayout.compute(2160, 3840, FrameStyle.WHITE, 0.06f)
        // 2160 * 0.06 = 129.6 -> 130
        assertEquals(130, layout.sideMargin)
        assertEquals(2160 + 260, layout.canvasWidth)
        assertEquals(3840 + 260, layout.canvasHeight)
    }

    /** The rounding rule is half up, so a slider drag never repeats a width. */
    @Test
    fun marginRoundsHalfUp() {
        // 100 * 0.125 = 12.5 exactly (0.125 is binary-exact) -> 13 half up.
        // Ties-to-even would give 12, and truncation 12, so this pins the rule.
        val layout = FrameLayout.compute(100, 100, FrameStyle.WHITE, 0.125f)
        assertEquals(13, layout.sideMargin)
        assertEquals(126, layout.canvasWidth)
        // A value just under the tie rounds down, proving it is not a ceil.
        val below = FrameLayout.compute(100, 100, FrameStyle.WHITE, 0.124f)
        assertEquals(12, below.sideMargin)
    }

    /** The specs area is empty when the canvas cannot hold it, rather than a negative rect. */
    @Test
    fun specsAreaIsEmptyWhenTheBottomBandIsAHairline() {
        val layout = FrameLayout.compute(100, 100, FrameStyle.SPECS, 0.001f)
        // 100 * 0.001 = 0.1 -> 0 px side, so no band at all.
        assertEquals(0, layout.sideMargin)
        assertTrue(layout.specsArea(FrameStyle.SPECS).isEmpty)
    }

    /** Sanity: the ratio used by PAPER is the documented 1.6, not an accidental 1.5. */
    @Test
    fun paperRatioIsTheDocumentedOnePointSix() {
        assertEquals(1.6f, FrameStyle.PAPER_BOTTOM_RATIO, 0f)
        assertEquals(FrameStyle.PAPER_BOTTOM_RATIO, FrameStyle.PAPER.bottomMarginRatio, 0f)
        assertEquals(FrameStyle.PAPER_BOTTOM_RATIO, FrameStyle.SPECS.bottomMarginRatio, 0f)
    }

    /** A tiny, awkward image must not produce a one-pixel-sliver caption band that touches the photo. */
    @Test
    fun tinyImageStillProducesANonOverlappingBand() {
        val layout = FrameLayout.compute(40, 40, FrameStyle.SPECS, 0.3f)
        // 40 * 0.3 = 12 side, bottom = round(12 * 1.6) = 19.
        assertEquals(12, layout.sideMargin)
        assertEquals(19, layout.bottomMargin)
        val area = layout.specsArea(FrameStyle.SPECS)
        assertFalse(area.isEmpty)
        assertFalse(area.overlaps(layout.image))
        assertTrue(area.isInside(layout.canvas))
        assertEquals(layout.bottomMargin - 2 * (layout.bottomMargin / 4), area.height)
    }

    /** Canvas height is the photo plus both vertical borders, never a scaled photo. */
    @Test
    fun canvasIsThePhotoPlusItsBorders() {
        val layout = FrameLayout.compute(1080, 1920, FrameStyle.PAPER, 0.08f)
        // 1080 * 0.08 = 86.4 -> 86; bottom = round(86 * 1.6) = round(137.6) = 138.
        assertEquals(86, layout.sideMargin)
        assertEquals(138, layout.bottomMargin)
        assertEquals(1080 + 172, layout.canvasWidth)
        assertEquals(1920 + 86 + 138, layout.canvasHeight)
        assertEquals(layout.canvasWidth, layout.image.width + 2 * layout.sideMargin)
    }
}
