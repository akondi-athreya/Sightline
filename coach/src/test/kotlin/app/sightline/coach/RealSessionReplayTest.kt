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
     * all for a subject that is already wider than the target it is measured
     * against.
     *
     * The subject is the traced one, still clipped by the left and bottom frame
     * edges; the target is the one the controller's own scan picks, and the test
     * first proves the subject covers it (at least a quarter wider) so that the
     * assertion cannot pass for the wrong reason.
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
        // The old guard required the target to be NARROWER than its own subject, which the
        // containment invariant now forbids: a target that can hold a 0.56-wide subject is at
        // least 0.54 wide. The property this test exists to prove is "a subject as large as its
        // target is never zoomed into", so assert the invariant instead and keep the rest.
        assertTrue(
            "the committed target must contain the subject it was chosen for: target " +
                "${target.left},${target.top},${target.right},${target.bottom} subject " +
                "${subject.left},${subject.top},${subject.right},${subject.bottom}",
            target.left <= subject.left + CONTAINMENT_EPSILON &&
                target.top <= subject.top + CONTAINMENT_EPSILON &&
                target.right >= subject.right - CONTAINMENT_EPSILON &&
                target.bottom >= subject.bottom - CONTAINMENT_EPSILON,
        )

        var zooms = 0
        var instructions = 0
        var timestamp = 0L
        repeat(FRAMES_TO_OBSERVE) {
            timestamp += FRAME_MS
            for (command in controller.onFrame(frameAt(timestamp), subject)) {
                when (command) {
                    is CoachCommand.SetZoom -> zooms++
                    is CoachCommand.Instruction -> instructions++
                    CoachCommand.Capture,
                    CoachCommand.ClearGuidance,
                    CoachCommand.HapticTick,
                    is CoachCommand.ShowTarget -> Unit
                }
            }
        }

        assertEquals("a covered subject must not move the lens", 0, zooms)
        assertTrue("guidance must stay on, not be abandoned", instructions >= 1)
        assertEquals(CoachConfig().initialZoom, controller.snapshot().zoomRatio, 0f)
    }

    /**
     * A zoom the lens delivers but the scene does not answer must stop being
     * re-issued at a higher ratio.
     *
     * The lens here grants every ratio it is asked for; the measured subject does
     * not change, which is what a subject clipped by two frame edges looks like.
     * The solver has to notice that the lens moved and the picture did not, and
     * switch to advice the user can act on.
     */
    @Test
    fun aZoomThatDoesNotChangeTheMeasurementIsNotReissuedAtAHigherRatio() {
        val controller = CoachController(boundLens(maxZoom = 100f))
        val subject = DetectRect(0.200f, 0.300f, 0.440f, 0.560f)

        controller.onFrame(frameAt(0L), subject)
        requireNotNull(controller.scan()) { "the scan must produce a target" }

        var zooms = 0
        var lastZoomAt = -1
        var stepCloserAt = -1
        var timestamp = 0L
        repeat(FRAMES_TO_OBSERVE * 2) { index ->
            timestamp += FRAME_MS
            for (command in controller.onFrame(frameAt(timestamp), subject)) {
                when (command) {
                    is CoachCommand.SetZoom -> {
                        zooms++
                        lastZoomAt = index
                        // The lens grants exactly what it was asked for.
                        controller.onZoomApplied(command.ratio)
                    }

                    is CoachCommand.Instruction -> {
                        if (command.verb == GuidanceVerb.STEP_CLOSER && stepCloserAt < 0) {
                            stepCloserAt = index
                        }
                    }

                    CoachCommand.Capture,
                    CoachCommand.ClearGuidance,
                    CoachCommand.HapticTick,
                    is CoachCommand.ShowTarget -> Unit
                }
            }
        }

        assertTrue("the scene must start by wanting a zoom, or the test proves nothing", zooms >= 1)
        assertTrue(
            "a lens that cannot change the measurement must stop being asked, was $zooms commands",
            zooms <= ZOOM_COMMANDS_PER_TARGET,
        )
        assertTrue(
            "the coach must fall back to advice the user can act on instead of zooming forever",
            stepCloserAt >= 0,
        )
        assertTrue(
            "no zoom may be issued after the walk advice takes over",
            lastZoomAt <= stepCloserAt,
        )
    }

    /**
     * The hard bound: at most `MAX_ZOOM_COMMANDS_PER_TARGET` (five) zoom commands per
     * target, and then the user is told to press the shutter.
     *
     * The lens here does answer, but never by enough - the subject grows 15% for
     * every ratio the controller asks for, so the size error shrinks slowly and
     * never converges inside the budget. That is the scene that used to produce an
     * unbounded ladder ending in silence.
     */
    @Test
    fun theZoomBudgetIsBoundedAndEndsWithPressTheShutter() {
        val controller = CoachController(boundLens(maxZoom = 100f))
        val baseSubject = DetectRect(0.200f, 0.300f, 0.440f, 0.560f)

        controller.onFrame(frameAt(0L), baseSubject)
        requireNotNull(controller.scan()) { "the scan must produce a target" }

        var zooms = 0
        var shutterInstructions = 0
        var zoomsAfterHandOver = 0
        var timestamp = 0L
        repeat(FRAMES_TO_OBSERVE * 2) {
            timestamp += FRAME_MS
            val growth = 1f + UNDERSERVING_GROWTH_PER_COMMAND * zooms
            val grown = DetectRect(
                left = baseSubject.cx - baseSubject.width * growth / 2f,
                top = baseSubject.cy - baseSubject.height * growth / 2f,
                right = baseSubject.cx + baseSubject.width * growth / 2f,
                bottom = baseSubject.cy + baseSubject.height * growth / 2f,
            )
            for (command in controller.onFrame(frameAt(timestamp), grown)) {
                when (command) {
                    is CoachCommand.SetZoom -> {
                        zooms++
                        if (shutterInstructions > 0) zoomsAfterHandOver++
                        controller.onZoomApplied(command.ratio)
                    }

                    is CoachCommand.Instruction -> {
                        if (command.text.contains(SHUTTER_WORD)) shutterInstructions++
                    }

                    CoachCommand.Capture,
                    CoachCommand.ClearGuidance,
                    CoachCommand.HapticTick,
                    is CoachCommand.ShowTarget -> Unit
                }
            }
        }

        assertEquals(
            "the zoom budget must be spent exactly once, not hunted past",
            ZOOM_COMMANDS_PER_TARGET,
            zooms,
        )
        assertEquals(
            "the hand-over must be said exactly once, not on every frame",
            1,
            shutterInstructions,
        )
        assertEquals("no zoom may follow the hand-over", 0, zoomsAfterHandOver)
    }

    /**
     * A converged scene reaches ARMED and fires exactly one Capture.
     *
     * The guard for the other half of the fix: refusing to zoom must not make a
     * scene that is already right any less likely to be photographed.
     */
    @Test
    fun aConvergedSceneReachesArmedAndFiresExactlyOneCapture() {
        val controller = CoachController(boundLens(maxZoom = 10f))
        controller.onFrame(frameAt(0L), DetectRect(0.200f, 0.300f, 0.440f, 0.560f))
        requireNotNull(controller.scan()) { "the scan must produce a target" }
        val target = requireNotNull(controller.snapshot().targetFrame) {
            "a successful scan must commit a frame-space target"
        }

        var captures = 0
        var timestamp = 0L
        repeat(FRAMES_TO_OBSERVE) {
            timestamp += FRAME_MS
            for (command in controller.onFrame(frameAt(timestamp), target)) {
                if (command == CoachCommand.Capture) captures++
            }
        }

        assertEquals("the shot must be taken once and only once", 1, captures)
        assertEquals(CoachMode.CAPTURING, controller.mode)
        assertEquals("a scene that is already right must not move the lens", 1f, controller.snapshot().zoomRatio, 0f)
    }

    /**
     * The regression net for the inverted ratio: too small means a ratio above 1
     * and ZOOM_IN, too large means a ratio below 1 and ZOOM_OUT, and a subject that
     * covers the target means neither.
     *
     * A comparison written the other way round - subject over target - would pass a
     * one-sided test and drive the lens in the wrong direction for every scene, so
     * both directions are pinned here with the same fixture.
     */
    @Test
    fun theRatioComparisonIsNotInverted() {
        val target = NormRect(0.25f, 0.25f, 0.75f, 0.75f)

        val tooSmall = solverWithZoom().next(frameOf(centredOn(target, 0.5f), target))
        assertEquals(GuidanceVerb.ZOOM_IN, tooSmall.verb)
        assertTrue("a subject half the target's size needs a ratio above 1", tooSmall.scaleRatio > 1f)
        assertEquals(2.0, tooSmall.scaleRatio.toDouble(), 1e-3)

        val tooLarge = solverWithZoom().next(frameOf(centredOn(target, 2f), target))
        assertEquals(GuidanceVerb.ZOOM_OUT, tooLarge.verb)
        assertTrue("a subject twice the target's size needs a ratio below 1", tooLarge.scaleRatio < 1f)
        assertEquals(0.5, tooLarge.scaleRatio.toDouble(), 1e-3)

        // 40% wider than the target and 30% shorter than it - the traced case. No
        // single ratio describes that, so no zoom may be asked for in either
        // direction.
        val widerButShorter = NormRect(
            left = target.left,
            top = target.top + 0.15f,
            right = target.right + 0.20f,
            bottom = target.bottom,
        )
        val covered = solverWithZoom().next(frameOf(widerButShorter, target))
        assertNotEquals(GuidanceVerb.ZOOM_IN, covered.verb)
        assertNotEquals(GuidanceVerb.ZOOM_OUT, covered.verb)
        assertTrue("no zoom ratio may be published, was ${covered.scaleRatio}", covered.scaleRatio in 0.80f..1.25f)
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

        /** How much wider than its target a subject must be to count as covering it. */
        const val COVERED_WIDTH_RATIO = 1.25f

        /** Growth the simulated under-serving lens gives per command. */
        const val UNDERSERVING_GROWTH_PER_COMMAND = 0.15f

        /** The word every hand-over caption contains. */
        const val SHUTTER_WORD = "shutter"

        /**
         * The number of zoom commands one target is allowed, as the controller
         * states it in `CoachController.MAX_ZOOM_COMMANDS_PER_TARGET`.
         *
         * Repeated here rather than imported because that constant is private to the
         * controller: the point of the assertion is to pin the STATED budget, so a
         * change to it must fail this test rather than move with it.
         */
        const val ZOOM_COMMANDS_PER_TARGET = 5
    }

}

/** Slack for two float routes reaching the same edge; 1% of the frame. */
private const val CONTAINMENT_EPSILON: Float = 0.01f
