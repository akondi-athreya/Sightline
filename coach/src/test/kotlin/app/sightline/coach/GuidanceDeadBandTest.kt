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
 * ## What "away" means now
 *
 * The distance that matters is the RECOMMENDED FRAME's distance from the
 * viewfinder centre, not the subject's distance from a target box. The product
 * was redesigned: the frame is a crop of the live view and alignment is the
 * frame's centre reaching the viewfinder's centre. So the fixture offsets the
 * TARGET and gives the subject the same box, which makes the subject its own
 * anchor and puts the frame exactly at the target's centre - `deltaCx` is then
 * exactly the offset, with no exponential-average lag between the rule and the
 * assertion.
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
     * wide and the app stops telling a user to move while the recommended frame
     * sits visibly off-centre - the shutter then fires on a crop the app would
     * not have chosen; too narrow and it nags about framing the user cannot
     * improve, which is the chattering the tolerance exists to prevent. Neither
     * is detectable by a test whose offsets are all 0.10 or larger.
     */
    @Test
    fun thePositionDeadBandIsSevenHundredthsOnBothAxes() {
        // Outside the dead-band: a correction, whichever side the frame sits on.
        assertEquals("0.071 right of centre is outside 0.07", GuidanceVerb.MOVE_RIGHT, verbFor(-OUTSIDE))
        assertEquals("0.071 left of centre is outside 0.07", GuidanceVerb.MOVE_LEFT, verbFor(OUTSIDE))
        assertEquals("0.071 below centre is outside 0.07", GuidanceVerb.MOVE_DOWN, verbFor(0f, -OUTSIDE))
        assertEquals("0.071 above centre is outside 0.07", GuidanceVerb.MOVE_UP, verbFor(0f, OUTSIDE))

        // Inside the dead-band: hold still, whichever side the frame sits on.
        assertEquals("0.069 right of centre is inside 0.07", GuidanceVerb.HOLD_STILL, verbFor(-INSIDE))
        assertEquals("0.069 left of centre is inside 0.07", GuidanceVerb.HOLD_STILL, verbFor(INSIDE))
        assertEquals("0.069 below centre is inside 0.07", GuidanceVerb.HOLD_STILL, verbFor(0f, -INSIDE))
        assertEquals("0.069 above centre is inside 0.07", GuidanceVerb.HOLD_STILL, verbFor(0f, INSIDE))
    }

    /**
     * The first raw decision for a recommended frame [dx] right and [dy] down of
     * the viewfinder centre.
     *
     * The subject is given the same box as the target, so it is its own anchor and
     * the frame sits exactly at the target's centre: `deltaCx = -dx`, with no
     * smoothing between the fixture and the rule under test.
     */
    private fun verbFor(dx: Float, dy: Float = 0f): GuidanceVerb {
        val solver = GuidanceSolver(zoomAvailable = true, clock = { 0L })
        val box = NormRect(
            left = 0.5f + dx - TARGET_WIDTH / 2f,
            top = 0.5f + dy - TARGET_HEIGHT / 2f,
            right = 0.5f + dx + TARGET_WIDTH / 2f,
            bottom = 0.5f + dy + TARGET_HEIGHT / 2f,
        )
        val frame = GuidanceFrame(
            subject = box,
            target = box,
            rollDegrees = 0f,
            clippedHighlights = 0f,
            clippedShadows = 0f,
            timestampMs = 0L,
        )
        return solver.next(frame).verb
    }

    private companion object {
        /**
         * The recommended frame's shape: 0.40 x 0.60, the old target's extent.
         *
         * Kept because its LONG axis is the height, so the frame-realising zoom
         * is 1/0.6 and the published ratio is a real number that no size rule can
         * confuse with a distance correction.
         */
        const val TARGET_WIDTH = 0.40f
        const val TARGET_HEIGHT = 0.60f

        /** 0.071 away from the centre: outside a 0.07 dead-band. */
        const val OUTSIDE = 0.071f

        /** 0.069 away from the centre: inside a 0.07 dead-band. */
        const val INSIDE = 0.069f
    }
}
