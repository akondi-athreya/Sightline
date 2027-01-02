package app.sightline.feature_camera

import kotlin.math.PI
import kotlin.math.atan
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/** A direction or a place in metres. Seen from the camera: right, down, ahead. */
internal data class Vec(val x: Float, val y: Float, val z: Float) {
    operator fun plus(o: Vec) = Vec(x + o.x, y + o.y, z + o.z)
    operator fun minus(o: Vec) = Vec(x - o.x, y - o.y, z - o.z)
    operator fun times(k: Float) = Vec(x * k, y * k, z * k)
    infix fun dot(o: Vec) = x * o.x + y * o.y + z * o.z
    fun cross(o: Vec) = Vec(y * o.z - z * o.y, z * o.x - x * o.z, x * o.y - y * o.x)
    val length get() = sqrt(this dot this)
    fun unit() = this * (1f / length)
}

/** The shown picture: focal length and middle, all in its own pixels. */
internal data class Lens(val focal: Float, val middleX: Float, val middleY: Float) {
    fun ray(x: Float, y: Float) = Vec((x - middleX) / focal, (y - middleY) / focal, 1f)

    /** Where a place shows, or null when it is behind the camera. */
    fun show(at: Vec): Pair<Float, Float>? =
        if (at.z < 0.05f) null else (middleX + focal * at.x / at.z) to (middleY + focal * at.y / at.z)

    companion object {
        /** @param reach focal length as a share of the upright picture's width, before any zoom. */
        fun isSane(reach: Float?): Boolean {
            if (reach == null || reach <= 0f) return false
            // The long side of a 3:4 picture.
            return 2 * atan(2f / 3f / reach) * 180 / PI in 50.0..95.0
        }
    }
}

/** Flat floor, a phone held at a guessed height, and a tap where the subject meets the floor. */
internal object Floor {
    /** Measured in test clips: 1.03 to 1.51 m. Only the steps depend on it, not the place on screen. */
    const val HELD_AT_M = 1.3f
    const val STEP_M = 0.7f
    const val FURTHEST_M = 15f
    private const val RING_M = 0.35f

    sealed interface Answer {
        /** @property ring the circle on the floor, and its [middle], seen from the camera. */
        data class Spot(val ring: List<Vec>, val middle: Vec, val distance: Float, val walk: Float) : Answer

        /** The tap was at the horizon or above it. */
        data object NotFloor : Answer
        data class TooFar(val distance: Float) : Answer
    }

    /**
     * @param up the way up, seen from the camera, one long.
     * @param share how much of the distance is left after the walk: 0.5 is halfway.
     * @param goal how far from the feet to end up, once an earlier tap has settled that. Without it
     *   every tap would ask for half of what is left, and the walk would never end.
     */
    fun spot(ray: Vec, up: Vec, share: Float, goal: Float? = null): Answer {
        val down = -(up dot ray)
        if (down < 0.01f) return Answer.NotFloor
        val feet = ray * (HELD_AT_M / down)
        val under = up * -HELD_AT_M
        val way = feet - under
        val distance = way.length
        if (distance > FURTHEST_M) return Answer.TooFar(distance)
        // Never below nothing: nobody is sent backwards.
        val walk = (distance - (goal ?: (distance * share))).coerceAtLeast(0f)
        val ahead = if (distance < 0.01f) Vec(1f, 0f, 0f).cross(up).unit() else way.unit()
        val side = up.cross(ahead)
        val middle = under + ahead * walk
        val ring = (0 until 40).map {
            val angle = (it * 2 * PI / 40).toFloat()
            middle + ahead * (RING_M * cos(angle)) + side * (RING_M * sin(angle))
        }
        return Answer.Spot(ring, middle, distance, walk)
    }
}

/** How the phone is held: turns what the back camera sees into a world that stays still, and back. */
internal class Hold(private val toWorld: FloatArray) {
    // The phone's own axes are right, up, and out of the screen; the camera looks the other way.
    fun world(seen: Vec): Vec {
        val x = seen.x
        val y = -seen.y
        val z = -seen.z
        val m = toWorld
        return Vec(m[0] * x + m[1] * y + m[2] * z, m[3] * x + m[4] * y + m[5] * z, m[6] * x + m[7] * y + m[8] * z)
    }

    fun seen(world: Vec): Vec {
        val m = toWorld
        return Vec(
            m[0] * world.x + m[3] * world.y + m[6] * world.z,
            -(m[1] * world.x + m[4] * world.y + m[7] * world.z),
            -(m[2] * world.x + m[5] * world.y + m[8] * world.z),
        )
    }

    /** The world's third axis points up. */
    val up: Vec get() = seen(Vec(0f, 0f, 1f))
}
