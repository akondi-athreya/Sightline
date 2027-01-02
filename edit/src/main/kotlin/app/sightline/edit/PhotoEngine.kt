package app.sightline.edit

import java.util.stream.IntStream
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/** A picture that can be read and written in strips of rows, from several threads at once. */
interface PixelRows {
    val width: Int
    val height: Int

    /** Fills [into] with [count] rows from row [top], packed 0xAARRGGBB. */
    fun read(top: Int, count: Int, into: IntArray)
    fun write(top: Int, count: Int, from: IntArray)
}

/**
 * Draws a [PhotoEdit] into a picture, in place.
 *
 * Plain arithmetic on the processor: it looks the same on every phone, and the small picture on
 * screen gets exactly what the saved photo gets, because anything with a size (grain, glow, edges)
 * is measured against the picture and not in pixels.
 */
object PhotoEngine {
    private const val STRIP = 32

    fun apply(edit: PhotoEdit, picture: PixelRows) {
        if (edit.changesNothing) return
        val look = Recipe(edit, picture)
        val strips = (picture.height + STRIP - 1) / STRIP
        IntStream.range(0, strips).parallel().forEach { strip ->
            val top = strip * STRIP
            val count = min(STRIP, picture.height - top)
            val rows = IntArray(picture.width * count)
            picture.read(top, count, rows)
            for (row in 0 until count) look.row(rows, row * picture.width, top + row)
            picture.write(top, count, rows)
        }
    }

    /** The tone of one channel, 0..1 to 0..1. Never turns around, so no light part gets darker than a dark one. */
    internal fun tone(edit: PhotoEdit, value: Float, balance: Float): Float {
        var v = value.pow(2f.pow(-1.1f * edit[Knob.BRIGHTNESS]))
        // White balance pulls the middle and leaves black and white where they are.
        v = v.pow(1f / balance)

        val contrast = edit[Knob.CONTRAST]
        v = if (contrast >= 0f) v + contrast * (v * v * (3f - 2f * v) - v) * 1.2f else 0.5f + (v - 0.5f) * (1f + 0.5f * contrast)

        val bright = smooth(0.35f, 1f, v)
        val highlights = edit[Knob.HIGHLIGHTS]
        v += if (highlights > 0f) highlights * 0.6f * bright * (1f - v) else highlights * 0.2f * bright

        val dark = 1f - smooth(0f, 0.65f, v)
        val shadows = edit[Knob.SHADOWS]
        v += if (shadows > 0f) shadows * 0.9f * dark * v * (1f - v) else shadows * 0.55f * dark * v

        val fade = edit[Knob.FADE]
        return (v * (1f - 0.2f * fade) + 0.12f * fade).coerceIn(0f, 1f)
    }

    private fun smooth(from: Float, to: Float, v: Float): Float {
        val t = ((v - from) / (to - from)).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    private class Recipe(edit: PhotoEdit, picture: PixelRows) {
        private val width = picture.width
        private val halfW = picture.width / 2f
        private val halfH = picture.height / 2f
        private val corner = hypot(halfW, halfH)

        private val warmth = edit[Knob.WARMTH]
        private val tint = edit[Knob.TINT]
        private val red = table(edit, 1f + 0.28f * warmth + 0.08f * tint)
        private val green = table(edit, 1f + 0.03f * warmth - 0.16f * tint)
        private val blue = table(edit, 1f - 0.28f * warmth + 0.08f * tint)

        private val colour = edit[Knob.COLOUR]
        private val reds = edit[Knob.REDS]
        private val yellows = edit[Knob.YELLOWS]
        private val greens = edit[Knob.GREENS]
        private val blues = edit[Knob.BLUES]
        private val someColours = reds != 0f || yellows != 0f || greens != 0f || blues != 0f
        private val grain = edit[Knob.GRAIN]
        private val grainSize = max(1f, max(picture.width, picture.height) / 1800f)
        private val edges = edit[Knob.EDGES]
        private val glow = edit[Knob.GLOW].takeIf { it > 0f }?.let { Glow(picture, it) }

        private fun table(edit: PhotoEdit, balance: Float) = FloatArray(256) { tone(edit, it / 255f, balance) }

        fun row(pixels: IntArray, start: Int, y: Int) {
            val dy = (y + 0.5f - halfH) / corner
            val light = FloatArray(3)
            for (x in 0 until width) {
                val pixel = pixels[start + x]
                var r = red[pixel shr 16 and 255]
                var g = green[pixel shr 8 and 255]
                var b = blue[pixel and 255]

                if (colour != 0f || someColours) {
                    val grey = 0.299f * r + 0.587f * g + 0.114f * b
                    var more = colour
                    val high = max(r, max(g, b))
                    val spread = high - min(r, min(g, b))
                    if (someColours && spread > 0.004f) more += forHue(r, g, b, high, spread)
                    // Pale colours gain more than strong ones, so skin and skies don't turn to paint.
                    val gain = if (more > 0f) 1f + more * (1.15f - 0.8f * spread) else max(0f, 1f + more)
                    r = grey + (r - grey) * gain
                    g = grey + (g - grey) * gain
                    b = grey + (b - grey) * gain
                }
                if (glow != null) {
                    glow.at(x, y, light)
                    r = 1f - (1f - r.coerceIn(0f, 1f)) * (1f - light[0])
                    g = 1f - (1f - g.coerceIn(0f, 1f)) * (1f - light[1])
                    b = 1f - (1f - b.coerceIn(0f, 1f)) * (1f - light[2])
                }
                if (edges != 0f) {
                    val dx = (x + 0.5f - halfW) / corner
                    val dim = 1f - 0.7f * edges * smooth(0.16f, 1.05f, dx * dx + dy * dy)
                    r *= dim
                    g *= dim
                    b *= dim
                }
                if (grain != 0f) {
                    val grey = 0.299f * r + 0.587f * g + 0.114f * b
                    val middle = 1f - (2f * grey - 1f) * (2f * grey - 1f) * 0.7f
                    val speck = noise(x / grainSize, y / grainSize) * 0.2f * grain * middle
                    r += speck
                    g += speck
                    b += speck
                }
                pixels[start + x] = (pixel and (255 shl 24)) or (byte(r) shl 16) or (byte(g) shl 8) or byte(b)
            }
        }

        /** How much the colour knobs say about this hue; neighbours blend into each other. */
        private fun forHue(r: Float, g: Float, b: Float, high: Float, spread: Float): Float {
            val hue = 60f * when (high) {
                r -> ((g - b) / spread + 6f) % 6f
                g -> (b - r) / spread + 2f
                else -> (r - g) / spread + 4f
            }
            return reds * near(hue, 0f, 45f) + yellows * near(hue, 50f, 40f) + greens * near(hue, 125f, 60f) + blues * near(hue, 220f, 65f)
        }

        private fun near(hue: Float, centre: Float, reach: Float): Float {
            val away = abs(hue - centre).let { min(it, 360f - it) }
            return max(0f, 1f - away / reach)
        }
    }

    private fun byte(v: Float): Int = (v.coerceIn(0f, 1f) * 255f + 0.5f).toInt()

    /** -1..1, soft between whole steps and the same every time. */
    private fun noise(x: Float, y: Float): Float {
        val x0 = x.toInt()
        val y0 = y.toInt()
        val fx = x - x0
        val fy = y - y0
        val top = speck(x0, y0) * (1f - fx) + speck(x0 + 1, y0) * fx
        val bottom = speck(x0, y0 + 1) * (1f - fx) + speck(x0 + 1, y0 + 1) * fx
        return top * (1f - fy) + bottom * fy
    }

    private fun speck(x: Int, y: Int): Float {
        var h = x * 374761393 + y * 668265263
        h = (h xor (h ushr 13)) * 1274126177
        return ((h xor (h ushr 16)) and 0xFFFF) / 32767.5f - 1f
    }

    /** The bright parts of the picture, small and blurred, to be added back as light. */
    private class Glow(picture: PixelRows, private val strength: Float) {
        private val step = max(1f, max(picture.width, picture.height) / 160f)
        private val w = max(1, (picture.width / step).toInt())
        private val h = max(1, (picture.height / step).toInt())
        private var light = FloatArray(w * h * 3)

        init {
            val row = IntArray(picture.width)
            val samples = 3
            for (y in 0 until h) for (s in 0 until samples) {
                picture.read(min(picture.height - 1, ((y + (s + 0.5f) / samples) * step).toInt()), 1, row)
                for (x in 0 until w) for (t in 0 until samples) {
                    val pixel = row[min(picture.width - 1, ((x + (t + 0.5f) / samples) * step).toInt())]
                    val r = (pixel shr 16 and 255) / 255f
                    val g = (pixel shr 8 and 255) / 255f
                    val b = (pixel and 255) / 255f
                    val bright = smooth(0.55f, 1f, 0.299f * r + 0.587f * g + 0.114f * b) / (samples * samples)
                    val at = (y * w + x) * 3
                    light[at] += r * bright
                    light[at + 1] += g * bright
                    light[at + 2] += b * bright
                }
            }
            repeat(3) { light = blurred(blurred(light, 1, 0), 0, 1) }
            for (i in light.indices) light[i] *= 0.55f * strength
        }

        private fun blurred(from: FloatArray, dx: Int, dy: Int): FloatArray {
            val reach = 4
            val out = FloatArray(from.size)
            for (y in 0 until h) for (x in 0 until w) for (c in 0..2) {
                var sum = 0f
                for (k in -reach..reach) {
                    sum += from[((y + k * dy).coerceIn(0, h - 1) * w + (x + k * dx).coerceIn(0, w - 1)) * 3 + c]
                }
                out[(y * w + x) * 3 + c] = sum / (2 * reach + 1)
            }
            return out
        }

        fun at(x: Int, y: Int, into: FloatArray) {
            val gx = ((x + 0.5f) / step - 0.5f).coerceIn(0f, w - 1f)
            val gy = ((y + 0.5f) / step - 0.5f).coerceIn(0f, h - 1f)
            val x0 = gx.toInt()
            val y0 = gy.toInt()
            val x1 = min(w - 1, x0 + 1)
            val y1 = min(h - 1, y0 + 1)
            val fx = gx - x0
            val fy = gy - y0
            for (c in 0..2) {
                val top = light[(y0 * w + x0) * 3 + c] * (1f - fx) + light[(y0 * w + x1) * 3 + c] * fx
                val bottom = light[(y1 * w + x0) * 3 + c] * (1f - fx) + light[(y1 * w + x1) * 3 + c] * fx
                into[c] = top * (1f - fy) + bottom * fy
            }
        }
    }
}
