package app.sightline.camera.session

import app.sightline.camera.aspect.AspectApplication
import app.sightline.camera.aspect.CaptureCrop
import app.sightline.camera.aspect.CropGeometry
import app.sightline.camera.aspect.ExifTransform
import app.sightline.camera.aspect.ShotAspect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * The capture path's crop decision, tested on a plain JVM.
 *
 * Everything asserted here is the *decision* half of "crop the saved photo to the chosen aspect":
 * which way the frame is turned, which rectangle is kept, whether a crop happens at all, and what is
 * reported when it cannot happen. The pixel work itself lives behind `ShotCropper` in
 * `CaptureController.kt` and needs a real `Bitmap` and `ExifInterface`, so it is not exercised here -
 * see the note on [CaptureCrop] for why the decision and the pixels are separated at all.
 *
 * The EXIF orientation values used below are the raw tag values (1 = normal, 3 = rotate 180,
 * 6 = rotate 90, 8 = rotate 270), spelled out rather than imported so this test says exactly which
 * tag it means.
 */
class CaptureCropTest {

    private val orientationNormal = 1
    private val orientationRotate180 = 3
    private val orientationRotate90 = 6
    private val orientationRotate270 = 8

    private fun plan(
        storedWidth: Int,
        storedHeight: Int,
        aspect: ShotAspect,
        orientation: Int,
    ): CaptureCrop = CropGeometry.planCaptureCrop(
        storedWidth = storedWidth,
        storedHeight = storedHeight,
        target = aspect,
        exifOrientation = orientation,
    )

    /**
     * The crop is off the target ratio by at most one pixel of the short edge.
     *
     * One pixel is the tightest honest bound: [CropGeometry.centerCrop] rounds the derived extent to
     * the nearest integer, so a 1721x3060 nine-by-sixteen crop is 0.25 px off and a bound of 0 px
     * would fail a correct implementation.
     */
    private fun assertAspectWithinOnePixel(aspect: ShotAspect, width: Int, height: Int) {
        val target = aspect.widthRatio.toDouble() / aspect.heightRatio.toDouble()
        val actual = width.toDouble() / height.toDouble()
        val offByPixels = abs(actual - target) * height.toDouble()
        assertTrue(
            "expected " + aspect.label() + " within a pixel, got " + width + "x" + height +
                " (" + offByPixels + " px off)",
            offByPixels <= 1.0,
        )
    }

    // ---------------------------------------------------------------- the shapes the user picked

    @Test
    fun aFourByThreeSensorCroppedToSquareIsSquare() {
        val square = plan(4080, 3060, ShotAspect.RATIO_1_1, orientationNormal)

        assertEquals("width", 3060, square.rect.width)
        assertEquals("height", 3060, square.rect.height)
        assertEquals("the crop is centred on the sensor", 510, square.rect.left)
        assertEquals("top", 0, square.rect.top)
        assertEquals(square.outputWidth, square.outputHeight)
        assertTrue("a square frame needs cropping", square.needsCrop)
    }

    @Test
    fun aFourByThreeSensorCroppedToNineBySixteenIsNineBySixteenWithinAPixel() {
        val tall = plan(4080, 3060, ShotAspect.RATIO_9_16, orientationNormal)

        assertEquals(1721, tall.outputWidth)
        assertEquals(3060, tall.outputHeight)
        assertAspectWithinOnePixel(ShotAspect.RATIO_9_16, tall.outputWidth, tall.outputHeight)
        assertTrue("nine-by-sixteen is narrower than four-by-three", tall.needsCrop)
    }

    @Test
    fun everyAspectOnEverySensorIsTheRightShape() {
        val aspects = listOf(
            ShotAspect.RATIO_3_4,
            ShotAspect.RATIO_4_5,
            ShotAspect.RATIO_1_1,
            ShotAspect.RATIO_9_16,
        )
        val sensors = listOf(
            4080 to 3060,
            3060 to 4080,
            4000 to 3000,
            1920 to 1080,
        )
        for (aspect in aspects) {
            for (sensor in sensors) {
                val result = plan(sensor.first, sensor.second, aspect, orientationNormal)
                assertTrue(
                    "a " + sensor.first + "x" + sensor.second + " frame has room for " +
                        aspect.label(),
                    result.canCrop,
                )
                assertAspectWithinOnePixel(aspect, result.outputWidth, result.outputHeight)
            }
        }
    }

    @Test
    fun aCropNeverUpscales() {
        for (orientation in 1..8) {
            for (aspect in ShotAspect.entries) {
                val result = plan(4080, 3060, aspect, orientation)
                assertTrue(
                    "crop wider than the upright frame (orientation=" + orientation +
                        ", aspect=" + aspect.label() + ")",
                    result.outputWidth <= result.frameWidth,
                )
                assertTrue(
                    "crop taller than the upright frame (orientation=" + orientation +
                        ", aspect=" + aspect.label() + ")",
                    result.outputHeight <= result.frameHeight,
                )
                assertTrue(
                    "crop escaped the upright frame (orientation=" + orientation +
                        ", aspect=" + aspect.label() + ")",
                    result.rect.right <= result.frameWidth && result.rect.bottom <= result.frameHeight,
                )
            }
        }
    }

    // ------------------------------------------------------------------- the rotation rule

    @Test
    fun theExifTagMapsToTheQuarterTurnTable() {
        assertEquals(ExifTransform(quarterTurns = 0, mirrored = false), CropGeometry.exifTransform(1))
        assertEquals(ExifTransform(quarterTurns = 0, mirrored = true), CropGeometry.exifTransform(2))
        assertEquals(ExifTransform(quarterTurns = 2, mirrored = false), CropGeometry.exifTransform(3))
        assertEquals(ExifTransform(quarterTurns = 2, mirrored = true), CropGeometry.exifTransform(4))
        assertEquals(ExifTransform(quarterTurns = 1, mirrored = true), CropGeometry.exifTransform(5))
        assertEquals(ExifTransform(quarterTurns = 1, mirrored = false), CropGeometry.exifTransform(6))
        assertEquals(ExifTransform(quarterTurns = 3, mirrored = true), CropGeometry.exifTransform(7))
        assertEquals(ExifTransform(quarterTurns = 3, mirrored = false), CropGeometry.exifTransform(8))
        assertEquals("an unknown tag means upright", ExifTransform(quarterTurns = 0, mirrored = false), CropGeometry.exifTransform(0))
        assertEquals("a nonsense tag means upright", ExifTransform(quarterTurns = 0, mirrored = false), CropGeometry.exifTransform(99))
    }

    /**
     * The regression test for the sideways-photo bug.
     *
     * The same portrait scene, written to disk by four cameras that tag it 0, 90, 180 and 270
     * degrees, must produce the *same upright frame and the same crop rect* every time. That is what
     * "the tag is part of the geometry" means: the stored pixel grid differs per tag (3000x4000 for
     * no turn, 4000x3000 for a quarter turn, and so on) while the scene does not, so a plan that
     * ignored the tag would hand back four different crops of one photograph.
     *
     * Asserted on the mapping - frame size and rect - and never on pixels, because the pixels are
     * not in scope here and the mapping is the thing that was wrong.
     */
    @Test
    fun everyQuarterTurnProducesTheSameVisualOrientation() {
        val uprightWidth = 3000
        val uprightHeight = 4000
        val reference = plan(uprightWidth, uprightHeight, ShotAspect.RATIO_3_4, orientationNormal)

        val tags = listOf(
            orientationNormal,
            orientationRotate90,
            orientationRotate180,
            orientationRotate270,
        )
        for (tag in tags) {
            val turns = CropGeometry.exifTransform(tag).turns
            // The stored grid a camera produces for this scene under this tag: an odd number of
            // quarter turns means the pixels were written with their axes swapped.
            val storedWidth = if (turns % 2 == 1) uprightHeight else uprightWidth
            val storedHeight = if (turns % 2 == 1) uprightWidth else uprightHeight

            val result = plan(storedWidth, storedHeight, ShotAspect.RATIO_3_4, tag)

            assertEquals(
                "tag " + tag + " must describe the same upright width",
                uprightWidth,
                result.frameWidth,
            )
            assertEquals(
                "tag " + tag + " must describe the same upright height",
                uprightHeight,
                result.frameHeight,
            )
            assertEquals(
                "tag " + tag + " must keep the same pixels of the scene",
                reference.rect,
                result.rect,
            )
            assertAspectWithinOnePixel(ShotAspect.RATIO_3_4, result.outputWidth, result.outputHeight)
        }
    }

    /**
     * A 90-degree tag swaps the frame, so the crop must be taken from the swapped frame.
     *
     * This is the assertion that fails if someone crops the stored pixels directly: the rotation-
     * blind crop of a 4000x3000 grid is 2250 wide, while the upright crop of the same shot is 3000
     * wide. The two differ by exactly the axis swap, which is the bug.
     */
    @Test
    fun aNinetyDegreeTagCropsTheUprightFrameNotTheStoredOne() {
        val rotated = plan(4000, 3000, ShotAspect.RATIO_3_4, orientationRotate90)
        val blind = CropGeometry.centerCrop(4000, 3000, ShotAspect.RATIO_3_4)

        assertEquals("the upright frame is portrait", 3000, rotated.frameWidth)
        assertEquals("the upright frame is portrait", 4000, rotated.frameHeight)
        assertEquals(3000, rotated.outputWidth)
        assertEquals(4000, rotated.outputHeight)

        assertEquals("the rotation-blind crop is the wrong one", 2250, blind.width)
        assertEquals(3000, blind.height)
        assertFalse(
            "cropping the stored frame must not be what the plan asks for",
            rotated.outputWidth == blind.width && rotated.outputHeight == blind.height,
        )
    }

    @Test
    fun aHalfTurnGivesTheSameRectAsNoTurnBecauseTheCropIsCentred() {
        val none = plan(4000, 3000, ShotAspect.RATIO_4_5, orientationNormal)
        val half = plan(4000, 3000, ShotAspect.RATIO_4_5, orientationRotate180)

        assertEquals(none.rect, half.rect)
        assertEquals(0, half.transform.turns % 2)
        assertFalse("a 180 tag still has to be applied to the pixels", half.transform.needsTransform.not())
    }

    // ------------------------------------------------------------------------- the no-op case

    @Test
    fun aCropOfAnAlreadyCorrectAspectIsANoOp() {
        val portraitSensor = plan(3060, 4080, ShotAspect.RATIO_3_4, orientationNormal)

        assertTrue("3060x4080 already is 3:4", portraitSensor.coversWholeFrame)
        assertFalse("nothing to rewrite", portraitSensor.needsCrop)
        assertEquals(3060, portraitSensor.outputWidth)
        assertEquals(4080, portraitSensor.outputHeight)

        val application = AspectApplication.alreadyMatching(portraitSensor)
        assertEquals(3060, application.width)
        assertEquals(4080, application.height)
    }

    @Test
    fun aPortraitShotTaggedNinetyDegreesIsAlreadyTheRightShape() {
        // 4080x3060 pixels plus a 90-degree tag is an upright 3060x4080 frame, i.e. exactly 3:4.
        val result = plan(4080, 3060, ShotAspect.RATIO_3_4, orientationRotate90)

        assertTrue(result.coversWholeFrame)
        assertFalse(result.needsCrop)
        assertEquals(3060, result.outputWidth)
        assertEquals(4080, result.outputHeight)
    }

    // -------------------------------------------------------------------- the failure path

    @Test
    fun aFailedCropKeepsTheOriginalDimensionsAndStatesTheReason() {
        val target = plan(4080, 3060, ShotAspect.RATIO_4_5, orientationRotate90)
        val application = AspectApplication.failed(
            plan = target,
            cause = IllegalStateException("the decoder refused"),
        )

        assertTrue(application is AspectApplication.Failed)
        val failed = application as AspectApplication.Failed

        assertEquals("the original upright width", target.frameWidth, failed.width)
        assertEquals("the original upright height", target.frameHeight, failed.height)
        assertEquals(3060, failed.width)
        assertEquals(4080, failed.height)
        assertTrue("the reason names the aspect", failed.reason.contains("4:5"))
        assertTrue("the reason names the cause class", failed.reason.contains("IllegalStateException"))
        assertTrue("the reason says the photo was kept", failed.reason.contains("kept"))
        assertNotNull(failed.cause)
        assertEquals(ShotAspect.RATIO_4_5, failed.aspect)
    }

    @Test
    fun aFailedCropWithNoCauseStillStatesAReason() {
        val target = plan(4080, 3060, ShotAspect.RATIO_1_1, orientationNormal)
        val application = AspectApplication.failed(plan = target, cause = null)

        assertTrue(application is AspectApplication.Failed)
        val failed = application as AspectApplication.Failed
        assertEquals(target.frameWidth, failed.width)
        assertEquals(target.frameHeight, failed.height)
        assertTrue(failed.reason.contains("no cause reported"))
        assertEquals(null, failed.cause)
    }

    @Test
    fun aFrameTooSmallToHoldTheAspectIsReportedAndNotCropped() {
        val target = plan(8, 8, ShotAspect.RATIO_9_16, orientationNormal)

        assertFalse("there is no 9:16 rect in an 8x8 frame", target.canCrop)
        assertFalse(target.needsCrop)

        val application = AspectApplication.tooSmall(target)
        assertTrue(application is AspectApplication.Failed)
        val failed = application as AspectApplication.Failed
        assertEquals(8, failed.width)
        assertEquals(8, failed.height)
        assertTrue(failed.reason.contains("too small"))
        assertEquals(null, failed.cause)
    }

    // -------------------------------------------------------------- what the result reports

    @Test
    fun aSuccessfulCropReportsTheDimensionsOfTheFileThatWasWritten() {
        val target = plan(4080, 3060, ShotAspect.RATIO_1_1, orientationRotate90)
        assertEquals(3060, target.rect.width)
        assertEquals(3060, target.rect.height)

        val application = AspectApplication.cropped(
            plan = target,
            width = target.rect.width,
            height = target.rect.height,
        )

        assertTrue(application is AspectApplication.Cropped)
        val cropped = application as AspectApplication.Cropped
        assertEquals(3060, cropped.width)
        assertEquals(3060, cropped.height)
        assertEquals(ShotAspect.RATIO_1_1, cropped.aspect)
        assertEquals("the turn that was applied is reported", 1, cropped.quarterTurns)
        assertFalse(cropped.mirrored)
    }

    @Test
    fun noAspectRequestedReportsTheUprightFrameSize() {
        val application = AspectApplication.NotRequested(width = 3060, height = 4080)

        assertEquals(3060, application.width)
        assertEquals(4080, application.height)
    }
}
