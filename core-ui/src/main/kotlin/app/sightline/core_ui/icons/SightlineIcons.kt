package app.sightline.core_ui.icons

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.sightline.core_ui.components.drawGuideStroke
import app.sightline.core_ui.theme.SightlineTokens
import kotlin.math.cos
import kotlin.math.sin

/**
 * The Sightline icon set: seventeen glyphs, drawn as `Path`s on a `Canvas`.
 *
 * One rule governs all of them. Every icon is drawn in a 24 dp box with a 20 dp live area, a
 * single 1.75 dp stroke, round caps and joins, and no corner sharper than 2 dp. Flat: no
 * gradients, no shadows, no icon library, no Material icons. That is why these are hand-drawn
 * paths and not `Icons.Filled.*` — Material's glyphs are drawn for a 24 dp box with a 2 dp stroke
 * and filled shapes, and a camera chrome that mixes the two weights looks assembled from parts.
 *
 * Filled shapes are allowed in exactly two places: the flash-on bolt, and the scan sparkle. Toggle
 * active states are filled by the caller (see `SightlineIconButton`'s `active`), never by swapping
 * to a second filled icon.
 *
 * Never scale a 24 dp path up to 48 dp. The stroke is specified in dp, not in path units, so a
 * scaled path would render a 3.5 dp stroke. Redraw at the target size instead: pass a bigger
 * `modifier` and the geometry follows the box while the stroke stays 1.75 dp.
 *
 * Every icon takes a `tint` and a `modifier`, sizes itself to 24 dp, and takes an optional
 * `contentDescription`. Null means decorative: the icon is marked `clearAndSetSemantics` so
 * TalkBack does not announce an unlabelled node. An icon that is the only content of a button must
 * be labelled, either here or on the button.
 */
object SightlineIcons {

    /**
     * Flip: two open arcs with arrowheads, reading as "swap this camera for the other one".
     * 1.75 dp stroked, circle radius 6.5 dp about the box centre.
     */
    @Composable
    fun Flip(
        tint: Color,
        modifier: Modifier = Modifier,
        contentDescription: String? = null,
    ) {
        IconCanvas(tint, modifier, contentDescription) { m ->
            val centre = m.at(12f, 12f)
            val radius = m.len(6.5f)
            val arc = Rect(
                centre.x - radius,
                centre.y - radius,
                centre.x + radius,
                centre.y + radius,
            )
            // Top arc: 195 to 345 degrees, i.e. over the top with a gap on the right.
            strokePath(
                path = Path().apply { arcTo(arc, 195f, 150f, true) },
                tint = tint,
                strokePx = m.stroke,
            )
            // Bottom arc: 15 to 165 degrees, gap on the left.
            strokePath(
                path = Path().apply { arcTo(arc, 15f, 150f, true) },
                tint = tint,
                strokePx = m.stroke,
            )
            // Arrowheads at the two open ends, pointing the way each arc travels.
            strokePath(
                path = arrowHead(
                    tip = onCircle(centre, radius, 345f),
                    directionRad = degreesToRadians(345f + 90f),
                    lengthPx = m.len(2.2f),
                ),
                tint = tint,
                strokePx = m.stroke,
            )
            strokePath(
                path = arrowHead(
                    tip = onCircle(centre, radius, 165f),
                    directionRad = degreesToRadians(165f + 90f),
                    lengthPx = m.len(2.2f),
                ),
                tint = tint,
                strokePx = m.stroke,
            )
        }
    }

    /**
     * Flash on: the bolt as a filled polygon. One of the two filled glyphs in the set.
     * 1.75 dp is the frame everything else uses; this glyph has no stroke of its own.
     */
    @Composable
    fun FlashOn(
        tint: Color,
        modifier: Modifier = Modifier,
        contentDescription: String? = null,
    ) {
        IconCanvas(tint, modifier, contentDescription) { m ->
            drawPath(path = boltPath(m), color = tint)
        }
    }

    /**
     * Flash auto: the same bolt, stroked rather than filled, so "on" and "auto" differ by weight
     * and not by colour. 1.75 dp stroked, round joins.
     */
    @Composable
    fun FlashAuto(
        tint: Color,
        modifier: Modifier = Modifier,
        contentDescription: String? = null,
    ) {
        IconCanvas(tint, modifier, contentDescription) { m ->
            strokePath(path = boltPath(m), tint = tint, strokePx = m.stroke)
        }
    }

    /**
     * Flash off: the stroked bolt with a slash through it, the slash carrying a black halo so it
     * stays visible over a bright subject. 1.75 dp stroked; the halo is drawn at
     * `1.75 + 2` dp by [drawGuideStroke], which is the same halo-then-core rule as every guide
     * line in the app.
     */
    @Composable
    fun FlashOff(
        tint: Color,
        modifier: Modifier = Modifier,
        contentDescription: String? = null,
    ) {
        IconCanvas(tint, modifier, contentDescription) { m ->
            strokePath(path = boltPath(m), tint = tint, strokePx = m.stroke)
            drawGuideStroke(
                path = Path().apply {
                    moveTo(m.at(4f, 20f).x, m.at(4f, 20f).y)
                    lineTo(m.at(20f, 4f).x, m.at(20f, 4f).y)
                },
                coreColor = tint,
                coreWidthPx = m.stroke,
                haloExtraPx = m.len(SightlineTokens.GuideHaloExtraDp),
            )
        }
    }

    /**
     * Grid: four lines at x = 9, 15 and y = 9, 15, the rule-of-thirds overlay.
     * 1.75 dp stroked, round caps so the intersections do not show square ends.
     */
    @Composable
    fun Grid(
        tint: Color,
        modifier: Modifier = Modifier,
        contentDescription: String? = null,
    ) {
        IconCanvas(tint, modifier, contentDescription) { m ->
            val near = m.len(2f)
            val far = m.len(22f)
            val first = m.len(9f)
            val second = m.len(15f)
            strokePath(
                path = Path().apply {
                    moveTo(first, near)
                    lineTo(first, far)
                    moveTo(second, near)
                    lineTo(second, far)
                    moveTo(near, first)
                    lineTo(far, first)
                    moveTo(near, second)
                    lineTo(far, second)
                },
                tint = tint,
                strokePx = m.stroke,
            )
        }
    }

    /**
     * Aspect: a 3:4-shaped frame with a double-headed arrow across its middle, reading as "change
     * the shot shape". 1.75 dp stroked; the frame is a rounded rect (3, 6)-(21, 18) with a 2 dp
     * corner radius, the largest corner the set allows.
     */
    @Composable
    fun Aspect(
        tint: Color,
        modifier: Modifier = Modifier,
        contentDescription: String? = null,
    ) {
        IconCanvas(tint, modifier, contentDescription) { m ->
            strokePath(
                path = roundedRectPath(
                    left = m.len(3f),
                    top = m.len(6f),
                    right = m.len(21f),
                    bottom = m.len(18f),
                    radiusPx = m.len(SightlineTokens.IconCornerRadiusDp),
                ),
                tint = tint,
                strokePx = m.stroke,
            )
            val shaftStart = m.at(8f, 12f)
            val shaftEnd = m.at(16f, 12f)
            strokePath(
                path = Path().apply {
                    moveTo(shaftStart.x, shaftStart.y)
                    lineTo(shaftEnd.x, shaftEnd.y)
                },
                tint = tint,
                strokePx = m.stroke,
            )
            strokePath(
                path = arrowHead(shaftEnd, 0f, m.len(2.2f)),
                tint = tint,
                strokePx = m.stroke,
            )
            strokePath(
                path = arrowHead(shaftStart, 180f * DEGREES_TO_RADIANS, m.len(2.2f)),
                tint = tint,
                strokePx = m.stroke,
            )
        }
    }

    /**
     * Scan: a four-point sparkle drawn with cubic curves, filled. The second of the two filled
     * glyphs, and the only one with no straight edge.
     */
    @Composable
    fun Scan(
        tint: Color,
        modifier: Modifier = Modifier,
        contentDescription: String? = null,
    ) {
        IconCanvas(tint, modifier, contentDescription) { m ->
            val path = Path().apply {
                moveTo(m.at(12f, 2f).x, m.at(12f, 2f).y)
                cubicTo(
                    m.at(13f, 9.5f).x, m.at(13f, 9.5f).y,
                    m.at(14.5f, 11f).x, m.at(14.5f, 11f).y,
                    m.at(22f, 12f).x, m.at(22f, 12f).y,
                )
                cubicTo(
                    m.at(14.5f, 13f).x, m.at(14.5f, 13f).y,
                    m.at(13f, 14.5f).x, m.at(13f, 14.5f).y,
                    m.at(12f, 22f).x, m.at(12f, 22f).y,
                )
                cubicTo(
                    m.at(11f, 14.5f).x, m.at(11f, 14.5f).y,
                    m.at(9.5f, 13f).x, m.at(9.5f, 13f).y,
                    m.at(2f, 12f).x, m.at(2f, 12f).y,
                )
                cubicTo(
                    m.at(9.5f, 11f).x, m.at(9.5f, 11f).y,
                    m.at(11f, 9.5f).x, m.at(11f, 9.5f).y,
                    m.at(12f, 2f).x, m.at(12f, 2f).y,
                )
                close()
            }
            drawPath(path = path, color = tint)
        }
    }

    /**
     * Timer: a circle of radius 7.5 dp at (12, 13.5) with a stem, a cap and a hand, the delayed
     * shutter. 1.75 dp stroked, round caps.
     */
    @Composable
    fun Timer(
        tint: Color,
        modifier: Modifier = Modifier,
        contentDescription: String? = null,
    ) {
        IconCanvas(tint, modifier, contentDescription) { m ->
            val centre = m.at(12f, 13.5f)
            drawCircle(
                color = tint,
                radius = m.len(7.5f),
                center = centre,
                style = Stroke(width = m.stroke, cap = StrokeCap.Round, join = StrokeJoin.Round),
            )
            strokePath(
                path = Path().apply {
                    // Stem from the top of the circle up to the cap.
                    moveTo(m.len(12f), m.len(6f))
                    lineTo(m.len(12f), m.len(3.4f))
                    // Cap.
                    moveTo(m.len(10f), m.len(3.4f))
                    lineTo(m.len(14f), m.len(3.4f))
                    // Hand, pointing at twelve.
                    moveTo(centre.x, centre.y)
                    lineTo(m.len(12f), m.len(9.2f))
                },
                tint = tint,
                strokePx = m.stroke,
            )
        }
    }

    /**
     * Develop: three rails with filled knobs, the manual-adjustment affordance. 1.75 dp stroked
     * rails; the knobs are filled circles of radius 2 dp, because a knob is a position, not an
     * outline.
     */
    @Composable
    fun Develop(
        tint: Color,
        modifier: Modifier = Modifier,
        contentDescription: String? = null,
    ) {
        IconCanvas(tint, modifier, contentDescription) { m ->
            val near = m.len(2f)
            val far = m.len(22f)
            strokePath(
                path = Path().apply {
                    moveTo(near, m.len(6f))
                    lineTo(far, m.len(6f))
                    moveTo(near, m.len(12f))
                    lineTo(far, m.len(12f))
                    moveTo(near, m.len(18f))
                    lineTo(far, m.len(18f))
                },
                tint = tint,
                strokePx = m.stroke,
            )
            drawCircle(color = tint, radius = m.len(2f), center = m.at(7f, 6f))
            drawCircle(color = tint, radius = m.len(2f), center = m.at(15f, 12f))
            drawCircle(color = tint, radius = m.len(2f), center = m.at(10f, 18f))
        }
    }

    /**
     * Library: a rounded frame with two stacked lines above it, the last-shot stack.
     * 1.75 dp stroked, 2 dp corner radius.
     */
    @Composable
    fun Library(
        tint: Color,
        modifier: Modifier = Modifier,
        contentDescription: String? = null,
    ) {
        IconCanvas(tint, modifier, contentDescription) { m ->
            strokePath(
                path = roundedRectPath(
                    left = m.len(3f),
                    top = m.len(9f),
                    right = m.len(21f),
                    bottom = m.len(21f),
                    radiusPx = m.len(SightlineTokens.IconCornerRadiusDp),
                ),
                tint = tint,
                strokePx = m.stroke,
            )
            strokePath(
                path = Path().apply {
                    moveTo(m.at(6f, 6.5f).x, m.at(6f, 6.5f).y)
                    lineTo(m.at(18f, 6.5f).x, m.at(18f, 6.5f).y)
                    moveTo(m.at(8f, 4f).x, m.at(8f, 4f).y)
                    lineTo(m.at(16f, 4f).x, m.at(16f, 4f).y)
                },
                tint = tint,
                strokePx = m.stroke,
            )
        }
    }

    /**
     * Back: a chevron pointing left, the standard navigation glyph. 1.75 dp stroked, round caps
     * and joins so the apex is soft.
     */
    @Composable
    fun Back(
        tint: Color,
        modifier: Modifier = Modifier,
        contentDescription: String? = null,
    ) {
        IconCanvas(tint, modifier, contentDescription) { m ->
            strokePath(
                path = Path().apply {
                    moveTo(m.at(14.5f, 5.5f).x, m.at(14.5f, 5.5f).y)
                    lineTo(m.at(8f, 12f).x, m.at(8f, 12f).y)
                    lineTo(m.at(14.5f, 18.5f).x, m.at(14.5f, 18.5f).y)
                },
                tint = tint,
                strokePx = m.stroke,
            )
        }
    }

    /**
     * Close: two crossed strokes. 1.75 dp stroked, round caps; the crossing point is left square
     * because round joins on a crossing would thicken it.
     */
    @Composable
    fun Close(
        tint: Color,
        modifier: Modifier = Modifier,
        contentDescription: String? = null,
    ) {
        IconCanvas(tint, modifier, contentDescription) { m ->
            strokePath(
                path = Path().apply {
                    moveTo(m.at(7f, 7f).x, m.at(7f, 7f).y)
                    lineTo(m.at(17f, 17f).x, m.at(17f, 17f).y)
                    moveTo(m.at(17f, 7f).x, m.at(17f, 7f).y)
                    lineTo(m.at(7f, 17f).x, m.at(7f, 17f).y)
                },
                tint = tint,
                strokePx = m.stroke,
            )
        }
    }

    /**
     * Check: the confirmation tick, used for transient confirmation only. 1.75 dp stroked, round
     * caps and join.
     */
    @Composable
    fun Check(
        tint: Color,
        modifier: Modifier = Modifier,
        contentDescription: String? = null,
    ) {
        IconCanvas(tint, modifier, contentDescription) { m ->
            strokePath(
                path = Path().apply {
                    moveTo(m.at(5f, 12.5f).x, m.at(5f, 12.5f).y)
                    lineTo(m.at(10f, 17.5f).x, m.at(10f, 17.5f).y)
                    lineTo(m.at(19f, 7f).x, m.at(19f, 7f).y)
                },
                tint = tint,
                strokePx = m.stroke,
            )
        }
    }

    /**
     * Share: an arrow leaving an open-topped tray, the platform's share glyph redrawn at 1.75 dp
     * so it matches the set. 1.75 dp stroked, round caps and joins.
     */
    @Composable
    fun Share(
        tint: Color,
        modifier: Modifier = Modifier,
        contentDescription: String? = null,
    ) {
        IconCanvas(tint, modifier, contentDescription) { m ->
            strokePath(
                path = Path().apply {
                    // Arrow shaft.
                    moveTo(m.at(12f, 15.5f).x, m.at(12f, 15.5f).y)
                    lineTo(m.at(12f, 3.5f).x, m.at(12f, 3.5f).y)
                    // Tray: three sides, open at the top.
                    moveTo(m.at(8f, 11f).x, m.at(8f, 11f).y)
                    lineTo(m.at(4.5f, 11f).x, m.at(4.5f, 11f).y)
                    lineTo(m.at(4.5f, 21f).x, m.at(4.5f, 21f).y)
                    lineTo(m.at(19.5f, 21f).x, m.at(19.5f, 21f).y)
                    lineTo(m.at(19.5f, 11f).x, m.at(19.5f, 11f).y)
                    lineTo(m.at(16f, 11f).x, m.at(16f, 11f).y)
                },
                tint = tint,
                strokePx = m.stroke,
            )
            // Arrowhead, pointing up.
            strokePath(
                path = arrowHead(
                    tip = m.at(12f, 3.5f),
                    directionRad = -QUARTER_TURN,
                    lengthPx = m.len(2.4f),
                ),
                tint = tint,
                strokePx = m.stroke,
            )
        }
    }

    /**
     * More: three filled dots on the 24 dp box, for the top bar's overflow.
     *
     * Filled rather than stroked, and that is the one exception this file makes to its stroke rule:
     * three 1.75 dp stroked circles at 1.75 dp stroke render as dust at arm's length, so the dots are
     * solid and sized to be seen (1.75 dp radius, i.e. the stroke's own weight used as a radius).
     *
     * WHY it lives here now: it used to be a private composable in `ViewfinderScreen`, which meant the
     * top bar's own glyph was the one glyph in the app drawn outside the icon set - the exact drift
     * this file exists to prevent.
     */
    @Composable
    fun More(
        tint: Color,
        modifier: Modifier = Modifier,
        contentDescription: String? = null,
    ) {
        IconCanvas(tint, modifier, contentDescription) { m ->
            listOf(6f, 12f, 18f).forEach { x ->
                drawCircle(
                    color = tint,
                    radius = m.len(1.75f),
                    center = m.at(x, 12f),
                )
            }
        }
    }

    /**
     * Pose: a head and shoulders, for the (not yet available) pose guide in the control row.
     *
     * Stroked, not filled: a filled silhouette at 24 dp reads as a blob at arm's length, and this
     * glyph sits beside the timer at the same weight as everything else.
     */
    @Composable
    fun Pose(
        tint: Color,
        modifier: Modifier = Modifier,
        contentDescription: String? = null,
    ) {
        IconCanvas(tint, modifier, contentDescription) { m ->
            strokePath(
                path = Path().apply {
                    addOval(
                        Rect(
                            m.at(12f, 7f).x - m.len(3.5f),
                            m.at(12f, 7f).y - m.len(3.5f),
                            m.at(12f, 7f).x + m.len(3.5f),
                            m.at(12f, 7f).y + m.len(3.5f),
                        ),
                    )
                },
                tint = tint,
                strokePx = m.stroke,
            )
            strokePath(
                path = Path().apply {
                    moveTo(m.at(4.5f, 21f).x, m.at(4.5f, 21f).y)
                    cubicTo(
                        m.at(4.5f, 16.5f).x, m.at(4.5f, 16.5f).y,
                        m.at(7.5f, 13.5f).x, m.at(7.5f, 13.5f).y,
                        m.at(12f, 13.5f).x, m.at(12f, 13.5f).y,
                    )
                    cubicTo(
                        m.at(16.5f, 13.5f).x, m.at(16.5f, 13.5f).y,
                        m.at(19.5f, 16.5f).x, m.at(19.5f, 16.5f).y,
                        m.at(19.5f, 21f).x, m.at(19.5f, 21f).y,
                    )
                },
                tint = tint,
                strokePx = m.stroke,
            )
        }
    }

    /**
     * Chevron: the small "this changes something" mark beside the aspect and lens controls.
     *
     * ## WHY it is not drawn on the 24 dp box
     *
     * It is not a control. It is an ornament inside a control that already contains a 24 dp glyph and
     * a text label, so drawing it at 24 dp would make the top bar 24 dp wider per chevron for a mark
     * that means "there is more". It is therefore drawn on its own
     * [SightlineTokens.ChevronWidthDp] box at the set's one stroke weight - the same weight, a
     * smaller box - which is the rule the spec states as "never scale a 24 dp path up to 48 dp":
     * here it is the reverse, and the stroke stays 1.75 dp either way.
     */
    @Composable
    fun Chevron(
        tint: Color,
        modifier: Modifier = Modifier,
        contentDescription: String? = null,
    ) {
        val width = SightlineTokens.ChevronWidthDp
        val strokePx = with(LocalDensity.current) { SightlineTokens.IconStrokeDp.dp.toPx() }
        val accessibility = if (contentDescription == null) {
            Modifier.clearAndSetSemantics { }
        } else {
            Modifier.semantics { this.contentDescription = contentDescription }
        }
        Canvas(
            modifier = modifier
                .size(width.dp)
                .then(accessibility),
        ) {
            val unit = size.minDimension / width
            val path = Path().apply {
                moveTo(2f * unit, 3.5f * unit)
                lineTo(5f * unit, 6.5f * unit)
                lineTo(8f * unit, 3.5f * unit)
            }
            drawPath(
                path = path,
                color = tint,
                style = Stroke(
                    width = strokePx,
                    cap = StrokeCap.Round,
                    join = StrokeJoin.Round,
                ),
            )
        }
    }
}

// ---- Drawing support ---------------------------------------------------------------------

private const val QUARTER_TURN = 1.5707964f
private const val DEGREES_TO_RADIANS = 0.017453292f

/**
 * The coordinate space of one icon: a 24 unit box scaled to the canvas, plus the stroke width in
 * pixels. All path data in this file is written in the spec's 24 dp units and mapped through
 * [at] and [len].
 */
private class IconMetrics(
    private val unit: Float,
    val stroke: Float,
) {
    /** A point in 24-unit space, in pixels. */
    fun at(x: Float, y: Float): Offset = Offset(x * unit, y * unit)

    /** A length in 24-unit space, in pixels. */
    fun len(value: Float): Float = value * unit
}

@Composable
private fun IconCanvas(
    tint: Color,
    modifier: Modifier,
    contentDescription: String?,
    drawIcon: DrawScope.(IconMetrics) -> Unit,
) {
    val strokePx = with(LocalDensity.current) { SightlineTokens.IconStrokeDp.dp.toPx() }
    val accessibility = if (contentDescription == null) {
        Modifier.clearAndSetSemantics { }
    } else {
        Modifier.semantics { this.contentDescription = contentDescription }
    }
    Canvas(
        modifier = modifier
            .size(SightlineTokens.IconBoxDp.dp)
            .then(accessibility),
    ) {
        drawIcon(IconMetrics(unit = size.minDimension / 24f, stroke = strokePx))
    }
}

private fun DrawScope.strokePath(path: Path, tint: Color, strokePx: Float) {
    drawPath(
        path = path,
        color = tint,
        style = Stroke(width = strokePx, cap = StrokeCap.Round, join = StrokeJoin.Round),
    )
}

/** The flash bolt, in 24-unit space. */
private fun boltPath(m: IconMetrics): Path = Path().apply {
    moveTo(m.at(13f, 2f).x, m.at(13f, 2f).y)
    lineTo(m.at(6.5f, 13f).x, m.at(6.5f, 13f).y)
    lineTo(m.at(11f, 13f).x, m.at(11f, 13f).y)
    lineTo(m.at(10f, 22f).x, m.at(10f, 22f).y)
    lineTo(m.at(17.5f, 11f).x, m.at(17.5f, 11f).y)
    lineTo(m.at(13f, 11f).x, m.at(13f, 11f).y)
    close()
}

/**
 * A rounded rectangle built from four arcs, so the corners are true quarter circles of
 * [radiusPx] and never sharper than the 2 dp the set allows.
 */
private fun roundedRectPath(
    left: Float,
    top: Float,
    right: Float,
    bottom: Float,
    radiusPx: Float,
): Path {
    val r = radiusPx.coerceAtMost((right - left) / 2f).coerceAtMost((bottom - top) / 2f)
    return Path().apply {
        moveTo(left + r, top)
        lineTo(right - r, top)
        arcTo(Rect(right - 2f * r, top, right, top + 2f * r), 270f, 90f, false)
        lineTo(right, bottom - r)
        arcTo(Rect(right - 2f * r, bottom - 2f * r, right, bottom), 0f, 90f, false)
        lineTo(left + r, bottom)
        arcTo(Rect(left, bottom - 2f * r, left + 2f * r, bottom), 90f, 90f, false)
        lineTo(left, top + r)
        arcTo(Rect(left, top, left + 2f * r, top + 2f * r), 180f, 90f, false)
        close()
    }
}

/** Two strokes meeting at [tip], opening back along `-direction`. */
private fun arrowHead(tip: Offset, directionRad: Float, lengthPx: Float): Path {
    val spread = 0.62f
    val backX = -cos(directionRad) * lengthPx
    val backY = -sin(directionRad) * lengthPx
    val cosSpread = cos(spread)
    val sinSpread = sin(spread)
    val firstX = tip.x + backX * cosSpread - backY * sinSpread
    val firstY = tip.y + backX * sinSpread + backY * cosSpread
    val secondX = tip.x + backX * cosSpread + backY * sinSpread
    val secondY = tip.y - backX * sinSpread + backY * cosSpread
    return Path().apply {
        moveTo(firstX, firstY)
        lineTo(tip.x, tip.y)
        lineTo(secondX, secondY)
    }
}

/** A point on a circle, with 0 degrees at three o'clock and angles increasing clockwise. */
private fun onCircle(centre: Offset, radius: Float, degrees: Float): Offset {
    val radians = degreesToRadians(degrees)
    return Offset(centre.x + cos(radians) * radius, centre.y + sin(radians) * radius)
}

private fun degreesToRadians(degrees: Float): Float = degrees * DEGREES_TO_RADIANS
