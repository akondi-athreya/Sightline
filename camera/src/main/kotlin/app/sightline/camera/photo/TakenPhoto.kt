package app.sightline.camera.photo

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Matrix
import android.graphics.Rect
import androidx.exifinterface.media.ExifInterface
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

/** Says which part of a just taken photo to keep; null keeps all of it. */
fun interface PhotoCut {
    fun choose(photo: TakenPhoto): PhotoArea?
}

/** A JPEG on disk, seen upright whatever way its pixels are stored. */
class TakenPhoto private constructor(
    val file: File,
    private val storedWidth: Int,
    private val storedHeight: Int,
    private val turn: StoredTurn,
) {
    val width: Int get() = if (turn.swapsSides) storedHeight else storedWidth
    val height: Int get() = if (turn.swapsSides) storedWidth else storedHeight

    /** A small upright copy with sides of at least [shortSide] pixels where the photo has them. */
    fun small(shortSide: Int): Bitmap {
        var sample = 1
        while (minOf(storedWidth, storedHeight) / (sample * 2) >= shortSide) sample *= 2
        val options = BitmapFactory.Options().apply { inSampleSize = sample }
        val stored = BitmapFactory.decodeFile(file.path, options) ?: throw IOException("could not decode " + file.name)
        return upright(stored)
    }

    /**
     * The whole photo upright, ready to be drawn on. A phone with too little memory for it gets it at
     * half the size rather than not at all.
     */
    fun full(): Bitmap {
        for (sample in intArrayOf(1, 2, 4)) {
            try {
                val options = BitmapFactory.Options().apply {
                    inSampleSize = sample
                    inMutable = true
                }
                val stored = BitmapFactory.decodeFile(file.path, options) ?: break
                val out = upright(stored)
                if (out.isMutable) return out
                return out.copy(Bitmap.Config.ARGB_8888, true).also { out.recycle() }
            } catch (_: OutOfMemoryError) {
                continue
            }
        }
        throw IOException("could not decode " + file.name)
    }

    /** Writes [photo], which was made from this one, to [target] with this photo's date and camera facts. */
    fun writeMade(photo: Bitmap, target: File) {
        FileOutputStream(target).use { out ->
            if (!photo.compress(Bitmap.CompressFormat.JPEG, QUALITY, out)) throw IOException("could not write " + target.name)
        }
        copyExif(target)
    }

    /**
     * Writes the part inside [area] to [target] as an upright JPEG. Only that part is decoded, so a
     * 50 megapixel photo needs no more memory than what is kept of it.
     */
    fun writePart(area: PixelRect, target: File) {
        val s = turn.toStored(area, storedWidth, storedHeight)
        val decoder = open()
        val part = try {
            decoder.decodeRegion(Rect(s.left, s.top, s.right, s.bottom), BitmapFactory.Options())
                ?: throw IOException("could not decode a part of " + file.name)
        } finally {
            decoder.recycle()
        }
        val photo = upright(part)
        try {
            FileOutputStream(target).use { out ->
                if (!photo.compress(Bitmap.CompressFormat.JPEG, QUALITY, out)) throw IOException("could not write " + target.name)
            }
        } finally {
            photo.recycle()
        }
        copyExif(target)
    }

    @Suppress("DEPRECATION")
    private fun open(): BitmapRegionDecoder = BitmapRegionDecoder.newInstance(file.path, false)
        ?: throw IOException("could not open " + file.name)

    private fun upright(stored: Bitmap): Bitmap {
        if (turn.turns == 0 && !turn.mirrored) return stored
        val matrix = Matrix()
        matrix.postRotate(turn.turns * 90f)
        if (turn.mirrored) matrix.postScale(-1f, 1f)
        // No smoothing: quarter turns move pixels, they don't mix them.
        val out = Bitmap.createBitmap(stored, 0, 0, stored.width, stored.height, matrix, false)
        if (out !== stored) stored.recycle()
        return out
    }

    private fun copyExif(target: File) {
        val from = ExifInterface(file.path)
        val to = ExifInterface(target.path)
        for (tag in KEPT_TAGS) from.getAttribute(tag)?.let { to.setAttribute(tag, it) }
        to.setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL.toString())
        to.saveAttributes()
    }

    companion object {
        private const val QUALITY = 97

        private val KEPT_TAGS = arrayOf(
            ExifInterface.TAG_DATETIME,
            ExifInterface.TAG_DATETIME_ORIGINAL,
            ExifInterface.TAG_DATETIME_DIGITIZED,
            ExifInterface.TAG_OFFSET_TIME,
            ExifInterface.TAG_OFFSET_TIME_ORIGINAL,
            ExifInterface.TAG_SUBSEC_TIME_ORIGINAL,
            ExifInterface.TAG_MAKE,
            ExifInterface.TAG_MODEL,
            ExifInterface.TAG_LENS_MODEL,
            ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY,
            ExifInterface.TAG_EXPOSURE_TIME,
            ExifInterface.TAG_F_NUMBER,
            ExifInterface.TAG_APERTURE_VALUE,
            ExifInterface.TAG_FOCAL_LENGTH,
            ExifInterface.TAG_FLASH,
            ExifInterface.TAG_WHITE_BALANCE,
        )

        /** Null when [file] is not a readable picture. */
        fun read(file: File): TakenPhoto? {
            val size = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.path, size)
            if (size.outWidth <= 0 || size.outHeight <= 0) return null
            val orientation = try {
                ExifInterface(file.path).getAttributeInt(ExifInterface.TAG_ORIENTATION, 1)
            } catch (_: IOException) {
                1
            }
            return TakenPhoto(file, size.outWidth, size.outHeight, StoredTurn.ofExif(orientation))
        }
    }
}
