package app.sightline.feature_camera

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FloorTest {
    /** What the weight sensor says when the top of the phone leans away from the user's face by so much: the camera looks down. */
    private fun lookingDown(degrees: Float): Hold {
        val a = degrees * PI.toFloat() / 180
        val matrix = FloatArray(9)
        assertTrue(levelled(floatArrayOf(0f, 9.81f * cos(a), 9.81f * sin(a)), matrix))
        return Hold(matrix)
    }

    private val lens = Lens(1000f, 500f, 900f)

    @Test
    fun `looking 20 degrees down, the middle of the picture is where the sums say`() {
        val hold = lookingDown(20f)
        val answer = Floor.spot(lens.ray(500f, 900f), hold.up, 0.5f) as Floor.Answer.Spot
        // 1.3 m / tan 20 = 3.57 m.
        assertEquals(3.57f, answer.distance, 0.01f)
        assertEquals(1.786f, answer.walk, 0.01f)
        // Halfway is 36.05 degrees down: 16.05 below the middle.
        val middle = answer.ring.reduce(Vec::plus) * (1f / answer.ring.size)
        val (x, y) = lens.show(middle)!!
        assertEquals(500f, x, 0.5f)
        assertEquals(900f + 1000f * 0.2877f, y, 1f)
    }

    @Test
    fun `no floor above the horizon, and nothing far away`() {
        assertEquals(Floor.Answer.NotFloor, Floor.spot(lens.ray(500f, 100f), lookingDown(10f).up, 0.5f))
        assertTrue(Floor.spot(lens.ray(500f, 900f), lookingDown(3f).up, 0.5f) is Floor.Answer.TooFar)
    }

    @Test
    fun `the place stays where it is when the phone is tipped further down`() {
        val before = lookingDown(15f)
        val after = lookingDown(40f)
        val world = before.world(lens.ray(620f, 1000f))
        val one = Floor.spot(before.seen(world), before.up, 0.5f) as Floor.Answer.Spot
        val two = Floor.spot(after.seen(world), after.up, 0.5f) as Floor.Answer.Spot
        assertEquals(one.distance, two.distance, 0.01f)
        val (a, b) = one.ring[7] to two.ring[7]
        assertTrue((before.world(a) - after.world(b)).length < 0.01f)
        // Tipped down, it shows further up.
        assertTrue(lens.show(b)!!.second < lens.show(a)!!.second)
    }

    @Test
    fun `tapping again after walking counts down to there`() {
        val hold = lookingDown(12f)
        fun at(metres: Float): Floor.Answer.Spot {
            // The ray to the floor that far away, straight ahead.
            val down = kotlin.math.atan(Floor.HELD_AT_M / metres) - 12 * PI.toFloat() / 180
            return Floor.spot(lens.ray(500f, 900f + 1000f * kotlin.math.tan(down)), hold.up, 0.5f, if (metres == 10f) null else 5f) as Floor.Answer.Spot
        }
        assertEquals(5f, at(10f).walk, 0.02f)
        assertEquals(2.5f, at(7.5f).walk, 0.02f)
        assertEquals(0f, at(5f).walk, 0.02f)
        assertEquals("never backwards", 0f, at(4f).walk, 0f)
    }

    @Test
    fun `strange lens facts are not believed`() {
        assertTrue(Lens.isSane(0.908f))
        assertFalse(Lens.isSane(null))
        assertFalse(Lens.isSane(3f))
        assertFalse(Lens.isSane(0.35f))
    }
}
