package app.sightline.feature_camera

import app.sightline.coach.detect.DetectRect
import app.sightline.coach.scene.GrayImage
import java.io.File
import kotlin.math.sin
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ClipReplayTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val found = DetectRect(0.42f, 0.2f, 0.92f, 0.7f)
    private val random = Random(7)
    private val blobs = List(90) {
        floatArrayOf(random.nextFloat() * 700 - 200, random.nextFloat() * 700 - 200, 12 + random.nextFloat() * 50, random.nextFloat() * 160 - 80)
    }

    /** A made-up room, seen from [x], [y]. */
    private fun room(x: Float, y: Float) = GrayImage(180, 240, FloatArray(180 * 240) { i ->
        val px = i % 180 + x
        val py = i / 180 + y
        var light = 120f + 20f * sin(px / 37f) + random.nextFloat() * 6f
        for ((bx, by, size, shade) in blobs) if (px in bx..bx + size && py in by..by + size) light += shade
        light.coerceIn(0f, 255f)
    })

    /** The phone is held still, a box is found, and then the phone turns until the box is in the middle. */
    private fun record(file: File, pictures: Int = 200) {
        val writer = ClipWriter(file)
        for (i in 0 until pictures) {
            val way = ((i - 40) / 60f).coerceIn(0f, 1f)
            writer.frame(room(30f * way, -12f * way), 1_000L + i * 33, 1f, null)
            if (i == 20) writer.look(IntArray(16) { 0x336699 }, found)
        }
        writer.close()
    }

    @Test
    fun `a recorded clip plays again with the box on the same thing and one photo`() {
        val file = folder.newFile("walk.slc")
        record(file)
        val clip = readClip(file)
        assertEquals(200, clip.size)
        assertEquals(found, clip[20].box)
        val result = replay(clip, File("build/clips").apply { mkdirs() }.resolve("made-up.ppm"))
        println(result)
        assertEquals(1, result.photos)
        assertEquals(0, result.lost)
        assertTrue("$result", result.sticksMostly > 0.9)
    }

    @Test
    fun `a clip cut short still opens`() {
        val file = folder.newFile("short.slc")
        record(file, 60)
        file.writeBytes(file.readBytes().let { it.copyOf(it.size / 2) })
        assertTrue(readClip(file).size in 10..59)
    }

    /** Clips from real phones: put them in a folder and name it in CLIPS. */
    @Test
    fun `clips from real phones`() {
        val clips = System.getenv("CLIPS")?.let(::File)?.listFiles { file -> file.extension == "slc" }.orEmpty().sorted()
        assumeTrue(clips.isNotEmpty())
        val out = File("build/clips").apply { mkdirs() }
        val results = clips.associate { it.name to replay(readClip(it), out.resolve(it.nameWithoutExtension + ".ppm")) }
        val lines = results.map { (name, result) -> "$name $result" }
        out.resolve("results.txt").writeText(lines.joinToString("\n"))
        println(lines.joinToString("\n"))
        for ((name, result) in results) assertTrue("$name $result", result.boxes == 0 || result.sticksMostly > 0.7)
    }
}
