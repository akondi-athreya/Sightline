package app.sightline.feature_library

import android.graphics.Bitmap
import android.util.Log
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.sightline.core_ui.hand.Hand
import app.sightline.core_ui.hand.HandButton
import app.sightline.core_ui.hand.HandText
import app.sightline.core_ui.hand.MarkedButton
import app.sightline.core_ui.hand.Notice
import app.sightline.library.ShotStore
import java.io.File
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val TAG = "LibraryScreen"
private const val COLUMNS = 3

/**
 * Every photo taken here. Tap one to see it, change it, send it or delete it.
 *
 * @param worker the one thread the store is used on, shared with everything else that touches it.
 * @param recorded changes when a photo was added, so that the screen reads the list again.
 */
@Composable
fun LibraryScreen(
    store: ShotStore,
    worker: CoroutineDispatcher,
    recorded: Int,
    onClose: () -> Unit,
    onEdit: (id: String) -> Unit,
    onShare: (File) -> Unit,
    modifier: Modifier = Modifier,
) {
    val model = remember(store) { LibraryModel(store = store, log = { line -> Log.w(TAG, line) }) }
    val cache = remember { ThumbnailCache<String, Bitmap>(weigh = { it.allocationByteCount.toLong() }) }
    val scope = rememberCoroutineScope()
    var state by remember(model) { mutableStateOf(model.state) }
    var notice by remember(model) { mutableStateOf<String?>(null) }
    var openId by rememberSaveable { mutableStateOf<String?>(null) }

    LaunchedEffect(model, recorded) { state = withContext(worker) { model.read() } }

    val open = (state as? LibraryState.Ready)?.shots?.firstOrNull { it.id == openId }
    Box(modifier.fillMaxSize().background(Hand.Night)) {
        if (open != null) {
            OnePhoto(
                shots = (state as LibraryState.Ready).shots,
                shot = open,
                onShow = { openId = it.id },
                onClose = { openId = null },
                onEdit = { onEdit(open.id) },
                onShare = { onShare(File(openPathOf(open))) },
                onDelete = {
                    openId = null
                    scope.launch {
                        val applied = withContext(worker) { model.delete(open.id) }
                        state = applied.state
                        notice = applied.notice
                    }
                },
            )
            return@Box
        }
        when (val showing = state) {
            LibraryState.Loading -> Unit
            LibraryState.Empty -> Notice("No photos yet", listOf("The ones you take will be here."), "Take one", onClose)
            is LibraryState.Corrupt -> Notice(
                "Your photo list won't open",
                listOf("The photos are safe and nothing was changed. Close the app and open it again."),
                "Back",
                onClose,
            )
            is LibraryState.Ready -> Column(Modifier.fillMaxSize().statusBarsPadding()) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                    HandText("Your photos", 44.dp, Modifier.weight(1f).padding(vertical = 8.dp))
                    HandButton("Camera", onClose, size = 30.dp, color = Hand.Yellow)
                }
                notice?.let { HandText(it, 24.dp, Modifier.padding(horizontal = 16.dp), color = Hand.Yellow, maxLines = 3) }
                Grid(showing.shots, cache) { openId = it.id }
            }
        }
    }
}

@Composable
private fun Grid(shots: List<LibraryShot>, cache: ThumbnailCache<String, Bitmap>, onOpen: (LibraryShot) -> Unit) {
    val scroll = rememberLazyGridState()
    // The grid holds on to the photo it was showing, so a new one would appear above the screen's top.
    LaunchedEffect(shots.firstOrNull()?.id) { if (scroll.firstVisibleItemIndex <= COLUMNS) scroll.scrollToItem(0) }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val density = LocalDensity.current
        val cell = with(density) { cellWidthPxOf(maxWidth.roundToPx(), COLUMNS, 4.dp.roundToPx()) }
        LazyVerticalGrid(
            columns = GridCells.Fixed(COLUMNS),
            state = scroll,
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(start = 4.dp, end = 4.dp, top = 4.dp, bottom = 48.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            items(shots, key = { it.id }) { shot -> Cell(shot, cache, thumbnailLongEdgePx(cell), onOpen) }
        }
    }
}

@Composable
private fun Cell(shot: LibraryShot, cache: ThumbnailCache<String, Bitmap>, longEdgePx: Int, onOpen: (LibraryShot) -> Unit) {
    val picture by produceState(shot.thumbnailPath?.let(cache::get), shot.thumbnailPath, longEdgePx) {
        val path = sourcePathOf(thumbnailSourceOf(shot.thumbnailPath) { File(it).isFile })
        value = when {
            path == null -> null
            else -> cache.get(path) ?: cacheAndReturn(path, LibraryThumbnailLoader.decode(path, longEdgePx), cache)
        }
    }
    val description = cellDescription(shot)
    Box(
        Modifier
            .fillMaxWidth()
            .aspectRatio(CELL_ASPECT_RATIO)
            .clip(RoundedCornerShape(10.dp))
            .background(Hand.White.copy(alpha = 0.08f))
            .clickable(role = Role.Button, onClickLabel = "Open") { onOpen(shot) }
            .semantics { contentDescription = description },
    ) {
        picture?.let { Image(it.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
    }
}

@Composable
private fun OnePhoto(shots: List<LibraryShot>, shot: LibraryShot, onShow: (LibraryShot) -> Unit, onClose: () -> Unit, onEdit: () -> Unit, onShare: () -> Unit, onDelete: () -> Unit) {
    var asking by remember { mutableStateOf(false) }
    BackHandler { if (asking) asking = false else onClose() }
    val pages = rememberPagerState(shots.indexOf(shot).coerceAtLeast(0)) { shots.size }
    val show by rememberUpdatedState(onShow)
    // The buttons below are about the photo in the middle, so they follow once it has arrived there.
    LaunchedEffect(pages, shots) { snapshotFlow { pages.settledPage }.collect { page -> shots.getOrNull(page)?.let(show) } }

    Column(Modifier.fillMaxSize().systemBarsPadding()) {
        HandButton("Back", onClose, Modifier.padding(horizontal = 16.dp), size = 30.dp)
        HorizontalPager(pages, Modifier.fillMaxWidth().weight(1f), key = { shots[it].id }, userScrollEnabled = !asking) { page ->
            val shown = shots[page]
            val path = openPathOf(shown)
            val look = remember(shown.id) { CloserLook() }
            // The next photo is seen whole, and so is this one when the user comes back.
            LaunchedEffect(look, pages.settledPage) { if (pages.settledPage != page) look.reset() }
            val close = look.isClose
            val picture by produceState<Bitmap?>(null, path, close) {
                if (value == null) value = LibraryThumbnailLoader.decode(path, 1600)
                // Looked at closely it needs more of its pixels.
                if (close) LibraryThumbnailLoader.decode(path, 2600)?.let { value = it }
            }
            Box(Modifier.fillMaxSize().closerLook(look, enabled = !asking).padding(12.dp)) {
                picture?.let { Image(it.asImageBitmap(), cellDescription(shown), Modifier.fillMaxSize(), contentScale = ContentScale.Fit) }
            }
        }
        if (asking) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 16.dp)) {
                HandText("Delete this photo?", 40.dp)
                HandText("The copy in your phone's gallery stays.", 26.dp, color = Hand.Grey, maxLines = 2)
                Spacer(Modifier.height(16.dp))
                MarkedButton("Delete", onDelete)
                HandButton("Keep it", { asking = false }, Modifier.fillMaxWidth().padding(top = 8.dp), size = 30.dp, align = Alignment.Center)
            }
        } else {
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 20.dp)) {
                HandButton("Edit", { if (!pages.isScrollInProgress) onEdit() }, Modifier.weight(1f), size = 36.dp, color = Hand.Yellow, align = Alignment.Center)
                HandButton("Send", { if (!pages.isScrollInProgress) onShare() }, Modifier.weight(1f), size = 36.dp, align = Alignment.Center)
                HandButton("Delete", { if (!pages.isScrollInProgress) asking = true }, Modifier.weight(1f), size = 36.dp, align = Alignment.Center)
            }
        }
    }
}
