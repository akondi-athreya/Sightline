package app.sightline

import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.sightline.update.Updates
import java.net.URL
import org.junit.Test
import org.junit.runner.RunWith

/**
 * A real update, from two files that `.github/emulator.sh` puts on the phone: first a damaged one,
 * which must be refused, then the next version. Installing it ends this process, so the script looks
 * at the installed version afterwards. Coming back from [theUpdateGoesIn] at all means it failed.
 */
@RunWith(AndroidJUnit4::class)
class UpdateTest {
    private fun open(json: String, steps: () -> Unit) {
        Updates.source = URL("file:///data/local/tmp/$json")
        grantCameraPermission()
        app.sightline.feature_camera.IntroSeen.set(InstrumentationRegistry.getInstrumentation().targetContext)
        ActivityScenario.launch(MainActivity::class.java).use { steps() }
    }

    @Test
    fun aDamagedFileIsRefused() = open("update-damaged.json") {
        Walk.waitFor("New version!")
        Walk.picture("40-update")
        Walk.press("Update", thenWait = 1_000)
        Walk.waitFor("That didn't work", 60_000)
        Walk.picture("41-update-refused")
        Walk.press("Later")
        Walk.waitFor("Take the photo now")
    }

    @Test
    fun theUpdateGoesIn() = open("update.json") {
        Walk.waitFor("New version!")
        Walk.press("Update", thenWait = 1_000)
        Walk.picture("42-update-loading")
        // Android 11 and older ask; newer ones let an app update itself.
        Walk.waitUntil("the update", 120_000) {
            Walk.pressIfThere("Install", "Update")
            false
        }
    }
}
