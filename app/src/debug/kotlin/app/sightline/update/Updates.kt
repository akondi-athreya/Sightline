package app.sightline.update

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import app.sightline.BuildConfig
import app.sightline.core_ui.hand.Hand
import app.sightline.core_ui.hand.HandButton
import app.sightline.core_ui.hand.HandText
import app.sightline.core_ui.hand.MarkedButton
import app.sightline.feature_camera.MoreItem
import app.sightline.trace.Trace
import java.io.File
import java.io.IOException
import java.net.URL
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Test builds look for a newer one when they are opened, and offer to put it in. */
object Updates {
    /** Where CI puts each tested build. Null never looks; the tests use a file on the phone. */
    @Volatile
    var source: URL? = URL("https://github.com/akondi-athreya/sightline/releases/download/test-app/update.json")

    private const val LOOK_AGAIN_MS = 3 * 60 * 60_000L

    internal sealed interface Step {
        data object Offer : Step
        data object NeedsPermission : Step
        data class Loading(val part: Float) : Step
        data object Installing : Step
        data object Failed : Step
    }

    internal var found by mutableStateOf<NewVersion?>(null)
    internal var step by mutableStateOf<Step>(Step.Offer)
    private var answer by mutableStateOf<String?>(null)
    private var lastLook = 0L
    private val scope = MainScope()

    val isShowing: Boolean get() = found != null

    /** The version in the More panel; tapping it looks for a newer one. */
    fun moreItem(): MoreItem = MoreItem("Version", answer ?: BuildConfig.VERSION_NAME) { look(asked = true) }

    fun look(asked: Boolean = false) {
        val from = source ?: return
        val now = SystemClock.elapsedRealtime()
        if (found != null || (!asked && lastLook != 0L && now - lastLook < LOOK_AGAIN_MS)) return
        lastLook = now
        if (asked) answer = "Looking…"
        scope.launch {
            try {
                val newest = withContext(Dispatchers.IO) { NewVersion.ask(from) }
                Trace.info(Trace.AREA_UI, "update.looked", "newest=${newest.code} here=${BuildConfig.VERSION_CODE}")
                if (newest.code > BuildConfig.VERSION_CODE) {
                    step = Step.Offer
                    found = newest
                    answer = null
                } else if (asked) {
                    answer = "Newest"
                }
            } catch (failure: IOException) {
                // No internet is normal for a camera: only say so to someone who asked.
                Trace.warn(Trace.AREA_UI, "update.unknown", failure.toString())
                lastLook = 0L
                if (asked) answer = "No internet?"
            }
        }
    }

    private suspend fun CoroutineScope.update(activity: Activity, version: NewVersion) {
        if (!activity.packageManager.canRequestPackageInstalls()) {
            step = Step.NeedsPermission
            return
        }
        step = Step.Loading(0f)
        step = try {
            val folder = File(activity.cacheDir, "update")
            val apk = withContext(Dispatchers.IO) {
                NewVersion.load(version, folder, { isActive }) { part ->
                    val shown = (step as? Step.Loading)?.part ?: 0f
                    if (part - shown >= 0.01f) step = Step.Loading(part)
                }
            }
            step = Step.Installing
            when (val outcome = Installer.install(activity, apk, version)) {
                Installer.Outcome.Declined -> Step.Offer
                is Installer.Outcome.Failed -> {
                    Trace.warn(Trace.AREA_UI, "update.failed", outcome.why)
                    Step.Failed
                }
            }
        } catch (stopped: CancellationException) {
            throw stopped
        } catch (failure: Exception) {
            Trace.error(Trace.AREA_UI, "update.failed", failure)
            Step.Failed
        }
    }

    private fun askPermission(context: Context) = try {
        context.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + context.packageName)))
    } catch (missing: ActivityNotFoundException) {
        Trace.error(Trace.AREA_UI, "update.no-settings", missing)
        step = Step.Failed
    }

    @Composable
    fun Popup() {
        LifecycleEventEffect(Lifecycle.Event.ON_START) { look() }
        val version = found ?: return
        val activity = LocalActivity.current ?: return
        val work = rememberCoroutineScope()
        fun start() {
            if (step is Step.Loading || step == Step.Installing) return
            work.launch { update(activity, version) }
        }
        // Back from the settings page with the permission given: go on by itself.
        LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
            if (step == Step.NeedsPermission && activity.packageManager.canRequestPackageInstalls()) start()
        }
        UpdatePanel(
            version = version,
            step = step,
            onUpdate = { if (step == Step.NeedsPermission) askPermission(activity) else start() },
            onLater = { found = null },
        )
    }
}

@Composable
internal fun UpdatePanel(version: NewVersion, step: Updates.Step, onUpdate: () -> Unit, onLater: () -> Unit) {
    // Once Android is putting it in there is nothing to take back.
    val installing = step == Updates.Step.Installing
    BackHandler { if (!installing) onLater() }
    Box(
        Modifier
            .fillMaxSize()
            .background(Hand.Night.copy(alpha = 0.55f))
            .clickable(remember { MutableInteractionSource() }, null) { },
        contentAlignment = Alignment.BottomCenter,
    ) {
        Column(Modifier.fillMaxWidth().background(Hand.Night).navigationBarsPadding().padding(24.dp)) {
            Column(Modifier.weight(1f, fill = false).fillMaxWidth().verticalScroll(rememberScrollState())) {
                val (title, lines) = when (step) {
                    Updates.Step.Offer -> "New version!" to
                        listOf("Sightline ${version.name}, ${version.megabytes} MB") + version.notes.map { "- $it" }
                    Updates.Step.NeedsPermission -> "One switch first" to
                        listOf("Android wants your OK before Sightline can update itself. Turn it on, then come back. Only the first time.")
                    is Updates.Step.Loading -> "Getting it: ${(step.part * 100).toInt()}%" to
                        listOf("Keep Sightline open.")
                    Updates.Step.Installing -> "Putting it in" to
                        listOf("If Android asks, tap Install. Sightline closes by itself. Then open it again.")
                    Updates.Step.Failed -> "That didn't work" to
                        listOf("Check your internet and free space, then try again.")
                }
                HandText(title, 48.dp, maxLines = 2)
                for (line in lines) HandText(line, 28.dp, Modifier.padding(top = 8.dp), color = Hand.Grey, maxLines = 5)
            }
            val button = when (step) {
                Updates.Step.Offer -> "Update"
                Updates.Step.NeedsPermission -> "Open the switch"
                Updates.Step.Failed -> "Try again"
                else -> null
            }
            if (button != null) MarkedButton(button, onUpdate, Modifier.padding(top = 16.dp))
            if (!installing) {
                HandButton(
                    if (step is Updates.Step.Loading) "Stop" else "Later",
                    onLater,
                    Modifier.fillMaxWidth().padding(top = 8.dp),
                    size = 30.dp,
                    color = Hand.Grey,
                    align = Alignment.Center,
                )
            }
        }
    }
}
