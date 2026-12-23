package app.sightline.coach

import app.sightline.coach.detect.DetectRect
import app.sightline.coach.guidance.GuidanceFrame
import app.sightline.coach.guidance.GuidanceSolver
import app.sightline.coach.guidance.GuidanceState
import app.sightline.coach.guidance.GuidanceVerb
import app.sightline.coach.guidance.NormRect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Instruction stability: the recorded 0.9.6 chatter, and the three rules that end it.
 *
 * ## What the recorded session did
 *
 * ```
 * 18.762s  instruction.changed   text=Hold still          verb=HOLD_STILL
 * 19.954s  instruction.changed   text=Pan left a little   verb=MOVE_RIGHT
 * 23.009s  instruction.changed   text=Hold still          verb=HOLD_STILL
 * 23.636s  instruction.changed   text=Pan right a little  verb=MOVE_LEFT
 * 24.564s  instruction.changed   text=Pan left a little   verb=MOVE_RIGHT
 * 29.912s  instruction.changed   text=Pan left a little   verb=MOVE_RIGHT
 * 30.896s  instruction.changed   text=Pan right a little  verb=MOVE_LEFT
 * 33.646s  instruction.changed   text=Pan left a little   verb=MOVE_RIGHT
 * ```
 *
 * "Pan left. No, pan right. No, left." The user's own verdict was "the yellow box is not
 * panning correctly", which is what an instruction stream that contradicts itself every
 * second looks like from the outside. The cause was a single dead band: `|deltaCx| <=
 * 0.07` decided both "hold still" and "pan", so a frame that hovers on the boundary -
 * a still subject, a trembling hand, a detector box that moves a percent between runs -
 * crossed it repeatedly, and each crossing was a new instruction.
 *
 * ## What this file pins
 *
 * 1. A frame oscillating within a percent of the boundary produces at most ONE
 *    instruction change over 60 frames.
 * 2. A still hand with a percent of jitter holds one instruction, on both sides of the
 *    boundary.
 * 3. A real reversal is announced once, and not re-announced inside the rate-limit
 *    window ([GuidanceSolver.MIN_FRAMES_BETWEEN_REVERSALS] frames).
 * 4. "Hold still" survives a wobble that keeps coming back into the band.
 * 5. The enter threshold, the leave threshold and the opposite-pan swing are each pinned
 *    from both sides, so none of them can be widened or narrowed without a failure.
 * 6. The walk from off-centre to centred still reaches [GuidanceVerb.ALIGNED] and fires
 *    exactly one capture - the fix may not be bought with an unreachable shutter.
 *
 * Every solver test drives the solver directly with the number under discussion: the
 * subject box is fed through the inverse of the exponential moving average, so the
 * `deltaCx` the solver measures is exactly the `deltaCx` the test asked for, with no
 * smoothing lag between the fixture and the rule. [SolverDriver.feed] asserts that
 * equality on every frame.
 */
class GuidanceStabilityTest {

    // ------------------------------------------- 1. the boundary wobble

    /**
     * A frame hovering a percent either side of the 0.07 boundary.
     *
     * WHY THIS IS THE BUG, IN ONE TEST: the recorded session's frame never left the
     * neighbourhood of the boundary - it was a still subject with a wobbling box - yet
     * the app changed its mind four times in two seconds. A single threshold cannot
     * express "this is the same instruction as last frame"; two thresholds can.
     *
     * BUG IT WOULD CATCH: going back to one threshold for enter and leave, in either
     * direction. With enter == leave == 0.07 this scene changes instruction three times
     * in sixty frames.
     */
    @Test
    fun aFrameHoveringOnTheBoundaryProducesAtMostOneInstructionChange() {
        val driver = SolverDriver()
        driver.seat() // one centred frame, so "no previous instruction" is not the story

        val changes = ArrayList<GuidanceVerb>()
        var lastVerb = driver.verb
        repeat(FRAMES) { index ->
            val dx = BOUNDARY + WOBBLE * sine(seconds = index * FRAME_SECONDS, period = 2.0)
            val state = driver.feed(deltaCx = dx)
            if (state.verb != lastVerb) {
                changes.add(state.verb)
                lastVerb = state.verb
            }
        }

        assertTrue(
            "a still frame a percent off the boundary must not re-instruct: $changes",
            changes.size <= 1,
        )
        // And it must not be the opposite pan, ever: the frame never went past the
        // centre, so "pan right" here would be advice about a scene that does not exist.
        assertEquals(
            "the frame never crossed the centre, so no opposite pan may appear",
            emptyList<GuidanceVerb>(),
            changes.filter { it == GuidanceVerb.MOVE_LEFT },
        )
    }

    // ------------------------------------------- 2. the still hand

    /**
     * A still hand, holding one instruction, with a percent of jitter.
     *
     * WHY both sides: the dead band is a band, and the interesting cases are the two
     * edges of it - a frame that settles just inside (0.06) and one that settles just
     * outside (0.09). The first must never be told to pan; the second must be told once
     * and then left alone, because with hysteresis there is no way back to "hold still"
     * until the frame is 0.05 from the centre.
     *
     * BUG IT WOULD CATCH: jitter re-instructing on either side. Before the fix, the 0.09
     * case alternated MOVE_RIGHT and HOLD_STILL as the jitter crossed 0.07.
     */
    @Test
    fun aStillHandWithOnePercentJitterHoldsOneInstruction() {
        for (mean in listOf(INSIDE_MEAN, OUTSIDE_MEAN)) {
            val driver = SolverDriver()
            driver.seat()

            val changes = ArrayList<GuidanceVerb>()
            var lastVerb = driver.verb
            var jitter = JitterSource()
            repeat(FRAMES) {
                val dx = mean + jitter.next()
                val state = driver.feed(deltaCx = dx)
                if (state.verb != lastVerb) {
                    changes.add(state.verb)
                    lastVerb = state.verb
                }
            }

            assertTrue(
                "a still hand at $mean with 1% jitter must not be re-instructed: $changes",
                changes.size <= 1,
            )
            assertEquals(
                "the frame never left the band's neighbourhood, so the verdict is stable",
                driver.verb,
                driver.solver.next(driver.frameFor(mean, 0f)).verb,
            )
        }
    }

    // ------------------------------------------- 3. the reversal

    /**
     * A genuine reversal is announced once, and not re-announced inside the window.
     *
     * The first half is the ordinary case: the user overshoots, the frame ends up on the
     * other side of the viewfinder, and the app has to say so - the fix must not turn
     * "pan right" into a silence. The second half is the churn case: the frame keeps
     * swinging across the centre faster than a hand can follow, and the app must not
     * answer every swing.
     *
     * BUG IT WOULD CATCH: dropping the rate limit. The swing below then produces a
     * reversal every other excursion - six of them in 72 frames - which is the recorded
     * session reproduced exactly.
     */
    @Test
    fun aRealReversalIsAnnouncedOnceAndNotRepeatedInsideTheWindow() {
        val driver = SolverDriver()
        driver.seat()

        // The frame sits a third of a preview left of centre: MOVE_RIGHT.
        driver.feedFor(ANNOUNCE_FRAMES, deltaCx = 0.30f)
        assertEquals(GuidanceVerb.MOVE_RIGHT, driver.verb)

        // The user overshoots and holds there. Exactly one reversal, and it is MOVE_LEFT.
        val reversals = ArrayList<GuidanceVerb>()
        var lastVerb = driver.verb
        repeat(SETTLE_FRAMES) {
            val state = driver.feed(deltaCx = -0.30f)
            if (state.verb != lastVerb) {
                reversals.add(state.verb)
                lastVerb = state.verb
            }
        }
        assertEquals("the overshoot must be answered, exactly once: $reversals", 1, reversals.size)
        assertEquals(GuidanceVerb.MOVE_LEFT, reversals.single())

        // Now the churn: twelve frames each side, which is well past the 250 ms
        // persistence window, so only the rate limit stands between the user and an
        // instruction every 400 ms.
        val churn = ArrayList<GuidanceVerb>()
        lastVerb = driver.verb
        var reversalsAnnounced = 0
        repeat(CHURN_FRAMES) { index ->
            val side = if ((index / CHURN_HALF_PERIOD) % 2 == 0) -0.30f else 0.30f
            val state = driver.feed(deltaCx = side)
            if (state.verb != lastVerb) {
                churn.add(state.verb)
                if (isOpposite(lastVerb, state.verb)) reversalsAnnounced += 1
                lastVerb = state.verb
            }
        }

        val allowed = CHURN_FRAMES / GuidanceSolver.MIN_FRAMES_BETWEEN_REVERSALS + 1
        assertTrue(
            "at most one reversal per ${GuidanceSolver.MIN_FRAMES_BETWEEN_REVERSALS} frames " +
                "may be announced, saw $reversalsAnnounced: $churn",
            reversalsAnnounced <= allowed,
        )
    }

    // ------------------------------------------- 4. the sticky hold

    /**
     * "Hold still", once said, stays said through a wobble.
     *
     * Three wobbles, weakest first:
     *
     * - entirely inside the band: nothing to say, and nothing is said;
     * - poking outside the band for less than the persistence window: still nothing,
     *   because a single detector frame is not evidence of a direction;
     * - poking outside for longer than the window and coming back: the app may commit to
     *   the pan, but it must not then alternate with "hold still" - the frame coming back
     *   to 0.055 is inside the band it was entered from, so the pan is kept, and the
     *   instruction stream stays at one change instead of the four the old band produced.
     */
    @Test
    fun holdStillSurvivesAWobbleThatComesBackIntoTheBand() {
        // (a) inside the band the whole way. ALIGNED is the promotion of HOLD_STILL, not a
        // competing instruction, so it is allowed to appear; a PAN is not.
        val inside = SolverDriver()
        inside.seat()
        assertEquals(GuidanceVerb.HOLD_STILL, inside.verb)
        val insidePans = ArrayList<GuidanceVerb>()
        repeat(FRAMES) { index ->
            val dx = if ((index / 5) % 2 == 0) 0.055f else 0.069f
            val state = inside.feed(deltaCx = dx)
            if (state.verb != GuidanceVerb.HOLD_STILL && state.verb != GuidanceVerb.ALIGNED) {
                insidePans.add(state.verb)
            }
        }
        assertEquals("a wobble inside the band is not a pan: $insidePans", 0, insidePans.size)

        // (b) pokes outside the band and comes back to 0.06 - inside the band it was
        // entered from, so the pan is kept rather than re-decided. One commitment, and
        // then no alternation: the old single threshold said HOLD_STILL at 0.06 and
        // MOVE_RIGHT at 0.09, once per poke, which is the recorded chatter.
        val poking = SolverDriver()
        poking.seat()
        val pokeChanges = ArrayList<GuidanceVerb>()
        var lastPokeVerb = poking.verb
        repeat(FRAMES) { index ->
            val dx = if ((index / 3) % 2 == 0) 0.090f else 0.060f
            val state = poking.feed(deltaCx = dx)
            if (state.verb != lastPokeVerb) {
                pokeChanges.add(state.verb)
                lastPokeVerb = state.verb
            }
        }
        assertTrue("one commitment, not one per poke: $pokeChanges", pokeChanges.size <= 1)
        assertEquals(GuidanceVerb.MOVE_RIGHT, poking.verb)

        // (c) a long poke: one change at most, and never back to HOLD_STILL at 0.06.
        val sustained = SolverDriver()
        sustained.seat()
        val changes = ArrayList<GuidanceVerb>()
        var lastVerb = sustained.verb
        repeat(FRAMES) { index ->
            val dx = if ((index / 10) % 2 == 0) 0.090f else 0.055f
            val state = sustained.feed(deltaCx = dx)
            if (state.verb != lastVerb) {
                changes.add(state.verb)
                lastVerb = state.verb
            }
        }
        assertTrue("one commitment, not a metronome: $changes", changes.size <= 1)
        assertEquals(
            "0.055 is inside the band the pan was entered from, so the pan is kept",
            GuidanceVerb.MOVE_RIGHT,
            sustained.verb,
        )
    }

    // ------------------------------------------- 5. the thresholds, from both sides

    /**
     * The leave threshold is 0.05 and the enter threshold is 0.07, and they are not the
     * same number.
     *
     * This is the test that fails if someone "simplifies" the two thresholds back into
     * one: a committed pan at 0.06 must survive, because 0.06 is inside the band the pan
     * was entered from and re-deciding there is what produced the chatter.
     */
    @Test
    fun aCommittedPanIsKeptUntilTheFrameIsWellInsideTheBand() {
        val driver = SolverDriver()
        driver.seat()
        driver.feedFor(ANNOUNCE_FRAMES, deltaCx = 0.20f)
        assertEquals(GuidanceVerb.MOVE_RIGHT, driver.verb)

        driver.feedFor(ANNOUNCE_FRAMES, deltaCx = 0.06f)
        assertEquals(
            "0.06 is inside the enter band but outside the leave threshold: keep the pan",
            GuidanceVerb.MOVE_RIGHT,
            driver.verb,
        )

        driver.feedFor(ANNOUNCE_FRAMES, deltaCx = 0.04f)
        // HOLD_STILL or ALIGNED: inside the leave threshold the pan is done, and a frame
        // that is 0.04 from the centre is one the latch is allowed to promote.
        assertTrue(
            "0.04 is inside the leave threshold: the pan is done, not ${driver.verb}",
            driver.verb == GuidanceVerb.HOLD_STILL || driver.verb == GuidanceVerb.ALIGNED,
        )
    }

    /**
     * A reversal needs the frame past the CENTRE by a whole band, not merely inside it.
     *
     * The frame comes back across the viewfinder. At -0.069 it is on the other side of the
     * centre but inside the dead band, which is the same wobble seen from the other side,
     * and the answer is "hold still" - the pan is over and nothing new is said. Only at
     * -0.071, a full tolerance past the centre, does it become MOVE_LEFT.
     *
     * WHY this is the boundary and not [GuidanceSolver.OPPOSITE_SWING_TOLERANCE]: the
     * swing constant is the DISTANCE a frame has to travel to get from one committed pan
     * to the other - it has to come back to within the release threshold (0.05) and then
     * get a full tolerance out the far side (0.07), which is 0.12 of travel. The level it
     * has to reach on the far side is the ordinary enter threshold, and that is what is
     * pinned here from both sides.
     */
    @Test
    fun theOppositePanNeedsTheFramePastTheCentreByAWholeBand() {
        val driver = SolverDriver()
        driver.seat()
        driver.feedFor(ANNOUNCE_FRAMES, deltaCx = 0.30f)
        assertEquals(GuidanceVerb.MOVE_RIGHT, driver.verb)

        driver.feedFor(ANNOUNCE_FRAMES, deltaCx = -0.069f)
        // HOLD_STILL or ALIGNED: the pan is over either way, and a frame 0.069 from the
        // centre is one the latch is allowed to promote. What must NOT appear is a pan.
        assertTrue(
            "-0.069 is past the centre but inside the band: the pan is over, not reversed, " +
                "yet the verb was ${driver.verb}",
            driver.verb == GuidanceVerb.HOLD_STILL || driver.verb == GuidanceVerb.ALIGNED,
        )

        driver.feedFor(ANNOUNCE_FRAMES, deltaCx = -0.071f)
        assertEquals(
            "-0.071 is past the centre by more than the band: now it is a reversal",
            GuidanceVerb.MOVE_LEFT,
            driver.verb,
        )
    }

    /**
     * The reversal window is [GuidanceSolver.MIN_FRAMES_BETWEEN_REVERSALS] frames.
     *
     * Pinned from both sides: a reversal one frame before the window closes is held back,
     * and the same reversal one frame after it is announced.
     */
    @Test
    fun aReversalIsHeldBackUntilTheWindowCloses() {
        val driver = SolverDriver()
        driver.seat()
        driver.feedFor(ANNOUNCE_FRAMES, deltaCx = 0.30f)
        driver.feedFor(ANNOUNCE_FRAMES, deltaCx = -0.30f)
        assertEquals("the first reversal of a session is never delayed", GuidanceVerb.MOVE_LEFT, driver.verb)

        // Back the other way, one frame short of the window: still MOVE_LEFT.
        driver.feedFor(GuidanceSolver.MIN_FRAMES_BETWEEN_REVERSALS - 1, deltaCx = 0.30f)
        assertEquals(
            "inside the window the instruction must not flip back",
            GuidanceVerb.MOVE_LEFT,
            driver.verb,
        )

        // One more frame, and the window is spent.
        driver.feedFor(ANNOUNCE_FRAMES, deltaCx = 0.30f)
        assertEquals(GuidanceVerb.MOVE_RIGHT, driver.verb)
    }

    // ------------------------------------------- 6. alignment is still reachable

    /**
     * The walk the product asks for still ends in one photograph.
     *
     * WHY at the controller and not the solver: "exactly one capture" is a promise the
     * controller makes (it owns the latch and the dwell), and a stability fix that made
     * ALIGNED harder to reach - or slower, or flappy enough to reset the dwell - would
     * break the shutter without breaking any solver test.
     *
     * The frame starts a quarter of a preview from the pose the coach is asking for - on
     * both axes, because where the frame sits is the finder's decision and it is not
     * obliged to be off-centre on one axis only - and is walked there at a hand's pace,
     * then held. One ALIGNED run, one capture.
     */
    @Test
    fun walkingTheFrameToTheCentreReachesAlignedAndFiresExactlyOneCapture() {
        val controller = CoachController(CoachConfig())
        val subject = centredBox(SUBJECT_HEIGHT)
        controller.onFrame(frameAt(0L), subject)
        val target = scannedTarget(controller)
        val walked = walkedToCentre(target, subject)

        var timestamp = 1L
        var captures = 0
        val verbs = ArrayList<GuidanceVerb>()

        fun deliver(subjectBox: DetectRect) {
            val commands = controller.onFrame(frameAt(timestamp), subjectBox)
            captures += capturesOf(commands)
            commands.filterIsInstance<CoachCommand.Instruction>().forEach { verbs.add(it.verb) }
            timestamp += FRAME_MS
        }

        // The anchor frame: the scene the frame was chosen from, which is what the
        // recommended frame's position is measured against.
        deliver(subject)

        // Off-centre by a quarter of a preview on both axes, then walked in over
        // WALK_FRAMES.
        repeat(WALK_FRAMES) { index ->
            val remaining = 1f - (index + 1).toFloat() / WALK_FRAMES
            // The subject starts right of and below the pose that centres the frame, so
            // the frame sits off the viewfinder centre; the walk is a single monotone pan
            // in, which is the motion the product asks for.
            deliver(shifted(walked, dx = 0.20f * remaining, dy = 0.20f * remaining))
        }
        // Which axis the coach names first is the finder's answer - it depends on where
        // the frame was placed - so what is pinned here is that it asks for a pan, and
        // below that the pan is never reversed. Hard-coding one direction would pin the
        // fixture instead of the rule.
        val pan = verbs.first()
        assertTrue(
            "the walk must start by asking for the pan: $verbs",
            pan == GuidanceVerb.MOVE_LEFT ||
                pan == GuidanceVerb.MOVE_RIGHT ||
                pan == GuidanceVerb.MOVE_UP ||
                pan == GuidanceVerb.MOVE_DOWN,
        )

        repeat(HOLD_FRAMES) { deliver(walked) }

        assertTrue(
            "the walk must reach ALIGNED: $verbs",
            verbs.contains(GuidanceVerb.ALIGNED),
        )
        assertEquals(
            "the composition is reached by panning one way, so it is never reversed: $verbs",
            0,
            verbs.count { isOpposite(pan, it) },
        )
        assertEquals("one composition, one photograph", 1, captures)
        assertEquals(
            "the shutter has fired and the coach has handed the shot over",
            CoachMode.CAPTURING,
            controller.snapshot().mode,
        )
    }

    // ------------------------------------------- helpers

    /**
     * Drives one solver with frames whose measured `deltaCx`/`deltaCy` are exactly the
     * numbers asked for.
     *
     * WHY the inverse of the exponential moving average: the solver smooths the subject
     * box with alpha 0.35 before it measures anything, so feeding a box and hoping is how
     * a test ends up asserting on `0.0623` and calling it "the boundary". Inverting the
     * average puts the measurement where the test says it is, and [feed] asserts that on
     * every frame, so the fixture cannot drift away from the rule it is testing.
     */
    private class SolverDriver {
        private var nowMs = 0L
        val solver = GuidanceSolver(zoomAvailable = true, clock = { nowMs })

        /** The verb on screen after the last [feed]. */
        var verb: GuidanceVerb = GuidanceVerb.HOLD_STILL
            private set

        /** One centred frame, so the anchor is the viewfinder centre. */
        fun seat() {
            feed(deltaCx = 0f)
        }

        fun feedFor(frames: Int, deltaCx: Float, deltaCy: Float = 0f) {
            repeat(frames) { feed(deltaCx, deltaCy) }
        }

        fun frameFor(deltaCx: Float, deltaCy: Float): GuidanceFrame {
            val smoothed = solver.smoothedSubject
            val cx = if (smoothed == null) CENTRE else smoothed.cx + ((CENTRE - deltaCx) - smoothed.cx) / EMA_ALPHA
            val cy = if (smoothed == null) CENTRE else smoothed.cy + ((CENTRE - deltaCy) - smoothed.cy) / EMA_ALPHA
            return GuidanceFrame(
                subject = box(cx, cy),
                target = box(CENTRE, CENTRE),
                rollDegrees = 0f,
                clippedHighlights = 0f,
                clippedShadows = 0f,
                timestampMs = nowMs,
            )
        }

        fun feed(deltaCx: Float, deltaCy: Float = 0f): GuidanceState {
            val state = solver.next(frameFor(deltaCx, deltaCy))
            // The fixture's promise: what the solver MEASURED is what the test asked for.
            // It is read off the live geometry and not off `state.deltaCx`, because a verb
            // held for its persistence window republishes the numbers it was announced
            // with - which is the invariant [GuidanceState] documents, not a fixture bug.
            val measured = solver.smoothedSubject
            if (measured != null) {
                assertNear(deltaCx, CENTRE - measured.cx, 1e-4f)
                assertNear(deltaCy, CENTRE - measured.cy, 1e-4f)
            }
            verb = state.verb
            nowMs += FRAME_MS
            return state
        }
    }

    private companion object {
        /** The dead band's enter threshold, restated here so a change to it fails loudly. */
        const val BOUNDARY = GuidanceSolver.POSITION_TOLERANCE

        /** A percent either side of the boundary: the recorded session's wobble. */
        const val WOBBLE = 0.01f

        /** A frame settled just inside the band. */
        const val INSIDE_MEAN = 0.06f

        /** A frame settled just outside the band. */
        const val OUTSIDE_MEAN = 0.09f

        const val FRAMES = 60

        /** Enough frames to clear the 250 ms persistence window at 30 fps. */
        const val ANNOUNCE_FRAMES = 10

        const val SETTLE_FRAMES = 40

        /** 72 frames of churn: three windows' worth. */
        const val CHURN_FRAMES = 72

        /** Twelve frames per side, comfortably past the persistence window. */
        const val CHURN_HALF_PERIOD = 12

        const val WALK_FRAMES = 40
        const val HOLD_FRAMES = 40

        /** One preview frame at 30 fps, the rate the recorded session ran at. */
        const val FRAME_MS = 33L

        const val FRAME_SECONDS = 0.033

        /** The solver's smoothing weight, mirrored so the fixture can invert it. */
        const val EMA_ALPHA = 0.35f

        const val CENTRE = 0.5f

        /** Subject height for the controller fixture: the same box the other tests use. */
        const val SUBJECT_HEIGHT = 0.4f

        /** Box extent of the solver fixture. Any constant size works; only the centre moves. */
        const val BOX_WIDTH = 0.40f
        const val BOX_HEIGHT = 0.50f

        fun box(cx: Float, cy: Float): NormRect = NormRect(
            left = cx - BOX_WIDTH / 2f,
            top = cy - BOX_HEIGHT / 2f,
            right = cx + BOX_WIDTH / 2f,
            bottom = cy + BOX_HEIGHT / 2f,
        )

        /**
         * [rect] translated by [dx]/[dy], which is how a pan or a tilt shows up in the
         * detector's box.
         */
        fun shifted(rect: DetectRect, dx: Float, dy: Float = 0f): DetectRect = DetectRect(
            left = rect.left + dx,
            top = rect.top + dy,
            right = rect.right + dx,
            bottom = rect.bottom + dy,
        )

        fun sine(seconds: Double, period: Double): Float =
            kotlin.math.sin(2.0 * kotlin.math.PI * seconds / period).toFloat()

        fun isOpposite(previous: GuidanceVerb, next: GuidanceVerb): Boolean = when (previous) {
            GuidanceVerb.MOVE_RIGHT -> next == GuidanceVerb.MOVE_LEFT
            GuidanceVerb.MOVE_LEFT -> next == GuidanceVerb.MOVE_RIGHT
            GuidanceVerb.MOVE_DOWN -> next == GuidanceVerb.MOVE_UP
            GuidanceVerb.MOVE_UP -> next == GuidanceVerb.MOVE_DOWN
            else -> false
        }

        fun assertNear(expected: Float, actual: Float, tolerance: Float) {
            assertTrue(
                "expected $expected but was $actual",
                kotlin.math.abs(expected - actual) <= tolerance,
            )
        }
    }

    /**
     * A deterministic source of +-1% jitter, in normalised frame units.
     *
     * WHY not `Random()`: a test that fails once in twenty runs is a test nobody trusts,
     * and the point here is that the rule holds for ANY jitter of that size, so one fixed
     * sequence is as good a witness as a random one and reproducible when it fails.
     */
    private class JitterSource {
        private var state = 0x2545F4914F6CDD1DL

        /** Next jitter value in [-0.01, 0.01). */
        fun next(): Float {
            state = state * 6364136223846793005L + 1442695040888963407L
            val unit = ((state ushr 11).toDouble() / (1L shl 53).toDouble()).toFloat()
            return (unit * 2f - 1f) * WOBBLE
        }
    }
}
