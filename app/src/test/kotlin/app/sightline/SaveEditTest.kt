package app.sightline

import android.graphics.Bitmap
import android.graphics.Color
import app.sightline.edit.Knob
import app.sightline.edit.Look
import app.sightline.edit.PhotoEdit
import app.sightline.library.ShotEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35])
class SaveEditTest {
    @get:Rule val folder = TemporaryFolder()

    private class FakeGallery(var open: Boolean = true) : Gallery {
        val photos = mutableListOf<String>()
        private var count = 0
        override fun add(photo: File, capturedAt: Long): String? =
            if (open) "content://gallery/${count++}".also(photos::add) else null
        override fun remove(address: String) { photos -= address }
    }

    private lateinit var wiring: LibraryWiring
    private lateinit var taken: File
    private val gallery = FakeGallery()
    private val originals get() = taken.parentFile!!

    @Before
    fun onePhoto() {
        wiring = start()
        taken = File(wiring.paths.originalsDir, "IMG_1.jpg").apply { parentFile!!.mkdirs() }
        val picture = Bitmap.createBitmap(120, 160, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.rgb(120, 90, 60)) }
        taken.outputStream().use { picture.compress(Bitmap.CompressFormat.JPEG, 95, it) }
        wiring.store.addShot(ShotEntry(id = "a", originalPath = taken.path, capturedAt = 5))
    }

    private fun start() = libraryWiringOver(folder.root, { it() }, {}).also { it.startOnce() }

    @Test
    fun `a saved edit is in the gallery and is remembered after a restart`() {
        val before = taken.readBytes()
        val edit = PhotoEdit(Look.FILM).with(Knob.WARMTH, 0.4f)
        assertTrue(wiring.saveEdit("a", edit, gallery))
        val again = start().find("a")!!
        assertEquals(edit, PhotoEdit.fromText(again.recipeJson))
        assertTrue(File(again.shownPath).isFile && again.shownPath != taken.path)
        assertTrue(File(again.thumbnailPath!!).isFile)
        assertEquals(listOf(again.editedGalleryUri), gallery.photos)
        assertTrue(before.contentEquals(taken.readBytes()))
    }

    @Test
    fun `editing again replaces the earlier copy, and undoing it all removes it`() {
        wiring.saveEdit("a", PhotoEdit(Look.BOLD), gallery)
        val first = wiring.find("a")!!
        Thread.sleep(3)
        wiring.saveEdit("a", PhotoEdit(Look.SOFT), gallery)
        assertEquals(1, gallery.photos.size)
        assertFalse(File(first.editedPath!!).exists() || File(first.thumbnailPath!!).exists())
        Thread.sleep(3)
        assertTrue(wiring.saveEdit("a", PhotoEdit(), gallery))
        assertNull(wiring.find("a")!!.editedPath)
        assertTrue(gallery.photos.isEmpty())
        assertEquals(2, originals.listFiles()!!.size)
    }

    @Test
    fun `a frame is kept as a photo of its own, and deleting it leaves the whole one`() {
        val whole = taken.readBytes()
        val part = wiring.keepPart(taken, app.sightline.camera.photo.PhotoArea(0.25f, 0.25f, 0.75f, 0.5f), gallery, at = 9)!!
        assertEquals(60 to 40, part.width to part.height)
        assertEquals(2, wiring.store.index().entries.size)
        assertEquals(1, gallery.photos.size)
        // Two in the same moment don't overwrite each other.
        val other = wiring.keepPart(taken, app.sightline.camera.photo.PhotoArea(0f, 0f, 0.5f, 0.5f), gallery, at = 9)!!
        assertTrue(other.originalPath != part.originalPath && File(part.originalPath).isFile)
        wiring.store.deleteShot(part.id)
        assertFalse(File(part.originalPath).exists())
        assertTrue(whole.contentEquals(taken.readBytes()))
        assertNull(wiring.keepPart(File(folder.root, "gone.jpg"), app.sightline.camera.photo.PhotoArea(0f, 0f, 1f, 1f), gallery))
        assertEquals(2, wiring.store.index().entries.size)
    }

    @Test
    fun `when the gallery doesn't take it, the edit is still kept in the app`() {
        gallery.open = false
        assertTrue(wiring.saveEdit("a", PhotoEdit(Look.BOLD), gallery))
        val kept = wiring.find("a")!!
        assertNull(kept.editedGalleryUri)
        assertTrue(File(kept.editedPath!!).isFile)
    }

    @Test
    fun `an edit of a photo that can't be read is not called saved`() {
        taken.writeText("not a photo")
        assertFalse(wiring.saveEdit("a", PhotoEdit(Look.BOLD), gallery))
        assertEquals(taken.path, wiring.find("a")!!.shownPath)
        assertEquals(listOf("IMG_1.jpg"), originals.list()!!.toList())
    }
}
