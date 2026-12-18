package app.sightline.coach.guidance

/**
 * The complete set of single instructions Sightline is allowed to show.
 *
 * WHY an enum and not a string: the whole point of the coach is that it says
 * exactly ONE thing at a time, so the verb set has to be closed and known at
 * compile time. The UI maps each constant to its own icon and copy; anything
 * that is not in this list cannot be said, which is what stops the app from
 * turning into a wall of simultaneous hints.
 *
 * ## WARNING TO THE UI LAYER: THESE VERBS NAME SUBJECT TRAVEL, NOT PHONE MOTION
 *
 * [MOVE_LEFT] / [MOVE_RIGHT] / [MOVE_UP] / [MOVE_DOWN] state which way the
 * SUBJECT has to travel across the frame to reach its target box. Because the
 * camera sweeps past the subject, the phone has to move the OPPOSITE way:
 *
 * - [MOVE_RIGHT] means "the subject must travel right in frame", so the UI must
 *   tell the user to PAN LEFT.
 * - [MOVE_LEFT] means "the subject must travel left in frame", so PAN RIGHT.
 * - [MOVE_DOWN] means "the subject must travel down in frame", so TILT UP.
 * - [MOVE_UP] means "the subject must travel up in frame", so TILT DOWN.
 *
 * The UI layer MUST translate this to phone motion before showing anything.
 * A renderer that draws an arrow pointing the same way as the verb, or a label
 * that reads "Move right", sends the user the wrong way: the subject slides
 * further out, the error grows monotonically, and the arrow keeps insisting on
 * the direction that is making it worse. That was measured in closed-loop
 * simulation, and it is the single easiest thing in this module to get
 * backwards, so it is stated here in the file a UI developer opens first.
 *
 * The solver emits ONE vocabulary (subject travel) on both axes so a renderer
 * never has to remember a per-axis inversion; the phone-motion translation is
 * the renderer's job, once, in one place. Derivation in [GuidanceSolver].
 */
enum class GuidanceVerb {

    /**
     * The subject must travel LEFT inside the frame to reach the target.
     *
     * Phone motion is the opposite: pan the phone RIGHT. See the warning above.
     */
    MOVE_LEFT,

    /**
     * The subject must travel RIGHT inside the frame to reach the target.
     *
     * Phone motion is the opposite: pan the phone LEFT. See the warning above.
     */
    MOVE_RIGHT,

    /**
     * The subject must travel UP inside the frame to reach the target.
     *
     * Phone motion is the opposite: tilt the phone DOWN. See the warning above.
     */
    MOVE_UP,

    /**
     * The subject must travel DOWN inside the frame to reach the target.
     *
     * Phone motion is the opposite: tilt the phone UP. See the warning above.
     */
    MOVE_DOWN,

    /** Subject is too small in frame and an optical/digital zoom lens is usable. */
    ZOOM_IN,

    /** Subject is too large in frame and a zoom lens is usable. */
    ZOOM_OUT,

    /**
     * Reserved for pitch guidance from a future rule set. Declared now so the
     * verb vocabulary is stable; the current priority rules never emit it.
     */
    TILT_UP,

    /** Reserved counterpart of [TILT_UP]; never emitted by the current rules. */
    TILT_DOWN,

    /** Subject is too small in frame and no zoom lens is available. */
    STEP_CLOSER,

    /** Subject is too large in frame and no zoom lens is available. */
    STEP_BACK,

    /** Horizon is rotated beyond tolerance. */
    LEVEL_HORIZON,

    /** Highlights are blown; the shot needs less light. */
    REDUCE_EXPOSURE,

    /** Shadows are crushed; the shot needs more light. */
    INCREASE_EXPOSURE,

    /**
     * Nothing to correct: the framing is inside every tolerance. This is the
     * un-settled form of [ALIGNED] and the neutral state of the solver.
     */
    HOLD_STILL,

    /**
     * The framing has been correct for several consecutive frames. Kept
     * separate from [HOLD_STILL] so the UI can switch from "steady..." to a
     * confident "aligned" only after the alignment has proven itself.
     */
    ALIGNED,

    /**
     * The solver has no trustworthy measurement for this frame, so it has no
     * correction to offer.
     *
     * WHY this is a verb of its own instead of [HOLD_STILL]: "hold still,
     * nothing to correct" is the opposite of the truth when the detector has
     * dropped the subject. The subject is not in frame at all, or the numbers
     * describing it are not numbers, and the only useful thing the UI can do is
     * ask the user to re-aim: "I lost your subject - point the camera back at
     * it". Rendering [HOLD_STILL] there told the user their shot was fine.
     *
     * The UI should show a re-aim prompt (and should not draw the subject box:
     * the rectangle carried alongside this verb is a placeholder, not a
     * detection). Every other piece of solver history is dropped when this is
     * emitted, so the next usable frame starts clean instead of being averaged
     * against the ghost of a subject that is no longer there.
     */
    SUBJECT_LOST
}
