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

    // ---- Layout rhythm ---------------------------------------------------------------------
    //
    // WHY these are tokens and not private constants in the screen: the viewfinder's vertical
    // rhythm is the thing the owner called disappointing, and a rhythm that lives as nine
    // `private val`s in a 2 500-line composable cannot be reviewed, cannot be asserted, and drifts
    // the moment a second screen wants the same top bar. Every figure below is on the 4 dp grid
    // except [StageDeadSpaceDp]'s original 35 dp measurement, which is rounded down to the grid's
    // 32 dp so that the whole column adds up in multiples of four - see `DesignTokenTest`.

    /** The top bar: one row of 48 dp targets, one 24 dp glyph each. */
    const val TopBarDp = 56f

    /**
     * Pure black above and below the photo frame.
     *
     * `docs/UI_SPEC.md` measured 35 dp on the reference device; 32 dp is the nearest value on the
     * 4 dp grid, and the 3 dp it gives back goes to the picture.
     */
    const val StageDeadSpaceDp = SpaceXxl

    /** The caption line below the preview: one centred sentence, never two. */
    const val CaptionRowDp = 32f

    /** The control row: secondary controls, one live action. */
    const val ControlRowDp = 48f

    /**
     * The shutter band.
     *
     * 96 dp, not the spec's 88: the extra 8 dp is air above the shutter and nothing else. Isolation
     * is the cheapest way to make the shutter read as primary - the nearest other control is 16 dp
     * away horizontally and 8 dp away vertically, so the eye has nowhere else to land.
     */
    const val ShutterBandDp = 96f

    /** The one deliberate gap in the column: between the control row and the shutter band. */
    const val RowGapDp = SpaceSm

    /** Horizontal padding of every row, and the padding above the shutter band. */
    const val EdgePaddingDp = SpaceMd

    /**
     * Guaranteed empty space either side of the shutter inside its band.
     *
     * The thumbnail and the cancel control are weighted to the band's edges, so this is a floor
     * rather than a measurement: it stops a future wide control from crowding the primary action.
     */
    const val ShutterClearanceDp = SpaceLg

    /** The lens-stop pill's height: a full 48 dp target, so the row can be one tappable object. */
    const val LensPillHeightDp = IconButtonTargetDp

    /** Inset of the stops inside that pill, so the pill reads as a container and not as a border. */
    const val LensPillInsetDp = SpaceSm

    /** Horizontal padding inside a pill that carries text (the lens row, the aspect chip). */
    const val PillPaddingDp = SpaceLg

    /** The library thumbnail's drawn tile. The target around it is [IconButtonTargetDp]. */
    const val LibraryThumbTileDp = 40f

    /** The width of the frame chevrons: one glyph, drawn at the icon set's stroke weight. */
    const val ChevronWidthDp = 10f

    // ---- Type scale ------------------------------------------------------------------------
    //
    // WHY the scale is data: "the type is a set of sizes rather than a scale" is a review comment
    // nobody can disprove by eye. As a list, `DesignTokenTest` can assert that the steps are
    // strictly ordered and that nothing falls below the 11 sp floor, and `SightlineType` builds its
    // five styles from this list by position, so a style cannot drift from its assertion.

    /** One step of the type scale. [weight] is a numeric CSS-style weight: 500 = medium, 600 = semi-bold. */
    data class TypeStep(
        val name: String,
        val sizeSp: Float,
        val weight: Int,
        val lineHeightSp: Float,
        val letterSpacingSp: Float,
    )

    /** The floor. Nothing in this app is set smaller, at any zoom or any density. */
    const val TypeMinSp = 11f

    const val TypeHudSp = 11f
    const val TypeSectionSp = 12f
    const val TypeLabelSp = 13f
    const val TypeCaptionSp = 15f
    const val TypeSubtitleSp = 16f
    const val TypeTitleSp = 22f

    /**
     * The five places text is allowed to appear, plus the legacy subtitle, smallest first.
     *
     * The caption is 15 sp rather than the old 14: it is the only sentence on the viewfinder and it
     * sits in black dead space with nothing to compete against, so it can afford to be the largest
     * of the small steps and the screen reads better for it.
     */
    val typeScale: List<TypeStep> = listOf(
        TypeStep("HudReadout", TypeHudSp, 500, 14f, 0.2f),
        TypeStep("SectionLabel", TypeSectionSp, 600, 16f, 0.6f),
        TypeStep("ModeLabel", TypeLabelSp, 600, 16f, 0.2f),
        TypeStep("GuidanceCaption", TypeCaptionSp, 500, 22f, 0.1f),
        TypeStep("Subtitle", TypeSubtitleSp, 500, 22f, 0f),
        TypeStep("ScreenTitle", TypeTitleSp, 500, 28f, -0.2f),
    )

    // ---- Corner radii ----------------------------------------------------------------------
    //
    // WHY as numbers: the screen used to mix `CircleShape` (radius 50%) with `RoundedCornerShape`
    // at three different values for the same kind of object, so a thumbnail and a chip did not
    // agree on what a corner is. Four values, ordered, and [Radius] wraps them.

    /** Small radius: tiles, thumbnails, and the one place a corner is on a picture. */
    const val RadiusSmDp = 6f

    /** Medium radius: the frame's own corner, and inset panels. */
    const val RadiusMdDp = 12f

    /** Large radius: the failure and pending panels. */
    const val RadiusLgDp = 20f

    /** A true pill. Large enough that any real control rounds to a semicircle. */
    const val RadiusPillDp = 999f

    /** Every radius, smallest first. */
    val radiusScale: List<Float> = listOf(RadiusSmDp, RadiusMdDp, RadiusLgDp, RadiusPillDp)

    // ---- Touch targets ---------------------------------------------------------------------
    //
    // WHY a list: "every touch target is at least 48 dp" is a claim about the whole app, and it is
    // the one figure this project does not trade away (one-handed use, outdoors, in a hurry).

    /** The app's minimum interactive size. */
    const val MinTouchTargetDp = IconButtonTargetDp

    /**
     * One lens stop inside the pill: a 48 dp square, drawn as a circle.
     *
     * WHY a square and not a width: 0.9.8 sized a stop by its height alone and let its width follow
     * the label, so the active stop - the one that carries the filled shape - came out 40 dp wide
     * and 48 dp tall under `RadiusPillDp`. A 40 x 48 stadium is an oval, which is what the owner
     * reported seeing. One value for both axes is the only way the shape stays a circle at every
     * label, and 48 dp is also the touch target, so the circle IS the target.
     */
    const val LensStopTargetDp = 48f

    /**
     * The frame's corner handle's touch target.
     *
     * 48 dp, from a 20 dp dot and the `HandleHitFactor` of 2.4 in `FrameGeometry`: the dot is small
     * because it must not cover the picture, and the target is large because a finger cannot hit a
     * 20 dp circle on a phone held at arm's length.
     */
    const val FrameHandleTargetDp = 48f

    /** Every touch target in the app. Asserted to be at least [MinTouchTargetDp]. */
    val touchTargets: List<Float> = listOf(
        IconButtonTargetDp,
        LensStopTargetDp,
        FrameHandleTargetDp,
        ShutterTouchTargetDp,
    )

    // ---- The debug strip ---------------------------------------------------------------------
    //
    // WHY these are tokens: the strip is drawn by `MainActivity` over a viewfinder layout the
    // activity does not own, so the only way the two can be shown not to collide is for the height
    // and the gap they are both reasoned about with to be one pair of numbers. `LayoutCollisionTest`
    // computes the strip's rect from these and the viewfinder's bands from theirs.

    /** The debug strip's height: one row of full-size touch targets. */
    const val DebugStripHeightDp = MinTouchTargetDp

    /** The gap between the top bar's bottom edge and the debug strip. */
    const val DebugStripGapDp = SpaceSm

    // ---- Motion ----------------------------------------------------------------------------
    //
    // WHY a ceiling: camera motion is fast in, slow out, no bounce. Anything above 300 ms on a
    // press feels like software and anything elastic feels like a toy, so the ceiling is a token
    // and the test asserts every duration below is at or under it.

    /** The longest transition this app is allowed to use. */
    const val MotionMaxMs = 300

    /** A selection changing: the active lens stop's pill, a chip's label. */
    const val MotionSelectionMs = 120

    /** One caption line replacing another. Static text, so it fades rather than moves. */
    const val MotionCaptionCrossfadeMs = 180

    /** The overflow row expanding under the top bar. */
    const val MotionOverlayExpandMs = 200

    /** The frame arriving: 1.06 -> 1.00 and 0 -> 1 alpha, per the spec's motion table. */
    const val MotionFrameAppearMs = 240

    /** The frame tightening by [FrameArmedInsetDp] when the framing is aligned. */
    const val MotionFrameArmedMs = 160

    /** The scale the frame arrives at before settling at 1.00: it drops into place, never springs. */
    const val FrameStartScale = 1.06f

    /** How far the frame is drawn inwards when aligned. Drawn only: never applied to the rect. */
    const val FrameArmedInsetDp = 4f

    /** Every animation duration the app may use. Asserted to be at or under [MotionMaxMs]. */
    val motionDurations: List<Int> = listOf(
        ShutterPressMs,
        ShutterReleaseMs,
        MotionSelectionMs,
        MotionCaptionCrossfadeMs,
        MotionOverlayExpandMs,
        MotionFrameArmedMs,
        MotionFrameAppearMs,
    )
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
    val sm = SightlineTokens.RadiusSmDp.dp
    val md = SightlineTokens.RadiusMdDp.dp
    val lg = SightlineTokens.RadiusLgDp.dp
    val pill = SightlineTokens.RadiusPillDp.dp
}

/** Minimum interactive size. Never go below: one-handed use, outdoors, in a hurry. */
val MinTouchTarget = SightlineTokens.MinTouchTargetDp.dp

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

    /** The viewfinder's vertical rhythm, so no screen hard-codes a band height. */
    val topBar = SightlineTokens.TopBarDp.dp
    val stageDeadSpace = SightlineTokens.StageDeadSpaceDp.dp
    val captionRow = SightlineTokens.CaptionRowDp.dp
    val controlRow = SightlineTokens.ControlRowDp.dp
    val shutterBand = SightlineTokens.ShutterBandDp.dp
    val rowGap = SightlineTokens.RowGapDp.dp
    val edgePadding = SightlineTokens.EdgePaddingDp.dp
    val shutterClearance = SightlineTokens.ShutterClearanceDp.dp

    /** One lens stop: a square target drawn as a circle. */
    val lensStop = SightlineTokens.LensStopTargetDp.dp

    /** The lens-stop pill and the library tile. */
    val lensPill = SightlineTokens.LensPillHeightDp.dp
    val lensPillInset = SightlineTokens.LensPillInsetDp.dp
    val pillPadding = SightlineTokens.PillPaddingDp.dp
    val libraryThumbTile = SightlineTokens.LibraryThumbTileDp.dp
    val chevronWidth = SightlineTokens.ChevronWidthDp.dp

    /** The debug-build strip drawn over the preview stage by `MainActivity`. */
    val debugStrip = SightlineTokens.DebugStripHeightDp.dp
    val debugStripGap = SightlineTokens.DebugStripGapDp.dp
}
