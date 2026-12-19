package app.sightline.coach.detect

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.util.Log
import app.sightline.coach.CoachFrame
import app.sightline.coach.SubjectDetector
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.framework.image.ByteBufferExtractor
import com.google.mediapipe.framework.image.MPImage
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.core.Delegate
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.imagesegmenter.ImageSegmenter
import com.google.mediapipe.tasks.vision.imagesegmenter.ImageSegmenterResult
import java.io.Closeable
import java.io.FileNotFoundException
import java.io.IOException
import java.nio.FloatBuffer
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Which detector the composition root should build.
 *
 * WHY an enum and not a nullable class reference: the root decides *before* it has a
 * `Context`-owning object to look at, and the decision is a property of the build and the
 * device (is the model asset packaged, is an ML Kit runtime usable), not of any instance.
 * An enum keeps the decision a value that can be asserted in a plain JVM test - see
 * [chooseDetector] and `DetectorSelectionTest`.
 *
 * [NONE] is a legitimate answer and not an error: a build that shipped without the model
 * asset and on a device with no ML Kit runtime still runs the camera, it just runs it
 * without a subject finder. That is strictly better than refusing to open the camera.
 */
enum class DetectorKind {

    /** MediaPipe Tasks Vision person segmentation: bundled, offline, real person class. */
    MEDIAPIPE_PERSON,

    /** ML Kit bundled object detection: no person class, largest-object heuristic. */
    MLKIT_OBJECT,

    /** No detector at all: the coach runs, but [SubjectDetector.detect] is never consulted. */
    NONE,
}

/**
 * The order in which detectors are preferred, best first, ending in [DetectorKind.NONE].
 *
 * WHY this is a public value and not an implementation detail of [chooseDetector]: the
 * preference order *is* the product decision this file exists to record - "MediaPipe is the
 * default, ML Kit is the fallback, nothing is the last resort". Exposing it lets a test
 * assert the order directly, so a future edit that quietly promotes ML Kit back to the
 * default fails a test instead of shipping.
 */
val DETECTOR_PREFERENCE_ORDER: List<DetectorKind> = listOf(
    DetectorKind.MEDIAPIPE_PERSON,
    DetectorKind.MLKIT_OBJECT,
    DetectorKind.NONE,
)

/**
 * Picks the detector to build from what the build and the device actually offer.
 *
 * Pure by construction: two booleans in, one enum out, no clock, no I/O, no Android type in
 * the signature. That is what lets `DetectorSelectionTest` run on a plain JVM.
 *
 * The rule, in [DETECTOR_PREFERENCE_ORDER] order:
 *
 * 1. **[DetectorKind.MEDIAPIPE_PERSON] whenever [hasMediaPipeAssets]** - the model asset is
 *    packaged in the APK, so this path needs no network, no Play services and no first-run
 *    download, and it is the only path that segments *people* rather than guessing at
 *    "prominent object". Nothing outranks it.
 * 2. **[DetectorKind.MLKIT_OBJECT] otherwise, when [hasPlayServices]** - degraded, but
 *    still a detector: the bundled object-detection model has no person class, so this is
 *    the largest-prominent-object heuristic. It exists so that a build missing the
 *    MediaPipe asset degrades to a worse detector rather than to no detector.
 * 3. **[DetectorKind.NONE] otherwise.**
 *
 * WHY [hasPlayServices] gates the ML Kit branch at all, given that the bundled
 * `com.google.mlkit:object-detection` artifact does not itself need Google Play services:
 * the flag is a deliberate over-requirement. The only ML Kit path that could *replace*
 * object detection is subject segmentation, and that flavour is unbundled and does need
 * Play services plus a model download. Requiring the flag here means the fallback can
 * never silently start depending on an unbundled model, and it leaves the call site one
 * boolean to flip if the fallback is ever upgraded. The cost is that a device without Play
 * services loses the object detector too; that is the conservative direction, because a
 * Play-services-less device is exactly where an unbundled download would fail at runtime
 * rather than at build time.
 *
 * @param hasMediaPipeAssets true when `assets/selfie_segmenter.tflite` is packaged in the
 *   APK (see [MediaPipeSubjectDetector.MODEL_ASSET_PATH]).
 * @param hasPlayServices true when the app may rely on an ML Kit runtime on this device.
 * @return the detector to build.
 */
fun chooseDetector(hasMediaPipeAssets: Boolean, hasPlayServices: Boolean): DetectorKind = when {
    hasMediaPipeAssets -> DetectorKind.MEDIAPIPE_PERSON
    hasPlayServices -> DetectorKind.MLKIT_OBJECT
    else -> DetectorKind.NONE
}

/**
 * The real subject detector: MediaPipe Tasks Vision person segmentation, throttled, fail-soft.
 *
 * This is the default detector for Sightline; [MlKitSubjectDetector] is kept as the fallback
 * for a build or device where this one cannot run. [chooseDetector] is the decision, and it
 * prefers this class unconditionally when the model asset is packaged.
 *
 * ## Which MediaPipe API, and why this one
 *
 * MediaPipe Tasks Vision ships two APIs that could answer "where is the person":
 *
 *  - **[ImageSegmenter] with the selfie/person segmenter** (chosen). It returns a
 *    per-pixel foreground confidence mask for *person*, and the box is the bounding box of
 *    the confident pixels. It handles the case a framing coach actually sees most: a person
 *    who fills the frame and is cropped at the waist, at the shoulders, or half out of
 *    shot. The silhouette is what it segments, so a cropped person still has a real,
 *    well-defined extent. The model is also small (see [MODEL_SIZE_BYTES]) and its output
 *    is a mask in the same aspect as the input, so the mask's own pixel coordinates
 *    normalise directly into the frame's.
 *  - **[com.google.mediapipe.tasks.vision.poselandmarker.PoseLandmarker]**. This gives a
 *    box with less arithmetic - the landmarks are already normalised - and on a
 *    full-body subject it is arguably the more direct answer. It was rejected because a
 *    pose model reports all 33 landmarks whether or not they are visible, with a
 *    `visibility` score; for a torso-only or close-up subject the hips, knees and ankles
 *    are extrapolated, and the resulting bounding box either balloons past the frame or
 *    jitters frame to frame. That is the wrong failure mode for a coach that smooths the
 *    box over time: extrapolated landmarks look like real subject motion. The full pose
 *    model is also ~38x larger than the segmenter.
 *
 * Segmentation costs one extra step - the mask has to be bounded - which is
 * [maskToBox], a pure function over the mask's float buffer.
 *
 * ## The model is a build asset, not a code artifact
 *
 * MediaPipe loads the model from the APK's `assets/`, by name, at
 * `ImageSegmenter.createFromOptions` time. The file must be placed at:
 *
 * ```
 * coach/src/main/assets/selfie_segmenter.tflite
 * ```
 *
 * Download it (verified reachable and byte-identical in size on 2026-12-19) from:
 *
 * ```
 * https://storage.googleapis.com/mediapipe-models/image_segmenter/selfie_segmenter/float16/latest/selfie_segmenter.tflite
 * ```
 *
 * Size: 249,537 bytes (about 244 KiB). License: Apache-2.0 (the model card is published by
 * Google with the MediaPipe model set). `float16` is the quantised variant and is what
 * MediaPipe's own Android sample uses for this model.
 *
 * ## Why a missing asset returns null instead of throwing
 *
 * The asset is the one part of this class that no Kotlin compiler and no unit test can
 * guarantee: it is a file in the APK, put there by whoever wired up the module's assets.
 * If it is absent, `ImageSegmenter.createFromOptions` throws, and this class sits on the
 * camera's analysis path - an escaping throw does not lose one detection, it tears down the
 * analyser and with it the preview, so a packaging mistake would look like "the camera is
 * broken" rather than "the subject finder is missing". So the asset is probed exactly once,
 * on the first [detect] call, off the main thread; if it is missing, this class logs one
 * warning naming the asset and the download URL, and from then on answers null forever
 * without touching MediaPipe again. One log line, no per-frame cost, no crash. The camera
 * keeps working and the coach simply has no subject, which is the state the coach already
 * handles (see [SubjectDetector]).
 *
 * ## Threading and the throttle
 *
 * [SubjectDetector.detect] is called once per preview frame on the analysis thread and must
 * not block, but `ImageSegmenter.segment` is synchronous. So [detect] never calls it: it
 * decides whether a run is allowed, takes a *copy* of the frame's pixels, hands the copy to
 * a single background thread, and returns the previous rectangle. Results therefore lag the
 * frame by at most one throttle interval, exactly as [MlKitSubjectDetector] does.
 *
 * The copy is necessary, not defensive: [CoachFrame.luma] is borrowed and the camera module
 * may reuse or release it as soon as the analysis callback returns, so a worker thread that
 * read it later would race. Copying is one `System.arraycopy` on the analysis thread (about
 * 300 KB at 640x480); everything else - the ARGB conversion, the rotation, the inference,
 * the mask scan - happens on the worker.
 *
 * The throttle is the same one, measured the same way: at most one run per [minIntervalMs]
 * (100 ms, i.e. 10 per second), measured on [CoachFrame.timestampMs] rather than a clock of
 * this class's own, through [shouldRun] so that the backwards-clock rule is shared rather
 * than reimplemented. Between runs, and while a run is in flight, [detect] returns the last
 * known rectangle instead of null, because null means "no subject" to the controller and
 * would make it re-seed its smoothing every frame.
 *
 * ## Buffers
 *
 * Three buffers are allocated once and reused while the frame geometry stays the same: the
 * luma copy, an `IntArray` of ARGB pixels, and the [Bitmap] the pixels are written into
 * (plus a second [Bitmap] holding the rotated copy, when the frame needs rotating). At
 * 640x480 that is roughly 300 KB + 1.2 MB + 1.2 MB that do not churn ten times a second.
 *
 * ## The rotation assumption
 *
 * [CoachFrame.rotationDegrees] is the clockwise rotation that makes the buffer upright for
 * the current display. This class applies it *itself*, with an `android.graphics.Matrix`,
 * before handing the image to MediaPipe - so MediaPipe always sees an upright image and
 * never applies a rotation of its own. Two consequences, and both are the same convention
 * [MlKitSubjectDetector] ends up with through [normaliseUpright]:
 *
 *  1. The mask comes back in the upright image's space, with the upright image's aspect, so
 *     its pixel coordinates are normalised by the *mask's* own width and height
 *     ([normalise]), not by the buffer's. For a 90 or 270 degree rotation those are the
 *     swapped dimensions, which is exactly what [normaliseUpright] does for the ML Kit path.
 *  2. The returned rectangle is therefore in the upright frame's normalised space - the
 *     same space as [app.sightline.coach.score.SceneFeatures.subjectBounds] and the scanned
 *     target box, and the same space [MlKitSubjectDetector] reports in. Nothing downstream
 *     can tell the two detectors apart, which is the point.
 *
 * Mirroring is not applied. [CoachFrame] carries no front-camera flag, so there is nothing
 * to key it on; the previous detector made the same choice. If a mirror flag is added to
 * the frame, this class and [MlKitSubjectDetector] must both apply it, or neither.
 *
 * ## What is deliberately not closed
 *
 * The [MPImage] built from the reusable [Bitmap] is not closed. `MPImage.close()` decrements
 * a reference count and, at zero, closes its containers - and `BitmapImageContainer.close()`
 * calls `Bitmap.recycle()`. Closing it would destroy the bitmap this class is about to
 * write the next frame into. Nothing leaks: the container is a plain object holding a
 * bitmap reference, so the garbage collector reclaims it.
 *
 * ## Lifetime
 *
 * Construction is cheap and does no work. The model is loaded lazily, on the worker thread,
 * on the first frame that gets past the throttle - so app start never pays for it, and a
 * detector that is constructed and closed without seeing a frame never loads it at all. The
 * owner must call [close] from the lifecycle callback that releases the camera.
 *
 * @param context any `Context`; only its application context is retained, so an `Activity`
 *   passed here cannot be leaked by a detector that outlives it.
 * @param minIntervalMs minimum spacing between detection runs, in milliseconds. Defaults to
 *   [DEFAULT_MIN_INTERVAL_MS]; a negative or zero value disables the throttle.
 * @param modelAssetPath asset path of the segmenter model. Exposed for tests and for a
 *   future model swap; production callers take the default.
 */
class MediaPipeSubjectDetector(
    context: Context,
    val minIntervalMs: Long = DEFAULT_MIN_INTERVAL_MS,
    private val modelAssetPath: String = MODEL_ASSET_PATH,
) : SubjectDetector, Closeable {

    /**
     * The application context.
     *
     * WHY: this object can outlive the screen that created it (it is closed from a camera
     * lifecycle callback, which can run after the activity's window is gone), and holding a
     * plain `Context` there is how a camera detector leaks an Activity.
     */
    private val appContext: Context = context.applicationContext ?: context

    /**
     * True when the model asset is packaged in the APK.
     *
     * Probed once, on first use, and memoised by `lazy`'s synchronisation: the answer cannot
     * change for the life of the process, and re-probing per frame would open the asset ten
     * times a second. This is also what makes the missing-asset warning appear exactly once.
     */
    private val assetPresent: Boolean by lazy { probeAsset() }

    /**
     * The MediaPipe segmenter, created on first use, or null when it could not be created.
     *
     * WHY lazy: `createFromOptions` reads the model asset and initialises the native task,
     * which is tens to hundreds of milliseconds - not work for the main thread during
     * activity creation. WHY nullable rather than throwing: a failure here is the
     * missing-asset or unsupported-device path, and both mean "no subject", not "crash".
     * `lazy` is synchronised by default, so two frames racing on the first call get one
     * segmenter, not two.
     */
    private val segmenterDelegate: Lazy<ImageSegmenter?> = lazy { createSegmenter() }

    /** The last result the engine produced, or null before the first successful run. */
    private val lastResult: AtomicReference<DetectionResult?> = AtomicReference(null)

    /**
     * True while an inference is in flight.
     *
     * WHY this exists on top of the interval throttle: inference is synchronous on the
     * worker thread and can outlast the throttle interval on a cold model load. Without this
     * flag a second frame would be queued behind the first, and a queue on the analysis path
     * is how a preview turns into a slideshow. One at a time, drop the rest.
     */
    private val inFlight: AtomicBoolean = AtomicBoolean(false)

    /**
     * Frame timestamp of the last accepted run, or [Long.MIN_VALUE] for "never".
     *
     * Written and read on the analysis thread; `@Volatile` so the worker's store of a result
     * is visible to the next [detect] call without a lock.
     */
    @Volatile
    private var lastRunMs: Long = Long.MIN_VALUE

    /** Reused copy of the frame's luma plane, sized for the frame it was made for. */
    private var lumaCopy: ByteArray? = null

    /** Reused ARGB scratch for the luma-to-grey conversion, sized to the frame's pixel count. */
    private var pixelScratch: IntArray? = null

    /** Reused bitmap the ARGB scratch is written into, at the frame's unrotated dimensions. */
    private var argbBitmap: Bitmap? = null

    /** Reused upright bitmap and the canvas that rotates into it, sized for the last frame. */
    private var uprightSurface: UprightSurface? = null

    /** Rotation matrix, reused; only its contents change per frame. */
    private val rotationMatrix: Matrix = Matrix()

    /** Paint for the rotation draw. Unfiltered is correct for quarter turns. */
    private val rotationPaint: Paint = Paint()

    /**
     * Where inference runs.
     *
     * A single thread: inference is CPU-bound and must not compete with the analysis thread,
     * and a single thread also gives the reused bitmaps a single owner. A named daemon
     * thread so it never keeps the JVM alive and shows up as this detector in a thread dump.
     */
    private val worker: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, WORKER_THREAD_NAME).apply { isDaemon = true }
    }

    /**
     * Finds the subject in [frame], or returns the previous finding.
     *
     * Never blocks and never throws. Returns null when there is no subject *and* nothing has
     * been found yet; between runs it returns the last rectangle, which is at most
     * [minIntervalMs] old.
     */
    override fun detect(frame: CoachFrame): DetectRect? {
        val cached = lastResult.get()?.bounds

        if (!frame.isComplete) {
            Log.w(TAG, "incomplete frame, skipping detection: $frame")
            return cached
        }
        if (!assetPresent) {
            // Already logged, once, by probeAsset(). Nothing here can succeed, so do not
            // start a run, do not touch MediaPipe, and do not throw.
            return cached
        }
        if (!shouldRun(lastRunMs, frame.timestampMs, minIntervalMs)) {
            return cached
        }
        if (!inFlight.compareAndSet(false, true)) {
            return cached
        }
        lastRunMs = frame.timestampMs

        val luma = try {
            copyLuma(frame)
        } catch (e: Exception) {
            Log.w(TAG, "could not copy the frame (${e.javaClass.name})", e)
            inFlight.set(false)
            return cached
        } catch (e: LinkageError) {
            Log.w(TAG, "could not copy the frame (${e.javaClass.name})", e)
            inFlight.set(false)
            return cached
        }

        try {
            worker.execute { runDetection(frame, luma) }
        } catch (e: RejectedExecutionException) {
            // The detector has been closed; the stream is ending. Not an error.
            Log.w(TAG, "detector closed, dropping frame (${e.javaClass.name})", e)
            inFlight.set(false)
        }

        return cached
    }

    /**
     * The most recent result, including its source and timestamp, for diagnostics.
     *
     * Null before the first run completes. The controller does not need this - it decides on
     * [detect] alone - but a bug report that can say "MediaPipe said 0.87 at t=1834ms" is
     * worth the two fields.
     */
    fun lastDetection(): DetectionResult? = lastResult.get()

    /**
     * Releases the segmenter and the worker thread.
     *
     * Safe to call more than once, and safe to call without ever having detected anything:
     * the lazily created segmenter is only closed if it was actually created, so closing
     * never forces a model load just to tear it down.
     *
     * The bitmaps are dropped rather than recycled. A run may still be in flight when this
     * returns (`shutdown` does not wait), and recycling a bitmap underneath it would turn a
     * clean shutdown into a crash; the garbage collector reclaims them.
     */
    override fun close() {
        inFlight.set(false)
        if (segmenterDelegate.isInitialized()) {
            val segmenter = segmenterDelegate.value
            if (segmenter != null) {
                try {
                    segmenter.close()
                } catch (e: RuntimeException) {
                    Log.w(TAG, "close() failed (${e.javaClass.name})", e)
                } catch (e: LinkageError) {
                    Log.w(TAG, "close() failed (${e.javaClass.name})", e)
                }
            }
        }
        worker.shutdown()
        argbBitmap = null
        uprightSurface = null
        pixelScratch = null
        lumaCopy = null
    }

    /**
     * Probes for the model asset and logs the one warning this class ever emits for it.
     *
     * See the class KDoc for why a missing asset is not an exception. The log names the
     * asset and the URL so that the fix is in the log line, not in a wiki.
     */
    private fun probeAsset(): Boolean {
        return try {
            appContext.assets.open(modelAssetPath).use {
                Log.i(TAG, "person segmenter model present: $modelAssetPath")
                true
            }
        } catch (e: FileNotFoundException) {
            Log.w(
                TAG,
                "person segmenter model asset '$modelAssetPath' is missing; the subject " +
                    "detector will report no subject. Download it from " +
                    "$MODEL_DOWNLOAD_URL and place it at coach/src/main/assets/" +
                    modelAssetPath + " (${e.javaClass.name})",
                e,
            )
            false
        } catch (e: IOException) {
            Log.w(TAG, "could not open model asset '$modelAssetPath' (${e.javaClass.name})", e)
            false
        }
    }

    /**
     * Builds the segmenter, or returns null when it cannot be built.
     *
     * Both failure modes are expected on a real device population, not exceptional: a
     * missing asset (see [probeAsset]) and a runtime that refuses to initialise the task.
     * Neither may escape - this runs on the worker thread of the camera's analysis path.
     */
    private fun createSegmenter(): ImageSegmenter? {
        if (!assetPresent) {
            return null
        }
        return try {
            val baseOptions = BaseOptions.builder()
                .setModelAssetPath(modelAssetPath)
                // CPU, not GPU: the GPU delegate needs an OpenGL context owned by the
                // calling thread and gives no benefit for a 256x256 input, while its
                // initialisation failures are the most common device-specific crash in
                // MediaPipe on Android.
                .setDelegate(Delegate.CPU)
                .build()
            val options = ImageSegmenter.ImageSegmenterOptions.builder()
                // IMAGE mode, not LIVE_STREAM: this class does its own throttling and its
                // own threading, so it wants a synchronous call it can make on its own
                // worker. LIVE_STREAM would deliver results on MediaPipe's thread and make
                // this class's single-buffer reuse unsafe.
                .setRunningMode(RunningMode.IMAGE)
                .setBaseOptions(baseOptions)
                // Confidence masks, not the category mask: the confidence is what lets
                // maskToBox threshold at a stated level and report a real mean score.
                .setOutputCategoryMask(false)
                .setOutputConfidenceMasks(true)
                .build()
            ImageSegmenter.createFromOptions(appContext, options)
        } catch (e: RuntimeException) {
            Log.w(TAG, "segmenter could not be created (${e.javaClass.name})", e)
            null
        } catch (e: LinkageError) {
            // The MediaPipe artifact is missing from the runtime classpath.
            Log.w(TAG, "MediaPipe unavailable (${e.javaClass.name})", e)
            null
        }
    }

    /**
     * Copies the frame's luma plane so the worker thread can read it after [detect] returns.
     *
     * See the class KDoc for why the copy is required and why it is the only work done on
     * the analysis thread.
     */
    private fun copyLuma(frame: CoachFrame): ByteArray {
        val required = frame.pixelCount
        var copy = lumaCopy
        if (copy == null || copy.size != required) {
            copy = ByteArray(required)
            lumaCopy = copy
        }
        System.arraycopy(frame.luma, 0, copy, 0, required)
        return copy
    }

    /**
     * One detection run, on [worker].
     *
     * Everything is defensive: this is the last place an unexpected shape from the engine
     * could escape onto a thread with no caller to catch it. A failed run leaves the previous
     * result in place rather than clearing it - a transient inference failure is not evidence
     * that the subject has gone.
     */
    private fun runDetection(frame: CoachFrame, luma: ByteArray) {
        try {
            val segmenter = segmenterDelegate.value
            if (segmenter == null) {
                lastResult.set(emptyResult(frame))
                return
            }
            val upright = toUprightBitmap(luma, frame)
            // Not closed: see "What is deliberately not closed" in the class KDoc. Closing
            // would recycle the bitmap this class reuses for the next frame.
            val mpImage: MPImage = BitmapImageBuilder(upright).build()
            val result: ImageSegmenterResult = segmenter.segment(mpImage)
            lastResult.set(toDetectionResult(result, frame))
        } catch (e: Exception) {
            Log.w(TAG, "segmentation failed (${e.javaClass.name})", e)
        } catch (e: LinkageError) {
            Log.w(TAG, "segmentation failed (${e.javaClass.name})", e)
        } finally {
            inFlight.set(false)
        }
    }

    /**
     * Converts the luma copy to an upright ARGB bitmap, reusing every buffer it can.
     *
     * The frame carries luminance only, so the grey value is written into all three colour
     * channels with an opaque alpha: the model sees the same contrast it would have seen
     * from a colour camera pointed at the same scene, which is all a person silhouette needs.
     */
    private fun toUprightBitmap(luma: ByteArray, frame: CoachFrame): Bitmap {
        val count = frame.pixelCount
        var scratch = pixelScratch
        if (scratch == null || scratch.size != count) {
            scratch = IntArray(count)
            pixelScratch = scratch
        }
        var index = 0
        while (index < count) {
            // `and 0xFF`: a Kotlin Byte is signed, so 255 reads back as -1.
            val grey = luma[index].toInt() and 0xFF
            scratch[index] = OPAQUE_ALPHA or (grey shl 16) or (grey shl 8) or grey
            index++
        }

        val source = sourceBitmapFor(frame.width, frame.height)
        source.setPixels(scratch, 0, frame.width, 0, 0, frame.width, frame.height)

        return rotateToUpright(source, frame)
    }

    /**
     * The reusable unrotated ARGB bitmap, allocated or reallocated for [width] x [height].
     *
     * Only reached with new dimensions when the analysis stream restarts, so this is once per
     * stream rather than once per frame.
     */
    private fun sourceBitmapFor(width: Int, height: Int): Bitmap {
        val existing = argbBitmap
        if (existing != null && existing.width == width && existing.height == height) {
            return existing
        }
        existing?.recycle()
        val created = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        argbBitmap = created
        return created
    }

    /**
     * Applies [CoachFrame.rotationDegrees] so MediaPipe sees an upright image.
     *
     * See "The rotation assumption" in the class KDoc. Rotating here rather than through
     * `ImageProcessingOptions` keeps the mask in the same space as the bitmap this class
     * already owns, and means the returned rectangle needs no un-rotation afterwards.
     */
    private fun rotateToUpright(source: Bitmap, frame: CoachFrame): Bitmap {
        val quarterTurns = quarterTurnsOf(frame.rotationDegrees)
        if (quarterTurns == 0) {
            return source
        }
        val swapped = quarterTurns == 1 || quarterTurns == 3
        val targetWidth = if (swapped) source.height else source.width
        val targetHeight = if (swapped) source.width else source.height

        val surface = uprightSurfaceFor(targetWidth, targetHeight)
        rotationMatrix.reset()
        rotationMatrix.postRotate(frame.rotationDegrees.toFloat())
        surface.canvas.drawBitmap(source, rotationMatrix, rotationPaint)
        return surface.bitmap
    }

    /**
     * The reusable upright bitmap and canvas, allocated or reallocated for [width] x [height].
     *
     * The dimensions swap on a 90 or 270 degree rotation, so a device turned sideways
     * reallocates once and then reuses.
     */
    private fun uprightSurfaceFor(width: Int, height: Int): UprightSurface {
        val existing = uprightSurface
        if (existing != null && existing.bitmap.width == width && existing.bitmap.height == height) {
            return existing
        }
        existing?.bitmap?.recycle()
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val created = UprightSurface(bitmap, Canvas(bitmap))
        uprightSurface = created
        return created
    }

    /**
     * Turns a segmentation result into a stored [DetectionResult].
     *
     * The selfie segmenter publishes a single confidence mask whose values are the
     * foreground (person) confidence per pixel, so the box is [maskToBox] over that mask and
     * the confidence is the mean confidence inside it. Coordinates are normalised by the
     * *mask's* dimensions: the mask has the same aspect as the upright image it was computed
     * from, so mask-space and upright-image-space normalise identically, and this is the
     * [normaliseUpright] convention without needing to know the rotation again.
     */
    private fun toDetectionResult(result: ImageSegmenterResult, frame: CoachFrame): DetectionResult {
        val masks = result.confidenceMasks().orElse(null)
        if (masks.isNullOrEmpty()) {
            return emptyResult(frame)
        }
        val mask = masks[0]
        val maskWidth = mask.width
        val maskHeight = mask.height
        if (maskWidth <= 0 || maskHeight <= 0) {
            Log.w(TAG, "segmenter returned a mask with no area: ${maskWidth}x$maskHeight")
            return emptyResult(frame)
        }
        val confidences: FloatBuffer = ByteBufferExtractor.extract(mask).asFloatBuffer()
        val box = maskToBox(
            mask = confidences,
            width = maskWidth,
            height = maskHeight,
            threshold = FOREGROUND_THRESHOLD,
            minForegroundFraction = MIN_FOREGROUND_FRACTION,
        )
        val bounds = if (box == null) null else normalise(box, maskWidth, maskHeight).takeIf { it.isValid() }
        return DetectionResult(
            bounds = bounds,
            // A rejected rect must not carry a score, or a consumer reading only confidence
            // would think a subject was found.
            confidence = if (bounds == null) DetectionBox.UNSCORED else box?.confidence ?: DetectionBox.UNSCORED,
            source = SOURCE,
            timestampMs = frame.timestampMs,
        )
    }

    /** The "ran, found nothing" result, still carrying this engine's name and the frame's clock. */
    private fun emptyResult(frame: CoachFrame): DetectionResult = DetectionResult(
        bounds = null,
        confidence = DetectionBox.UNSCORED,
        source = SOURCE,
        timestampMs = frame.timestampMs,
    )

    /**
     * The reused upright bitmap and the canvas that draws into it.
     *
     * WHY a holder: the two must always agree about dimensions, and replacing them in one
     * assignment is what keeps that true without a second null check at the draw.
     */
    private class UprightSurface(
        val bitmap: Bitmap,
        val canvas: Canvas,
    )

    companion object {

        /** Logcat tag for this class. */
        private const val TAG: String = "MediaPipeSubjectDetector"

        /** Name of the thread inference runs on. */
        private const val WORKER_THREAD_NAME: String = "sightline-mediapipe-detector"

        /**
         * Asset path of the person segmenter model, relative to the module's `assets/`.
         *
         * See the class KDoc for the download URL, the size and why a missing asset is
         * survivable rather than fatal.
         */
        const val MODEL_ASSET_PATH: String = "selfie_segmenter.tflite"

        /**
         * Where the model comes from.
         *
         * Recorded here, next to the name it must be saved under, because the only place the
         * two facts can drift apart is this file.
         */
        const val MODEL_DOWNLOAD_URL: String =
            "https://storage.googleapis.com/mediapipe-models/image_segmenter/selfie_segmenter/" +
                "float16/latest/selfie_segmenter.tflite"

        /** Size of the model file at [MODEL_DOWNLOAD_URL], in bytes (about 244 KiB). */
        const val MODEL_SIZE_BYTES: Long = 249537L

        /**
         * Default throttle interval: 10 detections per second.
         *
         * Shared with [MlKitSubjectDetector] rather than restated, so the two detectors cannot
         * drift into different cadences - the controller's smoothing is tuned against one
         * interval, and it should not have to know which detector produced the box.
         */
        const val DEFAULT_MIN_INTERVAL_MS: Long = MlKitSubjectDetector.DEFAULT_MIN_INTERVAL_MS

        /**
         * Foreground confidence at or above which a mask pixel counts as the person.
         *
         * 0.5 is the decision boundary the model's own training uses (the mask is a
         * probability that the pixel is foreground), and it is the threshold MediaPipe's
         * Android sample applies to this exact model. Lower would pull shadow and background
         * into the box; higher would clip a dark-haired head or dark clothing and shrink the
         * box on exactly the subjects that matter.
         */
        const val FOREGROUND_THRESHOLD: Float = 0.5f

        /**
         * Fraction of the mask that must be foreground before a box is believed.
         *
         * At the segmenter's 256x256 output this is about 65 pixels. It exists to reject the
         * single stray confident pixel that occasionally survives thresholding: without it a
         * one-pixel detection would come back as a legitimate (tiny, valid) rectangle and the
         * controller would treat it as the subject. A real person, even a distant one,
         * covers far more than 0.1% of the frame.
         */
        const val MIN_FOREGROUND_FRACTION: Float = 0.001f

        /** Which engine produced a [DetectionResult] from this class. */
        const val SOURCE: String = "mediapipe-image-segmenter:1.5.0"

        /** Fully opaque alpha, pre-shifted, for the grey ARGB pixel. */
        private const val OPAQUE_ALPHA: Int = 0xFF shl 24

        /** Degrees in one quarter turn. */
        private const val QUARTER_TURN_DEGREES: Int = 90

        /**
         * [degrees] reduced to a count of clockwise quarter turns in `0..3`.
         *
         * Uses [DetectRect.QUARTER_TURNS] rather than restating 4, because the two must agree
         * with [DetectRect.rotatedQuarterTurns] for the rectangle conventions to line up.
         */
        private fun quarterTurnsOf(degrees: Int): Int {
            val quarterTurns = degrees / QUARTER_TURN_DEGREES
            return ((quarterTurns % DetectRect.QUARTER_TURNS) + DetectRect.QUARTER_TURNS) % DetectRect.QUARTER_TURNS
        }
    }
}

/**
 * Bounding box of the confident foreground in a segmentation mask, in mask pixel coordinates.
 *
 * Pure: no Android, no MediaPipe types beyond the `FloatBuffer` the caller already extracted,
 * no clock. That is deliberate - it is the one piece of new geometry this detector needs, so
 * it is the one piece that can be reasoned about without a device.
 *
 * The mask is a row-major single-channel image of [width] x [height] floats in `0f..1f`. A
 * pixel is foreground when its confidence is at least [threshold]; the box is the tightest
 * rectangle containing every such pixel. A pixel whose value is `NaN` is never foreground
 * (every comparison against `NaN` is false), which is the safe direction.
 *
 * The box is inclusive-exclusive - `right` is one past the last foreground column - so a
 * single-pixel detection still has positive area and survives [DetectRect.isValid], and a
 * full-mask detection lands exactly on `0f..width`, `0f..height`.
 *
 * A mask with no foreground, or with fewer than [minForegroundFraction] of its pixels above
 * [threshold], yields null: a handful of confident pixels is noise, not a subject.
 *
 * @param mask the confidence values, row-major, at least [width] * [height] long.
 * @param width mask width in pixels, `> 0`.
 * @param height mask height in pixels, `> 0`.
 * @param threshold minimum confidence for a foreground pixel, in `0f..1f`.
 * @param minForegroundFraction minimum share of the mask that must be foreground, in `0f..1f`.
 * @return the box in mask pixel coordinates, with the mean foreground confidence as its
 *   score, or null when there is no believable foreground.
 */
internal fun maskToBox(
    mask: FloatBuffer,
    width: Int,
    height: Int,
    threshold: Float,
    minForegroundFraction: Float,
): DetectionBox? {
    if (width <= 0 || height <= 0) {
        return null
    }
    val count = minOf(mask.capacity(), width * height)
    if (count <= 0) {
        return null
    }

    var minX = Int.MAX_VALUE
    var minY = Int.MAX_VALUE
    var maxX = -1
    var maxY = -1
    var foregroundPixels = 0
    var confidenceSum = 0f

    var y = 0
    while (y < height) {
        val rowStart = y * width
        if (rowStart >= count) {
            break
        }
        var x = 0
        while (x < width) {
            val index = rowStart + x
            if (index >= count) {
                break
            }
            val confidence = mask.get(index)
            if (confidence >= threshold) {
                foregroundPixels++
                confidenceSum += confidence
                if (x < minX) minX = x
                if (x > maxX) maxX = x
                if (y < minY) minY = y
                if (y > maxY) maxY = y
            }
            x++
        }
        y++
    }

    if (foregroundPixels == 0) {
        return null
    }
    if (foregroundPixels < minForegroundFraction * count) {
        return null
    }

    return DetectionBox(
        left = minX.toFloat(),
        top = minY.toFloat(),
        right = (maxX + 1).toFloat(),
        bottom = (maxY + 1).toFloat(),
        confidence = (confidenceSum / foregroundPixels).coerceIn(0f, 1f),
    )
}
