package app.sightline.core_ui.theme

import androidx.compose.ui.unit.dp

/**
 * The design system's numbers, as plain values.
 *
 * Everything in the app is derived from this object: the Compose `Dp`/`Color` tokens in
 * [Space], [Radius], [Components] and `SightlineColors` are thin wrappers over these, so the
 * figures the UI is drawn with and the figures a unit test asserts on cannot drift apart.
 *
 * This block deliberately imports nothing but the Kotlin standard library, so it can be compiled
 * and tested on a plain JVM without the Android SDK or Compose on the classpath. Do not add a
 * Compose import above it.
 *
 * @see app.sightline.core_ui.DesignTokenTest
 */
// --- pure-token-values:begin ---
object SightlineTokens {

    /** One colour in the palette: an sRGB hex and the alpha it is drawn at. */
    data class ColorToken(
        val name: String,
        val rgb: Long,
        val alpha: Float,
    )

    // ---- Spacing scale -------------------------------------------------------------------
    // Every gap, pad and inset in the app is one of these six values.
    const val SpaceXs = 4f
    const val SpaceSm = 8f
    const val SpaceMd = 12f
    const val SpaceLg = 16f
    const val SpaceXl = 24f
    const val SpaceXxl = 32f

    /** The spacing scale, smallest first. Exactly {4, 8, 12, 16, 24, 32} dp. */
    val spacingScale: List<Float> = listOf(SpaceXs, SpaceSm, SpaceMd, SpaceLg, SpaceXl, SpaceXxl)

    // ---- Alpha values --------------------------------------------------------------------
    const val AlphaOpaque = 1.0f

    /** Inactive labels over the preview. */
    const val AlphaOnChromeMuted = 0.70f

    /** Base scrim under any icon over the preview. The spec's measured minimum. */
    const val AlphaScrimChrome = 0.55f

    /** Top and bottom bars. */
    const val AlphaScrimBar = 0.72f

    /** Halo under every guide stroke. */
    const val AlphaGuideHalo = 0.55f

    /** Core of every guide stroke. */
    const val AlphaGuideCore = 0.60f

    /** Disabled shutter: 40% opacity, per the spec's shutter section. */
    const val AlphaShutterDisabled = 0.40f

    /** Disabled icon button: 38%. */
    const val AlphaIconDisabled = 0.38f

    // ---- sRGB hexes ----------------------------------------------------------------------
    const val RgbBlack = 0xFF000000L
    const val RgbSurface = 0xFF0E0E10L
    const val RgbSurfaceRaised = 0xFF1C1C1EL
    const val RgbWhite = 0xFFFFFFFFL
    const val RgbOnSurfaceMuted = 0xFFB3B3B3L
    const val RgbAccent = 0xFFFFD60AL
    const val RgbRecord = 0xFFFF453AL

    // ---- The token table -----------------------------------------------------------------
    val Void = ColorToken("Void", RgbBlack, AlphaOpaque)
    val Surface = ColorToken("Surface", RgbSurface, AlphaOpaque)
    val SurfaceRaised = ColorToken("SurfaceRaised", RgbSurfaceRaised, AlphaOpaque)
    val OnChrome = ColorToken("OnChrome", RgbWhite, AlphaOpaque)
    val OnChromeMuted = ColorToken("OnChromeMuted", RgbWhite, AlphaOnChromeMuted)
    val OnSurfaceMuted = ColorToken("OnSurfaceMuted", RgbOnSurfaceMuted, AlphaOpaque)
    val Accent = ColorToken("Accent", RgbAccent, AlphaOpaque)
    val Record = ColorToken("Record", RgbRecord, AlphaOpaque)
    val ScrimChrome = ColorToken("ScrimChrome", RgbBlack, AlphaScrimChrome)
    val ScrimBar = ColorToken("ScrimBar", RgbBlack, AlphaScrimBar)
    val GuideHalo = ColorToken("GuideHalo", RgbBlack, AlphaGuideHalo)
    val GuideCore = ColorToken("GuideCore", RgbWhite, AlphaGuideCore)

    /**
     * The accent guide stroke. The spec's table does not give this token a hex or an alpha; it is
     * the accent at full opacity, and it is only ever drawn through `drawGuideStroke`, which
     * supplies the halo that makes it perceivable.
     */
    val GuideAccent = ColorToken("GuideAccent", RgbAccent, AlphaOpaque)

    /** Every colour token, in table order. */
    val colorTokens: List<ColorToken> = listOf(
        Void,
        Surface,
        SurfaceRaised,
        OnChrome,
        OnChromeMuted,
        OnSurfaceMuted,
        Accent,
        Record,
        ScrimChrome,
        ScrimBar,
        GuideHalo,
        GuideCore,
        GuideAccent,
    )

    /** The three black scrims. Only these may be used as a backdrop over the preview. */
    val scrimTokens: List<ColorToken> = listOf(ScrimChrome, ScrimBar, GuideHalo)

    // ---- Icon geometry -------------------------------------------------------------------
    /** The icon box. */
    const val IconBoxDp = 24f

    /** The live area inside the box: 2 dp of padding on every side. */
    const val IconLiveAreaDp = 20f

    /** The one stroke weight in the icon set. */
    const val IconStrokeDp = 1.75f

    /** Largest corner radius an icon may use. */
    const val IconCornerRadiusDp = 2f

    /** Target size of a chrome icon button. */
    const val IconButtonTargetDp = 48f

    // ---- Shutter geometry ----------------------------------------------------------------
    /** Outer diameter of the composed shutter. */
    const val ShutterDiameterDp = 66f

    /** The white ring's stroke width. */
    const val ShutterRingDp = 6f

    /** Transparent gap between the disc and the ring. */
    const val ShutterGapDp = 3f

    /**
     * The spec's disc figure. 66 - 2 * 6 = 54 is the diameter inside the ring; the white disc is
     * drawn 3 dp smaller on each side so the specified transparent gap exists between it and the
     * ring. See [shutterDrawnDiscDp].
     */
    const val ShutterDiscDp = 54f

    /** The disc actually painted: 54 - 2 * 3 = 48 dp. */
    val shutterDrawnDiscDp: Float get() = ShutterDiscDp - 2f * ShutterGapDp

    /** Touch target, larger than the drawn shape. */
    const val ShutterTouchTargetDp = 88f

    /** A touch closer than this to the outer edge is a grip on the ring, not a press. */
    const val ShutterEdgeRejectionDp = 3f

    /** Radius of the alignment ring drawn between disc and ring. */
    const val ShutterAccentRingRadiusDp = 30f

    /** Stroke width of the alignment ring. */
    const val ShutterAccentRingWidthDp = 2f

    /** Disc scale while pressed. */
    const val ShutterPressScale = 0.88f

    /** Press: fast in. */
    const val ShutterPressMs = 90

    /** Release: slow out. */
    const val ShutterReleaseMs = 180

    // ---- Chips ---------------------------------------------------------------------------
    const val ChipIconGapDp = 4f
    const val ChipHorizontalPaddingDp = 12f
    const val ChipVerticalPaddingDp = 6f
    const val ChipHeightDp = 32f

    // ---- Guide strokes -------------------------------------------------------------------
    /** The halo is this much wider than the core, in total: w + 2 dp. */
    const val GuideHaloExtraDp = 2f

    // ---- Contrast ------------------------------------------------------------------------
    /** WCAG AA for normal text. */
    const val MinimumTextContrastRatio = 4.5f

    /** WCAG AA for non-text UI. */
    const val MinimumNonTextContrastRatio = 3.0f
}
// --- pure-token-values:end ---

/** Spacing scale. Everything in the app is a multiple of 4. */
object Space {
    val xs = SightlineTokens.SpaceXs.dp
    val sm = SightlineTokens.SpaceSm.dp
    val md = SightlineTokens.SpaceMd.dp
    val lg = SightlineTokens.SpaceLg.dp
    val xl = SightlineTokens.SpaceXl.dp
    val xxl = SightlineTokens.SpaceXxl.dp
}

object Radius {
    val sm = 6.dp
    val md = 12.dp
    val lg = 20.dp
    val pill = 999.dp
}

/** Minimum interactive size. Never go below: one-handed use, outdoors, in a hurry. */
val MinTouchTarget = SightlineTokens.IconButtonTargetDp.dp

/** Fixed sizes of the composed components, so a screen never hard-codes a figure. */
object Components {
    /** Icon box and the live area inside it. */
    val icon = SightlineTokens.IconBoxDp.dp
    val iconLiveArea = SightlineTokens.IconLiveAreaDp.dp
    val iconStroke = SightlineTokens.IconStrokeDp.dp

    /** Chrome icon button. */
    val iconButton = SightlineTokens.IconButtonTargetDp.dp

    /** The shutter. */
    val shutter = SightlineTokens.ShutterDiameterDp.dp
    val shutterRing = SightlineTokens.ShutterRingDp.dp
    val shutterGap = SightlineTokens.ShutterGapDp.dp
    val shutterDisc = SightlineTokens.shutterDrawnDiscDp.dp
    val shutterTouchTarget = SightlineTokens.ShutterTouchTargetDp.dp
    val shutterEdgeRejection = SightlineTokens.ShutterEdgeRejectionDp.dp
    val shutterAccentRingRadius = SightlineTokens.ShutterAccentRingRadiusDp.dp
    val shutterAccentRingWidth = SightlineTokens.ShutterAccentRingWidthDp.dp

    /** Chips. */
    val chipHeight = SightlineTokens.ChipHeightDp.dp
    val chipIconGap = SightlineTokens.ChipIconGapDp.dp
    val chipHorizontalPadding = SightlineTokens.ChipHorizontalPaddingDp.dp

    /** Guide strokes. */
    val guideHaloExtra = SightlineTokens.GuideHaloExtraDp.dp
}
