package app.sightline.core_ui.components

import androidx.compose.foundation.background
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.dp
import app.sightline.core_ui.theme.SightlineColors
import app.sightline.core_ui.theme.SightlineTokens

/**
 * The two scrims the spec allows over the preview.
 *
 * There is no third option and no arbitrary alpha: a lighter scrim than [Chrome] puts white below
 * the 4.5:1 text threshold on a blown highlight, which is exactly the failure the token table was
 * measured to rule out. If something over the preview needs to be more legible than 55% allows,
 * it needs a halo (see [drawGuideStroke]), not a heavier scrim.
 */
enum class ScrimLevel(
    /** Alpha of black composited over the preview. */
    val alpha: Float,
) {
    /** 55% black. The base under any icon or label over the preview. */
    Chrome(SightlineTokens.AlphaScrimChrome),

    /** 72% black. Top and bottom bars only. */
    Bar(SightlineTokens.AlphaScrimBar),
}

/** Black at 55%: the halo colour for every guide stroke. */
val GuideHaloColor: Color = Color.Black.copy(alpha = SightlineTokens.AlphaGuideHalo)

/** Black at 72%: bars. */
val BarScrimColor: Color = Color.Black.copy(alpha = SightlineTokens.AlphaScrimBar)

/** Black at 55%: the base scrim. */
val ChromeScrimColor: Color = Color.Black.copy(alpha = SightlineTokens.AlphaScrimChrome)

/**
 * Applies the spec's scrim to this modifier.
 *
 * The scrim is a real background, not a translucent overlay on the content: it is drawn beneath
 * whatever this modifier wraps, so text and icons sit on top of it at full opacity. Pass the same
 * [shape] as the content's clip or the scrim will square off the corners of a round control.
 *
 * @param level which of the two permitted scrims to use.
 * @param shape the outline the scrim fills. Defaults to the full rectangle.
 */
fun Modifier.scrim(
    level: ScrimLevel = ScrimLevel.Chrome,
    shape: Shape = RectangleShape,
): Modifier = this.background(color = Color.Black.copy(alpha = level.alpha), shape = shape)

/** [scrim] at 55%, for anything floating over the preview. */
fun Modifier.chromeScrim(shape: Shape = RectangleShape): Modifier = scrim(ScrimLevel.Chrome, shape)

/** [scrim] at 72%, for the top and bottom bars. */
fun Modifier.barScrim(shape: Shape = RectangleShape): Modifier = scrim(ScrimLevel.Bar, shape)

/**
 * Draws [path] twice: a black 55% halo at `coreWidth + 2 dp`, then the core at `coreWidth`.
 *
 * This is the load-bearing technique of the whole design system, and every guide line in the app
 * must go through it. A single stroked line cannot be legible on both a blown white sky and a dark
 * room at one colour and one weight; two strokes can, because the reader always sees core-against-
 * halo rather than core-against-background:
 *
 * - On a white sky the black halo is what is perceivable, and the core reads as a bright line
 *   inside it.
 * - In a dark room the halo disappears into the background and the core does the work.
 *
 * The numbers, measured in `DesignTokenTest`: the halo is 4.76:1 against a blown white sky, and an
 * opaque core is 4.76:1 against its own halo there, so the shape survives the worst background the
 * camera can point at. In a dark room the halo measures 1.0:1 against black and vanishes, and the
 * core is what is seen (7.37:1 at the token table's 60%, 21:1 opaque).
 *
 * One caveat worth knowing: the spec's "core against halo never drops below 4.7:1" holds for an
 * opaque core. At [SightlineTokens.AlphaGuideCore] (60% white) the core measures 2.81:1 against its
 * halo on a white sky, because both are then pale. Pass [SightlineColors.OnChrome] as the core for
 * a guide that must stay crisp over a blown highlight; the 60% core is the softer one for darker
 * scenes. The accent may only ever be used here: at 1.41:1 against white it is invisible alone.
 *
 * @param path the geometry, in the caller's coordinate space.
 * @param coreColor the visible stroke. White, accent, or a guide colour from the palette.
 * @param coreWidthPx the core's stroke width, in pixels.
 * @param haloExtraPx how much wider the halo is than the core. Null means the spec's 2 dp.
 * @param haloColor the halo. Null means [GuideHaloColor]; override only for a non-preview surface.
 */
fun DrawScope.drawGuideStroke(
    path: Path,
    coreColor: Color,
    coreWidthPx: Float,
    haloExtraPx: Float? = null,
    haloColor: Color = GuideHaloColor,
) {
    val extra = haloExtraPx ?: SightlineTokens.GuideHaloExtraDp.dp.toPx()
    drawPath(
        path = path,
        color = haloColor,
        style = Stroke(
            width = coreWidthPx + extra,
            cap = StrokeCap.Round,
            join = StrokeJoin.Round,
        ),
    )
    drawPath(
        path = path,
        color = coreColor,
        style = Stroke(
            width = coreWidthPx,
            cap = StrokeCap.Round,
            join = StrokeJoin.Round,
        ),
    )
}

/** [drawGuideStroke] for a straight line. */
fun DrawScope.drawGuideLine(
    start: Offset,
    end: Offset,
    coreColor: Color,
    coreWidthPx: Float,
    haloExtraPx: Float? = null,
    haloColor: Color = GuideHaloColor,
) {
    val path = Path().apply {
        moveTo(start.x, start.y)
        lineTo(end.x, end.y)
    }
    drawGuideStroke(path, coreColor, coreWidthPx, haloExtraPx, haloColor)
}

/** [drawGuideStroke] for a circle. */
fun DrawScope.drawGuideCircle(
    center: Offset,
    radius: Float,
    coreColor: Color,
    coreWidthPx: Float,
    haloExtraPx: Float? = null,
    haloColor: Color = GuideHaloColor,
) {
    val path = Path().apply {
        addOval(Rect(center.x - radius, center.y - radius, center.x + radius, center.y + radius))
    }
    drawGuideStroke(path, coreColor, coreWidthPx, haloExtraPx, haloColor)
}

/**
 * [drawGuideStroke] for a rounded rectangle: the alignment bracket and the safe-area frame are
 * both this shape.
 */
fun DrawScope.drawGuideRoundRect(
    left: Float,
    top: Float,
    right: Float,
    bottom: Float,
    cornerRadiusPx: Float,
    coreColor: Color,
    coreWidthPx: Float,
    haloExtraPx: Float? = null,
    haloColor: Color = GuideHaloColor,
) {
    val path = Path().apply {
        addRoundRect(
            RoundRect(
                left = left,
                top = top,
                right = right,
                bottom = bottom,
                cornerRadius = CornerRadius(cornerRadiusPx),
            ),
        )
    }
    drawGuideStroke(path, coreColor, coreWidthPx, haloExtraPx, haloColor)
}

/**
 * [drawGuideStroke] for one straight edge, given the frame it belongs to.
 *
 * Guides are drawn edge by edge rather than as one path so a single bracket can be emphasised
 * without redrawing the whole frame.
 */
fun DrawScope.drawGuideEdge(
    start: Offset,
    end: Offset,
    coreColor: Color,
    coreWidthPx: Float,
    haloExtraPx: Float? = null,
    haloColor: Color = GuideHaloColor,
) = drawGuideLine(start, end, coreColor, coreWidthPx, haloExtraPx, haloColor)
