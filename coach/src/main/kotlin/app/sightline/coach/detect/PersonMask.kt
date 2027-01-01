package app.sightline.coach.detect

import java.nio.FloatBuffer

/** Turns the person model's picture of "how sure am I this is a person" into one box. */
object PersonMask {

    /** A pixel counts as person from here up. */
    private const val SURE = 0.5f

    /** A person is at least this much of the picture; less is noise or too far away to frame. */
    private const val MIN_SHARE = 0.004f

    /** A second blob this big next to the biggest one is another person in the same photo. */
    private const val ALSO_A_PERSON = 0.25f

    /** Rows and columns with fewer pixels than this share of the fullest one are stray edges. */
    private const val STRAY = 0.06f

    /**
     * The box around everyone in the picture, as fractions of it, or null without a person.
     *
     * Joined-up blobs are measured one by one so that a few wrong pixels in a corner can't stretch
     * the box across the picture, and thin whiskers on a blob's edge are trimmed.
     */
    fun box(mask: FloatBuffer, width: Int, height: Int): DetectRect? {
        val size = width * height
        if (width <= 0 || height <= 0 || mask.capacity() < size) return null
        val blob = IntArray(size)
        val sizes = ArrayList<Int>()
        sizes.add(0)
        val stack = IntArray(size)
        for (start in 0 until size) {
            if (blob[start] != 0 || !(mask.get(start) >= SURE)) continue
            val id = sizes.size
            var count = 0
            var top = 0
            stack[top++] = start
            blob[start] = id
            while (top > 0) {
                val at = stack[--top]
                count++
                val x = at % width
                if (x > 0) top = visit(at - 1, mask, blob, id, stack, top)
                if (x < width - 1) top = visit(at + 1, mask, blob, id, stack, top)
                if (at >= width) top = visit(at - width, mask, blob, id, stack, top)
                if (at < size - width) top = visit(at + width, mask, blob, id, stack, top)
            }
            sizes.add(count)
        }
        val biggest = sizes.max()
        if (biggest < MIN_SHARE * size) return null

        var all: DetectRect? = null
        for (id in 1 until sizes.size) {
            if (sizes[id] < ALSO_A_PERSON * biggest) continue
            val one = trimmed(blob, id, width, height)
            val before = all
            all = if (before == null) one else DetectRect(
                minOf(before.left, one.left),
                minOf(before.top, one.top),
                maxOf(before.right, one.right),
                maxOf(before.bottom, one.bottom),
            )
        }
        return all
    }

    private fun visit(at: Int, mask: FloatBuffer, blob: IntArray, id: Int, stack: IntArray, top: Int): Int {
        if (blob[at] != 0 || !(mask.get(at) >= SURE)) return top
        blob[at] = id
        stack[top] = at
        return top + 1
    }

    private fun trimmed(blob: IntArray, id: Int, width: Int, height: Int): DetectRect {
        val columns = IntArray(width)
        val rows = IntArray(height)
        for (i in blob.indices) {
            if (blob[i] != id) continue
            columns[i % width]++
            rows[i / width]++
        }
        val minColumn = columns.max() * STRAY
        val minRow = rows.max() * STRAY
        return DetectRect(
            columns.indexOfFirst { it > minColumn }.toFloat() / width,
            rows.indexOfFirst { it > minRow }.toFloat() / height,
            (columns.indexOfLast { it > minColumn } + 1f) / width,
            (rows.indexOfLast { it > minRow } + 1f) / height,
        )
    }
}
