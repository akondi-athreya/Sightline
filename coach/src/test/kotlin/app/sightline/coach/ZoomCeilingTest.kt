package app.sightline.coach

import app.sightline.coach.detect.DetectRect
import app.sightline.coach.guidance.GuidanceFrame
import app.sightline.coach.guidance.GuidanceSolver
import app.sightline.coach.guidance.NormRect
import app.sightline.coach.score.CandidateGenerator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The sensor's safe zoom ceiling, as the COACH sees it.
 *
 * The camera module derives the number (`maxSafeZoom` in
 * `:camera/.../capabilities/CameraCapabilities.kt`); this suite proves the coach honours it:
 *
 *  - the solver never publishes a ratio the sensor cannot deliver,
 *  - [CoachConfig.forBoundLens] folds the ceiling into the zoom limit, so a
 *    [CoachCommand.SetZoom] above it is unrepresentable,
 *  - when the frame needs more magnification than the sensor has pixels for, the crop is
 *    delivered at the ceiling and the lens is not moved - the honest degradation - and the
 *    device fact is said exactly once,
 *  - when the ceiling is high (a flagship), the behaviour is exactly what it was.
 *
 * The frame used throughout is one whose long axis is a third of the preview, which asks for
 * 3.0x - the case in the product owner's report: "a frame a third of the preview wide therefore
 * asks for 3x on a phone whose sensor stops giving real detail at about 2x".
 */
class ZoomCeilingTest {

    // ------------------------------------------------ the solver's published ratio

    /**
     * A frame that wants 3x is published at 2x when the ceiling is 2x.
     *
     * WHY the published number and not just the lens command: it is what the UI captions and what
     * the presenter crops to, so an uncapped 3.0x here would tell the user the photo is something
     * the sensor cannot produce.
     */
    @Test
    fun theSolverNeverPublishesARatioAboveTheCeiling() {
        val solver = GuidanceSolver(zoomAvailable = true, clock = { 0L }, maxSafeZoom = 2f)

        val state = solver.next(frameWanting(3f))

        assertEquals("the frame wants 3x", 3f, GuidanceSolver.realisingZoomRatio(THIRD_OF_PREVIEW), 0.001f)
        assertEquals("the sensor can only give 2x", 2f, state.scaleRatio, 0.0001f)
        assertTrue("never above the ceiling", state.scaleRatio <= 2f)
    }

    /** The same frame with no ceiling known still asks for the full 3x: nothing else changed. */
    @Test
    fun withNoCeilingTheSolverStillAsksForTheWholeFrame() {
        val solver = GuidanceSolver(zoomAvailable = true, clock = { 0L })

        assertEquals(3f, solver.next(frameWanting(3f)).scaleRatio, 0.001f)
    }

    /** A ceiling the frame fits inside changes nothing. */
    @Test
    fun aFrameInsideTheCeilingIsDeliveredWhole() {
        val solver = GuidanceSolver(zoomAvailable = true, clock = { 0L }, maxSafeZoom = 4.25f)

        assertEquals(3f, solver.next(frameWanting(3f)).scaleRatio, 0.001f)
    }

    // ------------------------------------------------ crop first, then the lens

    /**
     * The crop is capped at the ceiling, never left at the wanted ratio.
     *
     * This is the "crop rather than over-zoom" rule at its source: the crop is the lossless path,
     * and the largest lossless crop is the ceiling.
     */
    @Test
    fun theCropIsCappedAtTheCeilingRatherThanUpscaled() {
        assertEquals(
            "3x wanted, 2x available: the delivered crop is 2x",
            2f,
            GuidanceSolver.realisingCropRatio(THIRD_OF_PREVIEW, maxSafeZoom = 2f),
            0.0001f,
        )
        assertEquals(
            "a frame inside the ceiling is cropped exactly as it wants",
            3f,
            GuidanceSolver.realisingCropRatio(THIRD_OF_PREVIEW, maxSafeZoom = 4.25f),
            0.001f,
        )
        assertEquals(
            "no ceiling known means no cap",
            3f,
            GuidanceSolver.realisingCropRatio(THIRD_OF_PREVIEW, maxSafeZoom = Float.POSITIVE_INFINITY),
            0.001f,
        )
    }

    /** A nonsense ceiling is treated as "unknown", not as "1x" and not as "NaN". */
    @Test
    fun aNonFiniteCeilingIsTreatedAsUnknown() {
        assertEquals(
            3f,
            GuidanceSolver.realisingCropRatio(THIRD_OF_PREVIEW, maxSafeZoom = Float.NaN),
            0.001f,
        )
        assertEquals(
            3f,
            GuidanceSolver.realisingCropRatio(THIRD_OF_PREVIEW, maxSafeZoom = 0f),
            0.001f,
        )
        assertTrue(
            "the crop is never below 1x",
            GuidanceSolver.realisingCropRatio(THIRD_OF_PREVIEW, maxSafeZoom = 1f) >= 1f,
        )
    }

    // ------------------------------------------------ the config's zoom limit

    /** The ceiling, not the lens, decides the limit when it is the smaller of the two. */
    @Test
    fun forBoundLensFoldsTheCeilingIntoTheZoomLimit() {
        val config = CoachConfig.forBoundLens(
            canZoom = true,
            zoomRange = 1f..10f,
            isFrontFacing = false,
            viewAspect = 3f / 4f,
            maxSafeZoom = 2.0833f,
        )

        assertEquals("the lens can reach 10x", 2.0833f, config.maxZoom, 0.0001f)
        assertEquals("the device's ceiling is kept as its own fact", 2.0833f, config.maxSafeZoom, 0.0001f)
        assertEquals(1f, config.minZoom, 0.0001f)
        assertTrue("2.08x is still a zoom", config.zoomAvailable)
    }

    /** A lens that cannot reach the ceiling keeps its own, smaller limit. */
    @Test
    fun theSmallerOfLensRangeAndCeilingWins() {
        val config = CoachConfig.forBoundLens(
            canZoom = true,
            zoomRange = 1f..2f,
            isFrontFacing = false,
            viewAspect = 3f / 4f,
            maxSafeZoom = 4.25f,
        )

        assertEquals(2f, config.maxZoom, 0.0001f)
        assertEquals(4.25f, config.maxSafeZoom, 0.0001f)
    }

    /** No ceiling derived is the pre-ceiling behaviour, bit for bit. */
    @Test
    fun aCallerWithNoProbeKeepsTheLensRange() {
        val config = CoachConfig.forBoundLens(
            canZoom = true,
            zoomRange = 1f..10f,
            isFrontFacing = false,
            viewAspect = 3f / 4f,
        )

        assertEquals(10f, config.maxZoom, 0.0001f)
        assertTrue(config.maxSafeZoom.isInfinite())
    }

    // ------------------------------------------------ end to end, through the controller

    /**
     * THE REPORTED BUG, reproduced and fixed: the frame wants more magnification than the sensor
     * has pixels for.
     *
     * What must happen: no lens move at all, a photo still taken, and the device's limit stated
     * once. What must NOT happen: a SetZoom above the ceiling (the soft photo the owner saw), or a
     * refusal to shoot.
     *
     * WHY the ceiling here is 1.2x rather than the 2x of the report: this fixture's frame comes
     * from the real scorer, whose [CandidateGenerator.MIN_AREA_FRACTION] floor of 18% of the frame
     * area keeps the smallest crop a synthetic scene can offer at about 1.33x - a 3x frame cannot
     * be produced through `scan()` at all. The 3x-wanted / 2x-available case is proven where the
     * number actually comes from, in [theCropIsCappedAtTheCeilingRatherThanUpscaled] and
     * [theSolverNeverPublishesARatioAboveTheCeiling]; this test proves the CONTROLLER's behaviour
     * on the same rule with a ceiling the fixture can exceed. 1.2x is not invented either: it is
     * what a small sensor gives, e.g. 1296x1728 delivering a 1080x1440 crop.
     */
    @Test
    fun aFrameBeyondTheCeilingIsCroppedRatherThanOverZoomed() {
        val controller = CoachController(controllerConfigFor(ceiling = 1.2f))
        controller.onFrame(frameAt(0L), centredBox(SMALL_SUBJECT))
        val target = scannedTarget(controller)
        val wanted = wantedRatioOf(target)

        assertTrue("the fixture must want more than the ceiling, wanted $wanted", wanted > 1.21f)

        val run = drive(controller, target)

        assertTrue("the shutter must still arm, the photo is still there", run.armedFrames >= 1)
        assertEquals("exactly one photo", 1, run.photos)
        assertTrue("the lens must not be moved at all, got ${run.zoomRatios}", run.zoomRatios.isEmpty())
        assertTrue(
            "no ratio above the ceiling may ever be issued, got ${run.zoomRatios}",
            run.zoomRatios.all { ratio -> ratio <= 1.2f + 0.0001f },
        )
        assertEquals(
            "the device's limit is said once, as a fact, not repeated every attempt",
            1,
            run.ceilingCaptions,
        )
        assertTrue(
            "the caption must name the ceiling the phone can actually deliver, was ${run.ceilingCaptionText}",
            run.ceilingCaptionText?.contains("1.2x") == true,
        )
        assertTrue(
            "and it must describe the device rather than the app failing",
            run.ceilingCaptionText?.contains("phone") == true,
        )
    }

    /**
     * The existing behaviour, unchanged: a flagship whose ceiling is 4.25x still zooms to the
     * frame, because the ratio it wants is one the sensor can deliver with real pixels.
     */
    @Test
    fun aFlagshipStillZoomsToTheFrame() {
        val controller = CoachController(controllerConfigFor(ceiling = 4.25f))
        controller.onFrame(frameAt(0L), centredBox(SMALL_SUBJECT))
        val target = scannedTarget(controller)
        val wanted = wantedRatioOf(target)

        assertTrue("the fixture must be inside the ceiling, wanted $wanted", wanted < 4.25f)

        val run = drive(controller, target)

        assertEquals("exactly one photo", 1, run.photos)
        assertEquals("exactly one lens move, as before", 1, run.zoomRatios.size)
        assertEquals(
            "the zoom is the ratio that makes the photo BE the frame",
            wanted.toDouble(),
            run.zoomRatios[0].toDouble(),
            0.001,
        )
        assertTrue("and it is inside the ceiling", run.zoomRatios[0] <= 4.25f)
        assertEquals("nothing to explain: the device can do this", 0, run.ceilingCaptions)
    }

    // ------------------------------------------------ fixtures

    /** One controller run, reduced to what these tests assert on. */
    private class Run(
        val zoomRatios: List<Float>,
        val photos: Int,
        val armedFrames: Int,
        val ceilingCaptions: Int,
        val ceilingCaptionText: String?,
    )

    /**
     * Walks the recommended frame to the centre of the viewfinder and collects what the coach did.
     *
     * The frame is anchored to the subject on the first frame after the scan, so the walk has to be
     * simulated the way the solver's own model describes it: one frame with the subject where the
     * scan found it, then frames with the subject moved so the FRAME's centre lands on the
     * viewfinder's centre. Feeding a subject already in the final position would re-anchor the frame
     * there and the coach would sit in GUIDING forever, correcting a composition that never
     * changes.
     *
     * The subject is kept at the target's own height, so the only thing the walk changes is
     * position - the frame the coach is asked to realise stays the one the scan chose.
     */
    private fun drive(controller: CoachController, target: DetectRect): Run {
        val zoomRatios = mutableListOf<Float>()
        var photos = 0
        var armedFrames = 0
        var ceilingCaptions = 0
        var captionText: String? = null
        var timestamp = 10L

        // The anchor frame: the subject exactly where the scan measured it.
        controller.onFrame(frameAt(timestamp), subjectAt(target, dy = 0f))
        timestamp += FRAME_MS
        val dy = 0.5f - target.cy

        repeat(60) {
            val commands = controller.onFrame(frameAt(timestamp), subjectAt(target, dy))
            timestamp += FRAME_MS
            for (command in commands) {
                when (command) {
                    is CoachCommand.SetZoom -> zoomRatios += command.ratio
                    is CoachCommand.Instruction -> {
                        // The guidance captions are instructions; the ceiling fact is the only
                        // one that talks about the phone's sharpness.
                        if (command.text.contains("stays sharp")) {
                            ceilingCaptions++
                            captionText = command.text
                        }
                    }

                    CoachCommand.Capture -> photos++
                    CoachCommand.ClearGuidance,
                    CoachCommand.HapticTick,
                    is CoachCommand.ShowTarget -> Unit
                }
            }
            if (controller.mode == CoachMode.ARMED) armedFrames++
        }
        return Run(zoomRatios, photos, armedFrames, ceilingCaptions, captionText)
    }

    /** A 4:3 subject box of [target]'s height, centred on the target and displaced by [dy]. */
    private fun subjectAt(target: DetectRect, dy: Float): DetectRect {
        val height = target.height
        val width = height * 0.75f
        val cy = target.cy + dy
        return DetectRect(
            left = target.cx - width / 2f,
            top = cy - height / 2f,
            right = target.cx + width / 2f,
            bottom = cy + height / 2f,
        )
    }

    /** A back lens with a 1..10 range, limited by the sensor ceiling the probe derived. */
    private fun controllerConfigFor(ceiling: Float): CoachConfig = CoachConfig.forBoundLens(
        canZoom = true,
        zoomRange = 1f..10f,
        isFrontFacing = false,
        viewAspect = 3f / 4f,
        maxSafeZoom = ceiling,
    )

    private fun wantedRatioOf(target: DetectRect): Float =
        GuidanceSolver.realisingZoomRatio(
            NormRect(target.left, target.top, target.right, target.bottom)
        )

    /** A solver frame whose target is [THIRD_OF_PREVIEW] and whose subject sits inside it. */
    private fun frameWanting(ratio: Float): GuidanceFrame = GuidanceFrame(
        subject = NormRect(0.45f, 0.45f, 0.55f, 0.55f),
        target = NormRect(
            left = 0.5f - 1f / (2f * ratio),
            top = 0.5f - 1f / (2f * ratio),
            right = 0.5f + 1f / (2f * ratio),
            bottom = 0.5f + 1f / (2f * ratio),
        ),
        rollDegrees = 0f,
        clippedHighlights = 0f,
        clippedShadows = 0f,
        timestampMs = 0L,
    )

    private companion object {
        /** A frame whose long axis is a third of the preview, i.e. it asks for 3x. */
        val THIRD_OF_PREVIEW: NormRect = NormRect(1f / 3f, 1f / 3f, 2f / 3f, 2f / 3f)

        /** Small enough that the scorer's crop asks for well over 2x. */
        const val SMALL_SUBJECT = 0.16f

        /** One frame interval at 30 fps. */
        const val FRAME_MS = 33L
    }
}
