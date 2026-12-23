package app.sightline.coach

import app.sightline.coach.detect.DetectRect
import app.sightline.coach.guidance.GuidanceVerb

/**
 * The five states the coach can be in. This enum IS the product: the user taps
 * the sparkle, a yellow box appears, they point the phone at it, the app zooms,
 * and the shutter fires by itself.
 *
 * The states are ordered by how much the app is doing, and each one has exactly
 * one job:
 *
 * - [OFF] - analysis is running but nothing is shown. The default. The analyser
 *   still needs frames here (the user is framing the shot before they tap), so
 *   [CoachController.onFrame] keeps the scene measured from the latest frame for
 *   [CoachController.scan] while returning no commands.
 * - [WATCHING] - the user tapped the sparkle, one scan happened and a target
 *   rect exists. The yellow box is on screen; the app is waiting to find a
 *   subject to put in it.
 * - [GUIDING] - a subject is tracked and the solver is emitting one
 *   instruction. The yellow box lives here, with a caption under it.
 * - [ARMED] - the solver reports ALIGNED and has held it. The shutter glows.
 *   Nothing may change the framing in this state - see the auto-zoom rule on
 *   [CoachController].
 * - [CAPTURING] - a capture is in flight. All coaching stops, so the analyser
 *   cannot race the capture with a new instruction or a second shutter press.
 *
 * WHY a closed enum and not booleans: `isGuiding`/`isArmed`/`isCapturing` can
 * be true at the same time, and every bug this class is meant to prevent is
 * exactly two of those being true together - armed and zooming, capturing and
 * coaching, guiding around a subject that is gone. One value makes the illegal
 * combinations unrepresentable.
 */
enum class CoachMode {

    /** Analysis runs; nothing is shown. The default state. */
    OFF,

    /** A target exists and the app is looking for a subject to put in it. */
    WATCHING,

    /** A subject is tracked and one instruction is on screen. */
    GUIDING,

    /** Framing is aligned and has been held; the shutter is glowing. */
    ARMED,

    /** A capture is in flight; coaching is suspended until it finishes. */
    CAPTURING,
}

/**
 * An immutable view of everything the controller currently knows.
 *
 * WHY this exists rather than a pile of public getters: the presenter draws an
 * overlay (the target box, the subject outline, a progress ring) and the tests
 * need to assert on state without decoding a command stream. Handing out one
 * coherent snapshot means a presenter never renders a box from frame N beside a
 * verb from frame N+1 - the same reason [app.sightline.coach.guidance.GuidanceState]
 * bundles its verb with its measurements.
 *
 * All rectangles are in the space named by the property. The controller's
 * internal geometry is frame (sensor) space; only [targetScreen] is in screen
 * space, because that is what the overlay draws.
 *
 * @property mode the current state.
 * @property targetFrame the aesthetic target box in normalised frame
 *   coordinates, or null before a scan and after [CoachController.reset].
 * @property targetScreen the same target mapped into preview/screen
 *   coordinates, i.e. what the yellow box is drawn from. Null when the mapping
 *   is not usable.
 * @property subjectFrame the tracked subject box in normalised frame
 *   coordinates, or null when nothing is tracked.
 * @property verb the instruction currently on screen, or null when nothing is
 *   being coached.
 * @property alignedFrames how many consecutive frames the solver has reported
 *   ALIGNED for. This is the auto-capture dwell counter.
 * @property zoomRatio the zoom ratio the controller last commanded, in the
 *   device's zoom units. Starts at [CoachConfig.initialZoom].
 * @property captureEmitted true once a [CoachCommand.Capture] has been emitted
 *   for the current target; cleared only by a new scan or a reset.
 */
data class CoachSnapshot(
    val mode: CoachMode,
    val targetFrame: DetectRect?,
    val targetScreen: DetectRect?,
    val subjectFrame: DetectRect?,
    val verb: GuidanceVerb?,
    val alignedFrames: Int,
    val zoomRatio: Float,
    val captureEmitted: Boolean,
    /**
     * True when a press on the shutter would actually produce a photo for the target on
     * screen. Derived from [captureEmitted], so the shutter ring and the bracket cannot
     * disagree about whether the app is still waiting for a shot it already took.
     */
    val canCapture: Boolean,
    /**
     * The recommended frame as it sits on the scene now, in frame coordinates. Null until the
     * first guidance frame after a scan. The overlay draws THIS, not [targetFrame]: the target is
     * where the frame was chosen, this is where it has moved to as the user pans.
     */
    val liveFrame: DetectRect? = null,
)
