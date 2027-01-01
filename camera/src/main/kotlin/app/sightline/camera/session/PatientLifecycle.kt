package app.sightline.camera.session

import android.os.Handler
import android.os.Looper
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry

/**
 * The [host]'s lifecycle, except that it stays started for a moment while a picture is on its way.
 * CameraX closes the camera the instant its owner stops, and the picture would be lost.
 *
 * Main thread only.
 */
internal class PatientLifecycle(private val host: LifecycleOwner) : LifecycleOwner {
    private val registry = LifecycleRegistry(this)
    private val main = Handler(Looper.getMainLooper())
    private var waiting = 0
    private val giveUp = Runnable { follow(host.lifecycle.currentState) }

    override val lifecycle: Lifecycle get() = registry

    private val onHost = LifecycleEventObserver { _, event ->
        val state = event.targetState
        when {
            event == Lifecycle.Event.ON_DESTROY -> follow(state)
            waiting > 0 && !state.isAtLeast(Lifecycle.State.STARTED) && registry.currentState.isAtLeast(Lifecycle.State.STARTED) -> {
                registry.currentState = Lifecycle.State.STARTED
                main.postDelayed(giveUp, LONGEST_WAIT_MS)
            }
            else -> follow(state)
        }
    }

    init {
        host.lifecycle.addObserver(onHost)
    }

    /** A picture was asked for. Call [release] once for each call. */
    fun hold() {
        waiting++
    }

    fun release() {
        if (waiting == 0) return
        waiting--
        if (waiting == 0) follow(host.lifecycle.currentState)
    }

    /** Ends this lifecycle for good; the host goes on. */
    fun close() {
        host.lifecycle.removeObserver(onHost)
        follow(Lifecycle.State.DESTROYED)
    }

    private fun follow(state: Lifecycle.State) {
        main.removeCallbacks(giveUp)
        if (registry.currentState == state || registry.currentState == Lifecycle.State.DESTROYED) return
        // A registry may not go straight from its first state to destroyed.
        if (state == Lifecycle.State.DESTROYED && registry.currentState == Lifecycle.State.INITIALIZED) return
        registry.currentState = state
    }

    private companion object {
        /**
         * A slow phone can need this long for a picture. Android lets an app that has just left the
         * screen use the camera for about a minute, and another camera app simply takes it over.
         */
        const val LONGEST_WAIT_MS = 15_000L
    }
}
