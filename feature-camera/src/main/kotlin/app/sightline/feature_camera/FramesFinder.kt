package app.sightline.feature_camera

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.os.SystemClock
import app.sightline.coach.detect.DetectRect
import app.sightline.coach.detect.Found
import app.sightline.coach.detect.PersonFinder
import app.sightline.coach.find.CropModel
import app.sightline.coach.find.PhotoJudge
import app.sightline.coach.find.Ratings
import app.sightline.coach.find.SeveralFrames
import app.sightline.coach.find.WholePhoto
import app.sightline.coach.loop.SceneView
import app.sightline.coach.scene.GrayImage
import app.sightline.trace.Trace

/** Runs [SeveralFrames] on a real photo with the app's two models. Call it on a background thread. */
internal object FramesFinder {

    fun find(context: Context, photo: Bitmap, stopped: () -> Boolean): List<DetectRect> {
        val from = SystemClock.elapsedRealtime()
        val things = PersonFinder(context)
        val model = CropModel(context)
        try {
            return SeveralFrames(Models(things, model)).find(Picture(photo), stopped)
        } finally {
            things.close()
            model.close()
            Trace.info(Trace.AREA_COACH, "frames.took", (SystemClock.elapsedRealtime() - from).toString() + " ms")
        }
    }

    private class Models(private val finder: PersonFinder, private val model: CropModel) : PhotoJudge {
        override fun things(photo: WholePhoto): List<Found> = finder.look(Scene(photo))?.all.orEmpty()
        override fun rate(photo: WholePhoto, boxes: List<DetectRect>): Ratings? = model.rate(Scene(photo), boxes)
        override fun worth(photo: WholePhoto, box: DetectRect): Float? = model.worth(photo.colour(box, CropModel.SIDE))
    }

    /** A finished photo, for models that were made to look through the camera. */
    private class Scene(private val photo: WholePhoto) : SceneView {
        override val gray = GrayImage(1, 1, FloatArray(1))
        override val subject: DetectRect? = null
        override fun colour(size: Int): IntArray = photo.colour(DetectRect.FULL, size)
    }

    internal class Picture(private val photo: Bitmap) : WholePhoto {
        override val aspect = photo.width.toFloat() / photo.height

        override fun colour(area: DetectRect, size: Int): IntArray {
            var part = Rect(
                (area.left * photo.width).toInt(), (area.top * photo.height).toInt(),
                (area.right * photo.width).toInt(), (area.bottom * photo.height).toInt(),
            )
            var from = photo
            val paint = Paint(Paint.FILTER_BITMAP_FLAG)
            fun squeeze(width: Int, height: Int): Bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also {
                Canvas(it).drawBitmap(from, part, Rect(0, 0, width, height), paint)
            }
            // Halving step by step: one big jump would skip pixels and look noisier than the photo is.
            while (part.width() >= 2 * size && part.height() >= 2 * size) {
                val next = squeeze(part.width() / 2, part.height() / 2)
                if (from !== photo) from.recycle()
                from = next
                part = Rect(0, 0, next.width, next.height)
            }
            val small = squeeze(size, size)
            if (from !== photo) from.recycle()
            val pixels = IntArray(size * size)
            small.getPixels(pixels, 0, size, 0, 0, size, size)
            small.recycle()
            for (i in pixels.indices) pixels[i] = pixels[i] and 0xFFFFFF
            return pixels
        }
    }
}
