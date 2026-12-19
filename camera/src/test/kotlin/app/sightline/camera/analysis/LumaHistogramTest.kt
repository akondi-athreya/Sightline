package app.sightline.camera.analysis

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Pure JVM tests for [LumaHistogram] - no Android, no device, no Robolectric.
 *
 * The tolerance is deliberately tiny (1e-6) rather than zero: the fractions are computed as
 * `count.toFloat() / size.toFloat()`, and a case like "one third of the frame is clipped" is not
 * exactly representable, so exact equality would test float rounding rather than the maths.
 */
class LumaHistogramTest {

    private companion object {
        const val TOLERANCE = 1e-6f
        const val BLACK: Byte = 0
        const val WHITE: Byte = -1 // 0xFF, i.e. 255 unsigned
        // 128 is outside the Byte literal range, so this cannot be a `const val`.
        val MID_GREY: Byte = 128.toByte()
    }

    @Test
    fun `an all-black frame is entirely shadow-clipped`() {
        val luma = ByteArray(256) { BLACK }

        assertEquals(1.0f, LumaHistogram.clippedShadows(luma), TOLERANCE)
        assertEquals(0.0f, LumaHistogram.clippedHighlights(luma), TOLERANCE)
    }

    @Test
    fun `an all-white frame is entirely highlight-clipped`() {
        val luma = ByteArray(256) { WHITE }

        assertEquals(1.0f, LumaHistogram.clippedHighlights(luma), TOLERANCE)
        assertEquals(0.0f, LumaHistogram.clippedShadows(luma), TOLERANCE)
    }

    @Test
    fun `a mid-grey frame is clipped at neither end`() {
        val luma = ByteArray(256) { MID_GREY }

        assertEquals(0.0f, LumaHistogram.clippedHighlights(luma), TOLERANCE)
        assertEquals(0.0f, LumaHistogram.clippedShadows(luma), TOLERANCE)
    }

    @Test
    fun `an empty frame returns zero rather than NaN`() {
        val empty = ByteArray(0)

        val shadows = LumaHistogram.clippedShadows(empty)
        val highlights = LumaHistogram.clippedHighlights(empty)
        val mean = LumaHistogram.meanLuma(empty)

        assertFalse(shadows.isNaN(), "shadow fraction must not be NaN")
        assertFalse(highlights.isNaN(), "highlight fraction must not be NaN")
        assertFalse(mean.isNaN(), "mean luma must not be NaN")
        assertEquals(0.0f, shadows, TOLERANCE)
        assertEquals(0.0f, highlights, TOLERANCE)
        assertEquals(0.0f, mean, TOLERANCE)
    }

    @Test
    fun `a null buffer is treated like an empty one`() {
        assertEquals(0.0f, LumaHistogram.clippedHighlights(null), TOLERANCE)
        assertEquals(0.0f, LumaHistogram.clippedShadows(null), TOLERANCE)
        assertEquals(0.0f, LumaHistogram.meanLuma(null), TOLERANCE)
        assertEquals(0.0f, LumaHistogram.meanLumaNormalised(null), TOLERANCE)
    }

    @Test
    fun `a half-black half-white frame is half clipped at each end`() {
        val luma = ByteArray(100) { index -> if (index < 50) BLACK else WHITE }

        assertEquals(0.5f, LumaHistogram.clippedShadows(luma), TOLERANCE)
        assertEquals(0.5f, LumaHistogram.clippedHighlights(luma), TOLERANCE)
    }

    @Test
    fun `fractions never leave the unit range`() {
        val single = byteArrayOf(WHITE)
        val singleBlack = byteArrayOf(BLACK)
        val mixed = ByteArray(1000) { index ->
            when (index % 3) {
                0 -> BLACK
                1 -> WHITE
                else -> MID_GREY
            }
        }

        assertEquals(1.0f, LumaHistogram.clippedHighlights(single), TOLERANCE)
        assertEquals(1.0f, LumaHistogram.clippedShadows(singleBlack), TOLERANCE)
        for (buffer in listOf(single, singleBlack, mixed)) {
            val highlights = LumaHistogram.clippedHighlights(buffer)
            val shadows = LumaHistogram.clippedShadows(buffer)
            assertTrue(highlights in 0.0f..1.0f, "highlights out of range: $highlights")
            assertTrue(shadows in 0.0f..1.0f, "shadows out of range: $shadows")
            assertTrue(
                LumaHistogram.meanLumaNormalised(buffer) in 0.0f..1.0f,
                "normalised mean out of range",
            )
        }
    }

    @Test
    fun `highlight threshold is exclusive at 250`() {
        val atCeiling = ByteArray(10) { 250.toByte() }
        val justAbove = ByteArray(10) { 251.toByte() }

        assertEquals(0.0f, LumaHistogram.clippedHighlights(atCeiling), TOLERANCE)
        assertEquals(1.0f, LumaHistogram.clippedHighlights(justAbove), TOLERANCE)
    }

    @Test
    fun `shadow threshold is exclusive at 5`() {
        val atFloor = ByteArray(10) { 5.toByte() }
        val justBelow = ByteArray(10) { 4.toByte() }

        assertEquals(0.0f, LumaHistogram.clippedShadows(atFloor), TOLERANCE)
        assertEquals(1.0f, LumaHistogram.clippedShadows(justBelow), TOLERANCE)
    }

    @Test
    fun `luma bytes are read as unsigned`() {
        // 0xFF arrives as -1 in a Kotlin Byte. Compared as a signed value it would look like a
        // shadow; the sensor means 255, a highlight. This is the test that catches that bug.
        val bright = ByteArray(4) { 0xF0.toByte() } // 240 unsigned, 0xF0 as a signed byte is -16

        assertEquals(0.0f, LumaHistogram.clippedShadows(bright), TOLERANCE)
        assertEquals(0.0f, LumaHistogram.clippedHighlights(bright), TOLERANCE)
        assertEquals(240.0f, LumaHistogram.meanLuma(bright), TOLERANCE)
    }

    @Test
    fun `mean luma averages the whole buffer`() {
        val luma = byteArrayOf(BLACK, WHITE) // 0 and 255

        assertEquals(127.5f, LumaHistogram.meanLuma(luma), TOLERANCE)
        assertEquals(0.5f, LumaHistogram.meanLumaNormalised(luma), TOLERANCE)
    }

    @Test
    fun `a short read is measured over the bytes actually present`() {
        // A truncated plane: two black pixels and one white, not the 640x480 the frame claims.
        val truncated = byteArrayOf(BLACK, BLACK, WHITE)

        assertEquals(2.0f / 3.0f, LumaHistogram.clippedShadows(truncated), TOLERANCE)
        assertEquals(1.0f / 3.0f, LumaHistogram.clippedHighlights(truncated), TOLERANCE)
    }

    @Test
    fun `a full 640x480 frame is measured exactly`() {
        val width = 640
        val height = 480
        val luma = ByteArray(width * height) { index -> if (index < width * height / 4) WHITE else MID_GREY }

        assertEquals(0.25f, LumaHistogram.clippedHighlights(luma), TOLERANCE)
        assertEquals(0.0f, LumaHistogram.clippedShadows(luma), TOLERANCE)
    }
}
