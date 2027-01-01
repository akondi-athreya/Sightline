package app.sightline.feature_develop

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.os.Looper
import android.view.View
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.exifinterface.media.ExifInterface
import app.sightline.edit.Knob
import app.sightline.edit.Look
import app.sightline.edit.PhotoEdit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35])
class EditScreenTest {
    private val folder = File("build/looks").apply { mkdirs() }

    /** Wide on disk, tall when shown: red on top, blue at the bottom. */
    private fun sidewaysPhoto() = File(folder, "sideways.jpg").also { file ->
        val stored = Bitmap.createBitmap(400, 300, Bitmap.Config.ARGB_8888)
        for (x in 0 until 400) for (y in 0 until 300) stored.setPixel(x, y, if (x < 200) Color.rgb(200, 60, 50) else Color.rgb(40, 70, 190))
        file.outputStream().use { stored.compress(Bitmap.CompressFormat.JPEG, 97, it) }
        ExifInterface(file.path).apply {
            setAttribute(ExifInterface.TAG_ORIENTATION, "6")
            setAttribute(ExifInterface.TAG_MODEL, "a phone")
            saveAttributes()
        }
    }

    @Test
    fun `an edited photo is upright and keeps its facts`() {
        val target = File(folder, "edited.jpg")
        assertEquals(300 to 400, EditedPhoto.write(sidewaysPhoto(), PhotoEdit(Look.NONE).with(Knob.COLOUR, 0.3f), target))
        val edited = BitmapFactory.decodeFile(target.path)
        assertEquals(300 to 400, edited.width to edited.height)
        assertTrue(Color.red(edited.getPixel(150, 60)) > 150)
        assertTrue(Color.blue(edited.getPixel(150, 340)) > 150)
        val facts = ExifInterface(target.path)
        assertEquals(1, facts.getAttributeInt(ExifInterface.TAG_ORIENTATION, 0))
        assertEquals("a phone", facts.getAttribute(ExifInterface.TAG_MODEL))
    }

    @Test
    fun `undo goes back one drag at a time`() {
        val history = EditHistory(PhotoEdit())
        history.choose(Look.BOLD)
        for (i in 1..5) history.turn(Knob.WARMTH, i / 10f)
        history.turned()
        history.turn(Knob.WARMTH, 0.9f)
        history.undo()
        assertEquals(0.5f, history.now.turnedTo(Knob.WARMTH), 1e-6f)
        history.undo()
        assertEquals(PhotoEdit(Look.BOLD), history.now)
        history.undo()
        assertFalse(history.canUndo || history.changed)
    }

    @Test
    fun `how it looks`() {
        val photo = System.getenv("LOOKS_PHOTO")?.let(::File) ?: sidewaysPhoto()
        screen("edit-plain", photo, PhotoEdit())
        screen("edit-film", photo, PhotoEdit(Look.FILM).with(Knob.WARMTH, 0.2f))
        screen("edit-small", photo, PhotoEdit(Look.GOLDEN), "w320dp-h568dp-xhdpi", 1.5f)
        for (look in Look.entries) {
            val small = app.sightline.camera.photo.TakenPhoto.read(photo)!!.small(300)
            val out = EditedPhoto.preview(small, PhotoEdit(look))
            File(folder, "look-${look.name}.png").outputStream().use { out.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
    }

    private fun screen(name: String, photo: File, edit: PhotoEdit, qualifiers: String = "w393dp-h851dp-440dpi", text: Float = 1f) {
        RuntimeEnvironment.setQualifiers(qualifiers)
        RuntimeEnvironment.setFontScale(text)
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        controller.get().setContent { EditScreen(photo, edit, { true }, {}) }
        repeat(60) {
            Thread.sleep(25)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(50))
        }
        val view: View = controller.get().findViewById(android.R.id.content)
        val shot = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        view.draw(Canvas(shot))
        File(folder, "$name.png").outputStream().use { shot.compress(Bitmap.CompressFormat.PNG, 100, it) }
        controller.destroy()
    }
}
