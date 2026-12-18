package app.sightline.render.lut

/**
 * An immutable 3D colour lookup table loaded from an Adobe `.cube` file.
 *
 * The film engine treats a LUT as the authoritative description of a look, so this class is
 * deliberately strict about structure: a truncated or over-long data block is rejected rather than
 * silently padded, because a LUT that is off by one node still produces a plausible-looking image
 * while quietly shifting every midtone.
 *
 * [data] is stored in the `.cube` on-disk order, red varying fastest, so the node at lattice
 * coordinate `(r, g, b)` starts at `((b * size + g) * size + r) * 3`. Keeping the file order avoids
 * a copy at load time and matches the constant buffer layout the shader will use later.
 *
 * Note that [data], [domainMin] and [domainMax] are arrays, so the generated `equals`/`hashCode`
 * compare references, not contents. Compare the data explicitly when a value comparison is needed.
 */
data class CubeLut(
    val title: String,
    val size: Int,
    val data: FloatArray,
    val domainMin: FloatArray = floatArrayOf(0f, 0f, 0f),
    val domainMax: FloatArray = floatArrayOf(1f, 1f, 1f)
) {
    init {
        if (size < MIN_SIZE || size > MAX_SIZE) {
            throw IllegalArgumentException(
                "LUT_3D_SIZE must be between $MIN_SIZE and $MAX_SIZE, was $size"
            )
        }
        val expectedValues = size * size * size * 3
        if (data.size != expectedValues) {
            throw IllegalArgumentException(
                "A $size x $size x $size LUT needs $expectedValues float values, found ${data.size}"
            )
        }
        if (domainMin.size != 3) {
            throw IllegalArgumentException("DOMAIN_MIN needs 3 components, found ${domainMin.size}")
        }
        if (domainMax.size != 3) {
            throw IllegalArgumentException("DOMAIN_MAX needs 3 components, found ${domainMax.size}")
        }
        for (channel in 0..2) {
            if (domainMax[channel] <= domainMin[channel]) {
                throw IllegalArgumentException(
                    "DOMAIN_MAX[$channel] (${domainMax[channel]}) must be greater than " +
                        "DOMAIN_MIN[$channel] (${domainMin[channel]})"
                )
            }
        }
    }

    /**
     * Reads one channel of one lattice node.
     *
     * Exposed so callers (and tests) can reason about the table in lattice coordinates instead of
     * raw array offsets. Indices are not range-checked: this is on the render path and the caller
     * is expected to have clamped them into `0 until size`.
     */
    fun valueAt(rIndex: Int, gIndex: Int, bIndex: Int, channel: Int): Float =
        data[((bIndex * size + gIndex) * size + rIndex) * 3 + channel]

    /**
     * Maps an RGB triple through the LUT.
     *
     * Tetrahedral interpolation is used rather than trilinear because trilinear interpolates along
     * the cell diagonal and visibly darkens the neutral axis of a saturated look; tetrahedral keeps
     * greys neutral. Inputs outside the domain are clamped to the nearest node instead of throwing,
     * because the engine feeds this unbounded scene values straight from the sensor.
     */
    fun sample(r: Float, g: Float, b: Float): FloatArray =
        LutInterpolator.sampleTetrahedral(this, r, g, b)

    companion object {
        /** Below 2 nodes an axis cannot be interpolated, so the LUT would be a constant. */
        const val MIN_SIZE: Int = 2

        /** 64 is the largest size Adobe's own tools emit; larger tables are not portable. */
        const val MAX_SIZE: Int = 64

        /**
         * Parses the text of an Adobe `.cube` file.
         *
         * The format is loosely specified in the wild, so blank lines, CRLF endings, inline `#`
         * comments and reordered header lines are all accepted. Anything the renderer cannot honour
         * - a 1D LUT, an unknown keyword, a bad node count - fails loudly here rather than producing
         * a look that is subtly wrong on set.
         */
        fun parse(text: String): CubeLut {
            var title = ""
            var declaredSize: Int? = null
            var domainMin = floatArrayOf(0f, 0f, 0f)
            var domainMax = floatArrayOf(1f, 1f, 1f)
            val values = ArrayList<Float>()

            val lines = text.replace("\r\n", "\n").replace('\r', '\n').split('\n')
            for (lineIndex in lines.indices) {
                val line = stripComment(lines[lineIndex]).trim()
                if (line.isEmpty()) {
                    continue
                }
                val lineNumber = lineIndex + 1
                val tokens = line.split(' ', '\t').filter { it.isNotEmpty() }
                val first = tokens[0]
                if (isKeywordToken(first)) {
                    when (first.uppercase()) {
                        "TITLE" -> title = parseTitle(line, first, lineNumber)
                        "LUT_3D_SIZE" -> declaredSize = parseInteger(tokens, lineNumber, first)
                        "LUT_1D_SIZE", "LUT_1D_INPUT_RANGE" -> throw IllegalArgumentException(
                            "Line $lineNumber: $first is not supported - only 3D LUTs " +
                                "(LUT_3D_SIZE) can be parsed"
                        )
                        "DOMAIN_MIN" -> domainMin = parseTriple(tokens, lineNumber, first)
                        "DOMAIN_MAX" -> domainMax = parseTriple(tokens, lineNumber, first)
                        else -> throw IllegalArgumentException(
                            "Line $lineNumber: unsupported .cube keyword '$first'"
                        )
                    }
                } else {
                    if (tokens.size != 3) {
                        throw IllegalArgumentException(
                            "Line $lineNumber: expected 3 numbers (r g b), found ${tokens.size}"
                        )
                    }
                    for (token in tokens) {
                        val value = token.toFloatOrNull()
                            ?: throw IllegalArgumentException(
                                "Line $lineNumber: '$token' is not a number"
                            )
                        values.add(value)
                    }
                }
            }

            val size = declaredSize
                ?: throw IllegalArgumentException(
                    "Missing LUT_3D_SIZE - a 3D .cube file must declare its lattice size"
                )
            if (size < MIN_SIZE || size > MAX_SIZE) {
                throw IllegalArgumentException(
                    "LUT_3D_SIZE must be between $MIN_SIZE and $MAX_SIZE, was $size"
                )
            }
            val expectedValues = size * size * size * 3
            if (values.size != expectedValues) {
                throw IllegalArgumentException(
                    "A $size x $size x $size LUT needs $expectedValues float values, found ${values.size}"
                )
            }
            val data = FloatArray(values.size) { values[it] }
            return CubeLut(title, size, data, domainMin, domainMax)
        }

        /** Drops a trailing `#` comment, ignoring `#` characters inside a quoted title. */
        private fun stripComment(line: String): String {
            var insideQuotes = false
            for (index in line.indices) {
                when (line[index]) {
                    '"' -> insideQuotes = !insideQuotes
                    '#' -> if (!insideQuotes) return line.substring(0, index)
                }
            }
            return line
        }

        /** A header keyword starts with a letter; a node line starts with a digit, sign or dot. */
        private fun isKeywordToken(token: String): Boolean {
            val first = token[0]
            return first.isLetter() || first == '_'
        }

        private fun parseTitle(line: String, keyword: String, lineNumber: Int): String {
            val remainder = line.substring(keyword.length).trim()
            if (!remainder.startsWith("\"")) {
                return remainder
            }
            val closingQuote = remainder.indexOf('"', startIndex = 1)
            if (closingQuote < 0) {
                throw IllegalArgumentException(
                    "Line $lineNumber: TITLE has an unterminated quoted string"
                )
            }
            return remainder.substring(1, closingQuote)
        }

        private fun parseInteger(tokens: List<String>, lineNumber: Int, keyword: String): Int {
            if (tokens.size < 2) {
                throw IllegalArgumentException("Line $lineNumber: $keyword needs a value")
            }
            return tokens[1].toIntOrNull()
                ?: throw IllegalArgumentException(
                    "Line $lineNumber: $keyword value '${tokens[1]}' is not an integer"
                )
        }

        private fun parseTriple(tokens: List<String>, lineNumber: Int, keyword: String): FloatArray {
            if (tokens.size < 4) {
                throw IllegalArgumentException("Line $lineNumber: $keyword needs three numbers")
            }
            val parsed = FloatArray(3)
            for (channel in 0..2) {
                val token = tokens[channel + 1]
                parsed[channel] = token.toFloatOrNull()
                    ?: throw IllegalArgumentException(
                        "Line $lineNumber: $keyword value '$token' is not a number"
                    )
            }
            return parsed
        }
    }
}
