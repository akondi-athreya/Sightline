package app.sightline.camera.aspect

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * Regression tests for the geometry findings: the rotation-blind preview viewport (finding 15) and
 * the missing minimum-size guard (finding 23), plus the spot checks the QA independently recomputed
 * so a change here cannot quietly break the rounding contract.
 */
class CropGeometryRotationTest {

    private val tolerancePx = 0.01

    private fun assertRect(left: Int, top: Int, width: Int, height: Int, actual: CropGeometry.IntRect) {
        assertEquals("left", left, actual.left)
        assertEquals("top", top, actual.top)
        assertEquals("width", width, actual.width)
        assertEquals("height", height, actual.height)
    }

    // ------------------------------------------------- rounding contract, unchanged by this fix

    @Test
    fun centerCropMatchesTheIndependentlyRecomputedValues() {
        assertRect(892, 0, 2295, 3060, CropGeometry.centerCrop(4080, 3060, ShotAspect.RATIO_3_4))
        assertRect(816, 0, 2448, 3060, CropGeometry.centerCrop(4080, 3060, ShotAspect.RATIO_4_5))
        assertRect(510, 0, 3060, 3060, CropGeometry.centerCrop(4080, 3060, ShotAspect.RATIO_1_1))
        assertRect(1179, 0, 1721, 3060, CropGeometry.centerCrop(4080, 3060, ShotAspect.RATIO_9_16))
        assertRect(0, 0, 3060, 4080, CropGeometry.centerCrop(3060, 4080, ShotAspect.RATIO_3_4))
        assertRect(0, 0, 2448, 3060, CropGeometry.centerCrop(2448, 3060, ShotAspect.RATIO_4_5))
        assertRect(3718, 0, 563, 1000, CropGeometry.centerCrop(8000, 1000, ShotAspect.RATIO_9_16))
    }

    // ------------------------------------------------- finding 15: rotation-aware viewport

    @Test
    fun anOddTurnShowsTheWholeFrameWhenTheCaptureTakesTheWholeFrame() {
        // QA G7: capture took 0,0,3060,4080 while the preview showed only 56.25% of the width.
        val crop = CropGeometry.cropForRotation(4080, 3060, ShotAspect.RATIO_3_4, 1)
        assertRect(0, 0, 3060, 4080, crop)

        val viewport = CropGeometry.previewViewport(4080, 3060, ShotAspect.RATIO_3_4, 1080, 1440, quarterTurns = 1)
        assertEquals(0f, viewport.left, 0f)
        assertEquals(0f, viewport.top, 0f)
        assertEquals(1f, viewport.width, 0f)
        assertEquals(1f, viewport.height, 0f)
    }

    @Test
    fun theViewportAndTheCropAgreeOnEveryRotationAndAspect() {
        val sourceWidth = 4080
        val sourceHeight = 3060
        for (turns in -4..9) {
            val normalisedTurns = ((turns % 4) + 4) % 4
            val frameWidth = if (normalisedTurns % 2 == 1) sourceHeight else sourceWidth
            val frameHeight = if (normalisedTurns % 2 == 1) sourceWidth else sourceHeight
            for (aspect in ShotAspect.values()) {
                val crop = CropGeometry.cropForRotation(sourceWidth, sourceHeight, aspect, turns)
                val viewport = CropGeometry.previewViewport(sourceWidth, sourceHeight, aspect, 1080, 1440, turns)
                assertFalse("turns=$turns aspect=$aspect must not be empty", viewport.isEmpty)

                // Multiplying the normalised region back out by the rotated frame dimensions must
                // reproduce the capture crop exactly, in the same coordinate frame.
                assertEquals("turns=$turns aspect=$aspect left", crop.left.toDouble(), (viewport.left * frameWidth).toDouble(), tolerancePx)
                assertEquals("turns=$turns aspect=$aspect top", crop.top.toDouble(), (viewport.top * frameHeight).toDouble(), tolerancePx)
                assertEquals("turns=$turns aspect=$aspect width", crop.width.toDouble(), (viewport.width * frameWidth).toDouble(), tolerancePx)
                assertEquals("turns=$turns aspect=$aspect height", crop.height.toDouble(), (viewport.height * frameHeight).toDouble(), tolerancePx)

                // The pixel-space shape of the region is the target shape.
                val ratio = (viewport.width * frameWidth) / (viewport.height * frameHeight)
                val expected = aspect.widthRatio.toDouble() / aspect.heightRatio.toDouble()
                assertTrue(
                    "turns=$turns aspect=$aspect ratio $ratio vs $expected",
                    abs(ratio - expected) < 0.01,
                )
            }
        }
    }

    @Test
    fun zeroTurnsIsUnchangedBehaviour() {
        val withDefault = CropGeometry.previewViewport(4080, 3060, ShotAspect.RATIO_4_5, 1080, 1350)
        val explicit = CropGeometry.previewViewport(4080, 3060, ShotAspect.RATIO_4_5, 1080, 1350, quarterTurns = 0)
        assertEquals(withDefault, explicit)
        assertEquals(816f / 4080f, withDefault.left, 1e-6f)
        assertEquals(2448f / 4080f, withDefault.width, 1e-6f)
        assertEquals(1f, withDefault.height, 1e-6f)
    }

    @Test
    fun evenTurnsAreIdenticalToNoRotation() {
        for (aspect in ShotAspect.values()) {
            val none = CropGeometry.previewViewport(4080, 3060, aspect, 1080, 1440, quarterTurns = 0)
            val half = CropGeometry.previewViewport(4080, 3060, aspect, 1080, 1440, quarterTurns = 2)
            assertEquals(none, half)
            assertEquals(
                CropGeometry.cropForRotation(4080, 3060, aspect, 0),
                CropGeometry.cropForRotation(4080, 3060, aspect, 2),
            )
        }
    }

    @Test
    fun turnsAreNormalisedModuloFour() {
        for (aspect in ShotAspect.values()) {
            assertEquals(
                CropGeometry.cropForRotation(4080, 3060, aspect, 1),
                CropGeometry.cropForRotation(4080, 3060, aspect, 5),
            )
            assertEquals(
                CropGeometry.cropForRotation(4080, 3060, aspect, 3),
                CropGeometry.cropForRotation(4080, 3060, aspect, -1),
            )
            assertEquals(
                CropGeometry.previewViewport(4080, 3060, aspect, 1080, 1440, 1),
                CropGeometry.previewViewport(4080, 3060, aspect, 1080, 1440, 9),
            )
        }
    }

    // ------------------------------------------------- finding 23: minimum-size guard

    @Test
    fun aSourceTooSmallForTheRatioReturnsTheDocumentedEmptyRect() {
        // QA G10: a 1x1 source used to report a square "9:16" crop.
        assertTrue(CropGeometry.centerCrop(1, 1, ShotAspect.RATIO_9_16).isEmpty)
        assertTrue(CropGeometry.centerCrop(1, 1, ShotAspect.RATIO_4_5).isEmpty)
        assertTrue(CropGeometry.centerCrop(1, 1, ShotAspect.RATIO_3_4).isEmpty)
        assertTrue(CropGeometry.cropForRotation(1, 1, ShotAspect.RATIO_9_16, 1).isEmpty)
        assertTrue(CropGeometry.previewViewport(1, 1, ShotAspect.RATIO_9_16, 1080, 1920).isEmpty)
    }

    @Test
    fun aSquareSourceStillYieldsASquareCrop() {
        assertRect(0, 0, 1, 1, CropGeometry.centerCrop(1, 1, ShotAspect.RATIO_1_1))
        assertRect(0, 0, 16, 16, CropGeometry.centerCrop(16, 16, ShotAspect.RATIO_1_1))
    }

    @Test
    fun aSourceJustLargeEnoughIsCropped() {
        val crop = CropGeometry.centerCrop(32, 16, ShotAspect.RATIO_9_16)
        assertFalse(crop.isEmpty)
        assertEquals(9, crop.width)
        assertEquals(16, crop.height)
    }

    @Test
    fun degenerateInputsStayEmptyAndNeverThrow() {
        val sizes = listOf(-1, 0, 1, 2, Int.MIN_VALUE, Int.MAX_VALUE)
        for (w in sizes) {
            for (h in sizes) {
                for (aspect in ShotAspect.values()) {
                    for (turns in -1..3) {
                        val rect = CropGeometry.cropForRotation(w, h, aspect, turns)
                        if (rect.isEmpty) {
                            assertEquals(0L, rect.area)
                        } else {
                            assertTrue(rect.left >= 0)
                            assertTrue(rect.top >= 0)
                            assertTrue(rect.left.toLong() + rect.width <= maxOf(w.toLong(), h.toLong()))
                            assertTrue(rect.top.toLong() + rect.height <= maxOf(w.toLong(), h.toLong()))
                        }
                        val viewport = CropGeometry.previewViewport(w, h, aspect, 1080, 1920, turns)
                        if (!viewport.isEmpty) {
                            assertTrue(viewport.left >= 0f)
                            assertTrue(viewport.top >= 0f)
                            assertTrue(viewport.right <= 1.0000001f)
                            assertTrue(viewport.bottom <= 1.0000001f)
                        }
                    }
                }
            }
        }
    }

    @Test
    fun anUnmeasuredViewYieldsAnEmptyViewport() {
        assertTrue(CropGeometry.previewViewport(4080, 3060, ShotAspect.RATIO_3_4, 0, 0).isEmpty)
        assertTrue(CropGeometry.previewViewport(4080, 3060, ShotAspect.RATIO_3_4, 1080, 0).isEmpty)
    }

    @Test
    fun aHugeSensorDoesNotOverflow() {
        assertRect(469762048, 0, 1207959551, Int.MAX_VALUE, CropGeometry.centerCrop(Int.MAX_VALUE, Int.MAX_VALUE, ShotAspect.RATIO_9_16))
    }
}
