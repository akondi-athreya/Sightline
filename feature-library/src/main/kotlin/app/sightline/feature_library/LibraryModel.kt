package app.sightline.feature_library

import app.sightline.library.CorruptIndexException
import app.sightline.library.ShotLoadResult
import app.sightline.library.ShotStore

/**
 * The library screen's only door to the shot store.
 *
 * ## Why this class exists, and why it holds no Compose and no Android type
 *
 * [ShotStore] is a plain-JVM class: it takes a [app.sightline.library.FileGateway] and knows nothing
 * about Android. That means the screen's real behaviour - what a read produces, what a delete does
 * to the grid, what happens when the index cannot be read - can be executed by a JVM test against a
 * real store over an in-memory gateway, with no device and no Robolectric. The cost of getting that
 * is keeping this class free of `Log`, of `Context` and of `Dispatchers`: it logs through [log] and
 * it blocks, and the caller decides what thread it blocks on. `LibraryModelTest` is the payoff.
 *
 * ## What it deliberately does not do
 *
 * It does not touch thumbnails, does not decide layout and does not navigate. It reads the index
 * into a [LibraryState], and it deletes one shot and reports what happened. Every other decision on
 * this screen is a pure function in `LibraryState.kt` or `ThumbnailPolicy.kt`.
 *
 * ## Threading
 *
 * [ShotStore] is documented as single-threaded, so this class is too: every call must come from one
 * dispatcher. The screen calls both methods inside `withContext(Dispatchers.IO)` from a single
 * coroutine scope, so the store never sees two threads. [state] is a plain property read on the main
 * thread after the call returns; it is not a `StateFlow`, because there is exactly one consumer and
 * a flow would add a subscription lifecycle for no benefit.
 *
 * @param store the store the screen draws. Constructed by the caller, because the paths it needs
 *   come from the app's `filesDir` and that is not this module's business.
 * @param log one line per failure, for logcat. Defaults to discarding, because `:library` has no
 *   `Log` and neither does this class; the screen passes `Log::w`.
 */
class LibraryModel(
    private val store: ShotStore,
    private val log: (String) -> Unit = {},
) {

    /** The last state this model produced. [LibraryState.Loading] until [read] answers. */
    var state: LibraryState = LibraryState.Loading
        private set

    /**
     * Reads the index and turns it into the state the screen draws. Blocking; call off the main
     * thread.
     *
     * The store's own contract says [ShotStore.load] never throws - it catches [Throwable] at the
     * boundary and answers [ShotLoadResult.Corrupt] - so the catch here is belt and braces for a
     * future gateway that throws somewhere the store does not guard. It resolves to the same
     * outcome as a corrupt read, because "the library could not be read" is one fact however it
     * arrives, and the one thing that must never follow from it is an empty, writable grid.
     */
    fun read(): LibraryState {
        val read = try {
            when (val result = store.load()) {
                is ShotLoadResult.Loaded -> StoreRead.Loaded(result.index)
                is ShotLoadResult.Corrupt -> StoreRead.Corrupt(result.reason, result.quarantinePath)
            }
        } catch (failure: Exception) {
            log("library read failed: ${describe(failure)}")
            StoreRead.Corrupt(
                reason = "the shot index could not be read: ${describe(failure)}",
                quarantinePath = null,
            )
        }
        state = gridStateOf(read, shotsOf(read))
        return state
    }

    /**
     * Deletes the shot [id] through [ShotStore.deleteShot], so the index row, the private master and
     * the thumbnail are all reclaimed together, and returns the state plus the line to show.
     *
     * ## The four outcomes, and why each one is what it is
     *
     *  - **The store deleted it.** The row leaves the grid. If it was the last one the grid becomes
     *    [LibraryState.Empty], not an empty [LibraryState.Ready].
     *  - **The store did not know the id** (a race with another delete, a row already gone). Reported
     *    as a failure with that reason: the row the user is looking at was not the row that was
     *    there, and saying "deleted" would be a guess.
     *  - **The store threw** (the index could not be rewritten, the rename failed). The row stays and
     *    the reason is carried out to the screen. This is the case the requirement names: a delete
     *    that fails must say so and leave the row, because the photo is still on disk and would
     *    otherwise reappear on the next read.
     *  - **The store is blocked after an unreadable index.** Nothing is attempted at all - not a
     *    read, not a write. The state becomes [LibraryState.Corrupt] so the screen stops drawing a
     *    grid it cannot vouch for, and the reason is reported. This is the write that would turn a
     *    recoverable index into a deleted one, so it is refused before it starts.
     *
     * [Exception] is caught rather than [Throwable]: an [Error] during a write (an OOM, a broken
     * runtime) is not a failed delete to report and carry on from, and swallowing it here would leave
     * the store in a state nobody can reason about. The store's own load boundary catches `Throwable`
     * for a specific and documented reason - a recursive parser's [StackOverflowError] - which does
     * not apply to a delete.
     */
    fun delete(id: String): LibraryAfterDelete {
        val current = state

        if (!current.allowsWrites()) {
            val corrupt = current as? LibraryState.Corrupt
            val reason = corrupt?.reason ?: "the shot index cannot be written"
            log("delete refused while the library is blocked: $reason")
            return LibraryAfterDelete(current, deleteFailedNotice(reason))
        }

        val outcome = try {
            if (store.deleteShot(id)) {
                DeleteOutcome.Deleted(id)
            } else {
                DeleteOutcome.Failed(id, "it is no longer in the library")
            }
        } catch (failure: CorruptIndexException) {
            // The store found the index unreadable while writing and has blocked itself. The row is
            // still on disk, but this screen can no longer show what the library contains.
            val reason = failure.message ?: "the shot index is unreadable"
            log("delete blocked by an unreadable index: $reason")
            state = LibraryState.Corrupt(reason, null)
            return LibraryAfterDelete(
                state,
                deleteFailedNotice("the shot index is unreadable, so nothing was changed"),
            )
        } catch (failure: Exception) {
            log("delete failed: ${describe(failure)}")
            DeleteOutcome.Failed(id, describe(failure))
        }

        val applied = current.afterDelete(outcome)
        state = applied.state
        return applied
    }
}

/** Names a failure for a log line and for the user, without ever losing its class. */
private fun describe(failure: Throwable): String {
    val message = failure.message
    return if (message.isNullOrBlank()) failure.javaClass.simpleName else "${failure.javaClass.simpleName}: $message"
}
