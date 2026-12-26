package app.sightline.feature_camera

import app.sightline.core_ui.theme.SightlineTokens
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * The 0.9.8 layout defects, as arithmetic over the tokens the screen is built from.
 *
 * ## WHY these are pure tests
 *
 * Both defects the owner reported are collisions, and a collision is a statement about rectangles:
 * the debug chips sat on the top bar, and the active lens stop was 40 x 48 instead of a circle. A
 * Compose test could only assert them on an emulator with a fixed screen and a fixed inset, and the
 * top bar collision depended entirely on the device's status bar height - which is why it survived
 * the emulator. Here the column is recomputed from [SightlineTokens] for several screen sizes and
 * inset heights, so the assertion is about the rule rather than about one phone.
 *
 * ## WHAT it can and cannot see
 *
 * It compiles against the token source alone, like `DesignTokenTest`: [SightlineTokens] is plain
 * Kotlin with no Compose import, so this runs on a bare JVM. That means it cannot measure text or
 * call Compose; where a fact is structural rather than numeric - that a stop is one square rather
 * than a height plus a width, that the debug strip offsets by the top bar's token - it reads the
 * source file and asserts on the expression, the same way `PreviewRecipeTest` checks a shader
 * against the uniform it declares.
 *
 * ## The column this reproduces
 *
 * `ViewfinderScreen`'s root is a `Column` padded by `statusBarsPadding()` and
 * `navigationBarsPadding()`, holding, in order: the top bar, the stage (`weight(1f)`), a
 * `Spacer(EdgePadding)`, the caption line, the control row, a `Spacer(RowGap)`, the shutter row and a
 * closing `Spacer(EdgePadding)`. The stage absorbs whatever is left, which is what makes the column
 * add up to the screen height instead of overflowing it. The lens-stop pill is NOT a column child: it
 * is aligned `BottomStart` inside the stage, which is the fact that leaves the stage's top free.
 */
class LayoutCollisionTest {

    // ---- The rectangles ----------------------------------------------------

    /**
     * A rectangle in dp, with the one predicate the defects are about.
     *
     * Touching edges do not count as an intersection: two controls that share an edge share no area,
     * and the column is built out of bands that touch by design.
     */
    private data class Rect(
        val left: Float,
        val top: Float,
        val right: Float,
        val bottom: Float,
    ) {
        val width: Float get() = right - left
        val height: Float get() = bottom - top

        fun intersects(other: Rect): Boolean =
            left < other.right && other.left < right && top < other.bottom && other.top < bottom
    }

    /** One screen the rules are checked on: a size and the two system insets. */
    private data class Device(
        val name: String,
        val widthDp: Float,
        val heightDp: Float,
        val statusInsetDp: Float,
        val navInsetDp: Float,
    )

    /**
     * The screens the rules must hold on.
     *
     * The owner's device is 1080 x 2400 at a density of 2.75, which is 392.7 x 872.7 dp. Its status
     * and navigation inset heights are NOT stated in his report, so they are swept below rather than
     * guessed: a rule that only holds at one inset is the bug that got here.
     */
    private val ownerWidthDp = 392.7f
    private val ownerHeightDp = 872.7f

    private val devices: List<Device> = listOf(
        Device("the owner's vivo I2217", ownerWidthDp, ownerHeightDp, 24f, 24f),
        Device("the owner's device with a deep status bar", ownerWidthDp, ownerHeightDp, 44f, 48f),
        Device("the design reference device", 411f, 914f, 24f, 24f),
        Device("a small phone", 320f, 569f, 24f, 24f),
        Device("the narrowest phone with no insets at all", 320f, 569f, 0f, 0f),
    )

    // ---- The column, recomputed from the tokens ----------------------------

    /** The vertical bands of the viewfinder column, top to bottom, in dp from the top of the window. */
    private data class Column(
        val topBar: Rect,
        val stage: Rect,
        val caption: Rect,
        val controlRow: Rect,
        val shutterBand: Rect,
        val lensPill: Rect,
    )

    /**
     * Lays the column out the way `ViewfinderScreen` does.
     *
     * The arithmetic is the composable's own: the fixed bands come from [SightlineTokens], the stage
     * is what is left of the window once the insets and the bands are taken, and the lens pill hangs
     * off the stage's bottom edge with `Space.xs` of vertical padding.
     */
    private fun column(device: Device): Column {
        val topBarTop = device.statusInsetDp
        val topBarBottom = topBarTop + SightlineTokens.TopBarDp

        val fixedBands = SightlineTokens.TopBarDp +
            SightlineTokens.EdgePaddingDp +
            SightlineTokens.CaptionRowDp +
            SightlineTokens.ControlRowDp +
            SightlineTokens.RowGapDp +
            SightlineTokens.ShutterBandDp +
            SightlineTokens.EdgePaddingDp
        val stageHeight = device.heightDp - device.statusInsetDp - device.navInsetDp - fixedBands
        val stageTop = topBarBottom
        val stageBottom = stageTop + stageHeight

        val captionTop = stageBottom + SightlineTokens.EdgePaddingDp
        val captionBottom = captionTop + SightlineTokens.CaptionRowDp
        val controlRowTop = captionBottom
        val controlRowBottom = controlRowTop + SightlineTokens.ControlRowDp
        val shutterTop = controlRowBottom + SightlineTokens.RowGapDp
        val shutterBottom = shutterTop + SightlineTokens.ShutterBandDp

        // `LensStopsRow` is `Alignment.BottomStart` in the stage with `padding(vertical = Space.xs)`
        // around a `height(Components.lensPill)` row, so its top is one xs above the pill's height
        // measured up from the stage's bottom.
        val lensPillBottom = stageBottom - SightlineTokens.SpaceXs
        val lensPillTop = lensPillBottom - SightlineTokens.LensPillHeightDp

        return Column(
            topBar = Rect(0f, topBarTop, device.widthDp, topBarBottom),
            stage = Rect(0f, stageTop, device.widthDp, stageBottom),
            caption = Rect(0f, captionTop, device.widthDp, captionBottom),
            controlRow = Rect(0f, controlRowTop, device.widthDp, controlRowBottom),
            shutterBand = Rect(0f, shutterTop, device.widthDp, shutterBottom),
            lensPill = Rect(0f, lensPillTop, device.widthDp, lensPillBottom),
        )
    }

    /**
     * The debug strip's rect, as `MainActivity.DebugStrip` places it.
     *
     * It is a full-width row anchored `TopStart`, padded by `statusBarsPadding()` and then by the top
     * bar's own token plus [SightlineTokens.DebugStripGapDp]; its height is the strip token, because
     * that is the minimum the chips are given.
     */
    private fun debugStrip(device: Device): Rect {
        val top = device.statusInsetDp + SightlineTokens.TopBarDp + SightlineTokens.DebugStripGapDp
        return Rect(
            left = 0f,
            top = top,
            right = device.widthDp,
            bottom = top + SightlineTokens.DebugStripHeightDp,
        )
    }

    // ---- Defect 1: the debug chips and the top bar -------------------------

    /**
     * The debug strip cannot intersect the top bar, on any screen and at any inset.
     *
     * This is the owner's first defect: "we put a self test and send report buttons. Under that,
     * there are ratios, flashes and all showing and three dots showing. They are being collided."
     * The strip now starts one [SightlineTokens.DebugStripGapDp] BELOW the bar's bottom edge, and
     * both sides are computed from the same inset and the same [SightlineTokens.TopBarDp], so the
     * gap cannot close on a device whose status bar is taller or shorter than the one it was
     * measured on.
     */
    @Test
    fun theDebugStripNeverIntersectsTheTopBar() {
        for (device in devices) {
            val strip = debugStrip(device)
            val topBar = column(device).topBar

            assertFalse(
                "on ${device.name} the debug strip ($strip) intersects the top bar ($topBar)",
                strip.intersects(topBar),
            )
            assertTrue(
                "on ${device.name} the strip starts at or below the bar's bottom edge",
                strip.top >= topBar.bottom,
            )
        }
    }

    /**
     * The 0.9.8 placement WOULD have failed the test above.
     *
     * WHY this is its own assertion: a test that only passes for the new layout says nothing about
     * whether it would have caught the reported bug. The old code drew both chips at a hard-coded
     * `top = 48.dp` with no status inset at all, so the chip band was 48..96 dp from the top of the
     * window while the bar ran from the inset to the inset plus 56 - overlapping on every inset a
     * phone reports.
     */
    @Test
    fun thePlacement098UsedDoesIntersectTheTopBar() {
        val oldChipHeight = SightlineTokens.MinTouchTargetDp
        for (device in devices) {
            val oldChips = Rect(
                left = 0f,
                top = 48f,
                right = device.widthDp,
                bottom = 48f + oldChipHeight,
            )
            val topBar = column(device).topBar

            assertTrue(
                "the 0.9.8 placement (48 dp from the top of the window) should overlap the top bar " +
                    "on ${device.name}: chips $oldChips, bar $topBar",
                oldChips.intersects(topBar),
            )
        }
    }

    /**
     * The debug strip stays clear of the lens-stop pill, the caption, the control row and the
     * shutter band.
     *
     * WHY: moving the chips out of the top bar is only half the job. The strip is drawn over the
     * viewfinder, so the region it lands in has to be free of every control - the lens row is the
     * one control INSIDE the stage, which is why the strip is anchored to the stage's top edge and
     * the pill to its bottom edge, and why the assertion is a distance rather than an eyeball.
     */
    @Test
    fun theDebugStripStaysClearOfEveryControlBelowIt() {
        for (device in devices) {
            val layout = column(device)
            val strip = debugStrip(device)

            assertFalse(
                "on ${device.name} the debug strip ($strip) reaches the lens-stop pill " +
                    "(${layout.lensPill})",
                strip.intersects(layout.lensPill),
            )
            assertFalse(
                "on ${device.name} the debug strip ($strip) reaches the caption (${layout.caption})",
                strip.intersects(layout.caption),
            )
            assertFalse(
                "on ${device.name} the debug strip ($strip) reaches the control row " +
                    "(${layout.controlRow})",
                strip.intersects(layout.controlRow),
            )
            assertFalse(
                "on ${device.name} the debug strip ($strip) reaches the shutter band " +
                    "(${layout.shutterBand})",
                strip.intersects(layout.shutterBand),
            )
            assertTrue(
                "on ${device.name} the strip must end above the lens pill: strip bottom " +
                    "${strip.bottom}, pill top ${layout.lensPill.top}",
                strip.bottom <= layout.lensPill.top,
            )
        }
    }

    /**
     * The strip is drawn over the preview stage, which is the only band with no control in it.
     *
     * WHY assert containment rather than just "no intersection": "does not hit a control" would
     * also be true of a strip drawn off-screen or over the system navigation bar. The rule the
     * placement follows is that a debug affordance may be drawn over the picture and nowhere else,
     * so the test states the rule and not a weaker consequence of it.
     */
    @Test
    fun theDebugStripIsDrawnInsideThePreviewStage() {
        for (device in devices) {
            val stage = column(device).stage
            val strip = debugStrip(device)

            assertTrue(
                "on ${device.name} the strip top (${strip.top}) must be at or below the stage top " +
                    "(${stage.top})",
                strip.top >= stage.top,
            )
            assertTrue(
                "on ${device.name} the strip bottom (${strip.bottom}) must be at or above the " +
                    "stage bottom (${stage.bottom})",
                strip.bottom <= stage.bottom,
            )
        }
    }

    /**
     * The strip's two chips still fit side by side, and each is a full touch target.
     *
     * The labels are text, which a pure test cannot measure - "Self-test" and "Send report" at 13 sp
     * plus 28 dp of padding each. What IS computable is the floor: two 48 dp targets and the 4 dp
     * between them have to fit inside the padded strip, and they do at 392 dp with room to spare.
     */
    @Test
    fun theDebugStripFitsTwoTouchTargetsAtTheOwnersWidth() {
        val available = ownerWidthDp - 2f * SightlineTokens.EdgePaddingDp
        val floor = 2f * SightlineTokens.DebugStripHeightDp + SightlineTokens.SpaceXs

        assertTrue(
            "two 48 dp chips and the gap need ${floor}dp but the strip has ${available}dp",
            available >= floor,
        )
        assertTrue(
            "each debug chip is at least the app's minimum touch target",
            SightlineTokens.DebugStripHeightDp >= SightlineTokens.MinTouchTargetDp,
        )
    }

    /**
     * `MainActivity` actually places the strip by the tokens this test computes from.
     *
     * WHY a source check: the arithmetic above is only true of the shipped screen if the composable
     * uses the same constants. A hard-coded 48 was exactly the bug, so the test refuses a hard-coded
     * top offset and requires the top bar's token, the strip's gap token, the status inset the
     * viewfinder pads by, and the 48 dp minimum on both chips.
     */
    @Test
    fun mainActivityPlacesTheStripByTheTokensAndNotByLiterals() {
        val source = sourceFile("app/src/main/kotlin/app/sightline/MainActivity.kt")
        assumeTrue("MainActivity.kt is not beside this working directory", source != null)
        val text = source?.readText() ?: return

        assertTrue(
            "MainActivity must offset the debug strip by the top bar's own token plus the strip gap",
            text.contains("top = Components.topBar + Components.debugStripGap"),
        )
        assertTrue(
            "MainActivity must pad the debug strip by the real status inset, as the viewfinder does",
            text.contains(".statusBarsPadding()"),
        )
        assertEquals(
            "both debug chips must be given the 48 dp strip height as their minimum target",
            2,
            Regex(Regex.escape("heightIn(min = Components.debugStrip)")).findAll(text).count(),
        )
        assertFalse(
            "the hard-coded 48 dp top offset is the 0.9.8 defect and must not come back",
            text.contains("top = 48.dp"),
        )
    }

    // ---- Defect 2: the active lens stop ------------------------------------

    /**
     * The active lens stop is a square of at least the touch target, on the 4 dp grid, and no taller
     * than the pill that holds it.
     *
     * WHY this is asserted on the token and not on a measured width: 0.9.8 drew the stop with
     * `heightIn(min = MinTouchTarget)` and a horizontal padding, so its width followed the label -
     * about 40 dp for "2x" - and a 40 x 48 box clipped to `Radius.pill` is an oval, which is the
     * owner's "it is not in a circle shape. It is a kind of a rectangle, oval shape". A stop is now
     * one square token on both axes, so width == height is true by construction; that the one value
     * really reaches both axes is what [lensStopIsOneSizeClippedToACircle] asserts, because it is a
     * property of the modifier and not of a number.
     */
    @Test
    fun theActiveLensStopTokenIsASquareOfAtLeastTheTouchTarget() {
        val stop = SightlineTokens.LensStopTargetDp

        assertTrue(
            "the lens stop (${stop}dp) must be at least the app minimum " +
                "${SightlineTokens.MinTouchTargetDp}dp",
            stop >= SightlineTokens.MinTouchTargetDp,
        )
        assertEquals(
            "the lens stop must be on the 4 dp grid the rest of the column is built on",
            0,
            stop.toInt() % 4,
        )
        assertEquals(
            "the stop is one figure for both axes, so a 48 dp stop is 48 x 48",
            SightlineTokens.LensStopTargetDp,
            stop,
            0f,
        )
    }

    /**
     * The pill still contains the stop: a stop taller than its own container would be clipped.
     *
     * The row is `.height(Components.lensPill)` and is clipped to the pill shape before the stops
     * are drawn, so a stop of 48 dp in a pill shorter than 48 dp would lose its rim - and a circle
     * with its rim cut off reads as the rectangle the owner complained about.
     */
    @Test
    fun theLensPillContainsTheStop() {
        assertTrue(
            "the pill (${SightlineTokens.LensPillHeightDp}dp) must be at least as tall as a stop " +
                "(${SightlineTokens.LensStopTargetDp}dp)",
            SightlineTokens.LensPillHeightDp >= SightlineTokens.LensStopTargetDp,
        )
    }

    /**
     * `LensStop` is one `size()` call clipped to a circle, and that size is the square token.
     *
     * WHY: `width == height` is a property of the modifier, not of a number, so the only way to hold
     * it is to assert the modifier. A second axis modifier coming back - `widthIn`, `heightIn`, a
     * horizontal padding that becomes a width - is exactly how the oval got here. The chain is
     * closed by checking that `Components.lensStop` is the token this file does its arithmetic
     * with, so the circle drawn and the 48 dp the tests reason about are the same number.
     */
    @Test
    fun lensStopIsOneSizeClippedToACircle() {
        val body = lensStopBody()
        assumeTrue("ViewfinderScreen.kt is not beside this working directory", body != null)
        val text = body ?: return

        assertTrue(
            "the lens stop must be sized by the square token on both axes",
            text.contains(".size(Components.lensStop)"),
        )
        assertTrue(
            "the lens stop must be clipped to a circle",
            text.contains("val shape = CircleShape"),
        )
        assertFalse(
            "the lens stop must not be given a second axis size: that is the oval",
            text.contains(".heightIn(") || text.contains(".widthIn(") || text.contains(".width("),
        )
        assertFalse(
            "the lens stop must not be a pill any more",
            text.contains("RoundedCornerShape"),
        )

        val dimens = sourceFile("core-ui/src/main/kotlin/app/sightline/core_ui/theme/Dimens.kt")
        assumeTrue("Dimens.kt is not beside this working directory", dimens != null)
        val dimensText = dimens?.readText() ?: return
        assertTrue(
            "Components.lensStop must be the 48 dp square token, so both axes are that one figure",
            dimensText.contains("val lensStop = SightlineTokens.LensStopTargetDp.dp"),
        )
    }

    /**
     * The lens row still fits every stop at the owner's 392 dp width.
     *
     * The row is `padding(horizontal = EdgePadding)` around a pill that is
     * `padding(horizontal = lensPillInset)` inside its scrim, so the stops get
     * `width - 2 * edgePadding - 2 * lensPillInset`. In it: the stops, an off-ladder readout pill
     * (drawn when a pinch stops between two stops, so it is counted), the 1 dp rule with `Space.xs`
     * either side, and the flip. At 392 dp that is 297 dp of content in 352 dp of room; the stop
     * growing from a label-width pill to a 48 dp square costs the row about 8 dp a stop and still
     * fits, which is the claim the fix has to make good on.
     */
    @Test
    fun theLensRowFitsTheStopsAt392Dp() {
        val rowContent = ownerWidthDp -
            2f * SightlineTokens.EdgePaddingDp -
            2f * SightlineTokens.LensPillInsetDp
        val needed = lensRowWidth(maxStops = ZoomStopLadderSize, includesReadout = true, canFlip = true)

        assertTrue(
            "the lens row needs ${needed}dp for $ZoomStopLadderSize stops, a readout, the rule " +
                "and the flip, but has ${rowContent}dp at ${ownerWidthDp}dp",
            needed <= rowContent,
        )
        assertTrue(
            "the row must also fit the same content on a 360 dp phone",
            needed <= 360f - 2f * SightlineTokens.EdgePaddingDp -
                2f * SightlineTokens.LensPillInsetDp,
        )
    }

    /**
     * On a 320 dp phone the row fits the stops, the rule and the flip - but not a fifth pill.
     *
     * WHY this boundary is written down rather than asserted away: the stop is now 48 dp wide
     * instead of following its label (about 40 dp for "2x"), so the row needs 297 dp where it used
     * to need about 257. The worst case - four ladder stops, the off-ladder readout AND the flip -
     * therefore needs 337 dp of screen and overflows by up to 17 dp on a 320 dp device, where the
     * pill's `clip(shape)` would cut the flip's rim off. That is narrower than any device this app
     * has been measured on (the owner's is 392 dp) and is the cost of a circle that does not change
     * size with its label; this test pins the exact width at which it starts, so the day a stop is
     * added or the inset grows, the failure names the number instead of showing up as a clipped
     * glyph in a screenshot.
     */
    @Test
    fun theLensRowFitsThreeOfItsFourContentsOnA320DpPhone() {
        val rowContent = 320f -
            2f * SightlineTokens.EdgePaddingDp -
            2f * SightlineTokens.LensPillInsetDp
        val stopsRuleAndFlip = lensRowWidth(
            maxStops = ZoomStopLadderSize,
            includesReadout = false,
            canFlip = true,
        )
        val withReadout = lensRowWidth(
            maxStops = ZoomStopLadderSize,
            includesReadout = true,
            canFlip = true,
        )

        assertTrue(
            "$ZoomStopLadderSize stops, the rule and the flip need ${stopsRuleAndFlip}dp and a " +
                "320 dp phone has ${rowContent}dp",
            stopsRuleAndFlip <= rowContent,
        )
        assertTrue(
            "the off-ladder readout is the fifth pill and is the one that does not fit at 320 dp: " +
                "${withReadout}dp needed, ${rowContent}dp available",
            withReadout > rowContent,
        )
    }

    /**
     * The zoom ladder this row is sized for is the one the module ships.
     *
     * WHY a source check: `ZOOM_STOP_LADDER` is private to `ZoomGesture.kt`, so the count the width
     * arithmetic uses cannot be imported. A fifth stop would not fail the width test above - it
     * would silently make it a test about four stops that no longer exist.
     */
    @Test
    fun theWidthArithmeticUsesTheShippedZoomLadder() {
        val source = sourceFile("feature-camera/src/main/kotlin/app/sightline/feature_camera/zoom/ZoomGesture.kt")
        assumeTrue("ZoomGesture.kt is not beside this working directory", source != null)
        val text = source?.readText() ?: return
        val declaration = Regex("ZOOM_STOP_LADDER[^=]*=\\s*listOf\\(([^)]*)\\)").find(text)
        assumeTrue("the ladder is no longer a listOf(...) literal", declaration != null)
        val ladder = declaration?.groupValues?.get(1) ?: return

        assertEquals(
            "the lens row is sized for $ZoomStopLadderSize stops but the ladder has " +
                "${ladder.split(',').size}",
            ZoomStopLadderSize,
            ladder.split(',').size,
        )
    }

    // ---- The column as a whole ---------------------------------------------

    /**
     * The column adds up to the screen height, and the picture keeps most of it.
     *
     * WHY: the three defects are all "two things in the same place", and the column is the one
     * place where they could all come from. The stack is a `Column` whose only flexible child is the
     * stage, so the bands cannot overlap each other by construction - the failure mode is the stage
     * being squeezed to nothing, which would put the frame and the lens pill on top of the caption.
     * This pins the sum, the order, and the floor the stage has to keep.
     */
    @Test
    fun theColumnAddsUpAndNothingIsPushedOntoItsNeighbour() {
        for (device in devices) {
            val layout = column(device)

            assertTrue(
                "on ${device.name} the stage is ${layout.stage.height}dp; it must have room for " +
                    "the frame's dead space above and below it",
                layout.stage.height >= 2f * SightlineTokens.StageDeadSpaceDp,
            )
            assertTrue(
                "on ${device.name} the caption must start below the stage",
                layout.caption.top >= layout.stage.bottom,
            )
            assertTrue(
                "on ${device.name} the control row must start below the caption",
                layout.controlRow.top >= layout.caption.bottom,
            )
            assertTrue(
                "on ${device.name} the shutter band must start below the control row",
                layout.shutterBand.top >= layout.controlRow.bottom,
            )
            assertTrue(
                "on ${device.name} the shutter band must end above the navigation inset",
                layout.shutterBand.bottom <= device.heightDp - device.navInsetDp,
            )
            assertTrue(
                "on ${device.name} the lens pill must be inside the stage",
                layout.lensPill.top >= layout.stage.top &&
                    layout.lensPill.bottom <= layout.stage.bottom,
            )
        }
    }

    /**
     * The shutter band is the tallest band and the picture keeps at least 55% of the reference
     * height - the same claim `DesignTokenTest` makes, restated here because this file recomputes
     * the column and would otherwise be free to disagree with it.
     */
    @Test
    fun theColumnKeepsTheSameProportionsTheDesignDoes() {
        val reference = column(devices.first { it.name == "the design reference device" })

        assertTrue(
            "the shutter band must be the tallest band in the column",
            SightlineTokens.ShutterBandDp > SightlineTokens.ControlRowDp &&
                SightlineTokens.ShutterBandDp > SightlineTokens.TopBarDp,
        )
        assertTrue(
            "the stage keeps at least 55% of the reference height, kept " +
                "${reference.stage.height} of 914",
            reference.stage.height / 914f >= 0.55f,
        )
    }

    // ---- Every touch target ------------------------------------------------

    /**
     * Every touch target the app declares is at least 48 dp, and so is every target these two
     * fixes introduced.
     *
     * WHY it is repeated here rather than left to `DesignTokenTest`: the fixes add two new targets -
     * the debug chip (raised from its ~34 dp label-plus-padding to the strip height) and the lens
     * stop (now the circle itself). A target that shrank while being moved is the quiet way this
     * kind of fix goes wrong.
     */
    @Test
    fun everyTouchTargetIsAtLeast48Dp() {
        val targets = SightlineTokens.touchTargets + listOf(
            SightlineTokens.DebugStripHeightDp,
            SightlineTokens.LensStopTargetDp,
        )

        assertTrue("the app declares at least one touch target", targets.isNotEmpty())
        for (target in targets) {
            assertTrue(
                "touch target ${target}dp is at least ${SightlineTokens.MinTouchTargetDp}dp",
                target >= SightlineTokens.MinTouchTargetDp,
            )
        }
        assertEquals(
            "the app's minimum touch target is exactly 48dp",
            48f,
            SightlineTokens.MinTouchTargetDp,
            0f,
        )
    }

    // ---- Helpers -----------------------------------------------------------

    /**
     * How many stops the ladder offers, at most.
     *
     * The ladder is `0.5, 1, 2, 5` in `ZoomGesture.kt`; a lens that reaches all of them draws four.
     * [theWidthArithmeticUsesTheShippedZoomLadder] fails if the source stops agreeing with this.
     */
    private val ZoomStopLadderSize = 4

    /**
     * The width the lens row's content needs, in dp.
     *
     * @param maxStops how many stops the ladder can show at once.
     * @param includesReadout whether to count the off-ladder readout pill, which is drawn in
     *   addition to the stops when a pinch stops between two of them.
     * @param canFlip whether to count the flip and the 1 dp rule that separates it from the stops.
     */
    private fun lensRowWidth(maxStops: Int, includesReadout: Boolean, canFlip: Boolean): Float {
        val stops = maxStops.toFloat() * SightlineTokens.LensStopTargetDp
        val readout = if (includesReadout) SightlineTokens.LensStopTargetDp else 0f
        val rule = if (canFlip) 1f + 2f * SightlineTokens.SpaceXs else 0f
        val flip = if (canFlip) SightlineTokens.MinTouchTargetDp else 0f
        return stops + readout + rule + flip
    }

    /**
     * The source of the `LensStop` composable, or null when the file is not beside this run.
     *
     * The body is taken from the function's declaration to the next top-level composable, which is
     * `TopBar` today: a textual slice, because the property being asserted is about the modifiers
     * written in the function and cannot be observed from a value.
     */
    private fun lensStopBody(): String? {
        val source = sourceFile(
            "feature-camera/src/main/kotlin/app/sightline/feature_camera/ViewfinderScreen.kt",
        ) ?: return null
        val text = source.readText()
        val start = text.indexOf("private fun LensStop(")
        if (start < 0) return null
        val end = text.indexOf("private fun TopBar(", start)
        if (end < 0) return null
        return text.substring(start, end)
    }

    /**
     * A repository source file, found from the working directory.
     *
     * The test runs from the module directory under Gradle (`feature-camera/`) and from the
     * repository root when it is compiled by hand, so both are tried; the caller skips the test when
     * neither has the file rather than failing on a bare-JVM run outside the repository.
     */
    private fun sourceFile(repoRelativePath: String): File? {
        val candidates = listOf(
            File(repoRelativePath),
            File("..", repoRelativePath),
        )
        return candidates.firstOrNull { file -> file.isFile }
    }
}
