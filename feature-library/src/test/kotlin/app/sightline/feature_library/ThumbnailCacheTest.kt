package app.sightline.feature_library

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The thumbnail cache's two budgets, executed on a plain JVM.
 *
 * The cap is the only thing standing between a fast scroll and an out-of-memory kill, and it is
 * invisible until it fails: a cache that silently exceeds its budget works perfectly on a phone with
 * ten shots and dies on a phone with two hundred. These tests walk a cache past both caps and assert
 * that neither is ever crossed.
 */
class ThumbnailCacheTest {

    /** One cell-sized decode, in bytes: 360 x 480 px at ARGB_8888. */
    private val cellBytes: Long = 360L * 480L * 4L

    @Test
    fun theDocumentedCapsAreWhatTheClassShips() {
        // The numbers the KDoc explains. Changing them is a memory decision, not a style one.
        assertEquals(16L * 1024L * 1024L, ThumbnailCache.MAX_BYTES)
        assertEquals(96, ThumbnailCache.MAX_ENTRIES)
        assertEquals(ThumbnailCache.MAX_BYTES, ThumbnailCache<String, String>().maxBytes)
        assertEquals(ThumbnailCache.MAX_ENTRIES, ThumbnailCache<String, String>().maxEntries)
    }

    @Test
    fun theEntryCapIsNeverExceeded() {
        val cache = ThumbnailCache<String, String>(maxEntries = 8, maxBytes = 0L)

        for (index in 1..500) {
            cache.put("shot-$index", "bitmap-$index")
            assertTrue("size ${cache.size} exceeded the cap", cache.size <= 8)
        }

        assertEquals(8, cache.size)
    }

    @Test
    fun theByteCapIsNeverExceeded() {
        val budget = cellBytes * 4L
        val cache = ThumbnailCache<String, String>(
            maxEntries = 1000,
            maxBytes = budget,
            weigh = { cellBytes },
        )

        for (index in 1..100) {
            cache.put("shot-$index", "bitmap-$index")
            assertTrue("bytes ${cache.bytes} exceeded the budget", cache.bytes <= budget)
        }

        // Four cells of this size fit exactly.
        assertEquals(4, cache.size)
        assertEquals(budget, cache.bytes)
    }

    @Test
    fun theShippedCacheHoldsAboutOneAndAHalfScreensAndNotTheWholeLibrary() {
        val cache = ThumbnailCache<String, String>(weigh = { cellBytes })

        for (index in 1..2000) {
            cache.put("shot-$index", "bitmap-$index")
        }

        // 16 MiB / 690 KB per cell: about 24 cells, well under the 96-entry cap and nowhere near
        // the 2000 rows the index can hold.
        assertEquals(24, cache.size)
        assertTrue(cache.bytes <= ThumbnailCache.MAX_BYTES)
    }

    @Test
    fun aValueHeavierThanTheWholeBudgetIsRefusedRatherThanEvictingEverything() {
        val cache = ThumbnailCache<String, String>(
            maxEntries = 10,
            maxBytes = cellBytes * 2L,
            weigh = { value -> if (value == "huge") cellBytes * 10L else cellBytes },
        )
        cache.put("a", "cell-a")
        cache.put("b", "cell-b")

        val admitted = cache.put("c", "huge")

        assertFalse(admitted)
        // The useful entries are still there: a refusal must not cost the cache its contents.
        assertEquals(2, cache.size)
        assertEquals("cell-a", cache.get("a"))
        assertEquals("cell-b", cache.get("b"))
        assertNull(cache.get("c"))
    }

    @Test
    fun theLeastRecentlyUsedEntryIsTheOneEvicted() {
        val cache = ThumbnailCache<String, String>(maxEntries = 2, maxBytes = 0L)
        cache.put("a", "cell-a")
        cache.put("b", "cell-b")

        // Using "a" makes "b" the least recently used.
        assertEquals("cell-a", cache.get("a"))
        cache.put("c", "cell-c")

        assertNull(cache.get("b"))
        assertEquals("cell-a", cache.get("a"))
        assertEquals("cell-c", cache.get("c"))
    }

    @Test
    fun replacingAKeyDoesNotGrowTheCacheOrDoubleCountItsBytes() {
        val cache = ThumbnailCache<String, String>(maxEntries = 4, maxBytes = 0L, weigh = { cellBytes })

        cache.put("a", "cell-a")
        cache.put("a", "cell-a-again")

        assertEquals(1, cache.size)
        assertEquals(cellBytes, cache.bytes)
        assertEquals("cell-a-again", cache.get("a"))
    }

    @Test
    fun aPlaceholderIsNeverCached() {
        val cache = ThumbnailCache<String, String>(maxEntries = 4, maxBytes = 0L)

        val returned = cacheAndReturn(path = "/thumbs/gone.jpg", decoded = null, cache = cache)

        assertNull(returned)
        assertEquals(0, cache.size)
    }

    @Test
    fun aDecodedThumbnailIsCachedOnceAndServedFromTheCache() {
        val cache = ThumbnailCache<String, String>(maxEntries = 4, maxBytes = 0L)

        val first = cacheAndReturn(path = "/thumbs/a.jpg", decoded = "cell-a", cache = cache)
        val second = cacheAndReturn(path = "/thumbs/a.jpg", decoded = "cell-a-redecoded", cache = cache)

        assertEquals("cell-a", first)
        // The second call is the caller's job to avoid, but when it happens the cache wins.
        assertEquals("cell-a-redecoded", second)
        assertEquals(1, cache.size)
    }

    @Test
    fun clearEmptiesBothTheEntriesAndTheByteCount() {
        val cache = ThumbnailCache<String, String>(maxEntries = 4, maxBytes = 0L, weigh = { cellBytes })
        cache.put("a", "cell-a")

        cache.clear()

        assertEquals(0, cache.size)
        assertEquals(0L, cache.bytes)
        assertNull(cache.get("a"))
    }
}
