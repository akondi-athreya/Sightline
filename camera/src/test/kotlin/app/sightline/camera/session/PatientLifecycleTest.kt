package app.sightline.camera.session

import android.os.Looper
import androidx.lifecycle.Lifecycle.State
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PatientLifecycleTest {
    private class Host : LifecycleOwner {
        override val lifecycle = LifecycleRegistry(this)
    }

    private val host = Host().apply { lifecycle.currentState = State.RESUMED }
    private val patient = PatientLifecycle(host)
    private val now get() = patient.lifecycle.currentState

    @Test
    fun `it follows its host`() {
        assertEquals(State.RESUMED, now)
        host.lifecycle.currentState = State.CREATED
        assertEquals(State.CREATED, now)
        host.lifecycle.currentState = State.RESUMED
        assertEquals(State.RESUMED, now)
    }

    @Test
    fun `it stays open until the picture is in`() {
        patient.hold()
        host.lifecycle.currentState = State.CREATED
        assertEquals(State.STARTED, now)
        patient.release()
        assertEquals(State.CREATED, now)
    }

    @Test
    fun `it doesn't wait forever`() {
        patient.hold()
        host.lifecycle.currentState = State.CREATED
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(16))
        assertEquals(State.CREATED, now)
    }

    @Test
    fun `coming back while it waits is as if nobody left`() {
        patient.hold()
        host.lifecycle.currentState = State.CREATED
        host.lifecycle.currentState = State.RESUMED
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(16))
        patient.release()
        assertEquals(State.RESUMED, now)
    }

    @Test
    fun `a closed one ends and its host goes on`() {
        patient.close()
        assertEquals(State.DESTROYED, now)
        assertEquals(State.RESUMED, host.lifecycle.currentState)
    }
}
