package app.sightline.render.lut

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

import kotlin.math.abs

class LutInterpolatorTest {

    /** A LUT that maps every node to its own lattice position, so sampling must be the identity. */
    private fun identityLut(size: Int): CubeLut {
        val data = FloatArray(size * size * size * 3)
        val scale = (size - 1).toFloat()
        for (b in 0 until size) {
            for (g in 0 until size) {
                for (r in 0 until size) {
                    val index = ((b * size + g) * size + r) * 3
                    data[index] = r / scale
                    data[index + 1] = g / scale
                    data[index + 2] = b / scale
                }
            }
        }
        return CubeLut("identity", size, data)
    }

    /** A LUT that swaps red and blue, which no amount of interpolation can fake. */
    private fun swappedChannelsLut(): CubeLut {
        val size = 2
        val data = FloatArray(size * size * size * 3)
        for (b in 0 until size) {
            for (g in 0 until size) {
                for (r in 0 until size) {
                    val index = ((b * size + g) * size + r) * 3
                    data[index] = b.toFloat()
                    data[index + 1] = g.toFloat()
                    data[index + 2] = r.toFloat()
                }
            }
        }
        return CubeLut("swap", size, data)
    }

    /**
     * A deliberately non-separable 2x2x2 LUT.
     *
     * A LUT whose channels each depend on a single axis is reproduced identically by tetrahedral and
     * trilinear interpolation, so only a channel-mixing table can show the two apart.
     */
    private fun channelMixingLut(): CubeLut {
        val data = floatArrayOf(
            0.0f, 0.0f, 0.0f, // node (0,0,0)
            0.2f, 0.1f, 0.0f, // node (1,0,0)
            0.1f, 0.3f, 0.1f, // node (0,1,0)
            0.8f, 0.7f, 0.2f, // node (1,1,0)
            0.0f, 0.1f, 0.4f, // node (0,0,1)
            0.3f, 0.5f, 0.9f, // node (1,0,1)
            0.2f, 0.6f, 0.8f, // node (0,1,1)
            1.0f, 1.0f, 1.0f // node (1,1,1)
        )
        return CubeLut("mixing", 2, data)
    }

    @Test
    fun identityLutReproducesTheInputColour() {
        for (size in intArrayOf(2, 3, 4, 17)) {
            val lut = identityLut(size)
            val samples = arrayOf(
                floatArrayOf(0.0f, 0.0f, 0.0f),
                floatArrayOf(1.0f, 1.0f, 1.0f),
                floatArrayOf(0.5f, 0.5f, 0.5f),
                floatArrayOf(0.123f, 0.456f, 0.789f),
                floatArrayOf(0.9f, 0.1f, 0.55f),
                floatArrayOf(0.333f, 0.667f, 0.2f)
            )
            for (sample in samples) {
                val result = LutInterpolator.sampleTetrahedral(lut, sample[0], sample[1], sample[2])
                assertArrayEquals("size $size at (${sample[0]}, ${sample[1]}, ${sample[2]})",
                    sample, result, 1e-5f)
            }
        }
    }

    @Test
    fun latticePointsReturnTheirOwnNodeExactly() {
        val size = 5
        val lut = identityLut(size)
        val scale = (size - 1).toFloat()
        for (b in 0 until size) {
            for (g in 0 until size) {
                for (r in 0 until size) {
                    val result = LutInterpolator.sampleTetrahedral(
                        lut, r / scale, g / scale, b / scale
                    )
                    assertEquals(r / scale, result[0], 1e-6f)
                    assertEquals(g / scale, result[1], 1e-6f)
                    assertEquals(b / scale, result[2], 1e-6f)
                }
            }
        }
    }

    @Test
    fun swappedChannelsLutReturnsSwappedValues() {
        val lut = swappedChannelsLut()

        assertArrayEquals(
            floatArrayOf(0.75f, 0.5f, 0.25f),
            LutInterpolator.sampleTetrahedral(lut, 0.25f, 0.5f, 0.75f),
            1e-6f
        )
        assertArrayEquals(
            floatArrayOf(1f, 1f, 0f),
            LutInterpolator.sampleTetrahedral(lut, 0f, 1f, 1f),
            1e-6f
        )
    }

    @Test
    fun inputsOutsideTheDomainAreClamped() {
        val lut = swappedChannelsLut()

        // Below the domain: clamps to the (0, 0.5, 1) node, which the swap maps to (1, 0.5, 0).
        assertArrayEquals(
            floatArrayOf(1f, 0.5f, 0f),
            LutInterpolator.sampleTetrahedral(lut, -5f, 0.5f, 2f),
            1e-6f
        )
        // Above the domain: clamps to the (1, 0.5, 0) node, which the swap maps to (0, 0.5, 1).
        assertArrayEquals(
            floatArrayOf(0f, 0.5f, 1f),
            LutInterpolator.sampleTetrahedral(lut, 5f, 0.5f, -2f),
            1e-6f
        )
    }

    @Test
    fun customDomainIsMappedToTheFullLattice() {
        val identity = identityLut(2)
        val lut = CubeLut(
            "domain",
            2,
            identity.data,
            floatArrayOf(-1f, -1f, -1f),
            floatArrayOf(1f, 1f, 1f)
        )

        assertArrayEquals(
            floatArrayOf(0f, 0f, 0f),
            LutInterpolator.sampleTetrahedral(lut, -1f, -1f, -1f),
            1e-6f
        )
        assertArrayEquals(
            floatArrayOf(0.5f, 0.5f, 0.5f),
            LutInterpolator.sampleTetrahedral(lut, 0f, 0f, 0f),
            1e-6f
        )
        assertArrayEquals(
            floatArrayOf(1f, 1f, 1f),
            LutInterpolator.sampleTetrahedral(lut, 1f, 1f, 1f),
            1e-6f
        )
        // Outside the widened domain still clamps.
        assertArrayEquals(
            floatArrayOf(0f, 0f, 0f),
            LutInterpolator.sampleTetrahedral(lut, -2f, -2f, -2f),
            1e-6f
        )
    }

    @Test
    fun tetrahedralAtTheCellCentreFollowsTheDiagonal() {
        val lut = channelMixingLut()

        // The centre of a cell lies on the cube diagonal, so tetrahedral interpolation returns the
        // midpoint of the two diagonal corners. Trilinear would average all eight corners instead.
        val result = LutInterpolator.sampleTetrahedral(lut, 0.5f, 0.5f, 0.5f)

        assertArrayEquals(floatArrayOf(0.5f, 0.5f, 0.5f), result, 1e-6f)
    }

    @Test
    fun tetrahedralDiffersFromTrilinearOnANonLinearLut() {
        val lut = channelMixingLut()
        val samples = arrayOf(
            floatArrayOf(0.5f, 0.5f, 0.5f),
            floatArrayOf(0.3f, 0.6f, 0.2f),
            floatArrayOf(0.7f, 0.2f, 0.5f)
        )

        var largestDifference = 0f
        for (sample in samples) {
            val tetrahedral = LutInterpolator.sampleTetrahedral(lut, sample[0], sample[1], sample[2])
            val trilinear = LutInterpolator.sampleTrilinear(lut, sample[0], sample[1], sample[2])
            for (channel in 0..2) {
                val difference = abs(tetrahedral[channel] - trilinear[channel])
                if (difference > largestDifference) {
                    largestDifference = difference
                }
            }
        }

        // If the tetrahedral path were aliased to the trilinear one this would be zero.
        assertTrue(
            "tetrahedral and trilinear agreed everywhere, largest difference $largestDifference",
            largestDifference > 1e-4f
        )
    }

    @Test
    fun trilinearReferenceMatchesHandComputedValue() {
        val lut = channelMixingLut()

        // Mean of the eight corners, which is what trilinear reduces to at the cell centre.
        val result = LutInterpolator.sampleTrilinear(lut, 0.5f, 0.5f, 0.5f)

        assertArrayEquals(floatArrayOf(0.325f, 0.4125f, 0.425f), result, 1e-6f)
    }
}
