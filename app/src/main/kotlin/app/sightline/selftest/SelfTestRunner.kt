package app.sightline.selftest

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.camera.view.PreviewView
import app.sightline.trace.Trace
import androidx.lifecycle.LifecycleOwner
import java.io.File
import java.io.IOException
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Runs the fourteen checks in order, one at a time, and writes the report.
 *
 * ## Threading
 *
 * Everything runs inside `withContext(Dispatchers.Default)`: the checks are cheap or suspending,
 * and the platform calls that genuinely must be on the main thread (CameraX's binding, the zoom
 * setter, the capture callback) are marshalled there by [app.sightline.camera.session.CameraSession]
 * and [app.sightline.camera.session.CaptureController] themselves. Nothing here blocks the caller,
 * so the screen can show each row the moment its check finishes via [onCheckFinished], and the
 * headless path can run the whole suite without a frame being drawn.
 *
 * ## Isolation
 *
 * Each check is wrapped in its own [withTimeoutOrNull] and its own try/catch. A check that hangs is
 * failed with "timed out after N ms"; a check that throws is failed with its class and message. In
 * neither case does the loop stop, and in both cases the *next* check still runs - which is the
 * whole point of a suite whose reader cannot debug it.
 *
 * Cancellation is the one exception: cancelling the caller (a back press, an activity going away)
 * propagates, and the camera is still released because [SelfTest.release] runs from a `finally`.
 *
 * ## Camera ownership
 *
 * The camera is held for the whole run and released at the end. `capture_writes` needs the bound
 * `ImageCapture` use case, so nothing releases the camera before it; no check needs exclusive
 * access to the sensor, so nothing else has to be sequenced around it. If a caller already holds a
 * camera (the viewfinder), it must be unmounted before [run] - the screen does that by replacing the
 * viewfinder rather than drawing over it.
 *
 * @param context any context; only the application context is retained.
 * @param previewView a `PreviewView` attached to a window. One device pixel is enough; the analysis
 *   use case does not need it, but CameraX's bind does.
 * @param lifecycleOwner the host the camera binds to. Must be at least STARTED.
 * @param onCheckFinished called on the runner's dispatcher as each check finishes, so a UI can
 *   render progress without polling.
 */
class SelfTestRunner(
    context: Context,
    private val previewView: PreviewView,
    private val lifecycleOwner: LifecycleOwner,
    private val onCheckFinished: (SelfTestCheckResult) -> Unit = {},
) {

    private val appContext: Context = context.applicationContext ?: context

    /** Where the last report was written, or null when no run has written one. */
    @Volatile
    var reportFile: File? = null
        private set

    /**
     * Runs the suite and returns what it found. Writes nothing.
     *
     * @return the run, in check order, with its total duration.
     */
    suspend fun run(): SelfTestRun = withContext(Dispatchers.Default) {
        val startedAtMs = System.currentTimeMillis()
        Trace.info(Trace.AREA_SELFTEST, "run.started")
        val startedAtElapsed = SystemClock.elapsedRealtime()
        val selfTest = SelfTest(appContext, previewView, lifecycleOwner)
        val results = ArrayList<SelfTestCheckResult>(selfTest.checks.size)
        try {
            for (check in selfTest.checks) {
                val checkStarted = SystemClock.elapsedRealtime()
                val outcome = execute(check)
                val result = SelfTestCheckResult(
                    id = check.id,
                    state = outcome.state,
                    reason = outcome.reason,
                    durationMs = SystemClock.elapsedRealtime() - checkStarted,
                    informational = outcome.informational,
                )
                results.add(result)
                // One line per check under one tag: `adb logcat -s SightlineSelfTest` shows the
                // whole run in order, and a check that never appears is itself the finding.
                Log.i(SELF_TEST_TAG, describe(result))
                // The same fact into the session trace, so a report that contains a self-test
                // section also contains the self-test in the timeline - which is what says whether
                // the run happened before or after the thing the user complained about.
                Trace.info(
                    Trace.AREA_SELFTEST,
                    "check.done",
                    "id=" + result.id + " state=" + result.state.name +
                        " ms=" + result.durationMs +
                        (if (result.informational) " [info]" else ""),
                )
                onCheckFinished(result)
            }
        } finally {
            // The sensor is given back whatever happened above, including cancellation.
            selfTest.release()
        }
        val run = SelfTestRun(
            checks = results,
            startedAtMs = startedAtMs,
            durationMs = SystemClock.elapsedRealtime() - startedAtElapsed,
        )
        val counts = SelfTestReport.counts(results)
        Trace.info(
            Trace.AREA_SELFTEST,
            "run.finished",
            "total=" + counts.total + " pass=" + counts.passed +
                " fail=" + counts.failed + " skip=" + counts.skipped +
                " ms=" + run.durationMs,
        )
        // Published for the session report: the export embeds this run when one happened.
        SelfTestSession.record(deviceInfo(), run)
        run
    }

    /**
     * Runs the suite, writes the JSON report and logs it.
     *
     * The file goes to `filesDir/selftest/report-<timestamp>.json` - app-private, so it survives
     * without a permission on any API level, and readable with `adb pull` from a debug build. The
     * path is logged so the person who has to fetch it does not have to guess.
     *
     * @return the run, whether or not the file could be written.
     */
    suspend fun runAndWrite(): SelfTestRun {
        val run = run()
        val device = deviceInfo()
        val document = SelfTestReport.json(device, run)
        val fileName = SelfTestReport.fileName(run.startedAtMs)
        val directory = File(appContext.filesDir, SelfTestReport.directoryName())
        val file = File(directory, fileName)
        try {
            withContext(Dispatchers.IO) {
                if (!directory.exists() && !directory.mkdirs()) {
                    Log.w(SELF_TEST_TAG, "could not create the report directory " + directory.path)
                }
                file.writeText(document)
            }
            reportFile = file
            Log.i(SELF_TEST_TAG, "report written to " + file.absolutePath)
        } catch (error: IOException) {
            // The logcat copy below is still complete, so a failed write costs the user the file
            // but not the finding. Logged with its class so the reason is visible.
            Log.w(SELF_TEST_TAG, "could not write the report file: " + error.javaClass.name, error)
            Trace.error(Trace.AREA_SELFTEST, "report.write-failed", error, "file=" + fileName)
        }
        // The whole document on one line, so a headless run is readable with no file at all.
        Log.i(SELF_TEST_TAG, document)
        return run
    }

    /** The plain-text form for the screen's copy button, naming the file that was written. */
    fun reportText(run: SelfTestRun): String =
        SelfTestReport.text(deviceInfo(), run, reportFile?.name)

    /**
     * Runs one check under its own timeout and its own failure boundary.
     *
     * [withTimeoutOrNull] rather than [kotlinx.coroutines.withTimeout] because a timeout is an
     * expected outcome here, not an exception the runner wants to distinguish from a cancellation.
     */
    private suspend fun execute(check: SelfTestCheck): CheckOutcome {
        return try {
            withTimeoutOrNull(check.timeoutMs) { check.body() }
                ?: CheckOutcome.fail("timed out after ${check.timeoutMs} ms")
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (throwable: Throwable) {
            Log.w(SELF_TEST_TAG, "check ${check.id} threw", throwable)
            Trace.error(Trace.AREA_SELFTEST, "check.threw", throwable, "id=" + check.id)
            CheckOutcome.fail(
                "${throwable.javaClass.simpleName}: ${throwable.message ?: "no message"}",
            )
        }
    }

    /** Reads the version and device facts once, for the report header. */
    private fun deviceInfo(): SelfTestDevice {
        val packageInfo = try {
            appContext.packageManager.getPackageInfo(appContext.packageName, 0)
        } catch (notFound: PackageManager.NameNotFoundException) {
            Log.w(SELF_TEST_TAG, "could not read this package's version", notFound)
            Trace.warn(
                Trace.AREA_SELFTEST,
                "version.unavailable",
                notFound.javaClass.name + ": could not read this package's version",
            )
            null
        }
        return SelfTestDevice(
            versionName = packageInfo?.versionName ?: "unknown",
            versionCode = packageInfo?.longVersionCode ?: -1L,
            model = Build.MODEL ?: "unknown",
            sdkInt = Build.VERSION.SDK_INT,
            manufacturer = Build.MANUFACTURER ?: "unknown",
        )
    }

    private companion object {
        /** One line, id first, so a logcat reader can scan the column of states. */
        fun describe(result: SelfTestCheckResult): String = String.format(
            Locale.ROOT,
            "%-4s %-22s %6d ms  %s%s",
            result.state.name,
            result.id,
            result.durationMs,
            result.reason,
            if (result.informational) " [info]" else "",
        )
    }
}
