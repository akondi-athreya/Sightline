@file:Suppress("DEPRECATION")

package app.sightline.camera.session

// The file-level deprecation suppression is deliberate and narrow: the storage permission prompt
// is delivered through `android.app.Fragment`, which the platform deprecated in API 28 but which
// remains the only way for a Context to receive `onRequestPermissionsResult` without adding the
// `androidx.fragment` artifact to `:camera`. The alternative - a permission prompt the capture path
// cannot show - is the defect this file was changed to fix. See
// [ActivityLegacyWritePermissionRequester].

import android.Manifest
import android.app.Activity
import android.app.Fragment
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import android.os.Build
import android.util.Log
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.core.content.ContextCompat
import androidx.exifinterface.media.ExifInterface
import app.sightline.camera.aspect.AspectApplication
import app.sightline.camera.aspect.CaptureCrop
import app.sightline.camera.aspect.CropGeometry
import app.sightline.camera.aspect.ExifTransform
import app.sightline.camera.aspect.ShotAspect
import app.sightline.trace.Trace
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.UUID
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.coroutineContext
import kotlin.coroutines.resume

/**
 * Runs still captures against the session's bound [ImageCapture] use case.
 *
 * Why it is separate from [CameraSession]: the session owns hardware lifecycle and can be rebound
 * (lens switch, display rotation) at any moment, while capture is a one-shot request that must
 * observe whatever use case is bound *at the instant it runs*. Taking a provider lambda instead of
 * a stored use case means a capture started during a lens switch sees the new binding or fails
 * cleanly, rather than writing through a released use case.
 *
 * Two writes per capture, in this order, and the order is the whole design:
 *  - **The private master first**, in `filesDir/originals`. The recipe model replays edits from
 *    that original, so it has to survive the user deleting the gallery copy. "Non-destructive or it
 *    doesn't count" is a project law, not a preference, so the master is written before anything
 *    else is attempted and is never moved, renamed or deleted by publishing. [uriForFile] decides
 *    how it is addressed: the default is a `file://` URI, which is fine for this app's own use but
 *    throws `FileUriExposedException` the moment it is handed to another app. Pass a
 *    FileProvider-backed factory (`FileProvider.getUriForFile`) before any code shares the master
 *    - share [CaptureResult.Success.galleryUri] instead.
 *  - **Then a copy to the gallery**, through [GalleryPublisher] ([MediaStoreWriter] by default),
 *    which is what makes the shot appear in `Pictures/Sightline`. This step can fail and the
 *    capture is still a success: the result carries the master plus a null
 *    [CaptureResult.Success.galleryUri]. A publish failure must never cost the user the photo.
 *
 * ## Diagnostics
 *
 * Since the vivo report ("the shutter fires, the toast appears, no photo in the gallery") this
 * controller also carries the *publish* result, not just its URI. [captureDetailed] returns a
 * [CaptureOutcome] holding both the [CaptureResult] and the [GalleryPublishResult]: which attempt
 * won, whether EXIF was copied, the absolute path and, on failure, both attempt failures. The
 * confirmation string is derived from that by [CaptureOutcome.userMessage], which is the truthful
 * replacement for the old "Saved" toast.
 *
 * Every log line here and in [MediaStoreWriter] uses the tag [TAG], so
 * `adb logcat -s SightlineCapture` shows the whole story of one shutter press: the private write,
 * the publish attempt number, the URI, the path and the outcome of each step.
 *
 * [uriForFile] and [galleryPublisher] are parameters with defaults and the provider lambda stays
 * last, so the existing `CaptureController(context) { imageCapture }` call sites keep meaning what
 * they meant, and a test can substitute a publisher that fails. [shotCropper] follows the same
 * rule: it defaults to the real Android implementation and exists as a seam because `Bitmap` and
 * `ExifInterface` cannot be constructed on a plain JVM.
 *
 * Separately: [capture] never throws a capture failure. Every failure path, including bugs inside
 * CameraX, comes back as [CaptureResult.Failure] so the viewfinder cannot be taken down by a failed
 * shutter press. Cancellation is the one exception, and it propagates.
 *
 * ## The storage grant on Android 9
 *
 * `minSdk` is 28 and API 28 is the only level where the legacy gallery publish runs, so on that one
 * OS version both publish attempts need `WRITE_EXTERNAL_STORAGE`. Declaring it in the manifest
 * grants nothing, and until this change nothing ever asked: every save on an Android 9 phone fell
 * back to "Saved to app only" and the photo never reached the gallery. [publishToGallery] now
 * consults [LegacyWritePermission] before it writes, shows the system prompt through
 * [legacyWritePermissionRequester] on the first save that needs it, and - if the grant does not
 * arrive - reports a result whose message names the setting to change instead of saying "publish
 * failed". On API 29+ none of this runs: the modern publish path needs no storage permission.
 *
 * ## The shot aspect
 *
 * [capture] takes the shape the user picked ([ShotAspect], or null for "whatever the sensor gives")
 * and applies it to the file that was just written, *before* the gallery copy is made - so the
 * gallery copy is the cropped one. The geometry is not re-derived here: it comes from the tested
 * [CropGeometry.planCaptureCrop], which is the same unit the preview viewport is computed from, so
 * the photo matches what was framed.
 *
 * The rotation rule, stated once because it is the part most likely to be got wrong: CameraX writes
 * a portrait shot as *landscape pixels plus an EXIF orientation tag*. Cropping the pixels without
 * honouring that tag cuts the frame on the wrong axis and hands the user a sideways photograph. The
 * plan therefore carries the tag's quarter turns, the pixels are turned upright first, the crop rect
 * is applied in that upright frame, and the rewritten file is saved with an orientation tag of
 * [ExifInterface.ORIENTATION_NORMAL] because its pixels are now upright. A file that needs no crop
 * is not touched at all, so its original tag stays exactly as CameraX wrote it.
 *
 * The keep-on-failure rule: a crop can only ever improve a photo that already exists, so it must
 * only ever fail *backwards*. If it throws, the master is left exactly as CameraX wrote it, the
 * failure is reported as [AspectApplication.Failed] with the original dimensions and a reason, and
 * the gallery copy is made from the uncropped master. Nothing on this path deletes the user's
 * photograph.
 *
 * ## Cancellation
 *
 * The capture is launched from a composition scope (`rememberCoroutineScope()`), which is cancelled
 * the moment the viewfinder leaves the screen. Treating that as "delete the JPEG we had begun
 * writing" destroyed a photo and told the user nothing. [captureDetailed] therefore runs the write
 * and the publish inside [NonCancellable] - the photo survives - and reports the finished capture
 * through [onCaptureAbandoned] when the caller is gone, because a return value nobody is waiting
 * for is not a notification. A master that is genuinely abandoned is reclaimed later by the
 * retention sweep in `:library`, which is the component that owns "a file no index row points at".
 */
class CaptureController(
    private val context: Context,
    private val uriForFile: (File) -> Uri = Uri::fromFile,
    private val galleryPublisher: GalleryPublisher = MediaStoreWriter(context),
    private val legacyWritePermissionRequester: LegacyWritePermissionRequester =
        ActivityLegacyWritePermissionRequester(context),
    private val shotCropper: ShotCropper = AndroidShotCropper(),
    private val onCaptureAbandoned: ((CaptureOutcome) -> Unit)? = null,
    private val imageCaptureProvider: () -> ImageCapture?,
) {

    private val mainExecutor: Executor = ContextCompat.getMainExecutor(context)
    private val sequence = AtomicInteger(0)

    /**
     * Distinguishes this instance's files from any other instance's, so two controllers (or a
     * restart within the same millisecond) cannot propose the same name.
     */
    private val instanceTag: String = UUID.randomUUID().toString().substring(0, 8)

    /**
     * Captures one JPEG and returns where it landed.
     *
     * The gallery detail is dropped here; [captureDetailed] keeps it. This overload exists because
     * the viewfinder only needs the [CaptureResult], and changing every call site to a new type for
     * a diagnostic it does not read yet would be churn.
     *
     * @param aspect the shape the user picked, or null to keep the whole sensor frame. It is applied
     *   to the file before it is published, and it can only ever fail towards the uncropped photo -
     *   see the class KDoc.
     */
    suspend fun capture(aspect: ShotAspect? = null): CaptureResult = captureDetailed(aspect).result

    /**
     * Captures one JPEG and returns the result *and* what happened on the gallery side.
     *
     * Use this where the confirmation text matters: [CaptureOutcome.userMessage] distinguishes
     * "Saved to gallery", "Saved to gallery, metadata incomplete", "Saved to app only" and "saved
     * to app only because the storage grant was refused" from the publish result instead of
     * guessing from a null URI.
     *
     * ## Cancellation is reported, not silent
     *
     * The write runs inside [NonCancellable], so a caller that goes away mid-capture - a
     * composition leaving the screen, a configuration change, a font-scale change - no longer
     * deletes the photo it had begun writing. What is left is the reporting problem: a cancelled
     * caller is not waiting for a return value, so returning one tells nobody. When the caller's
     * job is cancelled by the time the capture finishes, the finished [CaptureOutcome] is handed to
     * [onCaptureAbandoned] (and logged) so the app can still say "your photo was saved". The return
     * value is still produced for the non-cancelled case, which is every ordinary shutter press.
     *
     * @param aspect the shape the user picked, or null to keep the whole sensor frame.
     */
    suspend fun captureDetailed(aspect: ShotAspect? = null): CaptureOutcome {
        val callerJob = coroutineContext[Job]
        val reported = AtomicBoolean(false)
        val outcome = try {
            withContext(NonCancellable) {
                val completed = try {
                    captureInternal(aspect)
                } catch (cancellation: CancellationException) {
                    // Unreachable while the NonCancellable wrapper is in place; rethrown rather
                    // than swallowed so structured concurrency still means something.
                    throw cancellation
                } catch (throwable: Throwable) {
                    Log.w(TAG, "Capture failed unexpectedly: ${describe(throwable)}", throwable)
                    CaptureOutcome(
                        result = CaptureResult.Failure(
                            "Capture failed unexpectedly: ${describe(throwable)}",
                            throwable,
                        ),
                        galleryPublish = null,
                    )
                }
                // Reported from inside the wrapper as well as after it: withContext may rethrow
                // the caller's cancellation on the way out, and the photo that was saved in spite
                // of that must still be announced.
                reportAbandoned(completed, callerJob, reported)
                completed
            }
        } catch (cancellation: CancellationException) {
            throw cancellation
        }
        reportAbandoned(outcome, callerJob, reported)
        return outcome
    }

    private suspend fun captureInternal(aspect: ShotAspect?): CaptureOutcome {
        // The shutter, from the camera's own side. The UI logs the tap; this logs whether the tap
        // ever reached a bound use case, which is the difference between "the button is dead" and
        // "the capture failed".
        Trace.info(Trace.AREA_CAMERA, "capture.requested")
        val providedUseCase = try {
            imageCaptureProvider()
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (throwable: Throwable) {
            Log.w(TAG, "The camera use case could not be provided: ${describe(throwable)}", throwable)
            Trace.error(Trace.AREA_CAMERA, "capture.failed", throwable, "stage=use-case")
            return failed("Camera is not available: ${describe(throwable)}", throwable)
        }
        // `return` inside the elvis, not a bare `run`: the run block produces the function's
        // result type, which widened the inferred type of imageCapture to Any and broke the
        // takePicture call below.
        val imageCapture = providedUseCase
            ?: return run {
                Trace.warn(
                    Trace.AREA_CAMERA,
                    "capture.failed",
                    "stage=use-case; no ImageCapture is bound (the session is not running)",
                )
                failed("Camera is not ready yet; no image capture use case is bound.", null)
            }

        val outputFile = try {
            withContext(Dispatchers.IO) { createOutputFile() }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (throwable: Throwable) {
            Log.w(TAG, "Could not create the output file: ${describe(throwable)}", throwable)
            Trace.error(Trace.AREA_CAMERA, "capture.failed", throwable, "stage=output-file")
            return failed("Could not create the output file: ${describe(throwable)}", throwable)
        }
        // The file NAME only: the path contains the app's sandbox root and says nothing a reader
        // can act on, and a trace must never carry a user's file path.
        Log.i(TAG, "Capture start: master=${outputFile.absolutePath}")
        Trace.info(Trace.AREA_CAMERA, "capture.writing", "file=" + outputFile.name)

        val capturedAt = System.currentTimeMillis()
        // A cancellation used to delete the file it had begun writing here, and again in
        // takePicture's cancellation handler, and again in the CancellationException branch of
        // captureDetailed - three places that between them made "the user navigated away" and "the
        // photo is gone" the same event. None of them deletes a photo any more: the capture runs
        // inside NonCancellable (see [captureDetailed]), so these branches are unreachable, and the
        // master is kept if one of them ever becomes reachable again. A genuinely abandoned master
        // is reclaimed by the retention sweep after its grace window, which is a delay; a deleted
        // photo is not.
        val outcome = try {
            takePicture(imageCapture, outputFile)
        } catch (cancellation: CancellationException) {
            throw cancellation
        }

        val failure = outcome.error
        if (failure != null) {
            // Remove the empty file CameraX may have created before it gave up, so a failed shot
            // does not leave a zero-byte JPEG that the library later tries to decode. Deleted
            // directly rather than inside a coroutine context: a cleanup that can be cancelled is a
            // cleanup that does not happen.
            deleteQuietly(outputFile)
            Log.w(TAG, "Camera reported an error while saving: ${describe(failure)}", failure)
            Trace.error(Trace.AREA_CAMERA, "capture.failed", failure, "stage=save")
            return failed("Camera reported an error while saving: ${describe(failure)}", failure)
        }

        val dimensions = try {
            withContext(Dispatchers.IO) { readDimensions(outputFile) }
        } catch (cancellation: CancellationException) {
            // The master is already written and readable at this point; a cancellation here must
            // not discard it. See the note above.
            throw cancellation
        }
        if (dimensions == null) {
            // An unparseable JPEG is a corrupt file, not a 0x0 photo. Reporting Success here handed
            // the caller something that divides by zero in layout and cannot be displayed, so the
            // file is discarded and the capture fails instead.
            deleteQuietly(outputFile)
            Log.w(TAG, "The captured JPEG could not be read back; the file was discarded")
            Trace.warn(
                Trace.AREA_CAMERA,
                "capture.failed",
                "stage=verify; the JPEG could not be decoded and the file was discarded",
            )
            return failed("The captured JPEG could not be read back; the file was discarded.", null)
        }
        Log.i(
            TAG,
            "Master written: ${outputFile.absolutePath} " +
                "(stored ${dimensions.first}x${dimensions.second})",
        )

        // The shot aspect is applied here: to the file that was just written, and *before* the
        // publish below, so the gallery copy is the cropped one. Doing it after the publish would
        // leave the user's gallery showing a different photo from the one the app keeps and edits.
        val aspectApplication = applyShotAspect(
            master = outputFile,
            storedDimensions = dimensions,
            aspect = aspect,
        )

        // The master is on disk and readable. Publish a *copy* now; the master stays put whatever
        // happens below, which is why a publish failure is reported as a field and not as a
        // CaptureResult.Failure.
        val gallery = publishToGallery(outputFile, capturedAt)

        val uri = outcome.uri ?: uriForFile(outputFile)
        val success = CaptureResult.Success(
            uri = uri,
            width = aspectApplication.width,
            height = aspectApplication.height,
            capturedAt = capturedAt,
            galleryUri = gallery?.uri,
            galleryPublishFailure = gallery?.failure,
            aspectApplication = aspectApplication,
        )
        // The three facts that decide whether the user can find the photo: how big the file is,
        // its pixel size, and whether a gallery row exists. A null gallery URI is the single most
        // reported symptom ("it said saved but there is no photo"), so it is named here.
        Trace.info(
            Trace.AREA_CAMERA,
            "capture.succeeded",
            "file=" + outputFile.name +
                " bytes=" + outputFile.length() +
                " size=" + success.width + "x" + success.height +
                " aspect=" + (aspect?.label() ?: "none") +
                " crop=" + aspectApplication.javaClass.simpleName +
                " galleryUri=" + (success.galleryUri?.toString() ?: "null") +
                (if (success.galleryUri == null) " galleryFailure=" + galleryLabel(success) else ""),
        )
        return CaptureOutcome(
            result = success,
            galleryPublish = gallery,
        )
    }

    /**
     * Gives the written master the shape the user picked, and reports what actually happened.
     *
     * The decision is [CropGeometry.planCaptureCrop]'s, not this function's: it is handed the stored
     * pixel size and the file's own EXIF orientation, so a portrait shot - landscape pixels plus an
     * orientation tag - is planned in the frame the user sees rather than the frame the sensor
     * wrote. Three outcomes, and the order they are tested in matters:
     *
     *  1. No aspect requested: nothing is touched, and the reported size is the upright size.
     *  2. The frame already has the shape: nothing is touched either. Re-encoding a JPEG that is
     *     already correct would throw away quality to change nothing, and the original file still
     *     carries CameraX's own EXIF, which is better than anything reconstructed here.
     *  3. There is a crop to make: [ShotCropper] rewrites the master in place.
     *
     * WHY a failure here can never lose the photo: by the time this runs the master is a complete,
     * readable JPEG - the user's photograph already exists. The crop is an improvement to it, so
     * every failure path returns [AspectApplication.Failed] and leaves the master byte-for-byte as
     * CameraX wrote it. The caller publishes that uncropped master and the result says, in words,
     * that the shape was not applied. Deleting the photo because an optimisation failed is the one
     * trade this path does not make.
     */
    private suspend fun applyShotAspect(
        master: File,
        storedDimensions: Pair<Int, Int>,
        aspect: ShotAspect?,
    ): AspectApplication {
        val orientation = readExifOrientation(master)
        if (aspect == null) {
            val transform = CropGeometry.exifTransform(orientation)
            val width = if (transform.swapsAxes) storedDimensions.second else storedDimensions.first
            val height = if (transform.swapsAxes) storedDimensions.first else storedDimensions.second
            return AspectApplication.NotRequested(width = width, height = height)
        }

        val plan = CropGeometry.planCaptureCrop(
            storedWidth = storedDimensions.first,
            storedHeight = storedDimensions.second,
            target = aspect,
            exifOrientation = orientation,
        )
        if (plan.coversWholeFrame) {
            Log.i(TAG, "The capture already is ${aspect.label()}; nothing to crop")
            Trace.info(Trace.AREA_CAMERA, "capture.crop-skipped", "already=" + aspect.label())
            return AspectApplication.alreadyMatching(plan)
        }
        if (!plan.canCrop) {
            Log.w(
                TAG,
                "The ${plan.frameWidth}x${plan.frameHeight} frame has no room for a " +
                    "${aspect.label()} crop; the uncropped master was kept",
            )
            Trace.warn(
                Trace.AREA_CAMERA,
                "capture.crop-skipped",
                "stage=too-small; size=" + plan.frameWidth + "x" + plan.frameHeight,
            )
            return AspectApplication.tooSmall(plan)
        }

        // The seam is not trusted to report its own failure: a cropper that throws instead of
        // returning CropWriteResult.Failed would otherwise take the whole capture down and lose the
        // photo with it. This is the last line of the keep-on-failure rule.
        val written = try {
            shotCropper.applyCrop(master, plan)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (throwable: Throwable) {
            Log.w(
                TAG,
                "The crop threw instead of reporting a failure; the uncropped master was kept: " +
                    throwable.javaClass.name,
                throwable,
            )
            CropWriteResult.Failed(throwable)
        }

        return when (written) {
            is CropWriteResult.Written -> {
                Log.i(
                    TAG,
                    "Cropped to ${aspect.label()}: ${written.width}x${written.height} " +
                        "(turns=${plan.transform.turns}, mirrored=${plan.transform.mirrored})",
                )
                Trace.info(
                    Trace.AREA_CAMERA,
                    "capture.cropped",
                    "aspect=" + aspect.label() +
                        " size=" + written.width + "x" + written.height +
                        " turns=" + plan.transform.turns,
                )
                AspectApplication.cropped(plan = plan, width = written.width, height = written.height)
            }

            is CropWriteResult.Failed -> {
                // Logged with the exception class, never swallowed: a crop that keeps failing is a
                // real defect, and this is the only place that can say so without costing the shot.
                Log.w(
                    TAG,
                    "The crop to ${aspect.label()} failed; the uncropped master was kept: " +
                        written.cause.javaClass.name,
                    written.cause,
                )
                Trace.error(
                    Trace.AREA_CAMERA,
                    "capture.crop-failed",
                    written.cause,
                    "aspect=" + aspect.label() + "; the uncropped master was kept",
                )
                AspectApplication.failed(plan = plan, cause = written.cause)
            }
        }
    }

    /**
     * The master's EXIF orientation tag, or [ExifInterface.ORIENTATION_NORMAL] when it cannot be
     * read.
     *
     * A missing or unreadable EXIF segment is not a capture failure and must not become one: the
     * worst case is that a shot which needed turning is treated as upright, which is exactly what a
     * decoder does with a tag it does not understand. The log line names the exception class so a
     * device that never writes the tag is diagnosable.
     */
    private fun readExifOrientation(file: File): Int = try {
        ExifInterface(file.absolutePath).getAttributeInt(
            ExifInterface.TAG_ORIENTATION,
            ExifInterface.ORIENTATION_NORMAL,
        )
    } catch (throwable: Throwable) {
        Log.w(
            TAG,
            "Could not read the EXIF orientation of ${file.name} " +
                "(${throwable.javaClass.name}); treating the frame as upright",
            throwable,
        )
        ExifInterface.ORIENTATION_NORMAL
    }

    /**
     * Publishes the private master as a copy in the shared gallery, returning what happened or null
     * when the publisher itself could not be driven.
     *
     * Never throws for a publish failure: the photo already exists on disk, and turning a failed
     * publish into a failed capture would delete a perfectly good JPEG because the gallery refused
     * a copy of it. [GalleryPublisher.publish] returns its failure as a value; the catch below is
     * only for a publisher that misbehaves and throws anyway (a test double, or a future
     * implementation that has not read the interface). Cancellation still propagates.
     *
     * Cancellation: [GalleryPublisher.publish] reports each row it inserts through a callback before
     * it streams any bytes, so the row is known here while the write is still in flight. The handler
     * registered on this block's job deletes that row if the job completes cancelled - otherwise a
     * cancelled capture would leave an `IS_PENDING` row that nothing ever un-pends. The private
     * master is not touched by any of this.
     */
    private suspend fun publishToGallery(source: File, capturedAt: Long): GalleryPublishResult? {
        // The Android 9 gate. Both legacy attempts need WRITE_EXTERNAL_STORAGE, so asking here -
        // at the moment of the save, before any write - is the difference between a photo in the
        // gallery and a photo the user never sees. On API 29+ this is one comparison and no prompt.
        val permission = ensureLegacyWritePermission()
        if (permission == LegacyWritePermission.Decision.REFUSED) {
            val apiLevel = Build.VERSION.SDK_INT
            val refusal = MediaStoreWriteException(LegacyWritePermission.refusalDetail(apiLevel))
            Log.w(TAG, "Gallery publish skipped: ${LegacyWritePermission.refusalDetail(apiLevel)}")
            Trace.warn(
                Trace.AREA_CAMERA,
                "gallery.publish-skipped",
                "api=" + apiLevel + "; " + LegacyWritePermission.refusalDetail(apiLevel),
            )
            return GalleryPublishResult.storagePermissionRefused(refusal)
        }

        val insertedRow = AtomicReference<Uri?>(null)
        return try {
            val result = withContext(Dispatchers.IO) {
                // Attached to the IO block's own job: that job completes only after the blocking
                // publish has returned or thrown, so the row is either finished (flag cleared, a
                // real gallery photo) or already deleted by the publisher's own failure handling.
                // A cancelled completion is the one case where nobody else will clean up.
                coroutineContext[Job]?.invokeOnCompletion { cause ->
                    if (cause is CancellationException) {
                        insertedRow.get()?.let { row ->
                            Log.w(TAG, "Capture cancelled while publishing; removing the gallery row $row")
                            galleryPublisher.abandon(row)
                        }
                    }
                }
                galleryPublisher.publish(source, capturedAt) { row -> insertedRow.set(row) }
            }
            Log.i(TAG, "Gallery publish finished: ${result.summary()}")
            if (!result.succeeded) {
                // Logged rather than surfaced raw: the caller's message is "saved to app only", and
                // the cause belongs in the log, not in a toast a user cannot act on.
                Log.w(
                    TAG,
                    "The capture was saved privately but could not be published to the gallery",
                    result.failure,
                )
                Trace.warn(
                    Trace.AREA_CAMERA,
                    "gallery.publish-failed",
                    result.failure?.javaClass?.name + ": " + (result.failure?.message ?: "no message") +
                        "; the photo exists in app storage only",
                )
            }
            result
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (throwable: Throwable) {
            Log.w(
                TAG,
                "The publisher threw instead of reporting a failure; the photo is still on disk",
                throwable,
            )
            Trace.error(
                Trace.AREA_CAMERA,
                "gallery.publish-failed",
                throwable,
                "the photo is still in app storage",
            )
            GalleryPublishResult.invalidSource(throwable)
        }
    }

    /**
     * Bridges CameraX's callback API onto a coroutine.
     *
     * The callback is delivered on [mainExecutor] as CameraX requires; only the file work around it
     * moves to Dispatchers.IO.
     *
     * Exactly one resume: the outcome is only delivered while the continuation is still active. A
     * second callback invocation from a misbehaving driver therefore cannot resume twice, and
     * resuming an already-completed continuation would throw `IllegalStateException` on the main
     * looper rather than being ignored.
     *
     * Cancellation: the caller's cancellation is honoured in both orders. If it lands before CameraX
     * has written anything, [kotlinx.coroutines.CancellableContinuation.invokeOnCancellation] removes
     * the file. If it lands while CameraX is writing, the callback fires with an inactive
     * continuation and removes the file then. Either way the JPEG CameraX wrote is not leaked.
     */
    private suspend fun takePicture(imageCapture: ImageCapture, outputFile: File): SaveOutcome {
        val options = ImageCapture.OutputFileOptions.Builder(outputFile).build()

        return suspendCancellableCoroutine { continuation ->
            fun deliver(outcome: SaveOutcome) {
                if (continuation.isActive) {
                    continuation.resume(outcome)
                } else {
                    // The continuation is no longer active, so nobody will read this outcome. The
                    // file is KEPT: CameraX has just written a complete JPEG, and deleting it here
                    // is exactly how a cancelled capture used to destroy a photo without telling
                    // anyone. An abandoned master is reclaimed by the retention sweep once it is
                    // past its grace window; that is a delay the user can survive.
                    Log.w(
                        TAG,
                        "The capture was cancelled while CameraX was writing; keeping ${outputFile.name}",
                    )
                    Trace.warn(
                        Trace.AREA_CAMERA,
                        "capture.abandoned",
                        "cancelled while CameraX was writing; keeping " + outputFile.name,
                    )
                }
            }

            val callback = object : ImageCapture.OnImageSavedCallback {
                override fun onImageSaved(outputFileResults: ImageCapture.OutputFileResults) {
                    deliver(SaveOutcome(uri = outputFileResults.savedUri, error = null))
                }

                override fun onError(exception: ImageCaptureException) {
                    deliver(SaveOutcome(uri = null, error = exception))
                }
            }

            // Kept, not deleted. Under NonCancellable this handler cannot fire; it stays as a log
            // so that a future caller who removes the wrapper learns what happened instead of
            // finding a silently deleted photo.
            continuation.invokeOnCancellation {
                Log.w(TAG, "The capture coroutine was cancelled; keeping ${outputFile.name}")
            }

            try {
                imageCapture.takePicture(options, mainExecutor, callback)
            } catch (illegalArgument: IllegalArgumentException) {
                // Thrown when the use case has been unbound or its target rotation is unusable.
                deliver(SaveOutcome(uri = null, error = illegalArgument))
            } catch (security: SecurityException) {
                // Thrown when the process lost camera access (another app grabbed it, or the
                // permission was revoked while running).
                deliver(SaveOutcome(uri = null, error = security))
            } catch (illegalState: IllegalStateException) {
                // Thrown by CameraX internals when the camera is closed underneath us.
                deliver(SaveOutcome(uri = null, error = illegalState))
            }
        }
    }

    /**
     * Creates `filesDir/originals` if needed and returns a file inside it whose name no other
     * capture holds. Runs on IO.
     *
     * The name carries a timestamp, a per-instance tag and a per-instance sequence number, and the
     * name is *claimed* with `createNewFile`, which is atomic on the filesystem. A retry loop covers
     * the remaining collision cases (a restart within the same millisecond, a second controller
     * instance, a leftover file from an earlier run), so a capture can never overwrite an earlier
     * photo.
     */
    private fun createOutputFile(): File {
        val directory = File(context.filesDir, ORIGINALS_DIRECTORY)
        if (!directory.isDirectory) {
            val created = directory.mkdirs()
            if (!created && !directory.isDirectory) {
                throw IOException("Could not create the originals directory at ${directory.absolutePath}")
            }
        }
        repeat(MAX_NAME_ATTEMPTS) {
            val candidate = File(
                directory,
                "IMG_${System.currentTimeMillis()}_${instanceTag}_${sequence.incrementAndGet()}.jpg",
            )
            if (candidate.createNewFile()) return candidate
        }
        throw IOException("Could not claim a unique output file name in ${directory.absolutePath}")
    }

    /**
     * Reads the stored pixel size from the JPEG header only.
     *
     * `inJustDecodeBounds` parses the header without allocating a bitmap, so this is cheap enough
     * to run on every capture and avoids the memory spike of a full decode on a 12 MP file.
     *
     * @return the width and height, or null when the header cannot be parsed or reports a
     *   non-positive size - a file that is not a usable JPEG.
     */
    private fun readDimensions(file: File): Pair<Int, Int>? {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, options)
        val width = options.outWidth
        val height = options.outHeight
        if (width <= 0 || height <= 0) return null
        return width to height
    }

    /**
     * Decides what to do about `WRITE_EXTERNAL_STORAGE`, asking for it when the answer is "not yet".
     *
     * Runs on every publish, and costs nothing on API 29+: [LegacyWritePermission.requiresGrant]
     * short-circuits before the permission probe, which matters because the permission is declared
     * with `maxSdkVersion="28"` and therefore always answers "denied" on a modern device.
     *
     * The request is bounded by [PERMISSION_REQUEST_TIMEOUT_MS]. A prompt the user never answers -
     * they pressed home, the dialog was dismissed by a configuration change - must not leave the
     * capture suspended forever holding a master and a bound use case; on timeout the decision is a
     * refusal and the photo is reported as saved to app storage, which is true and actionable.
     */
    private suspend fun ensureLegacyWritePermission(): LegacyWritePermission.Decision {
        val apiLevel = Build.VERSION.SDK_INT
        if (!LegacyWritePermission.requiresGrant(apiLevel)) {
            return LegacyWritePermission.Decision.NOT_NEEDED
        }
        val initial = LegacyWritePermission.decide(apiLevel, hasLegacyWritePermission())
        if (initial != LegacyWritePermission.Decision.REQUEST) {
            return initial
        }

        Log.i(TAG, LegacyWritePermission.requestRationale())
        val granted = try {
            withTimeoutOrNull(PERMISSION_REQUEST_TIMEOUT_MS) {
                legacyWritePermissionRequester.request()
            }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (throwable: Throwable) {
            Log.w(TAG, "The storage permission request failed: ${describe(throwable)}", throwable)
            null
        }

        val decision = LegacyWritePermission.afterRequest(apiLevel, granted)
        if (decision == LegacyWritePermission.Decision.REFUSED) {
            Log.w(TAG, "The storage grant did not arrive; the gallery copy will be skipped")
        }
        return decision
    }

    /**
     * Whether `WRITE_EXTERNAL_STORAGE` is held right now.
     *
     * Only consulted on the legacy levels: see [ensureLegacyWritePermission].
     */
    private fun hasLegacyWritePermission(): Boolean = ContextCompat.checkSelfPermission(
        context,
        Manifest.permission.WRITE_EXTERNAL_STORAGE,
    ) == PackageManager.PERMISSION_GRANTED

    /**
     * Announces a capture whose caller is no longer listening.
     *
     * The return value of [captureDetailed] goes nowhere when the coroutine that awaited it was
     * cancelled, which is why a cancelled capture used to be completely silent. This is the other
     * channel: a log line always, and [onCaptureAbandoned] when the app supplied one. It runs at
     * most once per capture - [reported] is the guard, because it is called both inside and after
     * the NonCancellable wrapper.
     */
    private fun reportAbandoned(
        outcome: CaptureOutcome,
        callerJob: Job?,
        reported: AtomicBoolean,
    ) {
        if (callerJob == null || callerJob.isActive) return
        if (!reported.compareAndSet(false, true)) return
        Log.w(
            TAG,
            "The capture finished after its caller was cancelled; the photo was kept: " +
                "${outcome.result}",
        )
        Trace.warn(
            Trace.AREA_CAMERA,
            "capture.abandoned",
            "the caller was cancelled; the photo was kept",
        )
        onCaptureAbandoned?.invoke(outcome)
    }

    /**
     * Deletes [file] if it exists, logging a failure instead of throwing.
     *
     * Deliberately not a suspending call and not wrapped in a coroutine context: cleanup must run
     * even when the job that owns it is already cancelled, which is exactly when it matters.
     */
    private fun deleteQuietly(file: File) {
        try {
            if (file.exists() && !file.delete()) {
                Log.w(TAG, "Could not delete the temporary capture file ${file.name}")
                Trace.warn(Trace.AREA_CAMERA, "capture.cleanup-failed", "could not delete " + file.name)
            }
        } catch (security: SecurityException) {
            Log.w(TAG, "Could not delete the temporary capture file ${file.name}", security)
            Trace.error(Trace.AREA_CAMERA, "capture.cleanup-failed", security, file.name)
        }
    }

    /**
     * Why there is no gallery copy, as one short label.
     *
     * The full throwable is already in [CaptureResult.Success.galleryPublishFailure] and in the
     * `gallery.publish-failed` line; this is the one-word answer the capture line carries so a
     * reader does not have to join two lines to learn why the photo is missing from the gallery.
     */
    private fun galleryLabel(success: CaptureResult.Success): String =
        success.galleryPublishFailure?.javaClass?.name ?: "not-published"

    private fun failed(reason: String, cause: Throwable?): CaptureOutcome =
        CaptureOutcome(result = CaptureResult.Failure(reason, cause), galleryPublish = null)

    private fun describe(throwable: Throwable): String =
        throwable.message ?: throwable::class.java.simpleName

    /** Internal carrier so the callback can report either a saved URI or an error. */
    private data class SaveOutcome(
        val uri: Uri?,
        val error: Throwable?,
    )

    private companion object {
        const val ORIGINALS_DIRECTORY = "originals"
        const val MAX_NAME_ATTEMPTS = 8

        /**
         * How long a capture waits for the storage prompt before treating it as refused.
         *
         * Long enough for a person to read the dialog and tap; short enough that a dialog nobody
         * answers does not pin a capture (and the bound ImageCapture use case) indefinitely. On
         * timeout the photo is kept and reported as app-only, which is recoverable - the user can
         * grant the permission and the next save publishes.
         */
        const val PERMISSION_REQUEST_TIMEOUT_MS = 90_000L

        /**
         * One tag for the whole capture-and-publish story, shared with [MediaStoreWriter] so that a
         * single `adb logcat -s SightlineCapture` shows the shutter, the private write, both publish
         * attempts and the outcome. Two tags would force whoever debugs the next report to guess
         * which one to filter.
         */
        const val TAG: String = CAPTURE_TAG
    }
}

/**
 * Rewrites a captured JPEG so its pixels are upright and cut to the planned rectangle.
 *
 * WHY this is an interface with one Android implementation: the work needs a real [Bitmap] and a
 * real [ExifInterface], neither of which can be constructed on a plain JVM, while the decision it is
 * handed ([CaptureCrop]) is pure and is unit-tested there. Naming the seam keeps the Android half a
 * small, reviewable class instead of logic woven through [CaptureController], and lets a test
 * substitute a cropper that fails - which is the case that must never cost the user a photo.
 *
 * CONTRACT, load-bearing: on [CropWriteResult.Failed] the source file is unchanged, byte for byte.
 * Implementations write the crop somewhere else and move it into place only when it is complete.
 */
interface ShotCropper {

    /**
     * Rewrites [source] in place so it holds exactly [CaptureCrop.rect] of the upright frame, turned
     * upright and tagged as such.
     *
     * @return [CropWriteResult.Written] with the pixel size actually written, or
     *   [CropWriteResult.Failed] when [source] was left alone.
     */
    suspend fun applyCrop(source: File, plan: CaptureCrop): CropWriteResult
}

/** The outcome of [ShotCropper.applyCrop]. */
sealed class CropWriteResult {

    /** The file was replaced by an upright crop of [width] x [height] pixels. */
    data class Written(val width: Int, val height: Int) : CropWriteResult()

    /** The file was left untouched, and [cause] says why. */
    data class Failed(val cause: Throwable) : CropWriteResult()
}

/**
 * The real cropper: decodes the master, turns it upright, cuts it, re-encodes it and puts it back.
 *
 * ## Why the rotation happens here and in this order
 *
 * CameraX writes a portrait shot as a landscape pixel grid plus an EXIF orientation tag. The pixels
 * are therefore turned *first*, using the turns [CaptureCrop.transform] was built from, and the crop
 * rect - which [CropGeometry.cropForRotation] expressed in that same upright frame - is applied
 * second. Cropping first and turning afterwards is the same picture only when the crop happens to be
 * symmetric, and is otherwise the sideways-photo bug. The rewritten file then stores upright pixels,
 * so its orientation tag is set to [ExifInterface.ORIENTATION_NORMAL]: leaving the old tag on turned
 * pixels would rotate the photo twice, which is the other half of the same bug.
 *
 * ## Why a failure cannot cost the photo
 *
 * The master is never opened for writing. The crop is encoded into a sibling file and renamed over
 * the master, so the only two states this class can leave behind are "the original JPEG" and "a
 * complete crop of it". Any throwable removes the sibling and reports
 * [CropWriteResult.Failed].
 *
 * ## Known cost
 *
 * A full-resolution decode of a 12 MP shot is roughly 48 MB of heap, plus the turned copy when the
 * tag is not 1. That is why the no-op case is filtered out before this class is called, and why a
 * capture that is already the right shape is never re-encoded.
 */
class AndroidShotCropper : ShotCropper {

    override suspend fun applyCrop(source: File, plan: CaptureCrop): CropWriteResult =
        withContext(Dispatchers.IO) {
            val directory = source.absoluteFile.parentFile
                ?: return@withContext CropWriteResult.Failed(
                    IOException("the master has no directory: " + source.name),
                )
            val replacement = File(directory, source.name + REPLACEMENT_SUFFIX)
            try {
                val size = writeCropped(source = source, destination = replacement, plan = plan)
                moveIntoPlace(source = source, replacement = replacement)
                CropWriteResult.Written(width = size.first, height = size.second)
            } catch (cancellation: CancellationException) {
                deleteQuietly(replacement)
                throw cancellation
            } catch (throwable: Throwable) {
                // Removes the half-written replacement, never the master: the master was only ever
                // read. This is the keep-on-failure rule at the point where it is cheapest.
                deleteQuietly(replacement)
                Log.w(
                    CAPTURE_TAG,
                    "Could not crop " + source.name + " to " + plan.aspect.label() +
                        " (" + throwable.javaClass.name + "); the uncropped master was kept",
                    throwable,
                )
                CropWriteResult.Failed(throwable)
            }
        }

    /** Decodes, turns, crops and encodes. Returns the size actually written. */
    private fun writeCropped(source: File, destination: File, plan: CaptureCrop): Pair<Int, Int> {
        val stored = BitmapFactory.decodeFile(source.absolutePath)
            ?: throw IOException("the JPEG could not be decoded: " + source.name)
        try {
            val upright: Bitmap = if (plan.transform.needsTransform) {
                turn(source = stored, transform = plan.transform)
            } else {
                stored
            }
            try {
                val rect = plan.rect
                if (rect.right > upright.width || rect.bottom > upright.height) {
                    throw IOException(
                        "the planned crop " + rect.width + "x" + rect.height + " escapes the " +
                            upright.width + "x" + upright.height + " upright frame",
                    )
                }
                val cropped = Bitmap.createBitmap(
                    upright,
                    rect.left,
                    rect.top,
                    rect.width,
                    rect.height,
                )
                try {
                    writeJpeg(bitmap = cropped, destination = destination)
                    carryExif(source = source, destination = destination)
                    return cropped.width to cropped.height
                } finally {
                    // createBitmap returns its source unchanged when the rect covers the whole
                    // frame; recycling twice would be a bug, so identity is checked.
                    if (cropped !== upright) {
                        cropped.recycle()
                    }
                }
            } finally {
                if (upright !== stored) {
                    upright.recycle()
                }
            }
        } finally {
            stored.recycle()
        }
    }

    /**
     * Turns [source] upright: [ExifTransform.turns] clockwise quarter turns, then a horizontal flip
     * when the tag said the pixels are mirrored.
     *
     * The order is fixed by the EXIF set itself - every mirrored tag means "turn N quarter turns,
     * then flip horizontally" - and `postScale` composes after `postRotate`, which is exactly that
     * order. The flip changes neither the frame size nor its centre, which is why the centred crop
     * rect stays valid on a mirrored frame.
     */
    private fun turn(source: Bitmap, transform: ExifTransform): Bitmap {
        val matrix = Matrix()
        matrix.postRotate(transform.turns * 90f)
        if (transform.mirrored) {
            matrix.postScale(-1f, 1f)
        }
        return Bitmap.createBitmap(source, 0, 0, source.width, source.height, matrix, true)
    }

    /**
     * Encodes [bitmap] into [destination] as JPEG.
     *
     * [CROP_JPEG_QUALITY] is high because this is a second-generation encode of a photo the user
     * already took: the crop is worth a little quality, a visible blockiness is not.
     */
    private fun writeJpeg(bitmap: Bitmap, destination: File) {
        FileOutputStream(destination).use { stream ->
            val encoded = bitmap.compress(Bitmap.CompressFormat.JPEG, CROP_JPEG_QUALITY, stream)
            stream.flush()
            if (!encoded) {
                throw IOException("the cropped JPEG could not be encoded")
            }
        }
    }

    /**
     * Carries the tags the app consumes from [source] onto [destination], then marks the result
     * upright.
     *
     * Best effort on purpose, and the same trade [MediaStoreWriter] makes: a photo without its
     * exposure specs is still the user's photo, and the pixels on disk are already upright, so a
     * missing orientation tag decodes correctly. The orientation is written after the copied tags
     * so a partial failure cannot leave a stale rotation on an image that has already been turned.
     */
    private fun carryExif(source: File, destination: File) {
        try {
            val from = ExifInterface(source.absolutePath)
            val values = ArrayList<Pair<String, String>>(CARRIED_EXIF_TAGS.size)
            for (tag in CARRIED_EXIF_TAGS) {
                val value = from.getAttribute(tag) ?: continue
                values.add(tag to value)
            }
            val to = ExifInterface(destination.absolutePath)
            for ((tag, value) in values) {
                to.setAttribute(tag, value)
            }
            to.setAttribute(
                ExifInterface.TAG_ORIENTATION,
                ExifInterface.ORIENTATION_NORMAL.toString(),
            )
            to.saveAttributes()
        } catch (throwable: Throwable) {
            Log.w(
                CAPTURE_TAG,
                "The cropped file carries no EXIF (" + throwable.javaClass.name +
                    "); its pixels are already upright, so it still displays correctly",
                throwable,
            )
        }
    }

    /**
     * Moves the finished crop over the master.
     *
     * A rename, not a copy, because rename is atomic within a directory: the master is either the
     * untouched original or the finished crop, never a half-written file. A failed rename leaves
     * both files intact and reports a failure, which the caller turns into "keep the original".
     */
    private fun moveIntoPlace(source: File, replacement: File) {
        if (!replacement.renameTo(source)) {
            throw IOException("could not move the cropped JPEG over " + source.name)
        }
    }

    /** Deletes [file] if it exists, logging instead of throwing: this runs on the failure path. */
    private fun deleteQuietly(file: File) {
        try {
            if (file.exists() && !file.delete()) {
                Log.w(CAPTURE_TAG, "Could not delete the discarded crop file " + file.name)
            }
        } catch (security: SecurityException) {
            Log.w(CAPTURE_TAG, "Could not delete the discarded crop file " + file.name, security)
        }
    }

    private companion object {

        /**
         * Suffix of the staging file. It is not a `.jpg` name, so a file left behind by a process
         * kill cannot be mistaken for a photo by the library's sweep or by MediaStore.
         */
        const val REPLACEMENT_SUFFIX = ".crop.tmp"

        /** Second-generation JPEG quality. See [writeJpeg]. */
        const val CROP_JPEG_QUALITY = 95

        /**
         * The EXIF tags carried onto the cropped file, kept in step with the tags
         * [MediaStoreWriter] copies so the gallery copy and the master describe the photo the same
         * way. The pixel-dimension tags are deliberately absent: they describe the old, larger frame
         * and would be a lie on the cropped one.
         */
        val CARRIED_EXIF_TAGS = arrayOf(
            ExifInterface.TAG_DATETIME,
            ExifInterface.TAG_DATETIME_ORIGINAL,
            ExifInterface.TAG_DATETIME_DIGITIZED,
            ExifInterface.TAG_SUBSEC_TIME_ORIGINAL,
            ExifInterface.TAG_MAKE,
            ExifInterface.TAG_MODEL,
            ExifInterface.TAG_LENS_MODEL,
            ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY,
            ExifInterface.TAG_EXPOSURE_TIME,
            ExifInterface.TAG_F_NUMBER,
            ExifInterface.TAG_APERTURE_VALUE,
            ExifInterface.TAG_FOCAL_LENGTH,
            ExifInterface.TAG_FLASH,
            ExifInterface.TAG_WHITE_BALANCE,
        )
    }
}

/**
 * A capture result plus the gallery publish detail behind it.
 *
 * Why this exists instead of a field on [CaptureResult.Success]: the confirmation has three states
 * ("Saved to gallery", "Saved to gallery, metadata incomplete", "Saved to app only") and the third
 * piece of information - whether the EXIF came with the photo - is only known to the publisher.
 * [CaptureResult.Success] carries a URI and a failure, which is two of the three answers; this type
 * carries the third so [userMessage] can be truthful instead of inferring from a null URI.
 *
 * @param result what [CaptureController.capture] would have returned.
 * @param galleryPublish the publish detail, or null when no publish was attempted (the capture
 *   failed before the master existed).
 */
data class CaptureOutcome(
    val result: CaptureResult,
    val galleryPublish: GalleryPublishResult?,
) {

    /**
     * What the user should be told, or null when there is nothing to confirm (a failed capture has
     * a [CaptureResult.Failure.reason] instead).
     */
    val confirmation: CaptureConfirmation?
        get() = when (result) {
            is CaptureResult.Failure -> null
            is CaptureResult.Success -> galleryPublish?.confirmation
                ?: if (result.galleryUri != null) {
                    CaptureConfirmation.SavedToGallery
                } else {
                    CaptureConfirmation.SavedToAppOnly
                }
        }

    /**
     * A ready-made confirmation string for the UI.
     *
     * The name is included because "Saved to gallery" alone does not tell the user *which* photo,
     * and the gallery copy's name is the one they will see in the file manager. On a failed capture
     * this returns the failure reason, so a caller can use one string for both branches.
     */
    val userMessage: String
        get() = when (val outcome = result) {
            is CaptureResult.Failure -> outcome.reason
            is CaptureResult.Success -> {
                val message = confirmation?.message ?: CaptureConfirmation.SavedToAppOnly.message
                val name = outcome.galleryUri?.lastPathSegment?.substringAfterLast('/')
                    ?: outcome.uri.lastPathSegment?.substringAfterLast('/')
                if (name == null) message else "$message - $name"
            }
        }
}

/**
 * The single log tag for the capture story, kept in step with `CaptureController.TAG`.
 *
 * It is a file-level constant so the permission requester below can use the same tag: one
 * `adb logcat -s SightlineCapture` has to show the shutter, the prompt and the publish, and a
 * second tag would force whoever debugs the next report to guess which one to filter.
 */
private const val CAPTURE_TAG = "SightlineCapture"

/**
 * Shows the `WRITE_EXTERNAL_STORAGE` prompt through the Activity the capture was started from.
 *
 * ## Why this is a fragment
 *
 * Android delivers a permission result to whoever *asked*, through
 * `onRequestPermissionsResult`. A `Context` cannot receive one, and the modern
 * `registerForActivityResult` API has to be called before the Activity is started, which is far
 * too early for a shutter press. A retained-until-answered fragment attached for the duration of
 * the dialog is the only route from a `Context` to a result, and it needs no dependency that
 * `:camera` does not already have: `android.app.Fragment` is a platform class, whereas
 * `androidx.fragment` is a separate artifact this module does not declare.
 *
 * ## Why it fails quietly to a boolean
 *
 * Every path that cannot show a prompt - no Activity in the context chain, a transaction that
 * throws, a dialog that never calls back - returns false rather than throwing. A shutter press
 * must not fail because a permission dialog could not be shown; it must produce a photo in app
 * storage and a message that says so. The log line names the cause so the failure is diagnosable
 * rather than mysterious.
 */
private class ActivityLegacyWritePermissionRequester(
    private val context: Context,
) : LegacyWritePermissionRequester {

    override suspend fun request(): Boolean {
        val activity = findActivity()
        if (activity == null) {
            Log.w(CAPTURE_TAG, LegacyWritePermission.noRequesterDetail())
            return false
        }

        val answer = CompletableDeferred<Boolean>()
        LegacyWritePermissionPromptFragment.pending = answer

        val attached = try {
            withContext(Dispatchers.Main.immediate) {
                activity.fragmentManager
                    .beginTransaction()
                    .add(LegacyWritePermissionPromptFragment(), PROMPT_FRAGMENT_TAG)
                    .commitAllowingStateLoss()
                true
            }
        } catch (cancellation: CancellationException) {
            LegacyWritePermissionPromptFragment.pending = null
            throw cancellation
        } catch (throwable: Throwable) {
            Log.w(
                CAPTURE_TAG,
                "Could not attach the storage permission prompt: ${throwable.javaClass.name}",
                throwable,
            )
            LegacyWritePermissionPromptFragment.pending = null
            false
        }
        if (!attached) return false
        return answer.await()
    }

    /** The Activity behind [context], unwrapping context wrappers. */
    private fun findActivity(): Activity? {
        var candidate: Context? = context
        while (candidate is ContextWrapper) {
            if (candidate is Activity) return candidate
            candidate = candidate.baseContext
        }
        return candidate as? Activity
    }

    private companion object {
        const val PROMPT_FRAGMENT_TAG = "sightline.legacy-write-permission"
    }
}

/**
 * The fragment that owns the permission request while the dialog is up.
 *
 * No constructor arguments on purpose: the platform recreates fragments with a no-arg constructor
 * after a configuration change, and a fragment that took the answer channel as a parameter would
 * crash with `InstantiationException` at exactly the moment the prompt is on screen. The channel
 * therefore lives in the companion, which is safe because only one capture can be waiting on a
 * prompt at a time - the shutter is serialised by the viewfinder.
 */
@Suppress("DEPRECATION")
private class LegacyWritePermissionPromptFragment : Fragment() {

    override fun onStart() {
        super.onStart()
        requestPermissions(
            arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE),
            WRITE_PERMISSION_REQUEST_CODE,
        )
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != WRITE_PERMISSION_REQUEST_CODE) return
        val granted = grantResults.isNotEmpty() &&
            grantResults[0] == PackageManager.PERMISSION_GRANTED
        pending?.complete(granted)
        pending = null
        removeSelf()
    }

    override fun onDestroy() {
        super.onDestroy()
        // The dialog can go away without an answer - the Activity was destroyed, the user backed
        // out. Completing with false resumes the waiting capture with a refusal it can report,
        // instead of leaving it suspended until the caller's timeout.
        pending?.complete(false)
        pending = null
    }

    private fun removeSelf() {
        val manager = fragmentManager ?: return
        try {
            manager.beginTransaction().remove(this).commitAllowingStateLoss()
        } catch (throwable: Throwable) {
            // Best effort: a fragment that cannot be detached is collected with its Activity, and
            // the answer has already been delivered by the time this runs.
            Log.w(
                CAPTURE_TAG,
                "Could not remove the storage permission prompt: ${throwable.javaClass.name}",
                throwable,
            )
        }
    }

    companion object {

        /**
         * The channel for the prompt in flight, or null when no prompt is up.
         *
         * `@Volatile` because it is written on the capture coroutine's thread and read on the main
         * thread from the fragment callbacks.
         */
        @Volatile
        var pending: CompletableDeferred<Boolean>? = null

        /**
         * Arbitrary but stable: it only has to not collide with a request code some other fragment
         * in this Activity uses.
         */
        const val WRITE_PERMISSION_REQUEST_CODE: Int = 0x5347
    }
}
