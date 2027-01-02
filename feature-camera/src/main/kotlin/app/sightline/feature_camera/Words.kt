package app.sightline.feature_camera

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.sightline.coach.loop.Cue
import app.sightline.core_ui.hand.HandText
import app.sightline.core_ui.hand.Marker.arrow

internal fun Cue.words(): String = when (this) {
    Cue.NONE -> ""
    Cue.LEFT -> "Go left"
    Cue.RIGHT -> "Go right"
    Cue.UP -> "Go up"
    Cue.DOWN -> "Go down"
    Cue.NEARLY -> "Nearly"
    Cue.HOLD -> "Hold it"
    Cue.GOT_IT -> "Got it!"
    Cue.TRY_ELSEWHERE -> "Try another spot"
    Cue.TOO_DARK -> "Too dark here"
    Cue.TRY_AGAIN -> "Oops, try again"
    Cue.TOO_HOT -> "Cooling down"
    Cue.MOVE_ON -> "Next spot?"
    Cue.CLOSER -> "Step closer"
    Cue.GOOD -> "Good to shoot"
    Cue.PERFECT -> "Perfect"
    Cue.FIND_AGAIN -> "Point at it again"
}

private val AROUND = listOf(Cue.RIGHT, Cue.DOWN, Cue.LEFT, Cue.UP)

/** The same direction on the screen, named by someone holding the phone turned clockwise by [turns] quarters. */
internal fun Cue.heldAt(turns: Int): Cue {
    val at = AROUND.indexOf(this)
    return if (at < 0) this else AROUND[Math.floorMod(at + turns, 4)]
}

/** Clockwise degrees from pointing right, or null for words that aren't a direction. */
internal fun Cue.arrowDegrees(): Float? = when (this) {
    Cue.RIGHT -> 0f
    Cue.DOWN -> 90f
    Cue.LEFT -> 180f
    Cue.UP -> 270f
    else -> null
}

/** The one big word, with an arrow when it is a direction. Read aloud by a screen reader. */
@Composable
internal fun CueWords(cue: Cue, modifier: Modifier = Modifier, size: Dp = 80.dp) {
    val words = cue.words()
    if (words.isEmpty()) return
    Row(
        modifier = modifier
            .testTag(SightlineTestTags.WORDS)
            .clearAndSetSemantics {
                liveRegion = LiveRegionMode.Polite
                contentDescription = words
            },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        HandText(words, size, Modifier.weight(1f, fill = false), maxGrowth = 1f)
        val degrees = cue.arrowDegrees()
        if (degrees != null) Canvas(Modifier.size(size * 0.9f)) { arrow(degrees) }
    }
}
