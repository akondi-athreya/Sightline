package app.sightline.library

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
 * If the index file exists but cannot be parsed, [load] returns
 * [ShotLoadResult.Corrupt] and the store enters a blocked state:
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

    /**
     * Reads the index from disk.
     *
     * A save that died before its rename leaves `<index>.tmp` behind; that file
     * is never read (it may be half-written and it was never committed), and it
     * is removed here so it cannot accumulate or be mistaken for data.
     */
    fun load(): ShotLoadResult {
        discardAbandonedTemporaries()

        val raw = gateway.read(indexPath)
        if (raw == null) {
            // No index file: a first run, or the app's data was cleared. There
            // are no edits to protect, so an empty library is the truth here.
            loaded = ShotIndex.EMPTY
            blockedReason = null
            return ShotLoadResult.Loaded(ShotIndex.EMPTY)
        }

        val decoded = try {
            ShotStoreCodec.decode(raw)
        } catch (e: ShotFormatException) {
            return quarantine(raw, e.message ?: "the shot index could not be parsed")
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
     */
    fun addShot(entry: ShotEntry): ShotEntry {
        val current = requireWritable()
        commit(current.add(entry))
        return entry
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

        deleteOwnedFile(entry.originalPath)
        val thumbnail = entry.thumbnailPath
        if (thumbnail != null) {
            deleteOwnedFile(thumbnail)
        }
        return true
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
        for (name in gateway.list(indexDir)) {
            if (name.endsWith(TEMP_SUFFIX)) {
                gateway.delete(joinPath(indexDir, name))
            }
        }
    }

    /**
     * Copies the unreadable bytes aside and blocks the store. The original is
     * left untouched: it is the only copy of the user's edits, and a failed
     * load is not permission to modify it.
     */
    private fun quarantine(raw: String, reason: String): ShotLoadResult {
        val destination = indexPath + CORRUPT_SUFFIX + clock()
        var note = reason
        var quarantinePath: String? = null
        try {
            gateway.write(destination, raw)
            quarantinePath = destination
        } catch (failure: Exception) {
            // Best effort: the store still refuses to write, the user just
            // cannot be offered the original bytes from a copy. The failure is
            // reported in the reason rather than swallowed.
            note = "$reason (quarantine copy failed: ${failure.message})"
        }
        loaded = null
        blockedReason = note
        return ShotLoadResult.Corrupt(note, quarantinePath)
    }

    companion object {

        /** Name of the index document inside [indexDir]. */
        const val INDEX_FILE_NAME: String = "shot-index.json"

        /** Suffix of the in-flight write. Never read, never trusted. */
        const val TEMP_SUFFIX: String = ".tmp"

        /** Suffix of a quarantine copy taken from an unreadable index. */
        const val CORRUPT_SUFFIX: String = ".corrupt-"

        internal fun joinPath(dir: String, name: String): String {
            val trimmed = dir.trimEnd('/')
            return "$trimmed/$name"
        }

        /** True when [path] is strictly inside [dir]. */
        internal fun isInside(path: String, dir: String): Boolean {
            val parent = dir.trimEnd('/')
            if (parent.isEmpty()) return false
            return path.length > parent.length &&
                path.startsWith(parent) &&
                path[parent.length] == '/'
        }
    }
}
