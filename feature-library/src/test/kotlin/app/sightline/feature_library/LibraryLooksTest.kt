package app.sightline.feature_library

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.os.Looper
import android.view.MotionEvent
import android.view.View
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.mutableIntStateOf
import app.sightline.camera.photo.TakenPhoto
import app.sightline.library.FileSystemGateway
import app.sightline.library.ShotEntry
import app.sightline.library.ShotStore
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.time.Duration

/** Opens the real screen, taps through it, and keeps a picture of every step. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w393dp-h851dp-440dpi")
class LibraryLooksTest {
    @get:Rule val folder = TemporaryFolder()
    private val looks = File("build/looks").apply { mkdirs() }

    private fun store(photos: Int): ShotStore {
        val originals = folder.newFolder("originals")
        val store = ShotStore(FileSystemGateway(), folder.newFolder("library").path, originals.path)
        store.load()
        val real = System.getenv("LOOKS_PHOTOS")?.let { File(it).listFiles { f -> f.extension == "jpg" }?.sorted() }
        for (i in 0 until photos) {
            val file = File(originals, "IMG_$i.jpg")
            if (real != null) real[i * 7].copyTo(file) else {
                val plain = Bitmap.createBitmap(300, 400, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.HSVToColor(floatArrayOf(i * 40f, 0.6f, 0.8f))) }
                file.outputStream().use { plain.compress(Bitmap.CompressFormat.JPEG, 90, it) }
            }
            store.addShot(ShotEntry(id = "$i", originalPath = file.path, thumbnailPath = file.path, capturedAt = 1_000_000L * (i + 1)))
        }
        // Robolectric's graphics library crashes when background threads are the first to decode.
        store.index().entries.firstOrNull()?.let { TakenPhoto.read(File(it.originalPath))!!.small(40) }
        return store
    }

    private inner class Screen(store: ShotStore) {
        val said = mutableListOf<String>()
        val recorded = mutableIntStateOf(0)
        private val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        private val view: View = controller.get().findViewById(android.R.id.content)

        init {
            controller.get().setContent {
                LibraryScreen(store, Dispatchers.IO, recorded.intValue, { said += "close" }, { said += "edit $it" }, { said += "send ${it.name}" })
            }
            settle()
        }

        fun settle() = repeat(30) {
            Thread.sleep(15)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(50))
        }

        fun tap(x: Float, y: Float) {
            val now = android.os.SystemClock.uptimeMillis()
            for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                val event = MotionEvent.obtain(now, now + 40, action, view.width * x, view.height * y, 0)
                view.dispatchTouchEvent(event)
                event.recycle()
            }
            settle()
        }

        fun swipe(fromX: Float, toX: Float) {
            val down = android.os.SystemClock.uptimeMillis()
            for (step in 0..10) {
                val action = when (step) { 0 -> MotionEvent.ACTION_DOWN; 10 -> MotionEvent.ACTION_UP; else -> MotionEvent.ACTION_MOVE }
                val x = fromX + (toX - fromX) * step / 10
                val event = MotionEvent.obtain(down, down + step * 16L, action, view.width * x, view.height * 0.45f, 0)
                view.dispatchTouchEvent(event)
                event.recycle()
            }
            settle()
        }

        fun back() {
            controller.get().onBackPressedDispatcher.onBackPressed()
            settle()
        }

        fun keep(name: String) {
            val shot = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
            view.draw(Canvas(shot))
            File(looks, "$name.png").outputStream().use { shot.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
    }

    @Test
    fun `open, edit, send, keep and delete`() {
        val store = store(8)
        val screen = Screen(store)
        screen.keep("library")
        screen.tap(0.16f, 0.2f)
        screen.keep("photo")
        screen.tap(0.18f, 0.94f)
        screen.tap(0.5f, 0.94f)
        assertEquals(listOf("edit 7", "send IMG_7.jpg"), screen.said)
        screen.tap(0.82f, 0.94f)
        screen.keep("delete")
        screen.back()
        assertEquals(8, store.index().entries.size)
        screen.tap(0.82f, 0.94f)
        screen.tap(0.5f, 0.87f)
        assertEquals(7, store.index().entries.size)
        assertTrue(store.index().find("7") == null)
    }

    @Test
    fun `swiping goes through the photos, and the buttons follow`() {
        val store = store(3)
        val screen = Screen(store)
        screen.tap(0.16f, 0.2f)
        screen.swipe(0.85f, 0.15f)
        screen.tap(0.18f, 0.94f)
        screen.swipe(0.85f, 0.15f)
        screen.tap(0.18f, 0.94f)
        screen.swipe(0.15f, 0.85f)
        screen.tap(0.18f, 0.94f)
        assertEquals(listOf("edit 1", "edit 0", "edit 1"), screen.said)
        screen.tap(0.82f, 0.94f)
        screen.tap(0.5f, 0.87f)
        assertEquals(setOf("0", "2"), store.index().entries.map { it.id }.toSet())
    }

    @Test
    fun `a photo that arrives late comes first`() {
        val store = store(3)
        val screen = Screen(store)
        val late = store.index().entries.first().copy(id = "late", capturedAt = 9_000_000_000L)
        store.addShot(late)
        screen.recorded.intValue++
        screen.settle()
        screen.tap(0.16f, 0.2f)
        screen.tap(0.18f, 0.94f)
        assertEquals(listOf("edit late"), screen.said)
    }

    @Test
    fun `nothing taken yet, with big text`() {
        RuntimeEnvironment.setQualifiers("w320dp-h568dp-xhdpi")
        RuntimeEnvironment.setFontScale(1.5f)
        Screen(store(0)).keep("empty")
    }
}
