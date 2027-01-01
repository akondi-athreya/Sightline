package app.sightline.feature_camera

import android.content.Context
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import app.sightline.core_ui.hand.Hand
import app.sightline.core_ui.hand.HandButton
import app.sightline.core_ui.hand.HandText
import app.sightline.core_ui.hand.Marker.markerBox

/** A whole-screen note in handwriting: one thing to say, a line or two about it, one thing to press. */
@Composable
internal fun Notice(title: String, lines: List<String>, button: String?, onButton: () -> Unit, modifier: Modifier = Modifier) {
    Box(modifier.fillMaxSize().background(Hand.Night).systemBarsPadding()) {
        Column(Modifier.fillMaxSize().padding(horizontal = 24.dp, vertical = 24.dp)) {
            // The words scroll when they are too big for the screen; the button always stays in view.
            Column(
                Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.Bottom,
            ) {
                HandText(title, 64.dp, maxLines = 2)
                Spacer(Modifier.height(16.dp))
                for (line in lines) {
                    HandText(line, 30.dp, Modifier.padding(vertical = 4.dp), color = Hand.Grey, maxLines = 4)
                }
            }
            if (button != null) {
                Spacer(Modifier.height(24.dp))
                MarkedButton(button, onButton)
            }
        }
    }
}

/** The one important button of a screen, with the marker box around it. */
@Composable
internal fun MarkedButton(text: String, onClick: () -> Unit, modifier: Modifier = Modifier) {
    Box(modifier.fillMaxWidth().height(76.dp), contentAlignment = Alignment.Center) {
        Canvas(Modifier.fillMaxSize().padding(6.dp)) { markerBox(Rect(Offset.Zero, Size(size.width, size.height))) }
        HandButton(text, onClick, Modifier.fillMaxSize().padding(10.dp), size = 38.dp, align = Alignment.Center)
    }
}

/** Shown once, before the phone asks about the camera. */
@Composable
internal fun Intro(onStart: () -> Unit, modifier: Modifier = Modifier) = Notice(
    title = "Hold still, I'll find the photo",
    lines = listOf(
        "1. Point at something and hold still.",
        "2. Move the way the word says until the yellow box is in the white corners.",
        "3. I take the photo. You do nothing.",
    ),
    button = "Let's go",
    onButton = onStart,
    modifier = modifier.testTag(SightlineTestTags.INTRO),
)

/** Remembers that the intro has been seen. */
object IntroSeen {
    private const val FILE = "sightline"
    private const val KEY = "intro-seen"

    fun get(context: Context): Boolean = context.getSharedPreferences(FILE, Context.MODE_PRIVATE).getBoolean(KEY, false)

    fun set(context: Context) = context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putBoolean(KEY, true).apply()
}
