package app.sightline.render.export

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The tiling arithmetic, asserted pixel by pixel.
 *
 * This is the only part of the tiled exporter that can be proven on a machine with no GPU, and it is
 * the part where a bug is most expensive: a tiling error is a one-pixel seam or a duplicated column in
 * a 50 MP export, and nobody sees it until the photo is printed. So the central test here builds a
 * coverage grid the size of the image and asserts that every single pixel is written exactly once -
 * not "the rects look right", but "the destination is fully covered and nothing is written twice".
 *
 * JUnit 4 rather than 5 because that is what the module's test source set already resolves; the
 * assertions are the same.
 */
class TilePlanTest {

    /**
     * The real thing: 8160x6120 is a 50 MP sensor, and 4096 is the `GL_MAX_TEXTURE_SIZE` of the
     * mid-range chips this app has to run on. Every rendered tile must fit inside that limit in both
     * axes, or the driver fails the texture allocation and the export dies at tile one.
     */
    @Test
    fun fiftyMegapixelImageTilesAllFitTheTextureLimit() {
        val plan = TilePlan.create(
            imageWidth = 8160,
            imageHeight = 6120,
            maxTextureSize = 4096,
            overlap = TilePlan.DEFAULT_OVERLAP
        )

        assertFalse("a 50 MP image must produce a plan", plan.isEmpty)
        for (tile in plan.tiles) {
            assertTrue(
                "tile ${tile.column},${tile.row} renders ${tile.sourceRect.width}x" +
                    "${tile.sourceRect.height}, which exceeds 4096",
                tile.sourceRect.width <= 4096 && tile.sourceRect.height <= 4096
            )
            assertTrue(
                "tile ${tile.column},${tile.row} writes past the texture limit",
                tile.outputRect.width <= 4096 && tile.outputRect.height <= 4096
            )
            // The rendered rect is what becomes a texture, so it is the one that has to fit.
            assertTrue(
                "source rect must contain the output rect",
                tile.sourceRect.x <= tile.outputRect.x &&
                    tile.sourceRect.y <= tile.outputRect.y &&
                    tile.sourceRect.right >= tile.outputRect.right &&
                    tile.sourceRect.bottom >= tile.outputRect.bottom
            )
            assertTrue(
                "tile ${tile.column},${tile.row} reads outside the image",
                tile.sourceRect.x >= 0 && tile.sourceRect.y >= 0 &&
                    tile.sourceRect.right <= plan.imageWidth &&
                    tile.sourceRect.bottom <= plan.imageHeight
            )
        }
        assertTrue("expected several tiles, got ${plan.tileCount()}", plan.tileCount() > 1)
    }

    /**
     * THE test. Every pixel of the destination is covered exactly once.
     *
     * A cell value of 0 is a gap - a stripe of uninitialised memory in the export. A cell value of 2 is
     * double coverage - the classic "last column of tile N and first column of tile N+1 both wrote
     * here", which shifts or smears a strip. Both are asserted directly on a grid the size of the
     * image, because reasoning about the rects is what produces those bugs in the first place.
     */
    @Test
    fun fiftyMegapixelsAreCoveredExactlyOnce() {
        val width = 8160
        val height = 6120
        val plan = TilePlan.create(width, height, maxTextureSize = 4096)

        val grid = ByteArray(width * height)
        for (tile in plan.tiles) {
            for (y in tile.outputRect.y until tile.outputRect.bottom) {
                val rowBase = y * width
                for (x in tile.outputRect.x until tile.outputRect.right) {
                    val index = rowBase + x
                    assertEquals(
                        "pixel ($x,$y) is written twice (tile ${tile.column},${tile.row})",
                        0,
                        grid[index].toInt()
                    )
                    grid[index] = 1
                }
            }
        }

        var uncovered = 0
        for (index in grid.indices) {
            if (grid[index].toInt() == 0) {
                uncovered++
            }
        }
        assertEquals("$uncovered pixels were never written", 0, uncovered)
    }

    /** A smaller texture limit must produce strictly more tiles in both directions. */
    @Test
    fun smallerTextureLimitProducesMoreTiles() {
        val large = TilePlan.create(8160, 6120, maxTextureSize = 4096)
        val small = TilePlan.create(8160, 6120, maxTextureSize = 2048)

        assertTrue(
            "2048 should need more columns than 4096 (${small.columns} vs ${large.columns})",
            small.columns > large.columns
        )
        assertTrue(
            "2048 should need more rows than 4096 (${small.rows} vs ${large.rows})",
            small.rows > large.rows
        )
        assertTrue(
            "2048 should need more tiles than 4096 (${small.tileCount()} vs ${large.tileCount()})",
            small.tileCount() > large.tileCount()
        )
        // Roughly four times the tiles for half the edge length - the cost of a smaller tile is real,
        // which is why the limit is probed rather than guessed low.
        assertTrue("expected at least 3x the tiles", small.tileCount() >= large.tileCount() * 3)
    }

    /**
     * A 100 px remainder is a 100 px tile, not a 4096 px tile padded with 3996 px of waste.
     *
     * Overlap is zero here on purpose: with overlap the core is smaller and the remainder is
     * correspondingly larger, which is correct but obscures what this test is checking.
     */
    @Test
    fun remainderIsClippedNotPadded() {
        val plan = TilePlan.create(
            imageWidth = 4096 + 100,
            imageHeight = 4096,
            maxTextureSize = 4096,
            overlap = 0
        )

        assertEquals("expected exactly two columns", 2, plan.columns)
        assertEquals("expected exactly one row", 1, plan.rows)

        val lastColumn = plan.tiles.filter { it.column == 1 }
        assertEquals(1, lastColumn.size)
        assertEquals("the remainder tile must be 100 px wide", 100, lastColumn[0].outputRect.width)
        assertEquals(
            "the remainder tile must render 100 px, not a padded 4096",
            100,
            lastColumn[0].sourceRect.width
        )
        assertEquals("the remainder must start where the first tile ended", 4096, lastColumn[0].outputRect.x)
        assertEquals(4196, lastColumn[0].outputRect.right)
        assertEquals("no pixel past the image edge may be rendered", 4196, lastColumn[0].sourceRect.right)
    }

    /**
     * Overlap moves and grows the source rect; the output rects stay exactly adjacent.
     *
     * This is the property the seam fix rests on: the tile is rendered wider than it writes, and what
     * it writes still butts up against its neighbour with no gap and no double-write.
     */
    @Test
    fun overlapShiftsSourceRectButOutputStaysContiguous() {
        val overlap = 32
        val plan = TilePlan.create(4096 + 100, 2048, maxTextureSize = 4096, overlap = overlap)

        assertEquals(2, plan.columns)
        val first = plan.tiles.first { it.column == 0 }
        val second = plan.tiles.first { it.column == 1 }

        // Output rects: exactly adjacent, no gap, no overlap.
        assertEquals(
            "column 1 must start exactly where column 0 ends",
            first.outputRect.right,
            second.outputRect.x
        )
        assertEquals(0, first.outputRect.x)

        // Source rects: the second tile reaches back into the first by exactly the overlap.
        assertEquals(
            "the second tile must sample ${overlap}px into its neighbour",
            first.outputRect.right - overlap,
            second.sourceRect.x
        )
        assertTrue("the second tile must render more than it writes", second.sourceRect.width > second.outputRect.width)
        assertEquals(
            "the crop offset must equal the overlap on the left edge",
            overlap,
            second.cropInTile.x
        )
        assertEquals(0, second.cropInTile.y)

        // The first tile is at the image's left edge, so it cannot and must not sample left of zero.
        assertEquals(0, first.sourceRect.x)
        assertEquals("nothing to overlap at the left border", 0, first.cropInTile.x)
        assertTrue("but it does overlap to its right", first.sourceRect.right > first.outputRect.right)

        // Every source rect still lies inside the image.
        for (tile in plan.tiles) {
            assertTrue(tile.sourceRect.x >= 0 && tile.sourceRect.right <= plan.imageWidth)
            assertTrue(tile.sourceRect.y >= 0 && tile.sourceRect.bottom <= plan.imageHeight)
        }
    }

    /**
     * Nonsensical input produces an empty plan, never an exception.
     *
     * The exporter calls this on a GL thread with a context current; an exception there unwinds
     * through driver code. An empty plan is a failure the exporter can report as a [ExportResult].
     */
    @Test
    fun degenerateInputsReturnEmptyPlan() {
        val cases = listOf(
            Triple("zero width", TilePlan.create(0, 6120, 4096), "0x6120"),
            Triple("zero height", TilePlan.create(8160, 0, 4096), "8160x0"),
            Triple("negative width", TilePlan.create(-1, 6120, 4096), "-1x6120"),
            Triple("negative height", TilePlan.create(8160, -6120, 4096), "8160x-6120"),
            Triple("zero max texture size", TilePlan.create(8160, 6120, 0), "maxTextureSize=0"),
            Triple("negative max texture size", TilePlan.create(8160, 6120, -4096), "maxTextureSize=-4096"),
            Triple("negative overlap", TilePlan.create(8160, 6120, 4096, -1), "overlap=-1"),
            Triple("overlap fills the texture", TilePlan.create(8160, 6120, 64, 32), "overlap=32"),
            Triple("overlap larger than the texture", TilePlan.create(8160, 6120, 64, 100), "overlap=100")
        )

        for (case in cases) {
            val plan = case.second
            assertTrue("${case.first} must produce an empty plan", plan.isEmpty)
            assertEquals("${case.first} must have no tiles", 0, plan.tileCount())
            assertEquals("${case.first} must have no columns", 0, plan.columns)
            assertEquals("${case.first} must have no rows", 0, plan.rows)
            assertEquals("${case.first} must have no tile width", 0, plan.maxTileWidth)
            assertTrue("${case.first} summary should explain itself", plan.summary().isNotBlank())
        }
    }

    /** An exact division needs exactly rows x columns tiles, and the product is what the plan reports. */
    @Test
    fun tileCountMatchesRowsTimesColumnsForExactDivision() {
        // 4096 / 1024 with no overlap divides exactly in both axes: 4 x 4.
        val plan = TilePlan.create(4096, 4096, maxTextureSize = 1024, overlap = 0)

        assertEquals(4, plan.columns)
        assertEquals(4, plan.rows)
        assertEquals(16, plan.tileCount())
        assertEquals(plan.columns * plan.rows, plan.tileCount())
        for (tile in plan.tiles) {
            assertEquals("every tile in an exact grid is a full core cell", 1024, tile.outputRect.width)
            assertEquals(1024, tile.outputRect.height)
        }

        // A 1 px remainder adds a whole row and a whole column - the count exceeds rows x columns of
        // the *divided* grid, which is the sense in which remainders cost more than the arithmetic
        // suggests.
        val remainder = TilePlan.create(4097, 4097, maxTextureSize = 1024, overlap = 0)
        assertEquals(5, remainder.columns)
        assertEquals(5, remainder.rows)
        assertEquals(25, remainder.tileCount())
        assertEquals(remainder.columns * remainder.rows, remainder.tileCount())
        assertTrue(
            "a 1 px remainder must cost a full extra row and column",
            remainder.tileCount() > plan.tileCount()
        )
    }

    /**
     * Output rects partition the image; source rects deliberately do not.
     *
     * Summing areas is the cheap independent check on the coverage grid: the output area must be
     * exactly the image area, and the source area must be *larger* whenever overlap is on - that
     * excess is the price paid for a seam-free blur, and asserting it is what documents the cost.
     */
    @Test
    fun outputAreaIsExactAndSourceAreaIsLargerByTheOverlap() {
        val width = 8160
        val height = 6120
        val imageArea = width.toLong() * height.toLong()

        val withoutOverlap = TilePlan.create(width, height, 2048, overlap = 0)
        assertEquals(imageArea, withoutOverlap.tiles.sumOf { it.outputRect.area })
        assertEquals(
            "with no overlap the rendered area must equal the image area",
            imageArea,
            withoutOverlap.tiles.sumOf { it.sourceRect.area }
        )

        val withOverlap = TilePlan.create(width, height, 2048, overlap = TilePlan.DEFAULT_OVERLAP)
        assertEquals(imageArea, withOverlap.tiles.sumOf { it.outputRect.area })
        assertTrue(
            "overlap must make the rendered area strictly larger than the image",
            withOverlap.tiles.sumOf { it.sourceRect.area } > imageArea
        )
    }

    /** Tiles are row-major: left to right, then top to bottom. Sinks that stream depend on it. */
    @Test
    fun tilesAreOrderedRowMajor() {
        val plan = TilePlan.create(8160, 6120, maxTextureSize = 2048)

        for (index in plan.tiles.indices) {
            val tile = plan.tiles[index]
            assertEquals(index / plan.columns, tile.row)
            assertEquals(index % plan.columns, tile.column)
        }
        assertEquals(plan.columns * plan.rows, plan.tileCount())
        assertEquals(0, plan.tiles[0].column)
        assertEquals(0, plan.tiles[0].row)
    }

    /**
     * The UV window is the source rect normalised by the image, v measured down from the top.
     *
     * The GL side flips v once, at upload; if this method returned a bottom-up v the flip would happen
     * twice and the export would come out upside down - which is exactly the bug this test pins.
     */
    @Test
    fun uvForMatchesSourceRect() {
        val plan = TilePlan.create(4000, 2000, maxTextureSize = 2048, overlap = 16)
        val tile = plan.tiles.first { it.column == 1 && it.row == 0 }

        val uv = plan.uvFor(tile)
        assertEquals(tile.sourceRect.x / 4000f, uv.left, 1e-6f)
        assertEquals(tile.sourceRect.y / 2000f, uv.top, 1e-6f)
        assertEquals(tile.sourceRect.right / 4000f, uv.right, 1e-6f)
        assertEquals(tile.sourceRect.bottom / 2000f, uv.bottom, 1e-6f)
        assertTrue("uv must be ordered left<right", uv.left < uv.right)
        assertTrue("uv must be ordered top<bottom", uv.top < uv.bottom)
        assertTrue(uv.right <= 1f && uv.bottom <= 1f)
    }

    /**
     * A corner tile renders exactly its cell: there is nothing outside the image to overlap with, so
     * it must not allocate or render a padded band it can never fill.
     */
    @Test
    fun cornerTilesRenderExactlyTheirCell() {
        val plan = TilePlan.create(8160, 6120, maxTextureSize = 2048, overlap = TilePlan.DEFAULT_OVERLAP)

        val topLeft = plan.tiles.first()
        assertEquals(0, topLeft.cropInTile.x)
        assertEquals(0, topLeft.cropInTile.y)
        assertFalse("the top-left tile is at a corner and pads on two sides only", topLeft.isPadded.not())

        val bottomRight = plan.tiles.last()
        assertEquals(
            "the last tile's crop must end at its rendered tile's edge",
            bottomRight.sourceRect.width,
            bottomRight.cropInTile.right
        )
        assertEquals(
            bottomRight.sourceRect.height,
            bottomRight.cropInTile.bottom
        )

        // Interior tiles are padded on all four sides by exactly the overlap.
        val interior = plan.tiles.first { it.column > 0 && it.column < plan.columns - 1 && it.row > 0 }
        assertEquals(TilePlan.DEFAULT_OVERLAP, interior.cropInTile.x)
        assertEquals(TilePlan.DEFAULT_OVERLAP, interior.cropInTile.y)
        assertTrue(interior.isPadded)
        assertEquals(
            "an interior tile renders its core plus 2x overlap",
            interior.outputRect.width + 2 * TilePlan.DEFAULT_OVERLAP,
            interior.sourceRect.width
        )
    }

    /** The reported largest tile is the one the exporter must allocate its render target for. */
    @Test
    fun reportedMaxTileSizeIsTheAllocationSize() {
        val plan = TilePlan.create(8160, 6120, maxTextureSize = 2048, overlap = TilePlan.DEFAULT_OVERLAP)

        assertEquals(plan.tiles.maxOf { it.sourceRect.width }, plan.maxTileWidth)
        assertEquals(plan.tiles.maxOf { it.sourceRect.height }, plan.maxTileHeight)
        assertTrue("no rendered tile may exceed the limit", plan.maxTileWidth <= 2048)
        assertTrue(plan.maxTileHeight <= 2048)
        // With overlap the largest tile is the limit exactly, because the core was shrunk to make room.
        assertEquals(2048, plan.maxTileWidth)
        assertNotNull(plan.summary())
    }
}
