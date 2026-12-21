package app.sightline.coach

import app.sightline.coach.guidance.GuidanceFrame
import app.sightline.coach.guidance.GuidanceSolver
import app.sightline.coach.guidance.GuidanceVerb
import app.sightline.coach.guidance.NormRect
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The framing dead-band: the single threshold that decides "hold still" versus
 * "pan left", and the one constant the audit could move without a single test
 * noticing.
 *
 * `GuidanceSolver.POSITION_TOLERANCE` is 0.07 in normalised frame units. Changing
 * it to 0.08 - a 14% change to the rule that decides whether the app tells the
 * user to move - left all 188 coach tests green, because every guidance test in
 * the suite uses an offset far from the boundary (0.10 and up). A test that only
 * ever sees `deltaCx = 0.10` cannot tell 0.07 from 0.08: both say MOVE_RIGHT.
 *
 * This test brackets the constant from both sides, so the tolerance is pinned to
 * the interval (0.069, 0.071]:
 *
 * - 0.071 away is OUTSIDE the dead-band and must produce a correction, so a
 *   tolerance raised to 0.08 (or 0.072, or anything above 0.071) fails here;
 * - 0.069 away is INSIDE the dead-band and must produce HOLD_STILL, so a
 *   tolerance lowered to 0.06 (or 0.068, or anything at or below 0.069) fails
 *   here too.
 *
 * Both axes are pinned: the same constant is used for horizontal and vertical
 * framing, and a change to one branch alone would otherwise be invisible.
 *
 * The solver is driven directly rather than through the controller because the
 * dead-band is the solver's rule. One fresh solver per case, one frame each: on
 * the first frame there is no previous instruction for the 250 ms persistence
 * gate to protect, so the verb returned IS the raw decision and no timing slack
 * is needed.
 */
class GuidanceDeadBandTest {

    /**
     * Pins `POSITION_TOLERANCE` to 0.07 on both axes.
     *
     * BUG IT WOULD CATCH: any change to the dead-band, in either direction. Too
     * wide and the app stops telling a user to move while the subject sits
     * visibly off-centre; too narrow and it nags about framing the user cannot
     * improve, which is the chattering the tolerance exists to prevent. Neither
     * is detectable by a test whose offsets are all 0.10 or larger.
     */
    @Test
    fun thePositionDeadBandIsSevenHundredthsOnBothAxes() {
        // Outside the dead-band: a correction, whichever way the subject sits.
        assertEquals("0.071 right of target is outside 0.07", GuidanceVerb.MOVE_RIGHT, verbFor(-OUTSIDE))
        assertEquals("0.071 left of target is outside 0.07", GuidanceVerb.MOVE_LEFT, verbFor(OUTSIDE))
        assertEquals("0.071 below target is outside 0.07", GuidanceVerb.MOVE_DOWN, verbFor(0f, -OUTSIDE))
        assertEquals("0.071 above target is outside 0.07", GuidanceVerb.MOVE_UP, verbFor(0f, OUTSIDE))

        // Inside the dead-band: hold still, whichever way the subject sits.
        assertEquals("0.069 right of target is inside 0.07", GuidanceVerb.HOLD_STILL, verbFor(-INSIDE))
        assertEquals("0.069 left of target is inside 0.07", GuidanceVerb.HOLD_STILL, verbFor(INSIDE))
        assertEquals("0.069 below target is inside 0.07", GuidanceVerb.HOLD_STILL, verbFor(0f, -INSIDE))
        assertEquals("0.069 above target is inside 0.07", GuidanceVerb.HOLD_STILL, verbFor(0f, INSIDE))
    }

    /**
     * The first raw decision for a subject [dx] right and [dy] down of the target.
     *
     * The subject keeps the target's size, so `scaleRatio` is exactly 1.0 and no
     * zoom rule can pre-empt the framing rule this test is about.
     */
    private fun verbFor(dx: Float, dy: Float = 0f): GuidanceVerb {
        val solver = GuidanceSolver(zoomAvailable = true, clock = { 0L })
        val frame = GuidanceFrame(
            subject = NormRect(
                left = TARGET.left + dx,
                top = TARGET.top + dy,
                right = TARGET.right + dx,
                bottom = TARGET.bottom + dy,
            ),
            target = TARGET,
            rollDegrees = 0f,
            clippedHighlights = 0f,
            clippedShadows = 0f,
            timestampMs = 0L,
        )
        return solver.next(frame).verb
    }

    private companion object {
        /** A level, unclipped target: 0.40 x 0.60, centred at (0.40, 0.50). */
        val TARGET: NormRect = NormRect(left = 0.20f, top = 0.20f, right = 0.60f, bottom = 0.80f)

        /** 0.071 away from the target: outside a 0.07 dead-band. */
        const val OUTSIDE = 0.071f

        /** 0.069 away from the target: inside a 0.07 dead-band. */
        const val INSIDE = 0.069f
    }
}
