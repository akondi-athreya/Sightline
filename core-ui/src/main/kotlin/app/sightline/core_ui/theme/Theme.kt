package app.sightline.core_ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable

private val Scheme = darkColorScheme(
    primary = SightlineColors.Amber,
    onPrimary = SightlineColors.Ink,
    background = SightlineColors.Ink,
    onBackground = SightlineColors.TextPrimary,
    surface = SightlineColors.Surface,
    onSurface = SightlineColors.TextPrimary,
    surfaceVariant = SightlineColors.SurfaceHigh,
    onSurfaceVariant = SightlineColors.TextSecondary,
    outline = SightlineColors.SurfaceHigh,
    error = SightlineColors.Danger,
)

/** Always dark: a bright screen next to the camera picture makes the picture look wrong. */
@Composable
fun SightlineTheme(content: @Composable () -> Unit) = MaterialTheme(colorScheme = Scheme, content = content)
