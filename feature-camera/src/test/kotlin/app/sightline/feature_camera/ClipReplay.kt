package app.sightline.feature_camera

import app.sightline.coach.detect.DetectRect
import app.sightline.coach.loop.FramingLoop
import app.sightline.coach.loop.LoopConfig
import app.sightline.coach.loop.LoopEffect
import app.sightline.coach.loop.LoopFrame
import app.sightline.coach.loop.LoopPhase
import app.sightline.coach.loop.SceneView
import app.sightline.coach.scene.GrayImage
import app.sightline.coach.scene.ScenePicture
import app.sightline.coach.scene.SceneShift
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.File
import java.util.zip.GZIPInputStream
import kotlin.math.abs
import kotlin.math.sqrt

/** One recorded picture, and the box the app found in it if it looked. */
internal class ClipFrame(val gray: GrayImage, val timeMs: Long, val zoom: Float, val sensed: SceneShift?) {
    var looked = false
    var box: DetectRect? = null
}

/** Reads what [ClipWriter] wrote. A clip cut short, because the app was closed, gives what is there. */
internal fun readClip(file: File): List<ClipFrame> {
    val frames = ArrayList<ClipFrame>()
    DataInputStream(BufferedInputStream(GZIPInputStream(file.inputStream()))).use { data ->
        val magic = ByteArray(4).also(data::readFully).toString(Charsets.US_ASCII)
        require(magic == "SLC1") { "${file.name} is not a clip" }
        try {
            while (true) when (val block = data.readByte().toInt()) {
                1 -> {
                    val time = data.readLong()
                    val zoom = data.readFloat()
                    val width = data.readUnsignedShort()
                    val height = data.readUnsignedShort()
                    val bytes = ByteArray(width * height).also(data::readFully)
                    val sensed = if (data.readBoolean()) SceneShift(data.readFloat(), data.readFloat(), data.readFloat(), data.readFloat()) else null
                    frames += ClipFrame(GrayImage(width, height, FloatArray(bytes.size) { (bytes[it].toInt() and 255).toFloat() }), time, zoom, sensed)
                }
                2 -> {
                    data.skipNBytes(3L * data.readInt())
                    val box = if (data.readBoolean()) DetectRect(data.readFloat(), data.readFloat(), data.readFloat(), data.readFloat()) else null
                    frames.last().apply { looked = true; this.box = box }
                }
                else -> error("unknown block $block")
            }
        } catch (_: EOFException) {
            // The end.
        }
    }
    return frames
}

/**
 * @property sticks how alike the inside of the box is to what was inside when it was found, 0..1,
 *   for every picture with a box that is at least half in view.
 */
internal class Replay(val frames: Int, val boxes: Int, val photos: Int, val sticks: List<Double>, val lost: Int) {
    /** The value nine of ten pictures reach. */
    val sticksMostly get() = sticks.sorted().getOrElse(sticks.size / 10) { 0.0 }

    override fun toString() =
        "pictures=$frames boxes=$boxes photos=$photos lost=$lost sticks=%.2f mostly=%.2f".format(sticks.average(), sticksMostly)
}

/** Plays a clip through the real loop. [sheet] gets a picture of about forty moments with the box drawn. */
internal fun replay(clip: List<ClipFrame>, sheet: File? = null): Replay {
    var at = 0
    val loop = FramingLoop(LoopConfig(maxZoom = 10f), { _, _ -> clip.withIndex().filter { it.value.looked }.minByOrNull { abs(it.index - at) }?.value?.box })
    var anchor: Pair<GrayImage, DetectRect>? = null
    var photos = 0
    var lost = 0
    val sticks = ArrayList<Double>()
    val drawn = ArrayList<ByteArray>()
    for ((index, frame) in clip.withIndex()) {
        at = index
        val before = loop.state
        val scene = object : SceneView {
            override val gray = frame.gray
            override val subject: DetectRect? = null
        }
        val effects = loop.onFrame(LoopFrame(ScenePicture(frame.gray), frame.timeMs, frame.zoom, scene, frame.sensed))
        if (effects.any { it is LoopEffect.Capture }) {
            photos++
            loop.onCaptured(true)
        }
        val state = loop.state
        val box = state.box
        if (before.box != null && state.phase == LoopPhase.SEARCHING) lost++
        if (state.boxId != before.boxId) anchor = box?.let { frame.gray to it }
        if (box != null) anchor?.let { (then, first) -> likeness(then, first, frame.gray, box)?.let(sticks::add) }
        if (sheet != null && index % maxOf(1, clip.size / 40) == 0) drawn += draw(frame.gray, box)
    }
    if (sheet != null && drawn.isNotEmpty()) write(drawn, clip[0].gray.width, clip[0].gray.height, sheet)
    return Replay(clip.size, loop.state.boxId, photos, sticks, lost)
}

/** Red, green and blue of every pixel, with the box in yellow. */
private fun draw(gray: GrayImage, box: DetectRect?): ByteArray {
    val out = ByteArray(gray.pixels.size * 3) { gray.pixels[it / 3].toInt().coerceIn(0, 255).toByte() }
    if (box == null) return out
    fun dot(x: Int, y: Int) {
        if (x !in 0 until gray.width || y !in 0 until gray.height) return
        val i = (y * gray.width + x) * 3
        out[i] = -1
        out[i + 1] = -42
        out[i + 2] = 10
    }
    val (left, right) = (box.left * gray.width).toInt() to (box.right * gray.width).toInt()
    val (top, bottom) = (box.top * gray.height).toInt() to (box.bottom * gray.height).toInt()
    for (x in left..right) for (y in listOf(top, top + 1, bottom - 1, bottom)) dot(x, y)
    for (y in top..bottom) for (x in listOf(left, left + 1, right - 1, right)) dot(x, y)
    return out
}

/** A .ppm picture, ten moments in a row. */
private fun write(drawn: List<ByteArray>, width: Int, height: Int, sheet: File) {
    val rows = (drawn.size + 9) / 10
    val all = ByteArray(width * 10 * height * rows * 3)
    drawn.forEachIndexed { i, one ->
        for (y in 0 until height) {
            one.copyInto(all, ((i / 10 * height + y) * width * 10 + i % 10 * width) * 3, y * width * 3, (y + 1) * width * 3)
        }
    }
    sheet.writeBytes("P6 ${width * 10} ${height * rows} 255\n".toByteArray() + all)
}

/** Correlation of the two boxes' insides on a 24 x 24 grid; null when too little of either is in view. */
private fun likeness(a: GrayImage, boxA: DetectRect, b: GrayImage, boxB: DetectRect): Double? {
    val p = ArrayList<Double>()
    val q = ArrayList<Double>()
    for (row in 0 until GRID) for (column in 0 until GRID) {
        val u = (column + 0.5f) / GRID
        val v = (row + 0.5f) / GRID
        val x = a.at(boxA.left + u * boxA.width, boxA.top + v * boxA.height) ?: continue
        val y = b.at(boxB.left + u * boxB.width, boxB.top + v * boxB.height) ?: continue
        p += x
        q += y
    }
    if (p.size < GRID * GRID / 2) return null
    val (mp, mq) = p.average() to q.average()
    val top = p.indices.sumOf { (p[it] - mp) * (q[it] - mq) }
    val bottom = sqrt(p.sumOf { (it - mp) * (it - mp) } * q.sumOf { (it - mq) * (it - mq) })
    return if (bottom < 1e-6) null else top / bottom
}

/** The mean of 3 x 3 pixels, so that noise doesn't count. */
private fun GrayImage.at(x: Float, y: Float): Double? {
    val cx = (x * width).toInt()
    val cy = (y * height).toInt()
    if (cx < 1 || cy < 1 || cx >= width - 1 || cy >= height - 1) return null
    var sum = 0.0
    for (dy in -1..1) for (dx in -1..1) sum += pixels[(cy + dy) * width + cx + dx]
    return sum / 9
}

private const val GRID = 24
