package app.sightline.render.lut

import kotlin.math.floor

/**
 * Interpolation of a [CubeLut] at arbitrary colours.
 *
 * The engine needs this maths in two places with different constraints: on the JVM it validates and
 * previews a look, and the shader re-implements the identical arithmetic. Both implementations
 * therefore use the same cell-and-fraction decomposition, so a preview and a render of the same frame
 * agree to the last bit they reasonably can.
 */
object LutInterpolator {

    private const val RED: Int = 0
    private const val GREEN: Int = 1
    private const val BLUE: Int = 2

    /**
     * Samples [lut] with tetrahedral interpolation.
     *
     * The cube cell around the sample is split into six tetrahedra by the relative order of the three
     * fractional offsets; exactly one tetrahedron contains the sample, and the value is a barycentric
     * combination of its four corners. Film tools use this rather than trilinear interpolation
     * because trilinear blends along the cell diagonal, which pulls saturated colours towards grey and
     * darkens neutrals - visible as muddy shadows in a look with strong saturation.
     *
     * Values outside the LUT domain are clamped to the edge of the cube: the engine feeds unbounded
     * scene values here, and refusing them would mean dropping frames.
     */
    fun sampleTetrahedral(lut: CubeLut, r: Float, g: Float, b: Float): FloatArray {
        val size = lut.size
        val latticeR = latticeCoordinate(r, lut.domainMin[RED], lut.domainMax[RED], size)
        val latticeG = latticeCoordinate(g, lut.domainMin[GREEN], lut.domainMax[GREEN], size)
        val latticeB = latticeCoordinate(b, lut.domainMin[BLUE], lut.domainMax[BLUE], size)

        val r0 = cellIndex(latticeR, size)
        val g0 = cellIndex(latticeG, size)
        val b0 = cellIndex(latticeB, size)
        val fraction = floatArrayOf(latticeR - r0, latticeG - g0, latticeB - b0)

        // Rank the three axes by how far the sample has moved along each. The tetrahedron containing
        // the sample is identified entirely by this ranking.
        val axis1: Int
        val axis2: Int
        val axis3: Int
        if (fraction[RED] > fraction[GREEN]) {
            if (fraction[GREEN] > fraction[BLUE]) {
                axis1 = RED
                axis2 = GREEN
                axis3 = BLUE
            } else if (fraction[RED] > fraction[BLUE]) {
                axis1 = RED
                axis2 = BLUE
                axis3 = GREEN
            } else {
                axis1 = BLUE
                axis2 = RED
                axis3 = GREEN
            }
        } else {
            if (fraction[BLUE] > fraction[GREEN]) {
                axis1 = BLUE
                axis2 = GREEN
                axis3 = RED
            } else if (fraction[BLUE] > fraction[RED]) {
                axis1 = GREEN
                axis2 = BLUE
                axis3 = RED
            } else {
                axis1 = GREEN
                axis2 = RED
                axis3 = BLUE
            }
        }

        // Walking one axis at a time from the base corner visits exactly the four corners of the
        // selected tetrahedron, so the corner offsets are just cumulative axis strides.
        val base = ((b0 * size + g0) * size + r0) * 3
        val corner1 = base + axisStride(axis1, size)
        val corner2 = corner1 + axisStride(axis2, size)
        val corner3 = corner2 + axisStride(axis3, size)

        // Barycentric weights of the tetrahedron: the base corner keeps whatever the leading axis did
        // not take, and each further corner takes the drop between two successive axis offsets.
        val weight0 = 1f - fraction[axis1]
        val weight1 = fraction[axis1] - fraction[axis2]
        val weight2 = fraction[axis2] - fraction[axis3]
        val weight3 = fraction[axis3]

        val result = FloatArray(3)
        for (channel in 0..2) {
            result[channel] = weight0 * lut.data[base + channel] +
                weight1 * lut.data[corner1 + channel] +
                weight2 * lut.data[corner2 + channel] +
                weight3 * lut.data[corner3 + channel]
        }
        return result
    }

    /**
     * Samples [lut] with trilinear interpolation.
     *
     * This exists only as a reference for tests: it is the behaviour the engine deliberately does
     * not ship, and having it here lets the test suite prove that the tetrahedral path really is
     * tetrahedral rather than an alias of this one.
     */
    fun sampleTrilinear(lut: CubeLut, r: Float, g: Float, b: Float): FloatArray {
        val size = lut.size
        val latticeR = latticeCoordinate(r, lut.domainMin[RED], lut.domainMax[RED], size)
        val latticeG = latticeCoordinate(g, lut.domainMin[GREEN], lut.domainMax[GREEN], size)
        val latticeB = latticeCoordinate(b, lut.domainMin[BLUE], lut.domainMax[BLUE], size)

        val r0 = cellIndex(latticeR, size)
        val g0 = cellIndex(latticeG, size)
        val b0 = cellIndex(latticeB, size)
        val r1 = r0 + 1
        val g1 = g0 + 1
        val b1 = b0 + 1
        val fr = latticeR - r0
        val fg = latticeG - g0
        val fb = latticeB - b0

        val result = FloatArray(3)
        for (channel in 0..2) {
            val alongR00 = lut.valueAt(r0, g0, b0, channel) +
                (lut.valueAt(r1, g0, b0, channel) - lut.valueAt(r0, g0, b0, channel)) * fr
            val alongR10 = lut.valueAt(r0, g1, b0, channel) +
                (lut.valueAt(r1, g1, b0, channel) - lut.valueAt(r0, g1, b0, channel)) * fr
            val alongR01 = lut.valueAt(r0, g0, b1, channel) +
                (lut.valueAt(r1, g0, b1, channel) - lut.valueAt(r0, g0, b1, channel)) * fr
            val alongR11 = lut.valueAt(r0, g1, b1, channel) +
                (lut.valueAt(r1, g1, b1, channel) - lut.valueAt(r0, g1, b1, channel)) * fr
            val alongG0 = alongR00 + (alongR10 - alongR00) * fg
            val alongG1 = alongR01 + (alongR11 - alongR01) * fg
            result[channel] = alongG0 + (alongG1 - alongG0) * fb
        }
        return result
    }

    /**
     * Converts one input channel into continuous lattice coordinates in `0 .. size - 1`.
     *
     * Clamping happens here rather than at the call sites so both interpolators share one definition
     * of "outside the domain". A NaN input is not clamped - it propagates, which keeps a broken
     * upstream value visible instead of hiding it behind a plausible black.
     */
    private fun latticeCoordinate(value: Float, min: Float, max: Float, size: Int): Float {
        val normalised = (value - min) / (max - min)
        return (normalised * (size - 1)).coerceIn(0f, (size - 1).toFloat())
    }

    /** Index of the lower corner of the cell containing a lattice coordinate. */
    private fun cellIndex(latticeCoordinate: Float, size: Int): Int =
        floor(latticeCoordinate).toInt().coerceIn(0, size - 2)

    /** Byte offset from one node to its neighbour along [axis] in `.cube` data order. */
    private fun axisStride(axis: Int, size: Int): Int = when (axis) {
        RED -> 3
        GREEN -> 3 * size
        else -> 3 * size * size
    }
}
