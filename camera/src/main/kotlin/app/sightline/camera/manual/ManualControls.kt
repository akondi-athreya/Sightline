package app.sightline.camera.manual

import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureRequest
import android.util.Log
import androidx.camera.camera2.interop.Camera2CameraControl
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.CaptureRequestOptions
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.Camera
import app.sightline.camera.capabilities.CameraCapabilities
import com.google.common.util.concurrent.ListenableFuture
import java.util.concurrent.CancellationException
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executor
import kotlin.math.roundToInt

/**
 * What happened to one [ManualControls.apply] or [ManualControls.resetToAuto] call.
 *
 * A sealed result rather than a thrown exception, because none of these outcomes is exceptional: a
 * device that refuses a manual option is a normal phone, and the viewfinder has to keep running. The
 * caller can log [Degraded], show a toast, or simply ignore it; what it must not do is crash.
 */
sealed class ManualApplyResult {

    /** The options were submitted. [settings] is the state after device-range clamping. */
    data class Applied(val settings: ManualSettings) : ManualApplyResult()

    /**
     * The device refused the options, or they failed asynchronously, and the bridge has already
     * fallen back to auto exposure.
     *
     * [reason] is for logs and diagnostics, not for the user: it is deliberately not a localised
     * string.
     */
    data class Degraded(val reason: String) : ManualApplyResult()
}

/**
 * The bridge between [ManualSettings] and camera2's per-request manual controls, via CameraX's
 * Camera2Interop.
 *
 * CameraX's own `CameraControl` has no ISO, shutter or focus API, so manual exposure is only
 * reachable by writing camera2 keys into the repeating capture request. This class owns that, and
 * nothing else: it clamps against the ranges the device reported, builds one
 * [CaptureRequestOptions] per state, submits it, and degrades to auto instead of throwing.
 *
 * ## The AE ordering rule (the trap that silently breaks everything)
 *
 * `CONTROL_AE_MODE` must be `CONTROL_AE_MODE_OFF` *before* `SENSOR_SENSITIVITY` and
 * `SENSOR_EXPOSURE_TIME` take effect. While auto exposure is on, the HAL recomputes sensitivity and
 * exposure time on every frame and overwrites whatever the application asked for. The failure mode
 * is the worst kind: no error, no log, no exception. The camera keeps exposing correctly, the
 * sliders move, and every value is ignored. It looks like the feature works and it does nothing.
 *
 * Practically that means two things, both of which this class does:
 *  1. When a manual exposure value is present, `CONTROL_AE_MODE_OFF` is the FIRST key written into
 *     the options bundle, so the intent is unmistakable in the code and in a captured request dump.
 *     All keys in one bundle are submitted in a single repeating request, so co-presence is what the
 *     HAL actually requires; writing AE first is how a reviewer checks the requirement was met.
 *  2. The whole bundle is replaced, never merged (see [submit]), so a `SENSOR_SENSITIVITY` from an
 *     earlier call can never be left behind in a request that has no `CONTROL_AE_MODE_OFF` beside it.
 *     A stale sensitivity with AE on is exactly the "camera appears to work and ignores the slider"
 *     state, and it is easy to create accidentally with a merge-style API.
 *
 * One honest limitation of the half-manual state: if [ManualSettings] sets only the ISO or only the
 * shutter, AE is still switched off, and the value that was left out does not float - the HAL falls
 * back to its own default for the absent key. That is not something this class can fix without
 * guessing at the user's exposure, so it is stated rather than papered over: a UI that offers ISO
 * should send a shutter speed too.
 *
 * ## Exposure compensation is dropped when AE is off
 *
 * `CONTROL_AE_EXPOSURE_COMPENSATION` is an instruction to the auto-exposure loop: "aim this many
 * stops brighter than your own metering". With `CONTROL_AE_MODE_OFF` there is no loop to instruct,
 * so the value is meaningless, and on some devices it is not merely ignored but rejected as an
 * invalid combination. [apply] therefore writes it only when [ManualSettings.isManual] is false.
 *
 * ## Focus distance is in DIOPTRES, and the scale is inverted
 *
 * `LENS_FOCUS_DISTANCE` is not metres and not a 0..1 slider: it is dioptres, i.e. 1 / metres.
 *   - 0.0 means INFINITY (the furthest setting).
 *   - 1.0 means 1 m, 2.0 means 0.5 m, 10.0 means 10 cm.
 *   - A LARGER value means CLOSER.
 * The largest value a lens accepts is `LENS_INFO_MINIMUM_FOCUS_DISTANCE`, which despite the name is
 * the closest focus, not the furthest; it is the upper bound of [focusRange]. `CONTROL_AF_MODE_OFF`
 * must accompany the distance, otherwise the autofocus algorithm keeps moving the lens and the
 * manual value is a suggestion the HAL discards on the next frame.
 *
 * ## Escape hatch
 *
 * [resetToAuto] clears every manual option and lets CameraX's own auto exposure and autofocus resume.
 * It is the single most important method here: it is what the UI calls when the user leaves pro mode,
 * when the lens is switched, when the app goes to the background, and as the fallback whenever a
 * device refuses a manual option. Without it a phone can be left in a stuck manual exposure with no
 * way back.
 *
 * ## Opt-in annotations, and why `@OptIn` alone is not enough
 *
 * The Camera2Interop APIs are marked experimental. Both annotations are present on purpose:
 * [OptIn] is the Kotlin compiler's opt-in, and `@Suppress("UnsafeOptInUsageError")` silences Android
 * Lint's own check of the same marker. Lint does not read Kotlin's `@OptIn` on a file or class for
 * this purpose, which is why this project's CI reported a warning that `@OptIn` had no effect; the
 * suppression is what actually keeps the build clean. `DEPRECATION` is suppressed because in CameraX
 * 1.7.0 [Camera2CameraControl] is deprecated in favour of the `CameraControl.applyCamera2Interop`
 * extension functions; the deprecated class still works and is the API this task specifies, so it is
 * used deliberately rather than by accident.
 *
 * Threading: CameraX serialises the option updates this class submits, and the futures complete on
 * CameraX's own executor. Callers should stay on the main thread, like [app.sightline.camera.session.CameraSession],
 * so that the ordering against zoom and torch calls is deterministic. Never block on the returned
 * futures from a UI thread; this class only listens to them to log failures.
 */
@Suppress("UnsafeOptInUsageError", "DEPRECATION")
@OptIn(ExperimentalCamera2Interop::class)
class ManualControls private constructor(
    private val camera2Control: Camera2CameraControl,
    /** ISO window the device reports and will honour, or [ManualRange.UNSUPPORTED]. */
    val isoRange: ManualRange,
    /** Shutter window in nanoseconds, or [ManualRange.UNSUPPORTED]. */
    val shutterRange: ManualRange,
    /** Compensation window in thirds of a stop, or [ManualRange.UNSUPPORTED]. */
    val evRange: ManualRange,
    /** Focus window in dioptres, 0 (infinity) up to the closest focus, or [ManualRange.UNSUPPORTED]. */
    val focusRange: ManualRange,
    private val compensationIndexRange: IntRange?,
    private val compensationStepEv: Double,
) {

    /** Runs a listener inline on whatever thread completes the future; avoids a main-thread hop. */
    private val directExecutor: Executor = Executor { runnable -> runnable.run() }

    /**
     * Clamps [settings] to this device's ranges and submits it as one repeating-request override.
     *
     * Returns [ManualApplyResult.Applied] with the clamped state, or [ManualApplyResult.Degraded]
     * after the device refused the options and the bridge reverted to auto. Never throws: a device
     * that rejects a key, or a camera that has just been closed, must degrade to auto exposure, not
     * take down the viewfinder.
     *
     * A state that requests nothing at all is routed to [resetToAuto], so "the user turned everything
     * off" and "clear the overrides" cannot drift apart.
     */
    fun apply(settings: ManualSettings): ManualApplyResult {
        val clamped: ManualSettings = settings.clampedTo(isoRange, shutterRange, evRange, focusRange)
        val builder = CaptureRequestOptions.Builder()
        var optionCount = 0

        // Rule 1 of the AE-ordering trap: AE off goes in first, before any exposure value.
        if (clamped.isManual) {
            builder.setCaptureRequestOption(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
            optionCount += 1
        }

        val iso = clamped.iso
        if (iso != null) {
            // AE is already off above when this is reached, which is the whole point of the ordering.
            builder.setCaptureRequestOption(CaptureRequest.SENSOR_SENSITIVITY, iso)
            optionCount += 1
        }

        val shutterNanos = clamped.shutterNanos
        if (shutterNanos != null) {
            builder.setCaptureRequestOption(CaptureRequest.SENSOR_EXPOSURE_TIME, shutterNanos)
            optionCount += 1
        }

        // Compensation rides on the AE loop, so it is only meaningful while that loop is running.
        val evSteps = clamped.exposureCompensation
        if (evSteps != null && !clamped.isManual) {
            val rawIndex = rawCompensationIndex(evSteps)
            if (rawIndex != null) {
                builder.setCaptureRequestOption(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, rawIndex)
                optionCount += 1
            }
        }

        val dioptres = clamped.focusDioptres
        if (dioptres != null) {
            // AF off must accompany a manual distance, or autofocus overwrites it on the next frame.
            builder.setCaptureRequestOption(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
            builder.setCaptureRequestOption(CaptureRequest.LENS_FOCUS_DISTANCE, dioptres)
            optionCount += 2
        }

        if (optionCount == 0) return resetToAuto()

        return submit(builder.build(), clamped)
    }

    /**
     * Clears every manual option and hands exposure and focus back to the camera.
     *
     * Clearing rather than setting "auto" values is deliberate: it removes this class's overrides
     * entirely, so CameraX's own repeating request (with whatever AE and AF modes its use cases
     * configured) takes over again. Writing an explicit `CONTROL_AE_MODE_ON` here would pin a mode
     * that CameraX may want to change itself, for example for flash or for tap-to-focus.
     */
    fun resetToAuto(): ManualApplyResult {
        val future: ListenableFuture<Void?> = try {
            camera2Control.clearCaptureRequestOptions()
        } catch (runtime: RuntimeException) {
            Log.w(TAG, "Could not clear the manual capture options", runtime)
            return ManualApplyResult.Degraded("the device rejected the return to auto exposure")
        }
        future.addListener({ logAsyncFailure(future, "resetToAuto") }, directExecutor)
        return ManualApplyResult.Applied(ManualSettings.AUTO)
    }

    /**
     * Submits [options] as the complete set of overrides for this camera.
     *
     * Replace, not merge: `setCaptureRequestOptions` discards the previously applied bundle before
     * installing the new one, which is what makes the AE-ordering rule hold across calls. With a
     * merge-style call, moving from ISO 800 back to auto exposure would leave `SENSOR_SENSITIVITY`
     * in the request with no `CONTROL_AE_MODE_OFF`, and the HAL would quietly ignore it while the UI
     * claimed ISO 800. Replacing also means an option removed from the state genuinely disappears.
     */
    private fun submit(options: CaptureRequestOptions, applied: ManualSettings): ManualApplyResult {
        val future: ListenableFuture<Void?> = try {
            camera2Control.setCaptureRequestOptions(options)
        } catch (runtime: RuntimeException) {
            // A device that validates options synchronously throws here: unknown key, value outside
            // the reported range, or a camera that has just been closed.
            Log.w(TAG, "The device rejected the manual capture options; reverting to auto", runtime)
            forceAuto()
            return ManualApplyResult.Degraded("the device rejected the manual capture options")
        }
        future.addListener({ logAsyncFailure(future, "apply") }, directExecutor)
        return ManualApplyResult.Applied(applied)
    }

    /**
     * Best-effort clear after a rejected apply.
     *
     * A device that threw may have half-applied a bundle, so this is the difference between "auto
     * exposure" and "stuck at whatever ISO happened to land". Its own failure is logged and dropped:
     * there is nothing left to degrade to.
     */
    private fun forceAuto() {
        try {
            camera2Control.clearCaptureRequestOptions()
        } catch (runtime: RuntimeException) {
            Log.w(TAG, "Could not clear the manual capture options after a rejection", runtime)
        }
    }

    /**
     * Logs why an asynchronous submission failed.
     *
     * The future fails with `CameraControl.OperationCanceledException` when newer options supersede
     * these, which is routine while a slider is being dragged and not worth surfacing; a genuine
     * [ExecutionException] means the session rejected the request and is worth a warning.
     */
    private fun logAsyncFailure(future: ListenableFuture<Void?>, operation: String) {
        try {
            future.get()
        } catch (cancellation: CancellationException) {
            Log.d(TAG, "Manual capture options were superseded during $operation")
        } catch (execution: ExecutionException) {
            Log.w(TAG, "Manual capture options failed during $operation", execution.cause ?: execution)
        } catch (interruption: InterruptedException) {
            Thread.currentThread().interrupt()
            Log.w(TAG, "Interrupted while applying manual capture options during $operation", interruption)
        }
    }

    /**
     * Converts thirds of a stop into the device's own compensation index.
     *
     * [ManualSettings.exposureCompensation] is device-independent (thirds), while
     * `CONTROL_AE_EXPOSURE_COMPENSATION` counts steps of `CONTROL_AE_COMPENSATION_STEP`, which is
     * 1/3 EV on most phones and 1/2 EV on some. Returning null means "no honest conversion", which
     * the caller treats as "do not send the key" rather than as zero compensation.
     */
    private fun rawCompensationIndex(evSteps: Int): Int? {
        val indexRange = compensationIndexRange ?: return null
        if (compensationStepEv <= 0.0) return null
        val raw = (evSteps.toDouble() / ManualSettings.EV_STEPS_PER_EV / compensationStepEv).roundToInt()
        return raw.coerceIn(indexRange.first, indexRange.last)
    }

    companion object {
        private const val TAG = "ManualControls"

        /** Dioptres at infinity. Named so the inversion is not silently re-derived at a call site. */
        const val INFINITY_DIOPTRES: Float = 0f

        /**
         * Builds the bridge for a bound camera, or null when this camera cannot be driven through
         * camera2 interop at all (a non-camera2 backend, or a camera that is not ready yet).
         *
         * Every range comes from real device data, and each one is gated by [CameraCapabilities]
         * before it is trusted. That gating matters as much as the clamping: the probe reports the
         * ranges the hardware *claims*, and a LEGACY device claims manual sensor control and then
         * ignores every request. Clamping to a range that must not be used would produce a slider
         * that moves and does nothing, so an ungated control is turned into
         * [ManualRange.UNSUPPORTED], which in turn nulls the value out.
         *
         * [capabilities] may be null (the probe failed); the result is then a bridge with no manual
         * ranges, which is the same state as a device that cannot do manual exposure.
         */
        fun create(camera: Camera, capabilities: CameraCapabilities?): ManualControls? {
            val control: Camera2CameraControl = try {
                Camera2CameraControl.from(camera.cameraControl)
            } catch (illegalArgument: IllegalArgumentException) {
                Log.w(TAG, "The bound camera is not camera2-backed; manual controls are unavailable", illegalArgument)
                return null
            } catch (illegalState: IllegalStateException) {
                Log.w(TAG, "Manual controls were requested before the camera was ready", illegalState)
                return null
            }

            // Characteristics are the only source for focus travel and compensation geometry; the
            // probe record carries neither. Losing them must not cost us ISO and shutter, so this
            // failure degrades to unsupported focus and EV instead of to no bridge at all.
            val cameraInfo: Camera2CameraInfo? = try {
                Camera2CameraInfo.from(camera.cameraInfo)
            } catch (illegalArgument: IllegalArgumentException) {
                Log.w(TAG, "Camera2 characteristics are unavailable; focus and EV stay disabled", illegalArgument)
                null
            }

            val lens = capabilities

            val isoRange = if (lens != null && lens.canSetIso) {
                ManualRange.fromIntBounds(lens.isoRange?.first, lens.isoRange?.last)
            } else {
                ManualRange.UNSUPPORTED
            }

            val shutterRange = if (lens != null && lens.canSetShutter) {
                ManualRange.fromNanosBounds(lens.shutterRangeNs?.first, lens.shutterRangeNs?.last)
            } else {
                ManualRange.UNSUPPORTED
            }

            val closestFocusDioptres: Float? = cameraInfo?.let {
                readCharacteristic(it, CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE)
            }
            val focusRange = if (lens != null && lens.canSetManualFocus) {
                // 0 dioptres (infinity) is always reachable; the closest focus bounds the other end.
                ManualRange.fromBounds(INFINITY_DIOPTRES, closestFocusDioptres)
            } else {
                ManualRange.UNSUPPORTED
            }

            val compensationRange = cameraInfo?.let {
                readCharacteristic(it, CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)
            }
            val compensationStep = cameraInfo?.let {
                readCharacteristic(it, CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)
            }
            val stepEv = if (compensationStep != null && compensationStep.denominator != 0) {
                compensationStep.numerator.toDouble() / compensationStep.denominator
            } else {
                0.0
            }
            val indexRange: IntRange? = if (compensationRange != null &&
                compensationRange.lower <= compensationRange.upper
            ) {
                IntRange(compensationRange.lower, compensationRange.upper)
            } else {
                null
            }
            val evRange = if (lens != null && lens.canSetEv && indexRange != null && stepEv > 0.0) {
                ManualRange.of(
                    (indexRange.first * stepEv * ManualSettings.EV_STEPS_PER_EV).toFloat(),
                    (indexRange.last * stepEv * ManualSettings.EV_STEPS_PER_EV).toFloat(),
                )
            } else {
                ManualRange.UNSUPPORTED
            }

            return ManualControls(
                camera2Control = control,
                isoRange = isoRange,
                shutterRange = shutterRange,
                evRange = evRange,
                focusRange = focusRange,
                compensationIndexRange = indexRange,
                compensationStepEv = stepEv,
            )
        }

        /**
         * Reads one camera2 characteristic, treating "this device does not have it" as null.
         *
         * `getCameraCharacteristic` throws [IllegalArgumentException] for a key the camera does not
         * support, which is a normal difference between devices rather than an error worth
         * propagating.
         */
        private fun <T> readCharacteristic(
            info: Camera2CameraInfo,
            key: CameraCharacteristics.Key<T>,
        ): T? = try {
            info.getCameraCharacteristic(key)
        } catch (illegalArgument: IllegalArgumentException) {
            Log.w(TAG, "Camera characteristic ${key.name} is unavailable on this device", illegalArgument)
            null
        }
    }
}
