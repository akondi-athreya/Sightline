package app.sightline.feature_camera

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.PowerManager
import app.sightline.coach.loop.LoopPhase
import app.sightline.trace.Trace

/** How much work the phone can take right now. */
internal enum class Strain {
    NONE,

    /** Warm, or saving battery: look less often. */
    SOME,

    /** Hot: stop looking until it has cooled down. The shutter still works. */
    HOT,
}

/**
 * Decides which camera pictures the loop needs. Guiding and taking the photo always get all of
 * them; only waiting and searching are slowed down.
 */
internal class Pacing {
    enum class Do { WORK, SKIP, PAUSE }

    private var busyAt = 0L
    private var workedAt = 0L
    private var lastBox = -1
    private var hotSince: Long? = null

    /** The user did something, or a new box was found: full speed again. */
    fun busy(nowMs: Long) {
        busyAt = nowMs
    }

    fun next(nowMs: Long, phase: LoopPhase, boxId: Int, strain: Strain): Do {
        if (busyAt == 0L || boxId != lastBox) busyAt = nowMs
        lastBox = boxId
        val waiting = phase == LoopPhase.SEARCHING || phase == LoopPhase.RESTING
        if (strain != Strain.HOT) {
            hotSince = null
        } else {
            // A photo that is nearly framed may be finished, but not for ever.
            val since = hotSince ?: nowMs.also { hotSince = it }
            if (waiting || (phase == LoopPhase.GUIDING && nowMs - since > HOT_GUIDE_MS)) return Do.PAUSE
        }
        val slow = waiting && (strain == Strain.SOME || isIdle(nowMs))
        if (slow && nowMs - workedAt in 0 until SLOW_GAP_MS) return Do.SKIP
        workedAt = nowMs
        return Do.WORK
    }

    private fun isIdle(nowMs: Long) = nowMs - busyAt > IDLE_MS

    /** Nothing has happened for so long that the screen may turn off as it normally would. */
    fun isForgotten(nowMs: Long) = busyAt != 0L && nowMs - busyAt > FORGOTTEN_MS

    companion object {
        /** A little under ten pictures a second. */
        const val SLOW_GAP_MS = 95L
        const val HOT_GUIDE_MS = 10_000L
        const val IDLE_MS = 45_000L
        const val FORGOTTEN_MS = 150_000L
    }
}

/** Listens to how warm the phone is (Android 10 and newer) and whether it is saving battery. */
internal class PhoneStrain(private val context: Context) {
    private val power = context.getSystemService(Context.POWER_SERVICE) as? PowerManager

    @Volatile
    private var heat = 0

    @Volatile
    private var saving = false

    val now: Strain
        get() = when {
            heat >= HOT -> Strain.HOT
            heat >= WARM || saving -> Strain.SOME
            else -> Strain.NONE
        }

    private val onHeat: Any? =
        if (Build.VERSION.SDK_INT >= 29) PowerManager.OnThermalStatusChangedListener {
            heat = it
            Trace.info(Trace.AREA_COACH, "phone.heat", "$it of 6")
        } else null

    private val onSaver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            saving = power?.isPowerSaveMode == true
        }
    }
    private var listening = false

    fun start() {
        if (listening) return
        listening = true
        saving = power?.isPowerSaveMode == true
        context.registerReceiver(onSaver, IntentFilter(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED))
        val listener = onHeat
        if (Build.VERSION.SDK_INT >= 29 && listener is PowerManager.OnThermalStatusChangedListener) {
            // Some phones don't report heat at all; then only the battery saver counts.
            runCatching { power?.addThermalStatusListener(listener) }
        }
    }

    fun stop() {
        if (!listening) return
        listening = false
        context.unregisterReceiver(onSaver)
        val listener = onHeat
        if (Build.VERSION.SDK_INT >= 29 && listener is PowerManager.OnThermalStatusChangedListener) {
            runCatching { power?.removeThermalStatusListener(listener) }
        }
    }

    private companion object {
        /**
         * PowerManager.THERMAL_STATUS_MODERATE and THERMAL_STATUS_CRITICAL. Not SEVERE, one lower: a
         * real phone said that after two photos, and working more slowly is answer enough.
         */
        const val WARM = 2
        const val HOT = 4
    }
}
