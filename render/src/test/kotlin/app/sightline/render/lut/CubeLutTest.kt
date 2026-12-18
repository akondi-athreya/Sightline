package app.sightline.render.lut

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CubeLutTest {

    private val identityCubeText = """
        TITLE "identity"
        LUT_3D_SIZE 2
        0 0 0
        1 0 0
        0 1 0
        1 1 0
        0 0 1
        1 0 1
        0 1 1
        1 1 1
    """.trimIndent()

    /** Returns the message of the IllegalArgumentException [block] is expected to throw. */
    private fun failureMessage(block: () -> Unit): String {
        try {
            block()
        } catch (expected: IllegalArgumentException) {
            return expected.message ?: ""
        }
        throw AssertionError("Expected IllegalArgumentException, but nothing was thrown")
    }

    @Test
    fun parseReadsTitleSizeAndNodes() {
        val lut = CubeLut.parse(identityCubeText)

        assertEquals("identity", lut.title)
        assertEquals(2, lut.size)
        assertEquals(24, lut.data.size)
        assertArrayEquals(floatArrayOf(0f, 0f, 0f), lut.domainMin, 0f)
        assertArrayEquals(floatArrayOf(1f, 1f, 1f), lut.domainMax, 0f)

        // Red varies fastest, so node (1, 0, 0) is the second triple in the file.
        assertEquals(1f, lut.data[3], 0f)
        assertEquals(0f, lut.data[4], 0f)
        assertEquals(0f, lut.data[5], 0f)
        // Node (1, 1, 1) is the last triple and must be pure white.
        assertEquals(1f, lut.data[21], 0f)
        assertEquals(1f, lut.data[22], 0f)
        assertEquals(1f, lut.data[23], 0f)
    }

    @Test
    fun parseToleratesCrLfCommentsAndExtraWhitespace() {
        val messyText = listOf(
            "# a comment line",
            "TITLE \"identity\"",
            "",
            "   LUT_3D_SIZE   2   ",
            "0 0 0   # the black corner",
            "\t1  0\t0",
            "0 1 0",
            "1 1 0",
            "0 0 1",
            "1 0 1",
            "0 1 1",
            "1 1 1",
            "# trailing comment"
        ).joinToString(separator = "\r\n")

        val messy = CubeLut.parse(messyText)
        val clean = CubeLut.parse(identityCubeText)

        assertEquals(2, messy.size)
        assertEquals("identity", messy.title)
        assertArrayEquals(clean.data, messy.data, 0f)
    }

    @Test
    fun parseReadsCustomDomain() {
        val text = "LUT_3D_SIZE 2\nDOMAIN_MIN -1 -1 -1\nDOMAIN_MAX 1 1 1\n" +
            "0 0 0\n1 0 0\n0 1 0\n1 1 0\n0 0 1\n1 0 1\n0 1 1\n1 1 1\n"

        val lut = CubeLut.parse(text)

        assertArrayEquals(floatArrayOf(-1f, -1f, -1f), lut.domainMin, 0f)
        assertArrayEquals(floatArrayOf(1f, 1f, 1f), lut.domainMax, 0f)
        assertEquals(24, lut.data.size)
    }

    @Test
    fun parseRejectsOneDimensionalLut() {
        val message = failureMessage {
            CubeLut.parse("TITLE \"1d\"\nLUT_1D_SIZE 16\n0 0 0\n1 1 1\n")
        }

        assertTrue("message was: $message", message.contains("LUT_1D_SIZE"))
        assertTrue("message was: $message", message.contains("not supported"))
    }

    @Test
    fun parseRejectsSizeOutOfRange() {
        val tooSmall = failureMessage { CubeLut.parse("LUT_3D_SIZE 1\n0 0 0\n") }
        assertTrue("message was: $tooSmall", tooSmall.contains("between 2 and 64"))
        assertTrue("message was: $tooSmall", tooSmall.contains("was 1"))

        val tooLarge = failureMessage { CubeLut.parse("LUT_3D_SIZE 65\n") }
        assertTrue("message was: $tooLarge", tooLarge.contains("was 65"))
    }

    @Test
    fun parseRejectsWrongNodeCount() {
        val message = failureMessage {
            CubeLut.parse("LUT_3D_SIZE 2\n0 0 0\n1 1 1\n")
        }

        assertTrue("message was: $message", message.contains("24"))
        assertTrue("message was: $message", message.contains("found 6"))
    }

    @Test
    fun parseRejectsNonNumericNode() {
        val text = "LUT_3D_SIZE 2\n0 0 0\n1 zero 0\n0 1 0\n1 1 0\n" +
            "0 0 1\n1 0 1\n0 1 1\n1 1 1\n"

        val message = failureMessage { CubeLut.parse(text) }

        assertTrue("message was: $message", message.contains("zero"))
        assertTrue("message was: $message", message.contains("not a number"))
        assertTrue("message was: $message", message.contains("Line 3"))
    }

    @Test
    fun parseRejectsMissingSize() {
        val message = failureMessage { CubeLut.parse("TITLE \"nope\"\n0 0 0\n1 1 1\n") }

        assertTrue("message was: $message", message.contains("LUT_3D_SIZE"))
    }

    @Test
    fun parseRejectsUnknownKeyword() {
        val message = failureMessage {
            CubeLut.parse("LUT_3D_SIZE 2\nLUT_FROM_PHOTOSHOP 3\n")
        }

        assertTrue("message was: $message", message.contains("LUT_FROM_PHOTOSHOP"))
    }

    @Test
    fun constructorRejectsInconsistentData() {
        val message = failureMessage { CubeLut("short", 2, FloatArray(23)) }

        assertTrue("message was: $message", message.contains("24"))
        assertTrue("message was: $message", message.contains("23"))
    }

    @Test
    fun constructorRejectsEmptyDomain() {
        val message = failureMessage {
            CubeLut("flat", 2, FloatArray(24), floatArrayOf(0f, 0f, 0f), floatArrayOf(0f, 1f, 1f))
        }

        assertTrue("message was: $message", message.contains("DOMAIN_MAX[0]"))
    }

    @Test
    fun sampleInterpolatesTheStoredNodes() {
        val lut = CubeLut.parse(identityCubeText)

        assertArrayEquals(floatArrayOf(1f, 0f, 1f), lut.sample(1f, 0f, 1f), 1e-6f)
        assertArrayEquals(floatArrayOf(0.25f, 0.5f, 0.75f), lut.sample(0.25f, 0.5f, 0.75f), 1e-6f)
    }
}
