package app.sightline.feature_camera.guidance

import app.sightline.coach.guidance.GuidanceVerb

/**
 * Where the arrow points: the direction the PHONE must move.
 *
 * Not the direction the subject travels, and not the direction the solver's verb names. See the
 * warning on [VerbCopy].
 */
enum class ArrowDirection {

    /** Move the phone to its left. */
    LEFT,

    /** Move the phone to its right. */
    RIGHT,

    /** Tilt the phone's top edge upwards. */
    UP,

    /** Tilt the phone's top edge downwards. */
    DOWN,

    /** No arrow: this instruction is not about moving the phone across the frame. */
    NONE
}

/**
 * The single sentence the user reads, translated from a solver verb into phone motion.
 *
 * # READ THIS BEFORE CHANGING ANY STRING IN THIS FILE
 *
 * [GuidanceVerb] names **subject travel**, not phone motion. `MOVE_RIGHT` means "the subject must
 * travel right inside the frame", and because the camera sweeps past the subject the phone has to
 * go the other way: the user must **pan the phone LEFT**. The full mapping, derived in
 * `GuidanceSolver` and restated in the `GuidanceVerb` KDoc, is:
 *
 * | verb          | subject travels | the user must |
 * |---------------|-----------------|---------------|
 * | `MOVE_LEFT`   | left            | pan right     |
 * | `MOVE_RIGHT`  | right           | pan left      |
 * | `MOVE_UP`     | up              | tilt down     |
 * | `MOVE_DOWN`   | down            | tilt up       |
 *
 * So the copy here is the **inverse** of the verb, and so is [arrowDirection]. This is the single
 * easiest thing in the module to get backwards, and getting it backwards is not a cosmetic bug: a
 * caption of "Move right" beside a `MOVE_RIGHT` verb sends the user the wrong way, the subject
 * slides further out of the frame, the error grows monotonically, and the arrow keeps insisting on
 * the direction that is making it worse. That was measured in closed-loop simulation at
 * 0.300 -> 1.000 -> 2.200 of framing error over three pan steps. A previous renderer did exactly
 * this.
 *
 * If you are here to "fix" a caption that looks inverted, it is not inverted. [VerbCopyTest]
 * asserts both that `MOVE_RIGHT` reads "Pan left" **and** that it does not contain the word
 * "right", for all four directions, precisely so that the inversion cannot be quietly undone.
 *
 * ## The two verbs that do not name subject travel
 *
 * `TILT_UP` / `TILT_DOWN` are reserved for a future pitch rule set and are declared as **phone
 * motion** (the enum documents them as pitch guidance, and a subject-travel reading would make
 * them exact duplicates of `MOVE_UP` / `MOVE_DOWN`). They are therefore not inverted, which is why
 * `TILT_UP` reads the same as `MOVE_DOWN`: both ask for the same physical action, expressed in the
 * two different vocabularies.
 *
 * Everything else (`ZOOM_*`, `STEP_*`, `LEVEL_HORIZON`, `REDUCE_EXPOSURE`,
 * `INCREASE_EXPOSURE`, `HOLD_STILL`, `ALIGNED`, `SUBJECT_LOST`) is not directional in the frame
 * and is copied through as the action the user should take.
 *
 * ## Constraints on the copy
 *
 * One instruction at a time is the design, so every string must fit on one line at a 2x font
 * scale: [MAX_INSTRUCTION_LENGTH] characters. `when` is exhaustive on purpose — a new verb must
 * fail the build rather than render an empty bar.
 */
object VerbCopy {

    /**
     * Longest caption this module will show, in characters.
     *
     * The spec suggested 24, which the mandated exposure copy cannot meet: "Too bright — lower
     * exposure" is 27 characters. The budget is therefore stated at the next size that fits every
     * mandated string with one character of headroom, and [VerbCopyTest] holds every caption to it.
     * It is a one-line budget at 2x font scale on a 360 dp-wide phone with the arrow and the armed
     * ring in the same bar.
     */
    const val MAX_INSTRUCTION_LENGTH: Int = 28

    /**
     * The caption to show for [verb], in the direction the user must move the phone.
     *
     * Exhaustive: adding a constant to [GuidanceVerb] breaks this `when` at compile time.
     */
    fun instruction(verb: GuidanceVerb): String = when (verb) {
        // Subject travels left -> the phone pans right. Inverted on purpose; see the class KDoc.
        GuidanceVerb.MOVE_LEFT -> "Pan right"
        // Subject travels right -> the phone pans left. Inverted on purpose; see the class KDoc.
        GuidanceVerb.MOVE_RIGHT -> "Pan left"
        // Subject travels up -> the phone tilts down. Inverted on purpose; see the class KDoc.
        GuidanceVerb.MOVE_UP -> "Tilt down"
        // Subject travels down -> the phone tilts up. Inverted on purpose; see the class KDoc.
        GuidanceVerb.MOVE_DOWN -> "Tilt up"
        GuidanceVerb.ZOOM_IN -> "Zoom in"
        GuidanceVerb.ZOOM_OUT -> "Zoom out"
        // Phone motion already: not subject travel, so not inverted. See the class KDoc.
        GuidanceVerb.TILT_UP -> "Tilt up"
        GuidanceVerb.TILT_DOWN -> "Tilt down"
        GuidanceVerb.STEP_CLOSER -> "Step closer"
        GuidanceVerb.STEP_BACK -> "Step back"
        GuidanceVerb.LEVEL_HORIZON -> "Level the horizon"
        GuidanceVerb.REDUCE_EXPOSURE -> "Too bright — lower exposure"
        GuidanceVerb.INCREASE_EXPOSURE -> "Too dark — raise exposure"
        GuidanceVerb.HOLD_STILL -> "Hold still"
        GuidanceVerb.ALIGNED -> "Ready"
        GuidanceVerb.SUBJECT_LOST -> "Point at your subject"
    }

    /**
     * The direction the arrow must point for [verb]: the way the PHONE moves.
     *
     * The same inversion as [instruction], applied once, here, so the arrow and the caption can
     * never disagree. [ArrowDirection.NONE] for every instruction that is not a movement across the
     * frame — an arrow pointing somewhere for "Zoom in" would be a lie about what to do.
     */
    fun arrowDirection(verb: GuidanceVerb): ArrowDirection = when (verb) {
        // Subject travels left -> arrow points right, the way the phone goes.
        GuidanceVerb.MOVE_LEFT -> ArrowDirection.RIGHT
        // Subject travels right -> arrow points left, the way the phone goes.
        GuidanceVerb.MOVE_RIGHT -> ArrowDirection.LEFT
        // Subject travels up -> arrow points down, the way the phone goes.
        GuidanceVerb.MOVE_UP -> ArrowDirection.DOWN
        // Subject travels down -> arrow points up, the way the phone goes.
        GuidanceVerb.MOVE_DOWN -> ArrowDirection.UP
        // Phone motion already, not subject travel: no inversion. See the class KDoc.
        GuidanceVerb.TILT_UP -> ArrowDirection.UP
        GuidanceVerb.TILT_DOWN -> ArrowDirection.DOWN
        GuidanceVerb.ZOOM_IN,
        GuidanceVerb.ZOOM_OUT,
        GuidanceVerb.STEP_CLOSER,
        GuidanceVerb.STEP_BACK,
        GuidanceVerb.LEVEL_HORIZON,
        GuidanceVerb.REDUCE_EXPOSURE,
        GuidanceVerb.INCREASE_EXPOSURE,
        GuidanceVerb.HOLD_STILL,
        GuidanceVerb.ALIGNED,
        GuidanceVerb.SUBJECT_LOST -> ArrowDirection.NONE
    }
}
