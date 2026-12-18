package app.sightline.render.export

/*
 * Tiling, as pure arithmetic.
 *
 * This file imports nothing - not `android.graphics`, not `android.opengl`, not even `java.util` - and
 * that is deliberate. Everything that can be wrong about a tiled export is wrong *here*: a one-pixel
 * gap between two columns, a column written twice, a last row padded to a full tile and pushed off the
 * end of the destination. Those bugs are invisible in a preview and appear in a printed photograph, so
 * the tiling is kept in a form that a JVM test can assert pixel by pixel with no GPU and no device.
 *
 * ## The two rectangles, and why there are two
 *
 * Every tile carries a [Tile.sourceRect] and a [Tile.outputRect], and they are not the same rectangle.
 *
 * - [Tile.outputRect] is the tile's *share* of the destination. The output rects of all tiles
 *   partition the image exactly: no gaps, no overlaps. This is the rectangle the sink writes.
 * - [Tile.sourceRect] is the region *rendered* for that tile. It is the output rect grown by
 *   `overlap` pixels on every side that is not an image border, clamped to the image.
 *
 * ## Why `overlap` exists at all
 *
 * A halation or glow pass blurs. A blur samples its neighbours, so at the first column of a tile the
 * kernel reaches for pixels that belong to the tile to its left. If the tile were rendered with
 * nothing but its own pixels, that read would clamp to the tile's own edge (the graph's textures are
 * CLAMP_TO_EDGE, see `RenderTarget`) and the blur would fall off abruptly there. Stack two such tiles
 * and the discontinuity lands on every tile boundary: a grid of faint lines across the photo, most
 * visible in a bright highlight near a seam - exactly where halation is doing its work.
 *
 * So each tile renders a band of real neighbouring pixels it will throw away. The inner
 * [Tile.cropInTile] region of the rendered tile is what gets written; it was computed with real
 * context around it, so its blur matches its neighbours' and the seams disappear.
 *
 * `overlap` must therefore be at least the radius of the widest kernel in the graph - the blur's
 * pixel radius, not its sigma. Too small is a seam; larger is wasted GPU work, nothing more. Zero is
 * legal and correct for a graph with no blur pass, and it is what the tests use when they want to
 * check the arithmetic of the grid rather than the padding.
 *
 * ## The cost of overlap, stated plainly
 *
 * Overlap is paid twice per tile (left and right, top and bottom), and the tile that is rendered is
 * the *source* rect, not the output rect. Since no rendered tile may exceed `maxTextureSize`, the
 * usable core size is `maxTextureSize - 2 * overlap`, not `maxTextureSize`. That is a real cost - at
 * 4096 with an overlap of 64 the core is 3968 - and it is accepted because a uniform grid is far
 * easier to reason about and to test than a grid whose edge tiles are a different size from the rest.
 *
 * ## Coordinates
 *
 * All coordinates are top-down image pixels: y = 0 is the top row of the photograph, which is the
 * orientation of a `Bitmap`, of EXIF, and of what the user sees. GL is bottom-up in two places (the
 * texture upload's v axis and `glReadPixels`), and both flips are handled at the boundary in
 * [TiledExporter] rather than here - see [TilePlan.uvFor], which is the one place this file
 * acknowledges the other convention.
 */

/**
 * A rectangle in integer image pixels.
 *
 * Mutable state is deliberately absent: a tile rect is compared, printed and asserted in tests, and a
 * data class gives that for free.
 */
data class TileRect(
    val x: Int,
    val y: Int,
    val width: Int,
    val height: Int
) {

    /** One past the last covered column, exclusive. */
    val right: Int
        get() = x + width

    /** One past the last covered row, exclusive. */
    val bottom: Int
        get() = y + height

    /** Pixel count as a [Long]: a 50 MP rect overflows nothing, but a 4 GB bitmap's rect would. */
    val area: Long
        get() = width.toLong() * height.toLong()

    /** True when the rect covers no pixels. */
    val isEmpty: Boolean
        get() = width <= 0 || height <= 0

    /** True when [px], [py] lies inside this rect. Used by the coverage tests. */
    fun contains(px: Int, py: Int): Boolean = px >= x && px < right && py >= y && py < bottom
}

/**
 * A rectangle in normalised texture coordinates, v measured **downwards from the top** of the image.
 *
 * Returned as plain floats rather than as anything GL-shaped so that [TilePlan] stays pure; the GL
 * side turns these into the sampler's matrix. `v = 0` at the top is the image convention, and the
 * source texture is uploaded from a top-down `Bitmap`, so the flip to GL's bottom-left origin happens
 * once, in [TiledExporter]'s upload, and is asserted there - not silently here.
 */
data class UvRect(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float
)

/**
 * One tile: what to render ([sourceRect]) and where its good pixels go ([outputRect]).
 *
 * [cropInTile] is derived rather than stored. Storing it would let a caller construct a tile whose
 * crop disagrees with its two rects, and the only symptom of that would be a photo shifted by a few
 * pixels per tile - which looks like a lens defect, not a bug.
 */
data class Tile(
    /** Column index, 0-based, left to right. */
    val column: Int,

    /** Row index, 0-based, top to bottom. */
    val row: Int,

    /** The region rendered for this tile: [outputRect] grown by the overlap, clamped to the image. */
    val sourceRect: TileRect,

    /** This tile's exclusive share of the destination. The output rects partition the image. */
    val outputRect: TileRect
) {

    /**
     * The part of the rendered tile that is kept, in tile-local pixels with (0, 0) at the rendered
     * tile's top-left corner.
     *
     * The band outside this rect exists only to feed the blur kernel, and is discarded. Its size is
     * [sourceRect] minus [outputRect] on each side, which is the overlap - smaller at image borders,
     * where there is nothing to sample beyond the edge anyway.
     */
    val cropInTile: TileRect
        get() = TileRect(
            x = outputRect.x - sourceRect.x,
            y = outputRect.y - sourceRect.y,
            width = outputRect.width,
            height = outputRect.height
        )

    /** True when this tile renders pixels it will not keep, i.e. it is not at a corner of the image. */
    val isPadded: Boolean
        get() = sourceRect.width > outputRect.width || sourceRect.height > outputRect.height
}

/**
 * The ordered tile list for one export, plus the parameters it was built from.
 *
 * Instances come from [create], never from the constructor: the constructor's invariants (a grid whose
 * output rects partition the image) are guaranteed by construction, so there is nothing to validate
 * afterwards and no way to build a plan that does not cover.
 *
 * Tiles are ordered row-major, left to right then top to bottom. Order matters to the sinks: a
 * streaming encoder writes scanlines in order, so a tile order that jumped around the image would
 * force the sink to buffer the whole frame instead of one band.
 *
 * [create] returns an *empty* plan rather than throwing for nonsensical input. That is a deliberate
 * API choice: the exporter has to survive a device reporting a nonsense `GL_MAX_TEXTURE_SIZE` (it
 * happens), and an exception thrown from a planner called deep inside a GL thread with a context
 * current is the worst possible place to unwind from. The caller checks [isEmpty] and reports a
 * failure it can show the user.
 */
class TilePlan private constructor(

    /** Full image width in pixels, as given to [create]. */
    val imageWidth: Int,

    /** Full image height in pixels, as given to [create]. */
    val imageHeight: Int,

    /** The largest dimension a rendered tile may have, as given to [create]. */
    val maxTextureSize: Int,

    /** The overlap actually used, in pixels. Zero at the borders where there is nothing to overlap. */
    val overlap: Int,

    /** Number of tile columns. Zero for an empty plan. */
    val columns: Int,

    /** Number of tile rows. Zero for an empty plan. */
    val rows: Int,

    /** Every tile, row-major. Empty when the input was rejected - see [isEmpty]. */
    val tiles: List<Tile>
) {

    /** How many tiles this plan renders. Zero for an empty plan. */
    fun tileCount(): Int = tiles.size

    /**
     * True when the input was rejected (or the image was empty) and there is nothing to render.
     *
     * The exporter must check this before touching the GPU: an empty plan means "no valid tiling
     * exists for this image and this texture limit", which is a reportable failure, not a no-op.
     */
    val isEmpty: Boolean
        get() = tiles.isEmpty()

    /** The widest rendered tile, which is the width the largest render target must be allocated for. */
    val maxTileWidth: Int
        get() = tiles.maxOfOrNull { it.sourceRect.width } ?: 0

    /** The tallest rendered tile. */
    val maxTileHeight: Int
        get() = tiles.maxOfOrNull { it.sourceRect.height } ?: 0

    /**
     * The normalised source rectangle for [tile], for the shader that maps the tile to the image.
     *
     * A pass that blurs in *image* pixels (grain scaled to the photo, a halation radius in mm of
     * print) needs to know where in the image this tile sits; a pass that only works in tile-local
     * pixels does not. Both need the UV window, so it is computed in one place, here.
     */
    fun uvFor(tile: Tile): UvRect {
        if (imageWidth <= 0 || imageHeight <= 0) {
            return UvRect(0f, 0f, 0f, 0f)
        }
        val w = imageWidth.toFloat()
        val h = imageHeight.toFloat()
        return UvRect(
            left = tile.sourceRect.x / w,
            top = tile.sourceRect.y / h,
            right = tile.sourceRect.right / w,
            bottom = tile.sourceRect.bottom / h
        )
    }

    /**
     * One line describing the grid, for error messages and debug dumps.
     *
     * Not a `println`: this module never writes to stdout, and a string is useful in a `Failure`
     * reason where the user (or the log the user sends in) can see "6x5 tiles of 1024 at overlap 32".
     */
    fun summary(): String =
        if (isEmpty) {
            "no plan for ${imageWidth}x$imageHeight at maxTextureSize=$maxTextureSize overlap=$overlap"
        } else {
            "${imageWidth}x$imageHeight in ${columns}x$rows = ${tileCount()} tiles, " +
                "largest ${maxTileWidth}x$maxTileHeight, overlap $overlap"
        }

    override fun toString(): String = "TilePlan(${summary()})"

    companion object {

        /**
         * Default overlap in pixels.
         *
         * Sized for this graph's widest kernel: halation's separable blur runs at roughly a 12 px
         * radius at 1:1 resolution, and glow adds a wider, weaker one. 32 leaves margin for both plus
         * the bilinear tap either side of a sample. It is a constant rather than something derived
         * from the pass list because the plan must be computable before any pass exists - the export
         * screen sizes its estimate and its progress bar from it.
         */
        const val DEFAULT_OVERLAP: Int = 32

        /**
         * Builds the tile grid, or an empty plan when the input cannot be tiled.
         *
         * Rejected inputs, all returning [isEmpty] == true rather than throwing:
         * - `imageWidth < 1` or `imageHeight < 1` - an empty image has no pixels to place;
         * - `maxTextureSize <= 0` - a device that reported nonsense, or a caller that forgot to probe;
         * - `overlap < 0` - a caller computed a negative radius, and a plan that silently clamps it to
         *   zero would export a seamed photo instead of reporting the bug;
         * - `overlap * 2 >= maxTextureSize` - the overlap alone fills a texture, so no core survives.
         *
         * The core cell size is `maxTextureSize - 2 * overlap` for the reason in the file header: the
         * rendered tile is the source rect, so the source rect is what has to fit.
         */
        fun create(
            imageWidth: Int,
            imageHeight: Int,
            maxTextureSize: Int,
            overlap: Int = DEFAULT_OVERLAP
        ): TilePlan {
            if (imageWidth < 1 || imageHeight < 1 || maxTextureSize <= 0 || overlap < 0) {
                return empty(imageWidth, imageHeight, maxTextureSize, overlap)
            }
            val core = maxTextureSize - 2 * overlap
            if (core < 1) {
                return empty(imageWidth, imageHeight, maxTextureSize, overlap)
            }

            val columnStarts = starts(imageWidth, core)
            val rowStarts = starts(imageHeight, core)

            val tiles = ArrayList<Tile>(columnStarts.size * rowStarts.size)
            for (rowIndex in rowStarts.indices) {
                val cellY = rowStarts[rowIndex]
                val cellHeight = minOf(core, imageHeight - cellY)
                for (columnIndex in columnStarts.indices) {
                    val cellX = columnStarts[columnIndex]
                    val cellWidth = minOf(core, imageWidth - cellX)

                    // The output rect is the cell, untouched: the cells partition the image by
                    // construction, which is what makes "every pixel exactly once" true.
                    val outputRect = TileRect(cellX, cellY, cellWidth, cellHeight)

                    // The source rect is the cell grown by the overlap and clipped to the image. At a
                    // border the clip removes the growth, so a corner tile renders exactly its cell.
                    val sourceLeft = (cellX - overlap).coerceAtLeast(0)
                    val sourceTop = (cellY - overlap).coerceAtLeast(0)
                    val sourceRight = (cellX + cellWidth + overlap).coerceAtMost(imageWidth)
                    val sourceBottom = (cellY + cellHeight + overlap).coerceAtMost(imageHeight)
                    val sourceRect = TileRect(
                        sourceLeft,
                        sourceTop,
                        sourceRight - sourceLeft,
                        sourceBottom - sourceTop
                    )

                    tiles.add(Tile(columnIndex, rowIndex, sourceRect, outputRect))
                }
            }

            return TilePlan(
                imageWidth = imageWidth,
                imageHeight = imageHeight,
                maxTextureSize = maxTextureSize,
                overlap = overlap,
                columns = columnStarts.size,
                rows = rowStarts.size,
                tiles = tiles
            )
        }

        /**
         * Cell origins along one axis: 0, core, 2 * core, ... up to (but not including) [length].
         *
         * The last cell is clipped by the caller (`minOf(core, length - start)`), never padded. A
         * 100 px remainder becomes a 100 px tile: rendering 4096 px to keep 100 costs 40x the work and,
         * worse, produces a tile whose pixels past the edge have no destination - the classic way to
         * get a smeared strip down the right of an exported photo.
         */
        private fun starts(length: Int, core: Int): IntArray {
            val count = (length + core - 1) / core
            val result = IntArray(count)
            for (index in 0 until count) {
                result[index] = index * core
            }
            return result
        }

        private fun empty(
            imageWidth: Int,
            imageHeight: Int,
            maxTextureSize: Int,
            overlap: Int
        ): TilePlan = TilePlan(
            imageWidth = imageWidth,
            imageHeight = imageHeight,
            maxTextureSize = maxTextureSize,
            overlap = overlap,
            columns = 0,
            rows = 0,
            tiles = emptyList()
        )
    }
}
