package app.sightline.feature_library

import android.graphics.Bitmap
import android.net.Uri
import android.util.Log
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import app.sightline.core_ui.icons.SightlineIcons
import app.sightline.core_ui.theme.Radius
import app.sightline.core_ui.theme.SightlineColors
import app.sightline.core_ui.theme.Space
import app.sightline.library.ShotStore
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Log tag for a failed read or delete. */
private const val TAG = "LibraryScreen"

/** The screen title, in the design system's one title style. */
private const val Title = "Library"

/** Shown while the index is being read. Deliberately not "no shots". */
private const val LoadingText = "Reading your shots"

/** Shown when the store answered and there is nothing in it. */
private const val EmptyText = "No shots yet"

/** The second, quieter line under [EmptyText]. */
private const val EmptyHint = "Shots you take appear here."

/** Shown when the index could not be read. Never an empty grid. */
private const val CorruptTitle = "The library cannot be opened"

/** The promise that follows the store's reason on a corrupt index. */
private const val CorruptHint =
    "Nothing has been changed. Your shots stay on the device and nothing new will be written " +
        "over them until the shot list can be read."

/** The confirmation dialog. */
private const val DeleteTitle = "Delete this shot?"

/**
 * What the delete actually does, said plainly.
 *
 * WHY IT NAMES THE GALLERY COPY: `ShotStore.deleteShot` removes the index row, the private master
 * and the thumbnail, and deliberately never touches the user's gallery copy. A confirmation that
 * just said "Delete this shot?" would be read as "delete my photo", and a user who wanted the photo
 * kept would cancel a delete that was safe - or, worse, believe a photo was gone from their gallery
 * when it was not.
 */
private const val DeleteBody =
    "Sightline's stored copy of this shot and its thumbnail will be removed. The copy in your " +
        "gallery is not touched."

private const val DeleteConfirm = "Delete"
private const val DeleteCancel = "Cancel"

/** Three columns, per the library spec. */
private const val GridColumns = 3

/**
 * The gap between cells, and between the cells and the screen edge.
 *
 * WHY 2 dp AND NOT A STEP ON THE 4 dp SCALE: the spacing scale is {4, 8, 12, 16, 24, 32}, and 4 dp
 * between three columns on a 411 dp phone costs each cell nearly 2% of its width while still reading
 * as one dense block of photographs. 2 dp is the smallest gutter that keeps two adjacent photos from
 * looking like one image, which is the only thing a gutter is for in a contact sheet.
 */
private val GridGutter = 2.dp

/**
 * The library: every shot the app has stored, as a contact sheet.
 *
 * ## What it is
 *
 * A three-column grid of 3:4 cells on [SightlineColors.Surface], newest first, with the four states
 * the store can be in kept distinct: still reading, nothing here, a corrupt index, and shots. Tap a
 * cell to open it in the editor; press and hold to delete it, behind a confirmation.
 *
 * ## Why the screen owns no decisions
 *
 * Everything a test could disagree with is in a type or a function that does not need Compose:
 * [gridStateOf] decides which of the four states is showing, [LibraryState.afterDelete] decides what
 * a delete does to the grid, [LibraryModel] is the only thing that talks to [ShotStore],
 * [thumbnailSourceOf] decides placeholder versus decode, [thumbnailSampleSizeFor] decides the decode
 * size and [ThumbnailCache] decides what stays in memory. This file is layout and wiring, and it is
 * the part that cannot be compiled or run without the Android SDK and a device.
 *
 * ## Why the shot store is a parameter
 *
 * [ShotStore] needs the app's `filesDir` for its index and its masters, and that is the caller's
 * business, not this module's. The screen also takes `onOpenShot` rather than navigating itself, so
 * this module has no dependency on `:app`, on a navigation graph or on any other feature: it can be
 * dropped into a shell, a test harness or a preview without one.
 *
 * ## The delete, end to end
 *
 * Long-press opens the dialog; confirming calls [LibraryModel.delete], which calls
 * [ShotStore.deleteShot] so the index row, the private master and the thumbnail are reclaimed
 * together. The result is applied by [LibraryState.afterDelete]: a success drops the row, a failure
 * keeps it and the reason is shown in a line under the title. A delete on a corrupt library never
 * reaches the store at all - [LibraryState.allowsWrites] is false there, because the write that
 * follows a failed read is how a recoverable index becomes a deleted one.
 *
 * @param store the shot store to read and delete from. Constructed by the caller with the app's own
 *   paths.
 * @param onOpenShot receives the shot the user tapped. The screen passes the private master, not the
 *   gallery copy: see [openPathOf].
 * @param modifier applied to the root column.
 */
@Composable
fun LibraryScreen(
    store: ShotStore,
    onOpenShot: (Uri) -> Unit,
    modifier: Modifier = Modifier,
) {
    val model = remember(store) {
        LibraryModel(store = store, log = { line -> Log.w(TAG, line) })
    }

    // One cache for the screen's lifetime, capped by the two budgets in ThumbnailCache. Keyed by the
    // thumbnail's path, which is stable per shot, and weighed by the bitmap's real allocation so the
    // byte budget measures what the heap actually holds rather than an estimate.
    val cache = remember {
        ThumbnailCache<String, Bitmap>(weigh = { bitmap -> bitmap.allocationByteCount.toLong() })
    }
    val scope = rememberCoroutineScope()

    // The one snapshot the composition reads. Written only from the main thread: the read and the
    // delete run on IO and hand their result back here.
    var state by remember(model) { mutableStateOf(model.state) }

    // The line under the title after a failed delete. Null when there is nothing to report.
    var notice by remember(model) { mutableStateOf<String?>(null) }

    // The shot the confirmation dialog is about, or null when no dialog is up.
    var pendingDelete by remember(model) { mutableStateOf<LibraryShot?>(null) }

    LaunchedEffect(model) {
        state = withContext(Dispatchers.IO) { model.read() }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(SightlineColors.Surface),
    ) {
        LibraryTitle()

        val current = notice
        if (current != null) {
            LibraryNoticeLine(text = current)
        }

        // The grid takes every pixel the title and the notice line do not need. `weight` rather than
        // `fillMaxSize`: an unweighted Column child is measured against the full window height, so a
        // full-size grid here would run off the bottom of the screen instead of filling what is left.
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
        ) {
            when (val showing = state) {
                // "Still reading" and "nothing here" are different sentences on purpose; see
                // LibraryState's KDoc.
                LibraryState.Loading -> CentredNote(text = LoadingText)

                LibraryState.Empty -> CentredNote(text = EmptyText, detail = EmptyHint)

                is LibraryState.Corrupt -> CentredNote(
                    text = CorruptTitle,
                    detail = showing.reason + "\n\n" + CorruptHint,
                )

                is LibraryState.Ready -> ShotGrid(
                    shots = showing.shots,
                    cache = cache,
                    onOpen = { shot ->
                        onOpenShot(Uri.fromFile(File(openPathOf(shot))))
                    },
                    onRequestDelete = { shot -> pendingDelete = shot },
                )
            }
        }
    }

    val target = pendingDelete
    if (target != null) {
        DeleteConfirmation(
            onDismiss = { pendingDelete = null },
            onConfirm = {
                pendingDelete = null
                scope.launch {
                    val applied = withContext(Dispatchers.IO) { model.delete(target.id) }
                    state = applied.state
                    notice = applied.notice
                }
            },
        )
    }
}

/** The screen title, in the design system's one title style. */
@Composable
private fun LibraryTitle() {
    Text(
        text = Title,
        style = MaterialTheme.typography.headlineMedium,
        color = SightlineColors.TextPrimary,
        maxLines = 1,
        modifier = Modifier
            .fillMaxWidth()
            .statusBarsPadding()
            .padding(horizontal = Space.md, vertical = Space.sm),
    )
}

/**
 * The line that says a delete did not happen.
 *
 * WHY IT SITS ABOVE THE GRID AND NOT IN A DIALOG OR A TOAST: a failed delete leaves the row on
 * screen, so the row and the explanation have to be visible at the same time - otherwise the user
 * sees a shot they asked to delete, still there, with nothing to explain it. It is one line in the
 * error colour rather than a banner, because the grid is still fully usable.
 */
@Composable
private fun LibraryNoticeLine(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelSmall,
        color = SightlineColors.Danger,
        maxLines = 3,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = Space.md, vertical = Space.xs),
    )
}

/**
 * The grid.
 *
 * WHY THE CELL SIZE IS MEASURED HERE AND NOT ASSUMED: the decode target has to be the cell's real
 * width, and that depends on the window. [BoxWithConstraints] reports it before the grid is laid
 * out, [cellWidthPxOf] takes the gutters and the content padding off it, and the result is the
 * decode target every cell uses. A hard-coded 137 dp would be wrong on a tablet, a foldable and a
 * split-screen window, and wrong in the expensive direction: too large a target decodes more pixels
 * than the cell can show.
 */
@Composable
private fun ShotGrid(
    shots: List<LibraryShot>,
    cache: ThumbnailCache<String, Bitmap>,
    onOpen: (LibraryShot) -> Unit,
    onRequestDelete: (LibraryShot) -> Unit,
) {
    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .navigationBarsPadding(),
    ) {
        val density = LocalDensity.current
        val availableWidthPx = with(density) { maxWidth.roundToPx() }
        val gutterPx = with(density) { GridGutter.roundToPx() }
        val cellWidthPx = cellWidthPxOf(
            availableWidthPx = availableWidthPx,
            columns = GridColumns,
            gutterPx = gutterPx,
        )
        val targetLongEdgePx = thumbnailLongEdgePx(cellWidthPx)

        LazyVerticalGrid(
            columns = GridCells.Fixed(GridColumns),
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(GridGutter),
            horizontalArrangement = Arrangement.spacedBy(GridGutter),
            verticalArrangement = Arrangement.spacedBy(GridGutter),
        ) {
            items(items = shots, key = { shot -> shot.id }) { shot ->
                ShotCell(
                    shot = shot,
                    cache = cache,
                    targetLongEdgePx = targetLongEdgePx,
                    onOpen = onOpen,
                    onRequestDelete = onRequestDelete,
                )
            }
        }
    }
}

/**
 * One shot: a 3:4 rounded cell that opens on tap and asks to delete on a long press.
 *
 * The bitmap is loaded by a [LaunchedEffect] keyed on the thumbnail path, so scrolling a cell off
 * and back on does not re-decode when the cache still holds it, and a cell whose thumbnail is
 * missing, unreadable or still decoding draws the same placeholder rather than an empty hole. The
 * placeholder is the app's own library glyph at 38% - the design system's disabled weight - so a cell
 * with no preview reads as "no preview", not as a broken image.
 *
 * The cell is a button to TalkBack, described by [cellDescription] with the date and both gestures,
 * because neither gesture is visible on screen.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ShotCell(
    shot: LibraryShot,
    cache: ThumbnailCache<String, Bitmap>,
    targetLongEdgePx: Int,
    onOpen: (LibraryShot) -> Unit,
    onRequestDelete: (LibraryShot) -> Unit,
) {
    var image by remember(shot.thumbnailPath) { mutableStateOf<Bitmap?>(null) }

    LaunchedEffect(shot.thumbnailPath, targetLongEdgePx) {
        val path = sourcePathOf(
            thumbnailSourceOf(thumbnailPath = shot.thumbnailPath, exists = { candidate -> File(candidate).isFile }),
        )
        if (path == null) {
            image = null
            return@LaunchedEffect
        }
        val cached = cache.get(path)
        if (cached != null) {
            image = cached
            return@LaunchedEffect
        }
        val decoded = LibraryThumbnailLoader.decode(path, targetLongEdgePx)
        image = cacheAndReturn(path = path, decoded = decoded, cache = cache)
    }

    val description = cellDescription(shot)
    val bitmap = image

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .aspectRatio(CELL_ASPECT_RATIO)
            .clip(RoundedCornerShape(Radius.md))
            .background(SightlineColors.SurfaceRaised)
            .combinedClickable(
                role = Role.Button,
                onClickLabel = "Open",
                onLongClickLabel = "Delete",
                onLongClick = { onRequestDelete(shot) },
                onClick = { onOpen(shot) },
            )
            .semantics { contentDescription = description },
        contentAlignment = Alignment.Center,
    ) {
        if (bitmap != null) {
            Image(
                bitmap = bitmap.asImageBitmap(),
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            SightlineIcons.Library(
                tint = SightlineColors.TextDisabled,
                modifier = Modifier,
            )
        }
    }
}

/**
 * The delete confirmation.
 *
 * WHY A DIALOG AND NOT A SWIPE OR AN UNDO: deleting reclaims the master, and the store has no undo -
 * once the files are gone there is nothing to restore from. A confirmation is the only way to make
 * the gesture reversible, so a long press asks first and does nothing until the user says yes. The
 * destructive action is the only thing in the app drawn in [SightlineColors.Danger].
 */
@Composable
private fun DeleteConfirmation(
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = DeleteTitle,
                style = MaterialTheme.typography.titleMedium,
                color = SightlineColors.TextPrimary,
            )
        },
        text = {
            Text(
                text = DeleteBody,
                style = MaterialTheme.typography.bodyMedium,
                color = SightlineColors.TextSecondary,
            )
        },
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text(
                    text = DeleteConfirm,
                    style = MaterialTheme.typography.labelSmall,
                    color = SightlineColors.Danger,
                )
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(
                    text = DeleteCancel,
                    style = MaterialTheme.typography.labelSmall,
                    color = SightlineColors.TextPrimary,
                )
            }
        },
        containerColor = SightlineColors.SurfaceRaised,
    )
}

/**
 * One of the three message states, centred, with no illustration.
 *
 * WHY NO ILLUSTRATION: the design system's rule is that the image is the only coloured thing on
 * screen, and an empty state is the one screen where there is no image. A drawing there would be
 * the loudest thing in the app. A short sentence in the title style and, when there is something
 * true to add, one quieter line under it, is the whole treatment.
 */
@Composable
private fun CentredNote(
    text: String,
    detail: String? = null,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = Space.xl),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.titleMedium,
            color = SightlineColors.TextPrimary,
            textAlign = TextAlign.Center,
        )
        if (detail != null) {
            Text(
                text = detail,
                style = MaterialTheme.typography.bodyMedium,
                color = SightlineColors.TextSecondary,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(top = Space.sm),
            )
        }
    }
}
