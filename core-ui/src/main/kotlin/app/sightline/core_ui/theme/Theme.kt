package app.sightline.core_ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable

private val SightlineScheme = darkColorScheme(
    primary = SightlineColors.Amber,
    onPrimary = SightlineColors.Ink,
    background = SightlineColors.Ink,
    onBackground = SightlineColors.TextPrimary,
    surface = SightlineColors.Surface,
    onSurface = SightlineColors.TextPrimary,
    surfaceVariant = SightlineColors.SurfaceHigh,
    onSurfaceVariant = SightlineColors.TextSecondary,
    outline = SightlineColors.Hairline,
    error = SightlineColors.Danger,
)

/**
 * The app is dark-only by design: a camera UI that flips to light mode blows out
 * the user's night vision and misrepresents exposure. [isSystemInDarkTheme] is
 * read only so the parameter stays in the signature for future proofing.
 */
@Composable
fun SightlineTheme(
    @Suppress("UNUSED_PARAMETER") darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit,
) {
    MaterialTheme(
        colorScheme = SightlineScheme,
        typography = SightlineTypography,
        content = content,
    )
}
