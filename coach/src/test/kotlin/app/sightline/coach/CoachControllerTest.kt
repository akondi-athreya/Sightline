package app.sightline.coach

import app.sightline.coach.detect.DetectRect
import app.sightline.coach.guidance.GuidanceVerb
import app.sightline.coach.score.AestheticResult
import app.sightline.coach.score.FrameScorer
import app.sightline.coach.score.NormRect
import app.sightline.coach.score.SceneFeatures
import app.sightline.coach.score.findAestheticFrame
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
 * - The "aligned" detection is the pose [walkedToCentre] builds from the target
 *   the controller actually committed, not a rect the test assumes: the target
 *   is whatever finder is wired, and under the anchor rule a subject equal to
 *   its own anchor holds the recommended frame exactly where the scan put it,
 *   which is not the viewfinder centre.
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
        val anchor = subjectDetection()
        var ts = 0L

        // Analysis runs before the user taps the sparkle: nothing is shown.
        assertTrue(controller.onFrame(frame(ts), anchor).isEmpty())
        assertEquals(CoachMode.OFF, controller.mode)

        // 1. Scan: the yellow box appears, in screen coordinates.
        val scanned = requireNotNull(controller.scan()) { "scan must pick a target" }
        assertTrue(scanned.rect.isValid())
        assertEquals(CoachMode.WATCHING, controller.mode)
        assertEquals(CoachMode.WATCHING, controller.snapshot().mode)
        val target = requireNotNull(controller.snapshot().targetFrame) {
            "a successful scan must commit a frame-space target"
        }

        // 2. Guide: the subject is to the right of the box, so the caption asks
        //    the user to pan. The first frame after the scan is the anchor - the
        //    scene the frame was chosen from - and its own caption counts as the
        //    first instruction of the walk, because the frame it describes is
        //    already off the viewfinder centre.
        val allCommands = ArrayList<CoachCommand>()
        val guidingCommands = ArrayList<CoachCommand>()
        ts += FRAME_MS
        val anchorBatch = controller.onFrame(frame(ts), anchor)
        guidingCommands.addAll(anchorBatch)
        allCommands.addAll(anchorBatch)
        val offTarget = asDetectRect(offsetBy(rectOf(target), 0.10f, 0f))
        repeat(4) {
            ts += FRAME_MS
            val batch = controller.onFrame(frame(ts), offTarget)
            guidingCommands.addAll(batch)
            allCommands.addAll(batch)
        }
        val instructions = guidingCommands.filterIsInstance<CoachCommand.Instruction>()
        assertTrue("a guidance instruction must be emitted", instructions.isNotEmpty())
        assertEquals(CoachMode.GUIDING, controller.mode)

        // 3. Align: the user pans until the recommended frame's centre is the
        //    viewfinder's centre, and the app zooms once, arms, and fires.
        val alignedDetection = walkedToCentre(target, anchor)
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
        val anchor = subjectDetection()
        var ts = 0L
        controller.onFrame(frame(ts), anchor)
        val target = scannedTarget(controller)
        controller.anchorOnScanScene(anchor, ts + 1L)

        // The presenter finishes each capture as soon as it is emitted, which is
        // the case the mode latch alone does NOT cover: the controller returns to
        // WATCHING and keeps receiving perfectly aligned frames.
        val alignedDetection = walkedToCentre(target, anchor)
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
        val anchor = subjectDetection()
        var ts = 0L
        controller.onFrame(frame(ts), anchor)
        val target = scannedTarget(controller)
        controller.anchorOnScanScene(anchor, ts + 1L)

        val alignedDetection = walkedToCentre(target, anchor)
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

    /**
     * The frame is realised by exactly ONE zoom, and that zoom is the one that makes the
     * photograph BE the recommended frame.
     *
     * WHAT IT PROVES NOW: `SetZoom` is not a ladder and it is not a size correction. It is
     * issued once, on the edge into ARMED, with `ratio = 1 / max(frame.width,
     * frame.height)` - the smallest magnification that keeps the whole recommended frame
     * inside the picture - and never again for the shot.
     *
     * WHY THE OLD PREMISE WAS WRONG: the old test fed a subject permanently 1.6x too small
     * and asserted a converging ladder: at least two commands, each within one step of the
     * last, spaced by the rate limit, climbing to the device ceiling. The product no longer
     * judges the subject's size at all, so there is nothing to converge on and no rate
     * limit or ceiling to respect - the assertions are replaced by the single-command
     * contract that made them unnecessary.
     *
     * BUG IT WOULD CATCH: a zoom issued before ARMED, more than one zoom for a shot, or a
     * ratio computed from the subject's size instead of the frame's.
     */
    @Test
    fun oneZoomOnTheEdgeIntoArmedRealisesTheFrame() {
        val config = CoachConfig()
        val controller = CoachController(config)
        var ts = 0L
        controller.onFrame(frame(ts), zoomSceneSubject())
        requireNotNull(controller.scan()) { "scan must pick a target" }
        val target = requireNotNull(controller.snapshot().targetFrame) {
            "a successful scan must commit a frame-space target"
        }
        // The frame is a crop, so it needs realising: this one spans three quarters of
        // the preview's height, which is a magnification of 4/3.
        val wanted = 1f / maxOf(target.width, target.height)
        assertTrue("the fixture must need a zoom, or it proves nothing", wanted > 1f)

        controller.anchorOnScanScene(zoomSceneSubject(), 1L)
        val walked = walkedToCentre(target, zoomSceneSubject())

        val ratios = ArrayList<Float>()
        var armedEdges = 0
        var zoomsOffAnArmedEdge = 0
        repeat(60) {
            ts += FRAME_MS
            val wasArmed = controller.mode == CoachMode.ARMED
            val batch = controller.onFrame(frame(ts), walked)
            val isArmed = controller.mode == CoachMode.ARMED
            if (isArmed && !wasArmed) armedEdges++
            for (command in batch) {
                if (command is CoachCommand.SetZoom) {
                    ratios.add(command.ratio)
                    if (!(isArmed && !wasArmed)) zoomsOffAnArmedEdge++
                }
            }
        }

        assertEquals("the frame must be realised by exactly one zoom", 1, ratios.size)
        assertEquals("and that zoom belongs to the edge into ARMED", 0, zoomsOffAnArmedEdge)
        assertEquals("the framing must lock exactly once", 1, armedEdges)
        assertEquals(
            "the ratio is the magnification that realises the frame",
            wanted.coerceIn(config.minZoom, config.maxZoom).toDouble(),
            ratios.first().toDouble(),
            EPSILON.toDouble(),
        )
    }

    /**
     * A lens that grants the ratio is not asked again, and the shot still lands once.
     *
     * WHAT IT PROVES NOW: the controller asks the lens for one specific magnification,
     * reads back what the lens granted, and stops. There is no convergence loop to run and
     * therefore nothing that can creep once the lens has arrived; the shutter fires on the
     * dwell, which does not depend on the lens at all.
     *
     * WHY THE OLD PREMISE WAS WRONG: this used to simulate a lens whose answer to every
     * command was a 1.6x-larger subject and assert that the size ratio converged into
     * 0.80..1.25 and that no command crept afterwards. "The subject ends up the right
     * size" is not a property of the product: the frame is a crop of the live view, so the
     * photograph is the right size by construction.
     *
     * BUG IT WOULD CATCH: a second zoom after the lens has answered (the ladder's
     * creep), and a shutter that never fires because it is waiting on the lens.
     */
    @Test
    fun aLensThatGrantsTheRatioIsNotAskedAgainAndTheShotStillLands() {
        val controller = CoachController(CoachConfig())
        var ts = 0L
        controller.onFrame(frame(ts), zoomSceneSubject())
        requireNotNull(controller.scan()) { "scan must pick a target" }
        val target = requireNotNull(controller.snapshot().targetFrame) {
            "a successful scan must commit a frame-space target"
        }
        controller.anchorOnScanScene(zoomSceneSubject(), 1L)
        val walked = walkedToCentre(target, zoomSceneSubject())

        var zooms = 0
        var captures = 0
        var appliedRatio = 0f
        repeat(60) {
            ts += FRAME_MS
            for (command in controller.onFrame(frame(ts), walked)) {
                when (command) {
                    is CoachCommand.SetZoom -> {
                        zooms++
                        // The lens grants exactly what it was asked for.
                        appliedRatio = command.ratio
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

        assertEquals("the lens must be asked exactly once", 1, zooms)
        assertEquals("and the shot must be taken exactly once", 1, captures)
        assertEquals(
            "the readout is the granted ratio",
            appliedRatio.toDouble(),
            controller.snapshot().zoomRatio.toDouble(),
            EPSILON.toDouble(),
        )
    }

    /**
     * The zoom belongs to the EDGE into ARMED and never to a frame inside it.
     *
     * WHAT IT PROVES NOW: this is the inverse of the rule the test used to assert. The
     * product wants exactly one lens move, at the instant the framing locks, so that the
     * zoom has landed before the shutter does. A second move while the user is holding an
     * armed frame would pull the picture out from under a shot they have already framed.
     *
     * WHY THE OLD PREMISE WAS WRONG: it asserted that the coach NEVER zooms while armed -
     * a guard that existed because the old zoom was a size correction, and any size
     * correction at that moment would break the alignment it had just earned. Under the
     * new contract the armed edge is precisely WHERE the zoom belongs; what must never
     * happen is a zoom on any frame after it. Auto-capture is off so the ARMED window stays
     * open for every frame of the run instead of ending at the shutter.
     *
     * BUG IT WOULD CATCH: a zoom re-issued on every armed frame, and a zoom that never
     * fires at all on a frame that needs realising.
     */
    @Test
    fun zoomsOnceOnTheEdgeIntoArmedAndNeverAgain() {
        val controller = CoachController(CoachConfig(enableAutoCapture = false))
        var ts = 0L
        controller.onFrame(frame(ts), zoomSceneSubject())
        requireNotNull(controller.scan()) { "scan must pick a target" }
        val target = requireNotNull(controller.snapshot().targetFrame) {
            "a successful scan must commit a frame-space target"
        }
        controller.anchorOnScanScene(zoomSceneSubject(), 1L)
        val walked = walkedToCentre(target, zoomSceneSubject())

        var zoomsOnTheArmedEdge = 0
        var zoomsInsideArmed = 0
        var armedFrames = 0
        repeat(60) {
            ts += FRAME_MS
            val wasArmed = controller.mode == CoachMode.ARMED
            val batch = controller.onFrame(frame(ts), walked)
            val isArmed = controller.mode == CoachMode.ARMED
            if (isArmed) armedFrames++
            for (command in batch) {
                if (command is CoachCommand.SetZoom) {
                    if (isArmed && !wasArmed) zoomsOnTheArmedEdge++ else zoomsInsideArmed++
                }
            }
        }

        assertTrue("the fixture must hold an armed frame, or it proves nothing", armedFrames > 1)
        assertEquals("the frame is realised once, on the lock", 1, zoomsOnTheArmedEdge)
        assertEquals("zooming inside an armed frame breaks the shot it just earned", 0, zoomsInsideArmed)
    }

    // ------------------------------------------------------------------
    // Subject loss
    // ------------------------------------------------------------------

    /**
     * A lost subject is reported once, and the coach returns to watching.
     *
     * WHY THE FIXTURE CHANGED: the old fixture fed a subject 0.10 to the right of the
     * target box, which under the anchor rule holds the frame exactly where the crop was
     * chosen. For this scene that happens to be the viewfinder centre, so the coach armed
     * within a few frames of the subject vanishing - the tracker's five coasted frames were
     * enough to fill the dwell - and the automatic shutter fired before the loss could ever
     * be reported. The test then measured zero ClearGuidance for a reason that had nothing
     * to do with the rule it is about. A scene whose frame is genuinely off-centre keeps
     * the coach in GUIDING, which is the state the rule applies to.
     *
     * BUG IT WOULD CATCH: a lost subject that is never reported (the caption stays up over a
     * subject the app cannot see), and one that is reported on every frame of the loss
     * (the presenter tears down and rebuilds its overlay thirty times a second).
     */
    @Test
    fun subjectLost_clearsGuidanceOnceAndReturnsToWatching() {
        val controller = CoachController()
        var ts = 0L
        controller.onFrame(frame(ts), zoomSceneSubject())
        requireNotNull(controller.scan()) { "scan must pick a target" }

        repeat(3) {
            ts += FRAME_MS
            controller.onFrame(frame(ts), zoomSceneSubject())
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
        val anchor = subjectDetection()
        var ts = 0L
        controller.onFrame(frame(ts), anchor)
        val target = scannedTarget(controller)
        controller.anchorOnScanScene(anchor, ts + 1L)

        val alignedDetection = walkedToCentre(target, anchor)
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

    /**
     * A caption is emitted only when the verb changes.
     *
     * WHY THE FIXTURE CHANGED: the old fixture offset the subject 0.10 from the target box
     * and expected MOVE_LEFT. Under the anchor rule a subject that never moves is its own
     * anchor, so the frame stayed exactly where the crop was chosen - which for that scene
     * was the viewfinder centre - and the coach said HOLD_STILL from the first frame. There
     * was no verb to hold, so the test's first assertion failed and the rule it exists for
     * was never reached. The pan the product actually asks for is a MOVEMENT of the subject
     * relative to the anchor, and that is what the fixture now does.
     *
     * BUG IT WOULD CATCH: re-setting the identical caption on every frame - pure
     * recomposition thirty times a second, and a haptic/sound path that fires continuously
     * on a stable scene.
     */
    @Test
    fun instruction_isEmittedOnlyWhenTheVerbChanges() {
        val controller = CoachController()
        var ts = 0L
        val scene = zoomSceneSubject()
        controller.onFrame(frame(ts), scene)
        val target = scannedTarget(controller)
        // The anchor: the scene the frame was chosen from, one frame after the scan. The
        // frame is a crop of it, so the coach's first instruction is about bringing it in -
        // which axis it names is the finder's decision, so the caption is read back below
        // instead of being assumed.
        ts = 1L
        val firstVerbs = ArrayList<GuidanceVerb>()
        firstVerbs.addAll(
            controller.onFrame(frame(ts), scene)
                .filterIsInstance<CoachCommand.Instruction>()
                .map { it.verb }
        )

        // Twelve more frames with the scene exactly where it was: no second caption.
        repeat(12) {
            ts += FRAME_MS
            firstVerbs.addAll(
                controller.onFrame(frame(ts), scene)
                    .filterIsInstance<CoachCommand.Instruction>()
                    .map { it.verb }
            )
        }
        assertEquals("the same verb must not be re-emitted every frame", 1, firstVerbs.size)
        val pan = firstVerbs.first()
        assertTrue(
            "the frame sits off the viewfinder centre, so the first caption must ask for a pan",
            pan.isPan(),
        )

        // The user pans the other way, so the frame crosses the viewfinder centre and comes
        // out the other side: exactly one new caption, and it is the opposite instruction.
        // The loop is longer than the first one because the solver has to smooth the box
        // across the pan AND hold the new verb for its 250 ms persistence window before it
        // is allowed to change.
        //
        // The pose is derived from the committed target rather than assumed: mirroring the
        // subject through the pose that centres the frame puts the frame at the mirror image
        // of where it was, so every offset reverses sign and whichever axis the solver was
        // asking about reverses with it.
        val dx = 2f * (0.5f - target.cx)
        val dy = 2f * (0.5f - target.cy)
        val otherSide = DetectRect(
            left = scene.left + dx,
            top = scene.top + dy,
            right = scene.right + dx,
            bottom = scene.bottom + dy,
        )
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
        assertEquals(
            "the advice must reverse once the frame is past the centre",
            oppositeOf(pan),
            secondVerbs.first(),
        )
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
        val anchor = subjectDetection()
        var ts = 0L
        controller.onFrame(frame(ts), anchor)
        val target = scannedTarget(controller)
        controller.anchorOnScanScene(anchor, ts + 1L)

        val alignedDetection = walkedToCentre(target, anchor)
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
        // The frame-space rect the scan committed, read back from the snapshot rather
        // than rebuilt from whichever scorer the test remembers: that is the box the
        // mapping was applied to.
        val frameRect = requireNotNull(identity.snapshot().targetFrame) {
            "a successful scan must commit a frame-space target"
        }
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
        val portraitFrame = requireNotNull(portrait.snapshot().targetFrame) {
            "a successful scan must commit a frame-space target"
        }

        assertTrue("the mapped box must still be drawable", shown.isValid())
        assertNotEquals(
            "the bracket must be mapped, not echoed back in frame space",
            portraitFrame,
            shown,
        )
        assertEquals("a 90 degree rotation swaps the box's axes", portraitFrame.height, shown.width, EDGE_TOLERANCE)
        assertEquals("a 90 degree rotation swaps the box's axes", portraitFrame.width, shown.height, EDGE_TOLERANCE)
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
        val anchor = subjectDetection()
        var ts = 0L
        controller.onFrame(frame(ts), anchor)
        val target = scannedTarget(controller)
        controller.anchorOnScanScene(anchor, ts + 1L)

        // Align and let the dwell elapse, so a capture is genuinely in flight.
        val alignedDetection = walkedToCentre(target, anchor)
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
        var ts = 0L
        controller.onFrame(frame(ts), subjectDetection())
        val target = scannedTarget(controller)

        // Far below CoachConfig.minSubjectAreaFraction: a detector artefact.
        val speck = DetectRect(0.50f, 0.50f, 0.51f, 0.51f)
        val commands = ArrayList<CoachCommand>()
        repeat(10) {
            ts += FRAME_MS
            commands.addAll(controller.onFrame(frame(ts), speck))
        }

        assertTrue("a speck must not start a coaching session", commands.isEmpty())
        assertEquals(CoachMode.WATCHING, controller.mode)
        assertEquals("a speck must not retarget the scan", target, controller.snapshot().targetFrame)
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
    fun scannedTarget_isTheFindersCropBridgedFieldForField() {
        // The finder publishes a score-owned NormRect and the solver consumes a
        // guidance-owned one; CoachController.scoreToGuidance is the only place
        // they meet. Reading the target back out of the snapshot proves the
        // conversion is a pure field-for-field copy: if it reordered, scaled or
        // rounded an edge, one of these four assertions would fail.
        //
        // The expectation is the finder's own answer for the scene, because the finder
        // is what chooses the target now; asserting [FrameScorer]'s crop here would pin
        // a class the controller no longer consults.
        val controller = CoachController()
        controller.onFrame(frame(0L), subjectDetection())
        requireNotNull(controller.scan())

        val found = findAestheticFrame(scene(), scene().subjectBounds)
        val scored = requireNotNull((found as? AestheticResult.Found)?.best?.rect) {
            "the finder must find a frame in this scene"
        }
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

    /**
     * A scene whose recommended frame is a CROP that needs realising.
     *
     * WHY not [subjectDetection]: the frame the scorer picks for that subject spans the
     * preview's full height, so its realising zoom is exactly 1.0 and no `SetZoom` is ever
     * issued - which would make every zoom test here vacuous. A subject 0.4 tall in a 4:3
     * buffer gets a frame three quarters of the preview tall, i.e. a magnification of 4/3,
     * and the crop sits off the viewfinder centre so the coach has something to say.
     */
    private fun zoomSceneSubject(): DetectRect = DetectRect(0.35f, 0.30f, 0.65f, 0.70f)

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
     * A box of the shape [FrameScorer] used to pick for [scene].
     *
     * It is NO LONGER the box the controller scans - the finder chooses that, and a test
     * that wants it reads [CoachSnapshot.targetFrame] through [scannedTarget]. Only the
     * tests that need an arbitrary, aspect-plausible rect to push a subject around still
     * use this, so it must not be read as an expectation about the target.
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

    /**
     * The instruction that asks for the opposite move, or [verb] itself when it asks for
     * none.
     *
     * WHY this exists: which axis the coach names depends on where the finder put the
     * frame, and hard-coding one direction is how a test ends up pinning the fixture
     * instead of the rule. What the product promises is that panning past the centre
     * REVERSES the advice, and that is what the tests assert.
     */
    private fun oppositeOf(verb: GuidanceVerb): GuidanceVerb = when (verb) {
        GuidanceVerb.MOVE_LEFT -> GuidanceVerb.MOVE_RIGHT
        GuidanceVerb.MOVE_RIGHT -> GuidanceVerb.MOVE_LEFT
        GuidanceVerb.MOVE_UP -> GuidanceVerb.MOVE_DOWN
        GuidanceVerb.MOVE_DOWN -> GuidanceVerb.MOVE_UP
        else -> verb
    }

    /** True for the four instructions that ask the user to move the phone. */
    private fun GuidanceVerb.isPan(): Boolean =
        this == GuidanceVerb.MOVE_LEFT ||
            this == GuidanceVerb.MOVE_RIGHT ||
            this == GuidanceVerb.MOVE_UP ||
            this == GuidanceVerb.MOVE_DOWN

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
