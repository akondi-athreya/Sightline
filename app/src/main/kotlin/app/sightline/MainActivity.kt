package app.sightline

import android.content.Intent
import android.os.Bundle
import android.util.Log
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.camera.view.PreviewView
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.lifecycleScope
import app.sightline.camera.probe.CameraProbe
import app.sightline.camera.probe.toJson
import app.sightline.core_ui.theme.Components
import app.sightline.core_ui.theme.SightlineTheme
import app.sightline.core_ui.theme.Space
import app.sightline.selftest.SELF_TEST_INTENT_ACTION
import app.sightline.selftest.SELF_TEST_INTENT_EXTRA
import app.sightline.selftest.SELF_TEST_TAG
import app.sightline.selftest.SelfTestEntryPoint
import app.sightline.selftest.SelfTestSession
import app.sightline.selftest.SessionReportEntryPoint
import app.sightline.trace.Trace
import app.sightline.trace.TraceExport
import app.sightline.selftest.SelfTestRunner
import app.sightline.selftest.SelfTestScreen
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * The single activity of the app.
 *
 * Why it does almost nothing: the camera pipeline is owned by `:feature-camera`, and the choice of
 * screen is owned by [SightlineApp]. An activity that also held the binding would have to hand its
 * `LifecycleOwner` to a session and then keep the two in step across recreation, which is exactly
 * the class of bug this split avoids. Here the activity only starts the shell.
 *
 * Camera release: nothing to do in this class, on purpose. `ViewfinderScreen` stops its
 * `CameraSession` from a `DisposableEffect`, and `CameraSession` additionally tears itself down
 * from its own `ON_DESTROY` observer, so the sensor is released when this activity is destroyed
 * and a recreated activity binds a fresh session rather than inheriting a stale one. Adding a
 * second teardown here would at best be a no-op and at worst fight CameraX for the camera.
 *
 * ## The on-device self-test
 *
 * This class is the only place the self-test is reachable from, for two reasons. It is allowed to
 * change, and the shell is not: [SightlineApp] has no version label to long-press and the probe
 * screen is owned by a module this change does not touch. So the debug-build entry point is a chip
 * drawn beside the shell ([SightlineRoot]) and the headless entry point is an intent extra handled
 * in [onCreate] before any content is set.
 *
 * Both paths are DEBUG-only. A release build ignores the extra and shows no chip, because a screen
 * that takes the camera and writes a hardware fingerprint is an instrument, not a feature of the
 * product a user installs.
 */
class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Headless first, and return: the self-test must not share the process with a live
        // viewfinder, because two CameraX bindings compete for one sensor and the second fails with
        // "already in use" - which would be reported as a camera_bind failure that is really a
        // harness collision.
        if (startSelfTestIfRequested()) return
        scheduleProbeReport()
        setContent {
            SightlineTheme {
                SightlineRoot()
            }
        }
    }

    /**
     * Appends whatever the trace holds to a file in app storage when the app leaves the foreground.
     *
     * WHY here and not on a timer: the interesting failure is often "it went wrong and then the app
     * was closed", and a flush on the way out is the one moment that is guaranteed to happen. It is
     * an append of the events since the last flush, so it costs the new lines and not the buffer.
     *
     * Never on the main thread: the write is small but it is still disk I/O, and a stalled write
     * during a stop is a visible jank on a device that is already struggling. A failure is absorbed
     * by the recorder and reported through its own counter.
     */
    override fun onStop() {
        super.onStop()
        lifecycleScope.launch(Dispatchers.IO) {
            val directory = File(filesDir, TraceExport.REPORT_DIRECTORY)
            Trace.flushTo(File(directory, "live-trace.txt"))
        }
    }

    /**
     * Handles a self-test request that arrives while the activity is already running.
     *
     * Why [recreate] instead of running the suite from here: the viewfinder is mounted, and it owns
     * the camera. Recreating disposes that composition - which releases the sensor through the
     * viewfinder's own `DisposableEffect` - and then [onCreate] takes the headless path with nothing
     * else holding the camera. It is one extra activity start, once, for a diagnostic run.
     */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (BuildConfig.DEBUG && isSelfTestRequested(intent)) {
            recreate()
        }
    }

    /**
     * Runs the suite without showing UI, writes the report, and finishes.
     *
     * WHY this exists: the user who runs this may never type an `adb` command, but the one time he
     * can be talked through a single `adb shell am start` line - or a scripted device run is set up -
     * the whole suite runs, writes `filesDir/selftest/report-<timestamp>.json` and logs every check
     * under [SELF_TEST_TAG], with no one tapping anything.
     *
     * @return true when the caller must not set content because a headless run owns the activity.
     */
    private fun startSelfTestIfRequested(): Boolean {
        if (!isSelfTestRequested(intent)) return false
        if (!BuildConfig.DEBUG) {
            Log.w(SELF_TEST_TAG, "a self-test was requested on a release build; ignoring it")
            return false
        }
        // A one-pixel PreviewView in the window: CameraX binds a surface provider for the preview
        // use case, and a provider whose view is not in a hierarchy can leave the bind waiting.
        val previewView = PreviewView(this)
        addContentView(previewView, ViewGroup.LayoutParams(1, 1))
        lifecycleScope.launch {
            val runner = SelfTestRunner(
                context = this@MainActivity,
                previewView = previewView,
                lifecycleOwner = this@MainActivity,
            )
            try {
                val run = runner.runAndWrite()
                Log.i(SELF_TEST_TAG, "headless run finished: " + run.checks.size + " checks")
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (error: Throwable) {
                Log.w(SELF_TEST_TAG, "headless run failed", error)
            } finally {
                finish()
            }
        }
        return true
    }

    /**
     * True when this launch is asking for a self-test.
     *
     * Both spellings are accepted - a boolean extra and the action - because the documented command
     * uses the extra and a scripted run is easier to write with the action. The extra is read as
     * `Any` and compared rather than read with `getBooleanExtra`, which throws
     * `ClassCastException` when the caller passed `--es ... true` instead of `--ez`.
     */
    private fun isSelfTestRequested(intent: Intent?): Boolean {
        if (intent == null) return false
        if (intent.action == SELF_TEST_INTENT_ACTION) return true
        val extra: Any? = intent.extras?.get(SELF_TEST_INTENT_EXTRA)
        if (extra == true || extra == 1) return true
        return (extra as? String)?.equals("true", ignoreCase = true) == true
    }

    /**
     * Writes the capability probe to logcat and to external app storage on every launch.
     *
     * Why: the probe's value is the data, and the data is worthless if collecting it needs a
     * human to tap a button. Firebase Test Lab, a Play pre-launch report, or any scripted
     * device run can capture this without anyone in the loop, which is how a device matrix
     * gets filled by people who do not own the phones.
     *
     * Why it survives the move to the viewfinder: the shell now opens on the camera, so a human
     * who never taps the probe affordance would still leave a matrix row behind, and a scripted
     * run never taps anything at all.
     *
     * Why it is launched on [Dispatchers.IO] instead of being called inline: the probe enumerates
     * camera characteristics and then does a blocking `writeText` to external app storage, which
     * can block on a storage wakeup. Run from `onCreate` it delayed the first frame on exactly the
     * review devices the matrix depends on. Nothing reads the result, so nothing needs to wait for
     * it - the logcat line is emitted from the same background coroutine.
     *
     * Debug builds only: this is diagnostics, not a feature, and a release build has no
     * business writing hardware fingerprints to disk unprompted.
     */
    private fun scheduleProbeReport() {
        if (!BuildConfig.DEBUG) return
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val json = CameraProbe.probe(applicationContext).toJson()
                Log.i(PROBE_LOG_TAG, json)
                val dir = getExternalFilesDir(null) ?: filesDir
                File(dir, "probe.json").writeText(json)
            } catch (error: Exception) {
                // Swallowed on purpose, but not silently: a probe that cannot read a camera
                // characteristic or cannot write to storage must never take the app down on a
                // device the team is trying to measure. The tag is the record.
                Log.w(PROBE_LOG_TAG, "probe failed: " + error.javaClass.simpleName)
            }
        }
    }

    private companion object {
        const val PROBE_LOG_TAG = "SIGHTLINE_PROBE"
    }
}

/**
 * The shell, plus the debug-build self-test entry point.
 *
 * Why the self-test REPLACES the shell rather than drawing over it: the viewfinder holds the camera
 * for as long as it is composed, and the self-test needs the camera. Drawing the self-test on top
 * would leave two bindings competing for one sensor, and the report would say the camera does not
 * bind - which is true, and is the harness's fault rather than the app's. Unmounting the viewfinder
 * lets its own `DisposableEffect` release the sensor, which is the same path a user takes when they
 * leave the camera.
 *
 * Why a chip and not a long-press on the version label: there is no version label in the shell, and
 * adding one would mean editing `SightlineApp` - outside this change. A tap is also the right
 * gesture for the person who actually runs this.
 */
@Composable
private fun SightlineRoot() {
    var selfTestOpen by remember { mutableStateOf(false) }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    Box(modifier = Modifier.fillMaxSize()) {
        if (BuildConfig.DEBUG && selfTestOpen) {
            SelfTestScreen(onClose = { selfTestOpen = false })
        } else {
            SightlineApp()
            if (BuildConfig.DEBUG) {
                DebugStrip(
                    onOpenSelfTest = { selfTestOpen = true },
                    onShareReport = {
                        scope.launch {
                            TraceExport.share(
                                context = context,
                                selfTestText = SelfTestSession.text(),
                            )
                        }
                    },
                    modifier = Modifier.align(Alignment.TopStart),
                )
            }
        }
    }
}

/**
 * The debug-build strip: the self-test and the session report, side by side, on the preview stage.
 *
 * ## WHY it moved, and the rule it is placed by
 *
 * 0.9.8 drew the two chips at `Alignment.TopStart` and `Alignment.TopEnd` with a hard-coded top
 * padding of 48 dp. The viewfinder's own top bar begins at the real status inset and is 56 dp tall, so
 * on the owner's vivo I2217 - where the inset is well under 48 dp - the chips were drawn through the
 * aspect ratio chip, the flash, the lens and the overflow dots. That is the reported collision.
 *
 * The rule this strip follows instead: **a debug affordance may be drawn only over the preview
 * stage, never over a control band.** The stage is the one region of the viewfinder that holds no
 * control band - the top bar is above it, and the caption, the control row and the shutter band are
 * all below it - and the one control inside it, the lens-stop pill, is anchored to the stage's
 * BOTTOM edge. So the strip is anchored to the stage's top edge, at the status inset the viewfinder
 * itself pads by plus the top bar's own token plus [Components.debugStripGap]:
 *
 *   strip top    = statusInset + [Components.topBar] + [Components.debugStripGap]
 *   strip bottom = strip top + [Components.debugStripHeight]
 *
 * A hard-coded number was the bug, so nothing here is hard-coded: the offset is the top bar's own
 * token and the inset is the same `statusBarsPadding()` the viewfinder's column uses, which is what
 * makes the two agree on any device and any status bar height. `LayoutCollisionTest` computes the
 * strip's rect and the top bar's rect from these constants and asserts that they cannot intersect;
 * it also asserts the strip stays clear of the lens-stop row, the caption and the shutter band, and
 * that the placement 0.9.8 used does intersect the bar.
 *
 * ## WHAT it does cover, and why that is the right trade
 *
 * In a debug build the strip sits over the top 24 dp of the picture's top-left corner. That is
 * unavoidable: a 48 dp target does not fit in the 32 dp of black dead space the column reserves
 * above the photo frame, and every other region holds a control. Covering part of the picture is
 * cheaper than covering a control, and the strip is DEBUG-only - a release build draws nothing.
 *
 * ## WHY two chips and not one folded debug button
 *
 * The owner runs both every session and each is one tap from here. Folding them behind a single
 * button would put the self-test two taps away to save a row that costs nothing.
 *
 * @param onOpenSelfTest opens the self-test screen.
 * @param onShareReport exports the session report.
 * @param modifier applied to the strip, which is where the caller anchors it.
 */
@Composable
private fun DebugStrip(
    onOpenSelfTest: () -> Unit,
    onShareReport: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            // The same inset the viewfinder's column pads by, so "below the top bar" is true on a
            // device whose status bar is 24 dp and on one whose cutout makes it 44.
            .statusBarsPadding()
            .padding(
                start = Components.edgePadding,
                end = Components.edgePadding,
                top = Components.topBar + Components.debugStripGap,
            ),
        horizontalArrangement = Arrangement.spacedBy(Space.xs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // `heightIn(min = debugStrip)` is what makes each chip a 48 dp target: the chips themselves
        // are a 13 sp label with 10 dp of vertical padding, which is about 34 dp tall. The minimum
        // is applied through the modifier the chip already accepts, so the target is the chip and
        // not a wrapper with its own click area.
        SelfTestEntryPoint(
            onOpen = onOpenSelfTest,
            modifier = Modifier.heightIn(min = Components.debugStrip),
        )
        SessionReportEntryPoint(
            onShare = onShareReport,
            modifier = Modifier.heightIn(min = Components.debugStrip),
        )
    }
}
