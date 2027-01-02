package app.sightline.feature_camera

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import app.sightline.core_ui.hand.Notice

/** Shown once, before the phone asks about the camera. */
@Composable
internal fun Intro(onStart: () -> Unit, modifier: Modifier = Modifier) = Notice(
    title = "Hold still, I'll find the photo",
    lines = listOf(
        "1. Point at something and hold still.",
        "2. Move the way the word says until the yellow box is in the white corners.",
        "3. I take the photo. You do nothing.",
        "Hold the big button to find more photos in one.",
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
