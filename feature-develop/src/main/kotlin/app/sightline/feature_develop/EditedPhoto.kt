package app.sightline.feature_develop

import android.graphics.Bitmap
import app.sightline.camera.photo.TakenPhoto
import app.sightline.edit.PhotoEdit
import app.sightline.edit.PhotoEngine
import app.sightline.edit.PixelRows
import java.io.File
import java.io.IOException

internal class BitmapRows(private val bitmap: Bitmap) : PixelRows {
    override val width get() = bitmap.width
    override val height get() = bitmap.height
    override fun read(top: Int, count: Int, into: IntArray) = bitmap.getPixels(into, 0, width, 0, top, width, count)
    override fun write(top: Int, count: Int, from: IntArray) = bitmap.setPixels(from, 0, width, 0, top, width, count)
}

/** Puts an edit into a photo at full size. */
object EditedPhoto {

    /** Reads [source], applies [edit] and writes an upright JPEG to [target]. Returns its size. */
    fun write(source: File, edit: PhotoEdit, target: File): Pair<Int, Int> {
        val photo = TakenPhoto.read(source) ?: throw IOException("not a photo: " + source.name)
        val picture = photo.full()
        try {
            PhotoEngine.apply(edit, BitmapRows(picture))
            photo.writeMade(picture, target)
            return picture.width to picture.height
        } catch (failure: Throwable) {
            target.delete()
            throw failure
        } finally {
            picture.recycle()
        }
    }

    /** A copy of [picture] with [edit] in it, for the screen. */
    fun preview(picture: Bitmap, edit: PhotoEdit): Bitmap =
        picture.copy(Bitmap.Config.ARGB_8888, true).also { PhotoEngine.apply(edit, BitmapRows(it)) }
}
