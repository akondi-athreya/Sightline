package app.sightline.feature_camera

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import androidx.exifinterface.media.ExifInterface
import app.sightline.camera.photo.TakenPhoto
import app.sightline.coach.detect.DetectRect
import app.sightline.coach.loop.FrameShape
import app.sightline.coach.scene.GrayImage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.util.Random
import kotlin.math.abs

/**
 * The promise "the saved photo is exactly the yellow box", on real JPEG files: every way a phone may
 * store its pixels, every photo shape, and a hand that moved between deciding and exposing.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35])
class PhotoIsTheBoxTest {
    private val random = Random(7)

    @Test
    fun `the saved photo is the box`() {
        val folder = File("build/photos").apply { mkdirs() }
        var worst = 0f
        for (orientation in 1..8) for (shape in FrameShape.entries) {
            val name = "orientation $orientation, ${shape.label}"
            val scene = scene(orientation * 10 + shape.ordinal)
            val width = 0.45f + random.nextFloat() * 0.2f
            val height = width / shape.ratio * 3f / 4f
            val left = 0.1f + random.nextFloat() * (0.8f - width)
            val top = 0.08f + random.nextFloat() * (0.84f - height)
            val box = DetectRect(left, top, left + width, top + height)

            // The hand moved by this much after the box was measured.
            val moveX = (random.nextFloat() - 0.5f) * 0.1f
            val moveY = (random.nextFloat() - 0.5f) * 0.08f
            val seen = gray(shifted(scene, moveX, moveY))
            val stored = store(scene, orientation, File(folder, "taken.jpg"))

            val photo = TakenPhoto.read(stored)!!
            assertEquals(name, W to H, photo.width to photo.height)
            val area = BoxCut(box, seen).choose(photo).pixels(photo.width, photo.height)!!
            val part = File(folder, "part.jpg")
            photo.writePart(area, part)
            val saved = BitmapFactory.decodeFile(part.path)

            val wanted = listOf(box.left - moveX, box.top - moveY, box.right - moveX, box.bottom - moveY)
            val got = listOf(area.left / W.toFloat(), area.top / H.toFloat(), area.right / W.toFloat(), area.bottom / H.toFloat())
            val off = wanted.zip(got).maxOf { (a, b) -> abs(a - b) }
            worst = maxOf(worst, off)
            assertTrue("$name: off by $off", off < 0.015f)
            assertEquals(name, shape.ratio, saved.width.toFloat() / saved.height, 0.012f)
            assertEquals(name, 1, ExifInterface(part.path).getAttributeInt(ExifInterface.TAG_ORIENTATION, 0))

            val truth = Bitmap.createBitmap(scene, area.left, area.top, saved.width, saved.height)
            assertTrue("$name: different picture", difference(truth, saved) < 6f)
        }
        println("worst edge error: $worst of the picture")
    }

    private fun scene(seed: Int): Bitmap {
        val dice = Random(seed.toLong())
        val picture = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(picture)
        canvas.drawColor(Color.rgb(120, 130, 140))
        val paint = Paint()
        repeat(90) {
            paint.color = Color.rgb(dice.nextInt(256), dice.nextInt(256), dice.nextInt(256))
            val x = dice.nextInt(W).toFloat()
            val y = dice.nextInt(H).toFloat()
            val size = 20f + dice.nextInt(130)
            if (dice.nextBoolean()) canvas.drawCircle(x, y, size / 2, paint) else canvas.drawRect(x, y, x + size, y + size * 0.7f, paint)
        }
        return picture
    }

    /** What the preview showed a moment before: the same scene, [x] and [y] of the picture further on. */
    private fun shifted(scene: Bitmap, x: Float, y: Float): Bitmap {
        val out = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888)
        Canvas(out).drawBitmap(scene, x * W, y * H, null)
        return out
    }

    private fun gray(picture: Bitmap): GrayImage {
        val pixels = IntArray(W * H).also { picture.getPixels(it, 0, W, 0, 0, W, H) }
        val luma = ByteArray(pixels.size) {
            val p = pixels[it]
            ((299 * Color.red(p) + 587 * Color.green(p) + 114 * Color.blue(p)) / 1000).toByte()
        }
        return GrayImage.fromLuma(luma, W, H, 0)!!
    }

    private fun store(upright: Bitmap, orientation: Int, file: File): File {
        // The inverse of what each EXIF orientation asks a viewer to do.
        val matrix = Matrix()
        when (orientation) {
            2 -> matrix.postScale(-1f, 1f)
            3 -> matrix.postRotate(180f)
            4 -> matrix.postScale(1f, -1f)
            5 -> { matrix.postRotate(-90f); matrix.postScale(1f, -1f) }
            6 -> matrix.postRotate(-90f)
            7 -> { matrix.postRotate(90f); matrix.postScale(1f, -1f) }
            8 -> matrix.postRotate(90f)
        }
        val stored = Bitmap.createBitmap(upright, 0, 0, W, H, matrix, false)
        file.outputStream().use { stored.compress(Bitmap.CompressFormat.JPEG, 97, it) }
        ExifInterface(file.path).apply {
            setAttribute(ExifInterface.TAG_ORIENTATION, orientation.toString())
            saveAttributes()
        }
        return file
    }

    private fun difference(a: Bitmap, b: Bitmap): Float {
        var sum = 0L
        var count = 0
        for (y in 0 until a.height step 7) for (x in 0 until a.width step 7) {
            val p = a.getPixel(x, y)
            val q = b.getPixel(x, y)
            sum += abs(Color.red(p) - Color.red(q)) + abs(Color.green(p) - Color.green(q)) + abs(Color.blue(p) - Color.blue(q))
            count += 3
        }
        return sum.toFloat() / count
    }

    private companion object {
        const val W = 900
        const val H = 1200
    }
}
