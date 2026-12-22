package app.sightline.coach

import app.sightline.coach.detect.DetectRect
import app.sightline.coach.guidance.GuidanceVerb

/**
 * Everything the coach asks the outside world to do.
 *
 * WHY commands instead of the controller calling the camera and the UI itself:
 * the whole state machine is then a pure function of (previous state, frame,
 * detection) with no clock, no camera handle and no view - which is what makes
 * every rule in [CoachController] provable in a JUnit test with no device. The
 * presenter drains the returned list in order and is the only thing that
 * touches a CameraX use case, a haptic motor or a TextView.
 *
 * The commands are deliberately small and idempotent where possible:
 * [ShowTarget] states where the box goes (re-issuing the same rect is
 * harmless), [ClearGuidance] removes it, and [Capture] is the one command that
 * is NOT idempotent - see the exactly-once rule on [CoachController].
 *
 * Note on [Capture], [ClearGuidance] and [HapticTick]: they are declared as
 * `data object`s. They carry no payload, so identity equality is the correct
 * equality for them, and `data object` gives exactly that while also generating
 * a readable `toString` (`Capture`) instead of `Capture@1b6d3586`. WHY it is safe
 * to use the modifier here: `data object` is a Kotlin 1.9 language feature and
 * this module is built with Kotlin 2.5.0, so there is no toolchain to pin around
 * and no reason to keep the older plain `object` spelling.
 */
sealed interface CoachCommand {

    /**
     * Draw the yellow box at [rect], in normalised PREVIEW (screen) coordinates
     * with the origin at the top-left of the preview as laid out on the display.
     *
     * WHY screen space and not sensor space: the presenter has a View, not a
     * sensor buffer. Doing the rotation, mirroring and aspect mapping in the
     * controller (through [app.sightline.coach.detect.FrameMapper]) means the
     * conversion happens exactly once, on the side that owns the geometry
     * parameters, and a renderer can never draw a landscape box on a portrait
     * screen.
     */
    data class ShowTarget(val rect: DetectRect) : CoachCommand

    /**
     * Show [text] as the single caption, alongside the verb it was written for.
     *
     * [text] is already phrased as PHONE motion ("Pan left"), not subject
     * travel, because the warning on [GuidanceVerb] says the translation to
     * phone motion is the renderer's job and there is exactly one place in this
     * app that knows the sign - the caption factory in [CoachController].
     * [verb] rides along so a presenter can pick its own icon or copy table
     * instead of parsing the string.
     */
    data class Instruction(val text: String, val verb: GuidanceVerb) : CoachCommand

    /**
     * Drive the camera zoom to [ratio], in the device's zoom units (1.0 = the
     * widest lens in use, 2.0 = twice that).
     *
     * This is NOT the auto-zoom of the old product, and the difference is the
     * whole redesign: the coach no longer decides the subject is the wrong size
     * and fixes it. The recommended frame is a crop of the live view, and
     * [ratio] is the magnification that makes the saved photograph BE that
     * frame - `1 / max(frame.width, frame.height)`, from
     * [app.sightline.coach.guidance.GuidanceSolver.realisingZoomRatio]. It is
     * issued at most ONCE per target, on the edge into [CoachMode.ARMED],
     * because the zoom has to land before the shutter does and re-issuing it
     * would move the picture under a user who has already framed the shot.
     * The value is always inside [CoachConfig.minZoom]..[CoachConfig.maxZoom],
     * so the presenter can pass it straight to `CameraControl.setZoomRatio`
     * without clamping or smoothing of its own. The lens remains the authority
     * on what it actually granted - see [CoachController.onZoomApplied].
     */
    data class SetZoom(val ratio: Float) : CoachCommand

    /**
     * Take the photo. NOT idempotent.
     *
     * Emitted at most once per target: a duplicate takes two photos and fills
     * the user's gallery with a near-identical pair, which is the single most
     * visible bug this controller can have. See the exactly-once rule on
     * [CoachController].
     */
    data object Capture : CoachCommand

    /**
     * Remove the caption and stop coaching, without removing the target box.
     *
     * Emitted when the subject is lost, so the user is not left staring at an
     * instruction that describes a subject the app can no longer see.
     */
    data object ClearGuidance : CoachCommand

    /**
     * One short haptic tap, fired when the framing locks (entering
     * [CoachMode.ARMED]).
     *
     * WHY a haptic and not a sound: the user is holding the phone up and
     * looking at the scene, not necessarily at the screen, so the confirmation
     * has to be felt. It fires once per alignment, not once per frame.
     */
    data object HapticTick : CoachCommand
}
