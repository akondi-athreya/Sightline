package app.sightline.feature_camera

import java.util.Locale

/**
 * One line every ten seconds: pictures a second through the loop. The ones with the box on are also
 * counted alone, because looking for a box and resting are slow on purpose and would hide how smooth
 * the box is. A stop, for a menu or another app, gets a line of its own: counted in, a minute in the photo list once
 * read as "0.5 a second".
 */
internal class PaceMeter {
    private var since = 0L
    private var frames = 0
    private var before = 0L
    private var boxBefore = false
    private var boxMs = 0L
    private var boxFrames = 0
    private var longest = 0L

    /** The line to log, when it is time for one. */
    fun frame(nowMs: Long, box: Boolean): String? {
        if (since != 0L && nowMs - before >= STOPPED_MS) {
            val stop = String.format(Locale.ROOT, "no looking for %.1f s", (nowMs - before) / 1000f)
            val line = if (frames == 0) stop else stop + "; " + line(before, " before")
            restart(nowMs, box)
            return line
        }
        if (since == 0L) {
            since = nowMs
        } else {
            frames++
            if (box && boxBefore) {
                val gap = nowMs - before
                boxMs += gap
                boxFrames++
                longest = maxOf(longest, gap)
            }
        }
        before = nowMs
        boxBefore = box
        if (nowMs - since < EVERY_MS) return null
        return line(nowMs, "").also { restart(nowMs, box) }
    }

    private fun line(until: Long, word: String): String {
        val all = String.format(Locale.ROOT, "%.1f a second", frames * 1000f / (until - since)) + word
        val withBox = if (boxMs < ENOUGH_MS) "" else
            String.format(Locale.ROOT, ", with the box %.1f over %.1f s, longest gap %d ms", boxFrames * 1000f / boxMs, boxMs / 1000f, longest)
        return all + withBox
    }

    private fun restart(nowMs: Long, box: Boolean) {
        since = nowMs
        before = nowMs
        boxBefore = box
        frames = 0
        boxMs = 0L
        boxFrames = 0
        longest = 0L
    }

    private companion object {
        const val EVERY_MS = 10_000L
        const val STOPPED_MS = 2_000L
        const val ENOUGH_MS = 500L
    }
}
