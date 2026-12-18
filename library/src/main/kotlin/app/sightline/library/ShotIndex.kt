package app.sightline.library

/**
 * The whole shot library as one immutable collection of [ShotEntry] rows.
 *
 * ## Why a JSON file instead of Room
 *
 * This is a deliberate, documented trade-off. Room brings a Kotlin Symbol
 * Processor, and a KSP version must match the Kotlin compiler version (2.5.0)
 * exactly; a mismatch breaks the build for the entire project, including work
 * that has nothing to do with the library. A hand-written JSON document has no
 * build-time cost at all, and it is parsed by the same approach the recipe
 * codec already uses, so there is one serialisation style in the codebase
 * rather than two.
 *
 * The cost is real and worth naming: the entire index is parsed and rewritten
 * on every save, there are no partial queries, and the memory footprint is the
 * whole library. For thousands of shots that is a few hundred kilobytes and a
 * few milliseconds - acceptable. If the library ever needs to hold tens of
 * thousands of shots, or to be queried while the camera is running, that is
 * the point to revisit this decision, not before.
 *
 * ## Invariants, enforced at construction
 *
 * The public [entries] list is always newest-first and never longer than
 * [MAX_ENTRIES]. Every factory routes through the private constructor, so no
 * caller can build an index that violates either rule. [toJson] therefore
 * always writes a sorted, capped document and a reload is a no-op.
 */
class ShotIndex private constructor(raw: List<ShotEntry>) {

    /**
     * All rows, newest first.
     *
     * Sorted by [ShotEntry.capturedAt] descending. Kotlin's sort is stable, so
     * rows captured in the same millisecond keep their existing relative order
     * and a load followed by a save does not shuffle the file.
     */
    val entries: List<ShotEntry> = raw.sortedByDescending { it.capturedAt }.take(MAX_ENTRIES)

    val size: Int get() = entries.size

    fun isEmpty(): Boolean = entries.isEmpty()

    /**
     * Returns a new index with [entry] added, re-sorted and re-capped.
     *
     * If this pushes the index past [MAX_ENTRIES] the oldest shot is dropped,
     * not the newest: the cap exists to bound parse time and memory, and the
     * shot the user just took is the one they are most likely to want. A shot
     * dropped this way is not deleted from disk - only the index row goes.
     */
    fun add(entry: ShotEntry): ShotIndex = of(listOf(entry) + entries)

    /** Returns a new index without the row for [id]. Unknown ids are a no-op. */
    fun remove(id: String): ShotIndex = of(entries.filterNot { it.id == id })

    /**
     * Returns a new index with the row for [id] replaced by `transform(row)`.
     * Unknown ids are a no-op rather than an error: an edit screen can race a
     * delete, and the right outcome there is "the shot is gone", not a crash.
     */
    fun update(id: String, transform: (ShotEntry) -> ShotEntry): ShotIndex {
        if (entries.none { it.id == id }) return this
        return of(entries.map { row -> if (row.id == id) transform(row) else row })
    }

    fun find(id: String): ShotEntry? = entries.firstOrNull { it.id == id }

    /** The bare collection document: `{"entries":[...]}`. No schema version. */
    fun toJson(): String = "{\"entries\":" + entriesJson() + "}"

    /**
     * The `[...]` array alone, so [ShotStoreCodec] can wrap it in a versioned
     * envelope without serialising the rows twice or re-parsing its own output.
     */
    internal fun entriesJson(): String {
        val out = StringBuilder()
        out.append('[')
        for (i in entries.indices) {
            if (i > 0) out.append(',')
            out.append(entries[i].toJson())
        }
        out.append(']')
        return out.toString()
    }

    override fun toString(): String = "ShotIndex(size=$size)"

    companion object {

        /**
         * Hard cap on indexed shots. Chosen because the index is parsed and
         * rewritten whole on every save: at 2000 rows that is well under a
         * megabyte and a couple of milliseconds on a mid-range phone, and it
         * is far more than a phone gallery needs. Past the cap the oldest rows
         * fall out of the index (their files are left alone).
         */
        const val MAX_ENTRIES: Int = 2000

        /** The empty library, used for a first run or after an explicit reset. */
        val EMPTY: ShotIndex = ShotIndex(emptyList())

        /** Builds an index, applying the newest-first sort and the cap. */
        fun of(entries: List<ShotEntry>): ShotIndex = ShotIndex(entries)

        /** Parses `{"entries":[...]}`. Unknown sibling fields are ignored. */
        fun fromJson(text: String): ShotIndex = fromValue(JsonText.parse(text))

        /** Parses an index from an already-parsed JSON value. */
        internal fun fromValue(value: Any?): ShotIndex {
            val root = JsonText.asObject(value, WHAT)
            val raw = root["entries"]
                ?: throw ShotFormatException("$WHAT is missing required field \"entries\"")
            val list = raw as? List<*>
                ?: throw ShotFormatException(
                    "field \"entries\" must be a JSON array, found ${JsonText.describe(raw)}"
                )
            val rows = list.map { ShotEntry.fromValue(it) }
            return ShotIndex(rows)
        }

        private const val WHAT = "shot index"
    }
}
