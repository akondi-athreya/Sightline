package app.sightline.camera.photo

import kotlin.math.roundToInt

/** A part of an upright photo, as fractions of it. */
data class PhotoArea(val left: Float, val top: Float, val right: Float, val bottom: Float) {

    /** The pixels of a [width] x [height] upright photo inside this area, or null when there are none. */
    fun pixels(width: Int, height: Int): PixelRect? {
        if (!(left.isFinite() && top.isFinite() && right.isFinite() && bottom.isFinite())) return null
        // Size first, then place: two boxes of one shape must not differ by a rounding pixel.
        val w = ((right - left) * width).roundToInt().coerceAtMost(width)
        val h = ((bottom - top) * height).roundToInt().coerceAtMost(height)
        if (w < 1 || h < 1) return null
        val x = (left * width).roundToInt().coerceIn(0, width - w)
        val y = (top * height).roundToInt().coerceIn(0, height - h)
        return PixelRect(x, y, x + w, y + h)
    }

    companion object {
        /** The biggest area of shape [ratio] (width / height) in the middle of a photo. */
        fun middle(ratio: Float, width: Int, height: Int): PhotoArea {
            val whole = width.toFloat() / height
            val w = minOf(1f, ratio / whole) / 2f
            val h = minOf(1f, whole / ratio) / 2f
            return PhotoArea(0.5f - w, 0.5f - h, 0.5f + w, 0.5f + h)
        }
    }
}

data class PixelRect(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val width: Int get() = right - left
    val height: Int get() = bottom - top
}

/**
 * What an EXIF orientation asks for: turn the stored picture clockwise by [turns] quarters, then
 * flip it sideways if [mirrored]. The result is the upright photo.
 */
data class StoredTurn(val turns: Int, val mirrored: Boolean) {

    val swapsSides: Boolean get() = turns % 2 == 1

    /** Where an area of the upright photo sits in the stored picture of [width] x [height] pixels. */
    fun toStored(area: PixelRect, width: Int, height: Int): PixelRect {
        val uprightWidth = if (swapsSides) height else width
        val a = if (!mirrored) area else PixelRect(uprightWidth - area.right, area.top, uprightWidth - area.left, area.bottom)
        return when (turns) {
            0 -> a
            1 -> PixelRect(a.top, height - a.right, a.bottom, height - a.left)
            2 -> PixelRect(width - a.right, height - a.bottom, width - a.left, height - a.top)
            else -> PixelRect(width - a.bottom, a.left, width - a.top, a.right)
        }
    }

    companion object {
        /** [orientation] is the raw EXIF tag, 1 to 8. */
        fun ofExif(orientation: Int): StoredTurn = when (orientation) {
            2 -> StoredTurn(0, true)
            3 -> StoredTurn(2, false)
            4 -> StoredTurn(2, true)
            5 -> StoredTurn(1, true)
            6 -> StoredTurn(1, false)
            7 -> StoredTurn(3, true)
            8 -> StoredTurn(3, false)
            else -> StoredTurn(0, false)
        }
    }
}
