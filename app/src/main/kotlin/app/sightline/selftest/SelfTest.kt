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
import java.util.concurrent.TimeUnit
import java.util.concurrent.CountDownLatch
import android.os.Looper
import android.os.Handler
import android.provider.OpenableColumns
import android.util.Log
import androidx.camera.core.CameraSelector
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import app.sightline.camera.analysis.AnalysisFrame
import app.sightline.camera.photo.PhotoArea
import app.sightline.camera.photo.PhotoCut
import app.sightline.camera.session.CameraSession
import app.sightline.camera.session.CaptureController
import app.sightline.camera.session.CaptureOutcome
import app.sightline.camera.session.CaptureResult
import app.sightline.coach.detect.DetectRect
import app.sightline.coach.detect.PersonFinder
import app.sightline.coach.find.CropModel
import app.sightline.coach.find.SceneFrameFinder
import app.sightline.coach.loop.FindRequest
import app.sightline.coach.loop.SceneView
import app.sightline.coach.scene.GrayImage
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.util.Locale
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withContext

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
    const val PERSON_MODEL = "person_model"
    const val CROP_MODEL = "crop_model"
    const val COACH_LOOK = "coach_look"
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
        PERSON_MODEL,
        CROP_MODEL,
        COACH_LOOK,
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
 */
class SelfTest(
    context: Context,
    private val previewView: PreviewView,
    lifecycleOwner: LifecycleOwner,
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
        SelfTestCheck(SelfTestIds.PERSON_MODEL, TIMEOUT_MODEL_MS) { checkPersonModel() },
        SelfTestCheck(SelfTestIds.CROP_MODEL, TIMEOUT_MODEL_MS) { checkCropModel() },
        SelfTestCheck(SelfTestIds.COACH_LOOK, TIMEOUT_MODEL_MS) { checkCoachLook() },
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
            // stop() has the same main-thread requirement as start(); a teardown that throws here
            // would leak the sensor for the rest of the process.
            runOnMainBlocking { session.stop() }
        } catch (error: IllegalStateException) {
            // A session that has already been torn down has nothing left to give back. Logged
            // rather than swallowed, because a teardown that throws is worth knowing about.
            Log.w(SELF_TEST_TAG, "releasing the camera session failed: " + error.javaClass.name)
        }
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
        // CameraSession.start() asserts it is on the main thread - the runner drives every check
        // from Dispatchers.Default, and the first device run failed here with
        // "Not in application's main thread" before a single frame arrived.
        withContext(Dispatchers.Main) { session.start() }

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

    // region models

    /** The person model loads and answers, on a picture with nobody in it. */
    private fun checkPersonModel(): CheckOutcome {
        val finder = PersonFinder(appContext)
        try {
            val started = SystemClock.elapsedRealtime()
            val seen = finder.find(TestPicture)
                ?: return if (finder.works) {
                    CheckOutcome.pass("answered in ${SystemClock.elapsedRealtime() - started} ms, nobody found in the test picture")
                } else {
                    CheckOutcome.fail("the person model could not be opened or run")
                }
            return CheckOutcome.pass("answered in ${SystemClock.elapsedRealtime() - started} ms with $seen")
        } finally {
            finder.close()
        }
    }

    /** The photo model gives the same ratings here as on the computer it was trained on. */
    private fun checkCropModel(): CheckOutcome {
        val model = CropModel(appContext)
        try {
            val first = model.rate(TestPicture, TestPicture.BOXES)
                ?: return CheckOutcome.fail("the photo model could not be opened or run")
            val started = SystemClock.elapsedRealtime()
            model.rate(TestPicture, TestPicture.BOXES)
            val took = SystemClock.elapsedRealtime() - started
            val ratings = (first.framing + first.worth).toList()
            val off = ratings.indices.maxOf { abs(ratings[it] - TestPicture.RATINGS[it]) }
            val said = ratings.joinToString { String.format(Locale.ROOT, "%.3f", it) }
            return if (off < 0.02f) {
                CheckOutcome.pass("same ratings as in training ($said), $took ms")
            } else {
                CheckOutcome.fail("ratings differ from training by $off: $said")
            }
        } finally {
            model.close()
        }
    }

    // endregion

    // region coach_look

    /** The coach looks at a real camera picture and answers, with a box or with "nothing here". */
    private suspend fun checkCoachLook(): CheckOutcome {
        val answer = CompletableDeferred<CheckOutcome>()
        // A picture's colours can only be read while the camera is handing it over.
        session.setAnalyzer { frame -> if (!answer.isCompleted) answer.complete(look(frame)) }
        return withTimeoutOrNull(COACH_LOOK_WAIT_MS) { answer.await() }
            ?: CheckOutcome.skip("no camera picture arrived to look at")
    }

    private fun look(frame: AnalysisFrame): CheckOutcome {
        val gray = GrayImage.fromLuma(frame.luma, frame.width, frame.height, frame.rotationDegrees)
            ?: return CheckOutcome.fail("the camera picture could not be read")
        if (frame.colour(CropModel.SIDE) == null) {
            return CheckOutcome.fail("the camera picture came without colour, which the models need")
        }
        val people = PersonFinder(appContext)
        val model = CropModel(appContext)
        try {
            val scene = object : SceneView {
                override val gray = gray
                override val subject by lazy { people.find(this) }
                override fun colour(size: Int) = frame.colour(size)
            }
            val request = FindRequest(DetectRect(0f, 0f, 1f, 1f), null)
            val finder = SceneFrameFinder(model)
            val person = scene.subject
            finder.find(scene, request)
            val started = SystemClock.elapsedRealtime()
            val box = finder.find(scene, request)
            val took = SystemClock.elapsedRealtime() - started
            val worth = model.rate(scene, listOf(DetectRect(0f, 0f, 1f, 1f)))?.worth?.first()
                ?: return CheckOutcome.fail("the photo model could not be opened or run")
            return CheckOutcome.pass("looked in $took ms, person=$person, box=${box ?: "nothing good here"}, worth=$worth")
        } catch (failure: RuntimeException) {
            return CheckOutcome.fail("looking failed: " + failure.javaClass.name + ": " + failure.message)
        } finally {
            people.close()
            model.close()
        }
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
        val outcome = controller.captureDetailed(
            PhotoCut { photo -> PhotoArea.middle(1f, photo.width, photo.height) },
        )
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
        if (result.cutFailed || abs(result.width - result.height) > 2) {
            return CheckOutcome.fail("asked for a square part but got ${result.width}x${result.height}")
        }
        if (result.originalUri == result.uri || !File(result.originalUri.path.orEmpty()).exists()) {
            return CheckOutcome.fail("the whole picture was not kept next to the framed part")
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
            // Before Android 10 reading needs a permission of its own, which the app has no use for.
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                return CheckOutcome.skip("the photo is in the gallery; this Android only lets the gallery read it back")
            }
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

    private fun facingName(): String =
        if (session.activeLensFacing == CameraSelector.LENS_FACING_FRONT) "front" else "back"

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

        /** Opening a packaged model and running it once on a slow phone. */
        const val TIMEOUT_MODEL_MS = 20_000L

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

    /** Opening both models for the first time takes seconds on a slow phone. */
    const val COACH_LOOK_WAIT_MS = 20_000L

        /** Polling interval. Short enough to measure latency, long enough to be free. */
        const val POLL_INTERVAL_MS = 40L

        /** The only API level whose gallery publish needs a runtime storage grant. */
        const val LEGACY_GALLERY_API = 28

        /** Where the lens is left after the zoom check. */
        const val DEFAULT_ZOOM_RATIO = 1f

        /** Bytes read back from the published row: enough to prove it opens and has content. */
        const val READ_BACK_BYTES = 16

        /** `EGL_OPENGL_ES3_BIT_KHR`, spelled out because it is not in every `EGL14` build. */
        const val EGL_OPENGL_ES3_BIT = 0x0040

        /** The GLES major version the EGL context is asked for. */
        const val GLES_3_MAJOR_VERSION = 3
    }
}

/** A quarter turn in degrees: the only rotations an analysis frame can legally report. */
private const val QUARTER_TURN_DEGREES: Int = 90

/**
 * Runs [block] on the main thread and waits for it, from a background thread.
 *
 * WHY this exists rather than a coroutine: [SelfTest.release] is called from a `finally` in the
 * runner, which may itself be running while the coroutine that owns the run is being cancelled —
 * `withContext` would refuse to run at that point, and the sensor would never be released. A
 * posted block plus a latch always runs, which is what a teardown needs.
 */
private fun runOnMainBlocking(block: () -> Unit) {
    if (Looper.myLooper() == Looper.getMainLooper()) {
        block()
        return
    }
    val latch = CountDownLatch(1)
    Handler(Looper.getMainLooper()).post {
        try {
            block()
        } finally {
            latch.countDown()
        }
    }
    // A bounded wait: an unbounded one turns a stuck main thread into a hung self-test.
    latch.await(5, TimeUnit.SECONDS)
}

/** A made-up picture and how the trained model rates three boxes of it on a computer: framing, then worth. */
private object TestPicture : SceneView {
    override val gray = GrayImage(64, 64, FloatArray(64 * 64))
    override val subject: DetectRect? = null

    override fun colour(size: Int): IntArray = IntArray(size * size) { i ->
        val x = i % size
        val y = i / size
        val disc = (x - 120) * (x - 120) + (y - 90) * (y - 90) < 3600
        (((x * 3 + y) % 256) shl 16) or (((x + y * 2) % 256) shl 8) or (if (disc) 240 else 30)
    }

    val BOXES = listOf(
        DetectRect(0f, 0f, 1f, 1f),
        DetectRect(0.1f, 0.1f, 0.7f, 0.7f),
        DetectRect(0.3f, 0.4f, 0.9f, 1f),
    )
    val RATINGS = floatArrayOf(0.4749f, -0.6170f, -1.4684f, -0.1529f, -0.4518f, -1.1839f)
}
