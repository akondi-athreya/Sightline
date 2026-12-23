package app.sightline

import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import androidx.activity.ComponentActivity
import androidx.camera.view.PreviewView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.sightline.selftest.SelfTestCheckResult
import app.sightline.selftest.SelfTestIds
import app.sightline.selftest.SelfTestRun
import app.sightline.selftest.SelfTestRunner
import app.sightline.selftest.SelfTestState
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The app's own self-test suite, executed on a device by CI.
 *
 * ## Why this test exists
 *
 * `SelfTestRunner` already runs fourteen checks against the real camera, the real detector, the real
 * projection and a real capture, and writes a report the developer reads. Until now the only way to
 * run it was for the person holding the phone to tap a chip, or for a human to type an `adb` line -
 * so in practice it ran when someone remembered. This test runs the same suite, through the same
 * public API, on every emulator job, and fails when the suite stops being a suite.
 *
 * ## What it asserts, and the line it draws
 *
 * Three kinds of assertion, in increasing order of what they cost:
 *
 *  1. **Structural, always fatal.** Every check in [SelfTestIds.ORDERED] produced exactly one row,
 *     in order, and the report written to disk names all of them. A check that silently stops
 *     running is worse than a check that fails: the report still looks complete.
 *  2. **No check threw.** The runner converts a thrown `Throwable` into a `FAIL` whose reason is
 *     `"<ExceptionClass>: <message>"`, so a throw is detectable from the reason alone. That is the
 *     difference between "the phone was pointed at a wall" and "this check has a null pointer in
 *     it", and only the second one is a defect in the app.
 *  3. **Verdicts, where an emulator can give one.** `camera_bind` must PASS: if the AVD's emulated
 *     camera does not bind, the whole job is theatre and should be red, and `detector_model` and
 *     `geometry_projection` join it because neither touches the sensor. Every other check depends
 *     on what the emulated sensor can *do*, so its verdict is reported in the artifact and is not
 *     asserted here. The list is written out below with a reason per check, because an allowance
 *     nobody can audit becomes an allowance that hides everything.
 *
 * ## Why the camera-dependent verdicts are reported and not asserted
 *
 * An earlier version of this file asserted that the camera-dependent checks could not FAIL - only
 * PASS or SKIP. That read as an allowance and behaved as a requirement: `analysis_frames` returns
 * FAIL (not SKIP) when no frame arrives within five seconds, and on a SwiftShader AVD with an
 * emulated sensor that is a statement about the renderer, not about the app. The result was a gate
 * on the one thing the job exists to survive. Those checks still run on every job, still write a
 * row each, and their reasons are printed into the logcat artifact and the JSON report; they no
 * longer decide whether the job is green. What they may not do is *disappear*, which the two tests
 * below still enforce.
 *
 * ## Why the suite runs once, in `@BeforeClass`
 *
 * The suite takes tens of seconds: it waits for a camera frame, runs the detector, binds a capture
 * use case and writes a JPEG. Running it per test method would multiply that by five and make the
 * emulator job slow enough that someone would start skipping it. It runs once and the assertions
 * read the finished [SelfTestRun].
 *
 * ## Why the activity is a bare `ComponentActivity`
 *
 * `MainActivity` draws the viewfinder, and the viewfinder binds the camera for as long as it is
 * composed. Two CameraX bindings compete for one sensor, and the second fails with "already in
 * use" - which the suite would faithfully report as a `camera_bind` failure that is really the
 * harness fighting itself. A `ComponentActivity` from `ui-test-manifest` gives the `PreviewView` a
 * window and nothing else.
 */
@RunWith(AndroidJUnit4::class)
class SelfTestInstrumentedTest {

    /**
     * The checks whose verdict on an emulator is reported but never asserted.
     *
     * Every entry is here because the emulator's camera is a software renderer, not because the
     * check is unimportant - and because of that, an entry may FAIL here without the job going red.
     * The suite is not made vacuous by that: the structural tests below still require a row per
     * check, `noCheckThrew` still requires every reason to be a verdict rather than a stack trace,
     * `theChecksThatMustNotFailOnAnEmulatorReachAVerdict` still requires the bind, the model and the
     * projection to pass, and the capture path is exercised end to end by [CaptureFlowTest] on a
     * real device, where it is a gate.
     */
    private val environmentDependentOnAnEmulator: Set<String> = setOf(
        // The analysis use case receives frames from an emulated camera at a rate and size the
        // emulator decides; a slow software renderer is an environment fact, not an app defect.
        SelfTestIds.ANALYSIS_FRAMES,
        SelfTestIds.ANALYSIS_FRAME_SHAPE,
        // TFLite inference on the emulator's x86_64 build of the MediaPipe library. The library is
        // packaged (see `detector_model`, which is fatal) but whether the host renders a frame the
        // segmenter finds a subject in is not something this job can promise.
        SelfTestIds.DETECTOR_RUNS,
        SelfTestIds.DETECTOR_FINDS_SUBJECT,
        // The coach is driven from analysis frames, so both inherit the two entries above.
        SelfTestIds.COACH_SCAN,
        SelfTestIds.COACH_ALIGNS,
        // Whether the emulated sensor exposes a zoom range at all is a property of that sensor.
        SelfTestIds.ZOOM_RANGE,
        // The JPEG write itself, which [CaptureFlowTest] requires on hardware. Here it may SKIP
        // when an earlier camera check did not reach a verdict, or FAIL on a renderer that never
        // delivers a frame.
        SelfTestIds.CAPTURE_WRITES,
        // Depends on the emulator image's MediaStore provider accepting a pending row. Note that a
        // failed publish does not fail the capture: `CaptureResult.Success` carries the private
        // master and reports the publish failure as a field.
        SelfTestIds.GALLERY_PUBLISH,
        // By design: the check reports SKIP on every API level except 28, and this AVD is 34.
        SelfTestIds.STORAGE_PERMISSION,
        // Already informational in the suite itself: no feature needs a GL surface yet.
        SelfTestIds.GL_SURFACE,
    )

    /**
     * The checks an emulator has no excuse for, and which therefore decide the job.
     *
     * `camera_bind` is a camera check, and it is fatal on purpose: if the AVD's emulated camera
     * cannot be bound, every other camera row in the report is describing a camera that was never
     * opened, and the honest outcome is a red job that says so. `detector_model` reads the bundled
     * model asset (a packaging failure, not a sensor one) and `geometry_projection` is pure maths.
     */
    private val mustNotFail: Set<String> = setOf(
        SelfTestIds.CAMERA_BIND,
        SelfTestIds.DETECTOR_MODEL,
        SelfTestIds.GEOMETRY_PROJECTION,
    )

    /**
     * The shape a thrown `Throwable` takes in a check's reason.
     *
     * Anchored at the start and required to end its first token with `Exception` or `Error`, which
     * is how `SelfTestRunner.execute` formats its catch block. A check's own sentence ("no analysis
     * frame within 5000 ms") never matches, and neither does a check that merely *mentions* an
     * exception name mid-sentence, which several do when describing a failed publish.
     */
    private val thrownFailure: Regex =
        Regex("^[A-Za-z_][A-Za-z0-9_$.]*(Exception|Error): .*")

    @Test
    fun theReportHasARowForEveryCheckInExecutionOrder() {
        assertEquals(
            "the suite no longer runs exactly the checks SelfTestIds.ORDERED declares, so a report " +
                "from this build cannot be compared with one from the last",
            SelfTestIds.ORDERED,
            suiteRun.checks.map { check -> check.id },
        )

        val document = reportFile.readText()
        for (id in SelfTestIds.ORDERED) {
            assertTrue(
                "the report written to ${reportFile.name} has no row for '$id'",
                document.contains("\"" + id + "\""),
            )
        }
    }

    @Test
    fun noCheckThrew() {
        val thrown = suiteRun.checks.filter { check -> thrownFailure.matches(check.reason) }
        assertTrue(
            "these checks threw instead of reaching a verdict: " +
                thrown.joinToString { check -> check.id + " -> " + check.reason },
            thrown.isEmpty(),
        )
    }

    @Test
    fun theCameraBindsOnTheEmulator() {
        val bind = check(SelfTestIds.CAMERA_BIND)
        assertEquals(
            "the emulated camera did not bind (" + bind.reason + "). Every other camera assertion " +
                "in this job is meaningless without it, so this is fatal rather than " +
                "informational: fix the AVD's camera options, do not relax this test.",
            SelfTestState.PASS,
            bind.state,
        )
    }

    @Test
    fun theChecksThatMustNotFailOnAnEmulatorReachAVerdict() {
        for (id in mustNotFail) {
            val check = check(id)
            assertNotEquals(
                "'" + id + "' failed on an emulator that has no excuse for it: " + check.reason,
                SelfTestState.FAIL,
                check.state,
            )
        }
    }

    @Test
    fun everyCheckTheEmulatorIsAllowedToFailIsARealCheck() {
        // A typo in the allowance is invisible otherwise: an id that no check produces would sit in
        // the set for ever, widening the allowance to nothing and narrowing nothing, while reading
        // as if it covered a check.
        val unknown = environmentDependentOnAnEmulator.filterNot { id ->
            SelfTestIds.ORDERED.contains(id)
        }
        assertTrue(
            "these ids are declared environment-dependent but no check produces them: " +
                unknown.joinToString(),
            unknown.isEmpty(),
        )
        // A check in both sets is a check whose allowance the reader cannot predict.
        val both = environmentDependentOnAnEmulator.intersect(mustNotFail)
        assertTrue(
            "these checks are both fatal and environment-dependent, which is a contradiction: " +
                both.joinToString(),
            both.isEmpty(),
        )
    }

    /**
     * Every verdict is a sentence a person can act on.
     *
     * WHY this is asserted rather than left to the report: on this job the camera-dependent rows are
     * the only thing the reader gets for a check that FAILED, and a row whose reason is blank turns
     * "the analysis never delivered a frame" into "something, somewhere". The runner always writes a
     * reason; this test is what notices if that stops being true.
     */
    @Test
    fun everyCheckExplainsItsVerdict() {
        for (check in suiteRun.checks) {
            assertTrue(
                "the check '" + check.id + "' reported " + check.state.name +
                    " with no reason, so its row cannot be acted on",
                check.reason.isNotBlank(),
            )
        }
    }

    /**
     * The suite's own contract: the two checks it declares informational still are.
     *
     * WHY this is worth asserting: the allowances above are only honest while the suite agrees with
     * them. If a future change makes `detector_finds_subject` fatal, this test fails and someone
     * has to decide deliberately whether an emulator pointed at a rendered scene should fail a
     * build - rather than discovering it as a flaky job.
     */
    @Test
    fun theSuitesOwnInformationalChecksAreStillInformational() {
        assertTrue(
            "'detector_finds_subject' is no longer marked informational in the report",
            check(SelfTestIds.DETECTOR_FINDS_SUBJECT).informational,
        )
        assertTrue(
            "'gl_surface' is no longer marked informational in the report",
            check(SelfTestIds.GL_SURFACE).informational,
        )
    }

    @Test
    fun theSuiteWroteItsReportFile() {
        assertTrue(
            "the runner reported success but no report file exists at " + reportFile.absolutePath,
            reportFile.isFile,
        )
        assertFalse(
            "the report file at " + reportFile.absolutePath + " is empty",
            reportFile.length() == 0L,
        )
    }

    private fun check(id: String): SelfTestCheckResult =
        suiteRun.checks.first { result -> result.id == id }

    /**
     * Not `private`: JUnit finds `@BeforeClass` through a public static method, and a private
     * companion object would make the `@JvmStatic` bridge private, so the suite would silently
     * never run and every assertion below would read an uninitialised lateinit. The members stay
     * private; only the entry point is public.
     */
    companion object {

        /**
         * Generous on purpose: this is the first layout of a cold, software-rendered emulator, and
         * a surface that never lays out is reported as its own assertion failure rather than
         * surfacing a minute later as a mysterious `camera_bind` failure.
         */
        private const val LayoutTimeoutSeconds = 20L

        private lateinit var suiteRun: SelfTestRun

        private lateinit var reportFile: File

        /**
         * Runs the whole suite once, on a window with a one-pixel preview surface.
         *
         * The surface is added to a live activity rather than created loose because CameraX binds a
         * `SurfaceProvider` for the preview use case, and a `PreviewView` that is not attached to a
         * window never receives a surface on some devices - the bind then looks like a failure that
         * is not one. This is the same shape `MainActivity`'s headless path uses, for the same
         * reason.
         */
        @BeforeClass
        @JvmStatic
        fun runTheSuiteOnce() {
            grantCameraPermission()

            val scenario = ActivityScenario.launch(ComponentActivity::class.java)
            var activity: ComponentActivity? = null
            scenario.onActivity { launched -> activity = launched }
            val host = checkNotNull(activity) { "the host activity was not launched" }

            var created: PreviewView? = null
            scenario.onActivity { launched ->
                // A fresh local, not the captured variable: a captured `var` cannot be smart-cast,
                // so adding it to the content view from inside this lambda would need a `!!`.
                val attached = PreviewView(launched).apply {
                    // COMPATIBLE renders through a TextureView, which composites inside the window
                    // instead of punching a SurfaceView hole through it.
                    implementationMode = PreviewView.ImplementationMode.COMPATIBLE
                    scaleType = PreviewView.ScaleType.FILL_CENTER
                }
                launched.addContentView(
                    attached,
                    ViewGroup.LayoutParams(PreviewSurfaceSizePx, PreviewSurfaceSizePx),
                )
                created = attached
            }
            val surface = checkNotNull(created) {
                "the preview surface was not created on the activity"
            }
            awaitLayout(surface)

            try {
                val runner = SelfTestRunner(
                    context = host,
                    previewView = surface,
                    lifecycleOwner = host,
                )
                suiteRun = runBlocking { runner.runAndWrite() }
                reportFile = checkNotNull(runner.reportFile) {
                    "the runner finished without recording a report file"
                }
            } finally {
                scenario.close()
            }
        }

        /**
         * Waits for the preview surface to be laid out, which is what gives CameraX a surface to
         * bind the preview use case to.
         *
         * The listener is registered on the main thread so it cannot race a layout traversal, and
         * the wait itself happens on the instrumentation thread. A surface that never lays out is
         * reported as an assertion failure with a readable message rather than left to surface as a
         * mysterious `camera_bind` failure a minute later.
         */
        private fun awaitLayout(view: View) {
            val latch = CountDownLatch(1)
            val instrumentation = InstrumentationRegistry.getInstrumentation()
            instrumentation.runOnMainSync {
                if (view.isLaidOut && view.width > 0) {
                    latch.countDown()
                    return@runOnMainSync
                }
                view.viewTreeObserver.addOnGlobalLayoutListener(
                    object : ViewTreeObserver.OnGlobalLayoutListener {
                        override fun onGlobalLayout() {
                            if (view.viewTreeObserver.isAlive) {
                                view.viewTreeObserver.removeOnGlobalLayoutListener(this)
                            }
                            latch.countDown()
                        }
                    },
                )
            }
            assertTrue(
                "the preview surface was never laid out, so the camera had nothing to bind to",
                latch.await(LayoutTimeoutSeconds, TimeUnit.SECONDS),
            )
        }

        /**
         * One device pixel, the same size `MainActivity`'s headless path uses: the analysis use case
         * does not need the surface, but CameraX's bind requires a non-zero one.
         */
        private const val PreviewSurfaceSizePx = 1
    }
}
