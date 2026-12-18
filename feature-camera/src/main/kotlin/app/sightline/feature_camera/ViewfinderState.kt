package app.sightline.feature_camera

import app.sightline.camera.capabilities.CameraCapabilities
import java.util.Locale

/**
 * The single source of truth for what the viewfinder screen is doing.
 *
 * Why a sealed interface rather than a bag of booleans: the screen has exactly one thing happening
 * at a time (asking for permission, opening the camera, or showing an image), and several of those
 * states carry data that only makes sense in that state. Modelled this way the composable cannot
 * render "Ready but not permitted", because that combination does not exist as a value.
 *
 * The type is deliberately pure Kotlin. It holds no Context, no CameraX objects and no Compose
 * state, so it can be unit-tested and logged without an Android device.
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

    /** Anything the session could not classify. */
    Unknown,
}

/**
 * The aspect ratios this screen knows how to offer.
 *
 * These are the ratios CameraX's default capture pipeline can produce. The list is *offered*, not
 * *supported*: [ViewfinderCapabilities.supportedAspectRatios] decides which of them the bound lens
 * can actually honour, and the screen draws chips only for that subset.
 */
enum class AspectRatioOption(val numerator: Int, val denominator: Int) {

    FourThree(4, 3),
    SixteenNine(16, 9),
    OneOne(1, 1),
    ;

    /**
     * Display label, e.g. "16:9".
     *
     * Formatted with [Locale.ROOT] deliberately. In a locale that uses Eastern Arabic or Devanagari
     * digits, the default locale would render "١٦:٩" while the rest of the camera UI and every
     * filename use ASCII digits. Root locale pins the digits and keeps the label stable.
     */
    val label: String
        get() = String.format(Locale.ROOT, "%d:%d", numerator, denominator)
}

/**
 * What the bound lens lets the UI do.
 *
 * This is a UI model, not a hardware report. The camera module's report answers "what can the
 * sensor do"; this answers "which controls should the viewfinder draw", which is the only question
 * the composables need answered.
 */
data class ViewfinderCapabilities(
    /** True when the bound lens has a flash unit that the app is allowed to fire. */
    val hasFlash: Boolean,
    /** True when a second lens exists to switch to. */
    val canFlipLens: Boolean,
    /** Ratios the bound lens can capture, in the order the chips should be shown. */
    val supportedAspectRatios: List<AspectRatioOption>,
) {

    /**
     * A chip row that offers exactly one ratio is noise: it cannot change anything, and it would
     * cover part of the image for no benefit. The row is drawn only when there is a choice.
     */
    val showsAspectRatioChips: Boolean
        get() = supportedAspectRatios.size > 1

    companion object {
        /**
         * The profile used when nothing is known about the lens.
         *
         * It assumes the least: no flash (so the toggle is hidden rather than offered and inert) and
         * a single 4:3 ratio (so no chip can promise a ratio the sensor might reject). Flipping is
         * left on because a failed switch is a no-op that the session already handles; hiding the
         * button would strand users on devices where the front camera exists but the report does
         * not mention it.
         */
        val Conservative: ViewfinderCapabilities = ViewfinderCapabilities(
            hasFlash = false,
            canFlipLens = true,
            supportedAspectRatios = listOf(AspectRatioOption.FourThree),
        )
    }
}

/**
 * Maps the camera module's capability report onto the controls this screen may draw.
 *
 * IMPORTANT - this mapping is intentionally conservative and incomplete. `CameraSession` builds its
 * report with `CameraCapabilities.from(lens)`, but the `CameraCapabilities` source file was not part
 * of the attachments for this task, so the names and units of its flash and aspect-ratio properties
 * are unknown here. Guessing them would produce code that reads fields which may not exist, so this
 * function returns [ViewfinderCapabilities.Conservative] for every input and the real mapping is
 * injected by the caller through `ViewfinderScreen(capabilitiesOf = ...)` once the report's shape is
 * confirmed. Nothing else in the screen has to change when that happens.
 *
 * @param report the raw report for the bound lens, or null when the session has not resolved one
 *   (probe failure, camera not yet bound).
 */
@Suppress("UNUSED_PARAMETER")
fun viewfinderCapabilitiesOf(report: CameraCapabilities?): ViewfinderCapabilities =
    ViewfinderCapabilities.Conservative
