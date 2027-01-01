package app.sightline.feature_camera

import android.content.Context
import android.view.OrientationEventListener
import kotlin.math.abs

/**
 * Which way the phone is held. The screen stays upright; this says how far everything must turn for
 * the person holding it.
 *
 * @param displayTurns how far the screen itself is turned, for tablets that are wide by nature.
 * @param onTurn called on the thread that called [start], with quarter turns clockwise.
 */
internal class PhoneHold(context: Context, private val displayTurns: () -> Int, private val onTurn: (Int) -> Unit) {
    private var hold = 0
    private val listener = object : OrientationEventListener(context) {
        override fun onOrientationChanged(degrees: Int) {
            hold = next(hold, degrees)
            onTurn((hold + displayTurns()) % 4)
        }
    }

    fun start() {
        if (listener.canDetectOrientation()) listener.enable()
    }

    fun stop() = listener.disable()

    companion object {
        /** Past this far from the present way, and not at the halfway point where it would flicker. */
        private const val TURN_AT = 60

        /**
         * The phone is turned clockwise by [degrees], or lies flat (-1), which says nothing new.
         * The top of the world is then that far clockwise from being the top of the picture.
         */
        fun next(now: Int, degrees: Int): Int {
            if (degrees < 0) return now
            val off = abs(Math.floorMod(degrees - now * 90 + 180, 360) - 180)
            return if (off < TURN_AT) now else Math.floorMod((degrees + 45) / 90, 4)
        }
    }
}
