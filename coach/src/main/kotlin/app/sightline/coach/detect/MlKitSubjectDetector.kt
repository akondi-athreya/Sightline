package app.sightline.coach.detect

import android.util.Log
import app.sightline.coach.CoachFrame
import app.sightline.coach.SubjectDetector
import com.google.android.gms.tasks.Task
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.objects.DetectedObject
import com.google.mlkit.vision.objects.ObjectDetection
import com.google.mlkit.vision.objects.ObjectDetector
import com.google.mlkit.vision.objects.defaults.ObjectDetectorOptions
import com.google.mlkit.vision.objects.defaults.PredefinedCategory
import java.io.Closeable
import java.nio.ByteBuffer
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * The FALLBACK subject detector: ML Kit on-device object detection, throttled, fail-soft.
 *
 * ## Status: fallback, not default
 *
 * This class used to be the shipped detector and is now the second choice. The default is
 * [MediaPipeSubjectDetector], which segments people directly; [chooseDetector] is the
 * decision, and it selects this class only when the MediaPipe model asset is not packaged
 * in the APK. Nothing about this class changed to make that switch: it still implements
 * [SubjectDetector], still reports in the same normalised upright space, and still carries
 * the same throttle and fail-soft contract, which is what made swapping the default behind
 * the interface a one-line decision at the composition root rather than a rewrite.
 *
 * WHY it is kept at all: a build whose assets are misconfigured would otherwise ship with
 * no detector, and this one needs nothing but its AAR. A worse answer is still an answer.
 *
 * ## Which ML Kit API, and why this one
 *
 * ML Kit's *subject segmentation* API (`com.google.android.gms:play-services-mlkit-subject-segmentation`,
 * `16.0.0-beta1`) returns a segmentation mask rather than a box, is still beta, and is the
 * *unbundled* flavour: the model is not in the APK and is downloaded through Google Play
 * services on first use, so it needs a Play-services-equipped device and a network round
 * trip before the first detection works. The *bundled* `com.google.mlkit:object-detection`
 * artifact (`17.0.2`) ships its model inside the AAR, needs no Play services download, no
 * API key and no network, and returns exactly what this class must produce: a list of
 * bounding boxes in image pixels. That trade - boxes instead of a mask - is the one the
 * coach's contract actually asks for, because `SubjectDetector` promises a
 * [DetectRect] and nothing else.
 *
 * The consequence to be honest about: the default object-detection model's label set has
 * no "person" category (its predefined categories are fashion good, home good, food, place
 * and plant). "Person-like" is therefore approximated here as *the largest prominent
 * object*, preferring boxes the model labelled as [PredefinedCategory.FASHION_GOOD]
 * (clothing on a body) when any such box exists, and falling back to all boxes otherwise.
 * This is a heuristic with a real failure mode: a large plant, poster or doorway in frame
 * can win. That failure mode is exactly why this class is no longer the default -
 * [MediaPipeSubjectDetector] replaced it, behind this same interface, with no change to any
 * caller. This class remains the answer only when that detector's model asset is absent.
 *
 * ## Threading
 *
 * [detect] is called once per preview frame on the analysis thread, so it must return
 * immediately. ML Kit is asynchronous: [ObjectDetector.process] returns a `Task` and does
 * its inference on its own worker. This class therefore *never* calls `Task.get()` -
 * blocking there would stall the analyser for a whole inference and drop preview frames.
 * Instead it hands the task two listeners on [callbacks], a single background thread, and
 * returns the last known rectangle. Results therefore lag the frame by at most one
 * throttle interval.
 *
 * ## Why the throttle exists
 *
 * Running a detector on every analysis frame (30 fps) pins a core, and a pinned core plus a
 * camera pipeline is how a phone gets hot enough to drop its frame rate and dim the
 * screen - the exact opposite of what a framing coach is for. Detection is also far slower
 * than the coach's cheap luma maths and does not need to be faster than the human response
 * to a "move left" hint. So at most one run is started per [minIntervalMs] (100 ms by
 * default, i.e. 10 per second), measured on the *frame's own* capture clock rather than
 * `System.currentTimeMillis`, because the frame timestamp is monotonic and the coach
 * already drives all of its timing from it. Between runs [detect] returns the previous
 * result, so the controller never sees a hole where a detection used to be.
 *
 * ## Why NV21 rather than a Bitmap
 *
 * `InputImage.fromByteBuffer` accepts only the YUV layouts it lists, and Y-only is not one
 * of them: [CoachFrame] carries the Y plane alone, so something has to fill in the chroma.
 * Two ways to do that:
 *
 *  - **Bitmap**: allocate `width * height * 4` bytes of ARGB, convert every pixel with the
 *    BT.601 matrix, wrap it with `InputImage.fromBitmap`. That is four bytes per pixel
 *    instead of one, a per-pixel Kotlin loop on the analysis thread, and a garbage
 *    allocation of ~1.2 MB per frame at 640x480, ten times a second.
 *  - **NV21 with neutral chroma** (chosen): build a `width * height * 3 / 2` byte buffer,
 *    copy the Y plane in unchanged, and fill the interleaved VU plane with `128`, which is
 *    the unsigned value for chroma zero - i.e. "no colour information". The model still
 *    sees the true luminance it would have seen anyway, and the conversion is one
 *    `ByteBuffer.put` of the whole plane rather than a pixel loop.
 *
 * The cost of NV21 is that colour is thrown away. That is not a real loss here: the frame
 * never had any colour to begin with (only Y was captured), and ML Kit's NV21 path builds
 * its own bitmap internally on its own worker thread, off the analysis thread, which is
 * exactly where the work should be. The buffer is a **direct** buffer because ML Kit
 * requires a direct `ByteBuffer`, and it is allocated once and reused while a detection is
 * in flight - safe because [inFlight] guarantees there is never more than one task holding
 * it, and it avoids a ~460 KB direct allocation on every run.
 *
 * ## Why every failure is swallowed
 *
 * This class sits on the camera's analysis path. An exception escaping [detect] does not
 * fail one detection, it tears down the analyser and with it the preview - the user loses
 * the camera because a model could not load. So every failure mode is mapped to "no
 * subject": an incomplete frame, a buffer that cannot be built, a task that fails, a task
 * that was cancelled because the detector was closed, a `LinkageError` from the ML Kit
 * artifact being absent at runtime. Each one is logged with its exception class and
 * nothing else happens. The one thing deliberately *not* caught is
 * [OutOfMemoryError]: swallowing it would leave the process in a state where the next
 * allocation fails anyway, and the reuse of a single direct buffer is the mitigation
 * instead.
 *
 * ## Lifetime
 *
 * Construction is cheap and does no work: the ML Kit client is created lazily on the first
 * [detect] call, i.e. off the main thread, so app start never pays for the model load. The
 * owner must call [close] - typically from the same lifecycle callback that releases the
 * camera - to free the native detector and the callback thread.
 *
 * @param minIntervalMs minimum spacing between detection runs, in milliseconds. Defaults
 *   to [DEFAULT_MIN_INTERVAL_MS]; a negative or zero value disables the throttle.
 */
class MlKitSubjectDetector(
    val minIntervalMs: Long = DEFAULT_MIN_INTERVAL_MS,
) : SubjectDetector, Closeable {

    /**
     * The ML Kit client, created on first use.
     *
     * WHY lazy: `ObjectDetection.getClient` loads the model and touches the file system,
     * which is not work for the main thread during activity creation. Lazy also means a
     * detector that is constructed and closed without ever seeing a frame never pays for
     * the model at all. `lazy` is synchronised by default, so two threads racing on the
     * first frame get one client, not two.
     */
    private val detectorDelegate: Lazy<ObjectDetector> = lazy { ObjectDetection.getClient(newOptions()) }

    /** The last result the engine produced, or null before the first successful run. */
    private val lastResult: AtomicReference<DetectionResult?> = AtomicReference(null)

    /**
     * True while an inference is in flight.
     *
     * WHY this exists on top of the interval throttle: a slow inference (a cold model load
     * can take hundreds of milliseconds) would otherwise let a second run start on top of
     * the first, and two in-flight tasks would share [nv21Buffer] - one would read pixels
     * while the other overwrote them. One at a time is both correct and cheaper.
     */
    private val inFlight: AtomicBoolean = AtomicBoolean(false)

    /**
     * Frame timestamp of the last accepted run, or [Long.MIN_VALUE] for "never".
     *
     * `@Volatile` rather than atomic because it is written on the analysis thread and read
     * on the analysis thread; the volatile only guarantees the worker thread sees the value
     * when it stores a result, which is enough for the diagnostic path.
     */
    @Volatile
    private var lastRunMs: Long = Long.MIN_VALUE

    /** Reused NV21 staging buffer, sized for the frame it was built for. */
    private var nv21Buffer: ByteBuffer? = null

    /** Width in pixels of the frame [nv21Buffer] was sized for. */
    private var nv21Width: Int = 0

    /** Height in pixels of the frame [nv21Buffer] was sized for. */
    private var nv21Height: Int = 0

    /**
     * Where task listeners run.
     *
     * A single thread, because results are stored into an [AtomicReference] and there is
     * nothing to parallelise; a named daemon thread so it never keeps the JVM alive and
     * shows up as this detector in a thread dump.
     */
    private val callbacks: Executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, CALLBACK_THREAD_NAME).apply { isDaemon = true }
    }

    /**
     * Finds the subject in [frame], or returns the previous finding.
     *
     * Never blocks and never throws. Returns null when there is no subject *and* nothing
     * has been found yet; between runs it returns the last rectangle, which is at most
     * [minIntervalMs] old.
     */
    override fun detect(frame: CoachFrame): DetectRect? {
        val cached = lastResult.get()?.bounds

        if (!frame.isComplete) {
            Log.w(TAG, "incomplete frame, skipping detection: $frame")
            return cached
        }
        if (!shouldRun(lastRunMs, frame.timestampMs, minIntervalMs)) {
            return cached
        }
        if (!inFlight.compareAndSet(false, true)) {
            return cached
        }
        lastRunMs = frame.timestampMs

        val image = try {
            inputImageFor(frame)
        } catch (e: Exception) {
            Log.w(TAG, "could not build InputImage (${e.javaClass.name})", e)
            inFlight.set(false)
            return cached
        } catch (e: LinkageError) {
            // The ML Kit artifact is missing from the runtime classpath. Fail soft: the
            // camera keeps working and the coach simply sees no subject.
            Log.w(TAG, "ML Kit unavailable (${e.javaClass.name})", e)
            inFlight.set(false)
            return cached
        }

        val task: Task<List<DetectedObject>> = try {
            detectorDelegate.value.process(image)
        } catch (e: Exception) {
            Log.w(TAG, "process() threw (${e.javaClass.name})", e)
            inFlight.set(false)
            return cached
        } catch (e: LinkageError) {
            Log.w(TAG, "ML Kit unavailable in process() (${e.javaClass.name})", e)
            inFlight.set(false)
            return cached
        }

        try {
            task.addOnSuccessListener(callbacks) { detected ->
                onDetected(frame, detected)
            }
            task.addOnFailureListener(callbacks) { e ->
                // A failed or cancelled task is not an error the user can act on; it just
                // means this run produced nothing.
                Log.w(TAG, "detection failed (${e.javaClass.name})", e)
            }
            task.addOnCompleteListener(callbacks) {
                inFlight.set(false)
            }
        } catch (e: Exception) {
            Log.w(TAG, "could not attach listeners (${e.javaClass.name})", e)
            inFlight.set(false)
        }

        return cached
    }

    /**
     * The most recent result, including its source and timestamp, for diagnostics.
     *
     * Null before the first run completes. The controller does not need this - it decides
     * on [detect] alone - but a bug report that can say "the engine said 0.62 at t=1834ms"
     * is worth the two fields.
     */
    fun lastDetection(): DetectionResult? = lastResult.get()

    /**
     * Releases the ML Kit client and the callback thread.
     *
     * Safe to call more than once, and safe to call without ever having detected anything:
     * the lazily created client is only closed if it was actually created, so closing never
     * forces a model load just to tear it down.
     */
    override fun close() {
        inFlight.set(false)
        if (detectorDelegate.isInitialized()) {
            try {
                detectorDelegate.value.close()
            } catch (e: Exception) {
                Log.w(TAG, "close() failed (${e.javaClass.name})", e)
            } catch (e: LinkageError) {
                Log.w(TAG, "close() failed (${e.javaClass.name})", e)
            }
        }
        (callbacks as? ExecutorService)?.shutdown()
        nv21Buffer = null
        nv21Width = 0
        nv21Height = 0
    }

    /**
     * Turns a completed task into a stored [DetectionResult].
     *
     * Runs on [callbacks]. Everything here is defensive: this is the last place an
     * unexpected shape from the engine (a box larger than the image, a null label list)
     * could escape onto a thread with no caller to catch it.
     */
    private fun onDetected(frame: CoachFrame, objects: List<DetectedObject>?) {
        try {
            val boxes = personLikeBoxes(objects)
            val chosen = largestRegionToRect(boxes)
            val bounds = if (chosen == null) {
                null
            } else {
                normaliseUpright(
                    box = chosen,
                    imageWidth = frame.width,
                    imageHeight = frame.height,
                    rotationDegrees = frame.rotationDegrees,
                ).takeIf { it.isValid() }
            }
            lastResult.set(
                DetectionResult(
                    bounds = bounds,
                    // A rejected rect must not carry a score, or a consumer reading only
                    // confidence would think a subject was found.
                    confidence = if (bounds == null) DetectionBox.UNSCORED else chosen?.confidence
                        ?: DetectionBox.UNSCORED,
                    source = SOURCE,
                    timestampMs = frame.timestampMs,
                ),
            )
        } catch (e: Exception) {
            Log.w(TAG, "could not interpret detection result (${e.javaClass.name})", e)
            lastResult.set(DetectionResult.NONE)
        } catch (e: LinkageError) {
            Log.w(TAG, "could not interpret detection result (${e.javaClass.name})", e)
            lastResult.set(DetectionResult.NONE)
        }
    }

    /**
     * Maps the engine's objects to [DetectionBox]es, preferring clothing-labelled ones.
     *
     * See the class KDoc for why "person-like" is a heuristic here. Boxes with no positive
     * area are dropped: they cannot be the subject and would only pollute the tie-breaks.
     */
    private fun personLikeBoxes(objects: List<DetectedObject>?): List<DetectionBox> {
        if (objects.isNullOrEmpty()) {
            return emptyList()
        }
        val all = ArrayList<DetectionBox>(objects.size)
        val clothing = ArrayList<DetectionBox>(objects.size)
        for (detected in objects) {
            val box = detected.toDetectionBox() ?: continue
            all.add(box)
            val looksLikeClothing = detected.labels.any { label ->
                label.text == PredefinedCategory.FASHION_GOOD
            }
            if (looksLikeClothing) {
                clothing.add(box)
            }
        }
        return if (clothing.isNotEmpty()) clothing else all
    }

    /**
     * Converts one engine object to a pixel [DetectionBox], or null when it is unusable.
     *
     * The confidence comes from the best *label*, because ML Kit's object detector
     * publishes no per-box score. A box with no labels is [DetectionBox.UNSCORED].
     */
    private fun DetectedObject.toDetectionBox(): DetectionBox? {
        val rect = boundingBox
        val box = DetectionBox(
            left = rect.left.toFloat(),
            top = rect.top.toFloat(),
            right = rect.right.toFloat(),
            bottom = rect.bottom.toFloat(),
            confidence = labels.maxOfOrNull { it.confidence } ?: DetectionBox.UNSCORED,
        )
        return if (box.area > 0f) box else null
    }

    /**
     * Builds the NV21 [InputImage] for [frame], reusing the staging buffer when it fits.
     *
     * See the class KDoc for why NV21 with neutral chroma, and why a direct buffer. The
     * returned image must not outlive the next call, which is guaranteed by [inFlight].
     */
    private fun inputImageFor(frame: CoachFrame): InputImage {
        val ySize = frame.width * frame.height
        val required = ySize + ySize / 2

        var buffer = nv21Buffer
        if (buffer == null || nv21Width != frame.width || nv21Height != frame.height) {
            buffer = ByteBuffer.allocateDirect(required)
            nv21Buffer = buffer
            nv21Width = frame.width
            nv21Height = frame.height
        }

        buffer.clear()
        buffer.put(frame.luma, 0, ySize)
        // NV21 stores interleaved V then U, each one byte per two pixels; 128 unsigned is
        // chroma zero, i.e. neutral grey, so the colour planes carry no information and
        // the model sees the real luminance.
        val neutral = NEUTRAL_CHROMA.toByte()
        var index = ySize
        while (index < required) {
            buffer.put(neutral)
            index++
        }
        buffer.flip()

        return InputImage.fromByteBuffer(
            buffer,
            frame.width,
            frame.height,
            frame.rotationDegrees,
            InputImage.IMAGE_FORMAT_NV21,
        )
    }

    companion object {

        /** Logcat tag for this class. */
        private const val TAG: String = "MlKitSubjectDetector"

        /** Name of the thread the ML Kit task listeners run on. */
        private const val CALLBACK_THREAD_NAME: String = "sightline-subject-detector"

        /**
         * Default throttle interval: 10 detections per second.
         *
         * Chosen against both sides of the trade: 100 ms is faster than a person can react
         * to a framing hint, and a tenth of the analysis frame rate is a tenth of the
         * sustained inference load, which is what keeps the phone out of thermal throttling
         * during a long coaching session.
         */
        const val DEFAULT_MIN_INTERVAL_MS: Long = 100L

        /** Unsigned value of a neutral chroma byte in NV21. */
        private const val NEUTRAL_CHROMA: Int = 128

        /** Which engine produced a [DetectionResult] from this class. */
        const val SOURCE: String = "mlkit-object-detection:17.0.2"

        /**
         * Detector options.
         *
         * - `SINGLE_IMAGE_MODE`, not `STREAM_MODE`: stream mode tracks objects across
         *   consecutive frames and hands out tracking ids, which is only meaningful for a
         *   dense stream. This detector deliberately skips frames, so consecutive inputs
         *   are 100 ms apart and tracking state would be more likely to mislead than help.
         * - multiple objects on, because the largest of several candidates is the answer
         *   we want; a single-object detector would make that choice for us with no
         *   visibility into the alternative.
         * - classification on, because the only person-ish signal the bundled model offers
         *   is its clothing category.
         */
        private fun newOptions(): ObjectDetectorOptions =
            ObjectDetectorOptions.Builder()
                .setDetectorMode(ObjectDetectorOptions.SINGLE_IMAGE_MODE)
                .enableMultipleObjects()
                .enableClassification()
                .build()
    }
}
