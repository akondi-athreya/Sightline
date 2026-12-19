package app.sightline.core_ui.theme

import androidx.compose.material3.Typography
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

/**
 * Typography, per the spec's five places.
 *
 * Roboto is the platform sans on Android, so [FontFamily.SansSerif] resolves to it without
 * shipping a font resource. Every style carries `tnum`, because every numeral in this app is a
 * readout: exposure, zoom, frame counts, elapsed time. Proportional figures make those jitter as
 * they count.
 *
 * Text appears in exactly five places: guidance captions, mode labels, HUD readouts, Develop
 * section headers and screen titles. There is no sixth style, and nothing goes below 11 sp.
 */
object SightlineType {

    /** Guidance caption over the preview. White, never accent. */
    val GuidanceCaption = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Medium,
        fontSize = 14.sp,
        lineHeight = 20.sp,
        fontFeatureSettings = "tnum",
    )

    /** Mode strip labels and chip labels. */
    val ModeLabel = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 13.sp,
        lineHeight = 16.sp,
        fontFeatureSettings = "tnum",
    )

    /** Exposure, zoom and timer readouts. */
    val HudReadout = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Medium,
        fontSize = 12.sp,
        lineHeight = 16.sp,
        fontFeatureSettings = "tnum",
    )

    /** Develop section headers. Uppercase is applied at draw time, not stored here. */
    val DevelopSectionHeader = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 12.sp,
        lineHeight = 16.sp,
        letterSpacing = 0.6.sp,
        fontFeatureSettings = "tnum",
    )

    /** Screen titles. */
    val ScreenTitle = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Medium,
        fontSize = 22.sp,
        lineHeight = 28.sp,
        letterSpacing = (-0.2).sp,
        fontFeatureSettings = "tnum",
    )

    /**
     * Legacy subtitle, kept because screens written before the design system ask for it. Not one
     * of the five spec styles; new work should use [ScreenTitle] or [GuidanceCaption].
     */
    val Subtitle = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Medium,
        fontSize = 16.sp,
        lineHeight = 22.sp,
        fontFeatureSettings = "tnum",
    )
}

/** The Material slot mapping, so `MaterialTheme.typography.*` resolves to the spec's styles. */
val SightlineTypography = Typography(
    headlineMedium = SightlineType.ScreenTitle,
    titleMedium = SightlineType.Subtitle,
    titleSmall = SightlineType.DevelopSectionHeader,
    bodyMedium = SightlineType.GuidanceCaption,
    labelMedium = SightlineType.HudReadout,
    labelSmall = SightlineType.ModeLabel,
)
