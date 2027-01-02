package app.sightline

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.util.Log
import app.sightline.camera.photo.PhotoArea
import app.sightline.camera.photo.TakenPhoto
import app.sightline.camera.session.CaptureResult
import app.sightline.camera.session.MediaStoreWriter
import app.sightline.edit.PhotoEdit
import app.sightline.feature_develop.EditedPhoto
import app.sightline.library.CorruptIndexException
import app.sightline.library.FileGateway
import app.sightline.library.FileSystemGateway
import app.sightline.library.ShotEntry
import app.sightline.library.ShotLoadResult
import app.sightline.library.ShotStore
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

/** Directory under `filesDir` that holds the shot index. */
private const val IndexDirName = "library"

/**
 * Directory under `filesDir` that holds the private full-resolution masters.
 *
 * The name is fixed by [app.sightline.camera.session.CaptureResult]'s contract: the capture path
 * writes the master here, and the store's delete and sweep both refuse to touch anything outside
 * it. Changing it would orphan every master already on a user's device.
 */
private const val OriginalsDirName = "originals"

/**
 * Suffix of a shot's thumbnail, appended to the master's own base name.
 *
 * WHY THE THUMBNAIL SITS IN THE MASTERS DIRECTORY RATHER THAN IN A CACHE DIRECTORY: `deleteShot`
 * reclaims a thumbnail only when the path resolves inside `originalsDir`, and `sweepOrphans` only
 * lists that one directory. A thumbnail anywhere else is a file that nothing in the app can ever
 * delete - the same leak the sweep exists to close, just smaller. Keeping it beside its master also
 * makes the sweep's reference set correct for free: a live shot's thumbnail is named in its index
 * row, so it is referenced; a dead shot's thumbnail is unreferenced and ages out like any orphan.
 */
private const val ThumbnailSuffix = ".thumb.jpg"

/**
 * Long edge, in pixels, of a stored thumbnail.
 *
 * The grid's largest cell on a 411 dp phone is about 137 dp wide, which is roughly 480 px at 3.5x
 * density; 480 px on the long edge covers that with a little room for the next density step up.
 * Storing larger would cost real bytes per shot for detail no cell can show.
 */
private const val ThumbnailShortEdgePx = 360

/** JPEG quality for a stored thumbnail. High enough that a 3:4 cell shows no ringing. */
private const val ThumbnailQuality = 85

/** Log tag for the library wiring's own lines. */
internal const val LibraryWiringLogTag = "SightlineLibrary"

/**
 * Where the library lives inside the app's private storage.
 *
 * Both paths are derived from one `filesDir` so they cannot drift apart: the index and the masters
 * have to agree, because the sweep decides what to delete by comparing the index's referenced file
 * names against the names actually present in [originalsDir].
 *
 * @param indexDir absolute path of the directory holding the shot index.
 * @param originalsDir absolute path of the directory holding the private masters and their
 *   thumbnails.
 */
internal data class LibraryPaths(
    val indexDir: String,
    val originalsDir: String,
)

/** The library's two directories under [filesDir]. */
internal fun libraryPathsIn(filesDir: File): LibraryPaths = LibraryPaths(
    indexDir = File(filesDir, IndexDirName).path,
    originalsDir = File(filesDir, OriginalsDirName).path,
)

/**
 * The thumbnail path for the master at [masterPath]: same directory, same base name, a suffix.
 *
 * WHY IT IS DERIVED RATHER THAN STORED ANYWHERE ELSE: the capture path owns the master's name and
 * nothing else does, so deriving the thumbnail from it keeps one source of truth. A row that names
 * a thumbnail always names one that belongs to its own master.
 */
internal fun thumbnailPathFor(paths: LibraryPaths, masterPath: String): String {
    val name = File(masterPath).name
    val base = name.substringBeforeLast('.', name)
    return File(paths.originalsDir, base + ThumbnailSuffix).path
}

/**
 * The index row for a finished capture, or null when there is nothing worth recording.
 *
 * A [CaptureResult.Failure] produces no row: there is no file, so a row would be a cell that opens
 * nothing and a master the sweep would then have to prove orphaned. A success whose private master
 * URI carries no path produces no row either - the row's one required field is the master path, and
 * a row without it cannot be reopened or deleted.
 *
 * The gallery address is recorded but never opened: the editor replays from the private master,
 * because the gallery copy may have been transcoded or edited by another app.
 *
 * @param id the row's stable identifier, minted by the caller so a test can pin it.
 */
internal fun shotEntryFor(
    result: CaptureResult,
    paths: LibraryPaths,
    id: String,
    deviceModel: String? = null,
): ShotEntry? = when (result) {
    is CaptureResult.Failure -> null

    is CaptureResult.Success -> {
        val photoPath = result.uri.path
        val masterPath = result.originalUri.path ?: photoPath
        if (masterPath.isNullOrBlank()) {
            null
        } else {
            ShotEntry(
                id = id,
                originalPath = masterPath,
                galleryUri = result.galleryUri?.toString(),
                thumbnailPath = thumbnailPathFor(paths, masterPath),
                capturedAt = result.capturedAt,
                width = result.width,
                height = result.height,
                deviceModel = deviceModel,
                photoPath = photoPath?.takeIf { it != masterPath },
            )
        }
    }
}

/**
 * The library for as long as the app runs, whatever screens come and go: a photo that finishes
 * saving after its screen has closed is still recorded.
 */
internal object AppLibrary {
    private val thread = Executors.newSingleThreadExecutor { work ->
        Thread(work, "sightline-library").apply { isDaemon = true }
    }

    /** The one thread the store may be used on. */
    val worker: CoroutineDispatcher = thread.asCoroutineDispatcher()

    private var library: LibraryWiring? = null

    @Synchronized
    fun of(context: Context): LibraryWiring = library ?: libraryWiringOver(
        filesDir = context.filesDir,
        scheduler = { work -> thread.execute(work) },
        log = { line -> Log.i(LibraryWiringLogTag, line) },
        deviceModel = Build.MODEL,
    ).also { library = it }
}

/** The phone's own photo gallery, as far as edited photos need it. */
internal interface Gallery {
    /** Adds a copy of [photo]; its address, or null when the gallery refused it. */
    fun add(photo: File, capturedAt: Long): String?
    fun remove(address: String)
}

internal class PhoneGallery(private val context: Context) : Gallery {
    override fun add(photo: File, capturedAt: Long): String? =
        MediaStoreWriter(context).publish(photo, capturedAt) { }.uri?.toString()

    override fun remove(address: String) {
        try {
            context.contentResolver.delete(Uri.parse(address), null, null)
        } catch (failure: RuntimeException) {
            // The user may have moved or removed it already; that is theirs to do.
            Log.i(LibraryWiringLogTag, "old edited copy not removed: " + failure.javaClass.name)
        }
    }
}

/**
 * Runs a block of library work somewhere that is not the caller's thread.
 *
 * WHY THIS IS AN INTERFACE AND NOT A `CoroutineDispatcher`: the wiring's threading rule is the one
 * thing about it that can actually be wrong - a store touched on the main thread is an ANR, and a
 * sweep that never runs is the leak this change exists to close - and a `CoroutineDispatcher` is not
 * on a plain JVM test's classpath without pulling the whole coroutines runtime into the test. A
 * one-method interface models exactly the property that matters (the work is handed to somebody
 * else, and the caller returns immediately) and the app passes a coroutine-backed implementation.
 */
internal fun interface LibraryWorkScheduler {

    /** Hands [work] to the worker and returns without running it. */
    fun schedule(work: () -> Unit)
}

/**
 * The app's one shot library: the store, the startup pass over it, and the capture recorder.
 *
 * ## Why the store is app-scoped and constructed once, here
 *
 * [ShotStore] keeps the decoded index in memory and documents itself as single-threaded, so two
 * instances over the same files would each hold their own copy of the index and the second save
 * would silently drop the first one's rows - a shot that exists on disk and in no index, which is
 * exactly the orphan the sweep has to clean up after. The store is therefore created once for the
 * process, at the shell, and handed to everything that needs it. It is deliberately not created per
 * screen: a store rebuilt when the user opens the library would have to re-read the index on every
 * visit and would lose the reference set the sweep depends on.
 *
 * All access goes through [schedule], onto one worker, which is what keeps the single-threaded
 * contract: the startup pass and every capture's write queue behind each other instead of racing.
 *
 * ## Why the orphan sweep runs at startup
 *
 * Every capture writes a full-resolution JPEG into `filesDir/originals` and nothing ever deleted
 * one: publishing removes nothing by design, and `deleteShot` needs an index row, so any master that
 * lost its row - an interrupted capture, a row evicted by the index cap, a shot taken by a build
 * that never constructed this store - was unreachable and permanent. At a few megabytes a shot that
 * is hundreds of megabytes of storage the user cannot see and cannot reclaim. The sweep is the only
 * component that can find those files, and it has to run before the user fills the disk, so it runs
 * once at startup, off the main thread, and logs its one-line summary.
 *
 * The sweep is safe to run at startup because it is conservative by construction: it deletes only
 * files the index does not reference, whose age is known and older than its grace period, and it
 * refuses to run at all when the index is unreadable or not yet loaded - otherwise every master
 * would look unreferenced and it would delete the library.
 *
 * @param store the app's one store.
 * @param paths where the store's files live, for deriving a capture's thumbnail path.
 * @param scheduler where library work runs.
 * @param log one line per event or failure, for logcat. Never a file path.
 * @param deviceModel recorded on each row, or null. Useful when triaging a shot from the matrix.
 * @param newId mints a row id. Injectable so a test can pin it.
 * @param thumbnailWriter writes a thumbnail from (master, thumbnail). Injectable so a test can
 *   avoid the Android decoder; the default decodes and re-encodes the master.
 */
internal class LibraryWiring(
    val store: ShotStore,
    val paths: LibraryPaths,
    private val scheduler: LibraryWorkScheduler,
    private val log: (String) -> Unit,
    private val deviceModel: String? = null,
    private val newId: () -> String = { UUID.randomUUID().toString() },
    private val thumbnailWriter: (String, String) -> Unit = ::writeThumbnailOrThrow,
) {

    /** Counts recorded photos, so that an open library can show one that has just been saved. */
    val recorded = MutableStateFlow(0)

    /** True once a load has succeeded, so a write never runs against an unloaded store. */
    private val loaded = AtomicBoolean(false)

    /** True once the startup pass has been handed to the worker; makes [startOnce] idempotent. */
    private val started = AtomicBoolean(false)

    /**
     * Loads the index and sweeps orphans, once, on the worker.
     *
     * Idempotent on purpose: it is called from a `LaunchedEffect` keyed on this object, which can
     * re-run after a configuration change, and a sweep per recomposition would be a directory scan
     * per rotation. The guard is taken before anything is scheduled, so a second call is a no-op
     * rather than a second queued sweep.
     */
    fun startOnce() {
        if (!started.compareAndSet(false, true)) return
        scheduler.schedule {
            val first = loadOnce()
            if (first is ShotLoadResult.Corrupt) {
                // The store refuses to sweep a blocked index by itself; saying so here is what
                // turns "no sweep line in the log" into a reason.
                log("orphan sweep skipped: the shot index is unreadable: " + first.reason)
                return@schedule
            }
            store.sweepOrphans(log = log)
        }
    }

    /**
     * Records a finished capture, on the worker.
     *
     * Deliberately fire-and-forget: the shutter has already produced the file, and making the
     * viewfinder wait for a JPEG decode, a thumbnail encode and an index write would show up as a
     * stutter between shots. The cost is a window in which the master exists with no row - the
     * sweep's grace period is what makes that window safe rather than destructive.
     */
    fun record(result: CaptureResult) {
        scheduler.schedule { recordNow(result) }
    }

    /**
     * The body of [record], on the caller's thread. Blocking; only call it from the worker.
     *
     * @return the row that was written, or null when the capture produced nothing to record or the
     *   write failed. A null return is never a lost photograph: the master is on disk either way.
     */
    internal fun recordNow(result: CaptureResult): ShotEntry? {
        loadOnce()
        val entry = shotEntryFor(result, paths, newId(), deviceModel) ?: return null
        if (!store.isBlocked() && store.index().entries.any { it.originalPath == entry.originalPath }) return null

        val thumbnailPath = entry.thumbnailPath
        if (thumbnailPath != null) {
            // A missing thumbnail is a placeholder cell, not a lost shot, so a failure here is
            // logged and the row is still written. The class name is logged, never a path.
            try {
                thumbnailWriter(entry.shownPath, thumbnailPath)
            } catch (failure: Throwable) {
                log("thumbnail not written: " + failure.javaClass.name)
            }
        }

        return try {
            store.addShot(entry)
            recorded.update { it + 1 }
            entry
        } catch (failure: CorruptIndexException) {
            log("shot not recorded, the index is unreadable: " + failure.message)
            null
        } catch (failure: Exception) {
            log("shot not recorded: " + failure.javaClass.name)
            null
        }
    }

    /** The photo with this id and its edit so far, or null when it is gone. */
    fun find(id: String): ShotEntry? = if (store.isBlocked()) null else store.index().find(id)

    /**
     * Puts [edit] into a full size copy of the photo and into the gallery, in place of an earlier
     * edited copy. The photo as taken stays. Call it on a background thread.
     *
     * @return true when the edit is safe in the app, also when the gallery did not take a copy.
     */
    fun saveEdit(id: String, edit: PhotoEdit, gallery: Gallery): Boolean {
        val entry = find(id) ?: return false
        val stamp = java.lang.Long.toString(System.currentTimeMillis(), 36)
        val name = File(entry.originalPath).nameWithoutExtension
        val thumbnail = File(paths.originalsDir, "$name-$stamp$ThumbnailSuffix").path
        val edited = if (edit.changesNothing) null else File(paths.originalsDir, "$name-edited-$stamp.jpg")
        try {
            if (edited != null) EditedPhoto.write(File(entry.framedPath), edit, edited)
            thumbnailWriter(edited?.path ?: entry.framedPath, thumbnail)
        } catch (failure: Exception) {
            log("edit not saved: " + failure.javaClass.name + ": " + failure.message)
            edited?.delete()
            return false
        } catch (failure: OutOfMemoryError) {
            log("edit not saved: out of memory")
            edited?.delete()
            return false
        }
        val published = edited?.let { gallery.add(it, entry.capturedAt) }
        try {
            store.updateShot(id) {
                it.copy(
                    recipeJson = if (edited == null) "" else edit.toText(),
                    editedPath = edited?.path,
                    editedGalleryUri = published,
                    thumbnailPath = thumbnail,
                )
            }
        } catch (failure: Exception) {
            log("edit not saved: " + failure.javaClass.name + ": " + failure.message)
            published?.let(gallery::remove)
            edited?.delete()
            File(thumbnail).delete()
            return false
        }
        entry.editedGalleryUri?.let(gallery::remove)
        return true
    }

    /**
     * Cuts [area] out of the whole photo [from] and keeps it as a photo of its own, here and in the
     * gallery. Call it on the worker.
     *
     * @return null when it could not be written; [from] is never touched.
     */
    fun keepPart(from: File, area: PhotoArea, gallery: Gallery, at: Long = System.currentTimeMillis()): ShotEntry? {
        // A full name of its own: deleting this photo later must not take the whole one along.
        val target = File(paths.originalsDir, "IMG_" + at + "_part_" + java.lang.Long.toString(System.nanoTime(), 36) + ".jpg")
        try {
            val photo = TakenPhoto.read(from) ?: throw IOException("no photo")
            val part = area.pixels(photo.width, photo.height) ?: throw IOException("nothing inside")
            photo.writePart(part, target)
            return keep(target, gallery, at)
        } catch (failure: Exception) {
            log("part not kept: " + failure.javaClass.name + ": " + failure.message)
        } catch (failure: OutOfMemoryError) {
            log("part not kept: out of memory")
        }
        target.delete()
        return null
    }

    /** Takes a finished photo in the app's own folder into the library and the gallery; null when it is no photo. */
    fun keep(photo: File, gallery: Gallery, at: Long = System.currentTimeMillis()): ShotEntry? {
        val size = TakenPhoto.read(photo) ?: return null
        val uri = Uri.fromFile(photo)
        return recordNow(
            CaptureResult.Success(
                uri = uri, width = size.width, height = size.height, capturedAt = at, galleryUri = gallery.add(photo, at)?.let(Uri::parse),
            ),
        )
    }

    /** An empty place among the photos, for another camera app to write to. */
    fun newPhotoFile(at: Long = System.currentTimeMillis()): File =
        File(paths.originalsDir).apply { mkdirs() }.resolve("IMG_" + at + "_wide.jpg")

    /** Hands the newest photo to [onFound], or null when there is none. */
    fun newestPhoto(onFound: (Uri?) -> Unit) {
        scheduler.schedule {
            loadOnce()
            if (!store.isBlocked()) {
                val newest = store.index().entries.maxByOrNull { it.capturedAt }
                onFound(newest?.let { Uri.fromFile(File(it.shownPath)) })
            }
        }
    }

    /**
     * Loads the index the first time anything needs it, and reports what the first load found.
     *
     * @return the first load's result, or null when a previous call already loaded.
     */
    private fun loadOnce(): ShotLoadResult? {
        if (!loaded.compareAndSet(false, true)) return null
        val result = store.load()
        if (result is ShotLoadResult.Corrupt) {
            log("shot index unreadable: " + result.reason)
        }
        return result
    }
}

/**
 * Builds the app's library wiring over the app's private storage.
 *
 * @param filesDir the app's `filesDir`. The index goes in `library/` and the masters in
 *   `originals/` beneath it.
 * @param scheduler where the load, the sweep and every write run.
 * @param log one line per event or failure.
 * @param deviceModel recorded on each row, or null.
 * @param gateway the file system the store talks to. Defaults to [FileSystemGateway].
 * @param newId mints a row id.
 * @param thumbnailWriter writes a thumbnail from (master, thumbnail).
 */
internal fun libraryWiringOver(
    filesDir: File,
    scheduler: LibraryWorkScheduler,
    log: (String) -> Unit,
    deviceModel: String? = null,
    gateway: FileGateway = FileSystemGateway(),
    newId: () -> String = { UUID.randomUUID().toString() },
    thumbnailWriter: (String, String) -> Unit = ::writeThumbnailOrThrow,
): LibraryWiring {
    val paths = libraryPathsIn(filesDir)
    val store = ShotStore(
        gateway = gateway,
        indexDir = paths.indexDir,
        originalsDir = paths.originalsDir,
    )
    return LibraryWiring(
        store = store,
        paths = paths,
        scheduler = scheduler,
        log = log,
        deviceModel = deviceModel,
        newId = newId,
        thumbnailWriter = thumbnailWriter,
    )
}

/** A small upright copy of [masterPath] for the photo grid. */
internal fun writeThumbnailOrThrow(masterPath: String, thumbnailPath: String) {
    val photo = TakenPhoto.read(File(masterPath)) ?: throw IOException("the photo could not be read")
    val small = photo.small(ThumbnailShortEdgePx)
    try {
        val target = File(thumbnailPath)
        target.parentFile?.mkdirs()
        FileOutputStream(target).use { stream ->
            if (!small.compress(Bitmap.CompressFormat.JPEG, ThumbnailQuality, stream)) {
                throw IOException("the thumbnail could not be encoded")
            }
        }
    } finally {
        small.recycle()
    }
}
