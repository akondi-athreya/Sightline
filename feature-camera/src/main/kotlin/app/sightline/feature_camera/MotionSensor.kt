package app.sightline.feature_camera

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.HandlerThread
import app.sightline.coach.scene.SceneShift
import kotlin.math.cos
import kotlin.math.sin

/**
 * How far the phone turned between two moments, in radians about its own axes: [x] to the right,
 * [y] up, [z] out of the screen towards the user.
 */
data class PhoneTurn(val x: Float, val y: Float, val z: Float) {

    /**
     * How the upright picture moves when the phone turns like this.
     *
     * @param reach focal length in picture pixels, at the zoom in use.
     * @param front true for the selfie camera, which looks out of the screen. Its picture is not
     *   mirrored here.
     */
    fun shift(reach: Float, front: Boolean): SceneShift = SceneShift(
        a = cos(z),
        b = if (front) -sin(z) else sin(z),
        tx = reach * y,
        ty = if (front) -reach * x else reach * x,
    )
}

/** Adds up the gyroscope. Safe to use from two threads. */
class TurnLog {
    private val times = LongArray(SIZE)
    private val rates = Array(3) { FloatArray(SIZE) }
    private var count = 0

    @Synchronized
    fun add(timeNs: Long, x: Float, y: Float, z: Float) {
        if (count > 0 && timeNs <= times[(count - 1) % SIZE]) return
        val at = count % SIZE
        times[at] = timeNs
        rates[0][at] = x
        rates[1][at] = y
        rates[2][at] = z
        count++
    }

    /** The turn from [fromNs] to [toNs], or null when the log doesn't cover that time. */
    @Synchronized
    fun between(fromNs: Long, toNs: Long): PhoneTurn? {
        if (count < 2 || toNs <= fromNs) return null
        val first = maxOf(0, count - SIZE)
        if (times[first % SIZE] > fromNs || times[(count - 1) % SIZE] < toNs - MAX_GAP_NS) return null
        val sum = FloatArray(3)
        var at = fromNs
        for (i in first until count) {
            val time = times[i % SIZE]
            if (time <= fromNs) continue
            val until = minOf(time, toNs)
            for (axis in 0..2) sum[axis] += rates[axis][i % SIZE] * (until - at) / 1e9f
            at = until
            if (time >= toNs) break
        }
        // The newest picture can be a few milliseconds ahead of the sensor.
        for (axis in 0..2) sum[axis] += rates[axis][(count - 1) % SIZE] * (toNs - at) / 1e9f
        return PhoneTurn(sum[0], sum[1], sum[2])
    }

    private companion object {
        const val SIZE = 512
        const val MAX_GAP_NS = 30_000_000L
    }
}

/** The phone's gyroscope, or nothing on a phone without one: the loop then uses the picture alone. */
class MotionSensor(context: Context) : SensorEventListener {
    private val manager = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
    private val gyroscope = manager?.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
    private var thread: HandlerThread? = null

    val turns = TurnLog()

    fun start() {
        if (gyroscope == null || thread != null) return
        val worker = HandlerThread("sightline-motion").also { it.start() }
        thread = worker
        manager?.registerListener(this, gyroscope, PERIOD_US, Handler(worker.looper))
    }

    fun stop() {
        manager?.unregisterListener(this)
        thread?.quitSafely()
        thread = null
    }

    override fun onSensorChanged(event: SensorEvent) =
        turns.add(event.timestamp, event.values[0], event.values[1], event.values[2])

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    private companion object {
        /** 200 a second is the most an app may ask for without a special permission. */
        const val PERIOD_US = 5_000
    }
}
