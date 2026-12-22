package app.sightline.feature_camera.frame

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The yellow frame's geometry, asserted on a plain JVM.
 *
 * ## WHAT these tests are careful NOT to assert
 *
 * Not one of them states a size the frame should have. The frame's size is the analysis's output, so a
 * test that asserted "the frame is 8% of the preview" would be asserting that the app ignores what the
 * coach measured. Every expectation below is either derived from the input (the rectangle the coach
 * supplied, scaled to pixels) or a property that must hold at any size (the handle sits on the
 * bottom-right corner, the horizon line sits at the vertical centre, a manual drag stays inside the
 * preview). Several tests deliberately use a frame covering a third of the preview and a frame covering
 * a twelfth in the same assertion, to pin that both are drawn as supplied.
 *
 * ## The fixture
 *
 * A 411 x 548 preview at 1 px per dp, so every expected number can be read as dp.
 */
class FrameGeometryTest {

    /** The preview box: 411 x 548, the reference device's photo frame, 1 px per dp. */
    private val preview = FrameRect.ofSize(left = 0f, top = 0f, width = 411f, height = 548f)

    /** [MinFrameSizeDp] in pixels, at this fixture's 1 px per dp. */
    private val minSize = MinFrameSizeDp

    /** A frame in the middle of the preview, well clear of every edge: 100 x 100 at (100, 100). */
    private val middle = FrameRect.ofSize(left = 100f, top = 100f, width = 100f, height = 100f)

    private val tolerance = 0.001f

    // ---- The supplied rect is what is drawn ----------------------------------------------

    /**
     * The analysed rectangle is drawn unchanged, whatever size it is.
     *
     * The three cases are the ones that would break a hardcoded size: a rectangle covering a third of
     * the preview, one covering a twelfth, and the full-width band the previous implementation drew -
     * which must now be drawn as a band, because the analysis asked for one. The frame has no opinion
     * about any of them.
     */
    @Test
    fun theSuppliedRectIsDrawnUnchangedAtAnySize() {
        val cases = listOf(
            // left, top, right, bottom in normalised analysis coordinates.
            listOf(0.30f, 0.35f, 0.64f, 0.53f),
            listOf(0.40f, 0.42f, 0.48f, 0.50f),
            listOf(0.00f, 0.00f, 1.00f, 0.42f),
            listOf(0.10f, 0.10f, 0.90f, 0.90f),
        )

        cases.forEach { edges ->
            val rect = frameRectOf(edges[0], edges[1], edges[2], edges[3], preview)

            assertEquals("left of $edges", preview.width * edges[0], rect.left, tolerance)
            assertEquals("top of $edges", preview.height * edges[1], rect.top, tolerance)
            assertEquals("right of $edges", preview.width * edges[2], rect.right, tolerance)
            assertEquals("bottom of $edges", preview.height * edges[3], rect.bottom, tolerance)
            assertEquals(
                "width of $edges",
                preview.width * (edges[2] - edges[0]),
                rect.width,
                tolerance,
            )
        }
    }

    /**
     * A rectangle smaller than the manual floor is still drawn at the size the analysis asked for.
     *
     * [MinFrameSizeDp] is a floor on the user's drag, not on the coach's measurement: a distant face is
     * legitimately smaller than a grabbable box, and enlarging it would be the app overruling its own
     * analysis.
     */
    @Test
    fun theManualMinimumIsNotAppliedToTheAnalysedRect() {
        val tiny = frameRectOf(0.50f, 0.50f, 0.52f, 0.52f, preview)

        assertTrue("the analysed rect is below the manual floor", tiny.width < minSize)
        assertEquals(preview.width * 0.02f, tiny.width, tolerance)
    }

    /** A rectangle supplied at the preview's edge is not moved inward by the projection. */
    @Test
    fun anAnalysedRectAtTheEdgeIsNotNudgedInward() {
        val rect = frameRectOf(0f, 0f, 0.25f, 0.25f, preview)

        assertEquals(preview.left, rect.left, tolerance)
        assertEquals(preview.top, rect.top, tolerance)
    }

    /**
     * A rectangle that arrives partly outside the preview is translated back in, not clipped.
     *
     * This is the hard invariant: the frame is a crop of what is currently on screen, so it can never
     * extend past the picture. Each case leaves one or two edges outside and asserts that the frame is
     * wholly inside afterwards, and that it kept its size - a clamp that shrank the frame would be a
     * different, silent edit to what the analysis asked for.
     */
    @Test
    fun aCoachRectPartlyOutsideThePreviewIsClampedFullyInside() {
        val cases = listOf(
            listOf(-0.20f, 0.10f, 0.30f, 0.40f),
            listOf(0.80f, 0.10f, 1.40f, 0.40f),
            listOf(0.30f, -0.30f, 0.60f, 0.20f),
            listOf(0.30f, 0.80f, 0.60f, 1.30f),
            listOf(-0.40f, -0.40f, 0.40f, 0.40f),
        )

        cases.forEach { edges ->
            val rect = frameRectOf(edges[0], edges[1], edges[2], edges[3], preview)

            assertInsidePreview(rect, "edges $edges")
            assertEquals(
                "a clamp must not resize the frame: $edges",
                preview.width * (edges[2] - edges[0]),
                rect.width,
                tolerance,
            )
        }
    }

    /**
     * A rectangle larger than the preview is scaled down to fit, keeping its aspect ratio.
     *
     * Clipping would silently change the crop the analysis asked for and could cut the subject it
     * centred; scaling keeps both the shape and the framing.
     */
    @Test
    fun aCoachRectLargerThanThePreviewIsScaledDownToFit() {
        val rect = frameRectOf(-0.50f, -0.50f, 1.50f, 1.50f, preview)

        assertInsidePreview(rect, "a rect twice the preview's size")
        assertTrue("it must not exceed the preview's width", rect.width <= preview.width + tolerance)
        assertTrue("it must not exceed the preview's height", rect.height <= preview.height + tolerance)

        // The analysed rect was square in normalised space; scaled, it must still be the shape the
        // preview can hold - i.e. it fills the preview on its binding axis and keeps its proportions.
        val analysedAspect = (1.50f - -0.50f) / (1.50f - -0.50f)
        val drawnAspect = (rect.width / preview.width) / (rect.height / preview.height)
        assertEquals("the aspect ratio is preserved", analysedAspect, drawnAspect, tolerance)
    }

    /** Every analysed rect this function can be handed comes out wholly inside the preview. */
    @Test
    fun everyAnalysedRectIsFullyInsideThePreview() {
        val cases = listOf(
            listOf(0f, 0f, 1f, 1f),
            listOf(-1f, -1f, 2f, 2f),
            listOf(-0.5f, 0.2f, 0.5f, 0.8f),
            listOf(0.9f, 0.9f, 1.1f, 1.1f),
            listOf(0.45f, 0.45f, 0.55f, 0.55f),
            listOf(-0.9f, 0.4f, 0.1f, 0.6f),
        )

        cases.forEach { edges ->
            assertInsidePreview(
                frameRectOf(edges[0], edges[1], edges[2], edges[3], preview),
                "edges $edges",
            )
        }
    }

    /** A rect with no area is drawn as nothing, rather than as an inside-out box. */
    @Test
    fun aRectWithNoAreaIsEmptyRatherThanInverted() {
        val rect = frameRectOf(0.40f, 0.40f, 0.40f, 0.40f, preview)

        assertEquals(0f, rect.width, tolerance)
        assertEquals(0f, rect.height, tolerance)
    }

    // ---- Which rect wins -----------------------------------------------------------------

    /** With nobody dragging, the coach's rectangle is what is drawn. */
    @Test
    fun theCoachRectWinsWhenTheUserIsNotDragging() {
        val coach = frameRectOf(0.2f, 0.2f, 0.6f, 0.6f, preview)
        val manual = FrameRect.ofSize(left = 10f, top = 10f, width = 50f, height = 50f)

        val resolved = resolveFrame(coach = coach, manual = manual, dragging = false)

        assertSame("the analysed rect is the one on screen", coach, resolved)
    }

    /** While the user is dragging, their adjustment is what is drawn. */
    @Test
    fun theManualRectWinsWhileTheUserIsDragging() {
        val coach = frameRectOf(0.2f, 0.2f, 0.6f, 0.6f, preview)
        val manual = FrameRect.ofSize(left = 10f, top = 10f, width = 50f, height = 50f)

        val resolved = resolveFrame(coach = coach, manual = manual, dragging = true)

        assertSame("the finger on the frame wins", manual, resolved)
    }

    /** A drag that has not yet produced a rect still leaves the coach's rect on screen. */
    @Test
    fun aDragWithNoAdjustmentYetStillDrawsTheCoachRect() {
        val coach = frameRectOf(0.2f, 0.2f, 0.6f, 0.6f, preview)

        val resolved = resolveFrame(coach = coach, manual = null, dragging = true)

        assertSame(coach, resolved)
    }

    /** With no coach target, a leftover manual adjustment is still drawable rather than a blank screen. */
    @Test
    fun aManualRectSurvivesACoachThatHasNoTarget() {
        val manual = FrameRect.ofSize(left = 10f, top = 10f, width = 50f, height = 50f)

        assertSame(manual, resolveFrame(coach = null, manual = manual, dragging = false))
    }

    /** With neither, there is no frame and nothing is drawn. */
    @Test
    fun withNeitherRectThereIsNoFrame() {
        assertNull(resolveFrame(coach = null, manual = null, dragging = false))
        assertNull(resolveFrame(coach = null, manual = null, dragging = true))
    }

    // ---- The manual resize ---------------------------------------------------------------

    /** A drag right and down grows the frame, and only its right and bottom edges move. */
    @Test
    fun aDragRightAndDownGrowsTheFrameFromItsTopLeft() {
        val result = resizeFromDrag(middle, Offset(40f, 25f), minSize, preview)

        assertEquals("left is the anchor", middle.left, result.left, tolerance)
        assertEquals("top is the anchor", middle.top, result.top, tolerance)
        assertEquals(middle.right + 40f, result.right, tolerance)
        assertEquals(middle.bottom + 25f, result.bottom, tolerance)
        assertTrue("the frame grew", result.width > middle.width && result.height > middle.height)
    }

    /** A drag up and left shrinks the frame, and stops dead at the minimum on both axes. */
    @Test
    fun aDragUpAndLeftShrinksTheFrameAndStopsAtTheMinimum() {
        val shrunk = resizeFromDrag(middle, Offset(-60f, -60f), minSize, preview)
        assertEquals(middle.width - 60f, shrunk.width, tolerance)
        assertEquals(middle.height - 60f, shrunk.height, tolerance)

        // A second, far larger pull in the same direction: the floor is a floor, not a speed limit.
        val floored = resizeFromDrag(middle, Offset(-500f, -500f), minSize, preview)
        assertEquals(minSize, floored.width, tolerance)
        assertEquals(minSize, floored.height, tolerance)
        assertEquals("the anchor did not move", middle.left, floored.left, tolerance)
        assertEquals("the anchor did not move", middle.top, floored.top, tolerance)
    }

    /** A drag past the preview's right and bottom edges clamps the frame to the preview. */
    @Test
    fun aDragPastThePreviewEdgeClampsToThePreview() {
        val nearCorner = FrameRect.ofSize(left = 300f, top = 450f, width = 100f, height = 90f)

        val result = resizeFromDrag(nearCorner, Offset(400f, 400f), minSize, preview)

        assertEquals("right edge stops at the preview", preview.right, result.right, tolerance)
        assertEquals("bottom edge stops at the preview", preview.bottom, result.bottom, tolerance)
    }

    /**
     * A drag that would put the right edge to the left of the left edge cannot invert the rect.
     *
     * This is the case a naive `right + drag.x` gets wrong: it produces a negative width, and a
     * negative-width rect draws inside out and moves the corner handle to the other side.
     */
    @Test
    fun aDragThatWouldInvertTheRectDoesNot() {
        val result = resizeFromDrag(middle, Offset(-5000f, -5000f), minSize, preview)

        assertTrue("width must stay positive, was ${result.width}", result.width > 0f)
        assertTrue("height must stay positive, was ${result.height}", result.height > 0f)
        assertTrue("right may not pass left", result.right >= result.left + minSize)
        assertTrue("bottom may not pass top", result.bottom >= result.top + minSize)
        assertEquals("left is the anchor, so the rect cannot invert around it", middle.left, result.left, tolerance)
    }

    /** A resize never moves the top-left, whatever direction the drag goes. */
    @Test
    fun aResizeNeverMovesTheAnchor() {
        val drags = listOf(
            Offset(10f, 0f),
            Offset(0f, 10f),
            Offset(-10f, -10f),
            Offset(1000f, -1000f),
            Offset(-1000f, 1000f),
        )

        drags.forEach { drag ->
            val result = resizeFromDrag(middle, drag, minSize, preview)
            assertEquals("drag $drag moved left", middle.left, result.left, tolerance)
            assertEquals("drag $drag moved top", middle.top, result.top, tolerance)
        }
    }

    /**
     * The minimum wins over a preview that is itself smaller than the minimum.
     *
     * WHY this is the right way round: a frame below the floor cannot be resized back up, because its
     * own handle covers it. A frame slightly too big is recoverable with one drag; one that is too
     * small is not.
     */
    @Test
    fun theManualMinimumWinsOverAPreviewSmallerThanTheMinimum() {
        val sliver = FrameRect.ofSize(left = 0f, top = 0f, width = 411f, height = 10f)
        val start = FrameRect.ofSize(left = 10f, top = 0f, width = 40f, height = 8f)

        val result = resizeFromDrag(start, Offset(0f, 100f), minSize, sliver)

        assertEquals(minSize, result.height, tolerance)
    }

    /** A manual resize can grow an analysed rect well past its size, up to the preview's edge. */
    @Test
    fun aManualResizeCanGrowASmallAnalysedRect() {
        val analysed = frameRectOf(0.30f, 0.30f, 0.36f, 0.36f, preview)

        val grown = resizeFromDrag(analysed, Offset(200f, 200f), minSize, preview)

        assertTrue("it grew", grown.width > analysed.width)
        assertEquals(analysed.left, grown.left, tolerance)
        assertEquals(analysed.width + 200f, grown.width, tolerance)
    }

    // ---- The manual move -----------------------------------------------------------------

    /** A move translates the frame and changes neither of its dimensions. */
    @Test
    fun aMoveTranslatesWithoutResizing() {
        val result = moveFromDrag(middle, Offset(30f, -40f), preview)

        assertEquals(middle.left + 30f, result.left, tolerance)
        assertEquals(middle.top - 40f, result.top, tolerance)
        assertEquals(middle.right + 30f, result.right, tolerance)
        assertEquals(middle.bottom - 40f, result.bottom, tolerance)
        assertEquals(middle.width, result.width, tolerance)
        assertEquals(middle.height, result.height, tolerance)
    }

    /** Every edge clamps: the frame is stopped at the preview's four sides, never pushed past one. */
    @Test
    fun movingClampsAtEveryEdge() {
        val leftEdge = moveFromDrag(middle, Offset(-1000f, 0f), preview)
        assertEquals("left clamps at the preview's left", preview.left, leftEdge.left, tolerance)
        assertEquals("and the frame keeps its width", middle.width, leftEdge.width, tolerance)

        val topEdge = moveFromDrag(middle, Offset(0f, -1000f), preview)
        assertEquals("top clamps at the preview's top", preview.top, topEdge.top, tolerance)

        val rightEdge = moveFromDrag(middle, Offset(1000f, 0f), preview)
        assertEquals("right clamps at the preview's right", preview.right, rightEdge.right, tolerance)

        val bottomEdge = moveFromDrag(middle, Offset(0f, 1000f), preview)
        assertEquals("bottom clamps at the preview's bottom", preview.bottom, bottomEdge.bottom, tolerance)
    }

    /**
     * A diagonal drag into a corner still moves on the axis that has room.
     *
     * WHY: the clamp is applied to the drag per axis, not to the result as a whole. Clamping the result
     * would freeze both axes the moment one overshot, and the frame would stick short of the corner the
     * user was heading for.
     */
    @Test
    fun aDiagonalDragIntoACornerStillReachesIt() {
        val result = moveFromDrag(middle, Offset(-1000f, 20f), preview)

        assertEquals(preview.left, result.left, tolerance)
        assertEquals("the vertical component still applied", middle.top + 20f, result.top, tolerance)
    }

    /** An oversized frame is pinned to the preview's leading edge rather than pushed off the far one. */
    @Test
    fun anOversizedFrameIsPinnedToTheLeadingEdge() {
        val oversized = FrameRect.ofSize(left = -50f, top = -50f, width = 600f, height = 700f)

        val result = moveFromDrag(oversized, Offset(100f, 100f), preview)

        assertEquals(preview.left, result.left, tolerance)
        assertEquals(preview.top, result.top, tolerance)
    }

    // ---- The handle ----------------------------------------------------------------------

    /** The handle's centre is the frame's bottom-right corner, at whatever size the frame is. */
    @Test
    fun theHandleCentreIsOnTheBottomRightCornerAtAnySize() {
        val radius = FrameHandleDiameterDp / 2f
        val rects = listOf(
            middle,
            frameRectOf(0.30f, 0.35f, 0.64f, 0.53f, preview),
            frameRectOf(0.40f, 0.42f, 0.48f, 0.50f, preview),
            frameRectOf(0.00f, 0.00f, 1.00f, 0.42f, preview),
        )

        rects.forEach { rect ->
            val centre = handleCentre(rect, radius)
            assertEquals("x is the right edge of $rect", rect.right, centre.x, tolerance)
            assertEquals("y is the bottom edge of $rect", rect.bottom, centre.y, tolerance)
        }
    }

    /** The dot's touch target reaches past the dot, and is centred on the corner. */
    @Test
    fun theHandleTargetIsLargerThanTheDotAndCentredOnTheCorner() {
        val radius = FrameHandleDiameterDp / 2f
        val reach = radius * HandleHitFactor
        val corner = handleCentre(middle, radius)

        assertTrue("the corner itself is on the target", isOnHandle(middle, corner, radius))
        assertTrue(
            "a point inside the target is on it",
            isOnHandle(middle, Offset(corner.x - reach * 0.9f, corner.y), radius),
        )
        assertFalse(
            "a point outside the target is not",
            isOnHandle(middle, Offset(corner.x - reach * 1.1f, corner.y), radius),
        )
        assertFalse(
            "the frame's top-left corner is nowhere near the handle",
            isOnHandle(middle, Offset(middle.left, middle.top), radius),
        )
    }

    // ---- The horizon line ----------------------------------------------------------------

    /**
     * The horizon line follows the frame's vertical centre, at whatever height the analysis put it.
     *
     * Four frames at four different heights: the line's y is each frame's own centre, never a fixed
     * fraction of the preview.
     */
    @Test
    fun theHorizonLineSitsAtTheFramesVerticalCentreAtAnyHeight() {
        val rects = listOf(
            frameRectOf(0.30f, 0.10f, 0.60f, 0.20f, preview),
            frameRectOf(0.30f, 0.35f, 0.60f, 0.53f, preview),
            frameRectOf(0.30f, 0.70f, 0.60f, 0.95f, preview),
            middle,
        )

        rects.forEach { rect ->
            val (start, end) = horizonLine(rect, preview.width)
            assertEquals("the line sits at the centre of $rect", rect.centreY, start.y, tolerance)
            assertEquals("the line is horizontal", start.y, end.y, tolerance)
            assertEquals("it starts on the frame's right edge", rect.right, start.x, tolerance)
            assertTrue("it runs outwards, away from the frame", end.x >= start.x)
        }
    }

    /** Its length is 35% of the frame's width, so a bigger analysed rect gets a longer reference. */
    @Test
    fun theHorizonLineIsThirtyFivePercentOfTheFrameWidth() {
        val rects = listOf(
            frameRectOf(0.10f, 0.10f, 0.40f, 0.40f, preview),
            frameRectOf(0.40f, 0.40f, 0.48f, 0.48f, preview),
        )

        rects.forEach { rect ->
            val (start, end) = horizonLine(rect, preview.width)
            assertEquals(rect.width * HorizonLengthFraction, end.x - start.x, tolerance)
            assertEquals(rect.width * HorizonLengthFraction, horizonLength(rect), tolerance)
        }
    }

    /** A frame at the preview's right edge gets a reference that stops at the picture's edge. */
    @Test
    fun theHorizonLineIsClampedToThePreviewWidth() {
        val atEdge = FrameRect.ofSize(left = 361f, top = 100f, width = 50f, height = 100f)

        val (start, end) = horizonLine(atEdge, preview.width)

        assertEquals(preview.width, start.x, tolerance)
        assertEquals("clamped to the preview, not drawn off it", preview.width, end.x, tolerance)
    }

    // ---- The captions --------------------------------------------------------------------

    /** While sizing, the caption is the spec's sentence, exactly. */
    @Test
    fun captionForSizingIsTheSpecSentence() {
        assertEquals(
            "Size the frame. It locks when you let go.",
            captionFor(FrameState.Sizing),
        )
    }

    /** While positioning, the caption is the spec's sentence, exactly. */
    @Test
    fun captionForPositioningIsTheSpecSentence() {
        assertEquals(
            "Snap the frame. It locks when you're set.",
            captionFor(FrameState.Positioning),
        )
    }

    /** The coach's instruction takes the line whenever it has something usable to say. */
    @Test
    fun theCoachsCopyWinsWheneverItHasSomethingToSay() {
        val line = instructionLine(
            coachInstruction = "Pan left to centre the branch.",
            manipulation = FrameState.Sizing,
        )

        assertEquals("Pan left to centre the branch.", line)
    }

    /**
     * A distance instruction is never rendered: the neutral frame caption takes the line instead.
     *
     * The user may be against a wall, on a cliff edge or photographing something that cannot be
     * approached, and an instruction they cannot follow is worse than none - it tells them they are doing
     * it wrong when they are not. The two verbs that produce distance copy today are STEP_BACK and
     * STEP_CLOSER, rendered by the coach as "Step back" and "Step closer".
     */
    @Test
    fun aStepBackInstructionIsNeverRendered() {
        val neutral = captionFor(FrameState.Positioning)

        assertEquals(neutral, instructionLine(coachInstruction = "Step back", manipulation = null))
        assertEquals(neutral, instructionLine(coachInstruction = "Step closer", manipulation = null))
        assertEquals(
            neutral,
            instructionLine(coachInstruction = "  step BACK  ", manipulation = FrameState.Sizing),
        )
    }

    /** The filter matches the distance phrases and leaves every other instruction alone. */
    @Test
    fun onlyDistanceInstructionsAreFilteredOut() {
        assertTrue(asksToChangeDistance("Step back"))
        assertTrue(asksToChangeDistance("Step closer"))
        assertTrue(asksToChangeDistance("step back a little"))
        assertFalse(asksToChangeDistance("Pan left a little"))
        assertFalse(asksToChangeDistance("Tilt down"))
        assertFalse(asksToChangeDistance("Level the horizon"))
        assertFalse(asksToChangeDistance("Hold it there"))
    }

    /** With the coach silent, the frame's caption is what is left to say. */
    @Test
    fun theFramesCaptionTakesTheLineWhenTheCoachIsSilent() {
        assertEquals(
            "Size the frame. It locks when you let go.",
            instructionLine(coachInstruction = null, manipulation = FrameState.Sizing),
        )
        assertEquals(
            "Snap the frame. It locks when you're set.",
            instructionLine(coachInstruction = "   ", manipulation = FrameState.Positioning),
        )
    }

    /** Nothing to say at all is null, not an empty caption and not a line of spaces. */
    @Test
    fun withNothingToSayThereIsNoLine() {
        assertNull(instructionLine(coachInstruction = null, manipulation = null))
        assertNull(instructionLine(coachInstruction = "   ", manipulation = null))
    }

    /** A frame with a caption always has one, so the line never silently disappears mid-drag. */
    @Test
    fun everyManipulationHasCopy() {
        FrameState.entries.forEach { state ->
            assertNotNull("state $state has no caption", captionFor(state))
            assertTrue("state $state's caption is empty", captionFor(state).isNotBlank())
        }
    }

    /**
     * Asserts the frame is wholly inside the preview, with a message that names the case.
     *
     * Written once because it is the invariant the whole widget rests on: the frame is a crop of what is
     * on screen, and a frame that overhung the picture would be promising a crop of something the user
     * cannot see.
     */
    private fun assertInsidePreview(rect: FrameRect, label: String) {
        assertTrue("$label: left ${rect.left} is outside the preview", rect.left >= preview.left - tolerance)
        assertTrue("$label: top ${rect.top} is outside the preview", rect.top >= preview.top - tolerance)
        assertTrue("$label: right ${rect.right} is outside the preview", rect.right <= preview.right + tolerance)
        assertTrue(
            "$label: bottom ${rect.bottom} is outside the preview",
            rect.bottom <= preview.bottom + tolerance,
        )
        assertTrue("$label: the rect has no width", rect.width > 0f)
        assertTrue("$label: the rect has no height", rect.height > 0f)
    }
}
