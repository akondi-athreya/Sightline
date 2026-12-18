package app.sightline.feature_camera.guidance

import app.sightline.coach.guidance.GuidanceVerb
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

/**
 * Guards the one thing in this module that was measured going wrong.
 *
 * These tests are deliberately word-level and asymmetric: for each movement verb they assert the
 * caption contains the word describing the required PHONE motion **and** that it does not contain
 * the word describing the subject's travel. A test that only asserted "not empty", or that only
 * compared against a copy of the production strings, would pass on the exact inversion bug this
 * file exists to prevent — the bug that sent framing error 0.300 -> 1.000 -> 2.200 over three pan
 * steps in closed-loop simulation.
 */
class VerbCopyTest {

    /**
     * The four movement verbs, with the word their SUBJECT-TRAVEL name implies and the word the
     * user actually needs to read. The mapping is the inverse, and that is the whole point.
     */
    private data class Inversion(
        val verb: GuidanceVerb,
        val subjectTravelWord: String,
        val requiredPhoneMotionWord: String,
        val expectedCaption: String
    )

    private val inversions: List<Inversion> = listOf(
        Inversion(
            verb = GuidanceVerb.MOVE_RIGHT,
            subjectTravelWord = "right",
            requiredPhoneMotionWord = "left",
            expectedCaption = "Pan left",
        ),
        Inversion(
            verb = GuidanceVerb.MOVE_LEFT,
            subjectTravelWord = "left",
            requiredPhoneMotionWord = "right",
            expectedCaption = "Pan right",
        ),
        Inversion(
            verb = GuidanceVerb.MOVE_UP,
            subjectTravelWord = "up",
            requiredPhoneMotionWord = "down",
            expectedCaption = "Tilt down",
        ),
        Inversion(
            verb = GuidanceVerb.MOVE_DOWN,
            subjectTravelWord = "down",
            requiredPhoneMotionWord = "up",
            expectedCaption = "Tilt up",
        ),
    )

    // ---------------------------------------------------------------- the inversion, all four

    @Test
    fun moveRightSubjectTravelsRight_soCopySaysPanLeftAndNeverSaysRight() {
        val caption = VerbCopy.instruction(GuidanceVerb.MOVE_RIGHT).lowercase(Locale.ROOT)

        assertEquals("Pan left", VerbCopy.instruction(GuidanceVerb.MOVE_RIGHT))
        assertTrue(
            "MOVE_RIGHT means the subject travels right, so the user must pan left; got '$caption'",
            caption.contains("left"),
        )
        assertFalse(
            "MOVE_RIGHT copy must not tell the user to go right: the phone goes the other way; " +
                "got '$caption'",
            caption.contains("right"),
        )
    }

    @Test
    fun moveLeftSubjectTravelsLeft_soCopySaysPanRightAndNeverSaysLeft() {
        val caption = VerbCopy.instruction(GuidanceVerb.MOVE_LEFT).lowercase(Locale.ROOT)

        assertEquals("Pan right", VerbCopy.instruction(GuidanceVerb.MOVE_LEFT))
        assertTrue("MOVE_LEFT must ask the user to pan right; got '$caption'", caption.contains("right"))
        assertFalse("MOVE_LEFT copy must not say left; got '$caption'", caption.contains("left"))
    }

    @Test
    fun moveUpSubjectTravelsUp_soCopySaysTiltDownAndNeverSaysUp() {
        val caption = VerbCopy.instruction(GuidanceVerb.MOVE_UP).lowercase(Locale.ROOT)

        assertEquals("Tilt down", VerbCopy.instruction(GuidanceVerb.MOVE_UP))
        assertTrue("MOVE_UP must ask the user to tilt down; got '$caption'", caption.contains("down"))
        assertFalse("MOVE_UP copy must not say up; got '$caption'", caption.contains("up"))
    }

    @Test
    fun moveDownSubjectTravelsDown_soCopySaysTiltUpAndNeverSaysDown() {
        val caption = VerbCopy.instruction(GuidanceVerb.MOVE_DOWN).lowercase(Locale.ROOT)

        assertEquals("Tilt up", VerbCopy.instruction(GuidanceVerb.MOVE_DOWN))
        assertTrue("MOVE_DOWN must ask the user to tilt up; got '$caption'", caption.contains("up"))
        assertFalse("MOVE_DOWN copy must not say down; got '$caption'", caption.contains("down"))
    }

    /** The same four assertions again as one table-driven sweep, so a fifth axis cannot slip in. */
    @Test
    fun everyMovementVerb_invertsItsSubjectTravelWord() {
        assertEquals("the table must cover exactly the four movement verbs", 4, inversions.size)
        inversions.forEach { inversion ->
            val caption = VerbCopy.instruction(inversion.verb).lowercase(Locale.ROOT)
            assertEquals(
                "unexpected caption for ${inversion.verb}",
                inversion.expectedCaption,
                VerbCopy.instruction(inversion.verb),
            )
            assertTrue(
                "${inversion.verb}: expected the phone-motion word '${inversion.requiredPhoneMotionWord}'",
                caption.contains(inversion.requiredPhoneMotionWord),
            )
            assertFalse(
                "${inversion.verb}: must not contain the subject-travel word " +
                    "'${inversion.subjectTravelWord}'; got '$caption'",
                caption.contains(inversion.subjectTravelWord),
            )
        }
    }

    /**
     * The failure mode this module shipped once: an arrow and a caption that both follow the verb.
     * No caption may be phrased as "Move ...", because "move" is the solver's vocabulary, not the
     * user's action.
     */
    @Test
    fun noCaptionUsesTheSolversMoveVocabulary() {
        GuidanceVerb.values().forEach { verb ->
            val caption = VerbCopy.instruction(verb).lowercase(Locale.ROOT)
            assertFalse("${verb} copy talks about the subject, not the phone: '$caption'", caption.contains("move"))
        }
    }

    // ---------------------------------------------------------------- every verb, budget, shape

    @Test
    fun everyVerbHasANonEmptyInstruction() {
        GuidanceVerb.values().forEach { verb ->
            val caption = VerbCopy.instruction(verb)
            assertTrue("${verb} has no instruction", caption.isNotEmpty())
            assertTrue("${verb} instruction is blank", caption.isNotBlank())
        }
    }

    /**
     * One line at 2x font scale. The budget is checked against the constant rather than a literal,
     * so raising it is a deliberate edit that has to be justified here too.
     */
    @Test
    fun everyInstructionFitsTheOneLineBudget() {
        assertEquals("the stated budget is 28 characters; see VerbCopy.MAX_INSTRUCTION_LENGTH", 28, VerbCopy.MAX_INSTRUCTION_LENGTH)
        GuidanceVerb.values().forEach { verb ->
            val caption = VerbCopy.instruction(verb)
            assertTrue(
                "${verb} instruction is ${caption.length} characters, budget is " +
                    "${VerbCopy.MAX_INSTRUCTION_LENGTH}: '$caption'",
                caption.length <= VerbCopy.MAX_INSTRUCTION_LENGTH,
            )
        }
    }

    @Test
    fun everyInstructionIsASingleLine() {
        GuidanceVerb.values().forEach { verb ->
            val caption = VerbCopy.instruction(verb)
            assertFalse("${verb} instruction contains a newline: '$caption'", caption.contains("\n"))
            assertFalse("${verb} instruction contains a carriage return: '$caption'", caption.contains("\r"))
            assertEquals(
                "${verb} instruction has stray whitespace: '$caption'",
                caption.trim(),
                caption,
            )
        }
    }

    // ---------------------------------------------------------------- arrows

    @Test
    fun arrowPointsWhereThePhoneMustGo() {
        assertEquals(ArrowDirection.LEFT, VerbCopy.arrowDirection(GuidanceVerb.MOVE_RIGHT))
        assertEquals(ArrowDirection.RIGHT, VerbCopy.arrowDirection(GuidanceVerb.MOVE_LEFT))
        assertEquals(ArrowDirection.DOWN, VerbCopy.arrowDirection(GuidanceVerb.MOVE_UP))
        assertEquals(ArrowDirection.UP, VerbCopy.arrowDirection(GuidanceVerb.MOVE_DOWN))
    }

    /**
     * The arrow is the inverse of the verb's subject travel, for every movement verb, expressed as
     * a comparison against [subjectTravelDirection] rather than against the production constants —
     * so an implementation that inverts both the arrow and the table cannot pass.
     */
    @Test
    fun arrowIsTheInverseOfSubjectTravelForAllFourDirections() {
        inversions.forEach { inversion ->
            val travel = subjectTravelDirection(inversion.verb)
            val arrow = VerbCopy.arrowDirection(inversion.verb)
            assertEquals(
                "${inversion.verb}: the arrow must point opposite to the subject's travel ($travel)",
                oppositeOf(travel),
                arrow,
            )
        }
    }

    @Test
    fun arrowIsNoneForEveryInstructionThatIsNotAMovement() {
        val nonDirectional = listOf(
            GuidanceVerb.ZOOM_IN,
            GuidanceVerb.ZOOM_OUT,
            GuidanceVerb.STEP_CLOSER,
            GuidanceVerb.STEP_BACK,
            GuidanceVerb.LEVEL_HORIZON,
            GuidanceVerb.REDUCE_EXPOSURE,
            GuidanceVerb.INCREASE_EXPOSURE,
            GuidanceVerb.HOLD_STILL,
            GuidanceVerb.ALIGNED,
            GuidanceVerb.SUBJECT_LOST,
        )
        nonDirectional.forEach { verb ->
            assertEquals("${verb} is not a movement, so it must draw no arrow", ArrowDirection.NONE, VerbCopy.arrowDirection(verb))
        }
    }

    /**
     * TILT_UP / TILT_DOWN name phone motion already (the enum documents them as pitch guidance, and
     * a subject-travel reading would duplicate MOVE_UP / MOVE_DOWN). They are therefore NOT
     * inverted, and the arrow matches the verb.
     */
    @Test
    fun tiltVerbsArePhoneMotionAlreadyAndAreNotInverted() {
        assertEquals(ArrowDirection.UP, VerbCopy.arrowDirection(GuidanceVerb.TILT_UP))
        assertEquals(ArrowDirection.DOWN, VerbCopy.arrowDirection(GuidanceVerb.TILT_DOWN))
        assertEquals("Tilt up", VerbCopy.instruction(GuidanceVerb.TILT_UP))
        assertEquals("Tilt down", VerbCopy.instruction(GuidanceVerb.TILT_DOWN))
    }

    // ---------------------------------------------------------------- helpers

    /** The direction the SUBJECT travels in the frame for a movement verb, as the solver means it. */
    private fun subjectTravelDirection(verb: GuidanceVerb): ArrowDirection = when (verb) {
        GuidanceVerb.MOVE_LEFT -> ArrowDirection.LEFT
        GuidanceVerb.MOVE_RIGHT -> ArrowDirection.RIGHT
        GuidanceVerb.MOVE_UP -> ArrowDirection.UP
        GuidanceVerb.MOVE_DOWN -> ArrowDirection.DOWN
        else -> throw AssertionError("$verb is not a subject-travel verb")
    }

    private fun oppositeOf(direction: ArrowDirection): ArrowDirection = when (direction) {
        ArrowDirection.LEFT -> ArrowDirection.RIGHT
        ArrowDirection.RIGHT -> ArrowDirection.LEFT
        ArrowDirection.UP -> ArrowDirection.DOWN
        ArrowDirection.DOWN -> ArrowDirection.UP
        ArrowDirection.NONE -> ArrowDirection.NONE
    }
}
