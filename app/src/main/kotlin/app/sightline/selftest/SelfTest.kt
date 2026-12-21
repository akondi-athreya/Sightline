package app.sightline.selftest

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.os.Build
import android.os.SystemClock
import android.provider.OpenableColumns
import android.util.Log
import androidx.camera.core.CameraSelector
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import app.sightline.camera.analysis.AnalysisFrame
import app.sightline.camera.session.CameraSession
import app.sightline.camera.session.CaptureController
import app.sightline.camera.session.CaptureOutcome
import app.sightline.camera.session.CaptureResult
import app.sightline.coach.CoachFrame
import app.sightline.coach.detect.DetectRect
import app.sightline.coach.detect.DetectionResult
import app.sightline.coach.detect.MediaPipeSubjectDetector
import app.sightline.feature_camera.AnalysisBridge
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.util.Locale
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.delay

/**
 * The stable identifiers of the fourteen checks, in execution order.
 *
 * WHY ids are constants in one object: the JSON report is compared against this list by a reader
 * who is not in the room, and a renamed id silently turns a check into a missing check. The report
 * test pins the same literals for the same reason.
 */
object SelfTestIds {
    const val CAMERA_BIND = "camera_bind"
    const val ANALYSIS_FRAMES = "analysis_frames"
    const val ANALYSIS_FRAME_SHAPE = "analysis_frame_shape"
    const val DETECTOR_MODEL = "detector_model"
    const val DETECTOR_RUNS = "detector_runs"
    const val DETECTOR_FINDS_SUBJECT = "detector_finds_subject"
    const val GEOMETRY_PROJECTION = "geometry_projection"
    const val COACH_SCAN = "coach_scan"
    const val COACH_ALIGNS = "coach_aligns"
    const val ZOOM_RANGE = "zoom_range"
    const val CAPTURE_WRITES = "capture_writes"
    const val GALLERY_PUBLISH = "gallery_publish"
    const val STORAGE_PERMISSION = "storage_permission"
    const val GL_SURFACE = "gl_surface"

    /** Execution order. Each check may read what an earlier one produced, but never depends on it. */
    val ORDERED: List<String> = listOf(
        CAMERA_BIND,
        ANALYSIS_FRAMES,
        ANALYSIS_FRAME_SHAPE,
        DETECTOR_MODEL,
        DETECTOR_RUNS,
        DETECTOR_FINDS_SUBJECT,
        GEOMETRY_PROJECTION,
        COACH_SCAN,
        COACH_ALIGNS,
        ZOOM_RANGE,
        CAPTURE_WRITES,
        GALLERY_PUBLISH,
        STORAGE_PERMISSION,
        GL_SURFACE,
    )
}

/** The one tag every line of this feature is logged under, so one `logcat -s` shows the whole run. */
internal const val SELF_TEST_TAG = "SightlineSelfTest"

/**
 * The intent extra that asks for a headless self-test run.
 *
 * The whole point of a documented extra is that it can be typed by someone who is not a developer,
 * so the string is a constant here, is quoted verbatim in the KDoc below, and is matched in
 * [app.sightline.MainActivity] rather than spelled out a second time.
 *
 * ```
 * adb shell am start -n app.sightline/.MainActivity --ez app.sightline.SELF_TEST true
 * ```
 */
const val SELF_TEST_INTENT_EXTRA: String = "app.sightline.SELF_TEST"

/**
 * The action that also asks for a headless run, for a scripted launch.
 *
 * ```
 * adb shell am start -a app.sightline.SELF_TEST -n app.sightline/.MainActivity
 * ```
 */
const val SELF_TEST_INTENT_ACTION: String = "app.sightline.SELF_TEST"

/**
 * What one check decided.
 *
 * @param state PASS, FAIL or SKIP.
 * @param reason one line for a person. Never a stack trace, never the word "null".
 * @param informational true when a non-PASS answer is not a defect.
 */
data class CheckOutcome(
    val state: SelfTestState,
    val reason: String,
    val informational: Boolean = false,
) {
    companion object {
        fun pass(reason: String): CheckOutcome = CheckOutcome(SelfTestState.PASS, reason)

        fun fail(reason: String): CheckOutcome = CheckOutcome(SelfTestState.FAIL, reason)

        /**
         * Not a defect, but no verdict either - a wall in front of the lens, a missing API level,
         * a feature that does not exist yet.
         */
        fun skip(reason: String, informational: Boolean = false): CheckOutcome =
            CheckOutcome(SelfTestState.SKIP, reason, informational)

        /** A verdict that is only recorded, never counted against the build. */
        fun informational(state: SelfTestState, reason: String): CheckOutcome =
            CheckOutcome(state, reason, informational = true)
    }
}

/**
 * One check: an id, the wall-clock budget it is allowed, and the body.
 *
 * WHY the timeout lives on the check rather than on the runner: a camera bind legitimately takes
 * seconds on a cold device while a pure geometry projection that takes more than a moment is
 * already a bug, and a single global timeout would either fail the honest check or hang on the
 * dishonest one.
 */
class SelfTestCheck(
    val id: String,
    val timeoutMs: Long,
    val body: suspend () -> CheckOutcome,
)

/**
 * The seam between the self-test and the coach's control loop.
 *
 * WHY an interface instead of calling `CoachController` directly from the checks: the coach module
 * is the one part of this app that is supposed to be provable on a JVM, and a self-test that can
 * only drive it through a hard dependency on its concrete class cannot be pointed at a scripted
 * sequence. The runner supplies the real driver ([SelfTestRunner] wires it), and the checks below
 * only ever see "give me a target for this frame" and "give me the commands this sequence produced".
 *
 * [drive] returns the command type names rather than the command objects because the only thing a
 * check may assert about them is how many of them are a `Capture`, and keeping the return type a
 * plain `List<String>` keeps this file free of the coach's sealed command hierarchy.
 */
interface CoachDriver {

    /**
     * Runs one scan over [frame] and returns the target the coach would draw, or null when it
     * would draw nothing.
     *
     * @throws CoachDriverUnavailableException when the coach could not be reached at all - a
     *   wiring problem, not a coach bug, and reported as SKIP rather than FAIL.
     */
    suspend fun scan(frame: CoachFrame): DetectRect?

    /**
     * Drives a sequence of frames through the coach and returns the type name of every command it
     * emitted, in order.
     *
     * @throws CoachDriverUnavailableException as [scan].
     */
    suspend fun drive(frames: List<CoachFrame>): List<String>
}

/**
 * The coach could not be reached: no controller could be constructed, or the entry point the
 * self-test looks for is not there. Always a SKIP, never a FAIL - this says something about the
 * self-test's wiring, not about the app's behaviour.
 */
class CoachDriverUnavailableException(message: String, cause: Throwable? = null) :
    Exception(message, cause)

/**
 * The fourteen checks, in the order [SelfTestIds.ORDERED] states.
 *
 * ## Why this class exists
 *
 * The developer cannot run the app: the build machine has no KVM, so no emulator, and the only
 * phone belongs to someone who is not a developer. Three features have shipped broken and been
 * found by that person - "the yellow box never appears", "no zoom", "the slider does nothing" -
 * and each round trip cost a day. This class is that round trip, automated: it drives the real
 * camera, the real detector, the real projection and a real capture on the real device, and writes
 * a verdict per feature.
 *
 * ## Rules every check obeys
 *
 *  - **Independent.** A check reads what an earlier one produced and, if it is missing, reports
 *    SKIP with the reason. Nothing a check does can stop the run.
 *  - **One line of reason.** The reason is what the user sends back, so it names what was observed
 *    ("no analysis frame within 5000 ms"), never what threw.
 *  - **Honest about what it cannot prove.** `detector_finds_subject` and `gl_surface` are
 *    informational: a phone pointed at a wall is not a defect.
 *  - **Every check names the bug it would have caught**, in its own KDoc. A check whose purpose is
 *    not written down is a check someone deletes in six months.
 *
 * ## What it owns, and what it hands back
 *
 * It owns one [CameraSession] for the whole run and releases it in [release], which the runner
 * calls in a `finally`. It does not own the [PreviewView]: the surface has to be attached to a
 * window by the caller, because a preview bound to a view that is not in the hierarchy never
 * receives a surface on some devices and the bind then looks like a failure that is not one.
 *
 * @param context any context; only the application context is retained, so an activity passed here
 *   cannot be leaked by a check that outlives it.
 * @param previewView the preview surface the session binds to. One device pixel is enough.
 * @param lifecycleOwner the host the camera is bound to. Must be STARTED when [checks] run.
 * @param coachDriver the coach control loop, or an unavailable driver whose checks report SKIP.
 */
class SelfTest(
    context: Context,
    private val previewView: PreviewView,
    lifecycleOwner: LifecycleOwner,
    private val coachDriver: CoachDriver,
) {

    private val appContext: Context = context.applicationContext ?: context

    private val session: CameraSession =
        CameraSession(appContext, lifecycleOwner, previewView)

    /**
     * The first analysis frame the pipeline delivered, if any.
     *
     * Held as an [AtomicReference] because the analyser runs on the camera's analysis thread while
     * the checks read it from a coroutine: this is the one piece of state that genuinely crosses
     * threads, and it is a single reference so it needs nothing more than that.
     */
    private val firstFrame: AtomicReference<AnalysisFrame?> = AtomicReference(null)

    /** When [firstFrame] arrived, on the elapsed clock, so `analysis_frames` can state its latency. */
    @Volatile
    private var firstFrameAtMs: Long = 0L

    /** When the session was asked to start, so the frame latency is measured from the bind. */
    @Volatile
    private var sessionStartedAtMs: Long = 0L

    /** What `capture_writes` produced, read by `gallery_publish`. Null when no capture ran. */
    @Volatile
    private var captureOutcome: CaptureOutcome? = null

    /** The detector `detector_runs` built, reused by nothing - `detector_finds_subject` builds its own. */
    @Volatile
    private var detector: MediaPipeSubjectDetector? = null

    /**
     * The suite, in order.
     *
     * The timeouts are per check and deliberately generous for the hardware paths (a cold camera
     * bind, a first model load, a JPEG write) and tight for the pure ones (a projection that takes
     * a second is a bug, not a slow device).
     */
    val checks: List<SelfTestCheck> = listOf(
        SelfTestCheck(SelfTestIds.CAMERA_BIND, TIMEOUT_CAMERA_BIND_MS) { checkCameraBind() },
        SelfTestCheck(SelfTestIds.ANALYSIS_FRAMES, TIMEOUT_ANALYSIS_FRAMES_MS) {
            checkAnalysisFrames()
        },
        SelfTestCheck(SelfTestIds.ANALYSIS_FRAME_SHAPE, TIMEOUT_FRAME_SHAPE_MS) {
            checkAnalysisFrameShape()
        },
        SelfTestCheck(SelfTestIds.DETECTOR_MODEL, TIMEOUT_DETECTOR_MODEL_MS) {
            checkDetectorModel()
        },
        SelfTestCheck(SelfTestIds.DETECTOR_RUNS, TIMEOUT_DETECTOR_RUNS_MS) { checkDetectorRuns() },
        SelfTestCheck(SelfTestIds.DETECTOR_FINDS_SUBJECT, TIMEOUT_DETECTOR_RUNS_MS) {
            checkDetectorFindsSubject()
        },
        SelfTestCheck(SelfTestIds.GEOMETRY_PROJECTION, TIMEOUT_GEOMETRY_MS) {
            checkGeometryProjection()
        },
        SelfTestCheck(SelfTestIds.COACH_SCAN, TIMEOUT_COACH_MS) { checkCoachScan() },
        SelfTestCheck(SelfTestIds.COACH_ALIGNS, TIMEOUT_COACH_MS) { checkCoachAligns() },
        SelfTestCheck(SelfTestIds.ZOOM_RANGE, TIMEOUT_ZOOM_MS) { checkZoomRange() },
        SelfTestCheck(SelfTestIds.CAPTURE_WRITES, TIMEOUT_CAPTURE_MS) { checkCaptureWrites() },
        SelfTestCheck(SelfTestIds.GALLERY_PUBLISH, TIMEOUT_GALLERY_MS) { checkGalleryPublish() },
        SelfTestCheck(SelfTestIds.STORAGE_PERMISSION, TIMEOUT_PURE_MS) {
            checkStoragePermission()
        },
        SelfTestCheck(SelfTestIds.GL_SURFACE, TIMEOUT_GL_MS) { checkGlSurface() },
    )

    /**
     * Releases the camera and everything this run built.
     *
     * Called by the runner from a `finally`, so a run that is cancelled, times out or throws still
     * gives the sensor back. Idempotent: [CameraSession.stop] and [MediaPipeSubjectDetector.close]
     * both are.
     */
    fun release() {
        try {
            session.setAnalyzer(null)
            session.stop()
        } catch (error: IllegalStateException) {
            // A session that has already been torn down has nothing left to give back. Logged
            // rather than swallowed, because a teardown that throws is worth knowing about.
            Log.w(SELF_TEST_TAG, "releasing the camera session failed: " + error.javaClass.name)
        }
        detector?.close()
        detector = null
    }

    // region camera_bind

    /**
     * The camera binds and the session reaches a live state.
     *
     * WHY this check exists: it is the precondition for half the others, and when it fails every
     * camera-dependent check after it must SKIP rather than produce a cascade of fake failures.
     *
     * The historical bug it would have caught: the vivo report - "the shutter fires, the toast
     * appears, no photo in the gallery" - began with a binding that silently did not take, and
     * nothing in the app could say so.
     *
     * "Live" is defined here as: [CameraSession.start] returned with `isRunning`, capabilities
     * resolved for the bound lens, and an `ImageCapture` use case present. [CameraSession] exposes
     * no preview-stream signal, so a rendered image cannot be asserted from here; that a frame
     * actually flowed is what `analysis_frames` proves one check later, and it is a stronger
     * statement than "a surface was requested".
     */
    private suspend fun checkCameraBind(): CheckOutcome {
        // Subscribed BEFORE the bind on purpose: the analyser is pushed into the pipeline at the
        // moment the binding is made, and a subscription made afterwards can miss the frames that
        // arrive during the bind - which are exactly the frames `analysis_frames` wants to count.
        session.setAnalyzer { frame ->
            if (firstFrame.compareAndSet(null, frame)) {
                firstFrameAtMs = SystemClock.elapsedRealtime()
            }
        }
        sessionStartedAtMs = SystemClock.elapsedRealtime()
        session.start()

        if (!session.isRunning) {
            return CheckOutcome.fail(
                "the camera did not bind: start() returned with the session stopped " +
                    "(another camera user, or no lens for this facing)",
            )
        }
        if (session.capabilities.value == null) {
            return CheckOutcome.fail(
                "the camera bound but no capabilities were resolved for the lens",
            )
        }
        if (session.imageCapture == null) {
            return CheckOutcome.fail(
                "the camera bound but the ImageCapture use case is missing, so no shutter can work",
            )
        }
        return CheckOutcome.pass(
            String.format(
                Locale.ROOT,
                "bound in %d ms on the %s lens; capabilities resolved; capture use case present",
                SystemClock.elapsedRealtime() - sessionStartedAtMs,
                facingName(),
            ),
        )
    }

    // endregion

    // region analysis_frames

    /**
     * The analysis use case delivers at least one frame within five seconds.
     *
     * WHY this is its own check: this is the feature that "silently did not exist". The coach needs
     * frames and the pipeline delivered none, and because every consumer of frames simply rendered
     * nothing, the absence looked identical to "the coach has nothing to say". A user reported it
     * as "the yellow box never appears"; the actual cause was upstream of the coach entirely.
     *
     * The latency is reported, not just the fact: a first frame at 4800 ms is technically a pass
     * and a coach that feels broken.
     */
    private suspend fun checkAnalysisFrames(): CheckOutcome {
        if (!session.isRunning) {
            return CheckOutcome.skip("the camera is not running, so no analysis frame can arrive")
        }
        val frame = awaitFirstFrame(ANALYSIS_FRAME_WAIT_MS)
            ?: return CheckOutcome.fail(
                String.format(
                    Locale.ROOT,
                    "no analysis frame within %d ms (analysisAvailable=%s): the coach would never " +
                        "receive anything",
                    ANALYSIS_FRAME_WAIT_MS,
                    session.analysisAvailable.value.toString(),
                ),
            )
        val latency = if (firstFrameAtMs > 0L) firstFrameAtMs - sessionStartedAtMs else 0L
        return CheckOutcome.pass(
            String.format(
                Locale.ROOT,
                "first frame %d ms after the bind, %dx%d, rotation %d deg",
                latency,
                frame.width,
                frame.height,
                frame.rotationDegrees,
            ),
        )
    }

    // endregion

    // region analysis_frame_shape

    /**
     * The delivered frame has sane width, height, rotation and a non-empty luma plane.
     *
     * WHY: a frame that arrives but is degenerate is worse than no frame, because every consumer
     * downstream divides by its width. The `AnalysisBridge` guards catch a `0 x 0` frame and return
     * null - correctly - and the visible result is a bracket that never appears, which is
     * indistinguishable from a coach with no target. This check separates the two.
     *
     * The historical bug it would have caught: any version of the "box never appears" report where
     * the box was never drawn because the frame was empty or sideways.
     */
    private fun checkAnalysisFrameShape(): CheckOutcome {
        val frame = firstFrame.get()
            ?: return CheckOutcome.skip("no analysis frame arrived, so there is no shape to inspect")

        val problems = mutableListOf<String>()
        if (frame.width <= 0 || frame.height <= 0) {
            problems.add("degenerate size ${frame.width}x${frame.height}")
        }
        if (frame.rotationDegrees % QUARTER_TURN_DEGREES != 0) {
            problems.add("rotation ${frame.rotationDegrees} is not a quarter turn")
        }
        if (frame.sensorOrientation % QUARTER_TURN_DEGREES != 0) {
            problems.add("sensor orientation ${frame.sensorOrientation} is not a quarter turn")
        }
        if (frame.luma.isEmpty()) {
            problems.add("the luma plane is empty")
        } else if (frame.luma.size < frame.width * frame.height) {
            problems.add(
                "the luma plane is ${frame.luma.size} bytes for ${frame.width * frame.height} pixels",
            )
        }
        if (frame.timestampMs < 0L) {
            problems.add("negative timestamp ${frame.timestampMs}")
        }
        if (problems.isNotEmpty()) {
            return CheckOutcome.fail(problems.joinToString("; "))
        }
        return CheckOutcome.pass(
            String.format(
                Locale.ROOT,
                "%dx%d, rotation %d, sensor %d, %d luma bytes, timestamp %d ms",
                frame.width,
                frame.height,
                frame.rotationDegrees,
                frame.sensorOrientation,
                frame.luma.size,
                frame.timestampMs,
            ),
        )
    }

    // endregion

    // region detector_model

    /**
     * `assets/selfie_segmenter.tflite` is packaged and readable.
     *
     * WHY a separate check from `detector_runs`: the two failures look identical from outside and
     * have completely different fixes. A missing asset is a build configuration mistake - the file
     * was never packaged, or `noCompress` was lost - while a model that loads but does not run is a
     * runtime problem. `MediaPipeSubjectDetector` reports both as "no subject" and logs one warning,
     * which is why a shipped build once had a detector that could never work and no way to see it.
     *
     * The historical bug it would have caught: the yellow box never appearing because the model was
     * never in the APK.
     */
    private fun checkDetectorModel(): CheckOutcome {
        // Built as a value rather than returned from inside the `use` block: a non-local return out
        // of an inline lambda is legal but the compiler cannot prove the function always returns,
        // and an "unreachable end of function" here would be a build error on a diagnostic feature.
        return try {
            appContext.assets.open(DETECTOR_MODEL_ASSET).use { input ->
                val size = input.available()
                val head = ByteArray(MODEL_HEADER_BYTES)
                val read = input.read(head)
                if (size <= 0 || read <= 0) {
                    CheckOutcome.fail(
                        "$DETECTOR_MODEL_ASSET is packaged but empty: the detector cannot load a model",
                    )
                } else {
                    CheckOutcome.pass("$DETECTOR_MODEL_ASSET is packaged, $size bytes, readable")
                }
            }
        } catch (missing: FileNotFoundException) {
            CheckOutcome.fail(
                "$DETECTOR_MODEL_ASSET is not packaged in the APK: the detector can never load a model",
            )
        } catch (error: IOException) {
            Log.w(SELF_TEST_TAG, "reading $DETECTOR_MODEL_ASSET failed", error)
            CheckOutcome.fail(
                "$DETECTOR_MODEL_ASSET could not be read (${error.javaClass.simpleName})",
            )
        }
    }

    // endregion

    // region detector_runs

    /**
     * The detector returns a result - a box or an explicit "no subject" - within five seconds,
     * without throwing.
     *
     * WHY: `MediaPipeSubjectDetector.detect` is asynchronous and swallows every engine failure into
     * a log line, so a detector that never answers is invisible. This check waits for an actual
     * answer rather than trusting the call to have returned.
     *
     * A null box is a PASS here, deliberately: "no subject" is a real answer, and the synthetic
     * frame is not a photograph of a person. Whether a subject was found is the informational check
     * that follows.
     */
    private suspend fun checkDetectorRuns(): CheckOutcome {
        val active = detector ?: MediaPipeSubjectDetector(
            appContext,
            // Zero disables the per-frame throttle, so the first call is not silently dropped.
            minIntervalMs = 0L,
        ).also { detector = it }

        val frame = syntheticCoachFrame(timestampMs = SystemClock.elapsedRealtime())
        val startedAt = SystemClock.elapsedRealtime()
        active.detect(frame)
        val result = awaitDetection(active, DETECTOR_WAIT_MS)
            ?: return CheckOutcome.fail(
                "the detector produced no result within $DETECTOR_WAIT_MS ms: the model did not " +
                    "run, or its worker never answered",
            )
        val answer = if (result.bounds == null) "an explicit no-subject" else "a bounding box"
        return CheckOutcome.pass(
            "the detector answered in ${SystemClock.elapsedRealtime() - startedAt} ms with $answer",
        )
    }

    // endregion

    // region detector_finds_subject

    /**
     * With the camera pointed at whatever is in front of it, report whether a subject was found.
     *
     * WHY informational: the phone may be facing a wall, a ceiling or a dark room. Failing this
     * would make the whole report unreliable exactly when it is most needed - the user runs it,
     * points the lens at nothing, and reads a red row that means nothing. The answer is still
     * recorded, because "the detector found a subject on the real pipeline" is the single most
     * valuable line in the report when it says yes.
     *
     * A fresh detector is built so that a result cannot be the synthetic frame's answer carried
     * over from `detector_runs`.
     */
    private suspend fun checkDetectorFindsSubject(): CheckOutcome {
        val frame = firstFrame.get()
            ?: return CheckOutcome.skip(
                "no analysis frame arrived, so there is nothing to look for a subject in",
                informational = true,
            )
        val fresh = MediaPipeSubjectDetector(appContext, minIntervalMs = 0L)
        try {
            fresh.detect(AnalysisBridge.toCoachFrame(frame))
            val result = awaitDetection(fresh, DETECTOR_WAIT_MS)
                ?: return CheckOutcome.informational(
                    SelfTestState.SKIP,
                    "the detector did not answer within $DETECTOR_WAIT_MS ms on the live frame",
                )
            val bounds = result.bounds
                ?: return CheckOutcome.informational(
                    SelfTestState.SKIP,
                    "no subject found in the live frame - expected when the lens faces a wall",
                )
            return CheckOutcome.informational(
                SelfTestState.PASS,
                String.format(
                    Locale.ROOT,
                    "subject found in the live frame at (%.3f, %.3f)-(%.3f, %.3f)",
                    bounds.left,
                    bounds.top,
                    bounds.right,
                    bounds.bottom,
                ),
            )
        } finally {
            fresh.close()
        }
    }

    // endregion

    // region geometry_projection

    /**
     * A known rect projected at the device's real rotation is finite, non-empty and inside 0..1.
     *
     * WHY this is the check the whole feature was worth building for: `AnalysisBridge.projectToScreen`
     * returns null for six different reasons and `CoachViewModel` renders all of them as "no
     * target". One of those reasons is a NaN aspect - a preview measured `0 x 0` before its first
     * layout pass computes `0f / 0f`, and `NaN <= 0f` is false, so a naive sign check lets it
     * through and every coordinate downstream becomes NaN. The bracket then does not appear and
     * nothing anywhere says why. Feeding a real frame's real angles through the real projection
     * catches that without a human looking at the screen.
     *
     * The historical bug it would have caught: "the yellow box never appears", in its geometry form
     * - the box computed, projected to nothing, and drawn nowhere.
     */
    private fun checkGeometryProjection(): CheckOutcome {
        val realFrame = firstFrame.get()
        val frame = if (realFrame != null) {
            AnalysisBridge.toCoachFrame(realFrame)
        } else {
            syntheticCoachFrame(rotationDegrees = 0, sensorOrientation = 90)
        }
        val source = if (realFrame != null) "the live frame" else "a synthetic frame (no live frame)"

        val viewAspect = if (previewView.width > 0 && previewView.height > 0) {
            previewView.width.toFloat() / previewView.height.toFloat()
        } else {
            AnalysisBridge.fallbackViewAspect(frame)
        }
        val isFrontFacing = session.activeLensFacing == CameraSelector.LENS_FACING_FRONT
        val target = DetectRect(
            left = PROJECTION_TARGET_LEFT,
            top = PROJECTION_TARGET_TOP,
            right = PROJECTION_TARGET_RIGHT,
            bottom = PROJECTION_TARGET_BOTTOM,
        )
        val description = AnalysisBridge.geometryDescription(target, frame, viewAspect, isFrontFacing)

        val projected = AnalysisBridge.projectToScreen(
            target = target,
            frame = frame,
            viewAspect = viewAspect,
            scaleType = AnalysisBridge.scaleType,
            isFrontFacing = isFrontFacing,
        ) ?: return CheckOutcome.fail(
            "projection returned nothing drawable for a centred 0.5 x 0.5 target: $description",
        )

        if (!projected.hasFiniteCoordinates()) {
            return CheckOutcome.fail("the projected rect is not finite: $description")
        }
        if (projected.width <= 0f || projected.height <= 0f) {
            return CheckOutcome.fail("the projected rect has no area: $description")
        }
        if (!insideUnitSquare(projected)) {
            return CheckOutcome.fail(
                String.format(
                    Locale.ROOT,
                    "the projected rect escapes 0..1: (%.4f, %.4f)-(%.4f, %.4f)",
                    projected.left,
                    projected.top,
                    projected.right,
                    projected.bottom,
                ),
            )
        }

        // The same projection at all four quarter turns: the mapper composes two rotations, and
        // three of the four combinations are the ones nobody ever looks at by hand.
        val badTurns = listOf(0, 90, 180, 270).filter { degrees ->
            val probe = AnalysisBridge.projectToScreen(
                target = target,
                frame = syntheticCoachFrame(
                    rotationDegrees = degrees,
                    sensorOrientation = QUARTER_TURN_DEGREES * 2,
                ),
                viewAspect = viewAspect,
                scaleType = AnalysisBridge.scaleType,
                isFrontFacing = isFrontFacing,
            )
            probe == null || !probe.hasFiniteCoordinates() || !insideUnitSquare(probe)
        }
        if (badTurns.isNotEmpty()) {
            return CheckOutcome.fail(
                "the projection is not drawable at rotation(s) ${badTurns.joinToString(", ")}: " +
                    description,
            )
        }

        return CheckOutcome.pass(
            String.format(
                Locale.ROOT,
                "0.5 x 0.5 centred target projects to (%.3f, %.3f)-(%.3f, %.3f) on %s at " +
                    "rotation %d deg, viewAspect %.3f; all four turns drawable",
                projected.left,
                projected.top,
                projected.right,
                projected.bottom,
                source,
                frame.rotationDegrees,
                viewAspect,
            ),
        )
    }

    // endregion

    // region coach_scan

    /**
     * `CoachController.scan()` returns a target for a synthetic frame with a subject in it.
     *
     * WHY: the scan is the coach's first step and its answer is what the overlay draws. A scan that
     * returns nothing on a frame that plainly contains a subject is the "yellow box never appears"
     * bug at the point it actually occurs, before any geometry is involved.
     */
    private suspend fun checkCoachScan(): CheckOutcome {
        val frame = syntheticCoachFrame(
            subjectCentreX = 0.5f,
            subjectCentreY = 0.5f,
            timestampMs = SystemClock.elapsedRealtime(),
        )
        val target = try {
            coachDriver.scan(frame)
        } catch (unavailable: CoachDriverUnavailableException) {
            Log.w(SELF_TEST_TAG, "coach driver unavailable", unavailable)
            return CheckOutcome.skip("the coach could not be reached: ${unavailable.message}")
        } catch (error: RuntimeException) {
            Log.w(SELF_TEST_TAG, "coach scan threw", error)
            return CheckOutcome.fail(
                "scan() threw ${error.javaClass.simpleName}: ${error.message}",
            )
        }
        if (target == null) {
            return CheckOutcome.fail(
                "scan() returned no target for a frame with a centred subject, so the bracket " +
                    "would never be drawn",
            )
        }
        if (target.width <= 0f || target.height <= 0f) {
            return CheckOutcome.fail("scan() returned a target with no area")
        }
        return CheckOutcome.pass(
            String.format(
                Locale.ROOT,
                "scan() found a target at (%.3f, %.3f)-(%.3f, %.3f)",
                target.left,
                target.top,
                target.right,
                target.bottom,
            ),
        )
    }

    // endregion

    // region coach_aligns

    /**
     * Driving a synthetic aligned sequence produces exactly one `Capture` command.
     *
     * WHY exactly one: zero means the coach never fires, so the shutter never happens on its own;
     * more than one means it fires on every frame it is aligned, which is a burst of photos from a
     * single pose. Both are invisible in a screenshot of a live viewfinder and both are trivially
     * caught by replaying a fixed sequence.
     *
     * The historical bug it would have caught: the coach "working" - the bracket appearing, the
     * user aligning - and the shutter never firing, or firing twelve times.
     */
    private suspend fun checkCoachAligns(): CheckOutcome {
        val frames = (0 until ALIGN_FRAME_COUNT).map { index ->
            syntheticCoachFrame(
                subjectCentreX = 0.5f,
                subjectCentreY = 0.5f,
                timestampMs = SystemClock.elapsedRealtime() + index * ALIGN_FRAME_INTERVAL_MS,
            )
        }
        val commands = try {
            coachDriver.drive(frames)
        } catch (unavailable: CoachDriverUnavailableException) {
            Log.w(SELF_TEST_TAG, "coach driver unavailable", unavailable)
            return CheckOutcome.skip("the coach could not be reached: ${unavailable.message}")
        } catch (error: RuntimeException) {
            Log.w(SELF_TEST_TAG, "coach drive threw", error)
            return CheckOutcome.fail(
                "driving the coach threw ${error.javaClass.simpleName}: ${error.message}",
            )
        }
        val captures = commands.count { it == CAPTURE_COMMAND_NAME }
        if (captures != 1) {
            return CheckOutcome.fail(
                "expected exactly one $CAPTURE_COMMAND_NAME command from an aligned sequence of " +
                    "$ALIGN_FRAME_COUNT frames, got $captures (commands: " +
                    commands.joinToString(", ") + ")",
            )
        }
        return CheckOutcome.pass(
            "an aligned sequence of $ALIGN_FRAME_COUNT frames produced exactly one " +
                "$CAPTURE_COMMAND_NAME command in ${commands.size} commands",
        )
    }

    // endregion

    // region zoom_range

    /**
     * The lens reports a zoom range and `setZoomRatio` accepts the minimum and the maximum.
     *
     * WHY both ends: a zoom control that accepts 1.0 but throws or silently returns null at the
     * extremes is exactly what a pinch does the moment the user pushes it, and the failure is a
     * gesture that stops halfway. "No zoom" was a reported bug; this check distinguishes "the lens
     * reports no range at all" (a device or binding problem) from "the range is there but the setter
     * refuses it" (a code problem).
     */
    private suspend fun checkZoomRange(): CheckOutcome {
        if (!session.isRunning) {
            return CheckOutcome.skip("the camera is not running, so the lens reports no zoom range")
        }
        val range = session.zoomRange
            ?: return CheckOutcome.fail(
                "the bound lens reports no zoom range, so a pinch has nothing to map onto",
            )
        if (!range.start.isFinite() || !range.endInclusive.isFinite()) {
            return CheckOutcome.fail("the zoom range is not finite: ${range.start}..${range.endInclusive}")
        }
        if (range.start <= 0f || range.endInclusive < range.start) {
            return CheckOutcome.fail(
                "the zoom range is inverted or non-positive: ${range.start}..${range.endInclusive}",
            )
        }
        val minimumApplied = session.setZoomRatio(range.start)
        val maximumApplied = session.setZoomRatio(range.endInclusive)
        // Leave the lens where a user would expect to find it, whatever the outcome.
        session.setZoomRatio(DEFAULT_ZOOM_RATIO)

        if (minimumApplied == null) {
            return CheckOutcome.fail(
                "setZoomRatio(${range.start}) was rejected, so the widest end of the pinch does nothing",
            )
        }
        if (maximumApplied == null) {
            return CheckOutcome.fail(
                "setZoomRatio(${range.endInclusive}) was rejected, so the longest end of the pinch " +
                    "does nothing",
            )
        }
        return CheckOutcome.pass(
            String.format(
                Locale.ROOT,
                "range %.2fx..%.2fx; minimum and maximum both accepted",
                range.start,
                range.endInclusive,
            ),
        )
    }

    // endregion

    // region capture_writes

    /**
     * A real capture produces a file with a non-zero size.
     *
     * WHY a real one: every previous capture bug was in the path between the shutter and the file -
     * a use case that was not bound at the instant of capture, a JPEG that CameraX reported as saved
     * and that read back as zero bytes, a dimensions read that returned 0 x 0. A unit test cannot
     * reach any of it. This check presses the shutter for real and measures the file.
     *
     * It does NOT release the camera first: the capture needs the session's bound `ImageCapture`, so
     * this is the one check that requires the camera to still be held, and the runner releases it
     * after the last check instead. Nothing else in the suite needs exclusive access.
     *
     * The historical bug it would have caught: "the shutter fires, the toast appears, no photo in
     * the gallery".
     */
    private suspend fun checkCaptureWrites(): CheckOutcome {
        if (!session.isRunning) {
            return CheckOutcome.skip("the camera is not running, so there is no use case to capture through")
        }
        if (session.imageCapture == null) {
            return CheckOutcome.skip("no ImageCapture use case is bound")
        }
        // The provider lambda, not a stored use case: a capture must use whatever is bound at the
        // instant it runs, which is the contract CaptureController is built around.
        val controller = CaptureController(context = appContext) { session.imageCapture }
        val outcome = controller.captureDetailed()
        captureOutcome = outcome

        // `is` checks rather than a `when` over the sealed result: this file must keep compiling if
        // the capture result grows a third case, and a `when` used as an expression would not.
        val result = outcome.result
        if (result is CaptureResult.Failure) {
            return CheckOutcome.fail("the capture failed: ${result.reason}")
        }
        if (result !is CaptureResult.Success) {
            return CheckOutcome.fail(
                "the capture returned an unexpected result type " + result.javaClass.simpleName,
            )
        }
        val path: String? = result.uri.path
        if (path == null) {
            return CheckOutcome.fail(
                "the capture reported success with no file path (${result.uri})",
            )
        }
        val file = File(path)
        val size = if (file.exists()) file.length() else -1L
        if (size <= 0L) {
            return CheckOutcome.fail(
                "the capture reported success but the file at $path is " +
                    (if (size < 0L) "missing" else "empty"),
            )
        }
        return CheckOutcome.pass(
            String.format(
                Locale.ROOT,
                "captured %dx%d, %d bytes at %s",
                result.width,
                result.height,
                size,
                file.name,
            ),
        )
    }

    // endregion

    // region gallery_publish

    /**
     * The published MediaStore row is queryable and readable back.
     *
     * WHY "readable back" and not "a URI came back": the vivo report was a capture that produced a
     * URI nobody could open. A row that exists but cannot be read is the same bug with a more
     * convincing-looking log line, so this check queries the row and then opens its stream.
     *
     * SKIP rather than FAIL when no capture was made: this check cannot reach a verdict without one,
     * and reporting a FAIL for a missing precondition is how a report stops being trusted.
     */
    private fun checkGalleryPublish(): CheckOutcome {
        val outcome = captureOutcome
            ?: return CheckOutcome.skip("no capture was made in this run, so there is nothing to publish")
        val success = outcome.result as? CaptureResult.Success
            ?: return CheckOutcome.skip("the capture failed, so no gallery row can exist")
        val galleryUri = success.galleryUri
            ?: return CheckOutcome.fail(
                "the capture succeeded but published no gallery row: " +
                    (success.galleryPublishFailure?.toString() ?: "the publisher returned no URI"),
            )

        val size = queryPublishedSize(galleryUri.toString())
        val read = try {
            appContext.contentResolver.openInputStream(galleryUri)?.use { input ->
                input.read(ByteArray(READ_BACK_BYTES))
            } ?: -1
        } catch (security: SecurityException) {
            Log.w(SELF_TEST_TAG, "reading the published row was refused", security)
            return CheckOutcome.fail(
                "the published row exists but reading it back was refused (SecurityException)",
            )
        } catch (error: IOException) {
            Log.w(SELF_TEST_TAG, "reading the published row failed", error)
            return CheckOutcome.fail(
                "the published row exists but could not be opened (${error.javaClass.simpleName})",
            )
        }
        if (read <= 0) {
            return CheckOutcome.fail(
                "the published row exists but opened empty: $galleryUri",
            )
        }
        return CheckOutcome.pass(
            String.format(
                Locale.ROOT,
                "row queryable (%s bytes), %d bytes read back from %s",
                if (size < 0L) "size unknown" else size.toString(),
                read,
                galleryUri,
            ),
        )
    }

    // endregion

    // region storage_permission

    /**
     * On API 28 specifically, whether `WRITE_EXTERNAL_STORAGE` is granted.
     *
     * WHY only API 28: the legacy publish path writes a real file into `Pictures/Sightline` and
     * registers it through `MediaStore.Images.Media.DATA`, and API 29's permission-free
     * `RELATIVE_PATH` columns do not exist before 29. `WRITE_EXTERNAL_STORAGE` is dangerous, grants
     * nothing at install time on 28, and the audit found that the gallery can therefore never work
     * there unless the grant is asked for. This check answers that question on the device where it
     * matters and says "not applicable" everywhere else, instead of pretending to have tested it.
     */
    private fun checkStoragePermission(): CheckOutcome {
        if (Build.VERSION.SDK_INT != LEGACY_GALLERY_API) {
            return CheckOutcome.skip(
                "not applicable: the legacy gallery path only runs on API $LEGACY_GALLERY_API, " +
                    "this device is API ${Build.VERSION.SDK_INT}",
            )
        }
        val granted = ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.WRITE_EXTERNAL_STORAGE,
        ) == PackageManager.PERMISSION_GRANTED
        if (granted) {
            return CheckOutcome.pass("WRITE_EXTERNAL_STORAGE is granted on API 28")
        }
        return CheckOutcome.fail(
            "WRITE_EXTERNAL_STORAGE is not granted on API 28: the gallery publish can never succeed " +
                "there, so a capture stays app-private",
        )
    }

    // endregion

    // region gl_surface

    /**
     * Whether a GLES 3.0 EGL context can be created.
     *
     * WHY informational: no feature needs a GL surface yet - the pass factory that will use one does
     * not exist - so a device that cannot make a 3.0 context is not a defect today. It is recorded
     * because it is the single fact that decides whether the GPU path is even available on the
     * phones this app is actually installed on, and it is cheaper to learn it now than to build the
     * pass factory against a context half the install base cannot create.
     *
     * Nothing is drawn: creating the context is the whole claim. A context that is created and then
     * destroyed in the same check cannot leave anything behind on the compositor.
     */
    private fun checkGlSurface(): CheckOutcome {
        var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
        var contextHandle: EGLContext = EGL14.EGL_NO_CONTEXT
        try {
            display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            if (display == EGL14.EGL_NO_DISPLAY) {
                return CheckOutcome.informational(
                    SelfTestState.SKIP,
                    "no EGL display on this device",
                )
            }
            val version = IntArray(2)
            if (!EGL14.eglInitialize(display, version, 0, version, 1)) {
                return CheckOutcome.informational(
                    SelfTestState.SKIP,
                    String.format(
                        Locale.ROOT,
                        "eglInitialize failed (0x%04x)",
                        EGL14.eglGetError(),
                    ),
                )
            }
            EGL14.eglBindAPI(EGL14.EGL_OPENGL_ES_API)
            val configAttributes = intArrayOf(
                EGL14.EGL_RENDERABLE_TYPE,
                EGL_OPENGL_ES3_BIT,
                EGL14.EGL_SURFACE_TYPE,
                EGL14.EGL_PBUFFER_BIT,
                EGL14.EGL_NONE,
            )
            val configs = arrayOfNulls<EGLConfig>(1)
            val configCount = IntArray(1)
            val choseConfig = EGL14.eglChooseConfig(
                display,
                configAttributes,
                0,
                configs,
                0,
                1,
                configCount,
                0,
            )
            val config = configs[0]
            if (!choseConfig || configCount[0] < 1 || config == null) {
                return CheckOutcome.informational(
                    SelfTestState.SKIP,
                    "no EGL config supports GLES 3.0 on this device",
                )
            }
            val contextAttributes = intArrayOf(
                EGL14.EGL_CONTEXT_CLIENT_VERSION,
                GLES_3_MAJOR_VERSION,
                EGL14.EGL_NONE,
            )
            contextHandle = EGL14.eglCreateContext(
                display,
                config,
                EGL14.EGL_NO_CONTEXT,
                contextAttributes,
                0,
            )
            if (contextHandle == EGL14.EGL_NO_CONTEXT) {
                return CheckOutcome.informational(
                    SelfTestState.SKIP,
                    String.format(
                        Locale.ROOT,
                        "eglCreateContext for GLES 3.0 failed (0x%04x)",
                        EGL14.eglGetError(),
                    ),
                )
            }
            return CheckOutcome.informational(
                SelfTestState.PASS,
                "a GLES 3.0 EGL context was created and released",
            )
        } catch (error: IllegalArgumentException) {
            // Thrown by the EGL bindings themselves on a malformed attribute list.
            Log.w(SELF_TEST_TAG, "EGL probing threw", error)
            return CheckOutcome.informational(
                SelfTestState.SKIP,
                "EGL probing threw ${error.javaClass.simpleName}: ${error.message}",
            )
        } finally {
            if (contextHandle != EGL14.EGL_NO_CONTEXT) {
                EGL14.eglDestroyContext(display, contextHandle)
            }
            if (display != EGL14.EGL_NO_DISPLAY) {
                EGL14.eglTerminate(display)
            }
        }
    }

    // endregion

    // region shared plumbing

    /**
     * Waits for the first analysis frame, polling rather than blocking.
     *
     * A poll on a 40 ms interval is used instead of a latch because the runner may be cancelled by
     * its own timeout, and a suspended `await` on a latch that never completes is a coroutine that
     * holds the camera for the rest of the process's life. `delay` is cancellable; a latch is not.
     */
    private suspend fun awaitFirstFrame(timeoutMs: Long): AnalysisFrame? {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < deadline) {
            val frame = firstFrame.get()
            if (frame != null) return frame
            delay(POLL_INTERVAL_MS)
        }
        return firstFrame.get()
    }

    /**
     * Waits for the detector to publish any result at all.
     *
     * `detect` returns the *previous* result immediately and does its work on a worker thread, so
     * the only honest way to know the engine ran is to watch `lastDetection()` change from null.
     */
    private suspend fun awaitDetection(
        detector: MediaPipeSubjectDetector,
        timeoutMs: Long,
    ): DetectionResult? {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < deadline) {
            val result = detector.lastDetection()
            if (result != null) return result
            delay(POLL_INTERVAL_MS)
        }
        return detector.lastDetection()
    }

    /** True when every corner of [rect] is inside the unit square, in reading order. */
    private fun insideUnitSquare(rect: DetectRect): Boolean =
        rect.left in 0f..1f &&
            rect.top in 0f..1f &&
            rect.right in 0f..1f &&
            rect.bottom in 0f..1f &&
            rect.right >= rect.left &&
            rect.bottom >= rect.top

    private fun facingName(): String = if (session.activeLensFacing == CameraSelector.LENS_FACING_FRONT) {
        "front"
    } else {
        "back"
    }

    /**
     * A deterministic frame with a subject-shaped bright rectangle in it.
     *
     * WHY synthetic frames at all: `coach_scan`, `coach_aligns` and the rotation sweep have to be
     * reproducible, and a photograph of whatever the phone happens to be pointing at is not. The
     * luma pattern is a light rectangle on a dark field, which is the one input every silhouette
     * heuristic and every segmentation model agrees contains a subject.
     *
     * @param subjectCentreX where the rectangle's centre sits across the frame, 0..1.
     * @param subjectCentreY where the rectangle's centre sits down the frame, 0..1.
     */
    private fun syntheticCoachFrame(
        width: Int = SYNTHETIC_WIDTH,
        height: Int = SYNTHETIC_HEIGHT,
        rotationDegrees: Int = 0,
        sensorOrientation: Int = QUARTER_TURN_DEGREES,
        timestampMs: Long = 0L,
        subjectCentreX: Float = 0.5f,
        subjectCentreY: Float = 0.5f,
    ): CoachFrame {
        val luma = ByteArray(width * height)
        val left = ((subjectCentreX - SYNTHETIC_SUBJECT_HALF_WIDTH) * width).toInt()
        val right = ((subjectCentreX + SYNTHETIC_SUBJECT_HALF_WIDTH) * width).toInt()
        val top = ((subjectCentreY - SYNTHETIC_SUBJECT_HALF_HEIGHT) * height).toInt()
        val bottom = ((subjectCentreY + SYNTHETIC_SUBJECT_HALF_HEIGHT) * height).toInt()
        var y = 0
        while (y < height) {
            var x = 0
            while (x < width) {
                val inside = x >= left && x < right && y >= top && y < bottom
                luma[y * width + x] = if (inside) SYNTHETIC_SUBJECT_LUMA else SYNTHETIC_BACKGROUND_LUMA
                x++
            }
            y++
        }
        return CoachFrame(
            width = width,
            height = height,
            luma = luma,
            rotationDegrees = rotationDegrees,
            sensorOrientation = sensorOrientation,
            timestampMs = timestampMs,
        )
    }

    /**
     * The size of a published row, or -1 when the provider will not report one.
     *
     * A query that returns no row is not a failure of this check on its own - some providers answer
     * an open by URI without projecting columns - so the answer is advisory and the read-back below
     * is what decides.
     */
    private fun queryPublishedSize(uri: String): Long {
        return try {
            appContext.contentResolver.query(
                Uri.parse(uri),
                arrayOf(OpenableColumns.SIZE),
                null,
                null,
                null,
            )?.use { cursor ->
                if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getLong(0) else -1L
            } ?: -1L
        } catch (security: SecurityException) {
            Log.w(SELF_TEST_TAG, "querying the published row was refused", security)
            -1L
        }
    }

    // endregion

    private companion object {
        /** How long a cold camera bind is given before it is called a failure. */
        const val TIMEOUT_CAMERA_BIND_MS = 25_000L

        /** Five seconds, as the specification of the check states. */
        const val TIMEOUT_ANALYSIS_FRAMES_MS = 5_000L

        /** Pure inspection of a frame already in hand. */
        const val TIMEOUT_FRAME_SHAPE_MS = 5_000L

        /** Opening a packaged asset; the file itself is a few hundred kilobytes. */
        const val TIMEOUT_DETECTOR_MODEL_MS = 10_000L

        /** A first model load plus one inference, with headroom for a cold CPU delegate. */
        const val TIMEOUT_DETECTOR_RUNS_MS = 10_000L

        /** Pure arithmetic over four frames. */
        const val TIMEOUT_GEOMETRY_MS = 5_000L

        /** Pure coach logic over a scripted sequence. */
        const val TIMEOUT_COACH_MS = 10_000L

        /** Two zoom setter round trips to the camera. */
        const val TIMEOUT_ZOOM_MS = 10_000L

        /** A JPEG written to internal storage plus a MediaStore publish. */
        const val TIMEOUT_CAPTURE_MS = 30_000L

        /** Querying and opening the row the capture just published. */
        const val TIMEOUT_GALLERY_MS = 10_000L

        /** A permission check and an EGL context: no waiting on hardware. */
        const val TIMEOUT_PURE_MS = 5_000L
        const val TIMEOUT_GL_MS = 10_000L

        /** How long the first analysis frame is given, per the check's own contract. */
        const val ANALYSIS_FRAME_WAIT_MS = 5_000L

        /** How long the detector is given to answer. */
        const val DETECTOR_WAIT_MS = 5_000L

        /** Polling interval for both waits. Short enough to measure latency, long enough to be free. */
        const val POLL_INTERVAL_MS = 40L

        /** The asset the detector loads. Mirrors `MediaPipeSubjectDetector`'s private constant. */
        const val DETECTOR_MODEL_ASSET = "selfie_segmenter.tflite"

        /** Enough bytes to prove the asset is a real file rather than a zero-length placeholder. */
        const val MODEL_HEADER_BYTES = 16

        /** The only API level whose gallery publish needs a runtime storage grant. */
        const val LEGACY_GALLERY_API = 28

        /** The command name the coach emits when the user is aligned. */
        const val CAPTURE_COMMAND_NAME = "Capture"

        /** Frames replayed through the coach to decide whether it fires exactly once. */
        const val ALIGN_FRAME_COUNT = 12

        /** Spacing between the replayed frames, in milliseconds; 30 fps. */
        const val ALIGN_FRAME_INTERVAL_MS = 33L

        /** Where the lens is left after the zoom check. */
        const val DEFAULT_ZOOM_RATIO = 1f

        /** A rotation step of the pixel grid. */
        const val QUARTER_TURN_DEGREES = 90

        /** The synthetic frame's size: small enough to build in microseconds, big enough to be real. */
        const val SYNTHETIC_WIDTH = 96
        const val SYNTHETIC_HEIGHT = 96

        /** The synthetic subject: a centred block covering a third of the frame's width. */
        const val SYNTHETIC_SUBJECT_HALF_WIDTH = 0.18f
        const val SYNTHETIC_SUBJECT_HALF_HEIGHT = 0.30f

        /** Luma values: a light subject on a dark field, both far from the mid-grey midpoint. */
        val SYNTHETIC_SUBJECT_LUMA: Byte = 0xC8.toByte()
        val SYNTHETIC_BACKGROUND_LUMA: Byte = 0x20.toByte()

        /** The known rect pushed through the projection: a centred square half the frame wide. */
        const val PROJECTION_TARGET_LEFT = 0.25f
        const val PROJECTION_TARGET_TOP = 0.25f
        const val PROJECTION_TARGET_RIGHT = 0.75f
        const val PROJECTION_TARGET_BOTTOM = 0.75f

        /** Bytes read back from the published row: enough to prove it opens and has content. */
        const val READ_BACK_BYTES = 16

        /** `EGL_OPENGL_ES3_BIT_KHR`, spelled out because it is not in every `EGL14` build. */
        const val EGL_OPENGL_ES3_BIT = 0x0040

        /** The GLES major version the EGL context is asked for. */
        const val GLES_3_MAJOR_VERSION = 3
    }
}
