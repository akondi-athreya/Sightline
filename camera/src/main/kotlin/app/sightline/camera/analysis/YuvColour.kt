package app.sightline.camera.analysis

import java.nio.ByteBuffer

/** One plane of a camera buffer. */
class YuvPlane(val buffer: ByteBuffer, val rowStride: Int, val pixelStride: Int) {
    fun at(x: Int, y: Int): Int = buffer.get(y * rowStride + x * pixelStride).toInt() and 0xFF
}

/** Turns a camera buffer into the small upright colour picture the models look at. */
object YuvColour {

    /**
     * The whole [width] x [height] buffer turned upright and squeezed to [size] x [size], packed
     * 0xRRGGBB. Each pixel is the mean of the brightness samples it covers.
     *
     * @param degrees clockwise turn that makes the buffer upright.
     */
    fun upright(y: YuvPlane, u: YuvPlane, v: YuvPlane, width: Int, height: Int, degrees: Int, size: Int): IntArray {
        val turns = ((degrees / 90) % 4 + 4) % 4
        val out = IntArray(size * size)
        for (row in 0 until size) {
            val y0 = row * height / size
            val y1 = maxOf(y0 + 1, (row + 1) * height / size)
            for (column in 0 until size) {
                val x0 = column * width / size
                val x1 = maxOf(x0 + 1, (column + 1) * width / size)
                var sum = 0
                for (py in y0 until y1) for (px in x0 until x1) sum += y.at(px, py)
                val cx = (x0 + x1) / 2 / 2
                val cy = (y0 + y1) / 2 / 2
                val colour = rgb(sum.toFloat() / ((y1 - y0) * (x1 - x0)), u.at(cx, cy) - 128, v.at(cx, cy) - 128)
                val at = when (turns) {
                    0 -> row * size + column
                    1 -> column * size + (size - 1 - row)
                    2 -> (size - 1 - row) * size + (size - 1 - column)
                    else -> (size - 1 - column) * size + row
                }
                out[at] = colour
            }
        }
        return out
    }

    /** Full range BT.601, which is what Android cameras deliver. */
    private fun rgb(y: Float, u: Int, v: Int): Int {
        val r = (y + 1.402f * v + 0.5f).toInt().coerceIn(0, 255)
        val g = (y - 0.344136f * u - 0.714136f * v + 0.5f).toInt().coerceIn(0, 255)
        val b = (y + 1.772f * u + 0.5f).toInt().coerceIn(0, 255)
        return (r shl 16) or (g shl 8) or b
    }
}
