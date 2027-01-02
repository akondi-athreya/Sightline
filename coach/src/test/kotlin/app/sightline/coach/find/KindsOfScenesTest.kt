package app.sightline.coach.find

import app.sightline.coach.ViewMapping
import app.sightline.coach.detect.DetectRect
import app.sightline.coach.detect.Found
import app.sightline.coach.detect.MainThing
import app.sightline.coach.loop.FindRequest
import app.sightline.coach.loop.SceneView
import app.sightline.coach.scene.GrayImage
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.nio.FloatBuffer
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Lets the app's own picking code look at a folder of photos, and writes down what it did with each,
 * so that tools/aesthetic/picker/kinds.py can score it per kind of scene.
 *
 * Runs only when SCENE_PHOTOS names a folder made by prep.py (`small`, the photos as raw 256 x 256 RGB named
 * photo_WIDTHxHEIGHT.rgb, and `things`, what the detector saw) and RATED_MODEL a command as in [RatedPhotosTest].
 */
class KindsOfScenesTest {

    @Test
    fun `write down what the app does with each photo`() {
        val folder = System.getenv("SCENE_PHOTOS")?.let(::File)
        val command = System.getenv("RATED_MODEL")
        assumeTrue(folder != null && command != null)
        val process = ProcessBuilder(command!!.split(" ")).redirectError(ProcessBuilder.Redirect.INHERIT).start()
        val send = DataOutputStream(process.outputStream.buffered())
        val answer = DataInputStream(process.inputStream.buffered())
        val lines = File(folder, "small").listFiles()!!.sorted().map { file ->
            val (name, wide, high) = Regex("(.+)_(\\d+)x(\\d+)").matchEntire(file.nameWithoutExtension)!!.destructured
            val rgb = file.readBytes()
            val found = File(folder, "things/$name.tsv").readLines().filter { it.isNotBlank() }.map { line ->
                val part = line.split("\t")
                val n = part.drop(1).map(String::toFloat)
                Found(part[0], n[0], DetectRect(n[1], n[2], n[3], n[4]))
            }
            val rows = 96 * high.toInt() / wide.toInt()
            val scene = object : SceneView {
                override val gray = GrayImage(96, rows, FloatArray(96 * rows))
                override val subject = MainThing.together(found.filter { it.kind == "person" }.map { it.box })
                override val thing = MainThing.of(found.filter { it.kind != "person" })
                override val subjects = MainThing.subjects(found.filter { it.kind != "person" })
                override fun colour(size: Int) = IntArray(size * size) { i ->
                    (rgb[3 * i].toInt() and 255 shl 16) or (rgb[3 * i + 1].toInt() and 255 shl 8) or (rgb[3 * i + 2].toInt() and 255)
                }
            }
            val known = HashMap<List<DetectRect>, Ratings>()
            val ranker = CropRanker { view, boxes ->
                known.getOrPut(boxes) {
                    CropModelInput.bothWays(view.colour(256)!!, boxes) { fill, places ->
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
            }
            // An upright 3:4 picture is what the phone's camera gives, and a tall screen shows only its middle.
            val upright = wide.toFloat() / high.toFloat() in 0.74f..0.76f
            val visible = if (upright) ViewMapping(3f / 4f, 0.5f).visible else DetectRect(0f, 0f, 1f, 1f)
            val finder = SceneFrameFinder(ranker)
            val shown = finder.find(scene, FindRequest(visible, null))
            val asked = finder.find(scene, FindRequest(visible, null, asked = true))
            (listOf(name, scene.subject != null) + listOf(shown, asked).flatMap { box ->
                if (box == null) listOf("", "", "", "") else listOf(box.left, box.top, box.right, box.bottom)
            }).joinToString("\t")
        }
        process.destroy()
        File("build/kinds-of-scenes.tsv").writeText(lines.joinToString("\n"))
        println("photos=${lines.size}")
    }
}
