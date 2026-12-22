package app.sightline.coach

import app.sightline.coach.detect.DetectRect
import app.sightline.coach.guidance.GuidanceFrame
import app.sightline.coach.guidance.GuidanceSolver
import app.sightline.coach.guidance.GuidanceVerb
import app.sightline.coach.guidance.NormRect
import app.sightline.coach.score.FrameScorer
import app.sightline.coach.score.NormRect as ScoreNormRect
import app.sightline.coach.score.SceneFeatures
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.max

/**
 * The framing loop as the product owner describes it: the app finds the aesthetic frame inside
 * the live view, the user walks it to the centre of the viewfinder, and the app zooms into that
 * frame and takes exactly one photo.
 *
 * The file is named for the change it was written against — a build that recommended a
 * half-screen crop and asked the user to fill it — but the rule it now pins is the opposite one:
 * **the frame's size and position are OUTPUTS of the analysis**, never a constant, and never a
 * crop the user has to change their distance to satisfy.
 *
 * ## The three rules proved here
 *
 * 1. **The frame is a crop of what is on screen.** Whatever region the scorer judges aesthetic
 *    is what is drawn, at whatever size that region is. Two different scenes therefore produce
 *    two different frame sizes, and no frame ever leaves the preview.
 * 2. **ALIGNED means the frame's centre is the viewfinder's centre**, within
 *    [GuidanceSolver.POSITION_TOLERANCE]. Not "the subject fills the frame" and not "the subject
 *    is inside the frame" — a frame sitting a fifth of a preview off centre is not aligned,
 *    however well it is composed.
 * 3. **On alignment the app realises the frame optically and fires once.** One
 *    [CoachCommand.SetZoom] at `1 / max(width, height)` — the magnification at which the
 *    viewfinder shows exactly the frame — and exactly one [CoachCommand.Capture].
 *
 * ## The instruction this vocabulary does not have
 *
 * [GuidanceVerb.STEP_BACK] is never emitted, for any scene. The user is often against a wall, on
 * a cliff edge or in a small room exactly when the app would otherwise say "step back", and a
 * subject too large for a good frame is framed as a sub-region of itself (a face, a pair of
 * hands, an upper body) instead. [stepBackIsNeverEmitted] is the proof, and it covers the three
 * scenes that used to provoke it: a subject filling the viewfinder, a subject clipped by a frame
 * edge, and the last device session's subject.
 */
class SmallFrameTest {

    // ---------------------------------------------------------------- fixtures

    /** A scene as the controller measures one: a subject box and nothing else. */
    private fun sceneOf(
        subject: ScoreNormRect,
        frameAspect: Float = FRAME_ASPECT
    ): SceneFeatures = SceneFeatures(
        subjectBounds = subject,
        saliencyCentroid = null,
        horizonDegrees = 0f,
        clippedHighlights = 0f,
        clippedShadows = 0f,
        faceBounds = emptyList(),
        frameAspect = frameAspect,
    )

    /** The subject the detector reported on the last device session, on the frame it reported it. */
    private fun tracedSubject(): DetectRect = DetectRect(0.000f, 0.380f, 0.483f, 1.000f)

    /** The same rect in the scorer's coordinate space. */
    private fun asScoreRect(rect: DetectRect): ScoreNormRect =
        ScoreNormRect(rect.left, rect.top, rect.right, rect.bottom)

    /** The same rect in the guidance solver's coordinate space. */
    private fun asGuidanceRect(rect: DetectRect): NormRect =
        NormRect(rect.left, rect.top, rect.right, rect.bottom)

    /** [subject] translated by ([dx], [dy]) - i.e. the same subject after the user panned. */
    private fun panned(subject: DetectRect, dx: Float, dy: Float): DetectRect = DetectRect(
        left = subject.left + dx,
        top = subject.top + dy,
        right = subject.right + dx,
        bottom = subject.bottom + dy,
    )

    /** A back lens with a real zoom range, like the recorded device's 1..10. */
    private fun lens(): CoachConfig = CoachConfig.forBoundLens(
        canZoom = true,
        zoomRange = 1f..10f,
        isFrontFacing = false,
        viewAspect = 3f / 4f,
    )

    /** The frame the scorer picks for [subject], in frame space, or null when it refuses. */
    private fun frameFor(subject: DetectRect): ScoreNormRect? =
        FrameScorer.best(sceneOf(asScoreRect(subject)))?.winnerCrop

    /** Everything one walk of the frame to the centre produced, in the order it happened. */
    private class Walk(
        val armedFrames: Int,
        val zooms: List<CoachCommand.SetZoom>,
        val captures: Int,
        val haptics: Int,
        val verbs: List<GuidanceVerb>,
        val captions: List<String>,
        val mode: CoachMode,
        val target: DetectRect,
    )

    /**
     * Scans [subject], then walks the phone so that the recommended frame comes to the centre of
     * the viewfinder, and reports everything the coach asked for on the way.
     *
     * The walk is computed from the frame the scan committed, which is the whole point: the
     * distance to travel is `viewfinder centre - frame centre`, so the user's move is the one the
     * frame's own position implies, not one the test hardcodes.
     *
     * @param subject the detection the scan sees, and the anchor the frame is measured from.
     * @param settleFrames frames held at the starting position before the walk begins.
     * @param walkFrames frames spent panning; the pan is interpolated so the tracker follows it
     *   the way it follows a real hand.
     * @param holdFrames frames held at the centred position afterwards.
     */
    private fun walkFrameToCentre(
        subject: DetectRect,
        settleFrames: Int = 3,
        walkFrames: Int = 24,
        holdFrames: Int = 40,
        config: CoachConfig = lens(),
    ): Walk {
        val controller = CoachController(config)
        controller.onFrame(frameAt(0L), subject)
        assertNotNull("the scene must produce a frame", controller.scan())
        val target = requireNotNull(controller.snapshot().targetFrame) {
            "a successful scan must commit a frame in frame space"
        }

        // The frame has to travel to the middle; because the frame rides the scene, the scene
        // has to travel by exactly the same amount.
        val dx = GuidanceSolver.CENTRE - target.cx
        val dy = GuidanceSolver.CENTRE - target.cy

        val zooms = ArrayList<CoachCommand.SetZoom>()
        val verbs = ArrayList<GuidanceVerb>()
        val captions = ArrayList<String>()
        var captures = 0
        var haptics = 0
        var armedFrames = 0
        var timestamp = 0L

        val total = settleFrames + walkFrames + holdFrames
        for (index in 0 until total) {
            timestamp += FRAME_MS
            val travelled = when {
                index < settleFrames -> 0f
                index >= settleFrames + walkFrames -> 1f
                else -> (index - settleFrames + 1).toFloat() / walkFrames.toFloat()
            }
            val seen = panned(subject, dx * travelled, dy * travelled)
            val batch = controller.onFrame(frameAt(timestamp), seen)
            if (controller.mode == CoachMode.ARMED) armedFrames++
            for (command in batch) {
                when (command) {
                    is CoachCommand.SetZoom -> zooms.add(command)
                    is CoachCommand.Instruction -> {
                        verbs.add(command.verb)
                        captions.add(command.text)
                    }
                    CoachCommand.Capture -> captures++
                    CoachCommand.HapticTick -> haptics++
                    CoachCommand.ClearGuidance -> Unit
                    is CoachCommand.ShowTarget -> Unit
                }
            }
        }

        return Walk(
            armedFrames = armedFrames,
            zooms = zooms,
            captures = captures,
            haptics = haptics,
            verbs = verbs,
            captions = captions,
            mode = controller.mode,
            target = target,
        )
    }

    // ------------------------------------------------ 1. size is an output, not a constant

    /**
     * Two different scenes produce two different frame sizes, and neither is a constant.
     *
     * WHY this is the test for "size comes from the analysis": the shipped build drew a bracket
     * derived from a fixed crop rule, which is why it was always roughly the same enormous shape.
     * If a size constant ever creeps back in — a band, a fixed fraction, a minimum — these two
     * scenes stop disagreeing and this fails.
     */
    @Test
    fun frameSizeAndPositionAreOutputsOfTheAnalysis() {
        val wide = requireNotNull(frameFor(DetectRect(0.05f, 0.34f, 0.25f, 0.66f))) {
            "a subject hugging the left edge is still a scoreable scene"
        }
        val tall = requireNotNull(frameFor(DetectRect(0.20f, 0.30f, 0.44f, 0.56f))) {
            "a subject in the middle of the frame is a scoreable scene"
        }
        val traced = requireNotNull(frameFor(tracedSubject())) {
            "the last device session's subject is a scoreable scene"
        }

        val areas = listOf(wide.area, tall.area, traced.area)
        for ((index, area) in areas.withIndex()) {
            assertTrue("scene $index must produce a frame with real area, was $area", area > 0f)
            assertTrue(
                "scene $index must not propose the whole preview: $area",
                area < 1f - AREA_EPSILON,
            )
        }
        assertTrue(
            "an edge-hugging subject and a central one must not be given the same frame: " +
                "${wide.area} vs ${tall.area}",
            abs(wide.area - tall.area) > AREA_EPSILON,
        )
        assertTrue(
            "the device session's frame must not be the same size as either test scene: " +
                "${traced.area}",
            abs(traced.area - wide.area) > AREA_EPSILON &&
                abs(traced.area - tall.area) > AREA_EPSILON,
        )
        assertTrue(
            "the two frames must also sit in different places: ${wide.cx} vs ${tall.cx}",
            abs(wide.cx - tall.cx) > POSITION_EPSILON,
        )

        // The same subject in the same place, seen through a portrait buffer instead of a
        // landscape one: the aesthetic region is a different shape, so the frame is a
        // different size. Nothing but the analysis decides it.
        val subject = asScoreRect(DetectRect(0.20f, 0.30f, 0.44f, 0.56f))
        val landscape = requireNotNull(FrameScorer.best(sceneOf(subject, LANDSCAPE_ASPECT))) {
            "the landscape scene must produce a frame"
        }.winnerCrop
        val portrait = requireNotNull(FrameScorer.best(sceneOf(subject, PORTRAIT_ASPECT))) {
            "the portrait scene must produce a frame"
        }.winnerCrop
        assertTrue(
            "the same scene at two aesthetic regions must give two frame sizes: " +
                "${landscape.area} vs ${portrait.area}",
            abs(landscape.area - portrait.area) > AREA_EPSILON,
        )
    }

    /**
     * Every frame the scorer offers is a crop of what is on screen right now.
     *
     * WHY: a frame that leaves the preview, or that is the whole preview, cannot be walked to the
     * centre and cannot be realised by a zoom - and a frame that would need the user to change
     * their distance is not a frame this product may ever propose.
     */
    @Test
    fun theRecommendedFrameIsAlwaysACropOfTheCurrentView() {
        val subjects = listOf(
            "the traced subject" to tracedSubject(),
            "a subject filling the viewfinder" to DetectRect(0f, 0f, 1f, 1f),
            "a subject clipped by two edges" to DetectRect(0f, 0.30f, 0.55f, 1f),
            "a small subject dead centre" to DetectRect(0.42f, 0.42f, 0.58f, 0.62f),
            "a subject hugging a corner" to DetectRect(0.62f, 0.55f, 0.98f, 0.95f),
        )
        for ((name, subject) in subjects) {
            val frame = requireNotNull(frameFor(subject)) { "$name must produce a frame" }
            assertTrue(
                "$name: the frame $frame escapes the preview",
                frame.left >= -ScoreNormRect.EDGE_TOLERANCE &&
                    frame.top >= -ScoreNormRect.EDGE_TOLERANCE &&
                    frame.right <= 1f + ScoreNormRect.EDGE_TOLERANCE &&
                    frame.bottom <= 1f + ScoreNormRect.EDGE_TOLERANCE,
            )
            assertTrue(
                "$name: the frame $frame is not over the subject $subject at all",
                FrameScorer.containsPoint(frame, subject.cx, subject.cy),
            )
        }
    }

    /**
     * A subject larger than any good frame is framed as a sub-region of itself.
     *
     * WHY: this is the scene the old build answered with "step back". The correct answer is to
     * frame the part of the subject worth photographing - the face, the hands, the upper body -
     * which is a sub-region of the subject that is already inside the preview, and needs nothing
     * from the user but a pan.
     */
    @Test
    fun aSubjectLargerThanAnyGoodFrameIsFramedAsASubRegionOfIt() {
        val wholeView = DetectRect(0f, 0f, 1f, 1f)
        val frame = requireNotNull(frameFor(wholeView)) {
            "a subject filling the viewfinder is the scene this rule exists for"
        }

        assertTrue(
            "the frame must be smaller than the subject in at least one axis: $frame",
            frame.width < wholeView.width - SIZE_EPSILON ||
                frame.height < wholeView.height - SIZE_EPSILON,
        )
        assertTrue(
            "the frame must lie inside the subject it is cut from: $frame",
            frame.left >= wholeView.left - ScoreNormRect.EDGE_TOLERANCE &&
                frame.top >= wholeView.top - ScoreNormRect.EDGE_TOLERANCE &&
                frame.right <= wholeView.right + ScoreNormRect.EDGE_TOLERANCE &&
                frame.bottom <= wholeView.bottom + ScoreNormRect.EDGE_TOLERANCE,
        )
        assertTrue(
            "the frame must be a crop of the live view, not a box around it: $frame",
            frame.area < 1f - AREA_EPSILON,
        )
        assertEquals(
            "a frame this large is realised by zooming IN, never by moving away",
            true,
            GuidanceSolver.realisingZoomRatio(
                NormRect(frame.left, frame.top, frame.right, frame.bottom)
            ) >= 1f,
        )
    }

    // ------------------------------------------------ 2. the vocabulary has no "step back"

    /**
     * "Step back" is never said, on any of the three scenes that used to provoke it.
     *
     * WHY this is a hard rule and not a preference: the instruction is impossible exactly when it
     * is given - against a wall, on a cliff edge, in a small room, in a crowd. An app that tells
     * the user to do something they cannot do is broken, and the fix is not better advice but a
     * frame that fits the view they are standing in. Both layers are checked: the solver's verbs
     * and the controller's captions.
     */
    @Test
    fun stepBackIsNeverEmitted() {
        val scenes = listOf(
            "the last device session's subject" to tracedSubject(),
            "a subject filling the viewfinder" to DetectRect(0f, 0f, 1f, 1f),
            "a subject clipped by the bottom edge" to DetectRect(0.10f, 0.50f, 0.60f, 1f),
            "a subject clipped by the left edge" to DetectRect(0f, 0.20f, 0.40f, 0.90f),
        )

        for ((name, subject) in scenes) {
            val frame = requireNotNull(frameFor(subject)) { "$name must produce a frame" }
            var clockMs = 0L
            val solver = GuidanceSolver(zoomAvailable = true, clock = { clockMs })
            var timestamp = 0L
            repeat(SOLVER_FRAMES) {
                timestamp += FRAME_MS
                clockMs = timestamp
                val state = solver.next(
                    GuidanceFrame(
                        subject = asGuidanceRect(subject),
                        target = asGuidanceRect(
                            DetectRect(frame.left, frame.top, frame.right, frame.bottom)
                        ),
                        rollDegrees = 0f,
                        clippedHighlights = 0f,
                        clippedShadows = 0f,
                        timestampMs = timestamp,
                    )
                )
                assertFalse(
                    "$name: the solver asked the user to step back",
                    state.verb == GuidanceVerb.STEP_BACK,
                )
                assertFalse(
                    "$name: the solver asked the user to step closer, which is the same " +
                        "impossible request in the other direction",
                    state.verb == GuidanceVerb.STEP_CLOSER,
                )
            }

            val walk = walkFrameToCentre(subject)
            assertFalse(
                "$name: a caption told the user to move away from the subject: ${walk.captions}",
                walk.captions.any { it.contains(STEP_BACK_WORD, ignoreCase = true) },
            )
            assertFalse(
                "$name: the walked loop emitted STEP_BACK",
                walk.verbs.contains(GuidanceVerb.STEP_BACK),
            )
        }
    }

    // ------------------------------------------------ 3. centred means centred

    /**
     * A frame that is not centred is not ALIGNED, however good the composition inside it is.
     *
     * WHY: the zoom that realises the frame happens around the viewfinder's centre, so a frame a
     * fifth of a preview off centre would be realised off centre - the photograph would not be
     * the frame that was recommended. The solver must keep asking for the pan until the frame
     * arrives, and must then stop asking.
     */
    @Test
    fun aFrameOffCentreIsNotAligned() {
        // A clock that advances one preview frame per reading: the solver's 250 ms persistence
        // gate is a difference of two readings, so a frozen clock would hold the first
        // correction forever and the test would prove nothing about the frame's position.
        var clockMs = 0L
        val solver = GuidanceSolver(zoomAvailable = true, clock = { clockMs })
        val subject = DetectRect(0.20f, 0.30f, 0.44f, 0.56f)
        val frame = requireNotNull(frameFor(subject)) { "the scene must produce a frame" }
        val target = asGuidanceRect(DetectRect(frame.left, frame.top, frame.right, frame.bottom))

        // The frame is chosen well away from the centre; the subject has not moved yet, so the
        // frame is where it was chosen.
        val offsetX = GuidanceSolver.CENTRE - frame.cx
        val offsetY = GuidanceSolver.CENTRE - frame.cy
        assertTrue(
            "the fixture must start with the frame off centre, was ${frame.cx},${frame.cy}",
            abs(offsetX) > GuidanceSolver.POSITION_TOLERANCE,
        )

        var timestamp = 0L
        repeat(OFF_CENTRE_FRAMES) {
            timestamp += FRAME_MS
            clockMs = timestamp
            val state = solver.next(
                GuidanceFrame(
                    subject = asGuidanceRect(subject),
                    target = target,
                    rollDegrees = 0f,
                    clippedHighlights = 0f,
                    clippedShadows = 0f,
                    timestampMs = timestamp,
                )
            )
            assertFalse(
                "an off-centre frame must never be called aligned",
                state.isAligned,
            )
            assertEquals(
                "the frame is left of the centre, so the scene must travel right",
                GuidanceVerb.MOVE_RIGHT,
                state.verb,
            )
            assertTrue(
                "the frame is left of the centre, so deltaCx must be positive",
                state.deltaCx > 0f,
            )
        }

        // Now the user does as they were told: the scene travels right by exactly the offset,
        // which brings the frame's centre onto the viewfinder's centre.
        var aligned = false
        repeat(OFF_CENTRE_FRAMES) {
            timestamp += FRAME_MS
            clockMs = timestamp
            val state = solver.next(
                GuidanceFrame(
                    subject = asGuidanceRect(panned(subject, offsetX, offsetY)),
                    target = target,
                    rollDegrees = 0f,
                    clippedHighlights = 0f,
                    clippedShadows = 0f,
                    timestampMs = timestamp,
                )
            )
            if (state.isAligned) aligned = true
        }
        assertTrue("a centred frame must be aligned", aligned)
    }

    // ------------------------------------------------ 4. the loop closes

    /**
     * The end-to-end proof on a realistic scene: walk the frame to the centre, and the coach
     * arms, realises the frame optically, and takes exactly one photo.
     *
     * WHY exactly one zoom and exactly one capture: the zoom is how the photograph becomes the
     * frame, so it has to happen; and [CoachCommand.Capture] is the only command with a side
     * effect the user cannot undo, so a second one is a second photo in the gallery. The order is
     * asserted too - a capture before the zoom would photograph the frame un-realised.
     */
    @Test
    fun walkingTheFrameToTheCentreArmsZoomsOnceAndCapturesOnce() {
        val subject = DetectRect(0.20f, 0.30f, 0.44f, 0.56f)
        val walk = walkFrameToCentre(subject)

        assertTrue(
            "the frame must have been off centre to begin with, was ${walk.target.cx}",
            abs(GuidanceSolver.CENTRE - walk.target.cx) > GuidanceSolver.POSITION_TOLERANCE ||
                abs(GuidanceSolver.CENTRE - walk.target.cy) > GuidanceSolver.POSITION_TOLERANCE,
        )
        assertTrue("walking the frame to the centre must arm the shutter", walk.armedFrames >= 1)
        assertEquals("exactly one photo", 1, walk.captures)
        assertEquals("and the machine must be capturing afterwards", CoachMode.CAPTURING, walk.mode)
        assertEquals("the lock is announced once", 1, walk.haptics)
        assertEquals("the frame is realised with exactly one lens move", 1, walk.zooms.size)

        val expected = GuidanceSolver.realisingZoomRatio(
            NormRect(
                walk.target.left,
                walk.target.top,
                walk.target.right,
                walk.target.bottom,
            )
        )
        assertEquals(
            "the zoom must be the magnification that makes the photo BE the frame",
            expected.toDouble(),
            walk.zooms[0].ratio.toDouble(),
            ZOOM_TOLERANCE.toDouble(),
        )
        assertTrue(
            "the zoom must be at least 1x: realising a crop only ever magnifies",
            walk.zooms[0].ratio >= 1f,
        )
    }

    /**
     * The same proof on the last device session's own scene, which is the one that produced zero
     * ARMED frames and zero auto-captures in 92 seconds.
     *
     * WHY this scene specifically: it is the subject that was clipped by the bottom and left
     * frame edges and 1.38x wider than the box it was told to fit into. Under the old rules no
     * phone movement could satisfy it; under these, the frame is a crop of the view that contains
     * the subject's centre, and the only thing left to do is pan it to the middle.
     */
    @Test
    fun theLastDeviceSceneCanReachArmedAndFireOneCapture() {
        val walk = walkFrameToCentre(tracedSubject())

        assertTrue(
            "the recorded session's scene must reach ARMED, saw ${walk.armedFrames} armed frames",
            walk.armedFrames >= 1,
        )
        assertEquals("and take exactly one photo", 1, walk.captures)
        assertEquals(CoachMode.CAPTURING, walk.mode)
        assertEquals("realised with one lens move", 1, walk.zooms.size)
        assertTrue(
            "the realised frame must be a zoom in, not a retreat: ${walk.zooms[0].ratio}",
            walk.zooms[0].ratio >= 1f,
        )
        assertTrue(
            "no caption may ask the user to move away: ${walk.captions}",
            walk.captions.none { it.contains(STEP_BACK_WORD, ignoreCase = true) },
        )
    }

    /**
     * The lens is asked once, and a lens that answers with the ratio it is already at is never
     * asked again.
     *
     * WHY: the ratio to realise a frame is a property of the target, so there is exactly one
     * right answer per shot. Re-deriving it every aligned frame is how the recorded session
     * climbed to 10x - four commands in three seconds for a picture that was never taken.
     */
    @Test
    fun theRealisingZoomIsIssuedOnceEvenWhenTheLensRefuses() {
        val controller = CoachController(lens())
        val subject = DetectRect(0.20f, 0.30f, 0.44f, 0.56f)
        controller.onFrame(frameAt(0L), subject)
        assertNotNull(controller.scan())
        val target = requireNotNull(controller.snapshot().targetFrame)
        val dx = GuidanceSolver.CENTRE - target.cx
        val dy = GuidanceSolver.CENTRE - target.cy

        var zooms = 0
        var captures = 0
        var timestamp = 0L
        repeat(WALK_FRAMES) { index ->
            timestamp += FRAME_MS
            val travelled = minOf(1f, index.toFloat() / WALK_RAMP.toFloat())
            val batch = controller.onFrame(
                frameAt(timestamp),
                panned(subject, dx * travelled, dy * travelled),
            )
            for (command in batch) {
                when (command) {
                    is CoachCommand.SetZoom -> {
                        zooms++
                        // The lens refuses every request: it stays where it is.
                        controller.onZoomApplied(1f)
                    }
                    CoachCommand.Capture -> captures++
                    CoachCommand.ClearGuidance,
                    CoachCommand.HapticTick,
                    is CoachCommand.Instruction,
                    is CoachCommand.ShowTarget -> Unit
                }
            }
        }

        assertTrue("the walk must reach the shutter", captures == 1)
        assertEquals("a refused zoom must not be re-asked", 1, zooms)
    }

    /**
     * A lens that magnifies the picture must not cancel the shot it was asked to take.
     *
     * WHY this is the hardest part of the loop: the zoom exists to realise the frame, and
     * magnifying about the viewfinder's centre moves everything that is not exactly at that
     * centre - including the subject the frame's position is inferred from. So the frame
     * appears to drift the instant the lens obeys, and a controller that re-read its own
     * alignment verdict frame by frame would abandon the shot it had just decided on. This
     * test drives a lens that really magnifies (each frame's subject box is scaled about the
     * centre by the ratio the lens was given) and asserts the photo still happens, exactly
     * once, after the zoom.
     */
    @Test
    fun aLensRealisingTheFrameDoesNotCancelTheShotItWasAskedToTake() {
        val controller = CoachController(lens())
        val subject = DetectRect(0.20f, 0.30f, 0.44f, 0.56f)
        controller.onFrame(frameAt(0L), subject)
        assertNotNull(controller.scan())
        val target = requireNotNull(controller.snapshot().targetFrame)
        val dx = GuidanceSolver.CENTRE - target.cx
        val dy = GuidanceSolver.CENTRE - target.cy

        var lensRatio = 1f
        var zooms = 0
        var captures = 0
        var zoomFrame = -1
        var captureFrame = -1
        var timestamp = 0L
        repeat(WALK_FRAMES) { index ->
            timestamp += FRAME_MS
            val travelled = minOf(1f, index.toFloat() / WALK_RAMP.toFloat())
            // The user's pan, then the lens: the box the detector sees is the panned subject
            // magnified about the viewfinder's centre by whatever ratio the lens is at.
            val panned = panned(subject, dx * travelled, dy * travelled)
            val seen = magnified(panned, lensRatio)
            for (command in controller.onFrame(frameAt(timestamp), seen)) {
                when (command) {
                    is CoachCommand.SetZoom -> {
                        zooms++
                        zoomFrame = index
                        lensRatio = command.ratio
                        controller.onZoomApplied(command.ratio)
                    }
                    CoachCommand.Capture -> {
                        captures++
                        captureFrame = index
                    }
                    CoachCommand.ClearGuidance,
                    CoachCommand.HapticTick,
                    is CoachCommand.Instruction,
                    is CoachCommand.ShowTarget -> Unit
                }
            }
        }

        assertEquals("the frame must be realised with exactly one lens move", 1, zooms)
        assertEquals("and the shot must still be taken, exactly once", 1, captures)
        assertTrue(
            "the capture must follow the zoom, not precede it: zoom at $zoomFrame, " +
                "capture at $captureFrame",
            captureFrame > zoomFrame,
        )
        assertEquals(CoachMode.CAPTURING, controller.mode)
    }

    /**
     * A frame that reads as off-centre immediately after the zoom must not cancel the shot.
     *
     * WHY: the zoom moves the picture, so the very next measurement describes a scene that is
     * being transformed - and the frame's position is inferred from the subject, so it moves
     * with it. Re-reading the alignment verdict frame by frame while the lens is in motion
     * would abandon the shot at the moment the app committed to it. The decision made on the
     * aligned frame stands for the settle window; only after that does the honest reading
     * return, and by then the shutter has fired.
     */
    @Test
    fun aMisalignedFrameRightAfterTheZoomDoesNotCancelTheShot() {
        val controller = CoachController(lens())
        val subject = DetectRect(0.20f, 0.30f, 0.44f, 0.56f)
        controller.onFrame(frameAt(0L), subject)
        assertNotNull(controller.scan())
        val target = requireNotNull(controller.snapshot().targetFrame)
        val dx = GuidanceSolver.CENTRE - target.cx
        val dy = GuidanceSolver.CENTRE - target.cy

        var zoomed = false
        var captures = 0
        var timestamp = 0L
        repeat(WALK_FRAMES) { index ->
            timestamp += FRAME_MS
            val travelled = minOf(1f, index.toFloat() / WALK_RAMP.toFloat())
            val centred = panned(subject, dx * travelled, dy * travelled)
            // Once the lens has been asked for a ratio, the measurement it produces is a
            // scene in motion: model that as the excursion a real magnification causes.
            val seen = if (zoomed) panned(centred, LENS_EXCURSION, 0f) else centred
            for (command in controller.onFrame(frameAt(timestamp), seen)) {
                when (command) {
                    is CoachCommand.SetZoom -> {
                        zoomed = true
                        controller.onZoomApplied(command.ratio)
                    }
                    CoachCommand.Capture -> captures++
                    CoachCommand.ClearGuidance,
                    CoachCommand.HapticTick,
                    is CoachCommand.Instruction,
                    is CoachCommand.ShowTarget -> Unit
                }
            }
        }

        assertTrue("the walk must reach the zoom", zoomed)
        assertEquals("the decided shot must still be taken exactly once", 1, captures)
    }

    /** [subject] as a lens at [ratio] shows it: scaled about the viewfinder's centre. */
    private fun magnified(subject: DetectRect, ratio: Float): DetectRect {
        val centreX = GuidanceSolver.CENTRE
        val centreY = GuidanceSolver.CENTRE
        return DetectRect(
            left = centreX + (subject.left - centreX) * ratio,
            top = centreY + (subject.top - centreY) * ratio,
            right = centreX + (subject.right - centreX) * ratio,
            bottom = centreY + (subject.bottom - centreY) * ratio,
        )
    }

    // ---------------------------------------------------------------- constants

    private companion object {
        /** The analysis buffer's aspect on the recorded device: 960x720, i.e. 4:3. */
        const val FRAME_ASPECT = 64f / 48f

        /** The same buffer rotated to a portrait 3:4 buffer. */
        const val PORTRAIT_ASPECT = 48f / 64f

        /** A 4:3 landscape buffer, named so the comparison above reads as a pair. */
        const val LANDSCAPE_ASPECT = 64f / 48f

        /** One preview frame at 30 fps, as the recorded session delivered them. */
        const val FRAME_MS = 33L

        /** Long enough for the solver to hold a verb and for the tracker to settle. */
        const val SOLVER_FRAMES = 30

        /** Long enough to show that an off-centre frame never arms. */
        const val OFF_CENTRE_FRAMES = 30

        /** Frames the zoom test allows for the walk plus the dwell. */
        const val WALK_FRAMES = 80

        /** Frames over which the zoom test's pan completes. */
        const val WALK_RAMP = 30

        /** The word no caption may contain. */
        const val STEP_BACK_WORD = "step back"

        /** Two frame areas closer than this are the same size. */
        const val AREA_EPSILON = 1e-3f

        /** Two frame centres closer than this are in the same place. */
        const val POSITION_EPSILON = 1e-2f

        /** Two extents closer than this are the same extent. */
        const val SIZE_EPSILON = 1e-3f

        /** Lens ratios closer than this are the same ratio. */
        const val ZOOM_TOLERANCE = 1e-3f

        /**
         * How far the measurement can wander once the lens starts moving.
         *
         * A magnification moves everything that is not exactly at the viewfinder's centre, and
         * the frame's position is inferred from the subject, so a subject a fifth of a frame
         * off centre can read a quarter of a frame away from where the app just decided it
         * was. Three tenths of a preview is well outside the solver's 7% dead band, which is
         * what makes the settle window's job visible: without it the shot is cancelled by the
         * lens it was decided with.
         */
        const val LENS_EXCURSION = 0.30f
    }
}
