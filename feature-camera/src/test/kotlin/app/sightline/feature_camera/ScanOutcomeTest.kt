package app.sightline.feature_camera

import app.sightline.coach.CoachMode
import app.sightline.coach.detect.DetectRect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The "nothing worth framing here" state, asserted without a phone.
 *
 * WHY these tests exist: the defect was not a crash and not a wrong box - it was silence. A scan that found
 * nothing retried three times and then left the screen exactly as it had been, so a user could not tell a
 * tap that failed from a tap that never landed. The fix is only worth anything if the derivation that
 * decides what the caption says is checked independently of Compose, which is what this file does: it calls
 * the same pure functions `CoachViewModel` publishes through and `ViewfinderScreen` draws from.
 */
class ScanOutcomeTest {

    /** A plausible drawable target, in normalised screen space. */
    private val target = DetectRect(left = 0.20f, top = 0.25f, right = 0.60f, bottom = 0.70f)

    // ---- The four outcomes ----------------------------------------------------------------------

    /**
     * A scan that finished with nothing is a value with a reason, not an absence.
     *
     * This is the requirement in the owner's words: "if it didn't identify any aesthetic thing in the
     * photo frame, it has to show me something". A `null` target cannot say that; this value can.
     */
    @Test
    fun scanThatFindsNothingYieldsNothingWorthFramingWithAReason() {
        val outcome = scanOutcomeOf(
            mode = CoachMode.OFF,
            targetRect = null,
            scanInFlight = false,
            emptyReason = NOTHING_REASON_NO_SCENE,
        )

        assertTrue(
            "expected NothingWorthFraming, was $outcome",
            outcome is ScanOutcome.NothingWorthFraming,
        )
        val reason = (outcome as ScanOutcome.NothingWorthFraming).reason
        assertTrue("the reason must not be blank, was '$reason'", reason.isNotBlank())
    }

    /** Every give-up reason the bridge can record is non-blank, so none of them is a silent failure. */
    @Test
    fun everyRecordedReasonIsNonBlank() {
        val reasons = listOf(
            NOTHING_REASON_NO_SCENE,
            NOTHING_REASON_NO_GEOMETRY,
            NOTHING_REASON_STALE,
            NOTHING_REASON_NO_FRAMES,
        )

        for (reason in reasons) {
            assertTrue("reason '$reason' must not be blank", reason.isNotBlank())
            val outcome = scanOutcomeOf(
                mode = CoachMode.OFF,
                targetRect = null,
                scanInFlight = false,
                emptyReason = reason,
            )
            assertEquals(ScanOutcome.NothingWorthFraming(reason), outcome)
        }
    }

    /**
     * A scan in flight is [ScanOutcome.Scanning] - including over a stale target, because the sparkle has
     * to look busy for the whole of the tap that is being worked on, not for the frame before it.
     */
    @Test
    fun scanInFlightYieldsScanning() {
        assertEquals(
            ScanOutcome.Scanning,
            scanOutcomeOf(
                mode = CoachMode.OFF,
                targetRect = null,
                scanInFlight = true,
                emptyReason = null,
            ),
        )
        assertEquals(
            "a scan over the previous target is still busy",
            ScanOutcome.Scanning,
            scanOutcomeOf(
                mode = CoachMode.WATCHING,
                targetRect = target,
                scanInFlight = true,
                emptyReason = null,
            ),
        )
    }

    /** A scan that produced a frame is [ScanOutcome.Found], whatever the mode it settled into. */
    @Test
    fun foundFrameYieldsFound() {
        val modes = listOf(
            CoachMode.WATCHING,
            CoachMode.GUIDING,
            CoachMode.ARMED,
            CoachMode.CAPTURING,
        )

        for (mode in modes) {
            assertEquals(
                "mode $mode with a target is a found frame",
                ScanOutcome.Found,
                scanOutcomeOf(
                    mode = mode,
                    targetRect = target,
                    scanInFlight = false,
                    emptyReason = null,
                ),
            )
        }
    }

    /**
     * A coach holding a frame it could not project is still [ScanOutcome.Found].
     *
     * WHY: the missing bracket is the overlay's bug, and drawing "nothing worth framing here" over a target
     * the coach is holding would replace the old silence with a new lie.
     */
    @Test
    fun coachHoldingAFrameIsFoundEvenWithoutADrawableRect() {
        assertEquals(
            ScanOutcome.Found,
            scanOutcomeOf(
                mode = CoachMode.GUIDING,
                targetRect = null,
                scanInFlight = false,
                emptyReason = null,
            ),
        )
    }

    /** Nothing asked for yet is [ScanOutcome.Idle], so the caption line says nothing at all. */
    @Test
    fun noScanYetIsIdle() {
        assertEquals(
            ScanOutcome.Idle,
            scanOutcomeOf(
                mode = CoachMode.OFF,
                targetRect = null,
                scanInFlight = false,
                emptyReason = null,
            ),
        )
    }

    // ---- The message clears on a new scan -------------------------------------------------------

    /**
     * A new tap clears the message before the work starts.
     *
     * The bridge does this by clearing the recorded reason and setting the in-flight flag in `scan()`, which
     * is exactly what this test models: the same four inputs the next publish would read.
     */
    @Test
    fun theMessageClearsOnANewScan() {
        val afterFailure = scanOutcomeOf(
            mode = CoachMode.OFF,
            targetRect = null,
            scanInFlight = false,
            emptyReason = NOTHING_REASON_NO_SCENE,
        )
        assertTrue(afterFailure is ScanOutcome.NothingWorthFraming)
        assertEquals(NOTHING_WORTH_FRAMING_COPY, scanOutcomeCaption(afterFailure))

        val onNewTap = scanOutcomeOf(
            mode = CoachMode.OFF,
            targetRect = null,
            scanInFlight = true,
            emptyReason = null,
        )
        assertEquals(ScanOutcome.Scanning, onNewTap)
        assertNull("the message must be gone the moment a new scan starts", scanOutcomeCaption(onNewTap))

        val found = scanOutcomeOf(
            mode = CoachMode.WATCHING,
            targetRect = target,
            scanInFlight = false,
            emptyReason = null,
        )
        assertEquals(ScanOutcome.Found, found)
        assertNull(scanOutcomeCaption(found))
    }

    // ---- The copy -------------------------------------------------------------------------------

    /**
     * The caption is the specified sentence, and it fits the one line the row has.
     *
     * Two halves, both required. The sentence is the owner's copy - "nothing worth framing here" plus one
     * clause saying what to do - so it is pinned exactly rather than matched loosely. And the caption row is
     * `maxLines = 1` with an ellipsis, so a sentence that overflows loses its ending, which for this copy is
     * the half that tells the user to try another angle.
     *
     * The width check uses the same estimate the screen's fit rule uses (14sp, 0.5 em mean advance) against
     * the narrowest reference device the framed spec names: a 360 dp phone minus the caption row's 12 dp
     * padding on each side.
     */
    @Test
    fun theCaptionIsExactlyTheSpecifiedSentenceAndFitsOneLine() {
        val outcome = ScanOutcome.NothingWorthFraming(NOTHING_REASON_NO_SCENE)

        assertEquals("Nothing worth framing here. Try another angle.", scanOutcomeCaption(outcome))
        assertEquals("Nothing worth framing here. Try another angle.", NOTHING_WORTH_FRAMING_COPY)

        val availableWidthDp = 360f - 2 * 12f
        assertTrue(
            "the caption is ${captionWidthDp(NOTHING_WORTH_FRAMING_COPY)} dp wide, " +
                "which does not fit $availableWidthDp dp",
            captionFitsOneLine(NOTHING_WORTH_FRAMING_COPY, availableWidthDp),
        )
    }

    /** Only [ScanOutcome.NothingWorthFraming] puts anything on the caption line. */
    @Test
    fun onlyTheNothingOutcomeSpeaks() {
        assertNull(scanOutcomeCaption(ScanOutcome.Idle))
        assertNull(scanOutcomeCaption(ScanOutcome.Scanning))
        assertNull(scanOutcomeCaption(ScanOutcome.Found))
        assertFalse(
            scanOutcomeCaption(ScanOutcome.NothingWorthFraming(NOTHING_REASON_STALE)).isNullOrBlank(),
        )
    }

    // ---- The retry budget -----------------------------------------------------------------------

    /**
     * A scan that fails every attempt ends on [ScanOutcome.NothingWorthFraming] - never on [ScanOutcome.Idle].
     *
     * This is the defect written as an assertion. The old code retried three times and then returned with
     * the UI state untouched, which is `Idle` by another name: the screen did not change and the user was
     * left tapping a sparkle that seemed dead. Every attempt but the last keeps the sparkle busy.
     */
    @Test
    fun aScanThatFailsEveryRetryEndsOnNothingWorthFramingNeverIdle() {
        val maxAttempts = 3

        for (attempt in 1 until maxAttempts) {
            assertEquals(
                "attempt $attempt of $maxAttempts still leaves the scan running",
                ScanOutcome.Scanning,
                scanOutcomeAfterFailedAttempt(attemptsUsed = attempt, maxAttempts = maxAttempts),
            )
        }

        val last = scanOutcomeAfterFailedAttempt(attemptsUsed = maxAttempts, maxAttempts = maxAttempts)
        assertTrue("the last attempt must end the scan, was $last", last is ScanOutcome.NothingWorthFraming)
        assertNotEquals("a failed scan may never go quiet", ScanOutcome.Idle, last)
        assertTrue((last as ScanOutcome.NothingWorthFraming).reason.isNotBlank())
        assertEquals(NOTHING_WORTH_FRAMING_COPY, scanOutcomeCaption(last))
    }

    // ---- The state object -----------------------------------------------------------------------

    /**
     * A `CoachUiState` built without an outcome is idle, and copying one keeps the outcome it had.
     *
     * WHY: the default is what keeps every existing construction - the other tests included - compiling and
     * meaning what it meant, and the copy is how the bridge re-derives the outcome when the state is written
     * from the UI thread on a refused tap.
     */
    @Test
    fun coachUiStateCarriesTheOutcome() {
        assertEquals(ScanOutcome.Idle, CoachUiState.Idle.scanOutcome)

        val failed = CoachUiState.Idle.copy(
            scanOutcome = ScanOutcome.NothingWorthFraming(NOTHING_REASON_NO_FRAMES),
        )
        assertEquals(
            ScanOutcome.NothingWorthFraming(NOTHING_REASON_NO_FRAMES),
            failed.scanOutcome,
        )
        assertEquals(
            "the copy must not disturb the rest of the state",
            CoachUiState.Idle.mode,
            failed.mode,
        )
    }
}
