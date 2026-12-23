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
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The framing coach, replayed from a real 92-second session on a vivo I2203
 * (Android 14, app 0.9.4, 960x720 analysis buffers, sensor orientation 90, a
 * back lens whose `maxZoomRatio` is 10).
 *
 * Two failures in that trace, and this file is both the reproduction and the
 * regression net for them.
 *
 * ## BUG A: the zoom ran to the lens maximum and then gave up
 *
 * ```
 * + 24.156s  scan.produced        rect=0.31,0.00,0.66,0.84 mode=WATCHING
 * + 24.392s  instruction.changed   text=Zooming in verb=ZOOM_IN
 * + 24.392s  command.set-zoom      ratio=2.00
 * + 25.425s  command.set-zoom      ratio=4.00
 * + 26.373s  command.set-zoom      ratio=8.00
 * + 27.312s  command.set-zoom      ratio=10.00
 * + 28.233s  command.clear-guidance
 * + 28.233s  mode.changed          GUIDING->WATCHING
 * ```
 *
 * The subject was `(0.000, 0.380)-(0.483, 1.000)` against that target:
 * 48% of the frame wide against a 35%-wide target, 62% tall against 84%. The
 * solver compared `target.height / subject.height` alone and got 1.35, i.e.
 * "zoom in", on a subject that was already wider than the box it was being
 * compared with - and because the box's bottom is the frame edge rather than the
 * subject, zooming could never change that height. Every rate-limit window asked
 * for a bigger ratio until the lens ran out of range, and then the instruction
 * was dropped with nothing said.
 *
 * ## BUG B: "no scoreable scene" on six of eight scans
 *
 * ```
 * + 20.382s  scan.failed  no scoreable scene after 3 attempts
 * + 24.156s  scan.produced  rect=0.31,0.00,0.66,0.84
 * + 30.374s  scan.failed  no scoreable scene after 3 attempts
 * ...
 * ```
 *
 * Frames were arriving normally (444 of them) and the detector had found a
 * subject on the scene the user was pointing at. The tap was nevertheless scored
 * against exactly one frame - the newest - and answered "nothing to frame" when
 * that frame's detector run happened to be empty, which the fail-soft, throttled
 * detector produces routinely between runs. A subject box that leaves the frame
 * edge, which is what a clipped subject's box is, was rejected outright as well.
 *
 * ## What changed under this file
 *
 * The product was redesigned after that session, and the diagnosis above is why.
 * Two rules the tests below were written against no longer exist:
 *
 * - **The zoom ladder is gone.** There is no "the subject is the wrong size, climb
 *   toward it" loop and therefore no rate limit, no ceiling hunt and no
 *   five-command budget spent on one shot. The frame is a crop of the live view,
 *   and the ONE zoom that realises it is issued on the edge into `ARMED` with
 *   ratio `1 / max(frame.width, frame.height)`. A lens that does not answer is
 *   simply not asked again, because the request is made once.
 * - **The frame does not have to contain the subject, and the subject does not
 *   have to fill the frame.** Every assertion that spelled out either rule is
 *   now stated on the frame's CENTRE: the frame is reached by panning, and
 *   `ARMED` means its centre is the viewfinder's centre.
 *
 * The trace itself is kept verbatim: it is the evidence for both bugs, and the
 * rects are the fixture the reachability tests are built from.
 */
class RealSessionReplayTest {

    // ---------------------------------------------------------------- bug A

    /**
     * The exact rects from the trace: the solver must not ask for a zoom on a
     * subject that already covers its target.
     *
     * BEFORE THE FIX this emitted [GuidanceVerb.ZOOM_IN] on every frame with
     * `scaleRatio = 0.84 / 0.62 = 1.3548`, which is the first command of the
     * runaway above.
     */
    @Test
    fun theTracedSceneNeverAsksForMoreZoom() {
        val solver = GuidanceSolver(zoomAvailable = true)
        var timestamp = 0L
        repeat(FRAMES_TO_OBSERVE) {
            timestamp += FRAME_MS
            val state = solver.next(
                GuidanceFrame(
                    subject = NormRect(
                        TRACED_SUBJECT_LEFT,
                        TRACED_SUBJECT_TOP,
                        TRACED_SUBJECT_RIGHT,
                        TRACED_SUBJECT_BOTTOM,
                    ),
                    target = NormRect(
                        TRACED_TARGET_LEFT,
                        TRACED_TARGET_TOP,
                        TRACED_TARGET_RIGHT,
                        TRACED_TARGET_BOTTOM,
                    ),
                    rollDegrees = 0f,
                    clippedHighlights = 0f,
                    clippedShadows = 0f,
                    timestampMs = timestamp,
                )
            )

            assertNotEquals(
                "a subject 48% of the frame wide against a 35% wide target is not too small",
                GuidanceVerb.ZOOM_IN,
                state.verb,
            )
            assertNotEquals("nor is it too large", GuidanceVerb.ZOOM_OUT, state.verb)
            assertTrue(
                "the ratio must not ask a lens for more reach, was ${state.scaleRatio}",
                state.scaleRatio <= 1.25f,
            )
            assertTrue(
                "the ratio must not ask a lens to back off either, was ${state.scaleRatio}",
                state.scaleRatio >= 0.80f,
            )
        }
    }

    /**
     * The same numbers, one level up: the controller must issue no zoom command at
     * all while the recommended frame is off the viewfinder centre.
     *
     * WHAT IT PROVES NOW: the subject being larger than its frame is not a reason to
     * move the lens. The single frame-realising zoom is fired on the edge into
     * `ARMED`, and this scene never arms - the frame sits at 0.345,0.535 and the user
     * has not panned to it - so the lens stays where it is and the coach keeps
     * saying where to pan.
     *
     * WHY THE OLD PREMISE WAS WRONG: it asserted that the committed target CONTAINS
     * the subject. Containment of the whole subject is not the rule - the frame is a
     * crop of the live view and only has to have the subject's centre in it, which is
     * what allows a subject larger than any good frame to be framed as its face or
     * its upper body.
     *
     * BUG IT WOULD CATCH: a zoom issued before the frame is centred (the recorded
     * session's first command), a size-derived zoom of any kind, and a coach that
     * abandons a subject it cannot fit.
     */
    @Test
    fun aSubjectThatCoversItsTargetIsNeverZoomedInto() {
        val controller = CoachController(boundLens(maxZoom = 10f))
        val subject = DetectRect(0.000f, 0.380f, 0.560f, 1.000f)

        controller.onFrame(frameAt(0L), subject)
        requireNotNull(controller.scan()) { "the scan must produce a target" }
        val target = requireNotNull(controller.snapshot().targetFrame) {
            "a successful scan must commit a frame-space target"
        }
        // The frame is a crop of the preview, and it is a crop the subject is IN -
        // which for a subject this large means the frame is a sub-region of it.
        assertTrue(
            "the committed frame must have the subject's centre ${subject.cx}," +
                "${subject.cy} inside it: frame ${target.left},${target.top}," +
                "${target.right},${target.bottom}",
            FrameScorer.containsPoint(
                ScoreNormRect(target.left, target.top, target.right, target.bottom),
                subject.cx,
                subject.cy,
            ),
        )

        var zooms = 0
        var instructions = 0
        var distanceInstructions = 0
        var timestamp = 0L
        repeat(FRAMES_TO_OBSERVE) {
            timestamp += FRAME_MS
            for (command in controller.onFrame(frameAt(timestamp), subject)) {
                when (command) {
                    is CoachCommand.SetZoom -> zooms++
                    is CoachCommand.Instruction -> {
                        instructions++
                        if (command.verb in DISTANCE_VERBS) distanceInstructions++
                    }
                    CoachCommand.Capture,
                    CoachCommand.ClearGuidance,
                    CoachCommand.HapticTick,
                    is CoachCommand.ShowTarget -> Unit
                }
            }
        }

        assertEquals("an off-centre frame must not move the lens", 0, zooms)
        assertEquals("and must never be answered with a distance verb", 0, distanceInstructions)
        assertTrue("guidance must stay on, not be abandoned", instructions >= 1)
        assertEquals(CoachConfig().initialZoom, controller.snapshot().zoomRatio, 0f)
    }

    /**
     * The frame is realised by exactly ONE zoom, and a lens that does not answer is
     * not asked again.
     *
     * WHAT IT PROVES NOW: the zoom is a request for a specific magnification
     * (`1 / max(w, h)` of the frame), made once, on the edge into `ARMED`. The lens
     * here grants every ratio it is asked for while the measured subject does not
     * change at all - which is what a subject clipped by two frame edges looks like -
     * and the correct response is silence: there is nothing left to ask for. The shot
     * still lands, because the shutter no longer waits on the lens.
     *
     * WHY THE OLD PREMISE WAS WRONG: this used to assert that the scene "starts by
     * wanting a zoom" and then stops being asked after a budget of five, with
     * `STEP_CLOSER` as the fallback advice. That whole ladder is gone - there is no
     * per-frame size error to chase and no walking verb to fall back to - so the
     * assertions are replaced by the contract that made the ladder unnecessary.
     *
     * BUG IT WOULD CATCH: a second zoom request for the same shot (the recorded
     * session issued four and then gave up), and a shutter that waits for the lens to
     * answer before it fires - which is exactly what left the selfie lens unable to
     * take a photo at all.
     */
    @Test
    fun aZoomThatDoesNotChangeTheMeasurementIsNotReissued() {
        val controller = CoachController(boundLens(maxZoom = 100f))
        val subject = DetectRect(0.200f, 0.300f, 0.440f, 0.560f)

        controller.onFrame(frameAt(0L), subject)
        requireNotNull(controller.scan()) { "the scan must produce a target" }
        val target = requireNotNull(controller.snapshot().targetFrame) {
            "a successful scan must commit a frame-space target"
        }
        // The scan's own scene is the anchor the frame is measured from.
        controller.anchorOnScanScene(subject, 1L)
        val walked = walkedToCentre(target, subject)

        var zooms = 0
        var captures = 0
        var timestamp = 1L
        repeat(FRAMES_TO_OBSERVE * 2) {
            timestamp += FRAME_MS
            for (command in controller.onFrame(frameAt(timestamp), walked)) {
                when (command) {
                    is CoachCommand.SetZoom -> {
                        zooms++
                        // The lens grants exactly what it was asked for, and the
                        // measurement does not move: the subject is pinned to two
                        // frame edges.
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

        assertEquals("the frame must be realised by exactly one zoom", 1, zooms)
        assertEquals("and the shot must still be taken exactly once", 1, captures)
    }

    /**
     * The lens budget: one lens move per shot, however long the user stays on it, and
     * a new shot gets its own.
     *
     * WHAT IT PROVES NOW: `MAX_ZOOM_COMMANDS_PER_TARGET` is not what bounds the lens
     * any more - the rule is that the frame-realising zoom is issued once per shot,
     * so a shot that is held for 120 frames still moves the lens exactly once. The
     * budget is refreshed by the next scan, because a new target is a new frame to
     * realise.
     *
     * WHY THE OLD PREMISE WAS WRONG: the old test built an under-serving lens (each
     * command grows the subject by 15%) and asserted that the ladder spends exactly
     * five commands and then tells the user to press the shutter. There is no ladder
     * and no hand-over instruction tied to it any more: the shutter is no longer
     * gated on the subject's size, so there is nothing to hand over.
     *
     * BUG IT WOULD CATCH: a zoom re-issued on every aligned frame, and a budget that
     * is not refreshed by a new scan - which would leave the second shot of a session
     * with a frame that can never be realised.
     */
    @Test
    fun theZoomBudgetIsSpentOncePerShotAndRefreshedByTheNextOne() {
        val controller = CoachController(boundLens(maxZoom = 100f))
        val baseSubject = DetectRect(0.200f, 0.300f, 0.440f, 0.560f)

        controller.onFrame(frameAt(0L), baseSubject)
        requireNotNull(controller.scan()) { "the scan must produce a target" }
        val firstTarget = requireNotNull(controller.snapshot().targetFrame) {
            "a successful scan must commit a frame-space target"
        }
        controller.anchorOnScanScene(baseSubject, 1L)
        val walked = walkedToCentre(firstTarget, baseSubject)

        var zooms = 0
        var captures = 0
        var timestamp = 1L
        repeat(FRAMES_TO_OBSERVE * 2) {
            timestamp += FRAME_MS
            for (command in controller.onFrame(frameAt(timestamp), walked)) {
                when (command) {
                    is CoachCommand.SetZoom -> {
                        zooms++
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

        assertEquals("one shot means one lens move, however long it is held", 1, zooms)
        assertEquals("and one photo", 1, captures)

        // The user taps the sparkle again, on a scene that needs MORE magnification than
        // the lens is already giving: they have stepped back, so the region worth framing
        // is smaller, and its frame needs a longer focal length than the first shot's.
        //
        // WHY the box is this small: the finder sizes the frame from the analysis, not from
        // the subject, so a subject that is merely somewhere else can produce a frame the
        // lens has already reached - and then no zoom is the CORRECT answer, not a stale
        // budget. The second scene has to be genuinely smaller than the first for this test
        // to be about the budget at all.
        controller.onCaptureFinished()
        val smaller = DetectRect(0.350f, 0.400f, 0.450f, 0.550f)
        timestamp += FRAME_MS
        controller.onFrame(frameAt(timestamp), smaller)
        requireNotNull(controller.scan()) { "the second tap must produce a target" }
        val secondTarget = requireNotNull(controller.snapshot().targetFrame) {
            "the second scan must commit a frame-space target"
        }
        timestamp += 1L
        controller.anchorOnScanScene(smaller, timestamp)
        val secondWalked = walkedToCentre(secondTarget, smaller)

        var secondZooms = 0
        repeat(FRAMES_TO_OBSERVE) {
            timestamp += FRAME_MS
            for (command in controller.onFrame(frameAt(timestamp), secondWalked)) {
                if (command is CoachCommand.SetZoom) secondZooms++
            }
        }

        assertEquals("a new shot realises its own frame, exactly once", 1, secondZooms)
    }

    /**
     * A scene whose frame has been walked to the centre reaches ARMED, is realised by
     * one zoom and fires exactly one Capture.
     *
     * WHAT IT PROVES NOW: the end-to-end loop of the redesigned product, on the plainest
     * possible scene - a subject well inside the preview, a frame the scorer is happy
     * with, and a user who pans until the frame's centre is the viewfinder's centre.
     *
     * WHY THE OLD PREMISE WAS WRONG: it fed the TARGET back in as the subject and
     * asserted `zoomRatio == 1`, i.e. "a scene that is already right must not move the
     * lens". Two things were wrong with that. Feeding the target back is the old
     * contract's alignment idiom, and under this one a subject equal to its own anchor
     * holds the frame wherever the crop was chosen - so ARMED was unreachable. And a
     * frame that is a crop of the preview is realised by a zoom by definition: refusing
     * to move the lens is what would leave the saved photo wider than the frame the app
     * proposed.
     *
     * BUG IT WOULD CATCH: a loop that cannot arm on an ordinary scene, a zoom that is
     * never issued, or a zoom issued more than once for the shot.
     */
    @Test
    fun aConvergedSceneReachesArmedAndFiresExactlyOneCapture() {
        val controller = CoachController(boundLens(maxZoom = 10f))
        val subject = DetectRect(0.200f, 0.300f, 0.440f, 0.560f)
        controller.onFrame(frameAt(0L), subject)
        requireNotNull(controller.scan()) { "the scan must produce a target" }
        val target = requireNotNull(controller.snapshot().targetFrame) {
            "a successful scan must commit a frame-space target"
        }
        controller.anchorOnScanScene(subject, 1L)
        val walked = walkedToCentre(target, subject)

        var captures = 0
        var zooms = 0
        var applied = 0f
        var timestamp = 1L
        repeat(FRAMES_TO_OBSERVE) {
            timestamp += FRAME_MS
            for (command in controller.onFrame(frameAt(timestamp), walked)) {
                when (command) {
                    CoachCommand.Capture -> captures++
                    is CoachCommand.SetZoom -> {
                        zooms++
                        applied = command.ratio
                    }
                    CoachCommand.ClearGuidance,
                    CoachCommand.HapticTick,
                    is CoachCommand.Instruction,
                    is CoachCommand.ShowTarget -> Unit
                }
            }
        }

        assertEquals("the shot must be taken once and only once", 1, captures)
        assertEquals(CoachMode.CAPTURING, controller.mode)
        assertEquals("the frame must be realised by exactly one zoom", 1, zooms)
        assertEquals(
            "and that zoom is the one that makes the photo BE the frame",
            (1f / maxOf(target.width, target.height)).toDouble(),
            applied.toDouble(),
            1e-5,
        )
    }

    /**
     * The published ratio realises the FRAME, and the subject's size cannot move it.
     *
     * WHAT IT PROVES NOW: `scaleRatio` is `1 / max(frame.width, frame.height)` - the
     * magnification at which the saved photograph IS the recommended frame. A subject a
     * quarter of the frame and a subject twice the frame publish the SAME ratio, because
     * the ratio is a property of the frame; a frame that already spans the preview
     * publishes exactly 1.0, so no lens is asked to widen past what it shows.
     *
     * WHY THE OLD PREMISE WAS WRONG: this pinned the direction of
     * `target.height / subject.height` - "too small means a ratio above 1 and ZOOM_IN,
     * too large means a ratio below 1 and ZOOM_OUT" - because a comparison written the
     * other way round would drive the lens in the wrong direction. That comparison no
     * longer exists: the app does not judge the subject's size at all, so there is no
     * direction to get wrong and no verb derived from the number. What replaced it is
     * the frame-realising ratio, and the trap it has is the same one in a new place -
     * inverting `1 / max(w, h)` into `max(w, h)` would ask a lens to shrink below 1.0.
     *
     * BUG IT WOULD CATCH: an inverted realising ratio, a ratio below 1.0 (which no lens
     * can honour), and any surviving size term in the published number.
     */
    @Test
    fun thePublishedRatioRealisesTheFrameAndIgnoresTheSubjectSize() {
        val frameBox = NormRect(0.25f, 0.25f, 0.75f, 0.75f)

        // A subject a quarter of the frame, and one twice it: same frame, same ratio.
        val smallSubject = solverWithZoom().next(frameOf(centredOn(frameBox, 0.25f), frameBox))
        assertNear(2f, smallSubject.scaleRatio)
        val largeSubject = solverWithZoom().next(frameOf(centredOn(frameBox, 2f), frameBox))
        assertNear(2f, largeSubject.scaleRatio)

        // Neither of them is a distance correction.
        assertFalse(smallSubject.verb in DISTANCE_VERBS)
        assertFalse(largeSubject.verb in DISTANCE_VERBS)

        // A frame that spans the preview needs no magnification at all, and the
        // ratio never goes below 1: a lens cannot widen past what it already shows.
        val wholePreview = NormRect(0f, 0f, 1f, 1f)
        val full = solverWithZoom().next(frameOf(wholePreview, wholePreview))
        assertNear(1f, full.scaleRatio)

        // With no lens to realise the frame, the honest published ratio is neutral.
        val fixedLens = GuidanceSolver(zoomAvailable = false).next(frameOf(frameBox, frameBox))
        assertNear(1f, fixedLens.scaleRatio)
    }

    // ---------------------------------------------------------------- bug B

    /**
     * A subject clipped by two frame edges still produces a target from `scan()`.
     *
     * The box overhangs the frame by a few thousandths, which is what a
     * segmentation mask produces for a person running out of the bottom of the
     * frame and is exactly what the mapping layer says detectors emit. Before the
     * fix that box was rejected as invalid, the scene was declared to have nothing
     * to frame, and `scan()` returned null - the "no scoreable scene" line in the
     * trace.
     */
    @Test
    fun aSubjectClippedByTwoFrameEdgesStillProducesATarget() {
        val controller = CoachController(boundLens(maxZoom = 10f))
        val clipped = DetectRect(-0.004f, 0.380f, 0.483f, 1.004f)

        controller.onFrame(frameAt(0L), clipped)

        assertNotNull(
            "a person filling half the frame is not 'no scoreable scene'",
            controller.scan(),
        )
        val target = requireNotNull(controller.snapshot().targetFrame)
        assertTrue("the target must be a real box inside the frame", target.isValid())
    }

    /**
     * The exact traced subject box, which ends on two frame edges rather than past
     * them, must be scoreable too.
     */
    @Test
    fun theTracedSubjectBoxIsScoreable() {
        val controller = CoachController(boundLens(maxZoom = 10f))
        controller.onFrame(
            frameAt(0L),
            DetectRect(
                TRACED_SUBJECT_LEFT,
                TRACED_SUBJECT_TOP,
                TRACED_SUBJECT_RIGHT,
                TRACED_SUBJECT_BOTTOM,
            ),
        )

        assertNotNull("the traced frame must be scoreable", controller.scan())
    }

    /**
     * A tap that lands on a frame whose detector run found nothing is scored from
     * the last scene that did have a subject - and only while that scene is still
     * fresh.
     *
     * This is the six-of-eight failure: the presenter retries the same tap on the
     * next two frames, and all three attempts sat inside one empty detector window,
     * so the retry could never succeed.
     */
    @Test
    fun aTapOnAnEmptyFrameIsScoredFromTheLastSceneThatHadASubject() {
        val controller = CoachController(boundLens(maxZoom = 10f))
        val subject = DetectRect(0.200f, 0.300f, 0.440f, 0.560f)

        // The scene the user is pointing at, measured.
        controller.onFrame(frameAt(0L), subject)
        // Three frames on which the detector found nobody - the window the tap fell
        // into. All three are well inside the freshness bound.
        controller.onFrame(frameAt(FRAME_MS), null)
        controller.onFrame(frameAt(FRAME_MS * 2), null)
        controller.onFrame(frameAt(FRAME_MS * 3), null)

        assertNotNull(
            "the scene measured 100 ms ago is still the scene the user is pointing at",
            controller.scan(),
        )

        // The same empty stream, but long enough that the scene is stale: a target
        // must not be invented for a frame the user has probably left.
        val stale = CoachController(boundLens(maxZoom = 10f))
        stale.onFrame(frameAt(0L), subject)
        stale.onFrame(frameAt(STALE_AFTER_MS), null)

        assertNull(
            "a scene older than the freshness bound must not be scored",
            stale.scan(),
        )
    }

    /**
     * The scorer's own answer for a scene whose only subject is clipped: a frame
     * clipped box is framed, a box that is not a rectangle at all is not.
     */
    @Test
    fun theScorerFramesAClippedSubjectButNotADegenerateOne() {
        val clipped = sceneOf(ScoreNormRect(-0.02f, 0.38f, 0.483f, 1.02f))
        assertFalse("the raw box is outside the frame", clipped.hasSubject)
        assertNotNull("a clipped subject is still a subject to frame", FrameScorer.best(clipped))

        val degenerate = sceneOf(ScoreNormRect(Float.NaN, 0.38f, 0.483f, 1.02f))
        assertNull("a box that is not a number is not a subject", FrameScorer.best(degenerate))

        val offFrame = sceneOf(ScoreNormRect(1.2f, 1.2f, 1.4f, 1.4f))
        assertNull("a box entirely outside the frame is not a subject", FrameScorer.best(offFrame))
    }

    // ---------------------------------------------------------------- helpers

    /** A lens with a real range, built the way the app builds one. */
    private fun boundLens(maxZoom: Float): CoachConfig = CoachConfig.forBoundLens(
        canZoom = true,
        zoomRange = 1f..maxZoom,
        isFrontFacing = false,
        viewAspect = 3f / 4f,
    )

    /** One analysis frame of the size the session recorded, mid-grey so no clip rule fires. */
    private fun frameAt(timestampMs: Long): CoachFrame = CoachFrame(
        width = FRAME_WIDTH,
        height = FRAME_HEIGHT,
        luma = ByteArray(FRAME_WIDTH * FRAME_HEIGHT) { MID_GREY },
        rotationDegrees = 90,
        sensorOrientation = 90,
        timestampMs = timestampMs,
    )

    /** A scene whose only anchor is [subject]. */
    private fun sceneOf(subject: ScoreNormRect): SceneFeatures = SceneFeatures(
        subjectBounds = subject,
        saliencyCentroid = null,
        horizonDegrees = 0f,
        clippedHighlights = 0f,
        clippedShadows = 0f,
        frameAspect = FRAME_WIDTH.toFloat() / FRAME_HEIGHT.toFloat(),
    )

    /** A fresh solver on a lens that can zoom. */
    private fun solverWithZoom(): GuidanceSolver = GuidanceSolver(zoomAvailable = true)

    /** Float comparison without relying on a float overload that JUnit 4 does not have. */
    private fun assertNear(expected: Float, actual: Float, delta: Float = 1e-4f) {
        assertEquals(expected.toDouble(), actual.toDouble(), delta.toDouble())
    }

    /** One guidance frame with no tilt and no clipping. */
    private fun frameOf(subject: NormRect, target: NormRect): GuidanceFrame = GuidanceFrame(
        subject = subject,
        target = target,
        rollDegrees = 0f,
        clippedHighlights = 0f,
        clippedShadows = 0f,
        timestampMs = 0L,
    )

    /** [box] scaled about its own centre by [scale]. */
    private fun centredOn(box: NormRect, scale: Float): NormRect = NormRect(
        left = box.cx - box.width * scale / 2f,
        top = box.cy - box.height * scale / 2f,
        right = box.cx + box.width * scale / 2f,
        bottom = box.cy + box.height * scale / 2f,
    )

    private companion object {
        /** The subject box the detector reported on the traced frame. */
        const val TRACED_SUBJECT_LEFT = 0.000f
        const val TRACED_SUBJECT_TOP = 0.380f
        const val TRACED_SUBJECT_RIGHT = 0.483f
        const val TRACED_SUBJECT_BOTTOM = 1.000f

        /** The target the one successful scan produced. */
        const val TRACED_TARGET_LEFT = 0.31f
        const val TRACED_TARGET_TOP = 0.00f
        const val TRACED_TARGET_RIGHT = 0.66f
        const val TRACED_TARGET_BOTTOM = 0.84f

        /** The analysis buffer the session logged. */
        const val FRAME_WIDTH = 960
        const val FRAME_HEIGHT = 720

        /** Mid-grey: neither a clipped highlight nor a clipped shadow. */
        val MID_GREY: Byte = 128.toByte()

        /** One frame interval at 30 fps, the rate the config's frame counts assume. */
        const val FRAME_MS = 33L

        /** Long enough for every rule here to have shown its steady state. */
        const val FRAMES_TO_OBSERVE = 60

        /** Longer than the coach's freshness bound, so a remembered scene is stale. */
        const val STALE_AFTER_MS = 5_000L

        /**
         * The verbs that move the phone, which are the only advice the product gives.
         *
         * `STEP_CLOSER` and `STEP_BACK` are unreachable now, so "the coach is still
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
         * The enum cases stay so an exhaustive `when` still compiles; the user can be
         * against a wall or on a cliff edge, so the app does not ask them to move.
         */
        val DISTANCE_VERBS: Set<GuidanceVerb> = setOf(
            GuidanceVerb.ZOOM_IN,
            GuidanceVerb.ZOOM_OUT,
            GuidanceVerb.STEP_CLOSER,
            GuidanceVerb.STEP_BACK,
        )
    }
}

/** Slack for two float routes reaching the same edge; 1% of the frame. */
private const val CONTAINMENT_EPSILON: Float = 0.01f
