package app.sightline.camera.analysis

/**
 * Puts the time of every frame on the clock the motion sensor uses (time since boot, in ns).
 *
 * Cameras may stamp frames with the time since boot, with the time the phone was awake, or, on some
 * cheap phones, with something that isn't a clock at all. The last kind would stop the camera loop,
 * which counts how long the phone was held still, so those frames get the time they arrived.
 *
 * One analysis thread only.
 */
internal class FrameClock {
    private var last = Long.MIN_VALUE

    fun timeNs(stamp: Long, sinceBoot: Long, awake: Long): Long {
        val time = when {
            stamp <= sinceBoot + AHEAD && sinceBoot - stamp < LATE -> stamp
            stamp <= awake + AHEAD && awake - stamp < LATE -> stamp + (sinceBoot - awake)
            else -> sinceBoot
        }
        last = maxOf(time, if (last == Long.MIN_VALUE) time else last + 1)
        return last
    }

    private companion object {
        /** A frame is at most this old when it arrives, also on a slow phone. */
        const val LATE = 2_000_000_000L
        const val AHEAD = 50_000_000L
    }
}
