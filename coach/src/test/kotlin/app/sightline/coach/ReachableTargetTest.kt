package app.sightline.coach

import app.sightline.coach.detect.DetectRect
import app.sightline.coach.guidance.GuidanceFrame
import app.sightline.coach.guidance.GuidanceSolver
import app.sightline.coach.guidance.GuidanceVerb
import app.sightline.coach.guidance.NormRect as GuidanceNormRect
import app.sightline.coach.score.FrameScorer
import app.sightline.coach.score.NormRect as ScoreNormRect
import app.sightline.coach.score.SceneFeatures
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The reachability of the core loop, proved from the trace of a real 92-second session.
 *
 * ## The failure this file is about
 *
 * The session's one produced target was `(0.31, 0.00)-(0.66, 0.84)` and the detector's subject in
 * the same frame was `(0.000, 0.380)-(0.483, 1.000)`:
 *
 * ```
 * + 24.156s  scan.produced        rect=0.31,0.00,0.66,0.84 mode=WATCHING
 * + 24.392s  instruction.changed   text=Zooming in verb=ZOOM_IN
 * + 24.392s  command.set-zoom      ratio=2.00 / 4.00 / 8.00 / 10.00
 * + 28.233s  command.clear-guidance
 * ```
 *
 * The subject is 1.38x WIDER than the box it was told to fit into, and its bottom edge is 0.16
 * below that box's bottom edge because it is pinned to the frame boundary. A subject cannot be
 * made to fit a box that is smaller than it by pointing the phone anywhere: only distance and
 * focal length change how much of the frame a subject covers, and the app answered "zoom in",
 * which makes it cover MORE. So alignment was geometrically impossible, `ARMED` was never
 * entered, and the auto-capture could never fire - which is exactly what the session shows:
 * 0 ARMED frames and 0 auto-captures in 92 seconds.
 *
 * ## What is proved here, in order
 *
 * 1. The recorded pair is impossible, so the diagnosis is not a guess.
 * 2. The scorer now never offers that pair: the target it chooses for the traced subject
 *    contains the subject, and so does every other candidate it offers.
 * 3. A clipped subject is told to STEP BACK rather than to zoom, in either direction.
 * 4. The traced scene, once the user does what the coach says, reaches `ARMED` and fires exactly
 *    one `Capture` - the end-to-end proof that the loop is reachable.
 * 5. No scene in the battery produces a target its subject cannot occupy, and a subject that is
 *    not in the frame at all produces no target rather than an impossible one.
 */
class ReachableTargetTest {

    // ---- fixtures -------------------------------------------------------------------------

    /** The subject box the detector reported alongside the produced target. */
    private fun tracedSubject(): DetectRect =
        DetectRect(TRACED_SUBJECT_LEFT, TRACED_SUBJECT_TOP, TRACED_SUBJECT_RIGHT, TRACED_SUBJECT_BOTTOM)

    /** The target the shipped build chose for it. */
    private fun recordedTarget(): ScoreNormRect =
        ScoreNormRect(TRACED_TARGET_LEFT, TRACED_TARGET_TOP, TRACED_TARGET_RIGHT, TRACED_TARGET_BOTTOM)

    /** The scene as the controller measures it: a subject box and nothing else. */
    private fun sceneOf(subject: ScoreNormRect, frameAspect: Float = FRAME_ASPECT): SceneFeatures =
        SceneFeatures(
            subjectBounds = subject,
            saliencyCentroid = null,
            horizonDegrees = 0f,
            clippedHighlights = 0f,
            clippedShadows = 0f,
            faceBounds = emptyList(),
            frameAspect = frameAspect,
        )

    /** The traced scene, exactly as measured on the device. */
    private fun tracedScene(): SceneFeatures = sceneOf(toScoreRect(tracedSubject()))

    /** The detector's rect in the scorer's coordinate space; the two are field-for-field equal. */
    private fun toScoreRect(rect: DetectRect): ScoreNormRect =
        ScoreNormRect(rect.left, rect.top, rect.right, rect.bottom)

    /** The same rect in the guidance solver's coordinate space. */
    private fun toGuidanceRect(rect: DetectRect): GuidanceNormRect =
        GuidanceNormRect(rect.left, rect.top, rect.right, rect.bottom)

    /** A back lens that can zoom to [maxZoom], like the recorded device's 1..10 range. */
    private fun boundLens(maxZoom: Float): CoachConfig = CoachConfig.forBoundLens(
        canZoom = true,
        zoomRange = 1f..maxZoom,
        isFrontFacing = false,
        viewAspect = 3f / 4f,
    )

    /** The subject box that fills [fraction] of [target]'s height, centred on it, 3:4 like a person. */
    private fun subjectInside(target: DetectRect, fraction: Float): DetectRect {
        val height = target.height * fraction
        val width = height * SUBJECT_WIDTH_TO_HEIGHT
        return DetectRect(
            left = target.cx - width / 2f,
            top = target.cy - height / 2f,
            right = target.cx + width / 2f,
            bottom = target.cy + height / 2f,
        )
    }

    // ---- 1. the diagnosis ----------------------------------------------------------------

    /**
     * The recorded target cannot contain the recorded subject, and that is the whole bug.
     *
     * Pinned so the diagnosis cannot drift: if a future change makes this pair satisfiable, the
     * story in the class KDoc is no longer the story of this bug and the rest of the file needs
     * re-reading.
     */
    @Test
    fun theRecordedTargetCouldNotContainTheRecordedSubject() {
        val subject = toScoreRect(tracedSubject())
        assertFalse(
            "the recorded target ${recordedTarget()} must NOT contain the recorded subject " +
                "$subject - a subject 1.38x wider than its target can never be made to fit it",
            FrameScorer.containsSubject(recordedTarget(), subject),
        )
        assertTrue(
            "the subject is wider than the whole target, which is why no movement could help",
            subject.width > recordedTarget().width,
        )
        assertTrue(
            "the subject runs below the target's bottom edge, pinned to the frame",
            subject.bottom > recordedTarget().bottom,
        )
    }

    // ---- 2. the invariant ----------------------------------------------------------------

    /**
     * The traced scene now yields a target the subject can occupy - or no target at all.
     *
     * Either answer is honest; the impossible one is not. The containment is asserted with the
     * scorer's own tolerance ([FrameScorer.CONTAINMENT_TOLERANCE]), which is what lets a subject
     * pinned to a frame edge be contained by a crop that stops at that edge.
     */
    @Test
    fun theTracedSceneNeverOffersATargetItsSubjectCannotOccupy() {
        val scene = tracedScene()
        val subject = requireNotNull(FrameScorer.framedScene(scene).subjectBounds) {
            "the traced scene must have a subject"
        }
        val frame = FrameScorer.best(scene)
        assertNotNull(
            "a person filling half the frame is a scoreable scene; refusing it is the " +
                "'no scoreable scene' failure the trace recorded six times",
            frame,
        )
        val chosen = requireNotNull(frame)
        assertTrue(
            "the chosen target ${chosen.winnerCrop} must contain the subject $subject",
            FrameScorer.containsSubject(chosen.winnerCrop, subject),
        )
        for (candidate in chosen.candidates) {
            assertTrue(
                "candidate ${candidate.candidate.aspect.label} ${candidate.candidate.strategy} " +
                    "at ${candidate.crop} was offered but cannot hold the subject $subject",
                FrameScorer.containsSubject(candidate.crop, subject),
            )
        }
    }

    /**
     * The same invariant through the product's own entry point: the target `scan()` commits is one
     * the subject can occupy.
     *
     * The scorer's rect and the controller's committed target live in different coordinate spaces
     * (frame space both, but different classes), so the check is done field for field against the
     * snapshot the UI draws from - which is the target the user is actually being guided into.
     */
    @Test
    fun theTargetTheControllerCommitsContainsTheSubject() {
        val controller = CoachController(boundLens(maxZoom = 10f))
        val subject = tracedSubject()
        controller.onFrame(frameAt(0L), subject)
        requireNotNull(controller.scan()) { "the traced scene must produce a target" }
        val target = requireNotNull(controller.snapshot().targetFrame) {
            "a successful scan must commit a frame-space target"
        }
        assertTrue(
            "the committed target $target must contain the subject $subject",
            FrameScorer.containsSubject(toScoreRect(target), toScoreRect(subject)),
        )
        assertNotEquals(
            "the recorded target is exactly the shape the invariant forbids",
            recordedTarget(),
            toScoreRect(target),
        )
    }

    // ---- 3. the clipped-subject rule ------------------------------------------------------

    /**
     * A subject clipped by the bottom frame edge is told to step back, and never to zoom.
     *
     * Checked against BOTH targets: the one this build now chooses (a full-height crop the subject
     * fits inside) and the recorded one, because the rule must hold for whatever target the
     * solver is handed - the advice depends on the subject, not on the target's arithmetic.
     *
     * The published ratio is asserted to be neutral as well, because the controller's auto-zoom
     * keys on the RATIO and not on the verb: a correct verb with a 1.35 ratio beside it would
     * still drive the lens to its ceiling.
     */
    @Test
    fun aSubjectClippedAtTheBottomEdgeIsNeverZoomedInto() {
        val subject = toGuidanceRect(tracedSubject())
        val targets = listOf(
            "the target this build chooses" to guidanceTargetOf(tracedScene()),
            "the recorded target" to GuidanceNormRect(
                TRACED_TARGET_LEFT,
                TRACED_TARGET_TOP,
                TRACED_TARGET_RIGHT,
                TRACED_TARGET_BOTTOM,
            ),
        )
        for ((description, target) in targets) {
            val solver = GuidanceSolver(zoomAvailable = true)
            var timestamp = 0L
            repeat(FRAMES_TO_OBSERVE) {
                timestamp += FRAME_MS
                val state = solver.next(
                    GuidanceFrame(
                        subject = subject,
                        target = target,
                        rollDegrees = 0f,
                        clippedHighlights = 0f,
                        clippedShadows = 0f,
                        timestampMs = timestamp,
                    )
                )
                assertNotEquals(
                    "$description: a clipped subject cannot be shrunk by zooming in",
                    GuidanceVerb.ZOOM_IN,
                    state.verb,
                )
                assertNotEquals(
                    "$description: and zooming out is not the answer either - the app cannot " +
                        "know how far the user will move",
                    GuidanceVerb.ZOOM_OUT,
                    state.verb,
                )
                assertEquals(
                    "$description: the only action that shrinks a clipped subject is walking back",
                    GuidanceVerb.STEP_BACK,
                    state.verb,
                )
                assertTrue(
                    "$description: no zoom ratio may be published for a clipped subject, was " +
                        "${state.scaleRatio}",
                    state.scaleRatio <= NEUTRAL_RATIO_UPPER && state.scaleRatio >= NEUTRAL_RATIO_LOWER,
                )
            }
        }
    }

    /** The target the scorer chooses for [scene], in the solver's coordinate space. */
    private fun guidanceTargetOf(scene: SceneFeatures): GuidanceNormRect {
        val frame = FrameScorer.best(scene)
        assertNotNull("the scene must produce a target", frame)
        val crop = requireNotNull(frame).winnerCrop
        return GuidanceNormRect(crop.left, crop.top, crop.right, crop.bottom)
    }

    /**
     * The clipped-subject rule one level up: the controller issues no zoom command at all, and
     * never arms, while the subject is cut off by the frame.
     *
     * WHY "never arms" is part of the same claim: a clipped subject has no measurable size, so an
     * `ARMED` state on it would be the shutter promising a photo the coach cannot judge - and the
     * session that produced this bug armed on nothing at all for 92 seconds.
     */
    @Test
    fun theControllerNeverZoomsOrArmsOnAClippedSubject() {
        val controller = CoachController(boundLens(maxZoom = 10f))
        val clipped = tracedSubject()
        controller.onFrame(frameAt(0L), clipped)
        requireNotNull(controller.scan()) { "the traced scene must produce a target" }

        var zooms = 0
        var stepBacks = 0
        var armedFrames = 0
        var captures = 0
        var timestamp = 0L
        repeat(FRAMES_TO_OBSERVE) {
            timestamp += FRAME_MS
            for (command in controller.onFrame(frameAt(timestamp), clipped)) {
                when (command) {
                    is CoachCommand.SetZoom -> zooms++
                    is CoachCommand.Instruction -> {
                        if (command.verb == GuidanceVerb.STEP_BACK) stepBacks++
                    }
                    CoachCommand.Capture -> captures++
                    CoachCommand.ClearGuidance,
                    CoachCommand.HapticTick,
                    is CoachCommand.ShowTarget -> Unit
                }
            }
            if (controller.mode == CoachMode.ARMED) armedFrames++
        }

        assertEquals("a clipped subject must never move the lens", 0, zooms)
        assertTrue("the user must be told to step back, saw $stepBacks", stepBacks >= 1)
        assertEquals("a clipped subject is never aligned", 0, armedFrames)
        assertEquals("and so is never photographed by the app", 0, captures)
    }

    // ---- 4. the loop is reachable --------------------------------------------------------

    /**
     * The traced scene reaches `ARMED` and fires exactly one `Capture` once the subject is where
     * the target wants it - the end-to-end proof that the loop the product is built around can now
     * actually complete.
     *
     * The walk is the user's, in the order the coach asks for it:
     *
     * 1. scan on the traced frame, and the committed target must contain the subject (asserted, so
     *    the rest of the test cannot pass on a target that was never reachable);
     * 2. the subject is clipped, so the coach says STEP_BACK and does not zoom - proved in the
     *    phase above, re-checked here so a regression fails at the point it happens;
     * 3. the user steps back, and the subject becomes a box that sits inside the target;
     * 4. the coach arms, and takes the picture - once.
     */
    @Test
    fun theTracedSceneReachesArmedAndFiresExactlyOneCapture() {
        val controller = CoachController(boundLens(maxZoom = 10f))
        val clipped = tracedSubject()
        controller.onFrame(frameAt(0L), clipped)
        requireNotNull(controller.scan()) { "the traced scene must produce a target" }
        val target = requireNotNull(controller.snapshot().targetFrame) {
            "a successful scan must commit a frame-space target"
        }
        assertTrue(
            "the target $target must be able to hold the subject $clipped, or nothing that " +
                "follows could ever be reached",
            FrameScorer.containsSubject(toScoreRect(target), toScoreRect(clipped)),
        )

        // Phase 1: the clipped subject is coached, and is not photographed.
        var timestamp = 0L
        var zoomsWhileClipped = 0
        var stepBacks = 0
        repeat(CLIPPED_FRAMES) {
            timestamp += FRAME_MS
            for (command in controller.onFrame(frameAt(timestamp), clipped)) {
                when (command) {
                    is CoachCommand.SetZoom -> zoomsWhileClipped++
                    is CoachCommand.Instruction -> {
                        if (command.verb == GuidanceVerb.STEP_BACK) stepBacks++
                    }
                    CoachCommand.Capture,
                    CoachCommand.ClearGuidance,
                    CoachCommand.HapticTick,
                    is CoachCommand.ShowTarget -> Unit
                }
            }
        }
        assertEquals("the traced frame must not move the lens", 0, zoomsWhileClipped)
        assertTrue("the traced frame must be answered with STEP_BACK, saw $stepBacks", stepBacks >= 1)
        assertNotEquals(
            "a clipped subject must not have been photographed",
            CoachMode.CAPTURING,
            controller.mode,
        )

        // Phase 2: the user steps back, and the subject now sits inside the target.
        val steppedBack = subjectInside(target, STEPPED_BACK_FRACTION)
        assertTrue(
            "the fixture must place the subject inside the target, or the test proves nothing",
            FrameScorer.containsSubject(toScoreRect(target), toScoreRect(steppedBack)),
        )

        var captures = 0
        var armedFrames = 0
        repeat(STEPPED_BACK_FRAMES) {
            timestamp += FRAME_MS
            captures += capturesOf(controller.onFrame(frameAt(timestamp), steppedBack))
            if (controller.mode == CoachMode.ARMED) armedFrames++
        }

        assertTrue("the coach must reach ARMED once the subject fits the target", armedFrames >= 1)
        assertEquals("the shot must be taken once and only once", 1, captures)
        assertEquals("and the machine must be in CAPTURING afterwards", CoachMode.CAPTURING, controller.mode)
    }

    // ---- 5. no impossible target, ever ----------------------------------------------------

    /**
     * No scene in the battery yields a target its subject cannot occupy, and a subject that is not
     * in the frame at all yields no target.
     *
     * The battery is the field of shapes a phone camera actually produces: a subject that fills
     * the frame, one clipped by two edges, one that overhangs the edges, one hugging a corner, and
     * the same scene in portrait and landscape buffers - because the generator's aspect arithmetic
     * differs between them and the invariant must not.
     */
    @Test
    fun aTargetIsNeverOfferedThatTheSubjectCannotOccupy() {
        val subjects = listOf(
            "the traced subject" to toScoreRect(tracedSubject()),
            "a subject filling the frame" to ScoreNormRect(0f, 0f, 1f, 1f),
            "a subject overhanging two edges" to ScoreNormRect(-0.02f, 0.30f, 0.55f, 1.03f),
            "a subject hugging a corner" to ScoreNormRect(0.62f, 0.55f, 0.98f, 0.95f),
            "a small subject, dead centre" to ScoreNormRect(0.42f, 0.42f, 0.58f, 0.62f),
            "a tall narrow subject" to ScoreNormRect(0.40f, 0.05f, 0.60f, 0.98f),
            "a wide short subject" to ScoreNormRect(0.05f, 0.40f, 0.95f, 0.62f),
        )
        val aspects = listOf(4f / 3f, 3f / 4f, 16f / 9f, 9f / 16f)

        for ((name, subject) in subjects) {
            for (aspect in aspects) {
                val scene = sceneOf(subject, frameAspect = aspect)
                val framed = FrameScorer.framedScene(scene)
                val reachable = requireNotNull(framed.subjectBounds) { "$name must stay a subject" }
                val frame = FrameScorer.best(scene)
                if (frame == null) {
                    // An honest refusal is allowed; an impossible target is not.
                    assertTrue(
                        "$name on $aspect: nothing to frame must mean no candidates",
                        FrameScorer.reachableCandidates(scene).isEmpty(),
                    )
                    continue
                }
                assertTrue(
                    "$name on $aspect: the winner ${frame.winnerCrop} cannot hold $reachable",
                    FrameScorer.containsSubject(frame.winnerCrop, reachable),
                )
                for (candidate in frame.candidates) {
                    assertTrue(
                        "$name on $aspect: candidate ${candidate.crop} cannot hold $reachable",
                        FrameScorer.containsSubject(candidate.crop, reachable),
                    )
                }
            }
        }
    }

    /**
     * A subject that is not in the frame at all produces no target, rather than a target the
     * subject could never reach.
     *
     * This is the one case the invariant cannot repair by expanding: there is nothing visible to
     * expand to. "No scoreable scene" is the honest answer, and it is the answer the presenter
     * already knows how to report.
     */
    @Test
    fun aSubjectEntirelyOutsideTheFrameProducesNoTarget() {
        val scene = sceneOf(ScoreNormRect(1.05f, 0.20f, 1.30f, 0.60f))
        assertNull("a subject off the edge is not a scene", FrameScorer.best(scene))
        assertTrue(
            "and it must offer no candidate either",
            FrameScorer.reachableCandidates(scene).isEmpty(),
        )
    }

    // ---- constants -----------------------------------------------------------------------

    private companion object {
        /** The traced subject box, as recorded on the vivo I2203. */
        const val TRACED_SUBJECT_LEFT = 0.000f
        const val TRACED_SUBJECT_TOP = 0.380f
        const val TRACED_SUBJECT_RIGHT = 0.483f
        const val TRACED_SUBJECT_BOTTOM = 1.000f

        /** The target the shipped build chose for it, from the same trace. */
        const val TRACED_TARGET_LEFT = 0.31f
        const val TRACED_TARGET_TOP = 0.00f
        const val TRACED_TARGET_RIGHT = 0.66f
        const val TRACED_TARGET_BOTTOM = 0.84f

        /** The analysis buffer's aspect: 960x720, i.e. 4:3. */
        const val FRAME_ASPECT = 64f / 48f

        /** A person is roughly three quarters as wide as tall. */
        const val SUBJECT_WIDTH_TO_HEIGHT = 0.75f

        /** The solver's dead band, restated so the neutral-ratio assertion can be read here. */
        const val NEUTRAL_RATIO_LOWER = 0.80f
        const val NEUTRAL_RATIO_UPPER = 1.25f

        /** One preview frame at 30 fps, as the recorded session delivered them. */
        const val FRAME_MS = 33L

        /** Long enough to see a verb change, a latch and a dwell - about two seconds. */
        const val FRAMES_TO_OBSERVE = 60

        /** Frames spent coaching a clipped subject before the user walks back. */
        const val CLIPPED_FRAMES = 30

        /** Frames the stepped-back scene is given to settle, arm and fire. */
        const val STEPPED_BACK_FRAMES = 90

        /**
         * How much of the target the stepped-back subject fills, on its height.
         *
         * WHY 0.82: the solver's dead band accepts a subject between 0.80 and 1.25 of its target's
         * height, and 0.82 is inside it with room for the tracker's smoothing lag - the box is
         * averaged from the clipped one, so the first frames of the walk are not yet there.
         */
        const val STEPPED_BACK_FRACTION = 0.82f
    }
}
