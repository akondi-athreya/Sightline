package app.sightline.core_ui.theme

import androidx.compose.material3.Typography
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

/**
 * Typography, built from the token scale rather than from a set of sizes.
 *
 * ## WHY the styles are derived instead of written out
 *
 * Each `TextStyle` below is constructed from one entry of [SightlineTokens.typeScale], by position.
 * That is deliberate: before this change the five styles were five hand-written literals, and the
 * unit test could only assert on a *copy* of the numbers in `SightlineTokens`, so a style could be
 * edited without any test noticing. Now the scale is the single source, `DesignTokenTest` asserts the
 * scale is strictly ordered and never below the 11 sp floor, and a style cannot disagree with it -
 * the list is read here, not transcribed.
 *
 * ## WHY Roboto, and why `tnum` everywhere
 *
 * Roboto is the platform sans on Android, so [FontFamily.SansSerif] resolves to it without shipping a
 * font resource. Every style carries `tnum`, because every numeral in this app is a readout: exposure,
 * zoom, frame counts, elapsed time. Proportional figures make those jitter as they count, and a
 * zoom row whose stops shuffle sideways when the active one changes is the kind of detail that makes
 * a screen feel unfinished.
 *
 * ## The five places text may appear
 *
 * Guidance captions, mode/lens labels, HUD readouts, Develop section labels and screen titles. There
 * is no sixth style for the viewfinder, nothing goes below 11 sp, and no icon carries a permanent
 * text label.
 */
object SightlineType {

    /**
     * The scale, in order, smallest first.
     *
     * Indexed rather than looked up by name: a name lookup would fail at runtime on a typo, while a
     * wrong index fails the size assertions in `DesignTokenTest` immediately, and the list length is
     * checked once below.
     */
    private val scale: List<SightlineTokens.TypeStep> = SightlineTokens.typeScale

    init {
        // WHY a check at class-initialisation: every accessor below is positional. If a step is added
        // or removed the indices would silently point at the wrong style, which is exactly the class
        // of bug this file exists to make impossible.
        require(scale.size == 6) {
            "SightlineType expects the six token steps; found ${scale.size}"
        }
    }

    /** One scale step as a Compose [TextStyle]. The only place a `TextStyle` is assembled here. */
    private fun styleOf(step: SightlineTokens.TypeStep): TextStyle = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = weightOf(step.weight),
        fontSize = step.sizeSp.sp,
        lineHeight = step.lineHeightSp.sp,
        letterSpacing = step.letterSpacingSp.sp,
        fontFeatureSettings = "tnum",
    )

    /** Maps the scale's numeric weight to a Compose weight. Unknown values fall back to medium. */
    private fun weightOf(weight: Int): FontWeight = when (weight) {
        400 -> FontWeight.Normal
        500 -> FontWeight.Medium
        600 -> FontWeight.SemiBold
        700 -> FontWeight.Bold
        else -> FontWeight.Medium
    }

    /** Exposure, zoom and timer readouts. The smallest step: 11 sp. */
    val HudReadout: TextStyle = styleOf(scale[0])

    /** Develop section labels. Uppercase is applied at draw time, not stored here. */
    val SectionLabel: TextStyle = styleOf(scale[1])

    /** Mode and lens labels: the ratios in the lens-stop row. */
    val ModeLabel: TextStyle = styleOf(scale[2])

    /** Guidance captions over the preview. White, never accent. The only sentence on the viewfinder. */
    val GuidanceCaption: TextStyle = styleOf(scale[3])

    /**
     * Legacy subtitle, kept because screens written before the design system ask for it. Not one of
     * the five spec styles; new work should use [ScreenTitle] or [GuidanceCaption].
     */
    val Subtitle: TextStyle = styleOf(scale[4])

    /** Screen titles. */
    val ScreenTitle: TextStyle = styleOf(scale[5])

    /** The Develop header's old name, kept so existing screens compile. Alias of [SectionLabel]. */
    val DevelopSectionHeader: TextStyle = SectionLabel
}

/** The Material slot mapping, so `MaterialTheme.typography.*` resolves to the spec's styles. */
val SightlineTypography = Typography(
    headlineMedium = SightlineType.ScreenTitle,
    titleMedium = SightlineType.Subtitle,
    titleSmall = SightlineType.SectionLabel,
    bodyMedium = SightlineType.GuidanceCaption,
    labelMedium = SightlineType.HudReadout,
    labelSmall = SightlineType.ModeLabel,
)
