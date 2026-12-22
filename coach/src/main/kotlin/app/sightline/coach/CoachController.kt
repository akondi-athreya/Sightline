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
 * connected. This class is the wiring, and it owns the six rules that only
 * exist at the level of the whole loop:
 *
 * 1. **Scan once, then guide.** [scan] scores the current scene and picks the
 *    target; from then on every frame is a guidance frame. The scene scored is
 *    the newest one that HAS a subject, within [SCOREABLE_SCENE_MAX_AGE_MS] -
 *    see [scoreableScene].
 * 2. **One instruction at a time, and only when it changes.** The solver emits
 *    a verb every frame; the controller forwards it to the UI only on a change,
 *    because re-setting the same caption 30 times a second recomposes the view
 *    30 times a second for no visible difference.
 * 3. **Zoom to fill the target, but never while armed.** See the rule below.
 * 4. **Capture exactly once.** See the rule below.
 * 5. **The zoom is bounded.** At most [MAX_ZOOM_COMMANDS_PER_TARGET] commands
 *    per target, and when they are spent without alignment the coach stops
 *    zooming and says so instead of going quiet.
 * 6. **Nothing is ever abandoned silently.** Both budgets end in a caption; a
 *    guidance session that stops helping must say what to do next.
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
 *    | exitGuidance()      | (ClearGuidance)                       v
 *    |                     +------------------------------------ ARMED
 *    |                     ^                                       |
 *    |                     | onCaptureFinished()                   | dwell elapsed
 *    |                     +------------------------------ CAPTURING
 *    |                                                             |
 *    +-------------------------------------------------------------+
 *                        onCaptureFailed() -> GUIDING (not WATCHING)
 * ```
 *
 * Both escape hatches - [reset] and [exitGuidance] - are edges from EVERY state
 * to OFF, including [CoachMode.CAPTURING] and [CoachMode.ARMED]. See the
 * escape rule below.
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
 * ## RULE: ARMED means the subject is inside the target, and the target can hold it
 *
 * [CoachMode.ARMED] is entered on exactly one condition: [GuidanceSolver] reports
 * ALIGNED for this frame and the attempt has not been given up. "Aligned" is
 * defined precisely on the solver (see the "What ALIGNED means" section of the
 * [GuidanceSolver] KDoc), and the half of it this class owns is: THE TARGET ON
 * SCREEN IS ONE THE SUBJECT CAN OCCUPY. [scan] takes its target from
 * [FrameScorer.best], which rejects or expands any crop that cannot contain the
 * detected subject, so a target smaller than its own subject cannot reach this
 * class in the first place.
 *
 * WHY this is part of the state machine's contract and not only the scorer's: the
 * impossible target in the recorded session - a 0.48-wide subject against a
 * 0.35-wide target, chosen 8 times in 92 seconds - produced a coach that looked
 * like it was working. Captions appeared, the lens moved, the bracket was on
 * screen. But no amount of pointing could ever have satisfied that target, so
 * [CoachMode.ARMED] was never reached, no [CoachCommand.Capture] was ever emitted,
 * and the only photos in the session were the ones the user took by hand. ARMED is
 * the promise that the app will take the picture, so the condition behind it has
 * to be reachable by moving the phone.
 *
 * The reverse containment - the target inside the subject - is never ARMED: a
 * subject that overflows its target is at least 25% too large on the deciding
 * axis, which is outside the solver's size dead band, so the solver asks for a
 * step back instead of arming. A subject clipped by a frame edge that is the wrong
 * size never arms either: it is told to step back, because the frame is cutting it
 * off and only distance can change that.
 *
 * The dwell is what makes the one shot the right one: the shutter fires only
 * after a dwell window of [CoachConfig.autoCaptureDwellFrames] frames has been
 * filled with no more than [CoachConfig.autoCaptureNearMissFrames] non-aligned
 * frames in it, on an aligned frame. So the app waits for the phone to actually
 * settle rather than firing on the first frame that happened to be inside
 * tolerance. See the tolerant-dwell rule below for WHY it is a window and not a
 * consecutive run, and the bounded-attempt rule for what happens when the
 * window never fills.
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
 * ## RULE: the dwell tolerates a near-miss
 *
 * The dwell is a WINDOW, not a streak. The shutter fires when the last
 * [CoachConfig.autoCaptureDwellFrames] frames contain at most
 * [CoachConfig.autoCaptureNearMissFrames] non-aligned frames and the current
 * frame is aligned. A single non-aligned frame no longer resets the count to
 * zero; it just occupies a slot in the window that the next aligned frames push
 * out.
 *
 * WHY: the old rule - N *consecutive* aligned frames, reset on any one bad one -
 * made the armed ring strobe forever at the edge of tolerance. [GuidanceSolver]
 * only enters ALIGNED after five consecutive good frames and a released 250 ms
 * persistence gate (about eight frames at 30 fps), and drops it after three
 * consecutive bad ones, so a scene held on the boundary emits aligned bursts of
 * about three frames separated by about nine unaligned ones. Eight consecutive
 * aligned frames never happen: measured against such a scene, the old rule tops
 * out at SEVEN in a row, one short, for as long as the user is willing to stand
 * there. The ring lights, goes out, lights again, and the shutter never fires
 * while the app has already told the user their framing was good.
 *
 * The tolerance is therefore sized by the ALIGNED count it demands rather than by
 * the misses it forgives: the default window of eight tolerating five misses is a
 * demand for three aligned frames inside the last eight, and three is what the
 * burst length above allows. What is NOT lost by tolerating that many: on a
 * genuinely settled scene the window fills with aligned frames and the shutter
 * fires on the eighth, exactly as the strict rule did - the tolerance changes
 * nothing there and only forgives the marginal case. Nor can it fire while the
 * phone is moving, because a moving scene produces no aligned frames at all.
 *
 * WHY a tolerance and not simply a longer dwell: a longer consecutive run makes
 * the failure worse, not better (there is more room for the reset to land), and it
 * delays a genuinely settled shot. It is also configurable, so the value can be
 * lowered to zero by anyone who wants the old, stricter behaviour - at the cost of
 * the ring strobing, which is now reported to the user instead of hidden (see the
 * bounded-attempt rule below).
 *
 * ## RULE: the attempt is bounded, and then the shutter is the user's
 *
 * Frames spent with the shot in reach - aligned, or with an aligned frame still
 * inside the dwell window - are counted. After
 * [CoachConfig.autoCaptureGiveUpFrames] of them (default 90, about three seconds
 * at 30 fps of waiting) the controller emits ONE [CoachCommand.Instruction]
 * telling the user to press the shutter, and it stops arming the ring for the rest
 * of the attempt: [CoachMode.ARMED] is never entered again until the next [scan],
 * [reset] or capture, so the ring cannot glow over a shutter that will not fire by
 * itself. The latch is untouched, so the user's own press still produces a photo.
 *
 * WHY a ceiling at all: a dwell that never completes is indistinguishable, from
 * the user's side, from a dwell that is about to complete. Without a bound the app
 * can hold someone still indefinitely for a photo that cannot happen, and the only
 * escape is to give up and put the phone down - which reads as the app being
 * broken rather than as the app handing over. A one-time instruction converts an
 * unbounded wait into a decision the user can act on.
 *
 * WHY the ring must go dark, not just quiet: an armed ring is a promise that the
 * shutter will fire on its own. Once the app has said "press the shutter", leaving
 * the ring lit makes that sentence a lie and leaves the user waiting for a
 * capture that will never come. Disarming is what makes the hand-over honest.
 *
 * WHY the hand-over is one-shot and not repeated: it is a change of mode, not a
 * per-frame status. Re-emitting it every frame would recompose the caption thirty
 * times a second, and re-emitting it whenever the scene re-aligns would contradict
 * itself against the correction captions in between. It is said once, the ring
 * stays dark, and the coach keeps offering ordinary framing advice if the user
 * drifts.
 *
 * ## RULE: guidance can always be left
 *
 * [exitGuidance] and [reset] both work from EVERY mode - [CoachMode.OFF],
 * WATCHING, GUIDING, ARMED and CAPTURING - and both leave the controller in a
 * state where a fresh [scan] succeeds on the very next call.
 *
 * WHY this is stated as a rule: the presenter used to defer the exit to the next
 * analysis frame, and a lens switch tears the analyser down, so the frame the exit
 * was waiting for never arrived and the user was stuck inside guidance with no way
 * out. The controller cannot fix a presenter that defers, but it can make the
 * operation unconditional and complete, so that whenever it IS called - from any
 * mode, mid-capture included - it lands. Every field that a later frame or a later
 * scan would read is cleared here: the target, the latch, the dwell window, the
 * attempt budget, the give-up flag, the caption verb, the zoom bookkeeping and
 * both stateful collaborators.
 *
 * ## RULE: a failed capture is not a completed one
 *
 * [onCaptureFailed] restores the [captureEmitted] latch, returns to
 * [CoachMode.GUIDING] and clears every partial field, so the shot can be retried
 * against the same target.
 *
 * WHY: [onCaptureFinished] is called by the presenter whether the capture
 * succeeded or threw, and it spends the latch and pauses. A shot that failed then
 * looked exactly like one that worked - the box stayed up, the coach went quiet,
 * and nothing ever retried - so the user was left holding a framing the app had
 * silently abandoned. Spending the latch is only correct when a photo exists.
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
     * The dwell window: the alignment of each of the last
     * [CoachConfig.autoCaptureDwellFrames] frames, oldest first.
     *
     * WHY a window and not a counter: a counter can only describe a consecutive
     * run, and a consecutive run is exactly what the near-miss tolerance has to
     * replace. The window is what makes "at most N misses in the last M frames"
     * expressible. See the tolerant-dwell rule in the class KDoc.
     */
    private val dwellWindow: ArrayDeque<Boolean> = ArrayDeque()

    /**
     * Number of `false` entries currently in [dwellWindow], kept incrementally.
     *
     * WHY a maintained count rather than a scan per frame: the window is read
     * twice per frame (once by [dwellSatisfied], once by [countsTowardAttempt]),
     * and at the default size that is sixteen comparisons per frame for a number
     * that changes by at most one. The count is cheap and cannot disagree with the
     * window as long as every mutation goes through [pushDwellFrame] and
     * [clearDwell].
     */
    private var dwellNonAligned: Int = 0

    /**
     * Frames spent at or near ARMED since the current attempt began.
     *
     * Reset by [scan], [reset], a capture start and a failed capture; NOT reset by
     * a lost subject, because the budget bounds the whole attempt rather than one
     * alignment episode - a user who can dodge the ceiling by briefly losing the
     * subject has no ceiling at all. See the bounded-attempt rule.
     */
    private var attemptFrames: Int = 0

    /**
     * True once the attempt budget has run out and the user has been told to press
     * the shutter. While set, the ring is never armed and no [CoachCommand.Capture]
     * is emitted; the latch is untouched, so a manual press still works.
     *
     * Cleared only by [scan], [reset], a capture start and a failed capture - i.e.
     * only by starting a new attempt. See the bounded-attempt rule.
     */
    private var gaveUp: Boolean = false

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
     * The most recent scene that actually had a subject in it, and when it was
     * measured.
     *
     * WHY a second remembered scene and not just [lastSceneFeatures]: a tap is
     * scored against the newest frame, but the detector behind that frame is
     * deliberately fail-soft and throttled - it runs at most ten times a second and
     * reports "nothing here" for a run that found no person, while the analyser
     * delivers frames several times faster. A tap whose three attempts all landed
     * inside one such window threw away a scene the coach had measured a fraction of
     * a second earlier and reported "no scoreable scene after 3 attempts": six of
     * the eight scans in the recorded session. The scene the user is pointing at does
     * not stop existing because one detector run came back empty, so the last scene
     * that HAD a subject is kept and used when the newest one does not.
     *
     * Bounded by [SCOREABLE_SCENE_MAX_AGE_MS]: a scene older than that describes a
     * frame the user has probably moved away from, and guiding to it would be worse
     * than saying nothing.
     */
    private var lastScoreableScene: SceneFeatures? = null

    /** Frame timestamp of [lastScoreableScene], or null when none has been seen. */
    private var lastScoreableSceneAtMs: Long? = null

    /**
     * Frame timestamp of [lastSceneFeatures], or null before the first frame.
     *
     * Separate from [lastTimestampMs], which is the duplicate-frame guard and is
     * therefore only advanced once a frame is actually processed. This one records
     * when the newest scene was measured, which happens on every frame including the
     * ones delivered before the sparkle is tapped - and the tap that starts a session
     * is exactly the one that needs to know how old the scene is.
     */
    private var lastSceneAtMs: Long? = null

    /**
     * Zoom commands issued since the current target was chosen.
     *
     * WHY counted rather than merely rate limited: a lens that never changes the
     * measurement will be asked for a bigger ratio on every rate-limit window until
     * it reaches its ceiling, which is what the recorded session shows - four
     * commands in three seconds, straight to 10x, then the instruction was dropped.
     * The solver stops asking once it has PROVEN the zoom does not move the
     * measurement, but that proof takes frames, and a device can be slower than the
     * proof. This is the hard stop behind it: see [MAX_ZOOM_COMMANDS_PER_TARGET].
     */
    private var zoomCommandsIssued: Int = 0

    /**
     * The scene a tap should be scored against, or null when there is nothing to
     * score.
     *
     * The newest measured scene wins whenever it has a subject - that is the scene
     * the user is looking at right now. When it does not, the most recent scene that
     * DID have a subject is used instead, provided it is no older than
     * [SCOREABLE_SCENE_MAX_AGE_MS].
     *
     * WHY the fallback is the fix and not a workaround: `scan()` used to bind the
     * user's tap to exactly one frame, the last one, and answer "no scoreable scene"
     * when that frame's detector run happened to find nobody. The detector is
     * fail-soft by design - it is throttled to ten runs a second and reports the last
     * completed run - while the analyser delivers frames several times faster, so a
     * tap that lands between two useful runs sees an empty scene even though the same
     * person was measured a few tens of milliseconds earlier. In the recorded session
     * that produced "no scoreable scene after 3 attempts" on six of eight taps: all
     * three attempts sit inside the same dead window, so retrying cannot help. The
     * scene is a measurement of the world, not of one buffer, and it stays valid for
     * as long as the user is plausibly still pointing at it.
     *
     * WHY the age bound: without one, a tap a minute after the person walked away
     * would lock a target onto a scene that no longer exists, and the coach would
     * guide the user toward a crop of empty pavement. [SCOREABLE_SCENE_MAX_AGE_MS]
     * matches the presenter's own `MAX_SCAN_AGE_MS`, so the coach never accepts a
     * scene the presenter would already have thrown the request away for.
     *
     * @return the scene to score, or null when no scene has been measured at all.
     */
    private fun scoreableScene(): SceneFeatures? {
        val newest = lastSceneFeatures ?: return null
        if (FrameScorer.framedScene(newest).hasSubject) return newest
        val remembered = lastScoreableScene ?: return newest
        val rememberedAtMs = lastScoreableSceneAtMs ?: return newest
        val nowMs = lastSceneAtMs ?: return newest
        return if (nowMs - rememberedAtMs <= SCOREABLE_SCENE_MAX_AGE_MS) remembered else newest
    }

    /**
     * True when this verb is the solver asking the lens to move.
     *
     * WHY the controller asks: once the zoom budget is spent the lens will not be
     * asked again, so a ZOOM_IN caption would describe an action that is not going to
     * happen - the exact failure the budget exists to end. The verb itself is the
     * solver's to publish; only the controller knows whether a lens is still listening.
     */
    private fun GuidanceVerb.isZoomVerb(): Boolean =
        this == GuidanceVerb.ZOOM_IN || this == GuidanceVerb.ZOOM_OUT

    /**
     * True when the lens has already been asked for as many ratios as this target
     * gets.
     *
     * See [MAX_ZOOM_COMMANDS_PER_TARGET] for why the budget is a count of commands
     * and not a length of time.
     */
    private fun zoomBudgetSpent(): Boolean =
        zoomCommandsIssued >= MAX_ZOOM_COMMANDS_PER_TARGET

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
        // onCaptureFinished(). This null is DELIBERATE and silent: the presenter
        // is expected to retry the same tap after the capture lands, and the frame
        // the tap shared is not the frame the new target should be chosen from.
        // It is not an error and must not be reported as one.
        if (mode == CoachMode.CAPTURING) return null

        val features = scoreableScene() ?: return null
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
        // The dwell window and the attempt budget belong to the OLD target: a new
        // target is a new shot, so both start empty. Carrying them over would let
        // a scan inherit near-misses and a spent budget from a composition the
        // user has already abandoned.
        clearDwell()
        attemptFrames = 0
        gaveUp = false
        // A fresh scan is the user asking to be coached again, which is exactly
        // what the post-capture pause suppresses. It is also a fresh decision
        // about size, so a lens that refused the last request may be asked again.
        pausedAfterCapture = false
        lastZoomFrameIndex = -1
        pendingZoom = null
        refusedDirection = 0
        zoomCommandsIssued = 0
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
        lastSceneAtMs = frame.timestampMs
        // The scene is also remembered as scoreable when it has a subject a crop
        // could be built around, so a tap that lands on a frame whose detector run
        // came back empty is still answered from the scene measured just before it.
        // See [lastScoreableScene] and [scoreableScene].
        if (FrameScorer.framedScene(features).hasSubject) {
            lastScoreableScene = features
            lastScoreableSceneAtMs = frame.timestampMs
        }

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

        // ---- the tolerant, bounded dwell ----------------------------------
        // Decided BEFORE the mode and the caption, because running out of budget
        // changes both: it disarms the ring for the rest of the attempt and it
        // replaces whatever caption is up with the hand-over instruction.
        var captureDue = false
        var giveUpNow = false
        var giveUpText = GIVE_UP_TEXT
        if (config.enableAutoCapture && !captureEmitted && !gaveUp) {
            pushDwellFrame(guidance.isAligned)
            captureDue = guidance.isAligned && dwellSatisfied()
            // The budget is only spent on frames where the shot was in reach:
            // aligned, or with an aligned frame still inside the window. Counting
            // every frame of the session would hand over during a slow walk toward
            // the subject, which is coaching the user asked for and is making
            // progress.
            if (!captureDue && countsTowardAttempt(guidance.isAligned)) {
                attemptFrames++
                giveUpNow = attemptFrames >= config.autoCaptureGiveUpFrames
            }
        }
        // ---- the bounded zoom ---------------------------------------------
        // The zoom budget is separate from the attempt budget above: it is spent by
        // COMMANDS, not by frames, and it does not depend on auto-capture being on.
        // Once [MAX_ZOOM_COMMANDS_PER_TARGET] commands have gone out and the framing
        // is still not aligned while the solver is still asking for a zoom, the lens
        // has had its say. Zooming stops and the user is told to take the picture
        // themselves - which is what "guidance was abandoned" in the recorded session
        // should have been: the coach went silent at 10x with nothing said.
        if (!giveUpNow && !gaveUp && !captureEmitted &&
            !guidance.isAligned &&
            zoomBudgetSpent() &&
            (guidance.verb == GuidanceVerb.ZOOM_IN || guidance.verb == GuidanceVerb.ZOOM_OUT)
        ) {
            giveUpNow = true
            giveUpText = ZOOM_EXHAUSTED_TEXT
        }
        if (giveUpNow) {
            // The ring goes dark and stays dark, and the partial dwell is thrown
            // away rather than kept: this attempt is over. See the bounded-attempt
            // rule in the class KDoc.
            gaveUp = true
            clearDwell()
            alignedFrames = 0
        }

        val previousMode = mode
        // ARMED is the ring, and a given-up attempt never lights it again: the
        // user has been told to press the shutter, so a ring that keeps glowing
        // would promise a capture the controller will not emit.
        mode = if (guidance.isAligned && !gaveUp) CoachMode.ARMED else CoachMode.GUIDING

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

        if (giveUpNow) {
            // The hand-over, emitted exactly once, in place of this frame's
            // guidance caption. lastInstructionVerb is set to the give-up verb so
            // the aligned frames that follow do not overwrite it.
            lastInstructionVerb = GIVE_UP_VERB
            commands.add(CoachCommand.Instruction(giveUpText, GIVE_UP_VERB))
        } else if (!(gaveUp && guidance.isAligned) &&
            !(gaveUp && zoomBudgetSpent() && guidance.verb.isZoomVerb()) &&
            guidance.verb != lastInstructionVerb
        ) {
            // Only on a change. The presenter is free to hold the caption;
            // re-setting the identical string 30 times a second is pure
            // recomposition.
            //
            // While a given-up attempt sits on an aligned frame nothing is emitted
            // at all: the user is acting on "press the shutter", and replacing it
            // with "Hold it there" would retract the one instruction that still
            // matters. A drift out of alignment does resume ordinary advice, which
            // is why the suppression is scoped to the aligned frame rather than to
            // the whole give-up state.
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
        //
        // The veto is on the MEASUREMENT as well as on the mode, because the two
        // can now disagree: a given-up attempt sits in GUIDING while the framing is
        // aligned, and a zoom issued there would move the lens under a shot the
        // user is about to take - the exact pathology the veto exists to prevent.
        if (mode == CoachMode.GUIDING && !guidance.isAligned) {
            val zoom = nextZoomCommand(guidance.scaleRatio)
            if (zoom != null) commands.add(zoom)
        }

        // Auto-capture: fire once on a satisfied dwell window, then hand over to
        // CAPTURING. The decision itself was taken above, before the mode and the
        // caption, because running out of budget also decides both.
        if (guidance.isAligned) {
            alignedFrames++
        } else {
            // The consecutive count is still published in the snapshot, and it is
            // still the honest description of a streak. It is no longer what gates
            // the shutter - the window is - so breaking alignment only ends the
            // streak here, it does not restart the dwell.
            alignedFrames = 0
        }

        if (captureDue) {
            captureEmitted = true
            mode = CoachMode.CAPTURING
            clearDwell()
            commands.add(CoachCommand.Capture)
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
    fun onCaptureStarted(): List<CoachCommand> {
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
        clearDwell()
        // A capture is a new attempt, whichever way it started: the budget and the
        // hand-over belong to the shot that is now being taken, not to the one
        // after it.
        attemptFrames = 0
        gaveUp = false
        // The verb is cleared here so the next real instruction is a change.
        lastInstructionVerb = null
        // The caption is the presenter's text, so the controller cannot blank it
        // itself - it has to ask. Without this the last instruction stayed on
        // screen over the exposure, describing a framing that is no longer being
        // measured and, if the capture came from a given-up attempt, contradicting
        // the hand-over that put the user's finger on the shutter. ClearGuidance
        // is the right request rather than a blank Instruction: it removes the
        // caption and stops coaching while leaving the target box, which is
        // exactly the state of the world while the shutter is open.
        return listOf(CoachCommand.ClearGuidance)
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
        // The shot is taken, so there is no attempt left to bound and no dwell
        // left to finish. Both are cleared here rather than left to the next scan,
        // because a paused machine that still carries a nearly-satisfied window
        // would arm on the first frame after the pause if the pause were ever
        // lifted without a scan.
        clearDwell()
        attemptFrames = 0
        gaveUp = false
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
     * The capture threw: nothing was written, so nothing was spent.
     *
     * Restores the [captureEmitted] latch, returns to [CoachMode.GUIDING] and
     * clears every partial field, so the same target can be shot again and the
     * coach resumes on the next frame.
     *
     * WHY this exists next to [onCaptureFinished]: the presenter calls
     * onCaptureFinished() on BOTH outcomes, and that path spends the latch and
     * pauses. A failed shot therefore looked exactly like a successful one - the
     * box stayed up, the coach went quiet, and the shutter could not fire again -
     * so the user was left holding a framing the app had silently abandoned, with
     * no instruction and no retry. Spending the latch is a claim that a photo
     * exists; only a successful capture may make it.
     *
     * WHY GUIDING and not WATCHING or ARMED: the target is still valid and the
     * user is still pointing at it, so the honest state is the one that is actively
     * coaching. WATCHING would wait for a subject that is already there, and ARMED
     * would claim a framing that has not been re-measured since the failure. The
     * solver is reset, so ALIGNED is re-earned from the frames that follow rather
     * than inherited from the ones before the failure.
     *
     * WHY a no-op outside [CoachMode.CAPTURING]: a failure report that arrives when
     * no capture is in flight (a duplicate callback, a stale platform error after
     * the presenter already moved on) must not clear a latch that belongs to a
     * live attempt, reopen a paused session, or drop the controller out of OFF. A
     * no-op is the only answer that cannot corrupt state it does not own.
     */
    fun onCaptureFailed() {
        if (mode != CoachMode.CAPTURING) return
        // The latch is restored FIRST: everything below is about making the retry
        // possible, and the retry is impossible while the target believes it has
        // already been photographed.
        captureEmitted = false
        mode = CoachMode.GUIDING
        // Explicitly not the post-capture pause: that state exists because a photo
        // was taken, and no photo was.
        pausedAfterCapture = false
        alignedFrames = 0
        clearDwell()
        attemptFrames = 0
        gaveUp = false
        currentVerb = null
        subjectFrame = null
        pendingZoom = null
        lastInstructionVerb = null
        // Both collaborators carry state from before the shutter opened: the
        // solver's aligned latch and EMA describe a scene up to a second old, and
        // the tracker's box describes where the subject was when the capture was
        // requested. Re-earning both from the frames after the failure is what
        // makes the retry a measurement rather than a memory.
        solver.reset()
        tracker.reset()
    }

    /**
     * The user asked to leave guidance: stop coaching, drop the target, and get
     * out of any mode at all.
     *
     * Safe and complete from EVERY mode, [CoachMode.CAPTURING] and
     * [CoachMode.ARMED] included, and it leaves the controller in a state where a
     * fresh [scan] works on the very next call.
     *
     * WHY this is a method of its own and not just "the presenter calls reset()":
     * leaving guidance is a user action with a UI consequence, so it has to be
     * expressible as a command rather than only as a state change. [reset] is the
     * silent form, for a session teardown where the overlay is already gone;
     * this is the form that also tells the presenter to take the caption down.
     *
     * WHY it must not be deferred to the next frame: the presenter used to apply
     * the exit on the next analysis frame, and a lens switch tears the analyser
     * down, so that frame never came and the user was stuck in guidance. Nothing
     * here waits for a frame - the whole exit happens in this call.
     *
     * @return [CoachCommand.ClearGuidance] when something was actually on screen,
     *   or an empty list when the coach was already off. The command is issued
     *   BEFORE the state is cleared, so the presenter is told about a caption that
     *   existed rather than about one the controller has already forgotten.
     */
    fun exitGuidance(): List<CoachCommand> {
        val wasShowing = mode != CoachMode.OFF ||
            targetFrame != null ||
            currentVerb != null
        reset()
        return if (wasShowing) listOf(CoachCommand.ClearGuidance) else emptyList()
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
        // The dwell window, the attempt budget and the give-up flag are the three
        // pieces of state that survive a target change if they are not cleared
        // here: a reset that left them behind would let the next scan arm the ring
        // on a window that belongs to the previous shot, or hand over to the user
        // before the new attempt had spent a single frame.
        clearDwell()
        attemptFrames = 0
        gaveUp = false
        frameIndex = 0
        lastZoomFrameIndex = -1
        currentZoom = config.initialZoom
        lastTimestampMs = null
        frameClockMs = 0L
        pausedAfterCapture = false
        pendingZoom = null
        refusedDirection = 0
        zoomCommandsIssued = 0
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
     * Appends this frame's alignment to the dwell window, dropping the oldest
     * frame once the window is full.
     *
     * The window is exactly [CoachConfig.autoCaptureDwellFrames] frames long, so
     * "the last M frames" is the window itself and no index arithmetic is needed.
     */
    private fun pushDwellFrame(aligned: Boolean) {
        if (dwellWindow.size >= config.autoCaptureDwellFrames) {
            val dropped = dwellWindow.removeFirst()
            if (!dropped) dwellNonAligned--
        }
        dwellWindow.addLast(aligned)
        if (!aligned) dwellNonAligned++
    }

    /**
     * True when the dwell window is full and holds at most
     * [CoachConfig.autoCaptureNearMissFrames] non-aligned frames.
     *
     * The caller additionally requires the current frame to be aligned: a shot
     * taken on a frame the solver has just called misaligned would be the
     * trigger-happy capture the dwell exists to prevent, whatever the rest of the
     * window says.
     */
    private fun dwellSatisfied(): Boolean =
        dwellWindow.size >= config.autoCaptureDwellFrames &&
            dwellNonAligned <= config.autoCaptureNearMissFrames

    /** Forgets the dwell window. Every path that ends an attempt calls this. */
    private fun clearDwell() {
        dwellWindow.clear()
        dwellNonAligned = 0
    }

    /**
     * True when this frame should be charged to the bounded attempt's budget.
     *
     * A frame is charged when the solver calls it aligned, or when an aligned frame
     * is still inside the dwell window - i.e. when the shot has been in reach
     * within the last [CoachConfig.autoCaptureDwellFrames] frames.
     *
     * WHY "in reach" and not "aligned": the budget exists to bound TIME SPENT
     * WAITING, and the scene this ceiling most needs to cover is the one that
     * oscillates, where aligned frames are a minority of the stream. Charging only
     * aligned frames would make the ceiling three to four times slower to arrive
     * in exactly the case it was added for, which is the same as having no ceiling.
     *
     * WHY not every frame: a user walking toward their subject is being coached
     * (STEP_CLOSER) with no shot in reach at all, and telling them to press the
     * shutter after three seconds would be advice about a photo they cannot take
     * yet. A frame with no aligned frame anywhere in the window is not waiting for
     * the shutter, so it is not charged.
     */
    private fun countsTowardAttempt(aligned: Boolean): Boolean =
        aligned || dwellWindow.size > dwellNonAligned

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
        // A subject that vanished cannot have been held still for, so the dwell
        // restarts. The ATTEMPT BUDGET deliberately does not: it bounds the whole
        // attempt, and a ceiling that a brief loss of the subject resets is a
        // ceiling the user can never reach.
        clearDwell()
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
        // The solver measures whether this move actually changed the picture, and
        // stops asking for a zoom it has proven ineffective. It cannot see the lens
        // itself, so the confirmation is forwarded here - this class is the only one
        // that hears it.
        solver.onZoomApplied()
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
     * At the device limit, and once [MAX_ZOOM_COMMANDS_PER_TARGET] commands have
     * been spent on this target, it stops asking entirely instead of emitting a
     * no-op command every six frames.
     *
     * @param scaleRatio the ratio the solver measured for this frame: the height
     *   ratio, or `1.0` when the subject's two axes disagree and no single ratio
     *   describes the error. A `1.0` can never trip either trigger, which is what
     *   stops a covering subject from being zoomed into.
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

        // The hard stop, checked after the outstanding request has been adopted: a
        // budget that expired must still leave the bookkeeping describing the lens
        // the coach last asked for, or the readout would sit one step behind the
        // picture forever. A lens that never changes the measurement is asked for a
        // bigger ratio every rate-limit window until it runs out of range; the solver
        // proves that after a few frames, but the budget does not depend on that proof
        // arriving. See [MAX_ZOOM_COMMANDS_PER_TARGET].
        if (zoomBudgetSpent()) return null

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
        zoomCommandsIssued++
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

        /**
         * How many zoom commands one target may ever be given.
         *
         * WHY five: it is the whole ladder, and no more. From 1.0x the smallest step
         * the controller issues (1.25x) reaches a 10x ceiling in eleven commands, but
         * the largest (2x) reaches it in four - so a subject that the lens can actually
         * fix needs at most four, and five leaves exactly one command for a correction
         * the wrong way. Past that point every further command is either a no-op at the
         * end of the lens or a hunt, which is what the recorded session shows: four
         * commands in three seconds, straight to 10x, and then nothing at all.
         *
         * WHY a count and not a duration: a slow device delivers fewer frames per
         * second, so a time budget would allow a fast device to issue twice as many
         * commands for the same shot. The number of lens moves is the thing that has to
         * be bounded, because each one moves the picture under the user.
         */
        const val MAX_ZOOM_COMMANDS_PER_TARGET = 5

        /**
         * How old a remembered scene may be and still be scored for a tap.
         *
         * WHY 1500 ms, the same bound the presenter applies to a queued scan request:
         * the two limits are about the same question - "is the user still pointing at
         * this?" - and a coach that accepted a scene the presenter had already
         * discarded would answer a request that no longer exists.
         */
        const val SCOREABLE_SCENE_MAX_AGE_MS = 1_500L

        /**
         * What the user is told when the zoom budget runs out.
         *
         * WHY this sentence and not [GIVE_UP_TEXT]: that one says the framing is good,
         * which is true when the attempt budget expired on an aligned-but-unstable
         * scene and false here, where the subject is still the wrong size and the lens
         * has run out of ways to help. Naming the lens keeps the caption honest and
         * still ends on the one action left to the user.
         */
        const val ZOOM_EXHAUSTED_TEXT = "The lens cannot fix this - press the shutter"

        /**
         * The verb carried by the hand-over instruction.
         *
         * WHY [GuidanceVerb.ALIGNED]: at the moment the budget runs out the framing
         * is, or was a frame ago, inside every tolerance - that is what the budget
         * was being spent on. ALIGNED is the only verb that is true of that scene,
         * and it is what tells a presenter to draw the shutter affordance rather
         * than an arrow.
         */
        val GIVE_UP_VERB: GuidanceVerb = GuidanceVerb.ALIGNED

        /**
         * What the user is told when the automatic shutter gives up.
         *
         * Phrased as an instruction about the PHONE, like every other caption in
         * this class, and deliberately about the shutter rather than about the
         * framing: the framing is fine, the app simply will not take the photo for
         * them any more. "Press the shutter" is also the only sentence that makes
         * the now-dark ring make sense.
         */
        const val GIVE_UP_TEXT = "Framing is good - press the shutter"
    }
}
