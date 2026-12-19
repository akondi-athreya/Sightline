package app.sightline.core_ui

import app.sightline.core_ui.theme.SightlineTokens
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure JVM tests over the design tokens.
 *
 * No Compose, no Android, no Robolectric: every figure asserted here lives in
 * [SightlineTokens], which imports nothing, and the Compose tokens are thin wrappers over it. So
 * this test proves the numbers the UI is drawn with, and it runs on a bare JVM.
 *
 * The centrepiece is [whiteOverChromeScrimOnWhiteSkyMustClearTheTextThreshold]. The spec's claim is
 * that 55% is the *minimum* scrim: white on a 55% black scrim over a blown white sky measures
 * 4.74:1, just past the 4.5:1 WCAG AA threshold for normal text, and anything lighter fails. That
 * claim is arithmetic, so it is asserted rather than trusted. The relative-luminance and
 * compositing maths below are implemented here from the WCAG 2.1 definitions, not taken from a
 * library, because the point of the test is to check the arithmetic independently.
 */
class DesignTokenTest {

    // ---- Spacing -------------------------------------------------------------------------

    @Test
    fun spacingScaleIsExactlyFourEightTwelveSixteenTwentyFourThirtyTwo() {
        val expected = listOf(4f, 8f, 12f, 16f, 24f, 32f)
        assertEquals(
            "the spacing scale is exactly {4, 8, 12, 16, 24, 32}",
            expected,
            SightlineTokens.spacingScale,
        )
        assertTrue(
            "the spacing scale has six steps",
            SightlineTokens.spacingScale.size == 6,
        )
        for (step in SightlineTokens.spacingScale) {
            assertEquals(
                "every step is a whole number of dp",
                0f,
                step % 1f,
                0f,
            )
            assertTrue("every step is a multiple of 4", step.toInt() % 4 == 0)
        }
    }

    // ---- Colour --------------------------------------------------------------------------

    @Test
    fun everyColourTokenHasAnAlphaInRange() {
        for (token in SightlineTokens.colorTokens) {
            assertTrue(
                "alpha of ${token.name} is in 0..1, was ${token.alpha}",
                token.alpha >= 0f && token.alpha <= 1f,
            )
        }
        assertTrue(
            "the table has the thirteen tokens the spec names",
            SightlineTokens.colorTokens.size == 13,
        )
        for (token in SightlineTokens.colorTokens) {
            assertTrue(
                "${token.name} is an opaque-hex token with an 0xRRGGBB body",
                token.rgb and 0xFF000000L == 0xFF000000L,
            )
        }
    }

    @Test
    fun scrimAlphasAreExactlyFiftyFiveAndSeventyTwoPercent() {
        assertEquals("ScrimChrome is exactly 55%", 0.55f, SightlineTokens.ScrimChrome.alpha, 0f)
        assertEquals("ScrimBar is exactly 72%", 0.72f, SightlineTokens.ScrimBar.alpha, 0f)
        assertEquals("GuideHalo is exactly 55%", 0.55f, SightlineTokens.GuideHalo.alpha, 0f)
        assertEquals(
            "the spec has exactly three black scrims",
            3L,
            SightlineTokens.scrimTokens.size.toLong(),
        )
        for (scrim in SightlineTokens.scrimTokens) {
            assertEquals(
                "${scrim.name} is black: a scrim is a shadow, not a tint",
                SightlineTokens.RgbBlack,
                scrim.rgb,
            )
        }
    }

    @Test
    fun opaqueTokensAreOpaqueAndMutedOnChromeIsSeventyPercent() {
        assertEquals("Void is opaque", 1f, SightlineTokens.Void.alpha, 0f)
        assertEquals("Surface is opaque", 1f, SightlineTokens.Surface.alpha, 0f)
        assertEquals("SurfaceRaised is opaque", 1f, SightlineTokens.SurfaceRaised.alpha, 0f)
        assertEquals("OnChrome is opaque", 1f, SightlineTokens.OnChrome.alpha, 0f)
        assertEquals("OnSurfaceMuted is opaque", 1f, SightlineTokens.OnSurfaceMuted.alpha, 0f)
        assertEquals("Accent is opaque", 1f, SightlineTokens.Accent.alpha, 0f)
        assertEquals("Record is opaque", 1f, SightlineTokens.Record.alpha, 0f)
        assertEquals("OnChromeMuted is 70%", 0.70f, SightlineTokens.OnChromeMuted.alpha, 0f)
        assertEquals("GuideCore is 60%", 0.60f, SightlineTokens.GuideCore.alpha, 0f)
    }

    @Test
    fun paletteHexesAreTheSpecifiedOnes() {
        assertEquals("Void", 0xFF000000L, SightlineTokens.Void.rgb)
        assertEquals("Surface", 0xFF0E0E10L, SightlineTokens.Surface.rgb)
        assertEquals("SurfaceRaised", 0xFF1C1C1EL, SightlineTokens.SurfaceRaised.rgb)
        assertEquals("OnChrome", 0xFFFFFFFFL, SightlineTokens.OnChrome.rgb)
        assertEquals("OnSurfaceMuted", 0xFFB3B3B3L, SightlineTokens.OnSurfaceMuted.rgb)
        assertEquals("Accent", 0xFFFFD60AL, SightlineTokens.Accent.rgb)
        assertEquals("Record", 0xFFFF453AL, SightlineTokens.Record.rgb)
    }

    // ---- The central claim ---------------------------------------------------------------

    @Test
    fun whiteOverChromeScrimOnWhiteSkyMustClearTheTextThreshold() {
        val ratio = whiteOnScrimOverWhiteSky(SightlineTokens.AlphaScrimChrome)
        assertTrue(
            "white on a 55% black scrim over pure white measured $ratio, which must be at least " +
                "${SightlineTokens.MinimumTextContrastRatio}",
            ratio >= SightlineTokens.MinimumTextContrastRatio,
        )
        // Measured: 4.7588. The spec quotes 4.74:1, which is the same arithmetic rounded at a
        // different step; both clear 4.5. Anything outside this band means the compositing or the
        // luminance formula has drifted from the standard.
        assertEquals("white on the chrome scrim measures 4.76:1", 4.76f, ratio, 0.01f)
    }

    @Test
    fun aLighterScrimWouldFailTheThreshold() {
        // 45% is the next step down a designer would reach for. It must fail, or the "55% is the
        // minimum" claim is not a minimum at all.
        val ratio = whiteOnScrimOverWhiteSky(0.45f)
        assertTrue(
            "white on a 45% scrim over white measured $ratio and must fall below 4.5:1",
            ratio < SightlineTokens.MinimumTextContrastRatio,
        )
    }

    @Test
    fun theBarScrimIsStrongerThanTheChromeScrim() {
        val chrome = whiteOnScrimOverWhiteSky(SightlineTokens.AlphaScrimChrome)
        val bar = whiteOnScrimOverWhiteSky(SightlineTokens.AlphaScrimBar)
        assertTrue("the 72% bar scrim measures $bar and must beat the 55% chrome scrim $chrome", bar > chrome)
        assertEquals("white on the bar scrim measures 9.23:1", 9.23f, bar, 0.01f)
    }

    @Test
    fun accentOverABareWhiteSkyFailsAndProvesTheHaloIsRequired() {
        val accent = SightlineTokens.Accent
        val ratio = contrastRatio(
            relativeLuminance(channel(accent.rgb, 16), channel(accent.rgb, 8), channel(accent.rgb, 0)),
            relativeLuminance(1f, 1f, 1f),
        )
        assertTrue(
            "the accent over a bare white sky measured $ratio and must be below " +
                "${SightlineTokens.MinimumNonTextContrastRatio}; that is why it only appears " +
                "over a black halo",
            ratio < SightlineTokens.MinimumNonTextContrastRatio,
        )
        assertEquals("the accent measures 1.41:1 against white", 1.41f, ratio, 0.01f)
    }

    @Test
    fun guideStrokeSurvivesAWhiteSkyAndADarkRoom() {
        // A guide line is drawn twice, halo then core, so what the eye compares is core against
        // halo, and halo against whatever is behind it. Both directions have to hold.
        val haloOverWhite = compositeOver(0f, 1f, SightlineTokens.AlphaGuideHalo)
        val haloOverBlack = compositeOver(0f, 0f, SightlineTokens.AlphaGuideHalo)

        val haloOnWhiteSky = contrastRatio(luminanceOf(haloOverWhite), luminanceOf(1f))
        val haloInDarkRoom = contrastRatio(luminanceOf(haloOverBlack), luminanceOf(0f))
        val coreOnWhiteSky = contrastRatio(
            luminanceOf(compositeOver(1f, haloOverWhite, SightlineTokens.AlphaGuideCore)),
            luminanceOf(haloOverWhite),
        )
        val coreInDarkRoom = contrastRatio(
            luminanceOf(compositeOver(1f, haloOverBlack, SightlineTokens.AlphaGuideCore)),
            luminanceOf(haloOverBlack),
        )
        val opaqueCoreOnWhiteSky = contrastRatio(luminanceOf(1f), luminanceOf(haloOverWhite))

        assertEquals(
            "the halo disappears into a dark room, measuring 1.0:1 against black: that is the " +
                "case where the core has to do the work",
            1f,
            haloInDarkRoom,
            0f,
        )
        assertTrue(
            "the halo measures $haloOnWhiteSky against a blown white sky and must clear 4.5:1; " +
                "on a white sky the halo is what does the work",
            haloOnWhiteSky >= SightlineTokens.MinimumTextContrastRatio,
        )
        assertEquals("the halo measures 4.76:1 against white", 4.76f, haloOnWhiteSky, 0.01f)
        assertTrue(
            "the core measures $coreInDarkRoom against its halo in a dark room and must clear " +
                "4.5:1; in the dark the core is what does the work",
            coreInDarkRoom >= SightlineTokens.MinimumTextContrastRatio,
        )
        assertEquals("the 60% core measures 7.37:1 against its halo on black", 7.37f, coreInDarkRoom, 0.01f)

        // The spec's "core against halo never drops below 4.7:1" is true of an opaque core
        // (4.76 on a white sky) and is what a caller gets by passing OnChrome. At the token
        // table's 60% it measures 2.81 on a white sky, which is why drawGuideStroke takes the
        // core colour from the caller rather than assuming the 60% one.
        assertEquals(
            "an opaque core measures 4.76:1 against its halo on a white sky",
            4.76f,
            opaqueCoreOnWhiteSky,
            0.01f,
        )
        assertEquals(
            "the 60% core measures 2.81:1 against its halo on a white sky",
            2.81f,
            coreOnWhiteSky,
            0.01f,
        )
    }

    // ---- Geometry ------------------------------------------------------------------------

    @Test
    fun iconStrokeIsOnePointSevenFiveDpInATwentyFourDpBoxWithATwentyDpLiveArea() {
        assertEquals("the icon stroke is 1.75 dp", 1.75f, SightlineTokens.IconStrokeDp, 0f)
        assertEquals("the icon box is 24 dp", 24f, SightlineTokens.IconBoxDp, 0f)
        assertEquals("the live area is 20 dp", 20f, SightlineTokens.IconLiveAreaDp, 0f)
        assertEquals(
            "the live area leaves 2 dp of padding on every side",
            SightlineTokens.IconBoxDp,
            SightlineTokens.IconLiveAreaDp + 2f * 2f,
            0f,
        )
        assertEquals(
            "an icon button is 48 dp around a 24 dp glyph",
            48f,
            SightlineTokens.IconButtonTargetDp,
            0f,
        )
    }

    @Test
    fun shutterIsSixtySixDpWithASixDpRingAndAFiftyFourDpDisc() {
        assertEquals("the shutter is 66 dp", 66f, SightlineTokens.ShutterDiameterDp, 0f)
        assertEquals("the disc figure is 54 dp", 54f, SightlineTokens.ShutterDiscDp, 0f)
        assertEquals("the ring is 6 dp", 6f, SightlineTokens.ShutterRingDp, 0f)
        assertEquals("the gap is 3 dp", 3f, SightlineTokens.ShutterGapDp, 0f)
        assertEquals("the touch target is 88 dp", 88f, SightlineTokens.ShutterTouchTargetDp, 0f)
        assertEquals(
            "the ring's inner edge is the 54 dp figure: 66 - 2 x 6",
            SightlineTokens.ShutterDiscDp,
            SightlineTokens.ShutterDiameterDp - 2f * SightlineTokens.ShutterRingDp,
            0f,
        )
        assertEquals(
            "the painted disc is 48 dp: 54 - 2 x 3, leaving the specified transparent gap",
            48f,
            SightlineTokens.shutterDrawnDiscDp,
            0f,
        )
        assertEquals(
            "ring + gap + disc + gap + ring closes on 66 dp",
            SightlineTokens.ShutterDiameterDp,
            2f * SightlineTokens.ShutterRingDp +
                2f * SightlineTokens.ShutterGapDp +
                SightlineTokens.shutterDrawnDiscDp,
            0f,
        )
        assertEquals(
            "the accent ring sits between disc and ring, at r = 30",
            30f,
            SightlineTokens.ShutterAccentRingRadiusDp,
            0f,
        )
        assertEquals(
            "the accent ring is 2 dp",
            2f,
            SightlineTokens.ShutterAccentRingWidthDp,
            0f,
        )
    }

    @Test
    fun shutterPressIsFastInAndSlowOut() {
        assertEquals("the press scales the disc to 0.88", 0.88f, SightlineTokens.ShutterPressScale, 0f)
        assertEquals("the press takes 90 ms", 90L, SightlineTokens.ShutterPressMs.toLong())
        assertEquals("the release takes 180 ms", 180L, SightlineTokens.ShutterReleaseMs.toLong())
        assertTrue(
            "the press is faster than the release: fast in, slow out",
            SightlineTokens.ShutterPressMs < SightlineTokens.ShutterReleaseMs,
        )
    }

    @Test
    fun guideHaloIsTwoDpWiderThanItsCore() {
        assertEquals("the halo is w + 2 dp", 2f, SightlineTokens.GuideHaloExtraDp, 0f)
    }

    // ---- The maths -----------------------------------------------------------------------

    companion object {

        /**
         * sRGB transfer function, inverted: the WCAG definition of linear light.
         *
         * The 0.04045 knee is not optional. Below it the curve is a straight line through the
         * origin, and skipping the branch is the most common way a hand-rolled contrast ratio ends
         * up a few percent out.
         */
        fun srgbToLinear(channel: Float): Float = if (channel <= 0.04045f) {
            channel / 12.92f
        } else {
            ((channel + 0.055f) / 1.055f).pow(2.4f)
        }

        /** WCAG 2.1 relative luminance of an sRGB colour given as three 0..1 channels. */
        fun relativeLuminance(red: Float, green: Float, blue: Float): Float =
            0.2126f * srgbToLinear(red) +
                0.7152f * srgbToLinear(green) +
                0.0722f * srgbToLinear(blue)

        /** Relative luminance of a neutral grey given as one 0..1 channel. */
        fun luminanceOf(grey: Float): Float = relativeLuminance(grey, grey, grey)

        /** WCAG 2.1 contrast ratio between two relative luminances. Order-independent. */
        fun contrastRatio(first: Float, second: Float): Float {
            val lighter = max(first, second)
            val darker = min(first, second)
            return (lighter + 0.05f) / (darker + 0.05f)
        }

        /**
         * Source-over compositing in sRGB space: `alpha * foreground + (1 - alpha) * background`.
         *
         * Composited in the encoded (gamma) space, which is what the platform does when it blends
         * a translucent layer, not in linear light. Getting this wrong makes the 55% scrim look
         * better than it is.
         */
        fun compositeOver(foreground: Float, background: Float, alpha: Float): Float =
            alpha * foreground + (1f - alpha) * background

        /** One 8-bit channel of an `0xFFRRGGBB` value, as 0..1. */
        fun channel(rgb: Long, shift: Int): Float = ((rgb shr shift) and 0xFFL).toFloat() / 255f

        /**
         * White text over a black scrim of [scrimAlpha], composited on a pure white sky: the
         * spec's worst case.
         */
        fun whiteOnScrimOverWhiteSky(scrimAlpha: Float): Float {
            val backdrop = compositeOver(0f, 1f, scrimAlpha)
            return contrastRatio(
                relativeLuminance(1f, 1f, 1f),
                relativeLuminance(backdrop, backdrop, backdrop),
            )
        }
    }
}
