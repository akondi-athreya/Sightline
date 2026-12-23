package app.sightline.feature_library

/**
 * The arithmetic and the branching behind one grid thumbnail, with no Android type in it.
 *
 * WHY THIS IS A SEPARATE FILE AND NOT PART OF THE SCREEN. The two ways a thumbnail grid goes wrong
 * silently are both here: decoding the full-resolution master for a 137 dp cell (which is a memory
 * spike per cell, and a scroll that OOMs), and treating a missing thumbnail as an error instead of
 * as a normal state (which is either a crash or a blank cell the user reads as a lost photo).
 * Neither is a Compose question, so neither lives in a Compose file: `LibraryStateTest` and
 * `LibraryThumbnailPolicyTest` execute this code on a plain JVM.
 */

/**
 * How many thumbnails the grid decodes at the same time - i.e. the decode's target width in pixels
 * for one cell, from the width the grid was actually given.
 *
 * The cell's inner width is the available width minus the gutters and the content padding on both
 * edges. Guarded rather than trusting the caller: a zero or negative width (a first measure pass, a
 * future split-screen size of nothing) returns 1 pixel instead of dividing by zero, and a column
 * count below one is treated as one, because a grid with no columns cannot lay anything out.
 */
fun cellWidthPxOf(availableWidthPx: Int, columns: Int, gutterPx: Int): Int {
    val safeColumns = columns.coerceAtLeast(1)
    val safeGutter = gutterPx.coerceAtLeast(0)
    val inner = availableWidthPx - safeGutter * (safeColumns + 1)
    return (inner / safeColumns).coerceAtLeast(1)
}

/**
 * The long edge, in pixels, a thumbnail for a 3:4 cell of [cellWidthPx] needs.
 *
 * The cell is 3 wide by 4 tall, so the tall side is the long one: `width * 4 / 3`. Rounded up,
 * because a decode that lands a pixel short shows a sliver of background at the cell edge and
 * rounding up costs at most one pixel row.
 */
fun thumbnailLongEdgePx(cellWidthPx: Int): Int {
    val width = cellWidthPx.coerceAtLeast(1)
    return (width * CELL_HEIGHT_UNITS + CELL_WIDTH_UNITS - 1) / CELL_WIDTH_UNITS
}

/**
 * The subsampling factor to decode a [width] x [height] image with so its long edge is at most
 * [targetLongEdgePx].
 *
 * The rule is the smallest power of two that brings the long edge down to the target. `BitmapFactory`
 * honours only powers of two in practice, so this is the smallest decode that still fills the cell,
 * and it is never larger than the source: an image already smaller than the target is decoded at 1
 * and never upscaled. A bounds decode that failed reports negative dimensions, which returns 1 here
 * rather than driving a loop.
 *
 * This mirrors `app.sightline.feature_develop.sampleSizeFor` deliberately - same rule, same reason -
 * and is not shared with it because `:feature-develop` is a screen module and pulling a screen into
 * the library's dependency graph to reuse twelve lines would be the worse trade. If the two ever
 * need to agree on a *new* rule, that is the moment to lift it into `:core-ui`.
 */
fun thumbnailSampleSizeFor(width: Int, height: Int, targetLongEdgePx: Int): Int {
    if (width <= 0 || height <= 0) return 1
    val target = targetLongEdgePx.coerceAtLeast(1)
    val longEdge = if (width > height) width else height
    val ratio = longEdge.toDouble() / target.toDouble()
    var sample = 1
    while (sample.toLong() * 2L <= longEdge.toLong() && sample.toDouble() < ratio) {
        sample *= 2
    }
    return sample
}

/** Where a cell's image comes from. */
sealed class ThumbnailSource {

    /** A thumbnail file the store recorded and that is actually on disk. */
    data class File(val path: String) : ThumbnailSource()

    /** Nothing to decode: no thumbnail was recorded, or the recorded file is gone. */
    data object Placeholder : ThumbnailSource()
}

/**
 * Decides what a cell should try to draw.
 *
 * WHY THE FILE IS CHECKED AND NOT JUST THE PATH. `thumbnailPath` is a row from an index that can
 * outlive the file it names: a reclaim that removed the thumbnail but not the row, a restore that
 * brought the index back without the files, a user with a storage cleaner. "The row names a
 * thumbnail" and "there is a thumbnail" are different facts, and only the second one justifies a
 * decode attempt. Asking [exists] first turns the missing case into a placeholder without a failed
 * decode and without a log line per cell.
 *
 * [exists] is a parameter rather than a `File` call so this stays a pure function: the screen passes
 * `File::isFile` and the test passes a set.
 */
fun thumbnailSourceOf(thumbnailPath: String?, exists: (String) -> Boolean): ThumbnailSource {
    if (thumbnailPath.isNullOrBlank()) return ThumbnailSource.Placeholder
    return if (exists(thumbnailPath)) ThumbnailSource.File(thumbnailPath) else ThumbnailSource.Placeholder
}

/** The path to decode, or null when the cell should draw its placeholder. */
fun sourcePathOf(source: ThumbnailSource): String? = when (source) {
    ThumbnailSource.Placeholder -> null
    is ThumbnailSource.File -> source.path
}

/**
 * Runs [decode], turning a failure or a null result into "draw the placeholder".
 *
 * WHY A CATCH AND NOT A GUARD: a decode can fail in ways no caller can predict - a truncated JPEG,
 * a file removed between the existence check and the read, an `OutOfMemoryError` on a device with no
 * contiguous block left, a decoder that throws on an unsupported colour profile. None of them mean
 * the shot is lost; the shot is a row in the index and its master is untouched. So the failure is
 * reported to [onFailure] - which logs the class, so the failure is still visible in logcat - and the
 * cell draws a placeholder. A grid that crashes on one bad thumbnail hides every good one.
 */
fun <T : Any> decodeOrNull(decode: () -> T?, onFailure: (Throwable) -> Unit): T? =
    try {
        decode()
    } catch (failure: Throwable) {
        onFailure(failure)
        null
    }

/**
 * Caches [decoded] under [path] and returns it, or returns null when there was nothing to cache.
 *
 * Split out of the composable so the "cache it only if it decoded" decision is executed by a test
 * rather than only by a device: a null (placeholder) must never be cached, because a null entry is
 * indistinguishable from a miss and would be re-decoded on every recomposition.
 */
fun <T : Any> cacheAndReturn(path: String, decoded: T?, cache: ThumbnailCache<String, T>): T? {
    if (decoded == null) return null
    cache.put(path, decoded)
    return decoded
}

/** The cell's aspect ratio, width over height: 3:4, per the design system's photo frame. */
const val CELL_ASPECT_RATIO: Float = 3f / 4f

/** Numerator of the cell's shape. */
private const val CELL_WIDTH_UNITS = 3

/** Denominator of the cell's shape. */
private const val CELL_HEIGHT_UNITS = 4
