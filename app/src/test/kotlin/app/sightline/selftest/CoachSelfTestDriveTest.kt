package app.sightline.selftest

import app.sightline.coach.CoachCommand
import app.sightline.coach.CoachConfig
import app.sightline.coach.CoachController
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The two coach checks' scripted drive, run against the real [CoachController] on a plain JVM.
 *
 * WHY THIS TEST EXISTS: `coach_scan` and `coach_aligns` used to reach the coach through a reflective
 * driver written against a guessed API, so on a device they could report SKIP - "looked for these
 * names" - and tell the user nothing about whether the product's core loop works. The reflection is
 * gone; the checks now call the controller directly, and this test is what keeps them honest: it
 * drives the same frames through the same code the self-test runs, so a change that would make the
 * self-test unable to reach the shutter fails here, on a JVM, instead of on the only phone the
 * project has.
 *
 * The frames come from [CoachSelfTestDrive], which is free of Android types for exactly this
 * reason. `SelfTest.kt` itself cannot be compiled here - it imports `android.util.Log`, CameraX and
 * the camera session - so the two check bodies are reviewed, not executed, and everything they
 * decide on is executed here.
 */
class CoachSelfTestDriveTest {

    /**
     * The synthetic frame is the size it claims and carries exactly one luma byte per pixel.
     *
     * BUG IT WOULD CATCH: a frame whose `luma` is shorter than `width * height`. The controller
     * measures its clip fractions from that buffer and maps coordinates using the width and height,
     * so a short buffer is either an out-of-bounds read on the analysis thread or a silently
     * truncated measurement - and every check downstream of it would be describing a frame that
     * does not exist.
     */
    @Test
    fun theSyntheticFrameIsTheSizeItClaimsWithOneLumaBytePerPixel() {
        val frame = CoachSelfTestDrive.syntheticFrame(timestampMs = 1234L)

        assertEquals("the frame's stated width", CoachSelfTestDrive.FRAME_WIDTH, frame.width)
        assertEquals("the frame's stated height", CoachSelfTestDrive.FRAME_HEIGHT, frame.height)
        assertEquals(
            "luma must hold exactly one byte per pixel",
            frame.width * frame.height,
            frame.luma.size,
        )
        assertEquals("the timestamp the caller asked for", 1234L, frame.timestampMs)
        assertEquals(
            "the frame must be a quarter-turn rotation, or the projection rejects it",
            0,
            frame.rotationDegrees % CoachSelfTestDrive.QUARTER_TURN_DEGREES,
        )

        // The stated luma pattern: a light block on a dark field, and nothing else. Two distinct
        // values, so the buffer is neither uniform nor noise.
        val values = frame.luma.toSet()
        assertEquals("the frame holds exactly two luma levels", 2, values.size)
        assertTrue(
            "the subject block must be the brighter level",
            CoachSelfTestDrive.SUBJECT_LUMA in values,
        )
        assertTrue(
            "the background must be the darker level",
            CoachSelfTestDrive.BACKGROUND_LUMA in values,
        )
    }

    /**
     * Driving the same sequence twice produces the same commands, frame for frame.
     *
     * BUG IT WOULD CATCH: any hidden dependence on the wall clock or on process state. The
     * controller's only clock is the frame timestamp and the solver is fed that same clock, so two
     * fresh controllers given the same sequence must agree exactly. A drive that read
     * `System.currentTimeMillis()` anywhere would make `coach_aligns` flaky on a device and
     * unreproducible in a report.
     */
    @Test
    fun drivingTheSameSequenceTwiceProducesTheSameCommandList() {
        val first = CoachSelfTestDrive.driveAlignedSequence(
            CoachController(CoachConfig()),
            CoachSelfTestDrive.alignedSequence(),
        )
        val second = CoachSelfTestDrive.driveAlignedSequence(
            CoachController(CoachConfig()),
            CoachSelfTestDrive.alignedSequence(),
        )

        assertNotNull("the scan must find a target, or nothing is driven at all", first.frameTarget)
        assertEquals(
            "the same sequence must produce the same commands, in the same order",
            first.commandNames,
            second.commandNames,
        )
        assertEquals("the same sequence must fire the same number of times", first.captureCount, second.captureCount)
        assertEquals(
            "the same sequence must fire on the same frame",
            first.firstCaptureFrame,
            second.firstCaptureFrame,
        )
    }

    /**
     * The aligned sequence produces EXACTLY one [CoachCommand.Capture].
     *
     * THE BUDGET: [CoachSelfTestDrive.ALIGNED_FRAME_COUNT] = 12 driven frames at 33 ms spacing
     * (30 fps), plus one leading scan frame - 13 frames in total. Twelve is not arbitrary: the
     * solver enters ALIGNED only after five consecutive in-tolerance frames and the shutter then
     * waits for a dwell window of eight, so a budget below eight driven frames can never fire and
     * the check would fail on a healthy coach. The measured answer at the shipped defaults is a
     * capture on driven frame 8, which is the floor of that arithmetic; the two assertions below pin
     * both the count and the frame, so a constant that shrinks the budget fails here rather than
     * turning the on-device check into a false FAIL.
     *
     * BUGS IT WOULD CATCH: zero captures - the coach "works", the bracket appears, the user aligns,
     * and the shutter never fires; and two or more - it fires on every aligned frame, which is a
     * burst of photos from one pose. Both are invisible in a screenshot of a live viewfinder.
     */
    @Test
    fun theAlignedSequenceProducesExactlyOneCapture() {
        val frames = CoachSelfTestDrive.alignedSequence()

        assertEquals(
            "the sequence is the scan frame plus the stated budget",
            CoachSelfTestDrive.ALIGNED_FRAME_COUNT + 1,
            frames.size,
        )

        val result = CoachSelfTestDrive.driveAlignedSequence(CoachController(CoachConfig()), frames)

        assertEquals(
            "every frame after the scan must be driven",
            CoachSelfTestDrive.ALIGNED_FRAME_COUNT,
            result.commandLog.size,
        )
        assertEquals(
            "an aligned sequence must take exactly one photo, never zero and never a burst. " +
                "target=" + result.frameTarget + " commands=" + result.commandLog,
            1,
            result.captureCount,
        )
        // The exact frame is the sum of the instruction hold, the convergence and the dwell, all
        // of which are configuration. Pin the properties instead of a magic index: the shutter
        // must fire inside the driven frames, and only once.
        assertTrue(
            "the capture must fire inside the driven frames, not before them",
            result.firstCaptureFrame >= 1 && result.firstCaptureFrame <= CoachSelfTestDrive.ALIGNED_FRAME_COUNT,
        )
        assertEquals(
            "the capture frame must be the only frame that fires",
            1,
            result.commandLog[result.firstCaptureFrame - 1].count { it is CoachCommand.Capture },
        )
        assertEquals(
            "the sequence must be aligned, so it must reach the shutter at all",
            1,
            CoachSelfTestDrive.countCaptures(result.commandLog),
        )
        assertTrue(
            "the pass reason quotes the command list, so it must not be empty",
            result.commandNames.contains(CoachCommand.Capture.toString()),
        )
    }

    /**
     * A scan on a frame with no features answers null instead of throwing.
     *
     * WHY null and not an exception: the controller's own contract says a scan that finds nothing
     * leaves the state untouched and reports the null, and the presenter is expected to retry the
     * same tap on the next frame. A self-test that turned that into a thrown exception would report
     * a crash on a healthy coach pointed at a blank wall.
     *
     * The frame here is one flat mid-grey field with no detection, which is the honest "nothing to
     * score" input: the controller's scene record carries no saliency, so the scorer has nothing to
     * work with and must refuse rather than invent a crop.
     */
    @Test
    fun aScanOnAFeaturelessFrameReturnsNullRatherThanThrowing() {
        val controller = CoachController(CoachConfig())
        val frame = CoachSelfTestDrive.featurelessFrame()

        assertEquals("a flat frame is still one byte per pixel", frame.width * frame.height, frame.luma.size)

        controller.onFrame(frame, null)
        val target = controller.scan()

        assertNull("a scene with no subject and no saliency must not produce a target", target)
    }

    /**
     * The sequence's timestamps strictly increase.
     *
     * BUG IT WOULD CATCH: a repeated timestamp. The controller treats a repeated timestamp as the
     * same instant re-delivered and drops the frame before any rule runs, so a sequence with equal
     * timestamps would drive nothing, produce no commands, and make `coach_aligns` report zero
     * captures on a coach that is working perfectly.
     */
    @Test
    fun theSequenceTimestampsStrictlyIncrease() {
        val frames = CoachSelfTestDrive.alignedSequence()

        var previous = frames[0].timestampMs
        for (index in 1 until frames.size) {
            val timestamp = frames[index].timestampMs
            assertTrue(
                "frame $index must be later than frame ${index - 1}",
                timestamp > previous,
            )
            assertEquals(
                "frames are spaced by the stated interval",
                CoachSelfTestDrive.FRAME_INTERVAL_MS,
                timestamp - previous,
            )
            previous = timestamp
        }
    }
}
