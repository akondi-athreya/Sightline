package app.sightline.camera.aspect

import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Proves the aspect-ratio and crop maths of [CropGeometry] is exact.
 *
 * Every expected pixel number below is derived by hand from the documented rules
 * (halves round up on the derived extent, the leftover margin is split with a
 * floor) rather than copied from a previous run of the implementation, so a
 * change in the maths fails a test instead of being silently accepted.
 *
 * The sensor frame used throughout is the realistic 4080x3060 (4:3) buffer.
 */
class CropGeometryTest {

    private val landscapeWidth = 4080
    private val landscapeHeight = 3060

    // ---------------------------------------------------------------- helpers

    private fun assertIntEquals(message: String, expected: Int, actual: Int) {
        assertEquals(message, expected.toLong(), actual.toLong())
    }

    private fun assertDoubleEquals(message: String, expected: Double, actual: Double, delta: Double) {
        assertEquals(message, expected, actual, delta)
    }

    private fun assertInside(
        message: String,
        rect: CropGeometry.IntRect,
        sourceWidth: Int,
        sourceHeight: Int
    ) {
        assertTrue("$message: must not be empty", !rect.isEmpty)
        assertTrue("$message: left must be >= 0 but was ${rect.left}", rect.left >= 0)
        assertTrue("$message: top must be >= 0 but was ${rect.top}", rect.top >= 0)
        assertTrue(
            "$message: right ${rect.right} must be <= sourceWidth $sourceWidth",
            rect.right <= sourceWidth
        )
        assertTrue(
            "$message: bottom ${rect.bottom} must be <= sourceHeight $sourceHeight",
            rect.bottom <= sourceHeight
        )
    }

    private fun assertRatio(message: String, rect: CropGeometry.IntRect, target: ShotAspect) {
        val actual = rect.width.toDouble() / rect.height.toDouble()
        assertDoubleEquals(message, target.ratio.toDouble(), actual, 0.01)
    }

    // ------------------------------------------------- 1. 3:4 from a 4:3 frame

    @Test
    fun threeByFourCropOfLandscapeSourceIsCentredWithFloorMargin() {
        val rect = CropGeometry.centerCrop(landscapeWidth, landscapeHeight, ShotAspect.RATIO_3_4)

        // Height is the limiting axis, so it keeps the full 3060 and the width is
        // 3060 * 3 / 4 = 2295 exactly.
        assertIntEquals("width", 2295, rect.width)
        assertIntEquals("height", 3060, rect.height)
        assertIntEquals("top", 0, rect.top)
        // Documented rule: left = floor((4080 - 2295) / 2) = floor(892.5) = 892.
        assertIntEquals("left must use the floor of the margin", 892, rect.left)
        // The rule is only acceptable if it lands on the centre to within a pixel.
        assertTrue(
            "left must be within one pixel of the exact centre",
            abs(rect.left - (landscapeWidth - 2295) / 2.0) <= 1.0
        )
        assertInside("3:4 of 4080x3060", rect, landscapeWidth, landscapeHeight)
        assertRatio("3:4 ratio fidelity", rect, ShotAspect.RATIO_3_4)
    }

    // --------------------------------------------------------- 2. 1:1 target

    @Test
    fun squareCropOfLandscapeSourceIsAFullHeightSquare() {
        val rect = CropGeometry.centerCrop(landscapeWidth, landscapeHeight, ShotAspect.RATIO_1_1)

        assertIntEquals("width", 3060, rect.width)
        assertIntEquals("height", 3060, rect.height)
        // (4080 - 3060) / 2 = 510 exactly, no rounding involved.
        assertIntEquals("left", 510, rect.left)
        assertIntEquals("top", 0, rect.top)
        assertInside("1:1 of 4080x3060", rect, landscapeWidth, landscapeHeight)
        assertDoubleEquals("square must be exactly square", 1.0, rect.width.toDouble() / rect.height, 0.0)
    }

    // -------------------------------------------------------- 3. 9:16 target

    @Test
    fun nineBySixteenCropOfLandscapeSourceIsFullHeightAndInsideBounds() {
        val rect = CropGeometry.centerCrop(landscapeWidth, landscapeHeight, ShotAspect.RATIO_9_16)

        // 3060 * 9 / 16 = 1721.25, which rounds half-up to 1721.
        assertIntEquals("width", 1721, rect.width)
        assertIntEquals("height", 3060, rect.height)
        assertIntEquals("left", 1179, rect.left)
        assertIntEquals("top", 0, rect.top)
        assertInside("9:16 of 4080x3060", rect, landscapeWidth, landscapeHeight)
        // 1721/3060 is 0.56242 against a target of 0.5625: within a hundredth.
        assertRatio("9:16 ratio fidelity", rect, ShotAspect.RATIO_9_16)
    }

    @Test
    fun derivedExtentRoundsHalvesUp() {
        // 3000 * 9 / 16 = 1687.5 exactly, which is the one case in this suite that
        // distinguishes the documented round-half-up rule from plain truncation.
        // Truncation would give 1687 and a left of 1156 or 1157 depending on the
        // margin rule, so this pins both halves of the rounding contract.
        val rect = CropGeometry.centerCrop(4000, 3000, ShotAspect.RATIO_9_16)

        assertIntEquals("1687.5 must round up to 1688", 1688, rect.width)
        assertIntEquals("height", 3000, rect.height)
        // (4000 - 1688) / 2 = 1156 exactly.
        assertIntEquals("left", 1156, rect.left)
        assertIntEquals("top", 0, rect.top)
        assertInside("9:16 of 4000x3000", rect, 4000, 3000)
        assertRatio("9:16 ratio fidelity after half-up rounding", rect, ShotAspect.RATIO_9_16)
    }

    // ------------------------------------------- 4. source already at the ratio

    @Test
    fun sourceAlreadyAtTargetRatioIsReturnedWhole() {
        // Portrait 3:4 source, exact.
        val threeByFour = CropGeometry.centerCrop(3060, 4080, ShotAspect.RATIO_3_4)
        assertIntEquals("3:4 left", 0, threeByFour.left)
        assertIntEquals("3:4 top", 0, threeByFour.top)
        assertIntEquals("3:4 width", 3060, threeByFour.width)
        assertIntEquals("3:4 height", 4080, threeByFour.height)

        // Portrait 4:5 source, exact: 2448 * 5 == 3060 * 4, so the cross
        // multiplication must detect the match and shave nothing.
        val fourByFive = CropGeometry.centerCrop(2448, 3060, ShotAspect.RATIO_4_5)
        assertIntEquals("4:5 left", 0, fourByFive.left)
        assertIntEquals("4:5 top", 0, fourByFive.top)
        assertIntEquals("4:5 width", 2448, fourByFive.width)
        assertIntEquals("4:5 height", 3060, fourByFive.height)

        // Square source, exact.
        val square = CropGeometry.centerCrop(1500, 1500, ShotAspect.RATIO_1_1)
        assertIntEquals("1:1 left", 0, square.left)
        assertIntEquals("1:1 top", 0, square.top)
        assertIntEquals("1:1 width", 1500, square.width)
        assertIntEquals("1:1 height", 1500, square.height)

        // Portrait 9:16 source, exact.
        val nineBySixteen = CropGeometry.centerCrop(1080, 1920, ShotAspect.RATIO_9_16)
        assertIntEquals("9:16 left", 0, nineBySixteen.left)
        assertIntEquals("9:16 top", 0, nineBySixteen.top)
        assertIntEquals("9:16 width", 1080, nineBySixteen.width)
        assertIntEquals("9:16 height", 1920, nineBySixteen.height)
    }

    @Test
    fun exactRatioSourceIsNeverGrownBeyondTheSource() {
        // 4032x3024 is 4:3; a 3:4 crop must keep the full 3024 height and derive
        // 2268 = 3024 * 3 / 4 exactly, with no off-by-one from float maths.
        val rect = CropGeometry.centerCrop(4032, 3024, ShotAspect.RATIO_3_4)
        assertIntEquals("width", 2268, rect.width)
        assertIntEquals("height", 3024, rect.height)
        assertIntEquals("left", 882, rect.left)
        assertIntEquals("top", 0, rect.top)
        assertInside("3:4 of 4032x3024", rect, 4032, 3024)
    }

    // ------------------------------------------------- 5. tall source, 9:16

    @Test
    fun nineBySixteenOfTallSourceNeedsNoUpscaling() {
        val sourceWidth = 3060
        val sourceHeight = 4080
        val rect = CropGeometry.centerCrop(sourceWidth, sourceHeight, ShotAspect.RATIO_9_16)

        // 4080 * 9 / 16 = 2295 exactly.
        assertIntEquals("width", 2295, rect.width)
        assertIntEquals("height", 4080, rect.height)
        assertIntEquals("left", 382, rect.left)
        assertIntEquals("top", 0, rect.top)
        assertInside("9:16 of 3060x4080", rect, sourceWidth, sourceHeight)
        assertTrue(
            "crop area must not exceed the source area, i.e. no upscaling",
            rect.area <= sourceWidth.toLong() * sourceHeight.toLong()
        )
        assertRatio("9:16 ratio fidelity on a tall source", rect, ShotAspect.RATIO_9_16)
    }

    // ------------------------------------------------------- 6. rotation rules

    @Test
    fun oneQuarterTurnMatchesSwappedSourceDimensions() {
        for (aspect in ShotAspect.values()) {
            val rotated = CropGeometry.cropForRotation(
                width = landscapeWidth,
                height = landscapeHeight,
                target = aspect,
                quarterTurns = 1
            )
            val swapped = CropGeometry.centerCrop(
                sourceWidth = landscapeHeight,
                sourceHeight = landscapeWidth,
                target = aspect
            )
            assertEquals(
                "quarterTurns=1 on 4080x3060 must equal 3060x4080 unrotated for ${aspect.label()}",
                swapped,
                rotated
            )
        }
    }

    @Test
    fun rotationNormalisesModuloFour() {
        val aspect = ShotAspect.RATIO_4_5
        val upright = CropGeometry.centerCrop(landscapeWidth, landscapeHeight, aspect)
        val sideways = CropGeometry.centerCrop(landscapeHeight, landscapeWidth, aspect)

        assertEquals("0 turns is the unrotated crop", upright, CropGeometry.cropForRotation(4080, 3060, aspect, 0))
        assertEquals("4 turns is the unrotated crop", upright, CropGeometry.cropForRotation(4080, 3060, aspect, 4))
        // A 180 degree turn keeps the dimensions, and the crop is centred, so the
        // rect is numerically the same.
        assertEquals("2 turns keeps the rect", upright, CropGeometry.cropForRotation(4080, 3060, aspect, 2))
        assertEquals("1 turn swaps the axes", sideways, CropGeometry.cropForRotation(4080, 3060, aspect, 1))
        assertEquals("3 turns swaps the axes", sideways, CropGeometry.cropForRotation(4080, 3060, aspect, 3))
        assertEquals("5 turns normalises to 1", sideways, CropGeometry.cropForRotation(4080, 3060, aspect, 5))
        assertEquals("-1 turns normalises to 3", sideways, CropGeometry.cropForRotation(4080, 3060, aspect, -1))
    }

    @Test
    fun rotatedCropStaysInsideTheRotatedFrame() {
        for (turns in 0..3) {
            for (aspect in ShotAspect.values()) {
                val rect = CropGeometry.cropForRotation(landscapeWidth, landscapeHeight, aspect, turns)
                val frameWidth = if (turns % 2 == 0) landscapeWidth else landscapeHeight
                val frameHeight = if (turns % 2 == 0) landscapeHeight else landscapeWidth
                assertInside("turns=$turns ${aspect.label()}", rect, frameWidth, frameHeight)
                assertRatio("turns=$turns ${aspect.label()} ratio", rect, aspect)
            }
        }
    }

    // ------------------------------------------------------- 7. degenerate input

    @Test
    fun degenerateSourceSizesReturnZeroAreaRects() {
        val zeroWidth = CropGeometry.centerCrop(0, landscapeHeight, ShotAspect.RATIO_3_4)
        assertIntEquals("zero width rect width", 0, zeroWidth.width)
        assertIntEquals("zero width rect height", 0, zeroWidth.height)
        assertIntEquals("zero width rect left", 0, zeroWidth.left)
        assertIntEquals("zero width rect top", 0, zeroWidth.top)
        assertTrue("zero width rect must be empty", zeroWidth.isEmpty)

        val zeroHeight = CropGeometry.centerCrop(landscapeWidth, 0, ShotAspect.RATIO_3_4)
        assertTrue("zero height rect must be empty", zeroHeight.isEmpty)

        val negativeWidth = CropGeometry.centerCrop(-4080, landscapeHeight, ShotAspect.RATIO_4_5)
        assertTrue("negative width rect must be empty", negativeWidth.isEmpty)

        val negativeHeight = CropGeometry.centerCrop(landscapeWidth, -3060, ShotAspect.RATIO_9_16)
        assertTrue("negative height rect must be empty", negativeHeight.isEmpty)

        val negativeBoth = CropGeometry.centerCrop(-1, -1, ShotAspect.RATIO_1_1)
        assertTrue("negative both rect must be empty", negativeBoth.isEmpty)
        assertIntEquals("negative both area", 0, negativeBoth.area.toInt())
    }

    @Test
    fun degenerateRotationAndPreviewInputsReturnZeroAreaRects() {
        val rotated = CropGeometry.cropForRotation(0, 0, ShotAspect.RATIO_1_1, 1)
        assertTrue("rotated degenerate rect must be empty", rotated.isEmpty)

        val rotatedNegative = CropGeometry.cropForRotation(-4080, landscapeHeight, ShotAspect.RATIO_1_1, 3)
        assertTrue("rotated negative rect must be empty", rotatedNegative.isEmpty)

        val noSource = CropGeometry.previewViewport(0, landscapeHeight, ShotAspect.RATIO_4_5, 1080, 2400)
        assertTrue("preview with zero source width must be empty", noSource.isEmpty)
        assertDoubleEquals("preview empty width", 0.0, noSource.width.toDouble(), 0.0)

        val noView = CropGeometry.previewViewport(landscapeWidth, landscapeHeight, ShotAspect.RATIO_4_5, 0, 0)
        assertTrue("preview with an unmeasured view must be empty", noView.isEmpty)

        val negativeView = CropGeometry.previewViewport(landscapeWidth, landscapeHeight, ShotAspect.RATIO_4_5, -1, 2400)
        assertTrue("preview with a negative view must be empty", negativeView.isEmpty)
    }

    // ---------------------------------------------------- 8. ratio fidelity sweep

    @Test
    fun everyAspectKeepsItsRatioWithinOneHundredth() {
        val sources = listOf(
            intArrayOf(4080, 3060),
            intArrayOf(4000, 3000),
            intArrayOf(4032, 3024),
            intArrayOf(1080, 1920),
            intArrayOf(3060, 4080)
        )

        for (source in sources) {
            val sourceWidth = source[0]
            val sourceHeight = source[1]
            for (aspect in ShotAspect.values()) {
                val rect = CropGeometry.centerCrop(sourceWidth, sourceHeight, aspect)
                assertInside("${sourceWidth}x$sourceHeight ${aspect.label()}", rect, sourceWidth, sourceHeight)

                val actual = rect.width.toDouble() / rect.height.toDouble()
                val expected = aspect.ratio.toDouble()
                assertTrue(
                    "${sourceWidth}x$sourceHeight ${aspect.label()}: ratio $actual must be within 0.01 of $expected",
                    abs(actual - expected) < 0.01
                )
            }
        }
    }

    @Test
    fun rotationNeverBreaksRatioFidelity() {
        for (turns in 0..3) {
            for (aspect in ShotAspect.values()) {
                val rect = CropGeometry.cropForRotation(landscapeWidth, landscapeHeight, aspect, turns)
                val actual = rect.width.toDouble() / rect.height.toDouble()
                assertTrue(
                    "turns=$turns ${aspect.label()}: ratio $actual must be within 0.01 of ${aspect.ratio}",
                    abs(actual - aspect.ratio.toDouble()) < 0.01
                )
            }
        }
    }

    // ------------------------------------------------------ 9. preview viewport

    @Test
    fun previewViewportForPortraitViewKeepsTheTargetRegion() {
        val viewport = CropGeometry.previewViewport(
            sourceWidth = landscapeWidth,
            sourceHeight = landscapeHeight,
            target = ShotAspect.RATIO_4_5,
            viewWidth = 1080,
            viewHeight = 2400
        )

        // The 4:5 crop is 2448x3060 at left 816, so the normalised rect is
        // 816/4080 = 0.2 across, 2448/4080 = 0.6 wide, full height.
        assertDoubleEquals("viewport left", 0.2, viewport.left.toDouble(), 1.0e-6)
        assertDoubleEquals("viewport top", 0.0, viewport.top.toDouble(), 1.0e-6)
        assertDoubleEquals("viewport width", 0.6, viewport.width.toDouble(), 1.0e-6)
        assertDoubleEquals("viewport height", 1.0, viewport.height.toDouble(), 1.0e-6)

        assertTrue("viewport left must be >= 0", viewport.left >= 0f)
        assertTrue("viewport top must be >= 0", viewport.top >= 0f)
        assertTrue("viewport right must be <= 1 but was ${viewport.right}", viewport.right <= 1.0f)
        assertTrue("viewport bottom must be <= 1 but was ${viewport.bottom}", viewport.bottom <= 1.0f)

        // The axes are normalised independently, so the raw normalised width and
        // height are not the target ratio; the source-pixel region is.
        val pixelWidth = viewport.width.toDouble() * landscapeWidth
        val pixelHeight = viewport.height.toDouble() * landscapeHeight
        assertDoubleEquals("viewport region must be 4:5 in source pixels", 0.8, pixelWidth / pixelHeight, 1.0e-6)
    }

    @Test
    fun previewViewportMatchesTheCapturedCropForEveryAspect() {
        for (aspect in ShotAspect.values()) {
            val crop = CropGeometry.centerCrop(landscapeWidth, landscapeHeight, aspect)
            val viewport = CropGeometry.previewViewport(
                sourceWidth = landscapeWidth,
                sourceHeight = landscapeHeight,
                target = aspect,
                viewWidth = 1080,
                viewHeight = 2400
            )

            assertDoubleEquals(
                "${aspect.label()} viewport left must match the crop",
                crop.left.toDouble() / landscapeWidth,
                viewport.left.toDouble(),
                1.0e-6
            )
            assertDoubleEquals(
                "${aspect.label()} viewport width must match the crop",
                crop.width.toDouble() / landscapeWidth,
                viewport.width.toDouble(),
                1.0e-6
            )
            assertDoubleEquals(
                "${aspect.label()} viewport top must match the crop",
                crop.top.toDouble() / landscapeHeight,
                viewport.top.toDouble(),
                1.0e-6
            )
            assertDoubleEquals(
                "${aspect.label()} viewport height must match the crop",
                crop.height.toDouble() / landscapeHeight,
                viewport.height.toDouble(),
                1.0e-6
            )

            val pixelWidth = viewport.width.toDouble() * landscapeWidth
            val pixelHeight = viewport.height.toDouble() * landscapeHeight
            assertDoubleEquals(
                "${aspect.label()} viewport must preserve the target ratio in source pixels",
                aspect.ratio.toDouble(),
                pixelWidth / pixelHeight,
                0.01
            )
        }
    }

    @Test
    fun previewViewportOfTallSourceIsVerticallyCentred() {
        val sourceWidth = 1080
        val sourceHeight = 1920
        val viewport = CropGeometry.previewViewport(
            sourceWidth = sourceWidth,
            sourceHeight = sourceHeight,
            target = ShotAspect.RATIO_4_5,
            viewWidth = 1080,
            viewHeight = 1920
        )

        // 4:5 from 1080x1920 keeps the width and derives 1080 * 5 / 4 = 1350,
        // leaving 285 above and below: 285/1920 = 0.1484375.
        assertDoubleEquals("viewport left", 0.0, viewport.left.toDouble(), 1.0e-6)
        assertDoubleEquals("viewport width", 1.0, viewport.width.toDouble(), 1.0e-6)
        assertDoubleEquals("viewport top", 285.0 / 1920.0, viewport.top.toDouble(), 1.0e-6)
        assertDoubleEquals("viewport height", 1350.0 / 1920.0, viewport.height.toDouble(), 1.0e-6)
    }
}
