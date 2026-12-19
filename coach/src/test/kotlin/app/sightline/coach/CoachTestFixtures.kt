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
