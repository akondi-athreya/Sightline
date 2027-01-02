package app.sightline.feature_camera

import app.sightline.coach.detect.DetectRect
import app.sightline.coach.detect.Found
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/** A phone at 1.3 m, looking a little down at somebody on a flat floor. */
class StandSpotTest {
    private val focal = 0.9f
    private val whole = DetectRect.FULL

    private fun hold(down: Float): Hold {
        val a = down * PI.toFloat() / 180
        val matrix = FloatArray(9)
        levelled(floatArrayOf(0f, 9.81f * cos(a), 9.81f * sin(a)), matrix)
        return Hold(matrix)
    }

    /** Where something [height] m above the floor, [metres] away, shows from top to bottom. */
    private fun high(metres: Float, height: Float, down: Float): Float {
        val at = hold(down).let { it.seen(Vec(0f, metres, height - Floor.HELD_AT_M)) }
        return 0.5f + focal * at.y / at.z * 0.75f
    }

    private fun someone(metres: Float, down: Float, from: Float = 0f, to: Float = 1.7f, kind: String = "person") =
        Found(kind, 0.8f, DetectRect(0.42f, high(metres, to, down), 0.58f, high(metres, from, down)))

    private fun around(it: Found) = DetectRect(it.box.left - 0.05f, it.box.top - 0.05f, it.box.right + 0.05f, it.box.bottom + 0.02f)

    @Test
    fun `someone four metres away is worth walking to, and the circle counts down`() {
        val spot = StandSpot()
        val far = someone(4f, 8f)
        assertNotNull(spot.standing(listOf(far), around(far), 2f, hold(8f), focal))
        val first = spot.now(far.box, hold(8f), focal, whole)!!
        assertEquals(4f, spot.distance, 0.1f)
        assertEquals(2f, spot.walk, 0.1f)
        assertEquals(3, first.steps)
        // Walk there: the circle comes nearer and is gone at the spot.
        var last: Stand? = first
        for (i in 0..80) last = spot.now(someone(4f - 2f * minOf(1f, i / 50f), 8f).box, hold(8f), focal, whole)
        assertNull("still ${spot.walk} to go", last)
    }

    @Test
    fun `tipping the phone down leaves the circle where it is on the floor`() {
        val spot = StandSpot()
        val far = someone(4f, 5f)
        spot.standing(listOf(far), around(far), 2f, hold(5f), focal)
        val level = spot.now(far.box, hold(5f), focal, whole)!!
        assertTrue(!level.isBelow && level.ring.map { it.second }.average() > 0.8)
        // A phone shows less than the whole picture.
        assertTrue(spot.now(far.box, hold(5f), focal, DetectRect(0f, 0f, 1f, 0.8f))!!.isBelow)
        val tipped = spot.now(null, hold(30f), focal, whole)!!
        assertTrue(!tipped.isBelow)
        assertEquals(2f, spot.walk, 0.1f)
        assertTrue(abs(tipped.ring.map { it.first }.average() - 0.5) < 0.01)
    }

    @Test
    fun `it stays quiet when it can't be sure`() {
        fun asked(things: List<Found>, fit: Float = 2f, down: Float = 8f) = StandSpot().standing(things, around(things[0]), fit, hold(down), focal)
        val far = someone(4f, 8f)
        assertNotNull(asked(listOf(far)))
        assertNull("traffic", asked(listOf(far, Found("car", 0.45f, DetectRect(0.1f, 0.4f, 0.3f, 0.5f)))))
        assertNull("cut off by a table", asked(listOf(someone(4f, 8f, from = 0.85f))))
        assertNull("a cup", asked(listOf(someone(4f, 8f, to = 1f, kind = "cup"))))
        assertNull("no step to take", asked(listOf(someone(1.6f, 25f)), fit = 1.5f, down = 25f))
        assertNull("too far", asked(listOf(someone(18f, 3f)), down = 3f))
    }

    private val full = 0.626f to 0.626f

    @Test
    fun `a tap on the ground leads halfway to whatever stands there`() {
        val spot = StandSpot()
        val foot = high(6f, 0f, 8f)
        val goal = spot.tapped(emptyList(), 0.5f, foot, hold(8f), focal, whole, full)!!
        spot.start(goal, hold(8f), focal)
        assertEquals(4, spot.now(goal.subject, hold(8f), focal, whole)!!.steps)
        assertEquals(6f, spot.distance, 0.1f)
        assertEquals(3f, spot.walk, 0.1f)
        // The photo is around it, with the foot just inside.
        assertEquals(0.5f, goal.photo.cx, 0.001f)
        assertTrue(foot in goal.photo.top..goal.photo.bottom && goal.photo.bottom - foot < goal.photo.height * 0.2f)
        // A photo made half as big is there to be walked up to.
        spot.aim(4f)
        spot.now(goal.subject, hold(8f), focal, whole)
        assertEquals(4.5f, spot.walk, 0.1f)
    }

    @Test
    fun `a tap on somebody means their feet`() {
        val far = someone(6f, 8f)
        val goal = StandSpot().tapped(listOf(far), 0.5f, far.box.cy, hold(8f), focal, whole, full)!!
        assertEquals(far.box, goal.subject)
        assertTrue(goal.fit > 1.5f)
        assertEquals(far.box, StandSpot().nearby(listOf(far), hold(8f), focal, whole, full)?.subject)
    }

    @Test
    fun `every no says why`() {
        fun why(y: Float, down: Float, things: List<Found> = emptyList()): NoSpot? = StandSpot().run {
            assertNull(tapped(things, 0.5f, y, hold(down), focal, whole, full))
            why
        }
        assertEquals(NoSpot.NOT_FLOOR, why(0.2f, 5f))
        assertEquals(NoSpot.TOO_FAR, why(high(20f, 0f, 3f), 3f))
        assertEquals(NoSpot.NEAR, why(high(1.2f, 0f, 40f), 40f))
        assertEquals(NoSpot.TRAFFIC, why(0.7f, 8f, listOf(Found("car", 0.45f, DetectRect(0.1f, 0.4f, 0.3f, 0.5f)))))
        val spot = StandSpot()
        assertNull(spot.nearby(listOf(Found("cup", 0.9f, DetectRect(0.4f, 0.4f, 0.5f, 0.5f))), hold(8f), focal, whole, full))
        assertEquals(NoSpot.NOTHING_KNOWN, spot.why)
    }
}
