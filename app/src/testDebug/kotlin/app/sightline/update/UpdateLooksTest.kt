package app.sightline.update

import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.View
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import java.io.File
import java.net.URL
import java.time.Duration
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Draws every step of the pop-up, on a small phone with big letters too. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class UpdateLooksTest {
    private fun draw(name: String) {
        val version = NewVersion(
            300, "0.9.12", URL("https://github.com/x.apk"), 58_167_063, "0".repeat(64),
            listOf("Flip is on the camera screen, next to More.", "The wide lens works, also on phones that offer it as a camera of its own: tap the zoom."),
        )
        val steps = listOf(
            Updates.Step.Offer, Updates.Step.NeedsPermission, Updates.Step.Loading(0.42f), Updates.Step.Installing, Updates.Step.Failed,
        )
        for ((i, one) in steps.withIndex()) {
            val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
            activity.setContent { UpdatePanel(version, one, {}, {}) }
            val view = activity.findViewById<View>(android.R.id.content)
            repeat(10) { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(50)) }
            val shot = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
            view.draw(Canvas(shot))
            val folder = File("build/looks").apply { mkdirs() }
            File(folder, "update-$name-$i.png").outputStream().use { shot.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
    }

    @Test
    @Config(sdk = [35], qualifiers = "w393dp-h851dp-440dpi")
    fun `a usual phone`() = draw("usual")

    @Test
    @Config(sdk = [35], qualifiers = "w320dp-h568dp-xhdpi", fontScale = 1.5f)
    fun `a small phone with big letters`() = draw("small")
}
