package app.sightline.selftest

import app.sightline.coach.CoachFrame
import app.sightline.coach.detect.DetectRect

import app.sightline.coach.CoachFrame
import app.sightline.coach.detect.DetectRect

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.camera.view.PreviewView
import androidx.lifecycle.LifecycleOwner
import java.io.File
import java.io.IOException
import java.lang.reflect.Constructor
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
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
 * @param coachDriver how the coach checks reach the coach. Defaults to [ReflectiveCoachDriver].
 * @param onCheckFinished called on the runner's dispatcher as each check finishes, so a UI can
 *   render progress without polling.
 */
class SelfTestRunner(
    context: Context,
    private val previewView: PreviewView,
    private val lifecycleOwner: LifecycleOwner,
    private val coachDriver: CoachDriver = ReflectiveCoachDriver(),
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
        val startedAtElapsed = SystemClock.elapsedRealtime()
        val selfTest = SelfTest(appContext, previewView, lifecycleOwner, coachDriver)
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
                onCheckFinished(result)
            }
        } finally {
            // The sensor is given back whatever happened above, including cancellation.
            selfTest.release()
        }
        SelfTestRun(
            checks = results,
            startedAtMs = startedAtMs,
            durationMs = SystemClock.elapsedRealtime() - startedAtElapsed,
        )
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

/**
 * The production [CoachDriver]: reaches `app.sightline.coach.CoachController` reflectively.
 *
 * ## Why reflection, and why only here
 *
 * The self-test has to drive the coach's control loop, and the coach's controller is the one public
 * type this change is not allowed to see: its source is outside the write scope of this pass, and
 * the entry point that turns a frame into commands (`update` / `onFrame` / `step`) and the sealed
 * command type are therefore known only by their description, not by their signature.
 *
 * A direct call written against a guessed signature would either not compile - breaking the build
 * for a feature that exists to find breakage - or compile and silently do the wrong thing. A
 * reflective call that cannot find what it needs reports SKIP with the exact list of names it
 * looked for, which is a report a developer can act on in one line, and the whole class is one
 * object to replace with a direct call the moment the signature is confirmed.
 *
 * Nothing outside this class is reflective: the checks above talk to [CoachDriver] and to real,
 * statically typed app APIs.
 *
 * ## What it assumes, and what happens when the assumption is wrong
 *
 * - The controller type is `app.sightline.coach.CoachController` and it can be constructed either
 *   with no arguments or with a single `CoachConfig` - the two shapes a class with defaults
 *   produces. If neither works, both coach checks report SKIP and name the reason.
 * - A scan entry point is one of [SCAN_NAMES], taking a single `CoachFrame`.
 * - A frame-driving entry point is one of [DRIVE_NAMES], taking a single `CoachFrame` and returning
 *   something iterable of commands, a single command, or nothing.
 * - A command that is a `Capture` is either a type whose simple name is `Capture` or an enum
 *   constant whose name is `Capture`.
 *
 * @param controllerClassName the coach controller's binary name. A parameter so the whole adapter
 *   can be re-pointed at a renamed type without touching a check.
 */
internal class ReflectiveCoachDriver(
    private val controllerClassName: String = CONTROLLER_CLASS_NAME,
) : CoachDriver {

    private val lock: Any = Any()

    private var controller: Any? = null

    /** Set once the controller could not be built, so the failure is logged and reasoned once. */
    private var unavailableReason: String? = null

    override suspend fun scan(frame: CoachFrame): DetectRect? = withContext(Dispatchers.Default) {
        val target = instance()
        val method = findEntryPoint(target, SCAN_NAMES, "scan")
        invoke(method, target, frame) as? DetectRect
    }

    override suspend fun drive(frames: List<CoachFrame>): List<String> =
        withContext(Dispatchers.Default) {
            val target = instance()
            val method = findEntryPoint(target, DRIVE_NAMES, "drive frames")
            val commands = ArrayList<String>()
            for (frame in frames) {
                commands.addAll(commandNames(invoke(method, target, frame)))
            }
            commands
        }

    private fun instance(): Any = synchronized(lock) {
        controller?.let { return it }
        unavailableReason?.let { throw CoachDriverUnavailableException(it) }
        val created = try {
            createController()
        } catch (error: CoachDriverUnavailableException) {
            unavailableReason = error.message
            throw error
        }
        controller = created
        created
    }

    /**
     * Builds the controller from the first constructor whose arguments can be supplied.
     *
     * Tried in ascending parameter count: the no-argument form a class with all-default parameters
     * generates, then the one-argument form with a fresh `CoachConfig`. Anything else needs a
     * `SubjectDetector`, which this adapter deliberately does not fabricate - a fake detector would
     * make `coach_scan` pass on a coach that cannot see, which is worse than a SKIP.
     */
    private fun createController(): Any {
        val controllerType = try {
            Class.forName(controllerClassName)
        } catch (notFound: ClassNotFoundException) {
            throw CoachDriverUnavailableException(
                "$controllerClassName is not on the classpath",
                notFound,
            )
        }
        val configType = try {
            Class.forName(CONFIG_CLASS_NAME)
        } catch (notFound: ClassNotFoundException) {
            Log.w(SELF_TEST_TAG, "CoachConfig is not on the classpath", notFound)
            null
        }

        val constructors: Array<Constructor<*>> = controllerType.declaredConstructors
        val ordered = constructors.sortedBy { it.parameterCount }
        var lastFailure: String? = null
        for (candidate in ordered) {
            val arguments = buildArguments(candidate, configType) ?: continue
            try {
                candidate.isAccessible = true
                return candidate.newInstance(*arguments)
            } catch (error: InvocationTargetException) {
                val cause = error.targetException ?: error
                lastFailure = cause.javaClass.simpleName + ": " + cause.message
            } catch (error: ReflectiveOperationException) {
                lastFailure = error.javaClass.simpleName + ": " + error.message
            } catch (error: IllegalArgumentException) {
                lastFailure = error.javaClass.simpleName + ": " + error.message
            }
        }
        throw CoachDriverUnavailableException(
            "no constructor of $controllerClassName could be satisfied without a SubjectDetector" +
                (lastFailure?.let { " (last failure: $it)" } ?: ""),
        )
    }

    /** Fills one constructor's arguments, or returns null when one of them cannot be supplied. */
    private fun buildArguments(
        candidate: Constructor<*>,
        configType: Class<*>?,
    ): Array<Any?>? {
        val parameters = candidate.parameterTypes
        val arguments = arrayOfNulls<Any?>(parameters.size)
        for (index in parameters.indices) {
            val parameter = parameters[index]
            arguments[index] = when {
                parameter.isPrimitive -> return null
                configType != null && parameter.isAssignableFrom(configType) -> newConfig(configType)
                else -> null
            }
        }
        return arguments
    }

    private fun newConfig(configType: Class<*>): Any? = try {
        configType.getDeclaredConstructor().newInstance()
    } catch (error: InvocationTargetException) {
        Log.w(SELF_TEST_TAG, "CoachConfig could not be constructed", error)
        null
    } catch (error: ReflectiveOperationException) {
        Log.w(SELF_TEST_TAG, "CoachConfig could not be constructed", error)
        null
    } catch (error: IllegalArgumentException) {
        Log.w(SELF_TEST_TAG, "CoachConfig could not be constructed", error)
        null
    }

    /**
     * Finds a one-argument entry point that takes a [CoachFrame].
     *
     * A missing entry point is a wiring SKIP, not a failure: this adapter is guessing at a signature
     * it was not allowed to read.
     */
    private fun findEntryPoint(target: Any, names: List<String>, description: String): Method {
        val candidates = target.javaClass.methods.filter { method ->
            method.parameterCount == 1 &&
                method.parameterTypes[0].isAssignableFrom(CoachFrame::class.java) &&
                names.any { it == method.name }
        }
        val method = candidates.firstOrNull()
            ?: throw CoachDriverUnavailableException(
                "no $description entry point on ${target.javaClass.name} (looked for " +
                    names.joinToString(", ") + " taking one CoachFrame)",
            )
        return method
    }

    /**
     * Invokes [method] and unwraps the reflection wrapper.
     *
     * A coach that throws is a real finding, so it surfaces as an ordinary runtime failure - the
     * check turns it into a FAIL with the class name - and not as an unavailable-driver SKIP.
     */
    private fun invoke(method: Method, target: Any, argument: Any?): Any? {
        return try {
            method.invoke(target, argument)
        } catch (error: InvocationTargetException) {
            val cause = error.targetException ?: error
            throw IllegalStateException(
                "${method.name} threw ${cause.javaClass.simpleName}: ${cause.message}",
                cause,
            )
        } catch (error: IllegalAccessException) {
            throw IllegalStateException("${method.name} is not accessible", error)
        } catch (error: IllegalArgumentException) {
            throw IllegalStateException("${method.name} rejected a CoachFrame", error)
        }
    }

    /**
     * The command names in one call's return value.
     *
     * Handles the three shapes a Kotlin controller plausibly returns: a collection of commands, a
     * single nullable command (null meaning "nothing to do this frame"), and an enum constant, whose
     * `javaClass.simpleName` is the enum type rather than the constant and therefore has to be read
     * through [Enum.name].
     */
    private fun commandNames(value: Any?): List<String> = when (value) {
        null -> emptyList()
        is Enum<*> -> listOf(value.name)
        is Iterable<*> -> value.mapNotNull { element -> nameOf(element) }
        is Array<*> -> value.mapNotNull { element -> nameOf(element) }
        is Unit -> emptyList()
        else -> nameOf(value)?.let { listOf(it) } ?: emptyList()
    }

    private fun nameOf(value: Any?): String? = when (value) {
        null -> null
        is Enum<*> -> value.name
        else -> value.javaClass.simpleName
    }

    private companion object {
        /**
         * The coach controller's binary name.
         *
         * Written out rather than imported so this file compiles without the coach's public surface;
         * see the class KDoc for why that is the deliberate trade.
         */
        const val CONTROLLER_CLASS_NAME = "app.sightline.coach.CoachController"

        /** The coach's configuration type, constructed with its defaults when a constructor needs it. */
        const val CONFIG_CLASS_NAME = "app.sightline.coach.CoachConfig"

        /** Names a scan entry point plausibly has, most likely first. */
        val SCAN_NAMES: List<String> = listOf("scan", "scanForTarget", "findTarget")

        /** Names a frame-driving entry point plausibly has, most likely first. */
        val DRIVE_NAMES: List<String> = listOf(
            "update",
            "onFrame",
            "process",
            "step",
            "advance",
            "onFrameArrived",
        )
    }
}
