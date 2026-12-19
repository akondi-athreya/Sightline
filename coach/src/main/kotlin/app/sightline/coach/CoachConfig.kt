package app.sightline.coach

import app.sightline.coach.detect.PreviewScaleType

/**
 * Every tunable the coach has, in one immutable value.
 *
 * WHY a data class with defaults instead of constants scattered through the
 * controller: the two behaviours that need tuning are the two the user can FEEL
 * (how long alignment must hold before the shutter fires, and how fast the zoom
 * glides), and they need different values on a slow device than on a fast one.
 * A data class gives the presenter a `copy(...)` for a settings screen and gives
 * the tests an exact object to state their assumptions in.
 *
 * Every default below is documented with the frame rate it was chosen for.
 * All frame counts assume a 30 fps analysis stream, which is what CameraX's
 * `ImageAnalysis` runs at by default on a mid-range phone; at 60 fps the
 * millisecond timings halve, which is why they are expressed in frames (a
 * dwell of "8 frames" still means "about a quarter second" on either).
 *
 * @property autoCaptureDwellFrames how many CONSECUTIVE frames the solver must
 *   report ALIGNED before the shutter fires. Default 8 = about 265 ms at 30 fps.
 *   WHY this and not 1: the solver already requires five good frames to say
 *   ALIGNED, but a hand-held phone keeps drifting, and firing on the first
 *   aligned frame produced photos taken a frame or two before the user stopped
 *   moving. A quarter second is long enough that the phone has visibly settled
 *   and short enough that it does not feel like the app hesitated. It is also
 *   the shortest dwell that hides a single dropped analysis frame.
 * @property zoomRateLimitFrames minimum number of frames between two [CoachCommand.SetZoom]
 *   commands. Default 6 = 5 zoom commands per second at 30 fps. WHY: the camera
 *   needs several frames to apply and stabilise a zoom step, and the solver's
 *   scaleRatio is measured from a smoothed box that lags the change. Issuing a
 *   new ratio every frame makes the lens hunt and the measurement chase its own
 *   tail; one command every six frames lets each step land before the next is
 *   computed, so the zoom GLIDES instead of stepping and never overshoots.
 * @property zoomStepLimit largest multiplicative change one [CoachCommand.SetZoom]
 *   may ask for. Default 2.0 (i.e. at most doubling, or at most shrinking to
 *   0.8x - see the floor documented on the controller). WHY a cap at all: a
 *   subject 6x too small would otherwise be fixed in one jump, and a 6x jump in
 *   one frame is both jarring and unmeasurable - the next frame's scaleRatio
 *   would describe a scene that no longer exists. Two steps of 2x converge in
 *   the same time as one step of 4x but stay measurable throughout.
 * @property minSubjectAreaFraction smallest detection, as a fraction of the
 *   frame area, that the coach will accept as a subject at all. Default 0.002
 *   (0.2% of the frame - roughly a 60x60 px box in a 1080p buffer). WHY: a
 *   detector working on a busy scene emits specks, and a speck that becomes a
 *   track makes the app guide the user toward a smudge. This is a NOISE floor,
 *   not a "big enough to photograph" rule - a genuinely distant subject still
 *   passes it and is then grown by the auto-zoom, which is why the floor is low.
 * @property enableAutoZoom master switch for [CoachCommand.SetZoom]. Default
 *   on. WHY it is switchable: some users want the yellow box and the caption
 *   and will do the zooming themselves, and a zoom that fights the user's pinch
 *   is worse than no zoom at all.
 * @property enableAutoCapture master switch for [CoachCommand.Capture]. Default
 *   on. WHY it is switchable, and why this one matters most: an app that takes
 *   a photo without being asked is alarming. Every other command only draws
 *   something; this one writes to the user's gallery. A guidance-only mode has
 *   to exist, and it must be a single flag rather than "set the dwell to a
 *   huge number", because a huge dwell still fires eventually.
 * @property zoomInTriggerRatio scaleRatio above which the subject is considered
 *   too small. Default 1.25, deliberately the same constant the
 *   [app.sightline.coach.guidance.GuidanceSolver] uses to emit
 *   [app.sightline.coach.guidance.GuidanceVerb.ZOOM_IN], so the controller and
 *   the caption agree about when a zoom is wanted.
 * @property zoomOutTriggerRatio scaleRatio below which the subject is considered
 *   too large. Default 0.80, again matching the solver's ZOOM_OUT threshold.
 * @property minZoom lowest ratio the device lens supports. Default 1.0.
 * @property maxZoom highest ratio the device lens supports. Default 8.0, a
 *   typical phone's digital ceiling. The controller clamps every [CoachCommand.SetZoom]
 *   into this range and stops asking once it is reached.
 * @property initialZoom the ratio the camera starts at. Default 1.0.
 * @property zoomAvailable whether this session can change focal length at all;
 *   forwarded to the solver, which then says ZOOM_IN/ZOOM_OUT instead of
 *   STEP_CLOSER/STEP_BACK.
 * @property sensorOrientationDegrees `CameraCharacteristics.SENSOR_ORIENTATION`.
 *   Default 90, the near-universal value for a phone's back camera in a
 *   portrait-natural device.
 * @property displayRotationDegrees the current display rotation. Default 0
 *   (portrait).
 * @property isFrontFacing whether the active camera is the selfie camera, which
 *   mirrors the preview but not the saved photo. Default false.
 * @property previewScaleType how the preview fills its view. Default
 *   [PreviewScaleType.FILL_CENTER], which is what a camera app uses.
 * @property sensorAspect sensor buffer width/height, unrotated. Default 4:3.
 * @property viewAspect preview view width/height on screen. Default 3:4, i.e.
 *   a portrait 4:3 preview.
 *
 * The geometry fields are grouped here rather than passed per frame because
 * they describe the surface, not the scene: they change when the device rotates
 * (one `copy` from the presenter), not between frames.
 */
data class CoachConfig(
    val autoCaptureDwellFrames: Int = 8,
    val zoomRateLimitFrames: Int = 6,
    val zoomStepLimit: Float = 2.0f,
    val minSubjectAreaFraction: Float = 0.002f,
    val enableAutoZoom: Boolean = true,
    val enableAutoCapture: Boolean = true,
    val zoomInTriggerRatio: Float = 1.25f,
    val zoomOutTriggerRatio: Float = 0.80f,
    val minZoom: Float = 1.0f,
    val maxZoom: Float = 8.0f,
    val initialZoom: Float = 1.0f,
    val zoomAvailable: Boolean = true,
    val sensorOrientationDegrees: Int = 90,
    val displayRotationDegrees: Int = 0,
    val isFrontFacing: Boolean = false,
    val previewScaleType: PreviewScaleType = PreviewScaleType.FILL_CENTER,
    val sensorAspect: Float = 4f / 3f,
    val viewAspect: Float = 3f / 4f,
) {
    init {
        // A dwell of zero would fire the shutter on the first aligned frame,
        // which is the behaviour the dwell exists to prevent; a rate limit of
        // zero would let the zoom command be issued every frame.
        require(autoCaptureDwellFrames >= 1) {
            "autoCaptureDwellFrames must be at least 1, was $autoCaptureDwellFrames"
        }
        require(zoomRateLimitFrames >= 1) {
            "zoomRateLimitFrames must be at least 1, was $zoomRateLimitFrames"
        }
        // A step limit below 1 would mean a single command may SHRINK the zoom
        // in one direction only, and a limit of exactly 1 could never move it
        // at all. Anything above 1 is usable; 1.0 itself is not.
        require(zoomStepLimit > 1f) {
            "zoomStepLimit must be greater than 1, was $zoomStepLimit"
        }
        require(minZoom > 0f && maxZoom >= minZoom) {
            "zoom range must be positive and ordered, was $minZoom..$maxZoom"
        }
        require(initialZoom in minZoom..maxZoom) {
            "initialZoom must lie inside $minZoom..$maxZoom, was $initialZoom"
        }
        require(zoomOutTriggerRatio < zoomInTriggerRatio) {
            "zoomOutTriggerRatio ($zoomOutTriggerRatio) must be below " +
                "zoomInTriggerRatio ($zoomInTriggerRatio), or no ratio could ever " +
                "be considered correctly sized"
        }
        require(minSubjectAreaFraction >= 0f) {
            "minSubjectAreaFraction must not be negative, was $minSubjectAreaFraction"
        }
    }

    companion object {

        /**
         * The config for the lens that is actually bound.
         *
         * WHY this factory exists: the zoom fields describe the HARDWARE, not a
         * preference, and the coach's two most visible behaviours depend on them
         * being true. A hardcoded `zoomAvailable = true` with a 1.0..8.0 range on
         * a selfie camera (whose real range is 1.0..1.0) makes the solver ask
         * for a zoom the device clamps away, so the subject never grows, the
         * aligned-frame dwell never elapses and [CoachCommand.Capture] can never
         * be emitted - auto-capture, the whole point of the mode, is dead on the
         * front lens. With the real range the controller stops asking for a
         * focal length that does not exist and the solver's STEP_CLOSER /
         * STEP_BACK becomes the advice instead.
         *
         * WHY the geometry is neutral here (identity sensor mapping, no
         * rotation): the presenter owns the live view aspect and the lens facing
         * and maps the target itself, so a controller that also mapped would be
         * a second opinion that can disagree. `sensorAspect = viewAspect` is the
         * neutral value for the same reason - no crop, so the mapping cannot
         * collapse to zero area.
         *
         * @param canZoom the bound lens's own report, i.e.
         *   `CameraCapabilities.canZoom`. False means "do not ask for a ratio".
         * @param zoomRange the bound lens's real range, i.e.
         *   `CameraSession.zoomRange`, or null when the camera is not bound or
         *   reported nothing usable. Null is treated as "cannot zoom": a
         *   fabricated 1.0..8.0 is what caused the bug this factory fixes.
         * @param isFrontFacing true for the selfie lens, whose preview is
         *   mirrored.
         * @param viewAspect width / height of the preview box. Non-positive or
         *   non-finite values fall back to the default rather than producing a
         *   config whose mapping is undefined.
         * @return a config whose zoom range describes the lens, never a guess.
         */
        fun forBoundLens(
            canZoom: Boolean,
            zoomRange: ClosedFloatingPointRange<Float>?,
            isFrontFacing: Boolean,
            viewAspect: Float,
        ): CoachConfig {
            // A range with a non-positive floor, an inverted pair or a single
            // point is not a zoom range; treating it as one would reintroduce a
            // range the lens cannot honour.
            val usable = zoomRange?.takeIf { it.start > 0f && it.endInclusive >= it.start }
            val zoomable = canZoom && usable != null && usable.endInclusive > usable.start
            val minZoom = if (zoomable) usable.start else DEFAULT_FIXED_ZOOM
            val maxZoom = if (zoomable) usable.endInclusive else DEFAULT_FIXED_ZOOM
            val aspect = if (viewAspect > 0f && viewAspect.isFinite()) {
                viewAspect
            } else {
                DEFAULT_VIEW_ASPECT
            }

            return CoachConfig(
                enableAutoZoom = true,
                enableAutoCapture = true,
                zoomAvailable = zoomable,
                minZoom = minZoom,
                maxZoom = maxZoom,
                // Start at the wide end of the lens that is bound: the coach
                // grows the subject from there, and a selfie lens starts - and
                // stays - at 1.0.
                initialZoom = minZoom,
                isFrontFacing = isFrontFacing,
                viewAspect = aspect,
                sensorAspect = aspect,
                sensorOrientationDegrees = 0,
                displayRotationDegrees = 0,
            )
        }

        /**
         * The ratio a lens with no usable zoom range sits at.
         *
         * 1.0 is not an arbitrary placeholder: it is what "the widest lens in
         * use" means everywhere else in this module, and it is the only ratio a
         * fixed-focal-length lens can be at.
         */
        private const val DEFAULT_FIXED_ZOOM = 1.0f

        /** The portrait 3:4 preview, used when the caller cannot report one. */
        private const val DEFAULT_VIEW_ASPECT = 3f / 4f
    }
}
