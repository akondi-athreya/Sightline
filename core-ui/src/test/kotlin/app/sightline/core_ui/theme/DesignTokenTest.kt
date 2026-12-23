package app.sightline.core_ui.theme

import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The design tokens, asserted as numbers on a bare JVM.
 *
 * ## WHY this test exists, and why it is here rather than beside the screen
 *
 * The viewfinder rewrite is mostly a set of claims: every touch target is big enough, the type is a
 * scale rather than a set of sizes, every gap is on the 4 dp grid, the text on the screen is legible
 * on the worst background a camera can point at. Each of those is arithmetic over
 * [SightlineTokens], and every one of them is the kind of claim that quietly stops being true - a
 * 44 dp tile here, a 14 sp caption there - unless something fails when it does.
 *
 * The class is in `app.sightline.core_ui.theme` because it asserts the theme, and it imports nothing
 * from Compose or Android: [SightlineTokens] is a plain Kotlin object with no Compose import (see the
 * `pure-token-values` markers in `Dimens.kt`), so this test compiles and runs against the token
 * source alone. That is what makes it runnable in a sandbox with no Android SDK.
 *
 * ## WHY the contrast maths is implemented here
 *
 * The WCAG 2.1 relative-luminance formula and the sRGB alpha composite are written out below instead
 * of being taken from a library, because the point of the test is to check the token table's own
 * claims independently. A helper library would be a second implementation of the same assumption.
 *
 * The composite is done in sRGB space (channel = alpha * fg + (1 - alpha) * bg), which is what the
 * platform's alpha blending does for a colour drawn with `copy(alpha = ...)` over a background - so
 * the numbers below are the ones a screenshot would measure, not an idealised linear-light result.
 */
class DesignTokenTest {

    // ---- Touch targets -------------------------------------------------------------------

    /**
     * Every touch target the app declares is at least 48 dp.
     *
     * WHY 48 and not 44: 44 is Apple's figure for a phone held at desk height. A camera is held up,
     * one-handed, outdoors, often with a cold or wet finger, and the project's own rule is that the
     * touch target is the one figure it does not trade away. 48 dp is also Android's own minimum.
     */
    @Test
    fun everyTouchTargetIsAtLeast48Dp() {
        assertTrue("the app declares at least one touch target", SightlineTokens.touchTargets.isNotEmpty())
        for (target in SightlineTokens.touchTargets) {
            assertTrue(
                "touch target ${target}dp is at least 48dp",
                target >= 48f,
            )
            assertTrue(
                "touch target ${target}dp is at least the app minimum " +
                    "${SightlineTokens.MinTouchTargetDp}dp",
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

    /**
     * The shutter's touch target is bigger than the shape it draws.
     *
     * WHY it is its own test: a shutter that is 88 dp of input around a 66 dp disc is the difference
     * between "the primary action is easy to hit" and "the primary action is easy to miss by 10 dp",
     * and the two figures are close enough that a future edit could invert them silently.
     */
    @Test
    fun theShutterTargetIsLargerThanTheShutter() {
        assertTrue(
            "the shutter's touch target (${SightlineTokens.ShutterTouchTargetDp}dp) exceeds its " +
                "drawn diameter (${SightlineTokens.ShutterDiameterDp}dp)",
            SightlineTokens.ShutterTouchTargetDp > SightlineTokens.ShutterDiameterDp,
        )
        assertTrue(
            "the drawn disc is smaller than the ring it sits in",
            SightlineTokens.shutterDrawnDiscDp < SightlineTokens.ShutterDiameterDp,
        )
    }

    // ---- Type scale ----------------------------------------------------------------------

    /**
     * The type scale is strictly ordered: sizes increase, and no step is smaller than 11 sp.
     *
     * WHY "strictly": the previous viewfinder declared 14 / 13 / 12 sp locally while the theme
     * declared 22 / 16 / 14 / 13 / 12, so the app had eight sizes and no order - two of them 12 sp
     * for different jobs, which is how a hierarchy dissolves. A strictly increasing list is the
     * smallest property that makes the set a scale, and it is checkable.
     */
    @Test
    fun theTypeScaleIsStrictlyOrdered() {
        val scale = SightlineTokens.typeScale
        assertTrue("the scale has at least three steps", scale.size >= 3)
        for (index in 1 until scale.size) {
            val previous = scale[index - 1]
            val current = scale[index]
            assertTrue(
                "${current.name} (${current.sizeSp}sp) is larger than " +
                    "${previous.name} (${previous.sizeSp}sp)",
                current.sizeSp > previous.sizeSp,
            )
        }
        for (step in scale) {
            assertTrue(
                "${step.name} is at least ${SightlineTokens.TypeMinSp}sp, was ${step.sizeSp}sp",
                step.sizeSp >= SightlineTokens.TypeMinSp,
            )
            assertTrue(
                "${step.name}'s line height (${step.lineHeightSp}sp) is not smaller than its size " +
                    "(${step.sizeSp}sp)",
                step.lineHeightSp >= step.sizeSp,
            )
            assertTrue(
                "${step.name}'s weight (${step.weight}) is a real weight in 400..700",
                step.weight in 400..700,
            )
        }
        assertEquals(
            "the caption is the largest of the small steps, so the one sentence on the viewfinder " +
                "is the most legible thing in the chrome",
            SightlineTokens.TypeCaptionSp,
            scale.first { it.name == "GuidanceCaption" }.sizeSp,
            0f,
        )
        assertEquals(
            "nothing in the app is set below 11sp",
            11f,
            SightlineTokens.TypeMinSp,
            0f,
        )
    }

    // ---- Spacing -------------------------------------------------------------------------

    /**
     * Every spacing token is on the 4 dp grid.
     *
     * WHY a grid at all: the old viewfinder used 35, 12, 8, 88 and 56 dp in one column, which is why
     * the spacing read as arbitrary - it was. A 4 dp grid does not make the gaps right by itself, but
     * it makes every one of them explainable, and it stops a 3 dp correction being added by eye.
     *
     * The list below is the *spacing* tokens only. Glyph dimensions (a 24 dp icon box, a 1.75 dp
     * stroke, a 10 dp chevron) are deliberately not spacing and are asserted separately.
     */
    @Test
    fun everySpacingTokenIsOnTheFourDpGrid() {
        val spacing = listOf(
            SightlineTokens.SpaceXs,
            SightlineTokens.SpaceSm,
            SightlineTokens.SpaceMd,
            SightlineTokens.SpaceLg,
            SightlineTokens.SpaceXl,
            SightlineTokens.SpaceXxl,
            SightlineTokens.TopBarDp,
            SightlineTokens.StageDeadSpaceDp,
            SightlineTokens.CaptionRowDp,
            SightlineTokens.ControlRowDp,
            SightlineTokens.ShutterBandDp,
            SightlineTokens.RowGapDp,
            SightlineTokens.EdgePaddingDp,
            SightlineTokens.ShutterClearanceDp,
            SightlineTokens.LensPillHeightDp,
            SightlineTokens.LensPillInsetDp,
            SightlineTokens.PillPaddingDp,
            SightlineTokens.LibraryThumbTileDp,
        )
        for (value in spacing) {
            assertTrue("spacing token ${value}dp is positive", value > 0f)
            assertEquals(
                "spacing token ${value}dp is a whole number of dp",
                0f,
                value % 1f,
                0f,
            )
            assertEquals(
                "spacing token ${value}dp is a multiple of 4",
                0,
                value.toInt() % 4,
            )
        }
        assertEquals(
            "the spacing scale is the six steps the design system states",
            listOf(4f, 8f, 12f, 16f, 24f, 32f),
            SightlineTokens.spacingScale,
        )
    }

    /**
     * The vertical rhythm adds up to the reference device, and the picture keeps most of it.
     *
     * WHY this is asserted rather than eyeballed: the column is a fixed sum - status inset, top bar,
     * dead space, preview, dead space, padding, caption, control row, gap, shutter band, padding, nav
     * inset - and any change to one band silently takes height from the picture. On the 411 x 914 dp
     * reference device the fixed chrome must leave the preview at least 55% of the height, which is
     * the floor implied by the 60% that Apple, Leica LUX and `docs/UI_SPEC.md` converge on.
     */
    @Test
    fun theColumnLeavesMostOfTheScreenToThePicture() {
        val referenceHeight = 914f
        val statusInset = 24f
        val navInset = 24f
        val chrome = statusInset +
            SightlineTokens.TopBarDp +
            SightlineTokens.StageDeadSpaceDp +
            SightlineTokens.StageDeadSpaceDp +
            SightlineTokens.EdgePaddingDp +
            SightlineTokens.CaptionRowDp +
            SightlineTokens.ControlRowDp +
            SightlineTokens.RowGapDp +
            SightlineTokens.ShutterBandDp +
            SightlineTokens.EdgePaddingDp +
            navInset
        val stage = referenceHeight - chrome
        assertTrue("the chrome is less than half the screen, was ${chrome}dp", chrome < referenceHeight / 2f)
        assertTrue(
            "the preview keeps at least 55% of the height, kept ${stage}dp of ${referenceHeight}dp",
            stage / referenceHeight >= 0.55f,
        )
        assertTrue(
            "the shutter band is the tallest row in the column",
            SightlineTokens.ShutterBandDp > SightlineTokens.ControlRowDp,
        )
        assertTrue(
            "the shutter band is taller than the spec's 88dp row, so the extra is air around the shutter",
            SightlineTokens.ShutterBandDp > 88f,
        )
    }

    // ---- Radii ---------------------------------------------------------------------------

    /**
     * Every radius is non-negative and the scale is ordered.
     *
     * WHY ordered: the screen used to clip one control to a circle and the photo inside it to a
     * rounded square, and used three different rounded corners for chips, tiles and panels with no
     * rule between them. An ordered scale is the smallest statement that makes "which radius" a
     * decision rather than an accident.
     */
    @Test
    fun everyRadiusIsNonNegativeAndOrdered() {
        val radii = SightlineTokens.radiusScale
        assertTrue("the radius scale is not empty", radii.isNotEmpty())
        for (radius in radii) {
            assertTrue("radius ${radius}dp is non-negative", radius >= 0f)
        }
        for (index in 1 until radii.size) {
            assertTrue(
                "radius ${radii[index]}dp is larger than ${radii[index - 1]}dp",
                radii[index] > radii[index - 1],
            )
        }
        assertTrue(
            "the pill radius is large enough to round any control to a semicircle",
            SightlineTokens.RadiusPillDp >= 100f,
        )
    }

    // ---- Motion --------------------------------------------------------------------------

    /**
     * No animation is longer than the 300 ms ceiling, and none is instantaneous.
     *
     * WHY a ceiling: on a press, anything above 300 ms feels like software rather than a shutter, and
     * anything elastic feels like a toy. A token that nobody asserts is a token that grows.
     */
    @Test
    fun noAnimationExceedsTheMotionCeiling() {
        assertEquals(
            "the motion ceiling is 300ms",
            300,
            SightlineTokens.MotionMaxMs,
        )
        for (duration in SightlineTokens.motionDurations) {
            assertTrue("duration ${duration}ms is positive", duration > 0)
            assertTrue(
                "duration ${duration}ms is at or under the ${SightlineTokens.MotionMaxMs}ms ceiling",
                duration <= SightlineTokens.MotionMaxMs,
            )
        }
        assertTrue(
            "the press is faster than the release: fast in, slow out",
            SightlineTokens.ShutterPressMs < SightlineTokens.ShutterReleaseMs,
        )
        assertEquals(
            "the shutter's press scale is the spec's 0.88",
            0.88f,
            SightlineTokens.ShutterPressScale,
            0f,
        )
    }

    // ---- Contrast ------------------------------------------------------------------------

    /**
     * Every text/background pair the app actually draws clears 4.5:1, computed from the token values.
     *
     * The pairs are the ones the viewfinder draws, each against the worst backdrop a camera can point
     * at - a blown white sky behind the chrome - not against the friendly black of the dead space.
     * The composite is built from the token alphas, so if a scrim is lightened or a text token is
     * dimmed, this fails.
     */
    @Test
    fun everyTextPairClearsTheTextContrastRatio() {
        val threshold = SightlineTokens.MinimumTextContrastRatio

        data class Pair(val label: String, val ink: SightlineTokens.ColorToken, val backdrop: List<SightlineTokens.ColorToken>, val sky: Rgb)

        val white = Rgb(1.0, 1.0, 1.0)
        val black = Rgb(0.0, 0.0, 0.0)

        val pairs = listOf(
            // The caption line and every panel title, in the black dead space.
            Pair("OnChrome on Void", SightlineTokens.OnChrome, listOf(SightlineTokens.Void), black),
            // Any glyph or label over the picture, on the spec's measured minimum scrim.
            Pair("OnChrome on ScrimChrome over sky", SightlineTokens.OnChrome, listOf(SightlineTokens.ScrimChrome), white),
            // The same over the bar scrim.
            Pair("OnChrome on ScrimBar over sky", SightlineTokens.OnChrome, listOf(SightlineTokens.ScrimBar), white),
            // Inactive lens stops and inactive chrome glyphs: the muted tint on the lens pill.
            Pair("OnChromeMuted on ScrimBar over sky", SightlineTokens.OnChromeMuted, listOf(SightlineTokens.ScrimBar), white),
            // Secondary text on an opaque surface (panels, Develop).
            Pair("OnSurfaceMuted on Surface", SightlineTokens.OnSurfaceMuted, listOf(SightlineTokens.Surface), black),
            // The frame's own captions and the "nothing worth framing here" verdict.
            Pair("Accent on Void", SightlineTokens.Accent, listOf(SightlineTokens.Void), black),
            // An accent caption over the picture, which is only allowed on the bar scrim.
            Pair("Accent on ScrimBar over sky", SightlineTokens.Accent, listOf(SightlineTokens.ScrimBar), white),
        )

        for (pair in pairs) {
            var backdrop = pair.sky
            for (layer in pair.backdrop) {
                backdrop = composite(layer, backdrop)
            }
            val ink = composite(pair.ink, backdrop)
            val ratio = contrastRatio(ink, backdrop)
            assertTrue(
                "${pair.label} measures ${round2(ratio)}:1, needs ${threshold}:1",
                ratio >= threshold,
            )
        }
    }

    /**
     * The muted tint is NOT legible on the 55% scrim, which is why the lens pill uses 72%.
     *
     * WHY assert a failure: this is the reason the lens row was rebuilt as one bar-scrimmed pill
     * rather than loose text with a pill behind the active stop. Recording the failing number means a
     * future edit that "simplifies" the pill back to 55% fails a test with the explanation attached,
     * instead of shipping text that disappears on a bright day.
     */
    @Test
    fun mutedTextNeedsTheBarScrimAndNotTheChromeScrim() {
        val white = Rgb(1.0, 1.0, 1.0)
        val onChrome = composite(SightlineTokens.ScrimChrome, white)
        val onBar = composite(SightlineTokens.ScrimBar, white)

        val mutedOnChrome = contrastRatio(composite(SightlineTokens.OnChromeMuted, onChrome), onChrome)
        val mutedOnBar = contrastRatio(composite(SightlineTokens.OnChromeMuted, onBar), onBar)

        assertTrue(
            "muted text on the 55% scrim over a blown sky measures ${round2(mutedOnChrome)}:1, " +
                "which is below the ${SightlineTokens.MinimumTextContrastRatio}:1 text threshold",
            mutedOnChrome < SightlineTokens.MinimumTextContrastRatio,
        )
        assertTrue(
            "the same text on the 72% bar scrim measures ${round2(mutedOnBar)}:1 and clears it",
            mutedOnBar >= SightlineTokens.MinimumTextContrastRatio,
        )
        assertEquals(
            "the chrome scrim is exactly 55%",
            0.55f,
            SightlineTokens.ScrimChrome.alpha,
            0f,
        )
        assertEquals(
            "the bar scrim is exactly 72%",
            0.72f,
            SightlineTokens.ScrimBar.alpha,
            0f,
        )
    }

    /**
     * The accent cannot carry text on its own, which is why every accent stroke is haloed.
     *
     * WHY assert a failure: yellow on a blown sky measures about 1.4:1, so an accent line drawn
     * without its black halo is invisible in exactly the conditions a camera meets most often. This
     * is the number that justifies `drawGuideStroke` drawing every guide twice.
     */
    @Test
    fun theAccentIsAnIdentityColourAndNotALegibilityColour() {
        val white = Rgb(1.0, 1.0, 1.0)
        val accentOnSky = contrastRatio(SightlineTokens.Accent.toRgb(), white)
        assertTrue(
            "the accent on a blown white sky measures ${round2(accentOnSky)}:1, below the " +
                "${SightlineTokens.MinimumNonTextContrastRatio}:1 non-text threshold",
            accentOnSky < SightlineTokens.MinimumNonTextContrastRatio,
        )
        // Against its own halo it is perceivable, which is the whole technique.
        val halo = composite(SightlineTokens.GuideHalo, white)
        val accentOnHalo = contrastRatio(SightlineTokens.Accent.toRgb(), halo)
        assertTrue(
            "the accent against its 55% halo measures ${round2(accentOnHalo)}:1, above the " +
                "${SightlineTokens.MinimumNonTextContrastRatio}:1 non-text threshold",
            accentOnHalo >= SightlineTokens.MinimumNonTextContrastRatio,
        )
    }

    // ---- Icon geometry -------------------------------------------------------------------

    /**
     * The icon set's geometry is internally consistent: one box, a smaller live area, one thin stroke.
     *
     * WHY: the viewfinder used to draw three glyphs of its own, which is how a set acquires a second
     * stroke weight. These three numbers are the rule the set enforces, and they are not on the 4 dp
     * grid because a stroke weight is not spacing.
     */
    @Test
    fun iconGeometryIsConsistent() {
        assertTrue(
            "the live area (${SightlineTokens.IconLiveAreaDp}dp) fits inside the box " +
                "(${SightlineTokens.IconBoxDp}dp)",
            SightlineTokens.IconLiveAreaDp <= SightlineTokens.IconBoxDp,
        )
        assertTrue(
            "the live area leaves a margin on every side",
            SightlineTokens.IconLiveAreaDp < SightlineTokens.IconBoxDp,
        )
        assertTrue(
            "the one stroke weight (${SightlineTokens.IconStrokeDp}dp) is thin enough to read as a line",
            SightlineTokens.IconStrokeDp < 2f,
        )
        assertTrue(
            "the one stroke weight is thick enough to survive a bright scene",
            SightlineTokens.IconStrokeDp > 1f,
        )
        assertTrue(
            "an icon button's target is at least the minimum touch target",
            SightlineTokens.IconButtonTargetDp >= SightlineTokens.MinTouchTargetDp,
        )
    }

    // ---- Colour maths --------------------------------------------------------------------

    /** An sRGB colour with channels in 0..1, before any luminance conversion. */
    private data class Rgb(val red: Double, val green: Double, val blue: Double)

    /** The token's colour channels, ignoring alpha. */
    private fun SightlineTokens.ColorToken.toRgb(): Rgb {
        val red = (rgb shr 16) and 0xFFL
        val green = (rgb shr 8) and 0xFFL
        val blue = rgb and 0xFFL
        return Rgb(red / 255.0, green / 255.0, blue / 255.0)
    }

    /**
     * Puts [layer] over [backdrop] using its token alpha.
     *
     * sRGB space, not linear light: the platform blends a colour drawn with `copy(alpha = ...)` over
     * whatever is behind it in the same encoding it stores, so this is the arithmetic a screenshot
     * would confirm.
     */
    private fun composite(layer: SightlineTokens.ColorToken, backdrop: Rgb): Rgb {
        val alpha = layer.alpha.toDouble()
        val colour = layer.toRgb()
        return Rgb(
            red = alpha * colour.red + (1.0 - alpha) * backdrop.red,
            green = alpha * colour.green + (1.0 - alpha) * backdrop.green,
            blue = alpha * colour.blue + (1.0 - alpha) * backdrop.blue,
        )
    }

    /** WCAG 2.1 relative luminance. */
    private fun luminance(colour: Rgb): Double {
        fun linear(channel: Double): Double =
            if (channel <= 0.03928) channel / 12.92 else ((channel + 0.055) / 1.055).pow(2.4)
        return 0.2126 * linear(colour.red) + 0.7152 * linear(colour.green) + 0.0722 * linear(colour.blue)
    }

    /** WCAG 2.1 contrast ratio, always >= 1. */
    private fun contrastRatio(one: Rgb, other: Rgb): Double {
        val first = luminance(one)
        val second = luminance(other)
        return (max(first, second) + 0.05) / (min(first, second) + 0.05)
    }

    /** Two decimal places, for a failure message a human has to read. */
    private fun round2(value: Double): Double = kotlin.math.round(value * 100.0) / 100.0
}
