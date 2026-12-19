package app.sightline

import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.lifecycle.lifecycleScope
import app.sightline.camera.probe.CameraProbe
import app.sightline.camera.probe.toJson
import app.sightline.core_ui.theme.SightlineTheme
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * The single activity of the app.
 *
 * Why it does almost nothing: the camera pipeline is owned by `:feature-camera`, and the choice of
 * screen is owned by [SightlineApp]. An activity that also held the binding would have to hand its
 * `LifecycleOwner` to a session and then keep the two in step across recreation, which is exactly
 * the class of bug this split avoids. Here the activity only starts the shell.
 *
 * Camera release: nothing to do in this class, on purpose. `ViewfinderScreen` stops its
 * `CameraSession` from a `DisposableEffect`, and `CameraSession` additionally tears itself down
 * from its own `ON_DESTROY` observer, so the sensor is released when this activity is destroyed
 * and a recreated activity binds a fresh session rather than inheriting a stale one. Adding a
 * second teardown here would at best be a no-op and at worst fight CameraX for the camera.
 */
class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        scheduleProbeReport()
        setContent {
            SightlineTheme {
                SightlineApp()
            }
        }
    }

    /**
     * Writes the capability probe to logcat and to external app storage on every launch.
     *
     * Why: the probe's value is the data, and the data is worthless if collecting it needs a
     * human to tap a button. Firebase Test Lab, a Play pre-launch report, or any scripted
     * device run can capture this without anyone in the loop, which is how a device matrix
     * gets filled by people who do not own the phones.
     *
     * Why it survives the move to the viewfinder: the shell now opens on the camera, so a human
     * who never taps the probe affordance would still leave a matrix row behind, and a scripted
     * run never taps anything at all.
     *
     * Why it is launched on [Dispatchers.IO] instead of being called inline: the probe enumerates
     * camera characteristics and then does a blocking `writeText` to external app storage, which
     * can block on a storage wakeup. Run from `onCreate` it delayed the first frame on exactly the
     * review devices the matrix depends on. Nothing reads the result, so nothing needs to wait for
     * it - the logcat line is emitted from the same background coroutine.
     *
     * Debug builds only: this is diagnostics, not a feature, and a release build has no
     * business writing hardware fingerprints to disk unprompted.
     */
    private fun scheduleProbeReport() {
        if (!BuildConfig.DEBUG) return
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val json = CameraProbe.probe(applicationContext).toJson()
                Log.i(PROBE_LOG_TAG, json)
                val dir = getExternalFilesDir(null) ?: filesDir
                File(dir, "probe.json").writeText(json)
            } catch (error: Exception) {
                // Swallowed on purpose, but not silently: a probe that cannot read a camera
                // characteristic or cannot write to storage must never take the app down on a
                // device the team is trying to measure. The tag is the record.
                Log.w(PROBE_LOG_TAG, "probe failed: " + error.javaClass.simpleName)
            }
        }
    }

    private companion object {
        const val PROBE_LOG_TAG = "SIGHTLINE_PROBE"
    }
}
