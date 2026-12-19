package app.sightline.coach

import app.sightline.coach.analysis.AnalysisFrame
import app.sightline.coach.detect.DetectRect
import app.sightline.coach.detect.FrameMapper
import app.sightline.coach.guidance.GuidanceFrame
import app.sightline.coach.guidance.GuidanceSolver
import app.sightline.coach.guidance.GuidanceVerb
import app.sightline.coach.guidance.NormRect
import app.sightline.coach.score.FrameScorer
import app.sightline.coach.track.TargetTracker
import app.sightline.coach.track.TrackRect

/**
 * The conductor: the state machine that turns a stream of analysis frames into
 * the product's actual behaviour.
 *
 * Every piece this needs already exists and is tested on its own -
 * [FrameScorer] picks the aesthetic frame, [FrameMapper] maps it to the screen,
 * [TargetTracker] keeps the subject pinned, [GuidanceSolver] decides the one
 * instruction, and the zoom and shutter are platform calls. None of them were
 * connected. This class is the wiring, and it owns the four rules that only
 * exist at the level of the whole loop:
 *
 * 1. **Scan once, then guide.** [scan] scores the current scene and picks the
 *    target; from then on every frame is a guidance frame.
 * 2. **One instruction at a time, and only when it changes.** The solver emits
 *    a verb every frame; the controller forwards it to the UI only on a change,
 *    because re-setting the same caption 30 times a second recomposes the view
 *    30 times a second for no visible difference.
 * 3. **Zoom to fill the target, but never while armed.** See the rule below.
 * 4. **Capture exactly once.** See the rule below.
 *
 * The class is pure: it holds no camera, no clock, no view and no thread. Every
 * command it wants issued is returned from [onFrame] as a [CoachCommand], so
 * the presenter decides how to execute it and the tests decide what to assert.
 *
 * ## The state machine
 *
 * ```
 *            scan()                    tracker returns a subject
 *   OFF ---------------> WATCHING -----------------------------> GUIDING
 *    ^                     ^                                       |
 *    | reset()             | subject lost                          | solver says ALIGNED
 *    |                     | (ClearGuidance)                       v
 *    +---------------------+------------------------------------ ARMED
 *                          ^                                       |
 *                          | onCaptureFinished()                   | dwell elapsed
 *                          +------------------------------ CAPTURING
 * ```
 *
 * [CoachMode.CAPTURING] has no edge to [CoachMode.ARMED] that does not pass
 * through [CoachMode.WATCHING] and at least one frame: [onCaptureFinished]
 * lands in WATCHING, and only a subsequent frame can re-arm. That is deliberate
 * - a capture that finishes and immediately re-arms would take a second photo
 * of the same composition.
 *
 * ## RULE: capture exactly once
 *
 * [CoachCommand.Capture] is the only command with a side effect the user cannot
 * undo - it writes a photo to their gallery. The controller therefore emits it
 * at most ONCE per target, guarded by [captureEmitted], and that latch is
 * cleared only by a new [scan] or a [reset].
 *
 * WHY the latch and not just the mode: the mode alone is not enough. Once the
 * capture is emitted the controller moves to [CoachMode.CAPTURING], which does
 * suppress further commands - but [onCaptureFinished] moves it back to
 * WATCHING while the user is still holding a perfectly framed shot, and a
 * presenter that drains a burst, or a fast capture that finishes inside one
 * frame, would then re-arm and fire again. Two photos a fraction of a second
 * apart, one of which the user never saw themselves take, is the single most
 * noticeable bug this class can have. The latch makes "once" a property of the
 * target, not of the timing.
 *
 * The dwell is what makes the one shot the right one: the shutter fires only
 * after [CoachConfig.autoCaptureDwellFrames] CONSECUTIVE aligned frames
 * (default 8, about 265 ms at 30 fps), and any frame that breaks alignment
 * resets the count. So the app waits for the phone to actually settle rather
 * than firing on the first frame that happened to be inside tolerance.
 *
 * ## RULE: never zoom while armed
 *
 * [CoachCommand.SetZoom] is emitted only while the mode is
 * [CoachMode.GUIDING] - never in ARMED, never in CAPTURING, never on the frame
 * that reaches ARMED.
 *
 * WHY: ARMED means the framing is inside every tolerance, and the scale ratio
 * that drives the zoom is measured from a SMOOTHED subject box, so it lags the
 * scene by a few frames. If a zoom command were issued on an aligned frame, the
 * lens would start moving AFTER the app had declared the shot good: the subject
 * would grow or shrink under a box that is no longer aligned, the solver would
 * drop out of ALIGNED, the dwell counter would reset, and the shot the user was
 * told to hold would be lost at the exact instant it succeeded. Worse, it can
 * oscillate - zoom in, lose alignment, converge, align, zoom again - so the
 * lens hunts forever and the shutter never fires. Alignment is therefore a
 * veto, not a priority: no zoom command may be issued from inside it, however
 * stale the measurement that wants one.
 *
 * ## Duplicate frames
 *
 * Two frames carrying the same timestamp are treated as one: the second is
 * dropped whole. WHY: the analyser can hand the same frame to the coach twice
 * (a re-delivery after a surface change, or a presenter that re-submits the
 * last frame while the camera restarts). Counting it twice would advance the
 * dwell and the zoom rate limit on a frame that never happened, so the shutter
 * could fire half a dwell early, and an instruction could be re-emitted. The
 * controller's whole notion of time is the frame timestamp, so a repeated
 * timestamp is a repeated instant and must not be counted twice.
 *
 * ## Assumptions about [AnalysisFrame]
 *
 * The controller reads exactly two things from the frame: its
 * [AnalysisFrame.features] (the scene, used by [scan]) and its
 * [AnalysisFrame.timestampMs] (its only clock). Roll and clip fractions are
 * taken from the same [SceneFeatures] the target was chosen from, so the
 * instruction and the target always describe one measurement of one frame.
 *
 * Not thread safe: drive it from the analysis thread, and hand the returned
 * command list to the main thread.
 *
 * @param config every tunable; see [CoachConfig].
 */
class CoachController(
    private val config: CoachConfig = CoachConfig(),
) {

    /** Keeps the subject pinned between frames and says when it is gone. */
    private val tracker: TargetTracker = TargetTracker()

    /**
     * Timestamp of the frame currently being processed.
     *
     * The solver takes a clock so that its 250 ms persistence gate is testable,
     * and the only clock this class has is the frame stream. Feeding the solver
     * the frame timestamp (rather than the wall clock) means a frame that
     * arrives late cannot fake a longer persistence window, and means the whole
     * controller - dwell, rate limit and persistence - advances on exactly one
     * timeline.
     */
    private var frameClockMs: Long = 0L

    /** The single-instruction decision maker. Re-created state is cleared in [reset]. */
    private val solver: GuidanceSolver =
        GuidanceSolver(zoomAvailable = config.zoomAvailable, clock = { frameClockMs })

    /** The current state. */
    var mode: CoachMode = CoachMode.OFF
        private set

    /** The aesthetic target box, in normalised FRAME (sensor) coordinates. */
    private var targetFrame: NormRect? = null

    /** The target as last handed to the UI, in screen coordinates. */
    private var targetScreen: DetectRect? = null

    /** The tracked subject as last computed, in frame coordinates. */
    private var subjectFrame: DetectRect? = null

    /** The verb currently on screen, or null when no caption is up. */
    private var currentVerb: GuidanceVerb? = null

    /**
     * The verb the caption was last set to, tracked separately from the solver
     * so that "emit only on a change" survives a solver reset.
     */
    private var lastInstructionVerb: GuidanceVerb? = null

    /** Consecutive frames the solver has reported ALIGNED for. */
    private var alignedFrames: Int = 0

    /**
     * True once a [CoachCommand.Capture] has been emitted for the current
     * target. Cleared only by [scan] and [reset]. See the exactly-once rule.
     */
    private var captureEmitted: Boolean = false

    /** Monotonic index of the frame being processed; drives the zoom rate limit. */
    private var frameIndex: Int = 0

    /** Frame index of the last zoom command, or -1 when none has been issued. */
    private var lastZoomFrameIndex: Int = -1

    /** The zoom ratio the controller believes the lens is at. */
    private var currentZoom: Float = config.initialZoom

    /** Timestamp of the last frame actually processed, for the duplicate guard. */
    private var lastTimestampMs: Long? = null

    /** The most recent frame, kept so [scan] can score it. */
    private var latestFrame: AnalysisFrame? = null

    /**
     * The user tapped the sparkle: score the current scene and pick the target.
     *
     * Scores the last frame the analyser delivered with [FrameScorer.best],
     * takes the winning crop as the target box, and maps it from sensor space
     * into screen space with [FrameMapper] so the presenter can draw it.
     *
     * @return the [CoachCommand.ShowTarget] to draw, or null when there is
     *   nothing to frame (no subject and no saliency), no frame has arrived yet,
     *   a capture is in flight, or the winning crop cannot be mapped. On null
     *   the controller's state is untouched, so a scan that finds nothing does
     *   not leave the app in WATCHING with no box to show.
     */
    fun scan(): CoachCommand.ShowTarget? {
        // A scan while the shutter is open would move the target under a capture
        // that has already been decided; the presenter can scan again after
        // onCaptureFinished().
        if (mode == CoachMode.CAPTURING) return null

        val frame = latestFrame ?: return null
        val scored = FrameScorer.best(frame.features) ?: return null
        val crop = scored.winnerCrop
        if (!crop.isValid()) return null

        val screen = mapToScreen(crop) ?: return null

        // Only now, with every part of the new target in hand, is the state
        // committed. A half-applied scan (new target, old tracker) would guide
        // toward one composition using a subject smoothed against another.
        targetFrame = crop
        targetScreen = screen
        subjectFrame = null
        currentVerb = null
        alignedFrames = 0
        captureEmitted = false
        lastZoomFrameIndex = -1
        lastTimestampMs = null
        tracker.reset()
        solver.reset()
        mode = CoachMode.WATCHING

        return CoachCommand.ShowTarget(screen)
    }

    /**
     * Feeds one analysis frame and returns everything the presenter should do
     * with it, in order.
     *
     * @param frame the analysis frame, carrying the scene features and the
     *   timestamp that is this controller's only clock.
     * @param detection the subject box the [SubjectDetector] found in this
     *   frame, in normalised frame coordinates, or null when it found nothing.
     * @return the commands to execute, possibly empty. Never null.
     */
    fun onFrame(frame: AnalysisFrame, detection: DetectRect?): List<CoachCommand> {
        // The frame is remembered even while OFF: the analyser runs before the
        // user taps the sparkle, and scan() has to be able to score the scene it
        // was looking at a moment ago.
        latestFrame = frame

        // Nothing is coached while the sparkle has not been tapped, and nothing
        // is coached while a capture is in flight - the latter is what stops a
        // new instruction (or a second Capture) racing the shutter.
        if (mode == CoachMode.OFF || mode == CoachMode.CAPTURING) return emptyList()

        // A repeated timestamp is the same instant re-delivered; counting it
        // would advance the dwell and the zoom rate limit on a frame that never
        // happened. See the class KDoc.
        if (frame.timestampMs == lastTimestampMs) return emptyList()
        lastTimestampMs = frame.timestampMs
        frameIndex++
        frameClockMs = frame.timestampMs

        val target = targetFrame ?: return emptyList()

        val commands = ArrayList<CoachCommand>(4)

        val tracked = tracker.update(usableDetection(detection), frame.timestampMs)
        if (tracked == null) {
            reportSubjectLost(commands)
            return commands
        }

        val subject = NormRect(
            left = tracked.rect.left,
            top = tracked.rect.top,
            right = tracked.rect.right,
            bottom = tracked.rect.bottom,
        )

        // One measurement of one frame feeds both the decision and the caption:
        // the roll and clip fractions come from the same SceneFeatures the
        // target was chosen from, so the solver is never asked to judge framing
        // against one scene while exposing another.
        val guidance = solver.next(
            GuidanceFrame(
                subject = subject,
                target = target,
                rollDegrees = frame.features.horizonDegrees,
                clippedHighlights = frame.features.clippedHighlights,
                clippedShadows = frame.features.clippedShadows,
                timestampMs = frame.timestampMs,
            )
        )

        currentVerb = guidance.verb
        subjectFrame = DetectRect(subject.left, subject.top, subject.right, subject.bottom)

        // The solver reports SUBJECT_LOST when it cannot measure the frame at
        // all (a degenerate target, a non-finite scalar). From the controller's
        // point of view that is the same situation as a lost track: there is
        // nothing honest to say, so coaching stops.
        if (guidance.verb == GuidanceVerb.SUBJECT_LOST) {
            reportSubjectLost(commands)
            return commands
        }

        val previousMode = mode
        mode = if (guidance.isAligned) CoachMode.ARMED else CoachMode.GUIDING

        // The box is re-issued only when the mapped rect actually changed, so a
        // stable scene produces exactly one ShowTarget rather than one per
        // frame. It is re-issued when it does change (a rotation, a different
        // preview aspect) because a box left at the old geometry would point at
        // the wrong part of the screen.
        val screenTarget = mapToScreen(target)
        if (screenTarget != null && screenTarget != targetScreen) {
            targetScreen = screenTarget
            commands.add(CoachCommand.ShowTarget(screenTarget))
        }

        // Only on a change. The presenter is free to hold the caption; re-setting
        // the identical string 30 times a second is pure recomposition.
        if (guidance.verb != lastInstructionVerb) {
            lastInstructionVerb = guidance.verb
            commands.add(CoachCommand.Instruction(instructionFor(guidance.verb), guidance.verb))
        }

        // The framing just locked: tell the user with a tap, once per lock.
        if (mode == CoachMode.ARMED && previousMode != CoachMode.ARMED) {
            commands.add(CoachCommand.HapticTick)
        }

        // Auto-zoom, gated on GUIDING. This is the "never zoom while armed" rule
        // and it is a veto rather than a priority: on the frame that reaches
        // ARMED the mode is already ARMED, so the zoom cannot fire even if the
        // ratio still asks for one. See the class KDoc.
        if (mode == CoachMode.GUIDING) {
            val zoom = nextZoomCommand(guidance.scaleRatio)
            if (zoom != null) commands.add(zoom)
        }

        // Auto-capture: count consecutive aligned frames, fire once on the dwell,
        // then hand over to CAPTURING.
        if (guidance.isAligned) {
            alignedFrames++
            if (config.enableAutoCapture &&
                !captureEmitted &&
                alignedFrames >= config.autoCaptureDwellFrames
            ) {
                captureEmitted = true
                mode = CoachMode.CAPTURING
                commands.add(CoachCommand.Capture)
            }
        } else {
            // Any frame that breaks alignment restarts the dwell. A shot that was
            // aligned, drifted and re-aligned has not been held for a quarter
            // second yet.
            alignedFrames = 0
        }

        return commands
    }

    /**
     * The presenter has begun a capture. Coaching stops until
     * [onCaptureFinished].
     *
     * Idempotent, and also correct when the capture was triggered by the user
     * pressing the shutter rather than by the auto-capture: from the coach's
     * point of view the only thing that matters is that the analyser must not
     * drive the UI while the sensor is busy.
     */
    fun onCaptureStarted() {
        mode = CoachMode.CAPTURING
    }

    /**
     * The capture finished (successfully or not).
     *
     * Returns to [CoachMode.WATCHING], keeping the target box on screen and
     * KEEPING the [captureEmitted] latch, so the user sees where the shot was
     * taken from and the app cannot take the same photo twice. A fresh shot
     * needs a fresh [scan].
     *
     * WHY WATCHING and not GUIDING or ARMED: the user has just taken a photo and
     * is most likely lowering the phone or re-composing. Re-entering GUIDING
     * immediately would flash an instruction at them mid-motion, and re-entering
     * ARMED would claim the new framing is already perfect before it has been
     * measured.
     */
    fun onCaptureFinished() {
        if (mode != CoachMode.CAPTURING) return
        mode = CoachMode.WATCHING
        alignedFrames = 0
        currentVerb = null
        subjectFrame = null
        // The solver's aligned latch must be re-earned from scratch: the scene
        // may have changed completely while the shutter was open, and a stale
        // latch would re-arm on the first frame after the capture.
        solver.reset()
        tracker.reset()
        lastInstructionVerb = null
    }

    /**
     * Returns to [CoachMode.OFF] and forgets everything, including the target.
     *
     * Call when the camera session ends or the user dismisses the coach. The
     * next [scan] starts a clean session: no leftover smoothing, no latch, no
     * remembered zoom.
     */
    fun reset() {
        mode = CoachMode.OFF
        targetFrame = null
        targetScreen = null
        subjectFrame = null
        currentVerb = null
        lastInstructionVerb = null
        alignedFrames = 0
        captureEmitted = false
        frameIndex = 0
        lastZoomFrameIndex = -1
        currentZoom = config.initialZoom
        lastTimestampMs = null
        frameClockMs = 0L
        latestFrame = null
        tracker.reset()
        solver.reset()
    }

    /** An immutable view of the current state, for the overlay and for tests. */
    fun snapshot(): CoachSnapshot = CoachSnapshot(
        mode = mode,
        targetFrame = targetFrame?.let { DetectRect(it.left, it.top, it.right, it.bottom) },
        targetScreen = targetScreen,
        subjectFrame = subjectFrame,
        verb = currentVerb,
        alignedFrames = alignedFrames,
        zoomRatio = currentZoom,
        captureEmitted = captureEmitted,
    )

    /**
     * Stops coaching and returns to WATCHING, emitting [CoachCommand.ClearGuidance]
     * exactly once.
     *
     * WHY the "exactly once" matters: the subject stays lost for many frames in
     * a row (the user is turning to look for it), and re-issuing ClearGuidance
     * on every one of them makes the presenter tear down and rebuild its overlay
     * thirty times a second. The box stays up - it is the target, not the
     * subject - so the user still knows where to point.
     */
    private fun reportSubjectLost(commands: MutableList<CoachCommand>) {
        // Both the tracker and the solver have to forget the subject: the
        // solver's EMA would otherwise average the next real detection against
        // the ghost of the lost one and drag the first correction the wrong way,
        // and its aligned latch would let a lost subject re-arm instantly.
        tracker.reset()
        solver.reset()
        alignedFrames = 0
        subjectFrame = null
        currentVerb = null
        // The caption is gone, so whatever verb comes back after recovery is a
        // change and must be shown again.
        lastInstructionVerb = null

        val wasCoaching = mode != CoachMode.WATCHING
        mode = CoachMode.WATCHING
        if (wasCoaching) commands.add(CoachCommand.ClearGuidance)
    }

    /**
     * Rejects a detection the coach is not willing to treat as a subject.
     *
     * A degenerate, non-finite or speck-sized box becomes null, i.e. "nothing
     * detected this frame", so the tracker coasts and eventually reports the
     * subject lost rather than locking onto noise. See
     * [CoachConfig.minSubjectAreaFraction] for why the floor is a noise floor
     * and not a "big enough to photograph" rule.
     */
    private fun usableDetection(detection: DetectRect?): TrackRect? {
        if (detection == null) return null
        if (!detection.hasFiniteCoordinates()) return null
        if (detection.width <= 0f || detection.height <= 0f) return null
        if (detection.width * detection.height < config.minSubjectAreaFraction) return null
        return TrackRect(
            left = detection.left,
            top = detection.top,
            right = detection.right,
            bottom = detection.bottom,
        )
    }

    /**
     * The zoom command for this frame, or null when none should be issued.
     *
     * The ratio CONVERGES rather than jumping: it is the current zoom times the
     * scale ratio the solver measured (the factor by which the subject is the
     * wrong size), clamped to one step and to the device range. Two rules keep
     * it from fighting itself:
     *
     * - **One step at a time** (factor clamped to [ZOOM_STEP_FLOOR]..[zoomStepLimit]).
     *   A subject four times too small takes two steps instead of one, which
     *   takes a few more frames but keeps every step measurable - the next
     *   frame's scale ratio has to describe a scene that still exists.
     * - **One command every [CoachConfig.zoomRateLimitFrames]** (default 6, about
     *   5 Hz at 30 fps). The lens needs frames to settle and the smoothed
     *   subject box needs frames to catch up, so issuing a ratio per frame makes
     *   the lens hunt. Rate limiting is what turns a step into a glide.
     *
     * At the device limit it stops asking entirely instead of emitting a
     * no-op command every six frames.
     *
     * @param scaleRatio `target.height / subject.height` from the solver.
     */
    private fun nextZoomCommand(scaleRatio: Float): CoachCommand.SetZoom? {
        if (!config.enableAutoZoom) return null
        if (!scaleRatio.isFinite() || scaleRatio <= 0f) return null

        val tooSmall = scaleRatio > config.zoomInTriggerRatio
        val tooLarge = scaleRatio < config.zoomOutTriggerRatio
        if (!tooSmall && !tooLarge) return null

        if (lastZoomFrameIndex >= 0 &&
            frameIndex - lastZoomFrameIndex < config.zoomRateLimitFrames
        ) {
            return null
        }

        val factor = scaleRatio.coerceIn(ZOOM_STEP_FLOOR, config.zoomStepLimit)
        val next = (currentZoom * factor).coerceIn(config.minZoom, config.maxZoom)
        // Already at the end of the lens: say nothing rather than issue a command
        // that changes nothing, and do not consume the rate-limit budget on it.
        if (next == currentZoom) return null

        currentZoom = next
        lastZoomFrameIndex = frameIndex
        return CoachCommand.SetZoom(next)
    }

    /**
     * Maps a frame-space rect into screen space, or null when it cannot be drawn.
     *
     * [FrameMapper] already clamps and rejects invalid input; the extra guard is
     * for the case where the mapping legitimately produces zero area (the rect
     * was cropped entirely out of view under FILL_CENTER). A zero-area box is
     * not drawable and telling the presenter to draw it would put a degenerate
     * rect into its layout.
     */
    private fun mapToScreen(rect: NormRect): DetectRect? {
        if (!rect.hasFiniteCorners()) return null
        val mapped = FrameMapper.sensorToScreen(
            bounds = DetectRect(rect.left, rect.top, rect.right, rect.bottom),
            sensorOrientationDegrees = config.sensorOrientationDegrees,
            displayRotationDegrees = config.displayRotationDegrees,
            isFrontFacing = config.isFrontFacing,
            scaleType = config.previewScaleType,
            sensorAspect = config.sensorAspect,
            viewAspect = config.viewAspect,
        )
        if (!mapped.hasFiniteCoordinates()) return null
        if (mapped.width <= 0f || mapped.height <= 0f) return null
        return mapped
    }

    /**
     * The caption for a verb, already phrased as PHONE motion.
     *
     * WHY the translation lives here and not in the presenter: [GuidanceVerb]
     * names SUBJECT travel ("the subject must move right in frame"), and the
     * physical instruction is the opposite ("pan left"). The enum's warning says
     * a renderer that draws the verb as phone motion drives the error up
     * monotonically - the arrow keeps insisting on the direction that is making
     * it worse. Since this controller is the one place that already knows the
     * solver's convention, it does the inversion once, here, and the presenter
     * shows the string verbatim.
     */
    private fun instructionFor(verb: GuidanceVerb): String = when (verb) {
        // Subject must travel LEFT in frame -> the phone pans RIGHT.
        GuidanceVerb.MOVE_LEFT -> "Pan right a little"
        // Subject must travel RIGHT in frame -> the phone pans LEFT.
        GuidanceVerb.MOVE_RIGHT -> "Pan left a little"
        // Subject must travel UP in frame -> the phone tilts DOWN.
        GuidanceVerb.MOVE_UP -> "Tilt down a little"
        // Subject must travel DOWN in frame -> the phone tilts UP.
        GuidanceVerb.MOVE_DOWN -> "Tilt up a little"
        GuidanceVerb.ZOOM_IN -> "Zooming in"
        GuidanceVerb.ZOOM_OUT -> "Zooming out"
        GuidanceVerb.TILT_UP -> "Tilt up"
        GuidanceVerb.TILT_DOWN -> "Tilt down"
        GuidanceVerb.STEP_CLOSER -> "Step closer"
        GuidanceVerb.STEP_BACK -> "Step back"
        GuidanceVerb.LEVEL_HORIZON -> "Level the horizon"
        GuidanceVerb.REDUCE_EXPOSURE -> "Too bright, reduce the light"
        GuidanceVerb.INCREASE_EXPOSURE -> "Too dark, find more light"
        GuidanceVerb.HOLD_STILL -> "Hold still"
        GuidanceVerb.ALIGNED -> "Hold it there"
        GuidanceVerb.SUBJECT_LOST -> "Point the camera back at your subject"
    }

    private companion object {
        /**
         * Lower bound of the per-command zoom factor.
         *
         * The counterpart of [CoachConfig.zoomStepLimit]: a command may shrink
         * the zoom to at most 0.8x as well as grow it to at most
         * [CoachConfig.zoomStepLimit]x. WHY 0.8 and not 1/zoomStepLimit (0.5):
         * zooming OUT is far more disruptive than zooming in - the subject is
         * already too large, so a big step throws away most of it and the user
         * has to re-aim - and 0.8 is the same bound the solver uses for its own
         * "too large" tolerance, so the two agree about what one step means.
         */
        const val ZOOM_STEP_FLOOR = 0.8f
    }
}
