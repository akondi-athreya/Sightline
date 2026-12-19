package app.sightline.feature_develop

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for the two decisions that made the Develop screen show a blank rectangle on a real
 * device: which scheme a photo address uses, and how far the preview is subsampled.
 *
 * WHY THESE ARE THE RIGHT THINGS TO TEST: everything else in `DevelopPreview` is Android graphics
 * and Compose, which needs a device or Robolectric. [loadStrategyFor] and [sampleSizeFor] are the
 * parts that can be wrong while the screen still compiles, still opens, and still draws nothing -
 * the exact failure the user reported ("the develop screen is opening ... the preview is not
 * showing"). They are pure, so they are tested here directly, with no device.
 *
 * The rules under test:
 *  - `content://` must be opened through the ContentResolver, never as a file path.
 *  - `file://` must be opened as a file.
 *  - anything else is unsupported and must be reported, not attempted.
 *  - a 12 MP shot subsamples by 4 to reach a 1080 px target; a small shot is never upscaled.
 *  - a broken bounds decode (0 or negative dimensions) or a zero target must not divide by zero,
 *    loop forever, or ask the decoder for a zero-pixel image.
 */
class PreviewLoadPolicyTest {

    // ---- the URI scheme decision -------------------------------------------------------------

    @Test
    fun contentUriSelectsTheContentResolverPath() {
        // The MediaStore row the shell hands over when the gallery publish worked.
        assertEquals(
            LoadStrategy.CONTENT,
            loadStrategyFor("content://media/external/images/media/10234"),
        )
    }

    @Test
    fun contentUriFromAnotherProviderIsStillContent() {
        assertEquals(
            LoadStrategy.CONTENT,
            loadStrategyFor("content://com.android.providers.media.documents/document/image%3A42"),
        )
    }

    @Test
    fun fileUriSelectsTheFileStreamPath() {
        // The private master in filesDir/originals, used when publishing to the gallery failed.
        assertEquals(
            LoadStrategy.FILE,
            loadStrategyFor("file:///data/user/0/app.sightline/files/originals/IMG_20261219.jpg"),
        )
    }

    @Test
    fun schemeMatchIsCaseInsensitive() {
        assertEquals(LoadStrategy.CONTENT, loadStrategyFor("CONTENT://media/external/images/media/1"))
        assertEquals(LoadStrategy.FILE, loadStrategyFor("File:///tmp/IMG_0001.jpg"))
    }

    @Test
    fun httpUriIsUnsupported() {
        assertEquals(LoadStrategy.UNSUPPORTED, loadStrategyFor("http://example.com/photo.jpg"))
        assertEquals(LoadStrategy.UNSUPPORTED, loadStrategyFor("https://example.com/photo.jpg"))
    }

    @Test
    fun emptyUriIsUnsupported() {
        assertEquals(LoadStrategy.UNSUPPORTED, loadStrategyFor(""))
    }

    @Test
    fun bareFilesystemPathIsUnsupported() {
        // A path with no scheme is not a URI; treating it as one is how File(uri.path) bugs start.
        assertEquals(
            LoadStrategy.UNSUPPORTED,
            loadStrategyFor("/data/user/0/app.sightline/files/originals/IMG_0001.jpg"),
        )
    }

    // ---- the sample-size maths ---------------------------------------------------------------

    @Test
    fun twelveMegapixelSourceSubsamplesByFour() {
        // 4000 / 1080 = 3.70, so the smallest power of two that reaches the target is 4:
        // the decode is 1000 x 750, still larger than the preview box can display.
        assertEquals(4, sampleSizeFor(4000, 3000, 1080))
    }

    @Test
    fun defaultTargetIsThePreviewLongEdge() {
        // The production call site passes no target; it must be the documented 1080 px.
        assertEquals(4, sampleSizeFor(4000, 3000))
        assertEquals(4, sampleSizeFor(3000, 4000))
    }

    @Test
    fun smallSourceIsNeverUpscaled() {
        // 500 / 1080 is below 1: inSampleSize stays 1 and the bitmap is decoded as stored.
        assertEquals(1, sampleSizeFor(500, 400, 1080))
    }

    @Test
    fun sourceExactlyAtTheTargetIsNotSampled() {
        assertEquals(1, sampleSizeFor(1080, 1080, 1080))
    }

    @Test
    fun sourceAtTwiceTheTargetSubsamplesByTwo() {
        assertEquals(2, sampleSizeFor(2160, 1080, 1080))
    }

    @Test
    fun justUnderTwiceTheTargetStillSubsamplesByTwo() {
        // 2159 / 1080 = 1.999: the decode must still land at or below the target.
        assertEquals(2, sampleSizeFor(2159, 1080, 1080))
    }

    @Test
    fun zeroWidthReturnsOneRatherThanDividingByZero() {
        assertEquals(1, sampleSizeFor(0, 3000, 1080))
    }

    @Test
    fun zeroHeightReturnsOneRatherThanDividingByZero() {
        assertEquals(1, sampleSizeFor(4000, 0, 1080))
    }

    @Test
    fun negativeDimensionsFromAFailedBoundsDecodeReturnOne() {
        // BitmapFactory reports -1 / -1 when inJustDecodeBounds could not read an image at all.
        assertEquals(1, sampleSizeFor(-1, -1, 1080))
        assertEquals(1, sampleSizeFor(-1, 3000, 1080))
        assertEquals(1, sampleSizeFor(4000, -1, 1080))
    }

    @Test
    fun zeroTargetIsClampedAndStillTerminates() {
        // A target of 0 would be an infinite ratio. Clamped to 1 px it means "as small as the
        // decoder can go", which the source bound caps at 2048 for a 4000 px long edge: the result
        // is a finite power of two, and never so large that the decoder is asked for 0 pixels.
        assertEquals(2048, sampleSizeFor(4000, 3000, 0))
    }

    @Test
    fun negativeTargetIsClampedToo() {
        assertEquals(2048, sampleSizeFor(4000, 3000, -500))
    }

    @Test
    fun resultIsAlwaysAPowerOfTwo() {
        val sizes = listOf(1, 2, 3, 1079, 1080, 1081, 2160, 2161, 4000, 8000, 12000, 16384)
        for (size in sizes) {
            val sample = sampleSizeFor(size, size, 1080)
            assertTrue("sample $sample for $size is not a power of two", isPowerOfTwo(sample))
        }
    }

    @Test
    fun decodedLongEdgeNeverExceedsTheTargetAndNeverCollapses() {
        // The property the maths exists to guarantee: the decoded long edge is at or below the
        // target, and at worst half of it, so the preview is never left with a 1 px image.
        val targets = listOf(320, 720, 1080, 2048)
        val sources = listOf(200, 500, 1080, 1081, 2160, 3000, 4000, 8000, 12000)
        for (target in targets) {
            for (source in sources) {
                val sample = sampleSizeFor(source, source, target)
                val decodedLongEdge = source / sample
                assertTrue(
                    "decoded $decodedLongEdge px for source $source target $target",
                    decodedLongEdge <= target,
                )
                if (sample > 1) {
                    assertTrue(
                        "decoded $decodedLongEdge px is below half of target $target",
                        decodedLongEdge >= target / 2,
                    )
                }
            }
        }
    }

    @Test
    fun extremeDimensionsTerminate() {
        // Guards the loop bound: doubling must stop at the source, not overflow into a negative.
        val sample = sampleSizeFor(Int.MAX_VALUE, Int.MAX_VALUE, 1)
        assertTrue("sample must be positive", sample > 0)
        assertTrue("sample must be a power of two", isPowerOfTwo(sample))
    }

    private fun isPowerOfTwo(value: Int): Boolean = value > 0 && (value and (value - 1)) == 0
}
