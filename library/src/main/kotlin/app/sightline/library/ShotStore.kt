package app.sightline.library

import java.io.File
import java.util.UUID

/**
 * The file-system side of the library, reduced to the four operations the
 * store needs so that the store can be tested on a plain JVM with no Android
 * runtime and no real disk.
 *
 * Implementations are expected to be the only thing in the app that touches
 * these paths. [write] must create the parent directories when they are
 * missing, and [rename] must be the platform's atomic replace on the same
 * file system (`File.renameTo` / `Files.move`), not a copy-and-delete.
 */
interface FileGateway {

    /** Returns the file's text, or null when it does not exist. */
    fun read(path: String): String?

    /** Writes [text] to [path], creating parent directories as needed. */
    fun write(path: String, text: String)

    /** Deletes [path]. Returns true when something was deleted. */
    fun delete(path: String): Boolean

    /**
     * Lists the names directly inside [dir], without paths. Returns an empty
     * list when the directory does not exist, rather than throwing: a missing
     * directory is the normal state on a first run.
     */
    fun list(dir: String): List<String>

    /**
     * The metadata the retention sweep needs, or null when it cannot be read.
     *
     * This is a *defaulted* operation, unlike the five above, because the sweep is the only
     * caller and a store that never sweeps must keep working. The default returns null, and
     * null means "unknown", which [ShotStore.sweepOrphans] treats as "keep the file". That
     * default is deliberately the one that cannot delete a photo: a gateway written before
     * this method existed keeps every master rather than silently reclaiming all of them.
     */
    fun stat(path: String): FileStat? = null

    /**
     * Atomically replaces [to] with the contents of [from].
     *
     * This is not one of the four operations the store was specified with, and
     * it is here because those four cannot express an atomic replace: read,
     * write and delete compose into copy-then-delete, which leaves a window
     * where the destination is truncated or half-written. A crash in that
     * window loses every edit in the index, which is the exact failure the
     * store exists to prevent. Rename is the only primitive with the right
     * guarantee, so it is part of the contract rather than a helper.
     *
     * Returns true when the replacement happened.
     */
    fun rename(from: String, to: String): Boolean
}

/**
 * What the retention sweep needs to know about one path, and nothing else.
 *
 * @property isDirectory true when the path is a directory. The sweep skips directories: a
 *   thumbnail subdirectory inside the masters tree is not a master, and deleting it would be a
 *   surprise the caller never asked for.
 * @property sizeBytes the file's length, used only to report how much the sweep reclaimed.
 * @property lastModifiedMs the file's mtime in epoch milliseconds, or null when it cannot be
 *   read. Null is the safe value: the sweep keeps a file whose age it cannot establish.
 */
data class FileStat(
    val isDirectory: Boolean,
    val sizeBytes: Long,
    val lastModifiedMs: Long?,
)

/** Thrown when the store cannot complete a file operation it needs to. */
class ShotStoreException(message: String) : Exception(message)

/**
 * Thrown by every mutating call while the store is blocked after finding an
 * unreadable index. See [ShotStore] for the policy; the short version is that
 * the store refuses to write over an index it could not read.
 */
class CorruptIndexException(message: String) : Exception(message)

/** The outcome of [ShotStore.load]. */
sealed class ShotLoadResult {

    /** The index was read, or the library legitimately does not exist yet. */
    data class Loaded(val index: ShotIndex) : ShotLoadResult()

    /**
     * The index file exists but cannot be read.
     *
     * @property reason what was wrong, for a log line or a user-facing message.
     * @property quarantinePath where the unreadable bytes were copied, or null
     *   if even the copy failed. The original is never deleted or rewritten.
     */
    data class Corrupt(val reason: String, val quarantinePath: String?) : ShotLoadResult()
}

/**
 * Reads and writes the shot library: a versioned JSON index in [indexDir] and
 * the private master photos in [originalsDir].
 *
 * ## Atomic writes
 *
 * `save` writes the complete new document to `<index>.tmp`, then renames it
 * over `<index>`. It never opens the live index for writing, so at every
 * instant the live file is either the previous complete document or the new
 * complete document - there is no moment where it is half of either. A crash
 * before the rename leaves the old index untouched and a stray `.tmp` behind;
 * a crash during the rename is resolved by the file system's own atomicity.
 *
 * The alternative, writing the index in place, fails exactly when it matters:
 * a process kill mid-write truncates the file, and a truncated index is every
 * edit the user has ever made. That is why the temporary file exists and why
 * [FileGateway.rename] is a required operation rather than a convenience.
 *
 * In-memory state only advances after the rename succeeds ([commit]), so a
 * failed save leaves the store and the disk agreeing rather than the store
 * holding edits that were never persisted.
 *
 * ## Corrupt-index policy
 *
 * If the index file exists but cannot be **read or parsed**, [load] returns
 * [ShotLoadResult.Corrupt] and the store enters a blocked state. "Cannot be read
 * or parsed" is deliberately broader than "threw [ShotFormatException]": an
 * [java.io.IOException] from the initial read, and an [Error] raised by the
 * recursive JSON parser on a pathologically nested document
 * ([StackOverflowError]), both mean the bytes on disk are not knowable to this
 * process, and a stale in-memory index plus one save destroys them just as
 * surely as an empty one does. [load] therefore catches [Throwable] at that
 * boundary and never re-throws.
 *
 *  - the bad bytes are copied to `<index>.corrupt-<timestamp>` so the user can
 *    still be offered a recovery path, and the original file is left exactly
 *    as it was;
 *  - [save], [addShot] and [deleteShot] throw [CorruptIndexException] instead
 *    of doing anything;
 *  - the store never presents itself as an empty library, because an empty
 *    library plus one save is precisely how a corrupt index becomes a deleted
 *    index: the app would open, look empty, and the first new shot would write
 *    a fresh one-entry index over the user's entire history.
 *
 * Recovery is explicit and only explicit: [discardCorruptIndex] is the one
 * call that clears the block, and it deletes the unreadable index. A missing
 * index file is not corruption - it is a first run, and it loads as an empty
 * library that can be written immediately.
 *
 * All methods are single-threaded; call them from one dispatcher.
 */
class ShotStore(
    private val gateway: FileGateway,
    val indexDir: String,
    val originalsDir: String,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {

    /** Full path of the index document. */
    val indexPath: String get() = joinPath(indexDir, INDEX_FILE_NAME)

    private var loaded: ShotIndex? = null
    private var blockedReason: String? = null

    /** Monotonic part of a quarantine name; see [nextQuarantinePath]. */
    private var quarantineSequence: Int = 0

    /**
     * Reads the index from disk.
     *
     * A save that died before its rename leaves `<index>.tmp` behind; that file
     * is never read (it may be half-written and it was never committed), and it
     * is removed here so it cannot accumulate or be mistaken for data.
     */
    fun load(): ShotLoadResult {
        discardAbandonedTemporaries()

        // L-4. The read is inside the guard, not before it. "The index exists but
        // I could not read it" (EIO, storage unmounted mid-session, a race with a
        // cleaner) is the same threat as a parse failure: the store would keep the
        // previous in-memory index, stay writable, and the next addShot would
        // rewrite the file from that older snapshot - silently discarding
        // everything the file held that memory did not.
        val raw = try {
            gateway.read(indexPath)
        } catch (failure: Throwable) {
            return quarantine(null, "the shot index could not be read: ${describe(failure)}")
        }
        if (raw == null) {
            // No index file: a first run, or the app's data was cleared. There
            // are no edits to protect, so an empty library is the truth here.
            loaded = ShotIndex.EMPTY
            blockedReason = null
            return ShotLoadResult.Loaded(ShotIndex.EMPTY)
        }

        // L-3. `Throwable`, not `ShotFormatException`. The JSON parser is
        // recursive (readValue -> readArray -> readValue), so a corrupt document
        // nested deeply enough - 200,000 `[` is enough - raises StackOverflowError,
        // which is an Error and used to fly straight past this catch. The store
        // was then left writable holding the previous index, and the next save
        // overwrote the user's file with it. Anything that is not a clean decode
        // blocks the store.
        val decoded = try {
            ShotStoreCodec.decode(raw)
        } catch (failure: Throwable) {
            return quarantine(raw, describe(failure))
        }

        loaded = decoded
        blockedReason = null
        return ShotLoadResult.Loaded(decoded)
    }

    /** The current index. Throws if [load] has not succeeded. */
    fun index(): ShotIndex = requireWritable()

    /** True while the store is blocked after an unreadable index. */
    fun isBlocked(): Boolean = blockedReason != null

    /** The reason the store is blocked, or null when it is not. */
    fun blockedReason(): String? = blockedReason

    /** Writes the current index atomically. Returns it unchanged. */
    fun save(): ShotIndex {
        val current = requireWritable()
        commit(current)
        return current
    }

    /**
     * Adds [entry] and persists it. Returns the entry.
     *
     * The in-memory index is replaced only after the file write succeeds, so a
     * failed save cannot leave the app showing a shot that is not on disk.
     *
     * If the add pushed the oldest rows past [ShotIndex.MAX_ENTRIES], their
     * master files are deleted here, immediately after the commit. Doing it in
     * this order is the same trade [deleteShot] makes: an index row without its
     * file is a broken cell in the grid, while a file without its row is only
     * wasted space, and the retention sweep is the component that reclaims
     * wasted space. The eviction record is then cleared so a later save cannot
     * hand the same paths to the file system again.
     */
    fun addShot(entry: ShotEntry): ShotEntry {
        val current = requireWritable()
        val updated = current.add(entry)
        commit(updated)
        val evicted = updated.evicted
        if (evicted.isNotEmpty()) {
            for (row in evicted) {
                row.ownedPaths.forEach { deleteOwnedFile(it) }
            }
            loaded = updated.clearedEvictions()
        }
        return entry
    }

    /**
     * Changes one row and persists it, then deletes the files the row no longer owns. Returns the
     * new row, or null when [id] is gone.
     */
    fun updateShot(id: String, transform: (ShotEntry) -> ShotEntry): ShotEntry? {
        val current = requireWritable()
        val before = current.find(id) ?: return null
        val after = transform(before)
        commit(current.update(id) { after })
        (before.ownedPaths - after.ownedPaths.toSet()).forEach { deleteOwnedFile(it) }
        return after
    }

    /**
     * Removes a shot: its index row, its private original and its thumbnail.
     * Returns false when [id] is not in the index.
     *
     * The gallery copy is never touched. It is the user's own file in their own
     * gallery - deleting a shot from the app's library is not the same act as
     * deleting the photo, and an app that silently removes photos from the
     * gallery is one users uninstall. [ShotEntry.galleryUri] is a `content://`
     * URI that this store deliberately never passes to [FileGateway.delete],
     * and the store additionally refuses any path that is not inside
     * [originalsDir], so a corrupted or hand-edited row cannot point the
     * delete at a file the library does not own. Thumbnails therefore live
     * inside the private originals tree (a subdirectory is fine).
     *
     * "Inside" is decided on canonicalised paths, not on string prefixes: see
     * [isInside]. A row holding `<originalsDir>/../index/other.jpg` resolves
     * outside the tree and is refused.
     *
     * The index is committed before the payload files are deleted: if the
     * process dies in between, the result is an orphaned photo with no index
     * row, which wastes space but is recoverable. The reverse order would leave
     * an index row pointing at a file that no longer exists, which is a broken
     * shot in the grid.
     */
    fun deleteShot(id: String): Boolean {
        val current = requireWritable()
        val entry = current.find(id) ?: return false

        commit(current.remove(id))

        entry.ownedPaths.forEach { deleteOwnedFile(it) }
        return true
    }

    /**
     * Reclaims the private masters that no index row can ever reach again.
     *
     * ## Why this exists
     *
     * Every capture writes a full-resolution JPEG into `filesDir/originals` and publishing never
     * removes it - by design, because the recipe model replays edits from that file. The only
     * deleter was [deleteShot], which needs an index row. Anything that loses its row therefore
     * loses its only route to deletion: a capture that was interrupted between the file write and
     * the `addShot`, a row dropped by [ShotIndex.MAX_ENTRIES], a row whose file could not be
     * removed at reclaim time, and every capture taken by a build that never constructed this
     * store at all. At 3-6 MB per shot that is roughly a gigabyte of storage the user cannot see
     * and cannot reclaim without clearing app data, which is the defect this method closes.
     *
     * ## What it deletes, and what it refuses to delete
     *
     * A file goes only when **all three** of these hold: the index does not reference it, its
     * mtime is known, and it is older than [graceMs]. The decision itself is the pure function
     * [orphansToDelete] so it can be tested without a file system; this method only lists, stats
     * and deletes.
     *
     *  - **The grace period exists for the in-flight capture.** A capture writes the master and
     *    only then does the caller index it. In between, the file is genuinely unreferenced, and a
     *    sweep that deleted it would destroy the photo the user just took. The window also covers
     *    the publish, which reads the master after the index write in some call orders. It is
     *    measured from the file's mtime rather than from the index, because the index write can be
     *    arbitrarily late (a process death between the two is one of the cases being repaired).
     *  - **A file with no mtime is kept.** Null means the store could not read the timestamp -
     *    an unreadable inode, a gateway that does not implement [FileGateway.stat], a filesystem
     *    that reports 0. An unknown age is not evidence of staleness, and the cost of being wrong
     *    is asymmetric: keeping a stale JPEG wastes a few megabytes, deleting a fresh one destroys
     *    a photograph.
     *  - **A blocked store does not sweep.** After [ShotLoadResult.Corrupt] the index is unknown,
     *    so *every* master would look unreferenced and the sweep would delete the entire library.
     *    Nothing is deleted and the report says why.
     *  - **A store that has not loaded does not sweep.** Same reasoning: no index, no reference set.
     *
     * The reference set is matched on the *file name* inside [originalsDir], because that is the
     * only key the two sides share: a row stores an absolute [ShotEntry.originalPath], and a
     * master's name is unique by construction (the capture path claims it with `createNewFile`).
     * Thumbnails are included in the reference set for the same reason - they live inside the
     * masters tree, and a thumbnail whose shot is still in the library must not be swept.
     *
     * Idempotent by construction: it deletes files, not rows, so a second call over the same
     * directory finds nothing that the first call left behind.
     *
     * @param nowMs the clock to measure the grace period against. Injectable so a test can place
     *   files on either side of the boundary without waiting a day.
     * @param graceMs how old an unreferenced master must be before it may be deleted.
     * @param log sink for the one-line summary. Defaults to null (no logging) because `:library`
     *   has no Android dependency and therefore no `Log`; callers pass `Log::i`-style adapters.
     */
    fun sweepOrphans(
        nowMs: Long = clock(),
        graceMs: Long = DEFAULT_ORPHAN_GRACE_MS,
        log: ((String) -> Unit)? = null,
    ): OrphanSweepReport {
        val blocked = blockedReason
        if (blocked != null) {
            val report = OrphanSweepReport.skipped(
                referenced = 0,
                reason = "the shot index is unreadable, so no file can be proven unreferenced: " +
                    blocked,
            )
            log?.invoke(report.summary)
            return report
        }
        val current = loaded
        if (current == null) {
            val report = OrphanSweepReport.skipped(
                referenced = 0,
                reason = "the shot index has not been loaded, so there is no reference set",
            )
            log?.invoke(report.summary)
            return report
        }

        val referenced = referencedFileNames(current)
        val names = try {
            gateway.list(originalsDir)
        } catch (failure: Throwable) {
            val report = OrphanSweepReport.skipped(
                referenced = referenced.size,
                reason = "the masters directory could not be listed: ${describe(failure)}",
            )
            log?.invoke(report.summary)
            return report
        }

        val candidates = ArrayList<OrphanCandidate>(names.size)
        for (name in names) {
            val path = joinPath(originalsDir, name)
            val stat = try {
                gateway.stat(path)
            } catch (failure: Throwable) {
                // Unreadable metadata is "unknown age", which [orphansToDelete] keeps.
                null
            }
            if (stat != null && stat.isDirectory) continue
            candidates.add(
                OrphanCandidate(
                    id = name,
                    path = path,
                    sizeBytes = stat?.sizeBytes ?: 0L,
                    lastModifiedMs = stat?.lastModifiedMs,
                )
            )
        }

        val doomed = orphansToDelete(candidates, referenced, nowMs, graceMs)
        var deleted = 0
        var bytesReclaimed = 0L
        var failed = 0
        for (candidate in doomed) {
            val removed = try {
                gateway.delete(candidate.path)
            } catch (failure: Throwable) {
                false
            }
            if (removed) {
                deleted++
                bytesReclaimed += candidate.sizeBytes
            } else {
                failed++
            }
        }

        val report = OrphanSweepReport(
            referenced = referenced.size,
            examined = candidates.size,
            deleted = deleted,
            bytesReclaimed = bytesReclaimed,
            failed = failed,
            skippedReason = null,
        )
        log?.invoke(report.summary)
        return report
    }

    /**
     * The file names inside [originalsDir] that [index] still points at: every original and every
     * thumbnail. Names, not ids, because a row records an absolute path and the sweep lists a
     * directory; the name is the only join key the two sides share.
     */
    private fun referencedFileNames(index: ShotIndex): Set<String> {
        val names = LinkedHashSet<String>(index.size * 2)
        for (row in index.entries) {
            row.ownedPaths.forEach { names.add(nameOf(it)) }
        }
        return names
    }

    /** The last segment of [path], tolerating a trailing separator. */
    private fun nameOf(path: String): String {
        val trimmed = path.trimEnd('/')
        val index = trimmed.lastIndexOf('/')
        return if (index < 0) trimmed else trimmed.substring(index + 1)
    }

    /**
     * The explicit recovery path after [ShotLoadResult.Corrupt]: deletes the
     * unreadable index and starts an empty library.
     *
     * Only call this after the user has been told what is being discarded and
     * has agreed - the quarantined copy from the failed load is the only
     * remaining record of their edits.
     *
     * Returns false when the store was not blocked.
     */
    fun discardCorruptIndex(): Boolean {
        if (blockedReason == null) return false
        gateway.delete(indexPath)
        loaded = ShotIndex.EMPTY
        blockedReason = null
        return true
    }

    private fun requireWritable(): ShotIndex {
        val reason = blockedReason
        if (reason != null) throw CorruptIndexException(reason)
        return loaded ?: throw ShotStoreException(
            "load() must succeed before the shot library can be read or written"
        )
    }

    private fun commit(updated: ShotIndex) {
        atomicWrite(ShotStoreCodec.encode(updated))
        loaded = updated
    }

    /**
     * Writes [text] to `<index>.tmp` and renames it into place. See the class
     * KDoc for why the live file is never opened for writing.
     */
    private fun atomicWrite(text: String) {
        val temporary = indexPath + TEMP_SUFFIX
        gateway.write(temporary, text)

        val replaced = gateway.rename(temporary, indexPath)
        if (!replaced) {
            gateway.delete(temporary)
            throw ShotStoreException(
                "could not replace the shot index at $indexPath; the previous index is unchanged"
            )
        }
    }

    private fun deleteOwnedFile(path: String) {
        if (!isInside(path, originalsDir)) return
        gateway.delete(path)
    }

    private fun discardAbandonedTemporaries() {
        // Best effort housekeeping. A directory that cannot be listed or a stray
        // file that cannot be removed is not a reason to refuse to load the
        // index: the temporary is never read, so leaving it is harmless.
        val names = try {
            gateway.list(indexDir)
        } catch (failure: Throwable) {
            return
        }
        for (name in names) {
            if (name.endsWith(TEMP_SUFFIX)) {
                try {
                    gateway.delete(joinPath(indexDir, name))
                } catch (failure: Throwable) {
                    // Ignored on purpose; see above.
                }
            }
        }
    }

    /**
     * Copies the unreadable bytes aside and blocks the store. The original is
     * left untouched: it is the only copy of the user's edits, and a failed
     * load is not permission to modify it.
     *
     * [raw] is null when the bytes could not be read at all (L-4); there is
     * nothing to copy then, and the store blocks anyway.
     *
     * The copy's name carries a monotonic counter as well as the clock, because
     * two failures inside the same millisecond used to resolve to the same path
     * and the second copy destroyed the first - which is the record of the
     * user's edits that this whole mechanism exists to preserve (L-5).
     */
    private fun quarantine(raw: String?, reason: String): ShotLoadResult {
        var note = reason
        var quarantinePath: String? = null
        if (raw != null) {
            val destination = nextQuarantinePath()
            try {
                gateway.write(destination, raw)
                quarantinePath = destination
            } catch (failure: Throwable) {
                // Best effort: the store still refuses to write, the user just
                // cannot be offered the original bytes from a copy. The failure is
                // reported in the reason rather than swallowed.
                note = "$reason (quarantine copy failed: ${describe(failure)})"
            }
        }
        loaded = null
        blockedReason = note
        return ShotLoadResult.Corrupt(note, quarantinePath)
    }

    /**
     * A quarantine path that no existing file occupies. The clock keeps copies
     * sortable, the counter keeps them distinct within a millisecond, and the
     * existence check keeps them distinct across process restarts.
     */
    private fun nextQuarantinePath(): String {
        var attempt = 0
        while (attempt < MAX_QUARANTINE_ATTEMPTS) {
            val candidate = indexPath + CORRUPT_SUFFIX + clock() + "-" + quarantineSequence
            quarantineSequence++
            attempt++
            if (isUnoccupied(candidate)) return candidate
        }
        // Every counter-suffixed candidate was taken, or could not be probed:
        // fall back to a random suffix so two records still cannot collide.
        return indexPath + CORRUPT_SUFFIX + clock() + "-" + UUID.randomUUID()
    }

    /** True when nothing is stored at [path]; an unreadable path counts as occupied. */
    private fun isUnoccupied(path: String): Boolean =
        try {
            gateway.read(path) == null
        } catch (failure: Throwable) {
            false
        }

    /** Names a failure for a log line without ever losing the class of an [Error]. */
    private fun describe(failure: Throwable): String {
        val message = failure.message
        return when {
            failure is ShotFormatException && message != null -> message
            message != null -> "${failure.javaClass.simpleName}: $message"
            else -> failure.javaClass.simpleName
        }
    }

    companion object {

        /** Name of the index document inside [indexDir]. */
        const val INDEX_FILE_NAME: String = "shot-index.json"

        /** Suffix of the in-flight write. Never read, never trusted. */
        const val TEMP_SUFFIX: String = ".tmp"

        /** Suffix of a quarantine copy taken from an unreadable index. */
        const val CORRUPT_SUFFIX: String = ".corrupt-"

        /**
         * How old an unreferenced master must be before [ShotStore.sweepOrphans] may delete it.
         *
         * 24 hours, and the number is a deliberate compromise between two harms.
         *
         * Too short and the sweep eats a live capture. A master is written before it is indexed,
         * and on a slow device with the app backgrounded the gap between the two can be seconds to
         * minutes, not milliseconds; the window also has to survive the publish, which reads the
         * master after the index write in some call orders, and a process that is killed between
         * the write and the index and only restarted the next morning.
         *
         * Too long and the directory keeps growing, which is the defect being fixed. A day bounds
         * it at roughly one day of shooting rather than at every photo the install has ever taken,
         * and it leaves a user whose Android 9 gallery publish failed a full day in which the only
         * copy of their photo is still on the device.
         */
        const val DEFAULT_ORPHAN_GRACE_MS: Long = 24L * 60L * 60L * 1000L

        /** How many counter-suffixed names [nextQuarantinePath] will try before randomising. */
        private const val MAX_QUARANTINE_ATTEMPTS = 64

        internal fun joinPath(dir: String, name: String): String {
            val trimmed = dir.trimEnd('/')
            return "$trimmed/$name"
        }

        /**
         * True when [path] names a file strictly inside [dir].
         *
         * This guard is the last line of defence for a row that is corrupt or
         * hand-edited, so it must not be a string comparison. The shipped version
         * was a raw prefix test, and a raw prefix test never resolves `..`:
         * `<originalsDir>/../index/other.jpg` starts with the directory and its
         * next character is `/`, so it passed, and the file system then resolved
         * the `..` and deleted a file outside the library.
         *
         * The rules, in order:
         *
         *  - a URI (`content://`, `file://`, anything with a scheme) is not a
         *    path this store owns, so it is refused outright;
         *  - a relative path is refused: it would be resolved against the
         *    process working directory, which is not a place this store knows;
         *  - a path with a `.` or `..` segment, or with a percent-encoded
         *    traversal (`%2e`, `%2f`), is refused rather than interpreted. This
         *    store never generates such a name, so its presence means the row was
         *    edited by something other than this class;
         *  - both sides are then canonicalised with [File.canonicalPath], and the
         *    canonical path must be a strict descendant of the canonical
         *    directory: it must start with `<dir>/` and have at least one
         *    non-empty segment after it. That last clause is what stops
         *    `originalsDir + "/"` - the directory itself - from being handed to
         *    [FileGateway.delete].
         */
        internal fun isInside(path: String, dir: String): Boolean {
            if (path.isBlank() || dir.isBlank()) return false
            if (path.contains("://")) return false
            if (!File(path).isAbsolute) return false
            if (hasTraversalSegment(path)) return false

            val parent = canonicalOrNull(dir) ?: return false
            val resolved = canonicalOrNull(path) ?: return false

            val prefix = parent + File.separator
            if (!resolved.startsWith(prefix)) return false
            val remainder = resolved.substring(prefix.length)
            return remainder.isNotEmpty() &&
                remainder != "." &&
                remainder != ".." &&
                !remainder.endsWith(File.separator)
        }

        /** A `.`/`..` segment, or a percent-encoded one, in the raw path text. */
        private fun hasTraversalSegment(path: String): Boolean {
            val lowered = path.lowercase()
            if (lowered.contains("%2e") || lowered.contains("%2f") || lowered.contains("%5c")) {
                return true
            }
            for (segment in path.split('/')) {
                if (segment == "." || segment == "..") return true
            }
            return false
        }

        private fun canonicalOrNull(path: String): String? =
            try {
                File(path).canonicalPath
            } catch (failure: Exception) {
                null
            }
    }
}

/**
 * One entry in the private masters directory, as the retention sweep sees it.
 *
 * A plain value so the delete decision can be a pure function: [ShotStore.sweepOrphans] reads the
 * directory and builds these, [orphansToDelete] decides, and the store then deletes. Nothing in the
 * decision touches a file system, which is what lets the boundary cases be tested exactly instead
 * of approximately.
 *
 * @property id the file's name inside the masters directory. This is the join key against the
 *   index: a row records an absolute [ShotEntry.originalPath], and the capture path guarantees the
 *   name is unique (`createNewFile` claims it), so the name identifies the file on both sides.
 * @property path the absolute path to delete, when the decision says delete.
 * @property sizeBytes the file's length, carried only so the sweep can report bytes reclaimed.
 * @property lastModifiedMs the file's mtime in epoch milliseconds, or null when it could not be
 *   read. Null is not "zero" and not "very old": see [orphansToDelete].
 */
data class OrphanCandidate(
    val id: String,
    val path: String,
    val sizeBytes: Long,
    val lastModifiedMs: Long?,
) {
    companion object {

        /**
         * Builds a candidate from a file, leaving [lastModifiedMs] null when the file system
         * reports nothing usable.
         *
         * `File.lastModified()` answers 0 for "unknown", which would otherwise be read as 1970 and
         * make every unreadable file look ancient - the one reading that deletes photographs.
         */
        fun of(file: File): OrphanCandidate {
            val isFile = file.isFile
            val stamp = file.lastModified()
            return OrphanCandidate(
                id = file.name,
                path = file.absolutePath,
                sizeBytes = if (isFile) file.length() else 0L,
                lastModifiedMs = if (stamp > 0L) stamp else null,
            )
        }
    }
}

/**
 * The retention rule, as a pure function: which of [files] may be deleted.
 *
 * A file is returned only when it is **not** in [referencedIds] **and** its timestamp is known
 * **and** it is strictly older than the grace window. Everything else is kept, and the two "keep"
 * rules that look like they could go the other way are the whole point of this function:
 *
 *  - **An unreferenced file inside the grace window is kept.** A capture writes its master and
 *    only then hands it to the library to index. During that gap the file is genuinely
 *    unreferenced, so "unreferenced" alone is not evidence that nothing wants it. The grace period
 *    is the width of that gap plus a wide margin for a slow device, a backgrounded app and a
 *    process that died between the write and the index.
 *  - **A file with a null timestamp is kept.** Null means the age could not be established - an
 *    unreadable inode, a gateway with no `stat`, a file system that reports 0. An unknown age is
 *    not proof of staleness. The two mistakes are not symmetric: keeping a stale JPEG costs a few
 *    megabytes, deleting a photograph costs the photograph, and the photograph is the product.
 *
 * A file whose timestamp is in the future (a clock that moved backwards, a file copied from another
 * device) is also kept, for the same reason: it cannot be shown to be old.
 *
 * @param files what the masters directory contains.
 * @param referencedIds names the index still points at. Anything in here is never returned, no
 *   matter how old it is: a referenced master is the file an edit replays from.
 * @param nowMs the current time in epoch milliseconds, passed in rather than read so the boundary
 *   is testable.
 * @param graceMs the width of the window. Negative values are treated as zero, because a negative
 *   window would mean "delete files from the future" and no caller means that.
 */
fun orphansToDelete(
    files: List<OrphanCandidate>,
    referencedIds: Set<String>,
    nowMs: Long,
    graceMs: Long,
): List<OrphanCandidate> {
    val effectiveGrace = if (graceMs < 0L) 0L else graceMs
    val cutoff = nowMs - effectiveGrace
    val doomed = ArrayList<OrphanCandidate>(files.size)
    for (candidate in files) {
        if (candidate.id in referencedIds) continue
        val stamp = candidate.lastModifiedMs ?: continue
        if (stamp <= 0L) continue
        // Strictly older than the window: a file exactly graceMs old is still inside it, so the
        // boundary is the last instant at which a live capture could still be waiting to be
        // indexed rather than the first instant at which it is certainly abandoned.
        if (stamp < cutoff) doomed.add(candidate)
    }
    return doomed
}

/**
 * What one [ShotStore.sweepOrphans] call did.
 *
 * A value rather than a log line because "how much did this reclaim" is the only observable the
 * fix has: the leak is invisible to the user by definition, so the numbers have to be reported by
 * something. [summary] is the line to hand to a logger.
 *
 * @property referenced how many distinct file names the index still points at.
 * @property examined how many files the sweep looked at.
 * @property deleted how many it removed.
 * @property bytesReclaimed the sum of the deleted files' sizes.
 * @property failed how many deletions the file system refused.
 * @property skippedReason non-null when the sweep deliberately did nothing, and why.
 */
data class OrphanSweepReport(
    val referenced: Int,
    val examined: Int,
    val deleted: Int,
    val bytesReclaimed: Long,
    val failed: Int,
    val skippedReason: String?,
) {

    /** True when the sweep actually looked at the directory. */
    val ran: Boolean get() = skippedReason == null

    /** The one line worth logging. */
    val summary: String
        get() {
            val reason = skippedReason
            if (reason != null) {
                return "Orphan sweep skipped: $reason"
            }
            return "Orphan sweep: examined=$examined referenced=$referenced deleted=$deleted " +
                "bytesReclaimed=$bytesReclaimed failed=$failed"
        }

    companion object {

        /** A sweep that did not run. Nothing was examined and nothing was deleted. */
        fun skipped(referenced: Int, reason: String): OrphanSweepReport = OrphanSweepReport(
            referenced = referenced,
            examined = 0,
            deleted = 0,
            bytesReclaimed = 0L,
            failed = 0,
            skippedReason = reason,
        )
    }
}

/**
 * A [FileGateway] over the real file system, so the store can actually be constructed.
 *
 * This exists because the audit's finding was not "the store is wrong" - it is careful and well
 * tested - but "nothing in the app ever constructs it", which meant no shot was ever indexed and
 * no master was ever deleted. A store with no production implementation of its gateway cannot be
 * instantiated at all, so the retention policy in [ShotStore.sweepOrphans] could not run even if
 * somebody called it. This is the missing half.
 *
 * Everything here is `java.io`, which is on the JVM and on Android, so `:library` keeps its
 * no-Android-dependency property and the same class is what a unit test exercises.
 *
 * @param statReader reads metadata for [FileGateway.stat]. Injectable so a test can simulate an
 *   unreadable timestamp without an unreadable file system.
 */
class FileSystemGateway(
    private val statReader: (File) -> FileStat? = ::readStat,
) : FileGateway {

    override fun read(path: String): String? {
        val file = File(path)
        return if (file.isFile) file.readText() else null
    }

    override fun write(path: String, text: String) {
        val file = File(path)
        file.parentFile?.mkdirs()
        file.writeText(text)
    }

    override fun delete(path: String): Boolean = File(path).delete()

    override fun list(dir: String): List<String> = File(dir).list()?.toList() ?: emptyList()

    /**
     * `File.renameTo`, which on Linux and Android is `rename(2)`: it replaces the destination
     * atomically and leaves either the old file or the new one, never a mixture. That is the
     * guarantee [ShotStore.atomicWrite] depends on, so it is not implemented as copy-then-delete.
     */
    override fun rename(from: String, to: String): Boolean = File(from).renameTo(File(to))

    override fun stat(path: String): FileStat? = statReader(File(path))

    private companion object {

        /** Reads [FileStat] from the real file system; null when the path does not exist. */
        fun readStat(file: File): FileStat? {
            if (!file.exists()) return null
            val stamp = file.lastModified()
            return FileStat(
                isDirectory = file.isDirectory,
                sizeBytes = if (file.isFile) file.length() else 0L,
                lastModifiedMs = if (stamp > 0L) stamp else null,
            )
        }
    }
}
