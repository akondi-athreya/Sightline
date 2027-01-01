package app.sightline.feature_camera

import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.Constraints

/** Lays this out upright for someone holding the phone turned clockwise by [turns] quarters. */
internal fun Modifier.turnedFor(turns: Int): Modifier = if (turns == 0) this else layout { measurable, outer ->
    val lying = turns % 2 != 0
    val inner = if (lying) Constraints(outer.minHeight, outer.maxHeight, outer.minWidth, outer.maxWidth) else outer
    val placed = measurable.measure(inner)
    val width = if (lying) placed.height else placed.width
    val height = if (lying) placed.width else placed.height
    layout(width, height) {
        placed.placeWithLayer((width - placed.width) / 2, (height - placed.height) / 2) { rotationZ = -90f * turns }
    }
}
