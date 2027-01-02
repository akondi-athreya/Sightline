package app.sightline.coach

import app.sightline.coach.detect.DetectRect
import app.sightline.coach.scene.GrayImage
import app.sightline.coach.scene.Wall
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.Random

class PhotoAlignerTest {
    private val box = DetectRect(0.2f, 0.25f, 0.7f, 0.75f)

    @Test
    fun `finds the box again after the hand moved`() {
        val random = Random(4)
        repeat(12) { seed ->
            val wall = Wall(seed)
            val width = 400f
            val dx = (random.nextFloat() - 0.5f) * 0.16f
            val dy = (random.nextFloat() - 0.5f) * 0.12f
            val grow = 1f + (random.nextFloat() - 0.5f) * 0.1f
            val seen = wall.look(450f, 450f, width).image
            val taken = wall.look(450f + dx * width, 450f + dy * width * 4f / 3f, width * grow, light = 1.2f).image
            val found = PhotoAligner.align(box, seen, taken)
            fun moved(v: Float, by: Float) = 0.5f + (v - 0.5f - by) / grow
            assertEquals("seed $seed left", moved(box.left, dx), found.left, 0.01f)
            assertEquals("seed $seed top", moved(box.top, dy), found.top, 0.01f)
            assertEquals("seed $seed right", moved(box.right, dx), found.right, 0.01f)
            assertEquals("seed $seed bottom", moved(box.bottom, dy), found.bottom, 0.01f)
        }
    }

    @Test
    fun `keeps the box when the photo shows something else or nothing`() {
        val seen = Wall(1).look(450f, 450f, 400f).image
        assertEquals(box, PhotoAligner.align(box, seen, Wall(2).look(450f, 450f, 400f).image))
        assertEquals(box, PhotoAligner.align(box, seen, GrayImage(96, 128, FloatArray(96 * 128) { 90f })))
        assertEquals(box, PhotoAligner.align(box, seen, GrayImage(128, 96, FloatArray(96 * 128))))
    }
}
