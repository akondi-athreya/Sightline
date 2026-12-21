package app.sightline.coach

import app.sightline.coach.detect.DetectRect
import app.sightline.coach.guidance.GuidanceVerb
import app.sightline.coach.score.FrameScorer
import app.sightline.coach.score.NormRect
import app.sightline.coach.score.SceneFeatures
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The controller is the only place where the pieces meet, so these tests are
 * written as closed loops: they feed a frame stream the way the analyser would,
 * read the commands the presenter would execute, and assert on the behaviour the
 * user described - the box appears, one instruction at a time, the zoom fills
 * the box, and the shutter fires by itself exactly once.
 *
 * Conventions used throughout:
 *
 * - Frames advance by [FRAME_MS] (33 ms, i.e. 30 fps) so the solver's 250 ms
 *   persistence gate and the controller's frame-counted dwell both advance the
 *   way they would on a device.
 * - Frames are [FRAME_WIDTH] x [FRAME_HEIGHT] and flat mid-grey, i.e. an
 *   unclipped exposure. The controller builds its own [SceneFeatures] from that
 *   buffer, so a frame with nothing clipped is what makes the built scene equal
 *   to [scene] - and therefore what makes [targetRect] the box the controller
 *   actually scans. The clip tests deliberately break that: they are the only
 *   tests that care about the buffer's contents.
 * - The detection is passed in alongside the frame, exactly as the analyser will
 *   pass it, because the coach-owned [CoachFrame] carries pixels and metadata
 *   only - it has no `features` field to read a subject out of.
 * - The "aligned" detection is the scanned target box itself, so a subject
 *   exactly inside the target is by construction perfectly framed.
 * - Commands are counted with `filter { it is ... }`, never by index, so a test
 *   does not break when an unrelated command is added.
 */
class CoachControllerTest {

    // ------------------------------------------------------------------
    // The whole journey
    // ------------------------------------------------------------------

    @Test
    fun fullJourney_scansThenGuidesThenAlignsThenCapturesExactlyOnce() {
        val controller = CoachController()
        val target = targetRect()
        var ts = 0L

        // Analysis runs before the user taps the sparkle: nothing is shown.
        assertTrue(controller.onFrame(frame(ts), subjectDetection()).isEmpty())
        assertEquals(CoachMode.OFF, controller.mode)

        // 1. Scan: the yellow box appears, in screen coordinates.
        val scanned = requireNotNull(controller.scan()) { "scan must pick a target" }
        assertTrue(scanned.rect.isValid())
        assertEquals(CoachMode.WATCHING, controller.mode)
        assertEquals(CoachMode.WATCHING, controller.snapshot().mode)
        assertNotNull(controller.snapshot().targetFrame)

        // 2. Guide: the subject is to the right of the box, so the caption asks
        //    the user to pan.
        val offTarget = asDetectRect(offsetBy(target, 0.10f, 0f))
        val allCommands = ArrayList<CoachCommand>()
        val guidingCommands = ArrayList<CoachCommand>()
        repeat(4) {
            ts += FRAME_MS
            val batch = controller.onFrame(frame(ts), offTarget)
            guidingCommands.addAll(batch)
            allCommands.addAll(batch)
        }
        val instructions = guidingCommands.filterIsInstance<CoachCommand.Instruction>()
        assertTrue("a guidance instruction must be emitted", instructions.isNotEmpty())
        assertEquals(CoachMode.GUIDING, controller.mode)

        // 3. Align: the subject settles exactly inside the box, and the app
        //    zooms nothing (it is already the right size), arms, and fires.
        val alignedDetection = asDetectRect(target)
        var sawArmed = false
        repeat(60) {
            ts += FRAME_MS
            val batch = controller.onFrame(frame(ts), alignedDetection)
            if (controller.mode == CoachMode.ARMED) sawArmed = true
            allCommands.addAll(batch)
        }

        // 4. Exactly one shutter press, and it came after the last instruction.
        val captureIndex = allCommands.indexOfFirst { it is CoachCommand.Capture }
        assertEquals("exactly one Capture for the whole journey", 1, allCommands.count { it is CoachCommand.Capture })
        assertTrue("alignment must be reached before the capture", sawArmed)
        assertTrue("the capture must come after the last instruction", captureIndex > 0)
        assertTrue(
            "the capture must come after the last instruction",
            captureIndex > allCommands.indexOfLast { it is CoachCommand.Instruction }
        )
        assertEquals(CoachMode.CAPTURING, controller.mode)

        // The lock is announced once, with a haptic.
        assertEquals(1, allCommands.count { it is CoachCommand.HapticTick })
    }

    @Test
    fun captureEmittedExactlyOnce_evenWhenAlignmentHoldsForOneHundredFrames() {
        val controller = CoachController()
        val target = targetRect()
        var ts = 0L
        controller.onFrame(frame(ts), subjectDetection())
        controller.scan()

        // The presenter finishes each capture as soon as it is emitted, which is
        // the case the mode latch alone does NOT cover: the controller returns to
        // WATCHING and keeps receiving perfectly aligned frames.
        val alignedDetection = asDetectRect(target)
        var captureCount = 0
        repeat(100) {
            ts += FRAME_MS
            val batch = controller.onFrame(frame(ts), alignedDetection)
            if (batch.any { it is CoachCommand.Capture }) {
                captureCount++
                controller.onCaptureFinished()
            }
        }

        assertEquals("a duplicate Capture takes two photos", 1, captureCount)
        assertTrue(controller.snapshot().captureEmitted)
    }

    @Test
    fun autoCaptureDisabled_neverCapturesEvenWhenAlignedForever() {
        val controller = CoachController(CoachConfig(enableAutoCapture = false))
        val target = targetRect()
        var ts = 0L
        controller.onFrame(frame(ts), subjectDetection())
        controller.scan()

        val alignedDetection = asDetectRect(target)
        var captures = 0
        var armed = false
        repeat(120) {
            ts += FRAME_MS
            val batch = controller.onFrame(frame(ts), alignedDetection)
            captures += batch.count { it is CoachCommand.Capture }
            if (controller.mode == CoachMode.ARMED) armed = true
        }

        assertEquals("guidance-only mode must never take a photo", 0, captures)
        assertTrue("the coach must still arm and glow", armed)
        assertEquals(CoachMode.ARMED, controller.mode)
    }

    // ------------------------------------------------------------------
    // Auto-zoom
    // ------------------------------------------------------------------

    @Test
    fun autoZoomDisabled_neverZooms() {
        val controller = CoachController(CoachConfig(enableAutoZoom = false))
        val target = targetRect()
        var ts = 0L
        controller.onFrame(frame(ts), subjectDetection())
        controller.scan()

        // A subject four times too small: the zoom would certainly fire if it
        // were enabled.
        val tinySubject = scaledAbout(target, 1f / 4f)
        var zooms = 0
        repeat(40) {
            ts += FRAME_MS
            zooms += controller.onFrame(frame(ts), asDetectRect(tinySubject))
                .count { it is CoachCommand.SetZoom }
        }

        assertEquals(0, zooms)
        assertEquals(CoachConfig().initialZoom, controller.snapshot().zoomRatio, 0f)
    }

    @Test
    fun autoZoom_convergesOnATooSmallSubjectWithoutOvershooting() {
        val config = CoachConfig()
        val controller = CoachController(config)
        val target = targetRect()
        var ts = 0L
        controller.onFrame(frame(ts), subjectDetection())
        controller.scan()

        // A subject permanently 1.6x too small: the ratio never improves, so the
        // controller must climb toward the device ceiling in bounded, spaced steps.
        val smallSubject = scaledAbout(target, 1f / 1.6f)
        val ratios = ArrayList<Float>()
        val frameIndexes = ArrayList<Int>()
        repeat(60) { index ->
            ts += FRAME_MS
            for (command in controller.onFrame(frame(ts), asDetectRect(smallSubject))) {
                if (command is CoachCommand.SetZoom) {
                    ratios.add(command.ratio)
                    frameIndexes.add(index)
                }
            }
        }

        assertTrue("the zoom must actually move", ratios.size >= 2)
        var previous = config.initialZoom
        for (ratio in ratios) {
            // Never more than one step in either direction.
            assertTrue(
                "zoom $ratio overshoots the step limit above $previous",
                ratio <= previous * config.zoomStepLimit + EPSILON
            )
            assertTrue(
                "zoom $ratio undershoots the step floor below $previous",
                ratio >= previous * ZOOM_STEP_FLOOR - EPSILON
            )
            assertTrue("zoom $ratio leaves the device range", ratio in config.minZoom..config.maxZoom)
            assertTrue("the zoom must converge upward, got $ratio after $previous", ratio > previous)
            previous = ratio
        }
        // Rate limited: consecutive commands are at least the configured gap apart.
        for (i in 1 until frameIndexes.size) {
            assertTrue(
                "zoom commands ${frameIndexes[i - 1]} and ${frameIndexes[i]} are too close",
                frameIndexes[i] - frameIndexes[i - 1] >= config.zoomRateLimitFrames
            )
        }
        // It stops at the ceiling instead of asking for the same ratio forever.
        assertTrue(ratios.last() <= config.maxZoom + EPSILON)
        assertEquals(config.maxZoom, controller.snapshot().zoomRatio, EPSILON)
    }

    @Test
    fun autoZoom_aDeviceThatRespondsConvergesAndThenStops() {
        val controller = CoachController()
        val target = targetRect()
        var ts = 0L
        controller.onFrame(frame(ts), subjectDetection())
        controller.scan()

        // Simulated lens: the subject grows exactly as much as the zoom asks it
        // to, which is what a real sensor does. The controller must notice the
        // ratio has come good and stop asking.
        val baseSubject = scaledAbout(target, 1f / 1.6f)
        var deviceZoom = 1f
        var zooms = 0
        repeat(40) {
            ts += FRAME_MS
            val subject = scaledAbout(baseSubject, deviceZoom)
            for (command in controller.onFrame(frame(ts), asDetectRect(subject))) {
                if (command is CoachCommand.SetZoom) {
                    zooms++
                    deviceZoom = command.ratio
                }
            }
        }

        assertTrue("the zoom must respond at least once", zooms >= 1)
        val finalScaleRatio = target.height / (baseSubject.height * deviceZoom)
        assertTrue(
            "the subject must end up the right size, ratio was $finalScaleRatio",
            finalScaleRatio in 0.80f..1.25f
        )
        // Converged, so no command has been issued for the last many frames.
        val zoomAtEnd = controller.snapshot().zoomRatio
        repeat(30) {
            ts += FRAME_MS
            val subject = scaledAbout(baseSubject, deviceZoom)
            for (command in controller.onFrame(frame(ts), asDetectRect(subject))) {
                if (command is CoachCommand.SetZoom) {
                    assertEquals("the zoom must not creep once converged", zoomAtEnd, command.ratio, 0f)
                }
            }
        }
    }

    @Test
    fun neverZoomsWhileArmed() {
        // The zoom trigger is deliberately widened here (1.1 instead of 1.25) so
        // that the guard, not the trigger, is what decides: the subject is 1.2x
        // too small, which the solver accepts as aligned but which the zoom rule
        // would otherwise want to correct. Auto-capture is off so that the ARMED
        // window stays open for every frame of the run instead of ending at the
        // shutter.
        val config = CoachConfig(zoomInTriggerRatio = 1.1f, enableAutoCapture = false)
        val controller = CoachController(config)
        val target = targetRect()
        var ts = 0L
        controller.onFrame(frame(ts), subjectDetection())
        controller.scan()

        val slightlySmall = scaledAbout(target, 1f / 1.2f)
        val detection = asDetectRect(slightlySmall)
        var zoomsWhileGuiding = 0
        var zoomsWhileArmed = 0
        repeat(40) {
            ts += FRAME_MS
            val modeBefore = controller.mode
            val batch = controller.onFrame(frame(ts), detection)
            val zoomed = batch.any { it is CoachCommand.SetZoom }
            if (zoomed) {
                if (modeBefore == CoachMode.ARMED || controller.mode == CoachMode.ARMED) {
                    zoomsWhileArmed++
                } else {
                    zoomsWhileGuiding++
                }
            }
        }

        // Non-vacuous: the widened trigger does fire while guiding.
        assertTrue("the widened trigger must zoom while guiding", zoomsWhileGuiding >= 1)
        // And it never fires once the framing is armed.
        assertEquals("zooming while armed breaks the alignment it just earned", 0, zoomsWhileArmed)
    }

    // ------------------------------------------------------------------
    // Subject loss
    // ------------------------------------------------------------------

    @Test
    fun subjectLost_clearsGuidanceOnceAndReturnsToWatching() {
        val controller = CoachController()
        val target = targetRect()
        var ts = 0L
        controller.onFrame(frame(ts), subjectDetection())
        controller.scan()

        val offTarget = asDetectRect(offsetBy(target, 0.10f, 0f))
        repeat(3) {
            ts += FRAME_MS
            controller.onFrame(frame(ts), offTarget)
        }
        assertEquals(CoachMode.GUIDING, controller.mode)

        // The detector loses the subject and keeps returning nothing.
        val clears = ArrayList<Int>()
        repeat(12) { index ->
            ts += FRAME_MS
            val batch = controller.onFrame(frame(ts), null)
            if (batch.any { it is CoachCommand.ClearGuidance }) clears.add(index)
        }

        assertEquals("ClearGuidance must be emitted once, not every frame", 1, clears.size)
        assertEquals(CoachMode.WATCHING, controller.mode)
        assertEquals(CoachMode.WATCHING, controller.snapshot().mode)
    }

    // ------------------------------------------------------------------
    // Frame stream hygiene
    // ------------------------------------------------------------------

    @Test
    fun duplicateTimestamp_doesNotDoubleEmit() {
        val controller = CoachController()
        val target = targetRect()
        var ts = 0L
        controller.onFrame(frame(ts), subjectDetection())
        controller.scan()

        ts += FRAME_MS
        val offTarget = asDetectRect(offsetBy(target, 0.10f, 0f))
        val first = controller.onFrame(frame(ts), offTarget)
        assertTrue("the first frame must produce an instruction", first.isNotEmpty())

        val duplicate = controller.onFrame(frame(ts), offTarget)
        assertTrue("a repeated timestamp must not emit anything again", duplicate.isEmpty())

        // The next real frame is still processed: the tracked subject moves
        // toward the new detection, which only happens if the frame was counted.
        val subjectBefore = controller.snapshot().subjectFrame
        ts += FRAME_MS
        controller.onFrame(frame(ts), asDetectRect(target))
        assertNotEquals(
            "the next distinct timestamp must be processed",
            subjectBefore,
            controller.snapshot().subjectFrame
        )
    }

    @Test
    fun duplicateTimestamp_doesNotAdvanceTheDwell() {
        val controller = CoachController()
        val target = targetRect()
        var ts = 0L
        controller.onFrame(frame(ts), subjectDetection())
        controller.scan()

        val alignedDetection = asDetectRect(target)
        // Each "frame" is delivered twice; the dwell must advance once per
        // distinct timestamp, so the capture takes twice as many deliveries.
        var captureCount = 0
        var distinctFrames = 0
        repeat(40) {
            ts += FRAME_MS
            distinctFrames++
            val batch = controller.onFrame(frame(ts), alignedDetection)
            controller.onFrame(frame(ts), alignedDetection)
            captureCount += batch.count { it is CoachCommand.Capture }
        }

        assertEquals(1, captureCount)
        assertTrue("40 distinct frames is well past the dwell", distinctFrames >= CoachConfig().autoCaptureDwellFrames)
    }

    @Test
    fun instruction_isEmittedOnlyWhenTheVerbChanges() {
        val controller = CoachController()
        val target = targetRect()
        var ts = 0L
        controller.onFrame(frame(ts), subjectDetection())
        controller.scan()

        // Twelve frames with the subject in the same wrong place: one caption.
        val offTarget = asDetectRect(offsetBy(target, 0.10f, 0f))
        val firstVerbs = ArrayList<GuidanceVerb>()
        repeat(12) {
            ts += FRAME_MS
            firstVerbs.addAll(
                controller.onFrame(frame(ts), offTarget)
                    .filterIsInstance<CoachCommand.Instruction>()
                    .map { it.verb }
            )
        }
        assertEquals("the same verb must not be re-emitted every frame", 1, firstVerbs.size)
        assertEquals(GuidanceVerb.MOVE_LEFT, firstVerbs.first())

        // The subject moves to the other side: exactly one new caption, and it
        // is a different verb. The loop is longer than the first one because the
        // solver has to smooth the box across the frame AND hold the new verb for
        // its 250 ms persistence window before it is allowed to change.
        val otherSide = asDetectRect(offsetBy(target, -0.10f, 0f))
        val secondVerbs = ArrayList<GuidanceVerb>()
        repeat(30) {
            ts += FRAME_MS
            secondVerbs.addAll(
                controller.onFrame(frame(ts), otherSide)
                    .filterIsInstance<CoachCommand.Instruction>()
                    .map { it.verb }
            )
        }
        assertEquals("the changed verb must be emitted exactly once", 1, secondVerbs.size)
        assertEquals(GuidanceVerb.MOVE_RIGHT, secondVerbs.first())
    }

    @Test
    fun showTarget_isReissuedOnlyWhenItChanges() {
        val controller = CoachController()
        val target = targetRect()
        var ts = 0L
        controller.onFrame(frame(ts), subjectDetection())
        controller.scan()

        val offTarget = asDetectRect(offsetBy(target, 0.10f, 0f))
        var showTargets = 0
        repeat(20) {
            ts += FRAME_MS
            showTargets += controller.onFrame(frame(ts), offTarget)
                .count { it is CoachCommand.ShowTarget }
        }

        assertEquals("a stable scene must not redraw the box every frame", 0, showTargets)
    }

    @Test
    fun capturing_neverJumpsToArmedWithoutAFrame() {
        val controller = CoachController()
        val target = targetRect()
        var ts = 0L
        controller.onFrame(frame(ts), subjectDetection())
        controller.scan()

        val alignedDetection = asDetectRect(target)
        repeat(60) {
            ts += FRAME_MS
            controller.onFrame(frame(ts), alignedDetection)
        }
        assertEquals(CoachMode.CAPTURING, controller.mode)

        // Frames arriving during the capture change nothing at all.
        repeat(5) {
            ts += FRAME_MS
            assertTrue(controller.onFrame(frame(ts), alignedDetection).isEmpty())
            assertEquals(CoachMode.CAPTURING, controller.mode)
        }

        // Finishing lands in WATCHING, not ARMED, and the app stays there until
        // a frame has actually been measured.
        controller.onCaptureFinished()
        assertEquals(CoachMode.WATCHING, controller.mode)

        ts += FRAME_MS
        controller.onFrame(frame(ts), alignedDetection)
        assertNotEquals(CoachMode.CAPTURING, controller.mode)
        // ...and the second shot is not taken automatically.
        repeat(20) {
            ts += FRAME_MS
            assertTrue(
                controller.onFrame(frame(ts), alignedDetection)
                    .none { it is CoachCommand.Capture }
            )
        }
    }

    /**
     * An exit forgets the coach's state but NOT the scene it was measuring.
     *
     * WHY THIS TEST COULD NOT FAIL BEFORE: it carried `@org.junit.Ignore` with no
     * `@Test`, so JUnit 4 never collected it and the class reported 21 tests, not
     * 22. It also encoded the WRONG expectation, and the code says so: the
     * quarantine note blamed "reconstructed collaborators", but the assertion that
     * failed was `assertNull(controller.scan())` after `reset()`. `reset()`
     * deliberately keeps `lastSceneFeatures` (see its KDoc: "Dropping it here made
     * that tap land on a controller with nothing to score - a lost scan, not a
     * clean slate"), so a scan immediately after an exit MUST still find the scene
     * the analyser had already delivered. The expectation is inverted here, and the
     * real behaviour is stated rather than "fixed" in the product.
     *
     * BUG IT WOULD CATCH: two regressions, in opposite directions.
     * (a) `reset()` that stops clearing the target or the latch - the bracket, the
     * subject and the spent-capture flag would survive an exit.
     * (b) `reset()` that starts clearing `lastSceneFeatures` - the user's next tap on
     * the sparkle would land on a controller with nothing to score and do nothing at
     * all, which is the lost-scan bug that decision was made to prevent.
     */
    @Test
    fun reset_returnsToOffAndClearsTheTarget() {
        val controller = CoachController()
        val target = targetRect()
        var ts = 0L
        controller.onFrame(frame(ts), subjectDetection())
        controller.scan()
        ts += FRAME_MS
        controller.onFrame(frame(ts), asDetectRect(offsetBy(target, 0.10f, 0f)))
        assertEquals(CoachMode.GUIDING, controller.mode)

        controller.reset()

        assertEquals(CoachMode.OFF, controller.mode)
        assertNull(controller.snapshot().targetFrame)
        assertNull(controller.snapshot().targetScreen)
        assertNull(controller.snapshot().subjectFrame)
        assertFalse(controller.snapshot().captureEmitted)

        // The scene measurement survives the exit by design, so the very next tap
        // still has something to score.
        assertNotNull(
            "reset keeps the measured scene, so the next tap must still scan",
            controller.scan(),
        )
        assertEquals(CoachMode.WATCHING, controller.mode)

        controller.reset()
        ts += FRAME_MS
        assertTrue(
            "OFF coaches nothing, whatever arrives",
            controller.onFrame(frame(ts), asDetectRect(target)).isEmpty(),
        )
        assertEquals(CoachMode.OFF, controller.mode)
        // A frame arriving while OFF is remembered for the next scan, which is
        // how the analyser feeds the user's first tap.
        assertNotNull(controller.scan())
    }

    @Test
    fun scan_returnsNullWhenThereIsNothingToFrame() {
        val controller = CoachController()
        // A perfectly ordinary frame, but the detector found nothing in it: the
        // built scene has neither a subject nor a saliency box, which is the one
        // condition under which the scorer refuses to invent a frame.
        controller.onFrame(frame(0L), null)

        assertNull("nothing to frame means no target, not an invented one", controller.scan())
        assertEquals("a failed scan must not change the mode", CoachMode.OFF, controller.mode)
    }

    /**
     * The bracket the scan returns is in SCREEN space, and the mapping really is
     * applied.
     *
     * WHY THIS TEST COULD NOT FAIL BEFORE: it built its expectation by calling
     * `FrameMapper.sensorToScreen` with the same arguments `CoachController` had
     * just called it with, then asserted the two were equal - a value asserted
     * against something just computed from it. Any change to the mapper moved both
     * sides together, so the only thing it could ever catch was the controller
     * passing different arguments, and it could never notice that the mapping
     * itself was wrong. It also asserted that the box was centred at 0.5/0.5, which
     * is not a property of a mapped crop at all: it happens to hold for a centred
     * subject only if the crop is centred too, so it tested the fixture, not the
     * mapping.
     *
     * The two expectations below are derived from the mapping's documented
     * behaviour instead of from the mapper itself:
     *
     * - an identity surface (same aspect, no rotation, no mirror) must not move the
     *   box at all;
     * - a 4:3 sensor rotated 90 degrees into a 3:4 view has exactly the view's
     *   aspect, so the fill crops nothing and the mapping is a pure rotation: the
     *   box's width and height must SWAP.
     *
     * BUG IT WOULD CATCH: the coordinate-space confusion that made three fixtures
     * wrong. A controller that returned the frame-space rect as the "screen" rect
     * (or mapped with rotation 0 regardless of the sensor orientation) fails both
     * assertions; a presenter given that rect draws the bracket on the wrong part
     * of the screen.
     */
    @Test
    fun showTarget_isInScreenCoordinates() {
        val frameRect = asDetectRect(targetRect())

        // Identity surface: sensor and view share an aspect, nothing is rotated and
        // the lens is not mirrored.
        val identity = CoachController(
            CoachConfig(
                sensorOrientationDegrees = 0,
                displayRotationDegrees = 0,
                isFrontFacing = false,
                sensorAspect = 3f / 4f,
                viewAspect = 3f / 4f,
            ),
        )
        identity.onFrame(frame(0L), subjectDetection())
        val identityRect = requireNotNull(identity.scan()).rect
        assertSameRect("an identity surface must not move the box", frameRect, identityRect)

        // The portrait phone: 4:3 sensor, 3:4 view, rotated 90 degrees.
        val portrait = CoachController(
            CoachConfig(
                sensorOrientationDegrees = 90,
                displayRotationDegrees = 0,
                isFrontFacing = false,
                sensorAspect = 4f / 3f,
                viewAspect = 3f / 4f,
            ),
        )
        portrait.onFrame(frame(0L), subjectDetection())
        val shown = requireNotNull(portrait.scan()).rect

        assertTrue("the mapped box must still be drawable", shown.isValid())
        assertNotEquals(
            "the bracket must be mapped, not echoed back in frame space",
            frameRect,
            shown,
        )
        assertEquals("a 90 degree rotation swaps the box's axes", frameRect.height, shown.width, EDGE_TOLERANCE)
        assertEquals("a 90 degree rotation swaps the box's axes", frameRect.width, shown.height, EDGE_TOLERANCE)
    }

    /**
     * A tap on the sparkle while the shutter is open is refused, not silently
     * retargeted.
     *
     * WHY THIS REPLACED `fakeDetector_satisfiesTheSeam`: that test constructed a
     * [FakeDetector] holding a rect and asserted the double returned the rect it had
     * been constructed with. That is an assertion about the test double, computed
     * from the same literal it compared against, and it could not fail whatever the
     * product did - a test of nothing, in the file's most load-bearing seam. This
     * test exercises the real rule that lives at that seam instead.
     *
     * BUG IT WOULD CATCH: removing the `if (mode == CoachMode.CAPTURING) return
     * null` guard from [CoachController.scan]. A scan during a capture would re-score
     * the scene, move the bracket and reset the latch underneath a shutter that has
     * already been decided - the user would see the target jump while the photo they
     * were taking is written, and a second capture could follow for a composition
     * nobody chose.
     */
    @Test
    fun scanDuringACaptureIsRefused() {
        val controller = CoachController()
        val target = targetRect()
        var ts = 0L
        controller.onFrame(frame(ts), subjectDetection())
        controller.scan()

        // Align and let the dwell elapse, so a capture is genuinely in flight.
        val alignedDetection = asDetectRect(target)
        repeat(60) {
            ts += FRAME_MS
            controller.onFrame(frame(ts), alignedDetection)
        }
        assertEquals("the scene must be capturing before the tap", CoachMode.CAPTURING, controller.mode)
        val targetBefore = controller.snapshot().targetFrame

        assertNull("a scan during a capture must be refused", controller.scan())
        assertEquals("a refused scan must not move the target", targetBefore, controller.snapshot().targetFrame)
        assertEquals(CoachMode.CAPTURING, controller.mode)
    }

    @Test
    fun speckDetection_belowTheNoiseFloorIsNotASubject() {
        val controller = CoachController()
        val target = targetRect()
        var ts = 0L
        controller.onFrame(frame(ts), subjectDetection())
        controller.scan()

        // Far below CoachConfig.minSubjectAreaFraction: a detector artefact.
        val speck = DetectRect(0.50f, 0.50f, 0.51f, 0.51f)
        val commands = ArrayList<CoachCommand>()
        repeat(10) {
            ts += FRAME_MS
            commands.addAll(controller.onFrame(frame(ts), speck))
        }

        assertTrue("a speck must not start a coaching session", commands.isEmpty())
        assertEquals(CoachMode.WATCHING, controller.mode)
        assertEquals(target, controller.snapshot().targetFrame?.let { rectOf(it) })
    }

    // ------------------------------------------------------------------
    // The frame boundary: the scene the controller builds itself
    // ------------------------------------------------------------------

    @Test
    fun builtScene_isTheSceneTheTargetWasScannedFrom() {
        // The controller no longer receives a SceneFeatures; it builds one. This
        // pins every field of the built record, so a field that silently changes
        // meaning (or a clip fraction that starts counting the wrong tail) fails
        // here rather than as a subtly wrong target box.
        val controller = CoachController()
        controller.onFrame(frame(0L), subjectDetection())

        val built = requireNotNull(controller.lastSceneFeatures)
        assertEquals(NormRect(0.30f, 0.30f, 0.70f, 0.70f), built.subjectBounds)
        assertNull("saliency is not wired to this boundary yet", built.saliencyCentroid)
        assertEquals("no horizon sensor is wired yet", 0f, built.horizonDegrees, 0f)
        assertEquals(0f, built.clippedHighlights, 0f)
        assertEquals(0f, built.clippedShadows, 0f)
        assertTrue("no face detector is wired yet", built.faceBounds.isEmpty())
        assertEquals(FRAME_ASPECT, built.frameAspect, 0f)
        assertEquals("the built scene must be the one the scan used", scene(), built)
    }

    @Test
    fun blownWhiteFrame_reportsFullyClippedHighlights() {
        // All 255: every pixel is above the camera module's highlight threshold,
        // so the fraction must be exactly 1.0. This is what proves the inline
        // histogram agrees with LumaHistogram on the top tail - including that
        // the bytes are read UNSIGNED, because a signed read would turn every
        // white pixel into a shadow instead.
        val controller = CoachController()
        controller.onFrame(frameWithLuma(WHITE), subjectDetection())

        val built = requireNotNull(controller.lastSceneFeatures)
        assertEquals(1.0f, built.clippedHighlights, 0f)
        assertEquals(0.0f, built.clippedShadows, 0f)
    }

    @Test
    fun allBlackFrame_reportsFullyClippedShadows() {
        // All 0: every pixel is below the shadow threshold, so the fraction must
        // be exactly 1.0 - the bottom tail, measured the same way.
        val controller = CoachController()
        controller.onFrame(frameWithLuma(BLACK), subjectDetection())

        val built = requireNotNull(controller.lastSceneFeatures)
        assertEquals(0.0f, built.clippedHighlights, 0f)
        assertEquals(1.0f, built.clippedShadows, 0f)
    }

    // ------------------------------------------------------------------
    // The rect boundary: score.NormRect -> guidance.NormRect
    // ------------------------------------------------------------------

    @Test
    fun scannedTarget_isTheScorersCropBridgedFieldForField() {
        // The scorer publishes a score-owned NormRect and the solver consumes a
        // guidance-owned one; CoachController.scoreToGuidance is the only place
        // they meet. Reading the target back out of the snapshot proves the
        // conversion is a pure field-for-field copy: if it reordered, scaled or
        // rounded an edge, one of these four assertions would fail.
        val controller = CoachController()
        controller.onFrame(frame(0L), subjectDetection())
        requireNotNull(controller.scan())

        val scored = requireNotNull(FrameScorer.best(scene())).winnerCrop
        val bridged = requireNotNull(controller.snapshot().targetFrame)

        assertEquals(scored.left, bridged.left, CONVERSION_TOLERANCE)
        assertEquals(scored.top, bridged.top, CONVERSION_TOLERANCE)
        assertEquals(scored.right, bridged.right, CONVERSION_TOLERANCE)
        assertEquals(scored.bottom, bridged.bottom, CONVERSION_TOLERANCE)
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    /** The scene every test scans: one centred subject, level, well exposed. */
    private fun scene(): SceneFeatures = SceneFeatures(
        subjectBounds = NormRect(0.30f, 0.30f, 0.70f, 0.70f),
        saliencyCentroid = null,
        horizonDegrees = 0f,
        clippedHighlights = 0f,
        clippedShadows = 0f,
        faceBounds = emptyList(),
        frameAspect = FRAME_ASPECT,
    )

    /** The subject box the detector reports for [scene]. */
    private fun subjectDetection(): DetectRect = DetectRect(0.30f, 0.30f, 0.70f, 0.70f)

    /** A frame the way the analyser would hand it over: flat mid-grey. */
    private fun frame(timestampMs: Long): CoachFrame = frameWithLuma(LUMA_MID, timestampMs)

    /** A frame whose Y plane is filled with [luma]. */
    private fun frameWithLuma(luma: Byte, timestampMs: Long = 0L): CoachFrame = CoachFrame(
        width = FRAME_WIDTH,
        height = FRAME_HEIGHT,
        luma = ByteArray(FRAME_WIDTH * FRAME_HEIGHT) { luma },
        rotationDegrees = 0,
        sensorOrientation = 90,
        timestampMs = timestampMs,
    )

    /**
     * The box the scorer picks for [scene], i.e. the box the user is asked to
     * fill. Read back from the scorer rather than hard-coded so the test cannot
     * drift from the scoring rules.
     */
    private fun targetRect(): NormRect = requireNotNull(FrameScorer.best(scene())).winnerCrop

    /** Asserts two rects agree corner by corner, within [tolerance]. */
    private fun assertSameRect(
        message: String,
        expected: DetectRect,
        actual: DetectRect,
        tolerance: Float = EDGE_TOLERANCE,
    ) {
        assertEquals("$message (left)", expected.left, actual.left, tolerance)
        assertEquals("$message (top)", expected.top, actual.top, tolerance)
        assertEquals("$message (right)", expected.right, actual.right, tolerance)
        assertEquals("$message (bottom)", expected.bottom, actual.bottom, tolerance)
    }

    private fun asDetectRect(rect: NormRect): DetectRect =
        DetectRect(rect.left, rect.top, rect.right, rect.bottom)

    private fun rectOf(rect: DetectRect): NormRect =
        NormRect(rect.left, rect.top, rect.right, rect.bottom)

    /** The rect moved by [dx]/[dy] without changing its size. */
    private fun offsetBy(rect: NormRect, dx: Float, dy: Float): NormRect = NormRect(
        left = rect.left + dx,
        top = rect.top + dy,
        right = rect.right + dx,
        bottom = rect.bottom + dy,
    )

    /** The rect scaled about its own centre, e.g. `factor = 0.5f` halves it. */
    private fun scaledAbout(rect: NormRect, factor: Float): NormRect {
        val halfWidth = rect.width * factor * 0.5f
        val halfHeight = rect.height * factor * 0.5f
        return NormRect(
            left = rect.cx - halfWidth,
            top = rect.cy - halfHeight,
            right = rect.cx + halfWidth,
            bottom = rect.cy + halfHeight,
        )
    }

    private companion object {
        /** One frame at 30 fps. */
        const val FRAME_MS = 33L

        /** Float slack for ratio comparisons. */
        const val EPSILON = 1e-4f

        /** Mirrors CoachController's documented lower zoom step bound. */
        const val ZOOM_STEP_FLOOR = 0.8f

        /**
         * Analysis buffer size. Small on purpose - the controller scans the whole
         * buffer once per frame and these tests push thousands of frames through
         * it - but a true 4:3 so the aspect the controller derives is the same
         * one [scene] states.
         */
        const val FRAME_WIDTH = 64
        const val FRAME_HEIGHT = 48

        /** The aspect the controller derives from [FRAME_WIDTH] x [FRAME_HEIGHT]. */
        val FRAME_ASPECT: Float = FRAME_WIDTH.toFloat() / FRAME_HEIGHT

        /** Unclipped mid-grey, the Y value of an ordinary exposure. */
        val LUMA_MID: Byte = 128.toByte()

        /** Blown to pure white; 255 as an unsigned byte. */
        val WHITE: Byte = 0xFF.toByte()

        /** Crushed to pure black. */
        val BLACK: Byte = 0x00.toByte()

        /** Edge slack for the score -> guidance rect conversion. */
        const val CONVERSION_TOLERANCE = 1e-6f

        /** Edge slack for a mapped rect, which has been through a float rotation. */
        const val EDGE_TOLERANCE = 1e-4f
    }
}
