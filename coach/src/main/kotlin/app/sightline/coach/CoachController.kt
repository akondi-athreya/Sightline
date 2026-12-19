package app.sightline.coach

import app.sightline.coach.detect.DetectRect
import app.sightline.coach.detect.FrameMapper
import app.sightline.coach.guidance.GuidanceFrame
import app.sightline.coach.guidance.GuidanceSolver
import app.sightline.coach.guidance.GuidanceVerb
import app.sightline.coach.guidance.NormRect
import app.sightline.coach.score.FrameScorer
import app.sightline.coach.score.NormRect as ScoreNormRect
import app.sightline.coach.score.SceneFeatures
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
 * The latch is consumed by BOTH paths. A press on the manual shutter is a
 * capture for this target exactly as much as the automatic one, so
 * [onCaptureStarted] sets [captureEmitted] as well as the mode. Without that,
 * a manual press on a not-quite-aligned frame returned the machine to WATCHING
 * with the latch still open, the solver re-aligned against the composition the
 * user had just photographed, and the dwell expired eight frames later: a
 * second photo of the same scene that nobody asked for.
 *
 * The dwell is what makes the one shot the right one: the shutter fires only
 * after [CoachConfig.autoCaptureDwellFrames] CONSECUTIVE aligned frames
 * (default 8, about 265 ms at 30 fps), and any frame that breaks alignment
 * resets the count. So the app waits for the phone to actually settle rather
 * than firing on the first frame that happened to be inside tolerance.
 *
 * ## RULE: after a capture the coach goes quiet
 *
 * [onCaptureFinished] leaves the machine in [CoachMode.WATCHING] with the
 * target box up and NOTHING else running: no caption, no zoom, no arming, no
 * second capture. [pausedAfterCapture] stays set until the next [scan].
 *
 * WHY: the latch is already spent, so a coach that resumed guidance would walk
 * the user back into alignment, light the shutter ring, and then be unable to
 * fire - the user holds still for a photo that can never be taken, and the only
 * way out is to notice that the sparkle means "scan again". The box stays
 * because it is a record of where the shot was taken from, not an invitation to
 * take another one.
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
 * ## What the controller reads from a frame
 *
 * The controller reads exactly two things from the frame: its
 * [CoachFrame.timestampMs] (its only clock) and its [CoachFrame.luma] (which it
 * turns into the clip fractions of a [SceneFeatures]). It never sees a
 * [SceneFeatures] supplied from outside: it BUILDS one per frame, from the frame
 * and the detection, because the coach module cannot depend on the camera module
 * that used to assemble one. See [sceneFeatures] for how, and for the one pass
 * over the buffer that feeds both fractions.
 *
 * Roll and clip fractions are taken from the same [SceneFeatures] the target was
 * chosen from, so the instruction and the target always describe one measurement
 * of one frame.
 *
 * ### Known gaps in the built scene, stated rather than papered over
 *
 * - **[SceneFeatures.horizonDegrees] is always `0f`.** The real horizon comes
 *   from a sensor-fusion estimate that lives in the camera module and is not
 *   wired to this boundary yet. A constant zero means the solver's
 *   LEVEL_HORIZON verb can never fire: the coach will not tell the user to level
 *   a tilted horizon. That is a missing feature, not a silent wrong answer - a
 *   fabricated roll reading would instead tilt the advice the wrong way, which
 *   is worse than silence.
 * - **[SceneFeatures.saliencyCentroid] is always null**, so [FrameScorer] has
 *   only the detector's subject box to work with and will refuse to invent a
 *   frame for a scene the detector missed.
 * - **[SceneFeatures.faceBounds] is always empty**, so the scorer's headroom
 *   term falls back to the top of the subject box rather than the top of the
 *   head.
 *
 * None of the three affects the framing, zoom or capture rules; they narrow what
 * the scorer and the solver can notice.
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

    /**
     * True between [onCaptureFinished] and the next [scan].
     *
     * Suppresses every guidance rule - instruction, arming, zoom and capture -
     * while the target box stays on screen. See the post-capture rule.
     */
    private var pausedAfterCapture: Boolean = false

    /**
     * The ratio of the last [CoachCommand.SetZoom] that has not been confirmed
     * by [onZoomApplied] yet, or null.
     *
     * A second command must not be derived from a lens that may still be
     * moving: [currentZoom] is the OLD ratio until the lens reports the new one,
     * so issuing again inside the same rate-limit window would ask for the same
     * step twice and overshoot.
     */
    private var pendingZoom: Float? = null

    /**
     * The direction a SetZoom asked for and the lens refused to move in, or 0.
     *
     * +1 for zoom-in, -1 for zoom-out. Set by [onZoomApplied] when the lens granted the ratio it
     * was already at, which is what "at the end of the lens" looks like from here. While it matches
     * the direction the measurement wants, no command is issued: the lens has already answered, and
     * re-asking every rate-limit window is a request the device will clamp away forever - the
     * controller then believes it is zooming while the picture never changes.
     */
    private var refusedDirection: Int = 0

    /** Monotonic index of the frame being processed; drives the zoom rate limit. */
    private var frameIndex: Int = 0

    /** Frame index of the last zoom command, or -1 when none has been issued. */
    private var lastZoomFrameIndex: Int = -1

    /** The zoom ratio the controller believes the lens is at. */
    private var currentZoom: Float = config.initialZoom

    /** Timestamp of the last frame actually processed, for the duplicate guard. */
    private var lastTimestampMs: Long? = null

    /**
     * The [SceneFeatures] built from the most recent frame and the detection
     * that arrived with it, kept so [scan] can score the scene the user was
     * looking at a moment ago without rebuilding (and re-scanning the buffer
     * for) it.
     *
     * This, and not the frame, is what is remembered: every rule below reads
     * the scene, and the only reason to hold the frame itself would be to
     * re-derive something the scene already records. Exposed `internal` so a
     * unit test can pin the built scene (in particular the clip fractions) to
     * the buffer it was built from; it is not part of the presenter's contract -
     * the presenter reads [snapshot].
     */
    internal var lastSceneFeatures: SceneFeatures? = null
        private set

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
     *   not leave the app in WATCHING with no box to show. The null is a
     *   REPORTED failure, not a swallowed one: the presenter is expected to
     *   retry the same tap on the next frame, because the scene may simply not
     *   have been measured yet (a scan that shares its frame with a geometry
     *   rebuild or an exit has no features to score).
     */
    fun scan(): CoachCommand.ShowTarget? {
        // A scan while the shutter is open would move the target under a capture
        // that has already been decided; the presenter can scan again after
        // onCaptureFinished().
        if (mode == CoachMode.CAPTURING) return null

        val features = lastSceneFeatures ?: return null
        val scored = FrameScorer.best(features) ?: return null
        // The scorer's rect is the one score-owned box in this class; it is
        // converted to the guidance-owned rect here, at the boundary, and every
        // line after this one is in guidance space.
        val crop = scoreToGuidance(scored.winnerCrop)
        if (!crop.isValid()) return null

        val screen = mapToScreen(crop) ?: return null

        // Only now, with every part of the new target in hand, is the state
        // committed. A half-applied scan (new target, old tracker) would guide
        // toward one composition using a subject smoothed against another.
        targetFrame = crop
        targetScreen = screen
        subjectFrame = null
        currentVerb = null
        // A new target means a new caption: without this, the first verb of the
        // new guidance can match the verb of the old one and never be shown.
        lastInstructionVerb = null
        alignedFrames = 0
        captureEmitted = false
        // A fresh scan is the user asking to be coached again, which is exactly
        // what the post-capture pause suppresses. It is also a fresh decision
        // about size, so a lens that refused the last request may be asked again.
        pausedAfterCapture = false
        lastZoomFrameIndex = -1
        pendingZoom = null
        refusedDirection = 0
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
     * @param frame the frame, carrying the pixels the scene is measured from
     *   and the timestamp that is this controller's only clock.
     * @param detection the subject box the [SubjectDetector] found in this
     *   frame, in normalised frame coordinates, or null when it found nothing.
     * @return the commands to execute, possibly empty. Never null.
     */
    fun onFrame(frame: CoachFrame, detection: DetectRect?): List<CoachCommand> {
        // The scene measured from this frame is remembered even while OFF: the
        // analyser runs before the user taps the sparkle, and scan() has to be
        // able to score the scene it was looking at a moment ago.
        //
        // Built exactly once, here, and reused by every rule below and by the
        // next scan(): the histogram is a full pass over the buffer, so running
        // it again for the solver or for scan would double the per-frame cost of
        // the loop for an identical answer.
        val features = sceneFeatures(frame, detection)
        lastSceneFeatures = features

        // Nothing is coached while the sparkle has not been tapped, and nothing
        // is coached while a capture is in flight - the latter is what stops a
        // new instruction (or a second Capture) racing the shutter.
        if (mode == CoachMode.OFF || mode == CoachMode.CAPTURING) return emptyList()

        // A capture has already been taken for this target. The box stays up so
        // the user can see where it was taken from, and nothing else happens:
        // no caption, no zoom, no re-arming, no second shutter. See the
        // post-capture rule in the class KDoc.
        if (pausedAfterCapture) return emptyList()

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
                rollDegrees = features.horizonDegrees,
                clippedHighlights = features.clippedHighlights,
                clippedShadows = features.clippedShadows,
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
        // A manual press is a capture for this target, so it spends the same
        // latch the automatic path uses. Leaving it open let the dwell expire
        // again a fraction of a second after the manual photo and fire a second
        // one - the double capture this class exists to prevent.
        captureEmitted = true
        mode = CoachMode.CAPTURING
        alignedFrames = 0
        currentVerb = null
        subjectFrame = null
        pendingZoom = null
        // The caption is cleared by the presenter, which owns the text; the
        // verb is cleared here so the next real instruction is a change.
        lastInstructionVerb = null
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
     *
     * WHY the pause and not just WATCHING: WATCHING is only the state until the
     * next frame, which re-enters GUIDING against the same target - a target
     * whose latch is spent. Full guidance with a shutter that can never fire is
     * the worst of both answers. [pausedAfterCapture] holds the machine quiet
     * until the user scans again.
     */
    fun onCaptureFinished() {
        if (mode != CoachMode.CAPTURING) return
        mode = CoachMode.WATCHING
        pausedAfterCapture = true
        alignedFrames = 0
        currentVerb = null
        subjectFrame = null
        pendingZoom = null
        // The solver's aligned latch must be re-earned from scratch: the scene
        // may have changed completely while the shutter was open, and a stale
        // latch would re-arm on the first frame after the capture.
        solver.reset()
        tracker.reset()
        lastInstructionVerb = null
    }

    /**
     * Returns to [CoachMode.OFF] and forgets the coach's state: the target, the
     * latch, the dwell and the smoothing.
     *
     * Call when the camera session ends or the user dismisses the coach. The
     * next [scan] starts a clean session: no leftover smoothing, no latch, no
     * remembered zoom.
     *
     * The one thing deliberately NOT forgotten is [lastSceneFeatures]: it is a
     * measurement of the scene the analyser just delivered, not coach state, and
     * the very next thing a user does after cancelling is tap the sparkle again.
     * Dropping it here made that tap land on a controller with nothing to score
     * - a lost scan, not a clean slate.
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
        pausedAfterCapture = false
        pendingZoom = null
        refusedDirection = 0
        // lastSceneFeatures is deliberately NOT cleared: it is a measurement of
        // the scene, not coach state, and a scan that shares its frame with an
        // exit has nothing else to score. Clearing it here dropped the user's
        // tap - a fast double tap on the sparkle (exit, then scan) lost the
        // scan, because both requests drain on the same frame.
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
        canCapture = canCapture,
    )

    /**
     * True when a press on the shutter would actually produce a photo for the
     * target that is on screen.
     *
     * Published so the shutter ring and the bracket describe the same instant as
     * the latch: an armed ring over a shutter that cannot fire is the app lying
     * about what it is about to do. False while a capture is in flight (the mode
     * already says so), once the latch is spent, and during the post-capture
     * pause.
     */
    private val canCapture: Boolean
        get() = targetFrame != null &&
            !captureEmitted &&
            !pausedAfterCapture &&
            mode != CoachMode.OFF &&
            mode != CoachMode.CAPTURING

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
     * The lens reports the ratio it actually applied.
     *
     * [nextZoomCommand] asks for a ratio; only the device knows what it granted,
     * because every request is clamped to the lens's range and a request beyond
     * the ceiling changes nothing. Feeding the granted value back is what keeps
     * [currentZoom] - and therefore the on-screen readout and the next step the
     * solver is asked for - describing the lens rather than the request. Without
     * it a 4x device displays "8.0x", keeps correcting a zoom the bookkeeping
     * has already "applied", and either stalls or oscillates at the wrong ratio.
     *
     * Called from the analysis thread (the presenter queues the value and drains
     * it there), because this class is not thread safe.
     *
     * @param appliedRatio the ratio the lens is now at, as reported by
     *   `setZoomRatio` or by the camera's zoom state. Non-finite or
     *   non-positive values are ignored: they carry no measurement.
     */
    fun onZoomApplied(appliedRatio: Float) {
        if (!appliedRatio.isFinite() || appliedRatio <= 0f) return
        val requested = pendingZoom
        // Deliberately not clamped into config.minZoom..config.maxZoom: the
        // applied value IS the lens, and clamping it back into a range the device
        // has just contradicted would recreate the divergence being fixed.
        val previous = currentZoom
        currentZoom = appliedRatio
        pendingZoom = null
        // The lens granted the ratio it was already at: this direction is finished,
        // so stop asking for it. Any movement at all clears the refusal.
        if (requested != null && appliedRatio == previous && requested != previous) {
            refusedDirection = if (requested > previous) ZOOM_IN_DIRECTION else ZOOM_OUT_DIRECTION
        } else if (appliedRatio != previous) {
            refusedDirection = 0
        }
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
        // A lens with no zoom range cannot act on a ratio at all. Asking anyway is
        // what made auto-capture impossible on the selfie camera: the solver kept
        // reporting "too small", every SetZoom was clamped to 1.0 by the device,
        // the subject never grew and the dwell never elapsed. With this gate the
        // solver's STEP_CLOSER/STEP_BACK is the only advice, and the user's feet
        // are the zoom.
        if (!config.zoomAvailable) return null
        if (!scaleRatio.isFinite() || scaleRatio <= 0f) return null

        val tooSmall = scaleRatio > config.zoomInTriggerRatio
        val tooLarge = scaleRatio < config.zoomOutTriggerRatio
        if (!tooSmall && !tooLarge) return null

        // The lens already refused this direction. Asking again every rate-limit
        // window would leave the readout claiming a zoom the picture does not have.
        val wantedDirection = if (tooSmall) ZOOM_IN_DIRECTION else ZOOM_OUT_DIRECTION
        if (refusedDirection == wantedDirection) return null

        if (lastZoomFrameIndex >= 0 &&
            frameIndex - lastZoomFrameIndex < config.zoomRateLimitFrames
        ) {
            return null
        }

        val pending = pendingZoom
        if (pending != null) {
            // No confirmation arrived inside the rate-limit window. Assume the
            // request was granted rather than freeze the zoom for the session; a
            // presenter that does feed back through onZoomApplied never reaches
            // this branch.
            currentZoom = pending
            pendingZoom = null
        }

        val factor = scaleRatio.coerceIn(ZOOM_STEP_FLOOR, config.zoomStepLimit)
        val next = (currentZoom * factor).coerceIn(config.minZoom, config.maxZoom)
        // Already at the end of the lens: say nothing rather than issue a command
        // that changes nothing, and do not consume the rate-limit budget on it.
        if (next == currentZoom) return null

        // currentZoom is NOT advanced here. The lens is the authority: it may
        // clamp the request, and until it reports back the honest value is the
        // old one. onZoomApplied() is what moves the bookkeeping.
        pendingZoom = next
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

    /**
     * Builds the [SceneFeatures] the scorer and the solver read, from one frame
     * and the detection that arrived with it.
     *
     * WHY the controller builds this instead of receiving it: the coach module
     * cannot see the camera module's `AnalysisFrame` (see [CoachFrame]), and the
     * analyser that used to assemble a `SceneFeatures` lived on the far side of
     * that boundary. The frame plus the detection is everything the record
     * needs, so the record is assembled on the side that owns it.
     *
     * WHAT is filled in and what is not is documented on the class: the clip
     * fractions are measured here, the subject box comes from the detector, and
     * the horizon, saliency and faces are known gaps left at their neutral
     * values rather than invented.
     *
     * The buffer is scanned exactly once per frame (see [ClipFractions]), and
     * the resulting record is cached in [lastSceneFeatures] so [scan] and every
     * rule in [onFrame] share one measurement of one frame rather than
     * re-deriving it.
     *
     * @param frame the frame to measure.
     * @param detection the subject box in normalised frame coordinates, or null.
     * @return the scene, never null.
     */
    private fun sceneFeatures(frame: CoachFrame, detection: DetectRect?): SceneFeatures {
        val clips = clipFractions(frame.luma)
        return SceneFeatures(
            // A detection that is not even a rectangle is treated as "nothing
            // detected": the scorer would only reject it later, and handing it a
            // degenerate subject would make hasSubject false anyway.
            subjectBounds = detection
                ?.takeIf { it.hasFiniteCoordinates() && it.width > 0f && it.height > 0f }
                ?.let { ScoreNormRect(it.left, it.top, it.right, it.bottom) },
            saliencyCentroid = null,
            horizonDegrees = 0f,
            clippedHighlights = clips.highlights,
            clippedShadows = clips.shadows,
            faceBounds = emptyList(),
            frameAspect = if (frame.height > 0) {
                frame.width.toFloat() / frame.height
            } else {
                SceneFeatures.DEFAULT_FRAME_ASPECT
            },
        )
    }

    /**
     * The two clip fractions of one luma buffer, in ONE pass.
     *
     * WHY one function and one pass for two numbers: the camera module has a
     * `LumaHistogram` that computes both, but the coach module cannot import it
     * (it lives behind the same module boundary as `AnalysisFrame`), and a
     * second full pass over a 640x480 buffer per frame just to count the other
     * tail would double the cost of the cheapest part of the loop for an answer
     * already in hand.
     *
     * The thresholds are the camera module's: a pixel counts as a clipped
     * highlight above [HIGHLIGHT_CLIP_LEVEL] and a clipped shadow below
     * [SHADOW_CLIP_LEVEL]. **The camera module computes the same two numbers, for
     * the same frame, for the solver's use; if these ever diverge it is a bug**,
     * and the coach would then be describing one exposure while the rest of the
     * pipeline acted on another.
     *
     * The bytes are read as unsigned (`and 0xFF`) because a Kotlin `Byte` is
     * signed and `255` would otherwise read back as `-1`, i.e. every white pixel
     * would count as a shadow.
     *
     * @param luma the tightly packed Y plane.
     * @return both fractions in `0f..1f`; `0f` for both on an empty buffer.
     */
    private fun clipFractions(luma: ByteArray): ClipFractions {
        if (luma.isEmpty()) return ClipFractions(highlights = 0f, shadows = 0f)
        var highlights = 0
        var shadows = 0
        for (byte in luma) {
            val value = byte.toInt() and 0xFF
            if (value > HIGHLIGHT_CLIP_LEVEL) {
                highlights++
            } else if (value < SHADOW_CLIP_LEVEL) {
                shadows++
            }
        }
        val total = luma.size.toFloat()
        return ClipFractions(highlights = highlights / total, shadows = shadows / total)
    }

    /**
     * The only place the two `NormRect` classes meet.
     *
     * `app.sightline.coach.score.NormRect` and
     * `app.sightline.coach.guidance.NormRect` are two separate classes with the
     * same four fields, and that duplication is deliberate rather than an
     * oversight: the scorer and the guidance solver are separate module
     * boundaries, each owns the rect it publishes, and neither is allowed to
     * make the other recompile. Collapsing them into one shared type would put a
     * compile-time edge between the two subsystems that today only meet inside
     * this controller - the scorer would start depending on the guidance module
     * (or vice versa) the moment one of them needed a method the other lacked.
     *
     * So the conversion is a field-for-field copy, with no arithmetic, no
     * clamping and no re-derivation, and it lives here because this class is the
     * only thing that holds both: the scorer's crop comes in through [scan] and
     * every line after it is in guidance space. If a third rect type ever
     * appears, this function is where it is bridged, not scattered through the
     * rules.
     *
     * @param rect a rect in the scorer's coordinate space.
     * @return the same rectangle in the solver's coordinate space.
     */
    private fun scoreToGuidance(rect: ScoreNormRect): NormRect = NormRect(
        left = rect.left,
        top = rect.top,
        right = rect.right,
        bottom = rect.bottom,
    )

    /**
     * The two clip fractions of a frame, kept together because they are measured
     * together in one pass over the buffer.
     *
     * @property highlights fraction of pixels blown to pure white, `0f..1f`.
     * @property shadows fraction of pixels crushed to pure black, `0f..1f`.
     */
    private class ClipFractions(val highlights: Float, val shadows: Float)

    private companion object {
        /**
         * Luma value above which a pixel counts as a clipped highlight.
         *
         * Matches the camera module's `LumaHistogram`: the top five of the 256
         * levels are treated as unrecoverable, because a pixel that far up the
         * curve has lost its channel detail to the sensor's ceiling.
         */
        const val HIGHLIGHT_CLIP_LEVEL = 250

        /**
         * Luma value below which a pixel counts as a clipped shadow.
         *
         * Matches the camera module's `LumaHistogram`: the bottom five levels
         * are crush, where the read noise floor sits and nothing recoverable is
         * left.
         */
        const val SHADOW_CLIP_LEVEL = 5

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

        /** Sign of a zoom-in request, as recorded in the controller's refusal flag. */
        const val ZOOM_IN_DIRECTION = 1

        /** Sign of a zoom-out request, as recorded in the controller's refusal flag. */
        const val ZOOM_OUT_DIRECTION = -1
    }
}
