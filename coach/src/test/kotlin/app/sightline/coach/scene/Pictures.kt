package app.sightline.coach.scene

import java.util.Random
import kotlin.math.cos
import kotlin.math.sin

/** A made-up wall full of shapes, and a camera that looks at a part of it. */
class Wall(seed: Int) {
    private val side = 900
    private val photo: GrayImage

    init {
        val random = Random(seed.toLong())
        val pixels = FloatArray(side * side) { 120f + 30f * sin(it % side / 130f) + 20f * cos(it / side / 90f) }
        repeat(160) {
            val w = 15 + random.nextInt(90)
            val h = 15 + random.nextInt(90)
            val x0 = random.nextInt(side - w)
            val y0 = random.nextInt(side - h)
            val level = 30f + random.nextInt(200)
            val round = random.nextBoolean()
            for (y in 0 until h) for (x in 0 until w) {
                val dx = 2f * x / w - 1f
                val dy = 2f * y / h - 1f
                if (!round || dx * dx + dy * dy < 1f) pixels[(y0 + y) * side + x0 + x] = level
            }
        }
        photo = GrayImage(side, side, pixels)
    }

    /** What a 3:4 camera sees around ([x], [y]) on the wall, [width] wide, as a camera buffer. */
    fun look(x: Float, y: Float, width: Float, roll: Float = 0f, light: Float = 1f): ScenePicture {
        val w = 96
        val h = 128
        val step = width / w
        val c = cos(roll)
        val s = sin(roll)
        val out = FloatArray(w * h)
        for (v in 0 until h) for (u in 0 until w) {
            var sum = 0f
            for (part in 0 until 4) {
                val dx = (u - w / 2f + 0.25f + 0.5f * (part % 2)) * step
                val dy = (v - h / 2f + 0.25f + 0.5f * (part / 2)) * step
                val px = (x + c * dx - s * dy).coerceIn(0f, side - 1f)
                val py = (y + s * dx + c * dy).coerceIn(0f, side - 1f)
                sum += photo.sample(px, py)
            }
            out[v * w + u] = (sum / 4f * light).coerceIn(0f, 255f)
        }
        return ScenePicture(GrayImage(w, h, out))
    }
}
