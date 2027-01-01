package app.sightline

import android.content.Context
import android.os.SystemClock
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** One person's first visit, on a real screen with a real camera pipeline. */
@RunWith(AndroidJUnit4::class)
class WalkTest {
    private val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val originals get() = File(context.filesDir, "originals")

    private fun photos() = originals.list { _, name -> name.endsWith(".jpg") && ".thumb" !in name && ".photo" !in name }?.size ?: 0

    @Test
    fun firstVisit() {
        grantCameraPermission()
        context.getSharedPreferences("sightline", Context.MODE_PRIVATE).edit().clear().commit()

        ActivityScenario.launch(MainActivity::class.java).use { activity ->
            Walk.waitFor("Let's go")
            Walk.picture("01-intro")
            Walk.press("Let's go")
            Walk.waitFor("Take the photo now")
            SystemClock.sleep(3_000)
            for (i in 1..6) {
                Walk.picture("02-camera-$i")
                SystemClock.sleep(1_000)
            }

            val before = photos()
            Walk.press("Take the photo now")
            Walk.waitUntil("a photo in storage", 45_000) { photos() > before }
            Walk.picture("03-after-shutter")

            Walk.press("More")
            Walk.waitFor("Shape")
            Walk.picture("04-more")
            Walk.press("Shape")
            Walk.press("Grid")
            Walk.picture("05-more-changed")
            Walk.press("Close")
            SystemClock.sleep(1_500)
            Walk.picture("06-grid")

            // Out of the app and back: the camera must come back too.
            activity.moveToState(androidx.lifecycle.Lifecycle.State.CREATED)
            SystemClock.sleep(1_000)
            activity.moveToState(androidx.lifecycle.Lifecycle.State.RESUMED)
            SystemClock.sleep(3_000)
            Walk.picture("07-back-again")
            val again = photos()
            Walk.press("Take the photo now")
            Walk.waitUntil("a second photo in storage", 45_000) { photos() > again }

            Walk.press("Your photos")
            SystemClock.sleep(2_000)
            Walk.picture("08-photos")
            Walk.back()
            Walk.waitFor("Take the photo now")
            assertEquals(androidx.lifecycle.Lifecycle.State.RESUMED, activity.state)
            assertTrue(photos() >= 2)
        }
    }
}
