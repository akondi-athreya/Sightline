package app.sightline.coach.scene

import kotlin.math.max
import kotlin.math.roundToInt

/**
 * A small upright grey picture: what the scene tracker looks at.
 *
 * "Upright" means the way the saved photo is stored: rotated so that up is up, and NOT mirrored,
 * even on the selfie camera. Every box in this package is a fraction of this picture. Mirroring
 * happens in one place only, [app.sightline.coach.ViewMapping], when a box is drawn.
 */
class GrayImage(val width: Int, val height: Int, val pixels: FloatArray) {

    init {
        require(width > 0 && height > 0) { "empty picture ${width}x$height" }
        require(pixels.size == width * height) { "${pixels.size} pixels for ${width}x$height" }
    }

    /** Width divided by height. */
    val aspect: Float get() = width.toFloat() / height

    /** Share of pixels that are blown out to white. */
    fun whiteShare(): Float = pixels.count { it > WHITE_LEVEL } / pixels.size.toFloat()

    /** Share of pixels that are crushed to black. */
    fun blackShare(): Float = pixels.count { it < BLACK_LEVEL } / pixels.size.toFloat()

    /** This picture turned clockwise by [quarters]. */
    fun turned(quarters: Int): GrayImage {
        val n = Math.floorMod(quarters, 4)
        if (n == 0) return this
        val w = if (n == 2) width else height
        val h = if (n == 2) height else width
        val out = FloatArray(w * h)
        for (y in 0 until h) for (x in 0 until w) {
            out[y * w + x] = when (n) {
                1 -> pixels[(height - 1 - x) * width + y]
                2 -> pixels[(height - 1 - y) * width + width - 1 - x]
                else -> pixels[x * width + width - 1 - y]
            }
        }
        return GrayImage(w, h, out)
    }

    /** Half the size in both directions, each pixel the mean of four. */
    fun half(): GrayImage {
        val w = max(1, width / 2)
        val h = max(1, height / 2)
        val out = FloatArray(w * h)
        for (y in 0 until h) {
            val y0 = minOf(y * 2, height - 1)
            val y1 = minOf(y0 + 1, height - 1)
            for (x in 0 until w) {
                val x0 = minOf(x * 2, width - 1)
                val x1 = minOf(x0 + 1, width - 1)
                out[y * w + x] = 0.25f * (
                    pixels[y0 * width + x0] + pixels[y0 * width + x1] +
                        pixels[y1 * width + x0] + pixels[y1 * width + x1]
                    )
            }
        }
        return GrayImage(w, h, out)
    }

    /** Bilinear value at a pixel position, or NaN outside the picture. */
    fun sample(x: Float, y: Float): Float {
        if (!(x >= 0f && y >= 0f && x <= width - 1f && y <= height - 1f)) return Float.NaN
        val x0 = x.toInt()
        val y0 = y.toInt()
        val x1 = minOf(x0 + 1, width - 1)
        val y1 = minOf(y0 + 1, height - 1)
        val fx = x - x0
        val fy = y - y0
        val top = pixels[y0 * width + x0] * (1f - fx) + pixels[y0 * width + x1] * fx
        val bottom = pixels[y1 * width + x0] * (1f - fx) + pixels[y1 * width + x1] * fx
        return top * (1f - fy) + bottom * fy
    }

    companion object {
        /** Long side of the tracking picture. 128 keeps one match well under a frame's time. */
        const val LONG_SIDE = 128

        private const val WHITE_LEVEL = 250f
        private const val BLACK_LEVEL = 5f

        /**
         * Turns a camera luma buffer into the small upright picture, averaging whole blocks so that
         * thin detail does not flicker from frame to frame.
         *
         * @param rotationDegrees clockwise turn that makes the buffer upright (CameraX's value).
         */
        fun fromLuma(
            luma: ByteArray,
            width: Int,
            height: Int,
            rotationDegrees: Int,
            longSide: Int = LONG_SIDE,
        ): GrayImage? {
            if (width <= 0 || height <= 0 || luma.size < width * height) return null
            if (rotationDegrees % 90 != 0) return null
            val turns = ((rotationDegrees / 90) % 4 + 4) % 4
            val scale = longSide.toFloat() / max(width, height)
            val w = max(1, (width * scale).roundToInt())
            val h = max(1, (height * scale).roundToInt())
            val small = FloatArray(w * h)
            for (y in 0 until h) {
                val y0 = y * height / h
                val y1 = max(y0 + 1, (y + 1) * height / h)
                for (x in 0 until w) {
                    val x0 = x * width / w
                    val x1 = max(x0 + 1, (x + 1) * width / w)
                    var sum = 0
                    for (row in y0 until y1) {
                        val base = row * width
                        for (column in x0 until x1) sum += luma[base + column].toInt() and 0xFF
                    }
                    small[y * w + x] = sum.toFloat() / ((y1 - y0) * (x1 - x0))
                }
            }
            if (turns == 0) return GrayImage(w, h, small)
            val outW = if (turns == 2) w else h
            val outH = if (turns == 2) h else w
            val out = FloatArray(outW * outH)
            for (y in 0 until h) {
                for (x in 0 until w) {
                    val nx: Int
                    val ny: Int
                    when (turns) {
                        1 -> { nx = h - 1 - y; ny = x }
                        2 -> { nx = w - 1 - x; ny = h - 1 - y }
                        else -> { nx = y; ny = w - 1 - x }
                    }
                    out[ny * outW + nx] = small[y * w + x]
                }
            }
            return GrayImage(outW, outH, out)
        }
    }
}
