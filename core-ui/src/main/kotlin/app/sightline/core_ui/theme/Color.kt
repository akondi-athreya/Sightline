package app.sightline.core_ui.theme

import androidx.compose.ui.graphics.Color

/**
 * Converts a palette entry to a Compose [Color].
 *
 * The hex is fed through the `Color(Long)` ARGB overload and the alpha is applied with
 * `copy(alpha = ...)` rather than being baked into a second hex, so the alpha in the token table
 * and the alpha in the drawn colour are the same number.
 */
private fun SightlineTokens.ColorToken.toColor(): Color = Color(rgb).copy(alpha = alpha)

/**
 * Dark-only palette. The camera is the light source; the UI never competes with it.
 *
 * The tokens above the aliases are the specification's table, in table order. Everything below
 * the aliases is legacy naming kept so no existing screen breaks; each alias points at a new
 * value rather than carrying a colour of its own.
 *
 * Two rules the values encode:
 * - The only saturated colours are [Accent] and [Record]. [Accent] is for active state and for the
 *   alignment ring; it is an identity colour, not a legibility colour, and it may only appear over
 *   the preview with a black halo underneath it.
 * - The only backdrop allowed over the preview is black at 55% or 72%. See [ScrimChrome] and
 *   [ScrimBar], and `app.sightline.core_ui.components.scrim`.
 */
object SightlineColors {

    // ---- The token table -----------------------------------------------------------------

    /** Stage surround and letterbox. Pure black, so the preview edge is unambiguous. */
    val Void = SightlineTokens.Void.toColor()

    /** Develop and Library background. */
    val Surface = SightlineTokens.Surface.toColor()

    /** Chips, tracks, raised panels. */
    val SurfaceRaised = SightlineTokens.SurfaceRaised.toColor()

    /** Icons and text over the preview. */
    val OnChrome = SightlineTokens.OnChrome.toColor()

    /** Inactive labels over the preview. */
    val OnChromeMuted = SightlineTokens.OnChromeMuted.toColor()

    /** Secondary text on an opaque surface. */
    val OnSurfaceMuted = SightlineTokens.OnSurfaceMuted.toColor()

    /** Active state, alignment brackets, the aligned ring. */
    val Accent = SightlineTokens.Accent.toColor()

    /** Recording. The only other colour in the app. */
    val Record = SightlineTokens.Record.toColor()

    /** Base scrim under any icon over the preview. The spec's measured minimum. */
    val ScrimChrome = SightlineTokens.ScrimChrome.toColor()

    /** Top and bottom bars. */
    val ScrimBar = SightlineTokens.ScrimBar.toColor()

    /** The halo drawn under every guide stroke. */
    val GuideHalo = SightlineTokens.GuideHalo.toColor()

    /** The core drawn over the halo. */
    val GuideCore = SightlineTokens.GuideCore.toColor()

    /** The accent guide stroke. Only ever drawn through `drawGuideStroke`. */
    val GuideAccent = SightlineTokens.GuideAccent.toColor()

    // ---- Aliases kept for screens written before the design system ------------------------
    // Nothing new should use these.

    /** Alias of [Void]. */
    val Ink = Void

    /** Alias of [Surface]. */
    val InkElevated = Surface

    /** Alias of [SurfaceRaised]. */
    val SurfaceHigh = SurfaceRaised

    /** Alias of [SurfaceRaised]: the token table has no separate hairline colour. */
    val Hairline = SurfaceRaised

    /** Alias of [OnChrome]. */
    val Paper = OnChrome

    /** Alias of [OnChrome]. */
    val TextPrimary = OnChrome

    /** Alias of [OnSurfaceMuted]. */
    val TextSecondary = OnSurfaceMuted

    /** Disabled content: white at 38%. */
    val TextDisabled = OnChrome.copy(alpha = SightlineTokens.AlphaIconDisabled)

    /** Alias of [Accent]. */
    val Amber = Accent

    /** Accent at 60%: the dim half of an accent pair. */
    val AmberDim = Accent.copy(alpha = SightlineTokens.AlphaGuideCore)

    /**
     * Alias of [Accent].
     *
     * The old "armed" state was green. The spec allows exactly one accent, so armed and aligned
     * are the same colour now.
     */
    val Armed = Accent

    /** Alias of [Record]. */
    val Danger = Record
}
