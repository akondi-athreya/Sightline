package app.sightline.core_ui.hand

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.sightline.core_ui.R

/** The hand-drawn look: one marker pen, one handwriting, three colours. */
object Hand {
    val Yellow = Color(0xFFFFD60A)
    val White = Color.White
    val Grey = Color(0xFFB4B4B4)
    val Night = Color(0xFF111111)

    /** Covered By Your Grace, by Kimberly Geswein (SIL Open Font License, in the app's assets). */
    val Font = FontFamily(Font(R.font.covered_by_your_grace))

    /** Keeps white words readable on a white wall. */
    internal val Halo = Shadow(Color.Black.copy(alpha = 0.55f), Offset(0f, 2f), 10f)
}

/**
 * Handwritten text that is [size] tall when it fits and smaller when it doesn't, so a long word or
 * a phone set to huge letters never cuts it off. [size] grows with the phone's text size, up to
 * [maxGrowth] times.
 */
@Composable
fun HandText(
    text: String,
    size: Dp,
    modifier: Modifier = Modifier,
    color: Color = Hand.White,
    maxLines: Int = 1,
    align: TextAlign = TextAlign.Start,
    maxGrowth: Float = 1.3f,
) {
    val density = LocalDensity.current
    val wanted = with(density) { (size * density.fontScale.coerceIn(1f, maxGrowth)).toSp() }
    val least = with(density) { 15.dp.toSp() }
    BasicText(
        text = text,
        modifier = modifier,
        style = TextStyle(color = color, fontFamily = Hand.Font, shadow = Hand.Halo, textAlign = align),
        maxLines = maxLines,
        autoSize = TextAutoSize.StepBased(
            minFontSize = if (least < wanted) least else wanted,
            maxFontSize = wanted,
        ),
    )
}

/** A handwritten word that can be pressed; the touch area is never smaller than a fingertip. */
@Composable
fun HandButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    size: Dp = 32.dp,
    color: Color = Hand.White,
    align: Alignment = Alignment.CenterStart,
) {
    Box(
        modifier = modifier
            .clickable(role = Role.Button, onClick = onClick)
            .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp),
        contentAlignment = align,
    ) {
        HandText(
            text = text,
            size = size,
            color = color,
            align = if (align == Alignment.Center) TextAlign.Center else TextAlign.Start,
        )
    }
}
