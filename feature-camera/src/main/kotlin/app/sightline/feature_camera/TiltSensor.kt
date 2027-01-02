package app.sightline.feature_camera

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.HandlerThread
import app.sightline.trace.Trace
import kotlin.math.abs

/**
 * How the phone is held, moment by moment. From its own sense of turning; without one, from its weight
 * alone, and then a turn to the side goes unnoticed. Nothing at all on a phone without either.
 */
internal class TiltSensor(context: Context) : SensorEventListener {
    private val manager = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
    private val sensor = listOf(Sensor.TYPE_GAME_ROTATION_VECTOR, Sensor.TYPE_GRAVITY, Sensor.TYPE_ACCELEROMETER)
        .firstNotNullOfOrNull { manager?.getDefaultSensor(it) }
    private var thread: HandlerThread? = null
    private val times = LongArray(SIZE)
    private val holds = arrayOfNulls<Hold>(SIZE)
    private var count = 0

    fun start() {
        if (sensor == null || thread != null) return
        val worker = HandlerThread("sightline-tilt").also { it.start() }
        thread = worker
        Trace.info(Trace.AREA_UI, "tilt.sensor", sensor.stringType)
        manager?.registerListener(this, sensor, SensorManager.SENSOR_DELAY_GAME, Handler(worker.looper))
    }

    @Synchronized
    fun stop() {
        manager?.unregisterListener(this)
        thread?.quitSafely()
        thread = null
        count = 0
    }

    /** How the phone was held at [timeNs], counted like the sensors do; null when nobody knows. */
    @Synchronized
    fun at(timeNs: Long): Hold? {
        var best = -1
        for (i in 0 until minOf(count, SIZE)) if (best < 0 || abs(times[i] - timeNs) < abs(times[best] - timeNs)) best = i
        return if (best < 0 || abs(times[best] - timeNs) > FRESH_NS) null else holds[best]
    }

    override fun onSensorChanged(event: SensorEvent) {
        val matrix = FloatArray(9)
        if (event.sensor.type == Sensor.TYPE_GAME_ROTATION_VECTOR) {
            SensorManager.getRotationMatrixFromVector(matrix, event.values)
        } else if (!levelled(event.values, matrix)) {
            return
        }
        synchronized(this) {
            times[count % SIZE] = event.timestamp
            holds[count % SIZE] = Hold(matrix)
            count++
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    private companion object {
        const val SIZE = 32
        const val FRESH_NS = 300_000_000L
    }
}

/** A turn that only knows which way is up; the sides follow the phone. False when it is in free fall. */
internal fun levelled(weight: FloatArray, into: FloatArray): Boolean {
    val up = Vec(weight[0], weight[1], weight[2])
    if (up.length < 5f) return false
    val z = up.unit()
    // The phone's own right side, laid flat; on its side, the phone's top instead.
    val flat = Vec(1f, 0f, 0f) - z * z.x
    val x = (if (flat.length > 0.1f) flat else Vec(0f, 1f, 0f) - z * z.y).unit()
    val y = z.cross(x)
    for ((row, v) in listOf(x, y, z).withIndex()) {
        into[row * 3] = v.x
        into[row * 3 + 1] = v.y
        into[row * 3 + 2] = v.z
    }
    return true
}
