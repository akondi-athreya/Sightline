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
 * Direction conventions (see [GuidanceSolver] for the derivation):
 * [MOVE_LEFT] / [MOVE_RIGHT] / [MOVE_UP] / [MOVE_DOWN] name the direction the
 * SUBJECT has to travel inside the frame to reach the target box, which is the
 * same direction the framing has to shift. The physical camera move is the
 * mirror image of that, and the UI layer is responsible for that translation.
 */
enum class GuidanceVerb {

    /** Shift the framing left so the subject moves left in frame. */
    MOVE_LEFT,

    /** Shift the framing right so the subject moves right in frame. */
    MOVE_RIGHT,

    /** Shift the framing up so the subject moves up in frame. */
    MOVE_UP,

    /** Shift the framing down so the subject moves down in frame. */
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
    ALIGNED
}
