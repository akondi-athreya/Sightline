package app.sightline.feature_develop.curve

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.sightline.core_ui.theme.MinTouchTarget
import app.sightline.core_ui.theme.SightlineColors
import app.sightline.core_ui.theme.Space
import app.sightline.edit.recipe.CurvePoint
import app.sightline.feature_develop.DevelopState
import app.sightline.feature_develop.RecipeChange

/** Radius the control points are drawn at. Deliberately smaller than the touch target. */
private val PointRadius: Dp = 4.dp

/**
 * Touch radius for grabbing a point: half of [MinTouchTarget].
 *
 * The points are drawn at 4.dp because a bigger dot hides the curve it sits on,
 * but a 4.dp finger target is unusable. The hit test therefore runs against this
 * radius while the ink stays small - the standard way to keep a precise-looking
 * control usable at 48.dp without drawing a 48.dp blob.
 */
private val PointTouchRadius: Dp = MinTouchTarget / 2

/** Number of segments the preview curve is drawn with. */
private const val CurveSamples: Int = 128

/** Grid lines per axis, i.e. quarters. */
private const val GridDivisions: Int = 4

/**
 * The tone-curve editor for one of the four curves.
 *
 * The composable owns only two pieces of local state: which channel is shown and
 * which point is being dragged. The curve itself lives in the recipe, so the
 * canvas is a view of [DevelopState.recipe] and every edit goes through a
 * [CurveChange] - which means the editor gets undo for free and cannot drift out
 * of sync with the render side.
 *
 * Gestures map onto [DevelopState]'s gesture bracket as follows:
 * - a drag begins with `beginGesture()` on the first frame that grabs a point and
 *   ends with `commitGesture()`, so one drag is exactly one undo entry no matter
 *   how many hundreds of pointer events it produced;
 * - a tap-to-add and a long-press-to-remove are single atomic changes, so they
 *   bracket their own one-change gesture.
 *
 * Point x is fixed while dragging. That is a design choice, not a limitation:
 * [CurveMath.movePoint] only moves y, which keeps the point list sorted, keeps the
 * curve a function of x, and makes it impossible for a fast horizontal fling to
 * reorder the points underneath the user's finger.
 */
@Composable
fun CurveEditor(
    state: DevelopState,
    modifier: Modifier = Modifier,
) {
    var channel by remember { mutableStateOf(CurveChannel.Rgb) }
    var activeIndex by remember { mutableStateOf(-1) }

    val curves = state.recipe.color.curves
    val points = curves.pointsFor(channel)

    // The pointer handlers are keyed on the channel only, so they survive the
    // recomposition that every applied change causes. They read the point list
    // through rememberUpdatedState to avoid a stale capture mid-drag.
    val latestPoints = rememberUpdatedState(points)

    Column(modifier = modifier.fillMaxWidth()) {
        ChannelSelector(
            selected = channel,
            onSelect = { selected ->
                channel = selected
                activeIndex = -1
            },
        )

        Spacer(modifier = Modifier.height(Space.md))

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(1f)
                .clip(RoundedCornerShape(Space.sm))
                .background(SightlineColors.SurfaceHigh)
                .border(
                    width = 1.dp,
                    color = SightlineColors.Hairline,
                    shape = RoundedCornerShape(Space.sm),
                )
                .semantics {
                    contentDescription =
                        "${channel.description}, ${points.size} control points"
                }
                .pointerInput(channel) {
                    detectDragGestures(
                        onDragStart = { offset ->
                            val width = size.width.toFloat()
                            val height = size.height.toFloat()
                            val index = nearestPointIndex(
                                points = latestPoints.value,
                                position = offset,
                                width = width,
                                height = height,
                                touchRadius = PointTouchRadius.toPx(),
                            )
                            if (index >= 0) {
                                activeIndex = index
                                state.beginGesture()
                            }
                        },
                        onDrag = { change, _ ->
                            val index = activeIndex
                            if (index >= 0) {
                                change.consume()
                                val y = valueAt(change.position.y, size.height.toFloat())
                                val moved = CurveMath.movePoint(latestPoints.value, index, y)
                                state.apply(CurveChange(channel, moved, index))
                            }
                        },
                        onDragEnd = {
                            if (activeIndex >= 0) {
                                state.commitGesture()
                                activeIndex = -1
                            }
                        },
                        onDragCancel = {
                            if (activeIndex >= 0) {
                                state.commitGesture()
                                activeIndex = -1
                            }
                        },
                    )
                }
                .pointerInput(channel) {
                    detectTapGestures(
                        onTap = { offset ->
                            val width = size.width.toFloat()
                            val height = size.height.toFloat()
                            val current = latestPoints.value
                            val onExistingPoint = nearestPointIndex(
                                points = current,
                                position = offset,
                                width = width,
                                height = height,
                                touchRadius = PointTouchRadius.toPx(),
                            ) >= 0
                            if (!onExistingPoint) {
                                val x = normalizedAt(offset.x, width)
                                val y = 1f - normalizedAt(offset.y, height)
                                val added = CurveMath.addPoint(current, x, y)
                                if (added.size != current.size) {
                                    state.beginGesture()
                                    state.apply(CurveChange(channel, added))
                                    state.commitGesture()
                                }
                            }
                        },
                        onLongPress = { offset ->
                            val current = latestPoints.value
                            val index = nearestPointIndex(
                                points = current,
                                position = offset,
                                width = size.width.toFloat(),
                                height = size.height.toFloat(),
                                touchRadius = PointTouchRadius.toPx(),
                            )
                            if (index >= 0) {
                                val removed = CurveMath.removePoint(current, index)
                                if (removed.size != current.size) {
                                    state.beginGesture()
                                    state.apply(CurveChange(channel, removed))
                                    state.commitGesture()
                                }
                            }
                        },
                    )
                },
        ) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                drawGrid()
                drawCurve(points)
                drawControlPoints(points, activeIndex)
            }
        }

        Spacer(modifier = Modifier.height(Space.sm))

        Text(
            text = "Tap to add a point, drag to reshape, long-press a point to remove it.",
            color = SightlineColors.TextSecondary,
            style = MaterialTheme.typography.bodySmall,
        )
    }
}

/** RGB / R / G / B picker. Each tab is a full touch target tall. */
@Composable
private fun ChannelSelector(
    selected: CurveChannel,
    onSelect: (CurveChannel) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(Space.xs),
    ) {
        for (channel in CurveChannel.entries) {
            val isSelected = channel == selected
            Box(
                modifier = Modifier
                    .height(MinTouchTarget)
                    .weight(1f)
                    .clip(RoundedCornerShape(Space.xs))
                    .background(
                        if (isSelected) SightlineColors.SurfaceHigh else SightlineColors.Surface,
                    )
                    .border(
                        width = 1.dp,
                        color = if (isSelected) SightlineColors.Amber else SightlineColors.Hairline,
                        shape = RoundedCornerShape(Space.xs),
                    )
                    .selectable(
                        selected = isSelected,
                        role = Role.Tab,
                        onClick = { onSelect(channel) },
                    )
                    .semantics { contentDescription = channel.description },
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = channel.label,
                    color = if (isSelected) SightlineColors.TextPrimary else SightlineColors.TextSecondary,
                    style = MaterialTheme.typography.labelMedium,
                )
            }
        }
    }
}

/** Quarters plus the identity diagonal, as a reference for where the curve started. */
private fun DrawScope.drawGrid() {
    val strokeWidth = 1.dp.toPx()
    for (division in 1 until GridDivisions) {
        val fraction = division.toFloat() / GridDivisions
        val x = size.width * fraction
        val y = size.height * fraction
        drawLine(
            color = SightlineColors.Hairline,
            start = Offset(x, 0f),
            end = Offset(x, size.height),
            strokeWidth = strokeWidth,
        )
        drawLine(
            color = SightlineColors.Hairline,
            start = Offset(0f, y),
            end = Offset(size.width, y),
            strokeWidth = strokeWidth,
        )
    }
    drawLine(
        color = SightlineColors.Hairline,
        start = Offset(0f, size.height),
        end = Offset(size.width, 0f),
        strokeWidth = strokeWidth,
    )
}

/**
 * The curve itself, drawn from [CurveMath.sample].
 *
 * Sampling rather than drawing a spline through the control points is what makes
 * the preview and the export identical: the pixels come from the same function
 * the render side calls, so a curve that would clip cannot look smooth here and
 * blow out there.
 */
private fun DrawScope.drawCurve(points: List<CurvePoint>) {
    if (points.isEmpty()) return
    val path = Path()
    for (index in 0..CurveSamples) {
        val t = index.toFloat() / CurveSamples
        val value = CurveMath.sample(points, t)
        val x = t * size.width
        val y = (1f - value) * size.height
        if (index == 0) path.moveTo(x, y) else path.lineTo(x, y)
    }
    drawPath(
        path = path,
        color = SightlineColors.Amber,
        style = Stroke(width = 2.dp.toPx()),
    )
}

/** The control points. The one being dragged is drawn slightly larger. */
private fun DrawScope.drawControlPoints(points: List<CurvePoint>, activeIndex: Int) {
    val outline = 1.dp.toPx()
    for (index in points.indices) {
        val point = points[index]
        val center = Offset(
            x = point.x * size.width,
            y = (1f - point.y) * size.height,
        )
        val radius = if (index == activeIndex) {
            PointRadius.toPx() * 1.5f
        } else {
            PointRadius.toPx()
        }
        drawCircle(
            color = SightlineColors.Paper,
            radius = radius,
            center = center,
        )
        drawCircle(
            color = SightlineColors.Ink,
            radius = radius,
            center = center,
            style = Stroke(width = outline),
        )
    }
}

/**
 * Index of the point nearest [position], or -1 if nothing is within [touchRadius].
 *
 * Nearest rather than first-within-range: two points can be closer together than
 * the touch radius, and the user means the one under their fingertip.
 */
private fun nearestPointIndex(
    points: List<CurvePoint>,
    position: Offset,
    width: Float,
    height: Float,
    touchRadius: Float,
): Int {
    if (width <= 0f || height <= 0f) return -1
    var best = -1
    var bestDistance = touchRadius * touchRadius
    for (index in points.indices) {
        val point = points[index]
        val dx = point.x * width - position.x
        val dy = (1f - point.y) * height - position.y
        val distance = dx * dx + dy * dy
        if (distance <= bestDistance) {
            bestDistance = distance
            best = index
        }
    }
    return best
}

/** Converts a pixel coordinate on one axis to 0..1, tolerating a zero-sized canvas. */
private fun normalizedAt(pixels: Float, extent: Float): Float {
    if (extent <= 0f) return 0f
    return (pixels / extent).coerceIn(0f, 1f)
}

/** Converts a pixel y to a curve value, remembering that the canvas y axis is inverted. */
private fun valueAt(pixels: Float, height: Float): Float = 1f - normalizedAt(pixels, height)
