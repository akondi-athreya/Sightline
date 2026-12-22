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
 * 2. The scorer now never offers that pair: every frame it offers is a crop of the preview with
 *    the subject's CENTRE inside it, which is the invariant the redesigned product is built on.
 *    A frame smaller than its subject is allowed - that is the subject framed as a sub-region of
 *    itself - so containment of the whole subject is explicitly NOT the test.
 * 3. A clipped subject is never zoomed, in either direction, and never told to change distance.
 * 4. The traced scene, once the user pans the phone so the recommended frame reaches the
 *    viewfinder centre, reaches `ARMED`, is realised by exactly one zoom and fires exactly one
 *    `Capture` - the end-to-end proof that the loop is reachable.
 * 5. No scene in the battery produces a frame its subject is not in, and a subject that is
 *    not in the frame at all produces no target rather than an impossible one.
 *
 * ## Why this file changed
 *
 * It was written against the OLD contract, in which a frame had to CONTAIN the subject and a
 * clipped subject was answered with `STEP_BACK`. Both rules are gone: the frame is a crop of the
 * live view, slid - never grown - so that the subject's centre is inside it, and `STEP_BACK` is
 * not reachable at all because the user is routinely against a wall or on a cliff edge when it
 * would be given. The tests below keep their subject ("this scene must be reachable") and state
 * the rule that now makes it true.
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
     * The traced scene now yields a frame the subject is IN - or no frame at all.
     *
     * WHAT IT PROVES NOW: every candidate the scorer offers is (a) a crop of the preview, and
     * (b) positioned so that the subject's CENTRE is inside it, judged with the scorer's own
     * [FrameScorer.CONTAINMENT_TOLERANCE].
     *
     * WHY THE OLD PREMISE WAS WRONG: this used to require that the frame contain the WHOLE of the
     * subject. That is not the product's rule, and it forbids exactly the crop the product wants:
     * a subject larger than any good frame is the normal case for a person filling the
     * viewfinder, and the right answer is their face or their upper body - a sub-region of the
     * subject. What has to be true is that the frame is somewhere the subject is, because the
     * guidance solver then walks that point to the middle of the viewfinder.
     *
     * BUG IT WOULD CATCH: a scorer that grows a crop to swallow the subject (the shipped build's
     * behaviour, and the source of the impossible target), one that offers a crop the subject is
     * not in at all, and one that offers a crop hanging outside the preview.
     */
    @Test
    fun theTracedSceneNeverOffersAFrameItsSubjectIsNotIn() {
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
            "the chosen frame ${chosen.winnerCrop} must have the subject's centre ${subject.cx}," +
                "${subject.cy} inside it",
            FrameScorer.containsPoint(chosen.winnerCrop, subject.cx, subject.cy),
        )
        for (candidate in chosen.candidates) {
            assertTrue(
                "candidate ${candidate.candidate.aspect.label} ${candidate.candidate.strategy} " +
                    "at ${candidate.crop} was offered but the subject's centre is not in it",
                FrameScorer.containsPoint(candidate.crop, subject.cx, subject.cy),
            )
            assertTrue(
                "candidate ${candidate.crop} must be a crop of what is on screen",
                candidate.crop.isValid(),
            )
        }
    }

    /**
     * The same invariant through the product's own entry point: the frame `scan()` commits is one
     * the subject is in, and it is a crop of the preview.
     *
     * WHY RENAMED: the old name was `theTargetTheControllerCommitsContainsTheSubject`, which
     * stated the retired rule. What the controller has to commit is a frame whose centre the
     * subject's centre sits inside - the thing the solver then walks to the middle of the
     * viewfinder.
     *
     * The scorer's rect and the controller's committed target live in different coordinate spaces
     * (frame space both, but different classes), so the check is done field for field against the
     * snapshot the UI draws from - which is the frame the user is actually being guided into.
     */
    @Test
    fun theTargetTheControllerCommitsIsAFrameTheSubjectIsIn() {
        val controller = CoachController(boundLens(maxZoom = 10f))
        val subject = tracedSubject()
        controller.onFrame(frameAt(0L), subject)
        requireNotNull(controller.scan()) { "the traced scene must produce a target" }
        val target = requireNotNull(controller.snapshot().targetFrame) {
            "a successful scan must commit a frame-space target"
        }
        assertTrue(
            "the committed frame $target must have the subject's centre " +
                "${subject.cx},${subject.cy} inside it",
            FrameScorer.containsPoint(toScoreRect(target), subject.cx, subject.cy),
        )
        assertTrue(
            "the committed frame $target must be a crop of the preview",
            toScoreRect(target).isValid(),
        )
        assertNotEquals(
            "the recorded target is exactly the shape the invariant forbids",
            recordedTarget(),
            toScoreRect(target),
        )
    }

    // ---- 3. the clipped-subject rule ------------------------------------------------------

    /**
     * A subject clipped by the bottom frame edge is never zoomed, in either direction.
     *
     * WHAT IT PROVES NOW: the only thing a clipped subject changes is where the recommended
     * frame is, so the coach asks for a pan and the published ratio is the one that realises
     * the frame (`1 / max(w, h)` of the target) - a property of the frame, not of the subject.
     * Checked against BOTH targets: the one this build chooses and the recorded one, because
     * the rule must hold for whatever frame the solver is handed.
     *
     * WHY THE OLD PREMISE WAS WRONG: this used to require `STEP_BACK` on a clipped subject.
     * `STEP_BACK` is not reachable any more and must not be: a user can be against a wall or on
     * a cliff edge exactly when the app would say it, and the app cannot know how far they will
     * move. The old assertion that the published ratio be "neutral" went with it - the ratio is
     * now the frame-realising zoom, which is at or above 1.0 by construction and says nothing
     * about the subject.
     *
     * BUG IT WOULD CATCH: a clipped subject being answered with a distance verb, and any
     * published ratio that is a size comparison rather than the realising zoom.
     */
    @Test
    fun aSubjectClippedAtTheBottomEdgeIsNeverZoomedInto() {
        val subject = toGuidanceRect(tracedSubject())
        val targets = listOf(
            "the frame this build chooses" to guidanceTargetOf(tracedScene()),
            "the recorded frame" to GuidanceNormRect(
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
                assertFalse(
                    "$description: a clipped subject must never move the lens, was ${state.verb}",
                    state.verb in DISTANCE_VERBS
                )
                assertEquals(
                    "$description: the published ratio is the zoom that realises the frame",
                    GuidanceSolver.realisingZoomRatio(target).toDouble(),
                    state.scaleRatio.toDouble(),
                    1e-6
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
     * The clipped-subject rule one level up: the controller issues no zoom command and takes no
     * photograph while the subject is cut off by the frame, and it keeps coaching.
     *
     * WHAT IT PROVES NOW: a clipped subject is a real, correctable framing state - the coach says
     * where the frame has to go and never gives up on the scene. The zoom is not part of the
     * advice at all: it is the single frame-realising command, fired only on the edge into
     * `ARMED`, and this scene never arms because the frame is not centred.
     *
     * WHY THE OLD PREMISE WAS WRONG: this asserted at least one `STEP_BACK` instruction. That verb
     * is unreachable now, and the assertion was the only thing holding the old "a clipped subject
     * cannot be measured" story together. What is true - and what this now pins - is that the
     * subject stays coachable and the shutter stays shut.
     *
     * BUG IT WOULD CATCH: a clipped subject producing a zoom command, arming, or being
     * photographed; and a controller that stops coaching instead of telling the user where to pan.
     */
    @Test
    fun theControllerNeverZoomsOrArmsOnAClippedSubject() {
        val controller = CoachController(boundLens(maxZoom = 10f))
        val clipped = tracedSubject()
        controller.onFrame(frameAt(0L), clipped)
        requireNotNull(controller.scan()) { "the traced scene must produce a target" }

        var zooms = 0
        var walkInstructions = 0
        var distanceInstructions = 0
        var armedFrames = 0
        var captures = 0
        var timestamp = 0L
        repeat(FRAMES_TO_OBSERVE) {
            timestamp += FRAME_MS
            for (command in controller.onFrame(frameAt(timestamp), clipped)) {
                when (command) {
                    is CoachCommand.SetZoom -> zooms++
                    is CoachCommand.Instruction -> {
                        if (command.verb in WALK_VERBS) walkInstructions++
                        if (command.verb in DISTANCE_VERBS) distanceInstructions++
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
        assertEquals("and must never be told to change distance", 0, distanceInstructions)
        assertTrue("the user must be told where to pan, saw $walkInstructions", walkInstructions >= 1)
        assertEquals("a frame off the viewfinder centre is never aligned", 0, armedFrames)
        assertEquals("and so is never photographed by the app", 0, captures)
    }

    // ---- 4. the loop is reachable --------------------------------------------------------

    /**
     * The traced scene reaches `ARMED` and fires exactly one `Capture` once the user pans the
     * recommended frame to the centre of the viewfinder - the end-to-end proof that the loop the
     * product is built around can actually complete.
     *
     * The walk is the user's, and it is the only one the product asks for:
     *
     * 1. scan on the traced frame, and the committed frame must have the subject's centre inside
     *    it (asserted, so the rest of the test cannot pass on a frame that was never reachable);
     * 2. while the subject is where the detector found it, the frame sits wherever the crop was
     *    chosen, so the coach asks for a pan, moves no lens and takes no photo - re-checked here
     *    so a regression fails at the point it happens;
     * 3. the user pans the phone so the frame's centre reaches the viewfinder's centre. The
     *    subject box moves with them, by exactly `0.5 - frameCentre`;
     * 4. the coach arms, issues the ONE zoom that realises the frame, and takes the picture once.
     *
     * WHY THE OLD PREMISE WAS WRONG: the old fixture had the user STEP BACK, which is a move the
     * product no longer offers and cannot rely on - and which was needed only because the frame
     * had to contain the subject. A frame that is a crop of the live view is reached by a pan.
     *
     * BUG IT WOULD CATCH: a frame that cannot be centred (the loop is unreachable again), a zoom
     * issued before the frame is centred or more than once, and a shutter that fires zero times
     * or twice.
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
            "the frame $target must have the subject's centre ${clipped.cx},${clipped.cy} " +
                "inside it, or nothing that follows could ever be reached",
            FrameScorer.containsPoint(toScoreRect(target), clipped.cx, clipped.cy),
        )

        // Phase 1: the subject is where the scan found it, so the frame is wherever the crop was
        // chosen - not the centre. The coach says where to pan, and does nothing else.
        var timestamp = 0L
        var zoomsWhileOffCentre = 0
        var walkInstructions = 0
        repeat(CLIPPED_FRAMES) {
            timestamp += FRAME_MS
            for (command in controller.onFrame(frameAt(timestamp), clipped)) {
                when (command) {
                    is CoachCommand.SetZoom -> zoomsWhileOffCentre++
                    is CoachCommand.Instruction -> {
                        if (command.verb in WALK_VERBS) walkInstructions++
                    }
                    CoachCommand.Capture,
                    CoachCommand.ClearGuidance,
                    CoachCommand.HapticTick,
                    is CoachCommand.ShowTarget -> Unit
                }
            }
        }
        assertEquals("an off-centre frame must not move the lens", 0, zoomsWhileOffCentre)
        assertTrue("the coach must say where to pan, saw $walkInstructions", walkInstructions >= 1)
        assertNotEquals(
            "an off-centre frame must not have been photographed",
            CoachMode.CAPTURING,
            controller.mode,
        )

        // Phase 2: the user pans the phone until the frame's centre is the viewfinder's centre.
        // The subject box moves with the phone by exactly the frame's error, so this is the pose
        // the coach asked for and not a fixture that happens to align.
        val walked = walkedToCentre(target, clipped)

        var captures = 0
        var zooms = 0
        var armedFrames = 0
        repeat(WALKED_FRAMES) {
            timestamp += FRAME_MS
            for (command in controller.onFrame(frameAt(timestamp), walked)) {
                when (command) {
                    CoachCommand.Capture -> captures++
                    is CoachCommand.SetZoom -> zooms++
                    CoachCommand.ClearGuidance,
                    CoachCommand.HapticTick,
                    is CoachCommand.Instruction,
                    is CoachCommand.ShowTarget -> Unit
                }
            }
            if (controller.mode == CoachMode.ARMED) armedFrames++
        }

        assertTrue("the coach must reach ARMED once the frame is centred", armedFrames >= 1)
        assertEquals("the frame must be realised by exactly one zoom", 1, zooms)
        assertEquals("the shot must be taken once and only once", 1, captures)
        assertEquals("and the machine must be in CAPTURING afterwards", CoachMode.CAPTURING, controller.mode)
    }

    // ---- 5. no impossible target, ever ----------------------------------------------------

    /**
     * No scene in the battery yields a frame its subject is not in, and a subject that is not
     * in the frame at all yields no frame.
     *
     * WHAT IT PROVES NOW: the invariant is that every offered crop is a crop of the preview with
     * the subject's CENTRE inside it - not that it swallows the subject whole. That distinction is
     * the whole redesign: a subject that fills or overhangs the frame is framed as a sub-region of
     * itself, which no containment rule could ever allow.
     *
     * WHY THE OLD PREMISE WAS WRONG: it required every candidate to contain the subject entirely,
     * which is false for the largest subjects in the battery - the ones the product most wants to
     * frame. Those scenes used to pass only because the generator grew crops until they swallowed
     * the subject, which is what produced a frame the subject overflowed and a caption telling the
     * user to step back.
     *
     * The battery is the field of shapes a phone camera actually produces: a subject that fills the
     * frame, one clipped by two edges, one that overhangs the edges, one hugging a corner, and the
     * same scene in portrait and landscape buffers - because the generator's aspect arithmetic
     * differs between them and the invariant must not.
     */
    @Test
    fun aFrameIsNeverOfferedThatTheSubjectIsNotIn() {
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
                    "$name on $aspect: the winner ${frame.winnerCrop} does not hold " +
                        "$reachable",
                    FrameScorer.containsPoint(frame.winnerCrop, reachable.cx, reachable.cy),
                )
                assertTrue(
                    "$name on $aspect: the winner must be a crop of the preview",
                    frame.winnerCrop.isValid(),
                )
                for (candidate in frame.candidates) {
                    assertTrue(
                        "$name on $aspect: candidate ${candidate.crop} does not hold " +
                            "$reachable",
                        FrameScorer.containsPoint(candidate.crop, reachable.cx, reachable.cy),
                    )
                }
            }
        }
    }

    /**
     * A subject that is not in the frame at all produces no frame, rather than one the subject
     * could never reach.
     *
     * This is the one case the invariant cannot repair by sliding: there is nothing visible to
     * slide to. "No scoreable scene" is the honest answer, and it is the answer the presenter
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

        /**
         * The verbs that move the phone, which are the only advice the product gives.
         *
         * WHY a named set: the tests that check a scene stays coachable used to look for
         * `STEP_BACK` or `STEP_CLOSER`. Those are unreachable now, so "the coach is still
         * helping" has to be asserted on the verbs that remain.
         */
        val WALK_VERBS: Set<GuidanceVerb> = setOf(
            GuidanceVerb.MOVE_LEFT,
            GuidanceVerb.MOVE_RIGHT,
            GuidanceVerb.MOVE_UP,
            GuidanceVerb.MOVE_DOWN,
            GuidanceVerb.HOLD_STILL,
            GuidanceVerb.ALIGNED,
        )

        /**
         * The distance and lens verbs, which nothing may emit any more.
         *
         * The enum cases stay so an exhaustive `when` still compiles; the user can be against a
         * wall or on a cliff edge, so the app does not ask them to move.
         */
        val DISTANCE_VERBS: Set<GuidanceVerb> = setOf(
            GuidanceVerb.ZOOM_IN,
            GuidanceVerb.ZOOM_OUT,
            GuidanceVerb.STEP_CLOSER,
            GuidanceVerb.STEP_BACK,
        )

        /** One preview frame at 30 fps, as the recorded session delivered them. */
        const val FRAME_MS = 33L

        /** Long enough to see a verb change, a latch and a dwell - about two seconds. */
        const val FRAMES_TO_OBSERVE = 60

        /** Frames spent coaching an off-centre frame before the user pans to it. */
        const val CLIPPED_FRAMES = 30

        /** Frames the centred frame is given to settle, arm, be realised and fire. */
        const val WALKED_FRAMES = 90
    }
}
