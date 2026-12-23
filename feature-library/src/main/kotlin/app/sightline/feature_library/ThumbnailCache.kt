package app.sightline.feature_library

/**
 * A bounded, least-recently-used cache of decoded thumbnails.
 *
 * ## Why there is a cap at all, and why it is two caps
 *
 * A thumbnail is a decoded bitmap and it is the only thing on this screen that is expensive enough
 * to be worth keeping. Decoding one is a JPEG decode plus a file read - tens of milliseconds - so
 * re-decoding on every scroll frame drops frames visibly. Keeping every thumbnail is not an option
 * either: the library holds up to [app.sightline.library.ShotIndex.MAX_ENTRIES] shots and a decoded
 * cell is roughly 360 x 480 px of ARGB_8888, about 690 KB, so the whole grid resident would be over
 * a gigabyte and the app would be killed on the second screen. A cache is therefore a budget, and
 * the budget is what keeps the screen alive.
 *
 * [MAX_BYTES] is 16 MiB, and the number is chosen against the two things that actually fail:
 *
 *  - **The heap.** A mid-range Android phone runs this app with a 192 MB heap, and image caches
 *    above roughly an eighth of the heap are the classic way a gallery screen becomes the app that
 *    OOMs when the user scrolls fast. 16 MiB is under a tenth, and it holds about 23 cells - a
 *    screen and a half of scroll-back, which is the range a thumb is likely to return to.
 *  - **What the grid can show.** Three columns on a 411 dp phone is about 15 cells at once. Caching
 *    more than two screens of history buys nothing a user can perceive, because a cell that has
 *    scrolled two screens away is not about to come back on the next flick.
 *
 * [MAX_ENTRIES] is the second cap and it is not redundant: it bounds the *count* so that a device
 * or a future decode path that produces very small bitmaps cannot turn the byte budget into tens of
 * thousands of live entries and a hash map that costs more than the images. Whichever cap is hit
 * first evicts.
 *
 * ## What this type is not
 *
 * It is not thread-safe, on purpose. `LinkedHashMap` in access order mutates on [get], so the
 * eviction order is only correct if one thread owns it. The screen therefore touches it only from
 * the main thread: decoding happens on a worker and the decoded bitmap is handed back to the
 * composition, which is where it is cached. A lock here would be a lock taken on every scroll frame
 * to protect against a race that the call pattern already prevents.
 *
 * @param maxEntries the hard ceiling on cached values. Zero or less caches nothing.
 * @param maxBytes the hard ceiling on the summed weight of cached values. Zero or less disables the
 *   byte budget and leaves only [maxEntries] - which is what the default [weigh] does.
 * @param weigh the memory a value occupies, in bytes. The default reports 0 for every value, so a
 *   caller that does not care about bytes gets a plain entry-capped LRU.
 */
class ThumbnailCache<K : Any, V : Any>(
    val maxEntries: Int = MAX_ENTRIES,
    val maxBytes: Long = MAX_BYTES,
    private val weigh: (V) -> Long = { 0L },
) {

    /** Access-ordered, so the eldest entry is the least recently used one. */
    private val entries = LinkedHashMap<K, V>(DEFAULT_CAPACITY, LOAD_FACTOR, true)

    /** Weight per key, kept beside the map so eviction never has to re-measure a value. */
    private val weights = HashMap<K, Long>(DEFAULT_CAPACITY)

    private var heldBytes: Long = 0L

    /** How many values are cached. */
    val size: Int get() = entries.size

    /** The summed weight of the cached values, in the units [weigh] reports. */
    val bytes: Long get() = heldBytes

    /**
     * The value for [key], or null.
     *
     * Counts as a use: a hit moves the entry to the most-recently-used end, which is the whole point
     * of an LRU cache and why a thumb that stays on screen is never evicted.
     */
    fun get(key: K): V? = entries[key]

    /** True when [key] is cached. Does not count as a use, so it never disturbs the eviction order. */
    fun containsKey(key: K): Boolean = entries.containsKey(key)

    /**
     * Caches [value] under [key]. Returns false when the value was refused.
     *
     * A value heavier than the whole byte budget is refused rather than admitted and immediately
     * evicted: admitting it would evict every other entry first, and the cache would then hold one
     * unusable value instead of the useful ones it just threw away. Nothing on this screen produces
     * such a value - a cell-sized decode is ~690 KB against a 16 MiB budget - so the branch exists
     * to make the budget a guarantee rather than a hope.
     */
    fun put(key: K, value: V): Boolean {
        val weight = weigh(value).coerceAtLeast(0L)
        if (maxBytes > 0L && weight > maxBytes) return false

        val previous = weights.remove(key)
        if (previous != null) {
            entries.remove(key)
            heldBytes -= previous
        }
        entries[key] = value
        weights[key] = weight
        heldBytes += weight
        trim()
        return true
    }

    /** Drops everything. */
    fun clear() {
        entries.clear()
        weights.clear()
        heldBytes = 0L
    }

    /**
     * Evicts from the least-recently-used end until both caps hold.
     *
     * The eldest entry is evicted even when it is the one just inserted, which is the correct
     * outcome for a budget: a cache that refuses to respect its own cap because the newest entry is
     * the offender would let one oversized value blow the heap.
     */
    private fun trim() {
        val iterator = entries.entries.iterator()
        while (iterator.hasNext() && overBudget()) {
            val eldest = iterator.next()
            val weight = weights.remove(eldest.key) ?: 0L
            heldBytes -= weight
            iterator.remove()
        }
    }

    private fun overBudget(): Boolean =
        entries.size > maxEntries || (maxBytes > 0L && heldBytes > maxBytes)

    companion object {

        /**
         * The hard ceiling on cached thumbnails, in bytes: 16 MiB.
         *
         * See the class KDoc for the arithmetic and for why it is not larger.
         */
        const val MAX_BYTES: Long = 16L * 1024L * 1024L

        /**
         * The hard ceiling on cached thumbnails, in entries: 96.
         *
         * About six screens of a three-column grid. It exists so that a decode path producing very
         * small bitmaps cannot turn the byte budget into an unbounded number of map entries.
         */
        const val MAX_ENTRIES: Int = 96

        private const val DEFAULT_CAPACITY = 16
        private const val LOAD_FACTOR = 0.75f
    }
}
