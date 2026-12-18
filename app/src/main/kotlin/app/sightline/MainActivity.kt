package app.sightline

import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import app.sightline.camera.probe.CameraProbe
import app.sightline.camera.probe.ProbeScreen
import app.sightline.camera.probe.toJson
import app.sightline.core_ui.theme.SightlineColors
import app.sightline.core_ui.theme.SightlineTheme
import java.io.File

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        reportProbeForAutomation()
        setContent {
            SightlineTheme {
                Box(modifier = Modifier.fillMaxSize().background(SightlineColors.Ink)) {
                    ProbeScreen()
                }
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
     * Debug builds only: this is diagnostics, not a feature, and a release build has no
     * business writing hardware fingerprints to disk unprompted.
     */
    private fun reportProbeForAutomation() {
        if (!BuildConfig.DEBUG) return
        runCatching {
            val json = CameraProbe.probe(applicationContext).toJson()
            Log.i(PROBE_LOG_TAG, json)
            val dir = getExternalFilesDir(null) ?: filesDir
            File(dir, "probe.json").writeText(json)
        }.onFailure { Log.w(PROBE_LOG_TAG, "probe failed: " + it.javaClass.simpleName) }
    }

    private companion object {
        const val PROBE_LOG_TAG = "SIGHTLINE_PROBE"
    }
}
