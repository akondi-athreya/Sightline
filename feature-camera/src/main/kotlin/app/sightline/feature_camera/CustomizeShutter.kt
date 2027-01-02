package app.sightline.feature_camera

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.dp
import app.sightline.core_ui.hand.Hand
import app.sightline.core_ui.hand.HandButton
import app.sightline.core_ui.hand.HandText

/** The three things a shutter does, as little plays for the preview. */
internal enum class ShutterPlay(val label: String, private val seconds: Float, private vararg val moments: Pair<Float, (ShutterMotion) -> Unit>) {
    CLICK("Click", 2.1f, 0.3f to { it.press(true) }, 0.4f to { it.press(false); it.snap() }),
    SEVERAL("Find several", 5f, 0.2f to { it.look(true) }, 2.6f to { it.found(3) }, 4.6f to { it.found(0) }),
    AUTO("Auto", 4.4f, 0.2f to { it.aimAt(0f, 0.8f, -0.5f) }, 2.9f to { it.snap(auto = true) }, 3.7f to { it.noAim() });

    /** Plays what lies between [before] and [now], in seconds from the start. False when it is over. */
    fun play(motion: ShutterMotion, before: Float, now: Float): Boolean {
        for ((at, what) in moments) if (at > before && at <= now) what(motion)
        if (this == AUTO && now > 0.5f && now < 2.9f) {
            val q = ShutterArt.ease((now - 0.5f) / 2.2f)
            motion.aimAt(q, 0.8f * (1 - q), -0.5f * (1 - q))
        }
        return now < seconds
    }
}

/** Choose how the big button looks, and see it work before choosing. */
@Composable
internal fun CustomizeShutter(chosen: ShutterStyle, onChoose: (ShutterStyle) -> Unit, onBack: () -> Unit, modifier: Modifier = Modifier) {
    BackHandler(onBack = onBack)
    val big = remember { ShutterMotion() }
    val small = remember { ShutterStyle.entries.map { ShutterMotion(ShutterState.REST_T + it.ordinal * 3) } }
    var play by remember { mutableStateOf(ShutterPlay.CLICK) }
    var round by remember { mutableIntStateOf(0) }

    fun start(what: ShutterPlay) {
        play = what
        round++
    }
    LaunchedEffect(round) {
        big.rest()
        var start = withFrameNanos { it }
        var before = 0f
        while (true) {
            val now = (withFrameNanos { it } - start) / 1e9f
            val goesOn = play.play(big, before, now)
            before = now
            if (!goesOn) {
                play = ShutterPlay.entries[(play.ordinal + 1) % ShutterPlay.entries.size]
                big.rest()
                start = withFrameNanos { it }
                before = 0f
            }
        }
    }

    BoxWithConstraints(
        modifier.fillMaxSize().background(Hand.Night).testTag(SightlineTestTags.SHUTTER_STYLES)
            // Nothing falls through to the camera below.
            .clickable(remember { MutableInteractionSource() }, null, enabled = false) { }
            .systemBarsPadding(),
    ) {
        // All four looks are in sight on a low screen too.
        val low = maxHeight < 700.dp
        val words = if (low) 26.dp else 30.dp
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(bottom = 16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            HandButton("Back", onBack, Modifier.align(Alignment.Start).padding(start = 12.dp), size = 30.dp)
            HandText("Customize shutter", if (low) 36.dp else 44.dp, Modifier.align(Alignment.Start).padding(horizontal = 24.dp))
            ShutterPicture(chosen, big, Modifier.padding(top = if (low) 4.dp else 12.dp).size(if (low) 96.dp else 184.dp).clearAndSetSemantics { })
            Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp)) {
                for (one in ShutterPlay.entries) HandButton(
                    one.label,
                    { start(one) },
                    Modifier.weight(if (one == ShutterPlay.SEVERAL) 1.25f else 1f).heightIn(min = 48.dp),
                    size = 30.dp,
                    color = if (one == play) Hand.Yellow else Hand.Grey,
                    align = Alignment.Center,
                )
            }
            Column(Modifier.fillMaxWidth().padding(horizontal = 24.dp).selectableGroup(), verticalArrangement = Arrangement.spacedBy(if (low) 6.dp else 14.dp)) {
                for (pair in ShutterStyle.entries.chunked(2)) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    for (style in pair) Column(
                        Modifier.weight(1f).selectable(style == chosen, role = Role.RadioButton) {
                            onChoose(style)
                            start(ShutterPlay.CLICK)
                        },
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        ShutterPicture(style, small[style.ordinal], Modifier.size(if (low) 72.dp else 128.dp).clearAndSetSemantics { })
                        HandText(style.label, words, Modifier.padding(top = if (low) 2.dp else 8.dp), color = if (style == chosen) Hand.Yellow else Hand.White)
                    }
                }
            }
        }
    }
}
