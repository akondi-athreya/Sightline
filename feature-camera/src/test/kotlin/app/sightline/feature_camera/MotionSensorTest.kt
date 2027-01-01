package app.sightline.feature_camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.cos
import kotlin.math.sin

class MotionSensorTest {

    /** Turns the phone for real: a point in the world, a rotated phone, and a pinhole camera. */
    private fun seenAt(point: DoubleArray, turn: PhoneTurn, front: Boolean, reach: Double): Pair<Double, Double> {
        // World to phone: the opposite turn, one axis at a time (fine for small turns).
        var (x, y, z) = point
        fun spin(angle: Double, a: Double, b: Double) = Pair(a * cos(angle) + b * sin(angle), -a * sin(angle) + b * cos(angle))
        spin(turn.x.toDouble(), y, z).let { y = it.first; z = it.second }
        spin(turn.y.toDouble(), z, x).let { z = it.first; x = it.second }
        spin(turn.z.toDouble(), x, y).let { x = it.first; y = it.second }
        // The back camera looks away from the user (-z) with x to its right; the front one looks at
        // the user (+z) and sees the phone's right on its left.
        val depth = if (front) z else -z
        val right = if (front) -x else x
        return Pair(reach * right / depth, -reach * y / depth)
    }

    @Test
    fun `the picture moves the way a real camera's would, on both cameras`() {
        val reach = 80.0
        for (front in listOf(false, true)) for (turn in listOf(
            PhoneTurn(0.03f, 0f, 0f),
            PhoneTurn(0f, 0.03f, 0f),
            PhoneTurn(0f, 0f, 0.05f),
            PhoneTurn(-0.02f, 0.015f, 0.03f),
        )) {
            val ahead = if (front) 10.0 else -10.0
            val point = doubleArrayOf(1.0, 0.6, ahead)
            val before = seenAt(point, PhoneTurn(0f, 0f, 0f), front, reach)
            val after = seenAt(point, turn, front, reach)
            val shift = turn.shift(reach.toFloat(), front)
            assertEquals("$front $turn", after.first.toFloat(), shift.mapX(before.first.toFloat(), before.second.toFloat()), 0.15f)
            assertEquals("$front $turn", after.second.toFloat(), shift.mapY(before.first.toFloat(), before.second.toFloat()), 0.15f)
        }
    }

    @Test
    fun `turns add up over the time between two pictures`() {
        val log = TurnLog()
        for (i in 0..100) log.add(i * 5_000_000L, 0.1f, 0.5f, 0f)
        val turn = log.between(33_000_000L, 66_000_000L)!!
        assertEquals(0.5f * 0.033f, turn.y, 1e-5f)
        assertEquals(0.1f * 0.033f, turn.x, 1e-5f)
        assertNull("before the log starts", log.between(-5L, 10_000_000L))
        assertNull("long after it ends", log.between(600_000_000L, 633_000_000L))
        assertTrue(log.between(480_000_000L, 510_000_000L) != null)
    }
}
