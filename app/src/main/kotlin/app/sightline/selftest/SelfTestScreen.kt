package app.sightline.selftest

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.ContextWrapper
import androidx.camera.view.PreviewView
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.LifecycleOwner
import app.sightline.trace.Trace
import app.sightline.trace.TraceExport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/** Green for a check that proved its feature works. */
private val PassColor = Color(0xFF2E7D32)

/** Red for a check that reached a verdict and the verdict was no. */
private val FailColor = Color(0xFFC62828)

/** Grey for a check that could not reach a verdict, which is not the same as a failure. */
private val SkipColor = Color(0xFF6D6D6D)

/** One device pixel, in dp, so the preview surface exists without being visible. */
private val PreviewSurfaceSize = 1.dp

/** The chip's label. Deliberately plain: this is a diagnostic, not a feature. */
private const val ENTRY_LABEL = "Self-test"

/** The session-report chip's label, drawn beside the self-test chip in debug builds. */
private const val SESSION_ENTRY_LABEL = "Send report"

/**
 * What the user is told after tapping "Save session report".
 *
 * Phrased as an instruction, not a status: the point of the button is that the file leaves the
 * phone, and a user who is told "report written" will not necessarily send it.
 */
private const val SHARE_HINT =
    "A file with this phone's details, the last self-test and everything the app did this " +
        "session is ready. Pick WhatsApp or your mail app in the next screen to send it."

/** The content description for the chip, so a screen reader says what it opens. */
private const val ENTRY_DESCRIPTION = "Open the on-device self-test"

/**
 * The self-test screen: one row per check, a Run button, and a copyable summary.
 *
 * ## Why it looks like a list and nothing else
 *
 * The person running this is not a developer. He installs the APK, taps once, and sends back what
 * he sees. Every affordance that is not "run it" or "copy the result" is a way for the run to go
 * wrong, so there are two buttons and a list of rows whose state is spelled out in words as well as
 * colour.
 *
 * ## Why the camera preview is one pixel
 *
 * [SelfTest] binds a `PreviewView` because CameraX's bind requires a surface provider, but the
 * preview is not what is being tested - the analysis pipeline is. A one-pixel preview in the
 * hierarchy is enough for the bind and leaves the screen to the rows.
 *
 * ## What the user is told before they start
 *
 * A run takes the camera for its duration and leaves one photo in the gallery, because
 * `capture_writes` presses the real shutter. Both are stated on screen rather than discovered.
 *
 * @param onClose leaves the screen. The caller owns navigation.
 * @param modifier applied to the root column.
 */
@Composable
fun SelfTestScreen(
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val lifecycleOwner = remember(context) { findLifecycleOwner(context) }
    val previewHolder = remember { PreviewViewHolder() }
    val scope = rememberCoroutineScope()

    var results by remember { mutableStateOf<List<SelfTestCheckResult>>(emptyList()) }
    var running by remember { mutableStateOf(false) }
    var sharing by remember { mutableStateOf(false) }
    var summary by remember { mutableStateOf("") }
    var message by remember { mutableStateOf<String?>(null) }

    val startRun: () -> Unit = {
        val preview = previewHolder.view
        val owner = lifecycleOwner
        if (preview == null || owner == null) {
            message = "The camera surface is not ready yet. Close this screen and open it again."
        } else {
            results = emptyList()
            summary = ""
            message = null
            running = true
            scope.launch {
                // The callback runs on the runner's background dispatcher; the hop back to the
                // composition's scope is what keeps every state write on the main thread.
                val runner = SelfTestRunner(
                    context = context,
                    previewView = preview,
                    lifecycleOwner = owner,
                    onCheckFinished = { result -> scope.launch { results = results + result } },
                )
                try {
                    val run = runner.runAndWrite()
                    summary = runner.reportText(run)
                    message = runner.reportFile?.name?.let { "Report written: $it" }
                        ?: "The run finished but no report file could be written."
                } catch (cancellation: CancellationException) {
                    throw cancellation
                } catch (error: Throwable) {
                    Trace.error(Trace.AREA_SELFTEST, "run.failed", error)
                    message = "The run could not finish: " + error.javaClass.simpleName
                } finally {
                    running = false
                }
            }
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 12.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Button(onClick = startRun, enabled = !running) {
                Text(if (running) "Running..." else "Run self-test")
            }
            Spacer(Modifier.width(12.dp))
            // The one-tap export. Deliberately next to the run button and not behind a menu: the
            // person using this is being talked through it over the phone, and "tap the second
            // button, then pick WhatsApp" is a sentence that survives being read aloud.
            Button(
                onClick = {
                    sharing = true
                    scope.launch {
                        val shared = TraceExport.share(
                            context = context,
                            selfTestText = SelfTestSession.text(),
                        )
                        message = if (shared) {
                            SHARE_HINT
                        } else {
                            "The report could not be shared. Try again, or use Copy summary."
                        }
                        sharing = false
                    }
                },
                enabled = !sharing,
            ) {
                Text(if (sharing) "Preparing..." else "Save session report")
            }
            Spacer(Modifier.width(12.dp))
            TextButton(onClick = onClose) {
                Text("Back")
            }
        }

        Spacer(Modifier.height(8.dp))
        Text(
            text = "Runs every feature on this phone and writes a report you can send back. " +
                "It takes the camera while it runs, and it saves one test photo to the gallery.",
            style = MaterialTheme.typography.bodySmall,
        )
        Spacer(Modifier.height(4.dp))
        Text(
            text = "Save session report sends what the app did since it was opened, with the " +
                "phone's details and the last self-test if one has run. Nothing else is included.",
            style = MaterialTheme.typography.bodySmall,
        )

        // The surface the camera binds to. Invisible on purpose; see the KDoc above.
        AndroidView(
            factory = { viewContext ->
                PreviewView(viewContext).also { view -> previewHolder.view = view }
            },
            modifier = Modifier.size(PreviewSurfaceSize),
        )

        message?.let { text ->
            Spacer(Modifier.height(8.dp))
            Text(text = text, style = MaterialTheme.typography.bodySmall)
        }

        Spacer(Modifier.height(12.dp))
        if (results.isEmpty() && !running) {
            Text(
                text = "No checks have run yet.",
                style = MaterialTheme.typography.bodyMedium,
            )
        }
        for (result in results) {
            CheckRow(result)
        }

        if (summary.isNotEmpty()) {
            Spacer(Modifier.height(16.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Button(
                    onClick = {
                        copyToClipboard(context, summary)
                        message = "Summary copied."
                    },
                ) {
                    Text("Copy summary")
                }
            }
            Spacer(Modifier.height(8.dp))
            SelectionContainer {
                Text(
                    text = summary,
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                )
            }
        }
        Spacer(Modifier.height(24.dp))
    }
}

/**
 * The debug-build affordance that opens the self-test.
 *
 * WHY a chip in the activity rather than a long-press on a version label or a button on the probe
 * screen: the app shell has no version label to long-press, and the probe screen is outside the
 * files this change is allowed to touch. The activity is allowed, so the entry point lives there,
 * is gated on `BuildConfig.DEBUG` at its call site, and is one tap - which is the whole requirement
 * for a person who installs APKs and reports what he sees.
 *
 * @param onOpen opens the screen.
 * @param modifier applied to the chip.
 */
@Composable
fun SelfTestEntryPoint(
    onOpen: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(percent = 50))
            .background(Color.Black.copy(alpha = 0.45f))
            .clickable {
                Trace.info(Trace.AREA_UI, "tap.selftest-entry")
                onOpen()
            }
            .padding(horizontal = 14.dp, vertical = 10.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = ENTRY_LABEL,
            style = MaterialTheme.typography.labelSmall,
            color = Color.White.copy(alpha = 0.9f),
        )
    }
}

/**
 * The debug-build chip that exports the session report from the camera screen.
 *
 * WHY it exists beside the self-test chip: the case this serves is "the camera did something wrong
 * just now", and making the user leave the camera for the self-test screen to send the report is
 * one more step in a flow that already asks a non-technical person to do something unusual. It is
 * the same call the screen's own button makes, so the two cannot disagree.
 *
 * @param onShare invoked on tap. The caller owns the coroutine and the feedback.
 * @param modifier applied to the chip.
 */
@Composable
fun SessionReportEntryPoint(
    onShare: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(percent = 50))
            .background(Color.Black.copy(alpha = 0.45f))
            .clickable(onClick = onShare)
            .padding(horizontal = 14.dp, vertical = 10.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = SESSION_ENTRY_LABEL,
            style = MaterialTheme.typography.labelSmall,
            color = Color.White.copy(alpha = 0.9f),
        )
    }
}

/**
 * One row: state, id, reason, duration.
 *
 * The state is written as a word as well as coloured, because the person reading this may not
 * distinguish red from green and because the report he copies says `FAIL`, not "red".
 */
@Composable
private fun CheckRow(result: SelfTestCheckResult) {
    val color = when (result.state) {
        SelfTestState.PASS -> PassColor
        SelfTestState.FAIL -> FailColor
        SelfTestState.SKIP -> SkipColor
    }
    Column(modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = result.state.name,
                style = MaterialTheme.typography.labelMedium,
                color = color,
                modifier = Modifier.width(52.dp),
            )
            Text(
                text = result.id,
                style = MaterialTheme.typography.bodyMedium,
                fontFamily = FontFamily.Monospace,
            )
            Spacer(Modifier.width(8.dp))
            Text(
                text = result.durationMs.toString() + " ms",
                style = MaterialTheme.typography.labelSmall,
                color = SkipColor,
            )
        }
        Text(
            text = if (result.informational) result.reason + " (informational)" else result.reason,
            style = MaterialTheme.typography.bodySmall,
            color = SkipColor,
            modifier = Modifier.padding(start = 52.dp),
        )
    }
}

/**
 * Copies [text] to the system clipboard.
 *
 * A clipboard that refuses is not worth a crash on a diagnostic screen: the text is still selectable
 * above the button, so the copy is a convenience and its failure is silent by design.
 */
private fun copyToClipboard(context: Context, text: String) {
    val clipboard = context.getSystemService(ClipboardManager::class.java) ?: return
    clipboard.setPrimaryClip(ClipData.newPlainText("Sightline self-test", text))
}

/**
 * Finds the nearest [LifecycleOwner] in a context's wrapper chain.
 *
 * WHY not `LocalLifecycleOwner`: the compose-ui accessor of that name is deprecated in favour of a
 * lifecycle-compose one, and which of the two exists depends on the Compose version this module
 * resolves. Walking the context chain to the activity is version-independent, and an activity is
 * always a `LifecycleOwner`.
 */
private fun findLifecycleOwner(context: Context): LifecycleOwner? {
    var current: Context? = context
    while (current != null) {
        if (current is LifecycleOwner) return current
        current = (current as? ContextWrapper)?.baseContext
    }
    return null
}

/**
 * Holds the one-pixel [PreviewView] the factory creates.
 *
 * A plain holder rather than a `MutableState`: the view is created once, is never read by a
 * composable, and making it state would schedule a recomposition for a value nothing draws.
 */
private class PreviewViewHolder {
    var view: PreviewView? = null
}
