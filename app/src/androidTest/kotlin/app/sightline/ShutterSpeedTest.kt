package app.sightline

import android.content.Context
import android.util.Log
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.sightline.trace.Trace
import app.sightline.trace.TraceReport
import org.junit.Test
import org.junit.runner.RunWith

/**
 * What each look of the shutter costs while a yellow box is on screen, against a shutter that stands still.
 * Only numbers for the log, so it runs when asked for by name and not with the others.
 */
@RunWith(AndroidJUnit4::class)
class ShutterSpeedTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun withTheBoxOn() {
        grantCameraPermission()
        app.sightline.feature_camera.IntroSeen.set(context)
        app.sightline.update.Updates.source = null
        val kept = context.getSharedPreferences("camera-settings", Context.MODE_PRIVATE)
        try {
            // The still one comes again at the end: the computer underneath isn't equally fast all the time.
            for ((scale, style) in listOf(0 to "PETALS", 1 to "PETALS", 1 to "DOTS", 1 to "LINE", 1 to "SHIFTER", 0 to "PETALS")) {
                Walk.shell("settings put global animator_duration_scale $scale")
                kept.edit().putString("shutter", style).commit()
                ActivityScenario.launch(MainActivity::class.java).use {
                    Walk.waitFor("Take the photo now")
                    val picture = Walk.bounds("Camera picture")
                    val found = mutableListOf<String>()
                    val before = Trace.snapshot().size
                    fun speeds() = Trace.snapshot().drop(before).map(TraceReport::formatLine)
                        .mapNotNull { Regex("with the box ([0-9.]+) over ([0-9.]+) s").find(it) }
                        .filter { it.groupValues[2].toFloat() > 5 }.map { it.groupValues[1] }
                    // The app may take the photo by itself, and then the box is gone.
                    for (round in 1..8) {
                        if (!Walk.sees("Go ") && !Walk.sees("Nearly")) repeat(2) { Walk.tap(picture.exactCenterX(), picture.top + picture.height() * 0.3f) }
                        android.os.SystemClock.sleep(6_000)
                        found.clear()
                        found += speeds()
                        if (found.size >= 2) break
                    }
                    Log.i("SightlineWalk", "speed of $style, ${if (scale == 0) "still" else "moving"}: $found")
                }
            }
        } finally {
            Walk.shell("settings put global animator_duration_scale 0")
            kept.edit().remove("shutter").commit()
        }
    }
}
