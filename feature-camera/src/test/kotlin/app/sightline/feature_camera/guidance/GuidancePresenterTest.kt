package app.sightline.feature_camera.guidance

import app.sightline.coach.guidance.GuidanceState
import app.sightline.coach.guidance.GuidanceVerb
import app.sightline.coach.guidance.NormRect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the presenter's three promises: one instruction at a time, no flicker on a one-frame blip,
 * and an armed state the user cannot misread.
 */
class GuidancePresenterTest {

    private val subject = NormRect(left = 0.30f, top = 0.30f, right = 0.50f, bottom = 0.55f)

    // ---------------------------------------------------------------- one frame vs two

    @Test
    fun aSingleBlipDoesNotChangeTheCaption() {
        val presenter = GuidancePresenter()

        val first = presenter.present(state(GuidanceVerb.MOVE_LEFT))
        assertEquals("Pan right", first.instruction)

        // One frame of a different verb: held back, so the bar does not flicker.
        val blip = presenter.present(state(GuidanceVerb.MOVE_RIGHT))
        assertEquals("a one-frame blip must not reach the screen", "Pan right", blip.instruction)
        assertFalse("nothing changed on screen", blip.instructionChanged)

        // Back to the verb on screen: the blip is forgotten.
        val back = presenter.present(state(GuidanceVerb.MOVE_LEFT))
        assertEquals("Pan right", back.instruction)
    }

    @Test
    fun twoConsecutiveFramesDoChangeTheCaption() {
        val presenter = GuidancePresenter()
        presenter.present(state(GuidanceVerb.MOVE_LEFT))

        val firstOfTwo = presenter.present(state(GuidanceVerb.MOVE_RIGHT))
        assertEquals("Pan right", firstOfTwo.instruction)

        val secondOfTwo = presenter.present(state(GuidanceVerb.MOVE_RIGHT))
        assertEquals("Pan left", secondOfTwo.instruction)
        assertTrue("the caption changed on this frame", secondOfTwo.instructionChanged)
        assertEquals("the arrow must flip with the caption", ArrowDirection.LEFT, secondOfTwo.arrow)
    }

    @Test
    fun aBlipThatIsNotConsecutiveNeverReachesTheScreen() {
        val presenter = GuidancePresenter()
        presenter.present(state(GuidanceVerb.MOVE_LEFT))

        // Alternate a bad verb with the good one: never two consecutive frames, so never shown.
        repeat(4) {
            assertEquals("Pan right", presenter.present(state(GuidanceVerb.MOVE_RIGHT)).instruction)
            assertEquals("Pan right", presenter.present(state(GuidanceVerb.MOVE_LEFT)).instruction)
        }
    }

    @Test
    fun theFirstFrameIsShownImmediately() {
        val presenter = GuidancePresenter()
        assertEquals("Pan left", presenter.present(state(GuidanceVerb.MOVE_RIGHT)).instruction)
    }

    /**
     * Compose can re-evaluate a remembered value during recomposition. A re-delivered instance must
     * count as the same frame, or a single blip could satisfy the two-frame hold by accident.
     */
    @Test
    fun theSameInstanceDeliveredTwiceCountsAsOneFrame() {
        val presenter = GuidancePresenter()
        presenter.present(state(GuidanceVerb.MOVE_LEFT))

        val blip = state(GuidanceVerb.MOVE_RIGHT)
        assertEquals("Pan right", presenter.present(blip).instruction)
        assertEquals("a re-delivered instance is not a second frame", "Pan right", presenter.present(blip).instruction)
    }

    // ---------------------------------------------------------------- armed state

    @Test
    fun isArmedIsTrueOnlyForAligned() {
        GuidanceVerb.values().forEach { verb ->
            val presenter = GuidancePresenter()
            val ui = presenter.present(state(verb))
            assertEquals(
                "isArmed must be true exactly for ALIGNED, and $verb was wrong",
                verb == GuidanceVerb.ALIGNED,
                ui.isArmed,
            )
        }
    }

    @Test
    fun armingFiresExactlyOnceAndTheCaptionSaysReady() {
        val presenter = GuidancePresenter()
        presenter.present(state(GuidanceVerb.HOLD_STILL))

        // The first ALIGNED frame is held back like any other change; the second commits it.
        presenter.present(state(GuidanceVerb.ALIGNED))
        val armed = presenter.present(state(GuidanceVerb.ALIGNED))
        assertTrue(armed.isArmed)
        assertTrue("the haptic must fire on the arming frame", armed.justArmed)
        assertEquals("Ready", armed.instruction)

        val stillArmed = presenter.present(state(GuidanceVerb.ALIGNED))
        assertTrue(stillArmed.isArmed)
        assertFalse("the haptic must not fire again on a re-stated verb", stillArmed.justArmed)
    }

    @Test
    fun armingIsDelayedUntilTheVerbIsCommittedSoTheRingCannotDisagreeWithTheCaption() {
        val presenter = GuidancePresenter()
        presenter.present(state(GuidanceVerb.MOVE_LEFT))

        // One frame of ALIGNED is a blip: the caption still says pan right, so the ring stays grey.
        val blip = presenter.present(state(GuidanceVerb.ALIGNED))
        assertEquals("Pan right", blip.instruction)
        assertFalse("the shutter must not arm while the bar asks for a pan", blip.isArmed)
        assertFalse(blip.justArmed)

        // Two frames: the bar says Ready and the ring turns green on the same frame.
        val committed = presenter.present(state(GuidanceVerb.ALIGNED))
        assertEquals("Ready", committed.instruction)
        assertTrue(committed.isArmed)
        assertTrue(committed.justArmed)
    }

    @Test
    fun aOneFrameDropoutDoesNotDisarmTheShutter() {
        val presenter = GuidancePresenter()
        presenter.present(state(GuidanceVerb.ALIGNED))

        val blip = presenter.present(state(GuidanceVerb.MOVE_LEFT))
        assertTrue("a one-frame wobble must not make the shutter ring strobe", blip.isArmed)
        assertEquals("Ready", blip.instruction)

        val recovered = presenter.present(state(GuidanceVerb.ALIGNED))
        assertTrue(recovered.isArmed)
        assertFalse("the ring never went grey, so nothing re-armed", recovered.justArmed)
    }

    // ---------------------------------------------------------------- the box

    @Test
    fun subjectLostClearsTheBox() {
        val presenter = GuidancePresenter()
        val tracking = presenter.present(state(GuidanceVerb.MOVE_LEFT))
        assertNotNull("a tracked subject is bracketed", tracking.guideBox)

        // The box goes on the first lost frame: it is geometry, and there is no geometry to draw.
        val lost = presenter.present(state(GuidanceVerb.SUBJECT_LOST))
        assertNull("a lost subject must not be bracketed", lost.guideBox)
        assertEquals("the caption is still held on the first lost frame", "Pan right", lost.instruction)

        // Two consecutive lost frames also replace the caption with the re-aim prompt.
        val lostCommitted = presenter.present(state(GuidanceVerb.SUBJECT_LOST))
        assertNull(lostCommitted.guideBox)
        assertEquals("Point at your subject", lostCommitted.instruction)

        // Committed: the box comes back with the next tracked verb.
        val found = presenter.present(state(GuidanceVerb.MOVE_LEFT))
        assertNotNull("the box returns once the subject is tracked again", found.guideBox)
    }

    @Test
    fun aLostFrameNeverBracketsItsPlaceholderRect() {
        val presenter = GuidancePresenter()
        val lost = presenter.present(state(GuidanceVerb.SUBJECT_LOST))
        assertNull(lost.guideBox)
    }

    @Test
    fun aNonFiniteBoxIsNotBracketed() {
        val presenter = GuidancePresenter()
        val broken = NormRect(
            left = Float.NaN,
            top = 0.1f,
            right = 0.4f,
            bottom = 0.5f,
        )
        val ui = presenter.present(state(GuidanceVerb.MOVE_LEFT, subject = broken))
        assertNull("a NaN rect must not reach a draw call", ui.guideBox)
    }

    @Test
    fun theBoxTracksTheSubjectEvenWhileTheCaptionIsHeld() {
        val presenter = GuidancePresenter()
        presenter.present(state(GuidanceVerb.MOVE_LEFT, subject = subject))

        val moved = NormRect(left = 0.40f, top = 0.30f, right = 0.60f, bottom = 0.55f)
        val blip = presenter.present(state(GuidanceVerb.MOVE_RIGHT, subject = moved))
        assertEquals("the caption is held", "Pan right", blip.instruction)
        assertEquals("the box is geometry, not an instruction, so it keeps up", moved, blip.guideBox)
    }

    // ---------------------------------------------------------------- numbers and hints

    /**
     * `GuidanceState` guarantees its deltas belong to its verb. While a verb is held back, the
     * incoming deltas belong to the verb that is NOT on screen, so the hint must not be recomputed
     * from them — the same class of disagreement that made a closed-loop controller overshoot.
     */
    @Test
    fun aHeldCaptionDoesNotBorrowTheNewFramesNumbers() {
        val presenter = GuidancePresenter()
        val close = presenter.present(state(GuidanceVerb.MOVE_LEFT, deltaCx = 0.01f))
        assertEquals("Almost there", close.progressHint)

        val held = presenter.present(state(GuidanceVerb.MOVE_RIGHT, deltaCx = 0.45f))
        assertEquals("Pan right", held.instruction)
        assertEquals("the hint must stay with the caption it belongs to", "Almost there", held.progressHint)
    }

    @Test
    fun theProgressHintFollowsTheMagnitudeOfTheError() {
        val presenter = GuidancePresenter()
        assertEquals("Almost there", presenter.present(state(GuidanceVerb.MOVE_LEFT, deltaCx = 0.005f)).progressHint)

        val fresh = GuidancePresenter()
        assertEquals("Getting closer", fresh.present(state(GuidanceVerb.MOVE_LEFT, deltaCx = 0.08f)).progressHint)

        val far = GuidancePresenter()
        assertEquals("A way to go", far.present(state(GuidanceVerb.MOVE_LEFT, deltaCx = 0.40f)).progressHint)
    }

    @Test
    fun instructionsWithNoMagnitudeCarryNoProgressHint() {
        val verbs = listOf(
            GuidanceVerb.LEVEL_HORIZON,
            GuidanceVerb.REDUCE_EXPOSURE,
            GuidanceVerb.INCREASE_EXPOSURE,
            GuidanceVerb.HOLD_STILL,
            GuidanceVerb.ALIGNED,
            GuidanceVerb.SUBJECT_LOST,
        )
        verbs.forEach { verb ->
            val presenter = GuidancePresenter()
            assertNull("$verb has nothing to measure", presenter.present(state(verb)).progressHint)
        }
    }

    // ---------------------------------------------------------------- one instruction at a time

    @Test
    fun theUiStateCarriesExactlyOneInstruction() {
        GuidanceVerb.values().forEach { verb ->
            val presenter = GuidancePresenter()
            val ui = presenter.present(state(verb))
            assertEquals(VerbCopy.instruction(verb), ui.instruction)
            assertEquals(VerbCopy.arrowDirection(verb), ui.arrow)
            assertFalse("one caption, never a concatenation", ui.instruction.contains("\n"))
            assertFalse("one caption, never a conjunction of two hints", ui.instruction.contains(" and "))
        }
    }

    @Test
    fun aNullFrameIsIdleAndDrawsNoBox() {
        val presenter = GuidancePresenter()
        val idle = presenter.present(null)
        assertEquals("Point at your subject", idle.instruction)
        assertEquals(ArrowDirection.NONE, idle.arrow)
        assertFalse(idle.isArmed)
        assertNull(idle.guideBox)
        assertFalse(idle.instructionChanged)
    }

    @Test
    fun resetForgetsTheHeldVerb() {
        val presenter = GuidancePresenter()
        presenter.present(state(GuidanceVerb.MOVE_LEFT))
        presenter.reset()

        // Without the reset, a held verb would swallow the first frame of the new session.
        val afterReset = presenter.present(state(GuidanceVerb.ZOOM_IN))
        assertEquals("Zoom in", afterReset.instruction)
        assertFalse("a fresh session is not armed", afterReset.isArmed)
    }

    // ---------------------------------------------------------------- helpers

    private fun state(
        verb: GuidanceVerb,
        deltaCx: Float = 0.20f,
        deltaCy: Float = 0.0f,
        scaleRatio: Float = 1.0f,
        subject: NormRect = this.subject,
    ): GuidanceState = GuidanceState(
        verb = verb,
        smoothedSubject = subject,
        deltaCx = deltaCx,
        deltaCy = deltaCy,
        scaleRatio = scaleRatio,
        isAligned = verb == GuidanceVerb.ALIGNED,
        changedThisFrame = true,
    )
}
