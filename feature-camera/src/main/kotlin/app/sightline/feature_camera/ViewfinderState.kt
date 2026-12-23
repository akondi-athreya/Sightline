package app.sightline.feature_camera

import app.sightline.camera.aspect.ShotAspect
import app.sightline.camera.capabilities.CameraCapabilities
import app.sightline.coach.CoachMode
import app.sightline.coach.detect.DetectRect
import app.sightline.feature_camera.zoom.isStopActive
import app.sightline.feature_camera.zoom.visibleStops
import java.util.Locale
import kotlin.math.round

/**
 * The single source of truth for what the viewfinder screen is doing.
 *
 * Why a sealed interface rather than a bag of booleans: the screen has exactly one thing happening
 * at a time (asking for permission, opening the camera, or showing an image), and several of those
 * states carry data that only makes sense in that state. Modelled this way the composable cannot
 * render "Ready but not permitted", because that combination does not exist as a value.
 *
 * The type is deliberately pure Kotlin. It holds no Context, no CameraX objects and no Compose
 * state, so it can be unit-tested and logged without an Android device. That property is load
 * bearing here: [ViewfinderCapabilities] and [viewfinderCapabilitiesOf] live in this file and are
 * exercised by a plain-JVM test, so nothing in this file may import `android.*` or `androidx.*`.
 */
sealed interface ViewfinderState {

    /** Nothing has been attempted yet. The screen has just entered composition. */
    object Idle : ViewfinderState

    /**
     * The system permission dialog has been requested and we are waiting for the answer.
     *
     * This is a real, visible state: the preview is black while it is current, and the controls
     * must not be drawn as if they could capture.
     */
    object RequestingPermission : ViewfinderState

    /**
     * The user refused camera access.
     *
     * [canAskAgain] is true when the system still allows a second prompt
     * (`shouldShowRequestPermissionRationale` returns true). When it is false the only route left is
     * the app's settings page, so the screen must offer that escape instead of re-prompting forever.
     */
    data class PermissionDenied(val canAskAgain: Boolean) : ViewfinderState

    /** Permission is held and the camera is being opened and bound. */
    object Starting : ViewfinderState

    /**
     * The preview is live and the controls may be enabled.
     *
     * [capabilities] is the *UI-facing* profile of the lens that is actually bound, not the raw
     * camera report: it already says which controls this screen is allowed to draw.
     */
    data class Ready(val capabilities: ViewfinderCapabilities) : ViewfinderState

    /** The camera could not be opened. The screen stays alive and offers a retry. */
    data class Failed(val reason: ViewfinderFailure) : ViewfinderState
}

/**
 * Why the viewfinder is not live.
 *
 * Kept coarse on purpose. `CameraSession.start()` reports failure as a Boolean (it logs the cause
 * itself), so inventing a finer taxonomy here would mean fabricating information the session does
 * not hand out.
 */
enum class ViewfinderFailure {
    /** No camera, or the provider/binding could not be obtained. */
    CameraUnavailable,

    /** The binding was rejected, typically because another client already holds the camera. */
    BindingRejected,

    /**
     * A lens switch failed, and `CameraSession.switchLens` left the session fully stopped.
     *
     * WHY this is a case of its own: the switch has one failure mode that the two above do not
     * describe - the camera the user was happily using is still there, it is the *other* lens that
     * could not be bound. Reporting that as [CameraUnavailable] told the user "Another app may be
     * using it" about a camera they were looking through a second earlier, which is both false and
     * unactionable: nothing else is using the camera, the flip is.
     */
    LensSwitchFailed,

    /** Anything the session could not classify. */
    Unknown,
}

/**
 * What the failure panel says, and whether it still offers a way out.
 *
 * WHY a value type: the panel used to hardcode one sentence for every failure and always drew a
 * retry button. The sentence was wrong after a failed flip (see
 * [ViewfinderFailure.LensSwitchFailed]) and the button could be pressed forever on a device whose
 * camera can never open, which is a loop with no exit and no explanation. Both halves are decided
 * here, in a pure function, so the screen only draws what this returns.
 *
 * @property title the headline.
 * @property body one or two sentences of explanation, naming what the user can actually do.
 * @property retryOffered false once retrying has stopped being a reasonable thing to suggest.
 */
data class FailureCopy(
    val title: String,
    val body: String,
    val retryOffered: Boolean,
)

/**
 * How many times the screen re-runs the binding effect before it stops offering a retry.
 *
 * WHY a limit at all: `CameraSession.start()` is a suspend call that can fail in a fraction of a
 * second (no camera, a rejected binding), so a retry button on a device that can never open the
 * camera is a button the user can press as fast as they like with nothing changing. Three attempts
 * is enough to ride out a transient failure - another app letting go of the camera, a provider that
 * was still releasing - and short enough that the fourth press is not what the screen asks for.
 */
const val MaxCameraRetries: Int = 3

/**
 * The failure panel's copy, from what failed and how many retries have already been spent.
 *
 * @param failure what the session reported.
 * @param attempts how many retries the user has already asked for. At or above [MaxCameraRetries]
 *   the panel explains the situation instead of offering another press.
 */
fun failureCopyOf(failure: ViewfinderFailure, attempts: Int): FailureCopy {
    val base = when (failure) {
        ViewfinderFailure.CameraUnavailable -> FailureCopy(
            title = "Camera unavailable",
            body = "Sightline could not open the camera. Another app may be using it.",
            retryOffered = true,
        )
        ViewfinderFailure.BindingRejected -> FailureCopy(
            title = "Camera unavailable",
            body = "Another app is using the camera. Close it, then try again.",
            retryOffered = true,
        )
        // Distinct copy, because the cause is the flip rather than the camera: telling the user
        // that another app holds the camera here sends them to close apps that are not running.
        ViewfinderFailure.LensSwitchFailed -> FailureCopy(
            title = "Could not switch camera",
            body = "The other lens could not be opened, so the camera was stopped. " +
                "Try again to go back to the camera you were using.",
            retryOffered = true,
        )
        ViewfinderFailure.Unknown -> FailureCopy(
            title = "Camera unavailable",
            body = "Sightline could not open the camera.",
            retryOffered = true,
        )
    }
    if (attempts < MaxCameraRetries) return base
    return FailureCopy(
        title = base.title,
        // No count in the sentence: a digit would have to be formatted with Locale.ROOT to keep
        // ASCII numerals in every locale, and "several times" says the same thing without that
        // trap. The instruction is the part that matters - retrying is no longer the answer.
        body = base.body + " Sightline has already tried several times. Close any other app " +
            "that uses the camera, then reopen Sightline.",
        retryOffered = false,
    )
}

/**
 * What the user is told when a capture throws, instead of the exception's own message.
 *
 * WHY not `throwable.message`: it is written for a log, not for a screen. A real report from this
 * build put `java.lang.IllegalStateException: ImageCapture is not bound` in front of a user who had
 * just pressed the shutter - a class name, an internal type, and no statement about whether their
 * photo exists. The cause is already logged by `CaptureController`; the screen's job is to say what
 * happened to the photo and what to do next.
 *
 * @param throwable the throwable the capture path reported, or null when only a failed
 *   [app.sightline.camera.session.CaptureResult.Failure] is known.
 */
fun captureFailureMessage(throwable: Throwable?): String = when (throwable) {
    null -> "The photo could not be saved. Try again."
    is SecurityException -> "Sightline is not allowed to save photos on this device."
    is java.io.IOException -> "The photo could not be saved. Storage is unavailable."
    else -> "The photo could not be saved. Try again."
}

/**
 * The order the aspect chips are shown in: the four shot shapes the product promises.
 *
 * Why a fixed order rather than the order the sensor happens to report: `availableShotAspects`
 * groups its output by *sensor* ratio (4:3 yields 3:4 then 4:5, then 16:9 yields 9:16, then 1:1),
 * so a device that supports everything would render 3:4, 4:5, 9:16, 1:1 and the squares would sit
 * at the far end. Users learn a chip row by position; keeping 1:1 in the third slot everywhere means
 * the row does not reshuffle between the back and front lens. Chips for shapes the lens cannot
 * deliver are filtered out of this list, never added to it.
 */
private val ASPECT_CHIP_ORDER: List<ShotAspect> = listOf(
    ShotAspect.RATIO_3_4,
    ShotAspect.RATIO_4_5,
    ShotAspect.RATIO_1_1,
    ShotAspect.RATIO_9_16,
)

/**
 * Display label for a shot shape, e.g. "3:4".
 *
 * Why this lives here instead of reading a property off [ShotAspect]: the aspect type is owned by
 * the `:camera` module and its presentation form is not part of its contract, so the UI derives the
 * label from the case it is drawing. The `when` is exhaustive over the enum, which means adding a
 * fifth shot shape to `:camera` fails this file at compile time instead of silently rendering a
 * blank chip.
 *
 * The label is written in portrait orientation, matching the chip's meaning: 3:4 is taller than it
 * is wide. Digits are ASCII literals, so no locale can substitute another numeral system.
 */
fun shotAspectLabel(aspect: ShotAspect): String = when (aspect) {
    ShotAspect.RATIO_3_4 -> "3:4"
    ShotAspect.RATIO_4_5 -> "4:5"
    ShotAspect.RATIO_1_1 -> "1:1"
    ShotAspect.RATIO_9_16 -> "9:16"
}

/**
 * Label for the lens's maximum optical-plus-digital zoom, e.g. "5x" or "2.5x".
 *
 * Formatted with [Locale.ROOT] for the same reason every other label in this module is: in a locale
 * that uses Eastern Arabic or Devanagari digits, the default locale would render "٥x" beside ASCII
 * text, and in a comma-decimal locale "2,5x". Root locale pins both. The trailing ".0" is dropped
 * because "5x" is how every camera app writes it; a fractional maximum keeps one decimal.
 */
fun zoomLabel(maxZoomRatio: Float): String {
    val tenths = round(maxZoomRatio * 10f) / 10f
    return if (tenths == round(tenths)) {
        String.format(Locale.ROOT, "%dx", tenths.toInt())
    } else {
        String.format(Locale.ROOT, "%.1fx", tenths)
    }
}

/**
 * Everything the viewfinder draws about zoom, derived in one place.
 *
 * WHY a value type rather than three `remember`ed variables in the composable: the readout, the
 * chips and the highlight have to describe the SAME ratio, and the honest ratio is the one the lens
 * reports - not the one the coach asked for, and not the one the last tap requested. A pinch on a
 * 4x lens, a coach asking for 8x and a chip tap at 2x all end up here, and every one of them is
 * rendered from [ratio], so the number on screen and the chip that is lit cannot disagree.
 *
 * Pure Kotlin, like the rest of this file, so the mapping is testable without a device.
 *
 * @property ratio the zoom ratio the LENS is at, as reported by the camera.
 * @property stops the zoom stops the chips offer, ascending; empty when none are reachable.
 * @property userOverride true once the user has taken the zoom from the coach for this target.
 */
data class ZoomUiState(
    val ratio: Float,
    val stops: List<Float>,
    val userOverride: Boolean,
) {

    /**
     * The readout text, e.g. "1x" or "2.3x".
     *
     * Always derived from [ratio], never from a request: a camera that shows "8x" while the lens
     * sits at 4x is lying about the picture the user is about to take.
     */
    val readout: String
        get() = zoomLabel(ratio)

    /**
     * Whether the chip row is worth drawing.
     *
     * A row of one chip cannot change anything and, being already selected, reads as a broken
     * control; the same rule the aspect chips follow. A fixed-focus lens therefore gets pinch-free
     * honesty: no chips, and the readout says 1x.
     */
    val showsStops: Boolean
        get() = stops.size > 1

    /** True when [stop] is the chip to mark active. */
    fun isActive(stop: Float): Boolean = isStopActive(ratio = ratio, stop = stop)

    companion object {
        /** Nothing bound yet: no chips, 1x, no override. */
        val Unknown: ZoomUiState = ZoomUiState(
            ratio = 1f,
            stops = emptyList(),
            userOverride = false,
        )
    }
}

/**
 * Maps the session's zoom facts onto what the chips and the readout draw.
 *
 * @param range the bound lens's usable range, i.e. `CameraSession.zoomRange`, or null when nothing
 *   is bound or the lens reported nothing usable. Null draws no chips rather than a guessed row.
 * @param appliedRatio the ratio the lens reports it is at, i.e. `CameraSession.zoomRatio`, or null
 *   before the camera has said anything. Null falls back to 1x when the lens can reach it, which is
 *   where a freshly bound lens sits, and to the lens's minimum otherwise - never to a number the
 *   lens could not be at.
 * @param userOverride whether the user has taken the zoom from the coach for this target.
 */
fun zoomUiStateOf(
    range: ClosedFloatingPointRange<Float>?,
    appliedRatio: Float?,
    userOverride: Boolean,
): ZoomUiState {
    val stops = range?.let(::visibleStops).orEmpty()
    return ZoomUiState(
        ratio = zoomRatioOf(appliedRatio = appliedRatio, range = range),
        stops = stops,
        userOverride = userOverride,
    )
}

/**
 * The ratio the readout describes: what the LENS is at, or the most honest guess when it has not
 * said yet.
 *
 * WHY this is a function of its own: the readout is the one number on the viewfinder that can be a
 * silent lie. The defect it fixes was `zoomLabel(capabilities.maxZoomRatio)` - the lens's CEILING -
 * drawn at rest, so a 1x lens displayed "8x" before the user touched anything, and the number never
 * changed as the coach drove the zoom. A camera that says 8x while the picture is at 1x is worse
 * than a camera with no readout at all: it makes every other number on the screen untrustworthy.
 *
 * The fallback is never the ceiling either. With no applied ratio the answer is 1x when the lens can
 * reach it, because that is where a freshly bound lens sits, and the lens's MINIMUM otherwise - the
 * only value the lens is guaranteed to be able to hold. [range] being malformed (`start >
 * endInclusive`, which a vendor HAL can report) falls back the same way rather than throwing from
 * `coerceIn`.
 *
 * @param appliedRatio `CameraSession.zoomRatio`, or null before the camera has reported one.
 * @param range `CameraSession.zoomRange`, or null when nothing usable is bound.
 */
fun zoomRatioOf(appliedRatio: Float?, range: ClosedFloatingPointRange<Float>?): Float {
    val usable = range?.takeIf { it.start.isFinite() && it.endInclusive.isFinite() && it.start <= it.endInclusive }
    val applied = appliedRatio?.takeIf { it.isFinite() && it > 0f }
    if (applied != null) {
        return usable?.let { applied.coerceIn(it.start, it.endInclusive) } ?: applied
    }
    return when {
        usable == null -> 1f
        usable.start <= 1f && usable.endInclusive >= 1f -> 1f
        else -> usable.start
    }
}

/**
 * The zoom readout text: the applied ratio, never the lens's maximum.
 *
 * See [zoomRatioOf] for why the fallback is not the ceiling. Kept as its own function so the screen
 * has one call to make and the rule has one test.
 */
fun zoomReadout(appliedRatio: Float?, range: ClosedFloatingPointRange<Float>?): String =
    zoomLabel(zoomRatioOf(appliedRatio = appliedRatio, range = range))

/**
 * What the bound lens lets the UI do.
 *
 * This is a UI model, not a hardware report. The camera module's report answers "what can the
 * sensor do"; this answers "which controls should the viewfinder draw", which is the only question
 * the composables need answered. Every field is derived from a [CameraCapabilities] value by
 * [viewfinderCapabilitiesOf]; none of them is a constant, because a constant here is a promise the
 * hardware may not keep.
 *
 * Why a separate type at all: the screen draws four things that can each be impossible (flash,
 * aspect chips, zoom, pro controls), and a `false` in this object is a decision already made. A
 * composable that gated on `CameraCapabilities` directly would have to re-derive the same gates,
 * and the second derivation is where they drift apart.
 */
data class ViewfinderCapabilities(
    /** True when the bound lens has a flash unit the app may fire. Drives the flash toggle. */
    val hasFlash: Boolean,
    /**
     * True when a second lens exists to switch to.
     *
     * Supplied by the session, not derived from the capability report: the probe describes one lens
     * at a time, so "is there another one" is a question only the session can answer, and it answers
     * from the lenses it enumerated. This used to be a hardcoded `true`, which drew the flip button
     * on devices with one camera and - worse - on devices where the front camera exists in the
     * report but cannot be bound, where a press left the session stopped with a black preview and a
     * shutter that failed on every press. Hiding the button when there is nothing to flip to is the
     * honest reading of the same fact.
     */
    val canFlipLens: Boolean,
    /**
     * Shot shapes the bound lens can deliver, in chip order.
     *
     * Empty when the sensor size is unknown - an honest "we do not know", which the screen renders
     * as no chips rather than as an invented 3:4.
     */
    val shotAspects: List<ShotAspect>,
    /** True when the lens can honour at least one manual control, i.e. the pro panel is real. */
    val proAvailable: Boolean,
    /** True when the lens reports a zoom range wider than 1x. */
    val canZoom: Boolean,
    /** The reported maximum zoom ratio, or null when the lens did not report one. */
    val maxZoomRatio: Float?,
) {

    /**
     * The shape a capture uses until the user picks another one.
     *
     * Null when nothing is known, which the screen must treat as "do not touch the crop": the
     * caller's `CropGeometry` default is a better guess than anything this object could invent.
     */
    val defaultAspect: ShotAspect?
        get() = shotAspects.firstOrNull()

    /**
     * The chip row is drawn only when there is a choice.
     *
     * A row of one chip cannot change anything, covers part of the image, and - because the single
     * chip would already be selected - reads as a broken control. The one case where this matters
     * is a square-only sensor: [defaultAspect] still reports 1:1, so the capture keeps its shape
     * while the row stays hidden.
     */
    val showsAspectRatioChips: Boolean
        get() = shotAspects.size > 1

    /**
     * Label for the lens's CEILING, or null when the lens reports no zoom range.
     *
     * Never the readout. This is `maxZoomRatio`, the largest ratio the lens can reach, and drawing
     * it at rest is how a 1x lens came to display "8x". The readout is [ZoomUiState.readout], which
     * describes the ratio the lens is actually at - see [zoomRatioOf].
     */
    val zoomLabel: String?
        get() = maxZoomRatio?.let(::zoomLabel)

    companion object {
        /**
         * The profile used when nothing is known about the lens: no report yet, or the probe
         * failed.
         *
         * Every control the REPORT would decide is off. That is the honest reading of "no report",
         * and it is what makes the screen safe to draw before the session has resolved a lens: no
         * flash toggle that would fire nothing, no chip that promises a shape the sensor may
         * reject, no pro affordance over a lens that may be LEGACY.
         *
         * `canFlipLens` is false HERE because this value is the base profile, not a decision about
         * the device: [viewfinderCapabilitiesOf] copies the session's answer onto it when the report
         * is null, so a failed probe no longer takes the flip button with it. This constant must
         * never be returned directly to the screen - that was the defect.
         */
        val NothingKnown: ViewfinderCapabilities = ViewfinderCapabilities(
            hasFlash = false,
            canFlipLens = false,
            shotAspects = emptyList(),
            proAvailable = false,
            canZoom = false,
            maxZoomRatio = null,
        )
    }
}

/**
 * Maps the camera module's capability report onto the controls this screen may draw.
 *
 * The mapping is a straight read of the report, one gate per affordance, because
 * [CameraCapabilities] has already done the hard part: it is where an unrecognised hardware level,
 * a malformed range and a dishonest manual-sensor claim are turned into `false`. Re-deciding any of
 * that here would create a second, divergent opinion about the same hardware. Concretely:
 *
 *  - flash comes from [CameraCapabilities.flashAvailable], a fact about the lens;
 *  - the chips come from [CameraCapabilities.availableShotAspects], which is empty when the sensor
 *    geometry is unknown, so an unknown sensor shows no chips instead of an invented 3:4;
 *  - zoom comes from [CameraCapabilities.canZoom], which is false for a fixed-focus, fixed-zoom
 *    lens and for a missing range;
 *  - the pro affordance comes from [CameraCapabilities.supportsAnyManualControl], which is true
 *    only when a manual control can actually be driven - a LEGACY device fails it, and so does a
 *    FULL device with unusable ISO and shutter ranges.
 *
 * No field of this result is hardcoded to a device class, which is the defect being fixed: the
 * previous implementation returned a fixed "no flash, 4:3 only" profile for every input.
 *
 * @param report the raw report for the bound lens, or null when the session has not resolved one
 *   (probe failure, camera not yet bound). A null report means "unknown", never "nothing": every
 *   control the report would have decided stays off, but [canFlipLens] is carried through
 *   unchanged, because the lens count is the session's fact and the probe failing says nothing
 *   about it.
 * @param canFlipLens whether the session enumerated a lens on the other side of the device. Comes
 *   from the session, not from the report: see [ViewfinderCapabilities.canFlipLens].
 */
fun viewfinderCapabilitiesOf(
    report: CameraCapabilities?,
    canFlipLens: Boolean,
): ViewfinderCapabilities {
    // The flip affordance is NOT dropped here. Returning [ViewfinderCapabilities.NothingKnown]
    // discarded the caller's argument and hardcoded `canFlipLens = false`, so a device whose probe
    // failed lost the selfie camera entirely: the button disappeared, nothing said why, and the
    // only way back was to close and reopen the app and hope the probe succeeded. A missing report
    // is an absence of evidence about the *sensor*; it is not evidence about how many lenses the
    // device has, which the session answered from its own enumeration.
    if (report == null) return ViewfinderCapabilities.NothingKnown.copy(canFlipLens = canFlipLens)

    val available: Set<ShotAspect> = report.availableShotAspects.toSet()
    return ViewfinderCapabilities(
        hasFlash = report.flashAvailable,
        canFlipLens = canFlipLens,
        shotAspects = ASPECT_CHIP_ORDER.filter { aspect -> aspect in available },
        proAvailable = report.supportsAnyManualControl,
        canZoom = report.canZoom,
        maxZoomRatio = report.maxZoomRatio,
    )
}

/**
 * What a press on the flip button should do to the screen, decided from the switch's own result.
 *
 * WHY this is a type rather than two lines inside the click handler: the flip used to be optimistic -
 * the session's Boolean was discarded and the local `isFrontFacing` was inverted unconditionally -
 * so on any device where the rebind failed the UI believed it was on the selfie lens while the
 * frames still came from the back sensor. The bracket is mirrored for a front lens, so the guidance
 * was drawn on the opposite side of the screen from the subject, the preview stayed black, and every
 * shutter press failed with no retry offered. Deciding the outcome in one pure place, from the
 * session's answer and the session's own lens facing, is what makes that impossible: a failed switch
 * has exactly one meaning, [LensFlip.Failed], and the caller has one thing to do with it.
 */
sealed interface LensFlip {

    /**
     * The rebind succeeded.
     *
     * @property isFrontFacing what the SESSION says is bound now - never an inverted copy of what
     *   the UI believed before. The session is the only party that knows which sensor is delivering
     *   frames, and the bracket's mirroring must be derived from it.
     */
    data class Switched(val isFrontFacing: Boolean) : LensFlip

    /** The rebind failed and the session is left fully stopped; the screen must offer a retry. */
    object Failed : LensFlip
}

/**
 * The outcome of a lens switch, from the switch's result and the session's active lens facing.
 *
 * @param switched the Boolean [CameraSession.switchLens] returned.
 * @param activeLensFacingIsFront `session.activeLensFacing == CameraSelector.LENS_FACING_FRONT`, read
 *   AFTER the switch returns. On failure the session restores the lens that was bound, so this is
 *   still the truth and the caller must not move its own copy of the fact.
 * @return [LensFlip.Switched] with the session's facing, or [LensFlip.Failed].
 */
fun lensFlipOutcome(switched: Boolean, activeLensFacingIsFront: Boolean): LensFlip =
    if (switched) {
        LensFlip.Switched(isFrontFacing = activeLensFacingIsFront)
    } else {
        LensFlip.Failed
    }


/**
 * What the last look at the live frame produced, as one value.
 *
 * WHY this is its own type and not a nullable target: "no frame" used to be expressible in exactly one
 * way - `targetRect == null` - and that value is also what an idle screen, a paused camera and a
 * projection failure look like. So a scan that found nothing was indistinguishable from a tap that
 * never registered, and the user was left looking at an unchanged screen, tapping again and again.
 * Naming the outcome makes "nothing worth framing" a state the caption can say out loud, and it makes
 * every path that ends without a frame land on a value rather than on silence (see the class KDoc on
 * `CoachViewModel`, where each such path is closed).
 *
 * The set is deliberately small and total: a scan is either not running ([Idle]), running
 * ([Scanning]), over with a frame ([Found]) or over with nothing ([NothingWorthFraming]). There is no
 * "unknown" member, because an unknown outcome is precisely the defect this type exists to remove.
 */
sealed interface ScanOutcome {

    /** No scan has been asked for, or the last one was cancelled by leaving guidance. */
    object Idle : ScanOutcome

    /**
     * A scan is queued or in flight.
     *
     * The sparkle reads this to draw itself busy. A scan scores the scene of a frame that has not
     * arrived yet, may be retried up to three times, and can wait for the preview's geometry, so it
     * takes hundreds of milliseconds; a control that looks identical before and during the work reads
     * as a control that ignored the tap.
     */
    object Scanning : ScanOutcome

    /** A frame was found: the coach holds a target and the overlay is bracketing it. */
    object Found : ScanOutcome

    /**
     * The scan completed and there was nothing aesthetic to frame.
     *
     * @property reason why, in words a developer can read in a trace and a test can assert on. Never
     *   blank: an empty reason would make this value a silent failure with extra steps.
     */
    data class NothingWorthFraming(val reason: String) : ScanOutcome
}

/**
 * The sentence the caption line shows when a scan found nothing.
 *
 * The product owner's requirement is a plain, short message on the caption line - not a dialog, not a
 * toast, not a modal - followed by one clause telling the user what to do next, because "nothing here"
 * on its own leaves them holding a phone pointed at a wall with no idea whether to wait.
 *
 * "another angle" rather than "another direction" because the sentence has to fit ONE line at 14sp
 * (see [captionFitsOneLine]); the longer wording pushes it past the width of a 360 dp phone and would
 * ellipsise the very clause that tells the user what to do.
 */
const val NOTHING_WORTH_FRAMING_COPY = "Nothing worth framing here. Try another angle."

/**
 * Why a scan ended with nothing, when the scene itself never became scoreable.
 *
 * Three attempts, each on a fresh frame, is the whole budget (see `CoachViewModel.MAX_SCAN_ATTEMPTS`).
 */
const val NOTHING_REASON_NO_SCENE = "Three attempts found nothing scoreable in this view."

/** Why a scan ended with nothing, when it never received a usable preview geometry. */
const val NOTHING_REASON_NO_GEOMETRY =
    "The preview never reported its size, so no frame could be measured."

/** Why a scan ended with nothing, when the queued tap went stale before a frame arrived. */
const val NOTHING_REASON_STALE =
    "The scan waited too long for the next frame and was discarded."

/** Why a scan ended with nothing, when the camera is not delivering analysis frames at all. */
const val NOTHING_REASON_NO_FRAMES =
    "The camera is not delivering frames, so there is nothing to look at."

/**
 * The caption line's text for [outcome], or null when the line says nothing.
 *
 * WHY a function of the outcome rather than a flag on the state: the caption and the sparkle's busy
 * ring must not be able to disagree about whether a scan is running, and both read this one value.
 */
fun scanOutcomeCaption(outcome: ScanOutcome): String? = when (outcome) {
    is ScanOutcome.NothingWorthFraming -> NOTHING_WORTH_FRAMING_COPY
    ScanOutcome.Idle, ScanOutcome.Scanning, ScanOutcome.Found -> null
}

/**
 * The scan outcome implied by the facts the bridge holds.
 *
 * Pure, so the four cases are asserted on a plain JVM instead of by tapping a phone. The order of the
 * branches is the specification:
 *
 * 1. A scan in flight wins over everything: while it runs, the sparkle is busy whatever is still on
 *    screen from the previous target.
 * 2. A target, or any mode other than [CoachMode.OFF], means a frame was found. The mode is checked
 *    as well as the rect because a target that failed to project still means the coach found
 *    something - drawing "nothing worth framing" over a target the coach is holding would be a new
 *    lie in place of the old silence.
 * 3. A recorded empty reason means the last scan finished with nothing.
 * 4. Otherwise nothing has been asked for yet.
 *
 * @param mode what the coach is doing.
 * @param targetRect the drawable target, or null when the overlay has nothing to bracket.
 * @param scanInFlight true while a scan is queued or being applied.
 * @param emptyReason why the last scan found nothing, or null when it found something or has not run.
 */
fun scanOutcomeOf(
    mode: CoachMode,
    targetRect: DetectRect?,
    scanInFlight: Boolean,
    emptyReason: String?,
): ScanOutcome = when {
    scanInFlight -> ScanOutcome.Scanning
    targetRect != null || mode != CoachMode.OFF -> ScanOutcome.Found
    emptyReason != null -> ScanOutcome.NothingWorthFraming(emptyReason)
    else -> ScanOutcome.Idle
}

/**
 * What one failed scan attempt leaves behind.
 *
 * WHY this is separate from [scanOutcomeOf]: the retry budget is the bridge's, and the interesting rule
 * is that exhausting it is NOT a return to [ScanOutcome.Idle]. A scan that retried three times and gave
 * up has to end on [ScanOutcome.NothingWorthFraming], because the user's tap did register and the
 * screen has to say so - the old behaviour of quietly going idle is the exact defect this change is
 * about.
 *
 * @param attemptsUsed how many attempts have now failed, the one just made included.
 * @param maxAttempts the bridge's budget, `CoachViewModel.MAX_SCAN_ATTEMPTS`.
 */
fun scanOutcomeAfterFailedAttempt(attemptsUsed: Int, maxAttempts: Int): ScanOutcome =
    if (attemptsUsed < maxAttempts) {
        ScanOutcome.Scanning
    } else {
        ScanOutcome.NothingWorthFraming(NOTHING_REASON_NO_SCENE)
    }

/** The caption's type size, in sp. Kept here so the fit check and the style cannot drift apart. */
const val CAPTION_TEXT_SP = 14f

/**
 * Mean glyph advance as a fraction of the type size, for the caption's sentence.
 *
 * WHY an estimate rather than a measured string width: measuring needs Compose and a `TextMeasurer`, and
 * this file must stay compilable on a bare JVM (see the file KDoc). 0.5 em is the usual mean advance of
 * lower-case Latin text in a grotesque at this weight, and it over-estimates a sentence of spaces and a
 * full stop, so a sentence that passes here fits in reality.
 */
const val CAPTION_MEAN_GLYPH_EM = 0.5f

/** The caption's rendered width in dp, estimated from its length; see [CAPTION_MEAN_GLYPH_EM]. */
fun captionWidthDp(text: String): Float = text.length * CAPTION_TEXT_SP * CAPTION_MEAN_GLYPH_EM

/**
 * Whether [text] fits the caption line's single line at [availableWidthDp].
 *
 * The line is drawn with `maxLines = 1` and an ellipsis, so a sentence that does not fit loses its
 * ending - which for the nothing-worthy copy is the half that tells the user what to do.
 */
fun captionFitsOneLine(text: String, availableWidthDp: Float): Boolean =
    captionWidthDp(text) <= availableWidthDp


/**
 * Everything the viewfinder draws about the coach, in one value.
 *
 * WHY a single state object rather than four separate ones: the bracket, the
 * caption and the shutter's accent ring have to describe the SAME instant. When
 * they were separate values a recomposition could paint "Ready" beside a grey
 * ring, or a yellow bracket beside a caption from the previous target, and both
 * are lies about what the app is asking the user to do. Deriving all of them
 * from one snapshot makes that impossible.
 *
 * [targetRect] is in normalised SCREEN space (origin top-left of the preview
 * box, `0..1` on both axes), already rotated, mirrored and clamped by
 * `AnalysisBridge.toScreenRect`, so the overlay multiplies it by its own size and
 * draws. No composable in the app applies `FrameMapper` itself.
 *
 * Pure Kotlin on purpose: this type is asserted on in a JVM test and carries no
 * Compose state, no Context and no camera object - it is the boundary between
 * the coach (which owns the decision) and the overlay (which only draws).
 *
 * @property mode what the coach is doing; [CoachMode.OFF] means no guidance.
 * @property targetRect the aesthetic box to bracket, or null when there is
 *   nothing to draw.
 * @property instruction the single caption, already phrased as phone motion, or
 *   null when no instruction is on screen.
 * @property armed true when the framing is inside every tolerance, i.e. the
 *   shutter is about to fire on its own.
 * @property zoomRatio the zoom the lens is being driven to, `1f` being the
 *   widest lens in use.
 * @property canCapture true when a press on the shutter would produce a photo
 *   for the target on screen, i.e. the coach's exactly-once latch is still
 *   open. The shutter ring and the overlay read this so neither of them can
 *   claim "about to fire" over a shutter that cannot.
 * @property analysisAvailable true when the bound camera is delivering analysis
 *   frames. False on a device that had to drop the `ImageAnalysis` use case (and
 *   between a stop and the next bind), in which case no scan can ever complete
 *   and the sparkle must be drawn disabled with an explanation rather than doing
 *   nothing at all.
 * @property scanOutcome what the last look at the frame produced, including the
 *   case that used to have no value at all: nothing worth framing. The caption
 *   line and the sparkle's busy ring both read it, so "I tapped and the screen
 *   did not change" is no longer a state this app can be in.
 */
data class CoachUiState(
    val mode: CoachMode,
    val targetRect: DetectRect?,
    val instruction: String?,
    val armed: Boolean,
    val zoomRatio: Float,
    val canCapture: Boolean,
    val analysisAvailable: Boolean,
    // Defaulted so every existing construction of this type - the tests included - keeps compiling and
    // keeps its meaning: a state built without an outcome is a state in which no scan has been asked
    // for, which is exactly [ScanOutcome.Idle].
    val scanOutcome: ScanOutcome = ScanOutcome.Idle,
) {

    /**
     * True while the user is being coached, i.e. whenever there is something to
     * show. [CoachMode.WATCHING] is not active: the target is up but the app has
     * nothing to say yet, and the mode strip should still read Photo.
     */
    val isGuiding: Boolean
        get() = mode == CoachMode.GUIDING || mode == CoachMode.ARMED || mode == CoachMode.CAPTURING

    /**
     * True when the sparkle can start a scan at all.
     *
     * Without frames the request queue never drains, so a scan is not "slow",
     * it is impossible; the control is disabled rather than silently inert.
     */
    val canScan: Boolean
        get() = analysisAvailable

    companion object {

        /** Nothing scanned, nothing drawn, nothing armed. */
        val Idle: CoachUiState = CoachUiState(
            mode = CoachMode.OFF,
            targetRect = null,
            instruction = null,
            armed = false,
            zoomRatio = 1f,
            canCapture = false,
            analysisAvailable = false,
            scanOutcome = ScanOutcome.Idle,
        )
    }
}

// ---- The mode strip's derivation, kept for the X ------------------------------------------
//
// The strip itself is GONE: the iOS app this screen is modelled on has no Photo/Scan row, and the frame
// is summoned by the sparkle and dismissed by the X (see `docs/FRAMED_UX_SPEC.md`). What survives here is
// the part that was ever worth having - the pure derivation of what "no guidance" means, which the X now
// performs and which `ViewfinderModeTest` pins. Deleting it would have meant two definitions of that
// action (one in the screen, one in the test) instead of one.

/**
 * Which of the strip's two words would be current, if the strip existed.
 *
 * WHY it is still here after the strip was removed: the X performs [StripSelection.Photo]'s action, so
 * the question "does the current mode mean guidance is on?" still has to be answered somewhere, and the
 * answer is the one this function and [stripActionOf] already give. One value makes the illegal
 * combination (both selected) unrepresentable, the same reason [ViewfinderState] is sealed.
 */
enum class StripSelection {
    Photo,
    Scan,
}

/**
 * The mode the current coach state represents, for the one action that still reads it.
 *
 * WHY `mode != OFF` and not [CoachUiState.isGuiding]: `isGuiding` excludes [CoachMode.WATCHING] - and
 * `WATCHING` is exactly the state the app is in right after a scan and after every capture, i.e. whenever
 * a frame is on screen. Anything other than `OFF` means the coach has a target or an instruction, and
 * that is what "there is guidance to leave" means.
 *
 * The `when` is exhaustive over [CoachMode], so a sixth mode cannot be added without this function being
 * updated - the failure mode of an `if` here is a silently wrong answer, which is the defect it fixed.
 */
fun stripSelection(mode: CoachMode): StripSelection = when (mode) {
    CoachMode.OFF -> StripSelection.Photo
    CoachMode.WATCHING,
    CoachMode.GUIDING,
    CoachMode.ARMED,
    CoachMode.CAPTURING,
    -> StripSelection.Scan
}

/**
 * Whether a scan can start, for the strip and the sparkle alike.
 *
 * WHY one function for both affordances: the strip's "Scan" and the sparkle are the same action, and
 * they had two different enable states - the sparkle was gated on `analysisAvailable` and the strip
 * was gated on nothing at all, so a device without analysis frames offered a tappable "Scan" beside
 * a dimmed sparkle. Two controls for one action must agree, so they are computed once.
 *
 * Both halves are required. Without analysis frames the request queue never drains, so the scan is
 * not slow, it is impossible; and with the camera not ready (permission, starting, failed) there is
 * no session to queue onto.
 *
 * @param controlsEnabled true only in [ViewfinderState.Ready].
 * @param analysisAvailable true when the bound camera is delivering analysis frames.
 */
fun scanEnabled(controlsEnabled: Boolean, analysisAvailable: Boolean): Boolean =
    controlsEnabled && analysisAvailable

/**
 * What a tap on one of the strip's two words does.
 *
 * WHY a value and not two lambdas: the strip had two click handlers written inline, and the Photo
 * one was `if (guidanceActive) coach.exitGuidance()`. `guidanceActive` is [CoachUiState.isGuiding],
 * which is false in [CoachMode.WATCHING] - the state right after a scan and right after every
 * capture - so the Photo label did nothing at exactly the moment a bracket was on screen and the
 * user wanted it gone. The rule is that Photo always means "no guidance"; expressing it here means
 * the screen cannot accidentally reintroduce a condition.
 */
sealed interface StripAction {

    /** Leave guidance: drop the target, the caption and the capture latch. */
    object ExitGuidance : StripAction

    /** Ask the coach for a new scan. */
    object Scan : StripAction

    /** The entry cannot act. Nothing happens, which is why it is drawn dimmed. */
    object Noop : StripAction
}

/**
 * What a tap on [entry] performs.
 *
 * The X in the bottom row is [StripSelection.Photo]: it leaves guidance and closes the frame, and it
 * reads this function rather than deciding for itself, so there is one definition of that action.
 *
 * @param entry which entry was tapped.
 * @param mode what the coach is doing. Deliberately ignored by the Photo branch: `exitGuidance` is
 *   idempotent, so "no guidance" is the correct answer in every mode - OFF, WATCHING and CAPTURING
 *   included. Taking the parameter at all is what makes that independence testable rather than
 *   merely asserted in a comment.
 * @param canScan [scanEnabled] for the current screen.
 */
fun stripActionOf(entry: StripSelection, mode: CoachMode, canScan: Boolean): StripAction = when (entry) {
    // Unconditional, and the unused `mode` is the point: see the KDoc above.
    StripSelection.Photo -> StripAction.ExitGuidance
    StripSelection.Scan -> if (canScan) StripAction.Scan else StripAction.Noop
}

// ---- The aspect control ----------------------------------------------------

/**
 * Whether the capture path applies the selected shot aspect to the file it saves.
 *
 * WHY a named constant and not a promise: `CaptureController.capture()` takes no aspect, and the
 * crop it would need is already sitting in `:camera` as the pure `CropGeometry` - the missing piece
 * is one parameter and one `cropForRotation` call on the capture side, which is not this screen's
 * file to change. The honest thing for the UI to do until then is to stop pretending: the chip
 * shows the ratio the user picked, and says in as many words that the saved file keeps the full
 * frame. Flip this to `true` in the same change that teaches the capture path about the aspect, and
 * the chip, the confirmation and the tests follow with no other edit.
 *
 * Applying it here instead was considered and rejected: `CaptureResult` reports the stored pixel
 * dimensions but not the EXIF orientation, and CameraX writes a portrait JPEG as landscape pixels
 * plus an orientation tag. A crop computed from those dimensions alone would cut the frame on the
 * wrong axis and rotate the user's photo - a worse defect than an inert chip, and one that would
 * need Android code no test here could compile.
 */
const val CaptureAppliesShotAspect: Boolean = true

/**
 * Everything the aspect control is allowed to claim, derived in one place.
 *
 * WHY this exists: the control was drawn as a bare icon with no label and no `active` argument, so
 * 3:4, 4:5, 1:1 and 9:16 rendered identically and the only feedback for a tap was a haptic. The
 * user could cycle the whole row and never learn which shape the next photo would be - and, because
 * nothing read the value back, the answer was "3:4" every time anyway.
 *
 * @property label the ratio as text ("3:4"), or null when no shape is known.
 * @property visible false when the lens offers no choice: a cycle control with one stop cannot
 *   change anything and reads as broken.
 * @property highlighted true when the selection is a deliberate choice rather than the lens's
 *   default AND that choice is what the capture will honour.
 *
 *   WHY the second condition: in this app the accent means "this is in effect" - a lit flash toggle
 *   means the flash will fire. Tinting the aspect chip while the capture still saves the whole
 *   frame would be the same lie in a different colour, so the chip stays plain and says the rest in
 *   words. The LABEL still changes with every tap, which is the part the user needs to see.
 * @property pendingApplication true when the user's choice is not yet what gets saved.
 * @property description the accessible name, which states [pendingApplication] plainly rather than
 *   letting a sighted-only cue carry it.
 */
data class AspectChip(
    val label: String?,
    val visible: Boolean,
    val highlighted: Boolean,
    val pendingApplication: Boolean,
    val description: String,
)

/**
 * The aspect control's state, from what the lens offers, what the user picked and whether the
 * capture path honours it.
 *
 * @param options the shapes the bound lens can deliver, in chip order.
 * @param selected the current selection, or null before the lens has reported one.
 * @param appliesToCapture [CaptureAppliesShotAspect], injectable so a test can assert both halves
 *   without waiting for the capture path to change.
 */
fun aspectChipOf(
    options: List<ShotAspect>,
    selected: ShotAspect?,
    appliesToCapture: Boolean = CaptureAppliesShotAspect,
): AspectChip {
    val label = selected?.let(::shotAspectLabel)
    val pending = label != null && !appliesToCapture
    val description = when {
        label == null -> "Aspect ratio"
        // Said out loud, in the accessible name, because a chip that silently keeps saving a
        // different shape than the one it displays is the defect this replaces.
        pending -> "Aspect ratio $label. Saved photos keep the full frame for now"
        else -> "Aspect ratio $label. Change the shot shape"
    }
    return AspectChip(
        label = label,
        visible = options.size > 1,
        highlighted = selected != null && selected != options.firstOrNull() && appliesToCapture,
        pendingApplication = pending,
        description = description,
    )
}
