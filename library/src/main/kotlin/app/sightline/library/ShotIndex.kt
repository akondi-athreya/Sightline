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
 *
 * ## Eviction is recorded, not silent
 *
 * The cap has to exist - the whole document is parsed and rewritten on every
 * save - but a row that leaves the index must not simply vanish, because a row
 * is the only thing that makes the master JPEG in `filesDir/originals`
 * deletable: [ShotStore.deleteShot] finds the file *through* the row. A row
 * dropped without a record is a photo the app can never show and never remove,
 * which is precisely how the unreclaimable-storage defect was fed from a second
 * direction.
 *
 * So [evicted] carries every row the cap pushed out, and [ShotStore] deletes
 * the payload files for those rows as soon as it has persisted the index that
 * dropped them. The alternative - growing the cap - was rejected because it
 * does not fix anything, it postpones the same eviction by a few hundred shots
 * while making every save slower; the cap is what bounds parse time and memory,
 * and an unbounded library would eventually be a several-megabyte document
 * rewritten on every shutter press. Refusing the add instead was rejected for
 * the opposite reason: the shot being added is the one the user just took, and
 * refusing to index it loses the newest photo to protect the oldest.
 */
class ShotIndex private constructor(
    raw: List<ShotEntry>,
    previouslyEvicted: List<ShotEntry> = emptyList(),
) {

    /** Rows sorted newest-first. The cap is applied to [entries], never to this. */
    private val sorted: List<ShotEntry> = raw.sortedByDescending { it.capturedAt }

    /**
     * All rows, newest first, at most [MAX_ENTRIES] of them.
     *
     * Sorted by [ShotEntry.capturedAt] descending. Kotlin's sort is stable, so
     * rows captured in the same millisecond keep their existing relative order
     * and a load followed by a save does not shuffle the file.
     */
    val entries: List<ShotEntry> = sorted.take(MAX_ENTRIES)

    /**
     * Rows that [MAX_ENTRIES] pushed out of [entries] and that have not been
     * reclaimed yet, oldest last.
     *
     * Their payload files are still on disk. [ShotStore] deletes them right
     * after it commits the index that dropped them, and clears this list with
     * [clearedEvictions] so the same file is never deleted twice. A standalone
     * user of this class that ignores [evicted] gets the old behaviour: the rows
     * are gone from the index and their files are left alone.
     */
    val evicted: List<ShotEntry> = previouslyEvicted + sorted.drop(MAX_ENTRIES)

    val size: Int get() = entries.size

    fun isEmpty(): Boolean = entries.isEmpty()

    /** True when rows have been dropped and their files are still to be reclaimed. */
    val hasEvictions: Boolean get() = evicted.isNotEmpty()

    /**
     * Returns a new index with [entry] added, re-sorted and re-capped.
     *
     * If this pushes the index past [MAX_ENTRIES] the oldest shot is dropped,
     * not the newest: the cap exists to bound parse time and memory, and the
     * shot the user just took is the one they are most likely to want. The
     * dropped rows are reported in [evicted] rather than discarded, so the
     * caller can reclaim their files - dropping the row alone leaves a photo
     * that nothing can find and nothing can delete.
     */
    fun add(entry: ShotEntry): ShotIndex = ShotIndex(listOf(entry) + entries, evicted)

    /** Returns a new index without the row for [id]. Unknown ids are a no-op. */
    fun remove(id: String): ShotIndex = withRows(entries.filterNot { it.id == id })

    /**
     * Returns a new index with the row for [id] replaced by `transform(row)`.
     * Unknown ids are a no-op rather than an error: an edit screen can race a
     * delete, and the right outcome there is "the shot is gone", not a crash.
     */
    fun update(id: String, transform: (ShotEntry) -> ShotEntry): ShotIndex {
        if (entries.none { it.id == id }) return this
        return withRows(entries.map { row -> if (row.id == id) transform(row) else row })
    }

    fun find(id: String): ShotEntry? = entries.firstOrNull { it.id == id }

    /**
     * A copy with the same rows and an empty [evicted] list, for a caller that
     * has already deleted the payloads of the evicted rows.
     *
     * Without this, an index held in memory after reclaiming would hand the
     * same rows to the next caller and delete files that are already gone.
     */
    fun clearedEvictions(): ShotIndex = ShotIndex(entries)

    fun toJson(): String = "{\"entries\":" + entriesJson() + "}"

    /**
     * The `[...]` array alone, so [ShotStoreCodec] can wrap it in a versioned
     * envelope without serialising the rows twice or re-parsing its own output.
     *
     * Only [entries] is serialised. [evicted] is deliberately not persisted: a
     * row that is out of the index is not part of the library, and a file whose
     * payload could not be deleted at reclaim time is picked up by the retention
     * sweep instead, which is the component that owns "files with no row".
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

    override fun toString(): String =
        "ShotIndex(size=$size, evicted=${evicted.size})"

    /** Rebuilds from [rows], keeping the pending eviction record. */
    private fun withRows(rows: List<ShotEntry>): ShotIndex = ShotIndex(rows, evicted)

    companion object {

        /**
         * Hard cap on indexed shots. Chosen because the index is parsed and
         * rewritten whole on every save: at 2000 rows that is well under a
         * megabyte and a couple of milliseconds on a mid-range phone, and it
         * is far more than a phone gallery needs. Past the cap the oldest rows
         * fall out of the index, are reported through [evicted], and their
         * master files are deleted - not orphaned.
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
