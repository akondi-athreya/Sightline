package app.sightline.coach

import app.sightline.coach.detect.DetectRect
import app.sightline.coach.score.FrameScorer

/**
 * Fixtures shared by the coach tests.
 *
 * The frames are flat mid-grey so both clip fractions are zero: every command a
 * test sees is then about framing, never about exposure.
 */

/** Frame width of the synthetic analysis buffer. */
internal const val FRAME_WIDTH = 64

/** Frame height of the synthetic analysis buffer. */
internal const val FRAME_HEIGHT = 48

/** Mid-grey, i.e. neither a clipped highlight nor a clipped shadow. */
internal val MID_GREY: Byte = 128.toByte()

/** One synthetic analysis frame at [timestampMs]. */
internal fun frameAt(timestampMs: Long): CoachFrame = CoachFrame(
    width = FRAME_WIDTH,
    height = FRAME_HEIGHT,
    luma = ByteArray(FRAME_WIDTH * FRAME_HEIGHT) { MID_GREY },
    rotationDegrees = 0,
    sensorOrientation = 90,
    timestampMs = timestampMs,
)

/** A centred subject box of the given height, 4:3 like the buffer. */
internal fun centredBox(height: Float, width: Float = height * 0.75f): DetectRect = DetectRect(
    left = 0.5f - width / 2f,
    top = 0.5f - height / 2f,
    right = 0.5f + width / 2f,
    bottom = 0.5f + height / 2f,
)

/**
 * The aesthetic crop [FrameScorer] picks for [rect].
 *
 * Reproduced here so a test can state the target it expects without running the
 * scorer, and so a change in the scorer's margin fails loudly in one place.
 */
internal fun expanded(rect: DetectRect, by: Float = 0.05f): DetectRect = DetectRect(
    left = (rect.left - by).coerceAtLeast(0f),
    top = (rect.top - by).coerceAtLeast(0f),
    right = (rect.right + by).coerceAtMost(1f),
    bottom = (rect.bottom + by).coerceAtMost(1f),
)

/** How many photos the coach asked for in one frame's command list. */
internal fun capturesOf(commands: List<CoachCommand>): Int =
    commands.count { command -> command == CoachCommand.Capture }

/**
 * The target a fresh scan chose, in FRAME (sensor) space.
 *
 * WHY this exists instead of `requireNotNull(controller.scan()).rect`: those two
 * rects live in different coordinate spaces, and confusing them is the bug that
 * made four tests pass or fail for the wrong reason. [CoachController.scan]
 * returns [CoachCommand.ShowTarget], whose `rect` has been through
 * [app.sightline.coach.detect.FrameMapper.sensorToScreen] - it is SCREEN space,
 * rotated and cropped for the preview view. [CoachController.onFrame] takes the
 * detection in FRAME space. Feeding the screen rect back in as a detection makes
 * `deltaCx`/`deltaCy`/`scaleRatio` describe a scene that does not exist, so the
 * solver never aligns and any assertion about ARMED or [CoachCommand.Capture]
 * becomes unreachable rather than true.
 *
 * [CoachSnapshot.targetFrame] is the same target before the mapping, which is the
 * space the detection is in.
 *
 * @return the target, in normalised frame coordinates.
 */
internal fun scannedTarget(controller: CoachController): DetectRect {
    requireNotNull(controller.scan()) { "the scan must produce a target" }
    return requireNotNull(controller.snapshot().targetFrame) {
        "a successful scan must commit a target in frame space"
    }
}

/**
 * A subject box of [height] centred on [at], in frame space.
 *
 * WHY not [centredBox]: a subject centred in the FRAME is not a subject centred
 * in the TARGET - the scorer's crop is rarely the whole frame - so a fixture
 * built with [centredBox] against a real crop carries a constant positional
 * error in `deltaCx`/`deltaCy` and can sit outside the solver's dead-band even
 * though the user has done exactly what they were told.
 */
internal fun subjectOfSize(at: DetectRect, height: Float): DetectRect = DetectRect(
    left = at.cx - height * 0.75f / 2f,
    top = at.cy - height / 2f,
    right = at.cx + height * 0.75f / 2f,
    bottom = at.cy + height / 2f,
)

/**
 * The subject box that puts the recommended frame at the viewfinder's centre:
 * the pose the coach is asking the user to walk the phone to.
 *
 * ## WHY this exists
 *
 * The frame is a CROP OF THE LIVE VIEW and it rides the scene:
 *
 * ```
 * frameCentre = targetCentre + (subjectCentre - anchorCentre)
 * ```
 *
 * where `anchorCentre` is the subject's centre on the first frame after
 * `scan()` - i.e. [anchor], the scene the crop was chosen from. Alignment is
 * `|frameCentre - 0.5| <= 0.07` on both axes, and nothing else: not the
 * subject's size, and not whether the subject is inside the frame.
 *
 * So a test that wants to reach `ARMED` cannot feed the target back in as the
 * subject any more. That trick belonged to the old contract, where a subject
 * exactly equal to the box was by construction aligned; under this contract a
 * subject equal to its own anchor holds the frame exactly where the scan put
 * it, which is wherever the scorer's crop happened to sit - for the fixtures in
 * this package, low and to the right of centre. The frame then never moves, so
 * `ARMED` is unreachable and any assertion about it is dead.
 *
 * The move the product asks for is a pan or a tilt, so the fixture is a
 * TRANSLATION of the anchor: same size (a pan does not change how much of the
 * frame the subject covers), placed so that the frame lands on the centre.
 *
 * @param target the committed target, in frame space, from [scannedTarget].
 * @param anchor the subject box on the first frame after the scan.
 * @return [anchor] translated by `0.5 - target.centre` on each axis.
 */
internal fun walkedToCentre(target: DetectRect, anchor: DetectRect): DetectRect {
    val dx = 0.5f - target.cx
    val dy = 0.5f - target.cy
    return DetectRect(
        left = anchor.left + dx,
        top = anchor.top + dy,
        right = anchor.right + dx,
        bottom = anchor.bottom + dy,
    )
}

/**
 * Feeds the scene the target was chosen on, so the solver learns the anchor that
 * the recommended frame's position is measured from.
 *
 * WHY a test has to do this before walking anywhere: [CoachController.scan]
 * resets the solver, and the solver learns its anchor from the FIRST frame after
 * that reset - "the scene the target was chosen from", one frame later. The
 * frame's position is `targetCentre + (subjectCentre - anchorCentre)`, so a test
 * that feeds the walked pose first makes THAT pose the anchor: the frame then
 * sits wherever the crop was chosen and never reaches the centre. The scene is
 * unreachable by construction and every assertion about ARMED is dead.
 *
 * @param subject the subject box the scan was taken on, in frame space.
 * @param timestampMs a timestamp later than the scan frame's, distinct from
 *   every later frame's (the controller ignores a repeated timestamp).
 */
internal fun CoachController.anchorOnScanScene(subject: DetectRect, timestampMs: Long) {
    onFrame(frameAt(timestampMs), subject)
}
