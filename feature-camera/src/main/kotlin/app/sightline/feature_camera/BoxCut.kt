package app.sightline.feature_camera

import android.graphics.Bitmap
import app.sightline.camera.photo.PhotoArea
import app.sightline.camera.photo.PhotoCut
import app.sightline.camera.photo.TakenPhoto
import app.sightline.coach.PhotoAligner
import app.sightline.coach.detect.DetectRect
import app.sightline.coach.scene.GrayImage

/** Keeps exactly what was inside the yellow box, found again in the finished photo. */
internal class BoxCut(private val box: DetectRect, private val seen: GrayImage) : PhotoCut {
    override fun choose(photo: TakenPhoto): PhotoArea {
        val small = photo.small(seen.width)
        val taken = try {
            gray(small, maxOf(seen.width, seen.height))
        } finally {
            small.recycle()
        }
        val found = if (taken == null) box else PhotoAligner.align(box, seen, taken)
        return PhotoArea(found.left, found.top, found.right, found.bottom)
    }

    private fun gray(picture: Bitmap, longSide: Int): GrayImage? {
        val pixels = IntArray(picture.width * picture.height)
        picture.getPixels(pixels, 0, picture.width, 0, 0, picture.width, picture.height)
        return GrayImage.fromLuma(lumaOf(pixels), picture.width, picture.height, 0, longSide)
    }
}

/** How light each pixel is, the way a camera counts it. */
internal fun lumaOf(pixels: IntArray) = ByteArray(pixels.size) {
    val p = pixels[it]
    ((299 * (p shr 16 and 255) + 587 * (p shr 8 and 255) + 114 * (p and 255)) / 1000).toByte()
}
