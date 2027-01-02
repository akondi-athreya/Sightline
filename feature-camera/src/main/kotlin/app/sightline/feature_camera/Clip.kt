package app.sightline.feature_camera

import app.sightline.coach.detect.DetectRect
import app.sightline.coach.scene.GrayImage
import app.sightline.coach.scene.SceneShift
import java.io.BufferedOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.zip.GZIPOutputStream

/**
 * Records what the loop saw, so a real walk with a real phone can be played again on a computer
 * after every change. Nothing leaves the phone until the user shares the file.
 *
 * The file is a gzip of: the word "SLC1", then blocks. 1 = frame (time ms, zoom, width, height, gray
 * bytes, 1 and four floats or 0 for the motion sensor). 2 = look (size, colour ints, 1 and the box or 0).
 */
class ClipWriter(val file: File) {
    private val out = DataOutputStream(BufferedOutputStream(GZIPOutputStream(FileOutputStream(file))))
    private var open = true

    init {
        out.writeBytes("SLC1")
    }

    @Synchronized
    fun frame(gray: GrayImage, timeMs: Long, zoom: Float, sensed: SceneShift?) {
        if (!open) return
        out.writeByte(1)
        out.writeLong(timeMs)
        out.writeFloat(zoom)
        out.writeShort(gray.width)
        out.writeShort(gray.height)
        out.write(ByteArray(gray.pixels.size) { gray.pixels[it].toInt().toByte() })
        out.writeBoolean(sensed != null)
        if (sensed != null) for (v in listOf(sensed.a, sensed.b, sensed.tx, sensed.ty)) out.writeFloat(v)
    }

    @Synchronized
    fun look(colour: IntArray?, box: DetectRect?) {
        if (!open) return
        out.writeByte(2)
        out.writeInt(colour?.size ?: 0)
        colour?.forEach { pixel ->
            out.writeByte(pixel shr 16)
            out.writeByte(pixel shr 8)
            out.writeByte(pixel)
        }
        out.writeBoolean(box != null)
        if (box != null) for (v in listOf(box.left, box.top, box.right, box.bottom)) out.writeFloat(v)
    }

    @Synchronized
    fun close() {
        if (!open) return
        open = false
        out.close()
    }
}
