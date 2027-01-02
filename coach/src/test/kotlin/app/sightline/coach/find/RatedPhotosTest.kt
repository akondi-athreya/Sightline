package app.sightline.coach.find

import app.sightline.coach.detect.DetectRect
import app.sightline.coach.loop.FindRequest
import app.sightline.coach.loop.SceneView
import app.sightline.coach.scene.GrayImage
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.nio.FloatBuffer
import kotlin.math.max
import kotlin.math.min
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Lets the app choose a frame in photos whose crops people have rated (GAICD), and compares its
 * choice with simply taking the biggest allowed frame.
 *
 * Runs only when RATED_PHOTOS names a folder with the data set's `annotations` and `small`, its
 * photos as raw 256 x 256 RGB named photo_WIDTHxHEIGHT.rgb, and RATED_MODEL a command that runs the
 * model: it reads count, picture and boxes, and answers two per box, framing and worth, all big-endian floats.
 */
class RatedPhotosTest {
    private class Rated(val box: DetectRect, val score: Float)

    @Test
    fun `the app's choice beats the biggest frame`() {
        val folder = System.getenv("RATED_PHOTOS")?.let(::File)
        val command = System.getenv("RATED_MODEL")
        assumeTrue(folder != null && command != null)
        val process = ProcessBuilder(command!!.split(" ")).redirectError(ProcessBuilder.Redirect.INHERIT).start()
        val send = DataOutputStream(process.outputStream.buffered())
        val answer = DataInputStream(process.inputStream.buffered())
        val ranker = CropRanker { scene, boxes ->
            CropModelInput.bothWays(scene.colour(256)!!, boxes) { fill, places ->
                val picture = FloatBuffer.allocate(3 * 256 * 256).also(fill)
                send.writeInt(places.size)
                for (value in picture.array()) send.writeFloat(value)
                for (b in places) for (v in listOf(b.left, b.top, b.right, b.bottom)) send.writeFloat(v)
                send.flush()
                val both = Array(places.size) { floatArrayOf(answer.readFloat(), answer.readFloat()) }
                val middle = FloatArray(SubjectFit.SIDE * SubjectFit.SIDE) { answer.readFloat() }
                Ratings(FloatArray(places.size) { both[it][0] }, FloatArray(places.size) { both[it][1] }, middle)
            }
        }
        val whole = DetectRect(0f, 0f, 1f, 1f)
        val lines = ArrayList<String>()
        var refused = 0
        for (file in File(folder, "small").listFiles()!!.sorted()) {
            val (name, wide, high) = Regex("(.+)_(\\d+)x(\\d+)").matchEntire(file.nameWithoutExtension)!!.destructured
            val image = object { val width = wide.toInt(); val height = high.toInt() }
            val rgb = file.readBytes()
            val rated = File(folder, "annotations/$name.txt").readLines().mapNotNull { line ->
                val n = line.trim().split(Regex("\\s+")).mapNotNull(String::toFloatOrNull)
                if (n.size != 5 || n[4] < 0) null
                else Rated(DetectRect(n[1] / image.width, n[0] / image.height, n[3] / image.width, n[2] / image.height), n[4])
            }
            val scene = object : SceneView {
                override val gray = GrayImage(96, 96 * image.height / image.width, FloatArray(96 * (96 * image.height / image.width)))
                override val subject: DetectRect? = null
                override fun colour(size: Int) = IntArray(size * size) { i ->
                    (rgb[3 * i].toInt() and 255 shl 16) or (rgb[3 * i + 1].toInt() and 255 shl 8) or (rgb[3 * i + 2].toInt() and 255)
                }
            }
            val request = FindRequest(whole, null)
            val boxes = FrameCandidates.all(request, scene.gray.aspect)
            val found = SceneFrameFinder(ranker).find(scene, request)
            val ratings = ranker.rate(scene, boxes)!!
            if (found == null) refused++
            val chosen = found ?: boxes[boxes.indices.maxByOrNull { ratings.framing[it] }!!]
            val biggest = boxes.maxOf { it.width * it.height }.let { area ->
                boxes.filter { it.width * it.height > area * 0.98f }.minByOrNull { kotlin.math.hypot(it.cx - 0.5f, it.cy - 0.5f) }!!
            }
            val best = boxes.maxOf { people(it, rated) }
            lines += listOf(
                name, people(chosen, rated), people(biggest, rated), boxes.map { people(it, rated) }.average(), best,
                nearest(chosen, rated), chosen.width * chosen.height, found != null, chosen.left, chosen.top, chosen.right, chosen.bottom,
            ).joinToString("\t")
        }
        process.destroy()
        File("build/rated-photos.tsv").writeText(lines.joinToString("\n"))
        fun mean(column: Int) = lines.map { it.split("\t")[column].toDouble() }.average()
        println("photos=${lines.size} app=${mean(1)} biggest=${mean(2)} average=${mean(3)} best=${mean(4)} closeness=${mean(5)} area=${mean(6)} refused=$refused")
        assertTrue(mean(1) > mean(2))
    }

    /** What people gave the rated crops most like [box]. */
    private fun people(box: DetectRect, rated: List<Rated>): Double {
        val near = rated.map { overlap(box, it.box) to it.score }.sortedByDescending { it.first }.take(4)
        val weights = near.map { Math.pow(it.first, 8.0) }
        return near.indices.sumOf { weights[it] * near[it].second } / weights.sum()
    }

    private fun nearest(box: DetectRect, rated: List<Rated>) = rated.maxOf { overlap(box, it.box) }

    private fun overlap(a: DetectRect, b: DetectRect): Double {
        val w = max(0f, min(a.right, b.right) - max(a.left, b.left)).toDouble()
        val h = max(0f, min(a.bottom, b.bottom) - max(a.top, b.top)).toDouble()
        return w * h / (a.width * a.height + b.width * b.height - w * h)
    }
}
