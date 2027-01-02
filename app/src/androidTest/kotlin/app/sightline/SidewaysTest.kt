package app.sightline

import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.sightline.camera.photo.TakenPhoto
import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Run with the phone held on its side; `.github/emulator.sh` turns the virtual one first. */
@RunWith(AndroidJUnit4::class)
class SidewaysTest {

    @Test
    fun aPhotoTakenSidewaysIsWide() {
        val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
        grantCameraPermission()
        app.sightline.update.Updates.source = null
        app.sightline.feature_camera.IntroSeen.set(context)
        val originals = File(context.filesDir, "originals")
        fun taken() = originals.listFiles { file -> file.name.endsWith(".jpg") && "." !in file.nameWithoutExtension && file.length() > 0 }
            .orEmpty().filter { "-edited" !in it.name }.toSet()

        ActivityScenario.launch(MainActivity::class.java).use {
            Walk.waitFor("Take the photo now")
            SystemClock.sleep(5_000)
            Walk.picture("30-sideways")
            val before = taken()
            Walk.press("Take the photo now")
            Walk.waitUntil("a photo in storage", 45_000) { (taken() - before).isNotEmpty() }
            SystemClock.sleep(1_500)
            val photo = TakenPhoto.read((taken() - before).first())!!
            val small = photo.small(300)
            File(context.filesDir, "walk/31-sideways-photo.png").outputStream().use { small.compress(Bitmap.CompressFormat.PNG, 100, it) }
            assertTrue("${photo.width}x${photo.height} is not wide", photo.width > photo.height)
        }
    }
}
