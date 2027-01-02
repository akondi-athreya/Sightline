package app.sightline.feature_library

import app.sightline.library.ShotEntry
import app.sightline.library.ShotIndex

/**
 * One cell of the library grid: the facts a cell draws, plus the two keys it needs to act.
 *
 * WHY THIS IS NOT A [ShotEntry]. A [ShotEntry] carries `recipeJson` - the shot's entire edit
 * history as a string - and a grid cell neither reads it nor draws it. Keeping entries in the
 * screen's state would hold one serialised recipe per cell for the whole library, which at
 * [ShotIndex.MAX_ENTRIES] rows is a few megabytes of text kept alive for a screen that needs a
 * thumbnail path, a date and an id. [of] is the single place a row is narrowed, so the day a cell
 * needs a field it does not have, the compiler points at one line rather than at every reader.
 *
 * The gallery address is carried but is deliberately *not* what a tap opens; see [openPathOf].
 *
 * @property id the row's stable id. The grid's key, and what a delete names.
 * @property masterPath the full-resolution photo as framed under `filesDir/originals`. This is what
 *   the editor replays from, and it is what a tap opens.
 * @property thumbnailPath the stored thumbnail, or null when the capture never wrote one. Null is a
 *   normal state, not an error: the cell draws a placeholder.
 * @property capturedAt epoch milliseconds. The grid's sort key, newest first.
 * @property width the master's pixel width as recorded at capture, or 0 when unknown. Not used for
 *   layout - the cell's aspect ratio is fixed - and kept because it is the only cheap way for a
 *   later screen to reason about a shot without opening it.
 * @property height the master's pixel height, or 0 when unknown.
 * @property galleryUri the `content://` copy the user owns in their gallery, or null when the
 *   publish failed. Shown nowhere on this screen; carried so a caller that wants to share the
 *   gallery copy can find it without re-reading the index.
 */
data class LibraryShot(
    val id: String,
    val masterPath: String,
    val thumbnailPath: String?,
    val capturedAt: Long,
    val width: Int,
    val height: Int,
    val galleryUri: String?,
) {

    /** True when the row names a thumbnail. The file itself may still be missing. */
    val hasThumbnail: Boolean get() = !thumbnailPath.isNullOrBlank()

    companion object {

        /** Narrows one index row to the cell it is drawn as. */
        fun of(entry: ShotEntry): LibraryShot = LibraryShot(
            id = entry.id,
            masterPath = entry.shownPath,
            thumbnailPath = entry.thumbnailPath,
            capturedAt = entry.capturedAt,
            width = entry.width,
            height = entry.height,
            galleryUri = entry.galleryUri,
        )

        /**
         * Sorts cells newest first, stably.
         *
         * WHY SORT AGAIN WHEN [ShotIndex.entries] IS ALREADY SORTED: the grid state is also built
         * from a list a caller has filtered or merged, and `Ready` is the value the screen trusts.
         * Sorting here means `Ready` is ordered by construction rather than by convention, so a
         * future caller that hands over a re-ordered list cannot silently draw the grid oldest
         * first. `sortedByDescending` is stable, so two shots captured in the same millisecond keep
         * the order the index gave them and the grid does not shuffle between reads.
         */
        fun newestFirst(shots: List<LibraryShot>): List<LibraryShot> =
            shots.sortedByDescending { shot -> shot.capturedAt }
    }
}

/**
 * What the last read of the store said, before any decision about the grid is made.
 *
 * WHY A SEPARATE TYPE FROM [LibraryState]. [app.sightline.library.ShotLoadResult] is the store's
 * answer and it has no "still reading" case, because the store is only ever asked once it can
 * answer. The screen has that third case - it is reading right now - and it is the case the user
 * must be able to tell apart from "there is nothing here". Modelling the read separately keeps the
 * store's vocabulary and the screen's vocabulary from being forced into one another, and lets
 * [gridStateOf] be a total function over both.
 */
sealed class StoreRead {

    /** The store has been asked and has not answered yet. */
    data object Reading : StoreRead()

    /** The index was read. It may legitimately be empty: a first run. */
    data class Loaded(val index: ShotIndex) : StoreRead()

    /**
     * The index exists but could not be read, so the store is blocked.
     *
     * @property reason what was wrong, from [app.sightline.library.ShotStore].
     * @property quarantinePath where the unreadable bytes were copied, or null when even the copy
     *   failed. Not shown to the user; carried so a recovery path can offer it.
     */
    data class Corrupt(val reason: String, val quarantinePath: String?) : StoreRead()
}

/**
 * Everything the library screen can be showing, as one closed set.
 *
 * ## Why Loading and Empty are two states and not one
 *
 * They are different facts about the world and the user acts differently on each. "Still reading"
 * means the answer is coming and the correct response is to wait - a grid drawn now would be a lie
 * that resolves itself a moment later, and a user who sees "No shots yet" for a beat learns to
 * distrust the screen. "Nothing here" is a final answer: the store answered, the answer was empty,
 * and the correct response is to take a photo. Collapsing them into one "empty list" flag is the
 * cheap implementation and it produces exactly the wrong screen on the slowest devices - the ones
 * where the read is slow enough to be seen - because it says "you have no photos" to a user who
 * has two hundred. So the two are separate values, and [gridStateOf] decides between them from the
 * store's own answer, never from whether a list happens to be empty.
 *
 * ## Why Corrupt is not Empty either
 *
 * An unreadable index is the one state where the library must never look empty. The store blocks
 * itself after a failed load precisely so that an empty-looking library cannot be written over the
 * user's file; a screen that drew an empty grid here would invite the user to take a shot, and the
 * first save would be a fresh index over their entire history. [Corrupt] therefore carries the
 * reason and refuses writes: see [allowsWrites].
 */
sealed class LibraryState {

    /** The store has been asked; no answer yet. */
    data object Loading : LibraryState()

    /** The store answered, and there is nothing in it. */
    data object Empty : LibraryState()

    /**
     * The store answered with shots, newest first.
     *
     * Never empty: [gridStateOf] returns [Empty] instead, and [afterDelete] returns [Empty] when the
     * last row goes. Constructing it directly with an empty list is a caller bug, not a state.
     */
    data class Ready(val shots: List<LibraryShot>) : LibraryState()

    /** The index could not be read. Nothing may be written until it is explicitly discarded. */
    data class Corrupt(val reason: String, val quarantinePath: String?) : LibraryState()
}

/**
 * The cells to draw for [read].
 *
 * A corrupt index yields no cells at all, deliberately: the store could not read the rows, so any
 * list a caller passes alongside a [StoreRead.Corrupt] is a guess about the user's library and
 * drawing it would be worse than drawing nothing.
 */
fun shotsOf(read: StoreRead): List<LibraryShot> = when (read) {
    StoreRead.Reading -> emptyList()
    is StoreRead.Loaded -> read.index.entries.map { entry -> LibraryShot.of(entry) }
    is StoreRead.Corrupt -> emptyList()
}

/**
 * The screen's state, from the store's answer and the shots it produced.
 *
 * This is the whole Loading-versus-Empty-versus-Corrupt decision, in one total function with no
 * Android type and no I/O in it, so it is executed by `LibraryStateTest` on a plain JVM. The screen
 * calls it and draws the result; it never inspects a list to decide what to say.
 *
 * @param read what the store last said.
 * @param shots the cells built from that read - normally `shotsOf(read)`. Ignored for [Reading]
 *   (there are no rows yet) and for [StoreRead.Corrupt] (the rows are unknowable), which is why
 *   those two branches cannot be talked into showing a grid.
 */
fun gridStateOf(read: StoreRead, shots: List<LibraryShot>): LibraryState = when (read) {
    StoreRead.Reading -> LibraryState.Loading
    is StoreRead.Corrupt -> LibraryState.Corrupt(read.reason, read.quarantinePath)
    is StoreRead.Loaded -> if (shots.isEmpty()) {
        LibraryState.Empty
    } else {
        LibraryState.Ready(LibraryShot.newestFirst(shots))
    }
}

/**
 * True when the store may be written in this state.
 *
 * Only [LibraryState.Corrupt] refuses. The rule it encodes is the store's own: an index that could
 * not be read is not an index that may be replaced, because the first write after a failed read is
 * what turns a recoverable file into a deleted one. Everything else - including [LibraryState.Loading],
 * which has no rows to act on but nothing to protect either - is writable.
 */
fun LibraryState.allowsWrites(): Boolean = when (this) {
    is LibraryState.Corrupt -> false
    LibraryState.Loading, LibraryState.Empty, is LibraryState.Ready -> true
}

/**
 * The path the editor should be handed when the user taps [shot].
 *
 * WHY THE MASTER AND NOT [LibraryShot.galleryUri]: the gallery copy is the user's, may have been
 * transcoded or edited by another app, and is the file the library never writes. Editing replays
 * from the private master, so opening anything else would silently edit a different photograph than
 * the one the app can save back. `ShotEntry` documents the same rule from the store's side.
 */
fun openPathOf(shot: LibraryShot): String = shot.masterPath

/** What a delete attempt came to. */
sealed class DeleteOutcome {

    /** The store removed the row and reclaimed the files. */
    data class Deleted(val id: String) : DeleteOutcome()

    /**
     * The store refused or failed. The row is still there.
     *
     * @property reason why, in words a user can read. Carried rather than logged only, because a
     *   delete that silently does nothing is indistinguishable from a tap that missed.
     */
    data class Failed(val id: String, val reason: String) : DeleteOutcome()
}

/**
 * The state after a delete, plus the one line to show about it.
 *
 * @property state the library as it now stands. On a failure this is the state that was passed in,
 *   row and all: the grid must not lose a shot the store still has.
 * @property notice a message for the user, or null when nothing needs saying.
 */
data class LibraryAfterDelete(
    val state: LibraryState,
    val notice: String?,
)

/** The line shown when a delete did not happen. */
fun deleteFailedNotice(reason: String): String = "That photo couldn't be deleted. $reason"

/**
 * Applies [outcome] to this state.
 *
 * The two rules that matter:
 *
 *  - a **successful** delete drops exactly that row, and turns the last remaining row into
 *    [LibraryState.Empty] rather than an empty [LibraryState.Ready] - the screen then says "no
 *    shots yet", which is the truth after the last one goes;
 *  - a **failed** delete changes nothing at all and carries the reason. Removing the row anyway
 *    would be the tempting shortcut and it is the harmful one: the photo is still on disk, still
 *    in the index, and would reappear on the next read, so the user would have watched it vanish
 *    and come back.
 */
fun LibraryState.afterDelete(outcome: DeleteOutcome): LibraryAfterDelete = when (outcome) {
    is DeleteOutcome.Failed -> LibraryAfterDelete(this, deleteFailedNotice(outcome.reason))
    is DeleteOutcome.Deleted -> LibraryAfterDelete(without(outcome.id), null)
}

/** A copy without the row for [id]. Unknown ids, and states with no rows, are a no-op. */
private fun LibraryState.without(id: String): LibraryState = when (this) {
    LibraryState.Loading, LibraryState.Empty, is LibraryState.Corrupt -> this
    is LibraryState.Ready -> {
        val remaining = shots.filterNot { shot -> shot.id == id }
        if (remaining.isEmpty()) LibraryState.Empty else LibraryState.Ready(remaining)
    }
}
