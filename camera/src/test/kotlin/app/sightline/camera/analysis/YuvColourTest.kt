package app.sightline.camera.analysis

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer

class YuvColourTest {

    /** Upright 48 x 64: red top left quarter, green top right, blue bottom left, white bottom right. */
    private fun colourAt(x: Int, y: Int): Triple<Int, Int, Int> = when {
        y < 32 && x < 24 -> Triple(76, 85, 255)
        y < 32 -> Triple(150, 44, 21)
        x < 24 -> Triple(29, 255, 107)
        else -> Triple(255, 128, 128)
    }

    @Test
    fun `colours land upright for every sensor turn`() {
        for (degrees in listOf(0, 90, 180, 270)) {
            val w = if (degrees % 180 == 90) 64 else 48
            val h = if (degrees % 180 == 90) 48 else 64
            val stride = w + 16
            val yPlane = ByteBuffer.allocate(stride * h)
            // The two colour planes share one buffer, as on most phones.
            val uv = ByteBuffer.allocate(stride * h / 2 + 1)
            for (by in 0 until h) for (bx in 0 until w) {
                val (x, y) = when (degrees) {
                    0 -> bx to by
                    90 -> (h - 1 - by) to bx
                    180 -> (w - 1 - bx) to (h - 1 - by)
                    else -> by to (w - 1 - bx)
                }
                val (luma, u, v) = colourAt(x, y)
                yPlane.put(by * stride + bx, luma.toByte())
                uv.put(by / 2 * stride + bx / 2 * 2, u.toByte())
                uv.put(by / 2 * stride + bx / 2 * 2 + 1, v.toByte())
            }
            val u = uv.duplicate()
            val v = uv.duplicate().apply { position(1) }.slice()
            val out = YuvColour.upright(YuvPlane(yPlane, stride, 1), YuvPlane(u, stride, 2), YuvPlane(v, stride, 2), w, h, degrees, 32)
            fun near(x: Int, y: Int, rgb: Int) {
                val got = out[y * 32 + x]
                for (shift in listOf(16, 8, 0)) {
                    assertTrue(
                        "$degrees at $x,$y: ${Integer.toHexString(got)}",
                        kotlin.math.abs((got shr shift and 255) - (rgb shr shift and 255)) <= 3,
                    )
                }
            }
            near(5, 5, 0xFF0000)
            near(26, 5, 0x00FF00)
            near(5, 26, 0x0000FF)
            near(26, 26, 0xFFFFFF)
            assertEquals(32 * 32, out.size)
        }
    }
}
