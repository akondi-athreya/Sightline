package app.sightline.feature_develop

import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.sightline.core_ui.theme.MinTouchTarget
import app.sightline.core_ui.theme.Radius
import app.sightline.core_ui.theme.SightlineColors
import app.sightline.core_ui.theme.Space
import app.sightline.edit.recipe.EditRecipe

private const val Title = "Develop"
private const val UndoLabel = "Undo"
private const val RedoLabel = "Redo"
private const val ResetLabel = "Reset"
private const val DoneLabel = "Done"

private const val UndoDescription = "Undo the last edit"
private const val UndoUnavailableDescription = "Undo. Nothing to undo."
private const val RedoDescription = "Redo the last undone edit"
private const val RedoUnavailableDescription = "Redo. Nothing to redo."
private const val ResetDescription = "Reset all edits"
/**
 * What TalkBack says about Done.
 *
 * WHY IT NAMES THE EDIT LIST AND NOT "THE EDITS": the preview now renders the recipe, but the
 * export path does not, so tapping Done writes the original photograph plus a recipe file. A label
 * that promised "save these edits" would be the same lie the user already reported, only spoken.
 * This text is the honest form and it is the one the screen can back up today.
 */
private const val DoneDescription =
    "Done. Saves your edit list and closes the editor. The saved photo is not re-rendered yet."

/**
 * The tallest the slider panel may get.
 *
 * WHY A CAP AT ALL: the nine Light rows are about 600 dp of content. In a Column, an unweighted child
 * is measured before the weighted one, so an uncapped panel would claim 600 dp and leave the photo a
 * sliver on a 6-inch screen - the editor would open showing sliders and almost no picture. Capping
 * the panel at roughly five rows makes it scroll internally instead, and the image keeps the rest of
 * the screen. Five rather than three because the first five Light controls (exposure through blacks)
 * are the ones a user reaches for, and seeing them all at once is worth more than the extra image
 * height.
 *
 * WHAT THE CAP COSTS THE OTHER PANELS: the Color panel is taller than this - a square curve canvas
 * plus the HSL mixer - so the curve editor is partly below the fold until the user scrolls the
 * panel. That is accepted rather than worked around, because the alternative is an uncapped panel
 * that leaves the photo a sliver, and the whole point of the editor is that the image is being
 * judged while the controls move. The Effects, Looks and Frame panels are three to eight rows and
 * scroll the same way.
 */
private val SliderPanelMaxHeight = 300.dp

/**
 * The share of the screen height the slider panel may never exceed, whatever [SliderPanelMaxHeight]
 * says.
 *
 * WHY A FRACTION ON TOP OF THE FIXED CAP: in a [Column] the unweighted children are measured first
 * and the weighted child gets what is left. On a short window - a landscape rotation, a large
 * display-font scale, a phone whose system bars and tool strip together eat more than the 300 dp cap
 * assumes - "what is left" for the preview is nothing, and a weighted child that is measured with a
 * zero-height constraint draws an empty rectangle with no error anywhere. Capping the panel at a
 * fraction of the *actual* window keeps the image area alive on any device instead of only on the
 * 20:9 phone the layout was tuned on. Forty per cent rather than fifty because the tool strip and
 * the top bar take their own share, so the image still gets the larger half.
 */
private const val SliderPanelMaxHeightFraction = 0.4f

/**
 * The develop screen: the editor the user lands on after taking a photo.
 *
 * Layout, top to bottom: a bar with undo, redo, reset and done; the photo; the slider panel for the
 * selected tool; the tool strip. The photo takes the space the other three do not need, which puts
 * the controls under the thumb and the image above them - the arrangement every photo editor uses,
 * because the image is what is being judged and the controls are what the hand reaches for.
 *
 * WHAT THIS SCREEN DOES, AND WHAT IT STILL DOES NOT DO: the preview renders the edits. The recipe
 * is handed to [DevelopPreview], which hosts the GL surface and draws the recipe through it, falling
 * back to the plain bitmap (with a visible note) on a device that cannot render. What it does *not*
 * do is re-render the photo on save: Done hands back the [EditRecipe], and the caller writes the
 * original photograph. That gap is the one thing this screen must never hide, so it is stated in
 * words above the photo whenever the recipe carries an edit ([PreviewPipeline.saveNotice]), and
 * Done's own accessibility description says the same. Everything else is real: the sliders move,
 * the recipe is updated, undo and redo work, and the recipe is the complete, replayable description
 * of the session. Nothing here fakes a filter - and nothing here pretends the filter was saved.
 *
 * ALL FIVE TOOLS HAVE PANELS. Light, Color (tone curves and the HSL mixer), Effects, Looks and Frame
 * are wired to the recipe; the screen's only job here is to hand the selected tool's recipe block
 * down to [SliderPanel] and to pass one `apply` lambda up, so no panel can reach the state holder's
 * undo history directly.
 *
 * WHERE THE STATE LIVES: one [DevelopState], remembered across recompositions, exposed to the UI as
 * an immutable [DevelopUiState] snapshot through a callback. The recipe inside that state is the
 * only copy of any value on this screen - no slider holds its own float, so a thumb cannot disagree
 * with the recipe that Done reports. Slider drags are bracketed with
 * [DevelopState.beginGesture]/[DevelopState.commitGesture] so one drag is one undo step.
 *
 * WHY THE PREVIEW IS GIVEN A STRING: see [DevelopPreview]. Compose can skip a composable whose
 * parameters are known-immutable and unchanged; `Uri` is neither, so passing the `Uri` itself would
 * make the image area re-run on every frame of a slider drag. The conversion happens once, below.
 *
 * @param modifier applied to the root constraint box.
 * @param photoUri the captured photo to edit. Decoded once by [DevelopPreview] and rendered with
 *   the current recipe.
 * @param initialRecipe the recipe to start from: the identity for a fresh shot, or a previously
 *   saved recipe when the user reopens one. Also the key of the state holder, so passing a different
 *   shot's recipe starts a fresh undo history rather than mixing two shots' edits.
 * @param onDone receives the final recipe when the user taps Done. The caller owns saving it; this
 *   screen does no I/O, which keeps the persistence format ([EditRecipe] and its codec) out of the
 *   UI and makes the screen testable without a file system.
 */
@Composable
fun DevelopScreen(
    modifier: Modifier = Modifier,
    photoUri: Uri,
    initialRecipe: EditRecipe = EditRecipe(),
    onDone: (EditRecipe) -> Unit,
) {
    val state = remember(initialRecipe) { DevelopState(initialRecipe = initialRecipe) }

    // The single thing the composition reads. Seeded from the holder and then kept current by the
    // callback, which fires on the same thread as the gesture - so the slider moves in the frame the
    // finger moved, not one frame later.
    var ui by remember(state) { mutableStateOf(state.ui) }

    // The subscription is tied to the composition, not to the screen's lifetime: a state holder that
    // outlives the composition (a back stack entry) must not hold a reference to a snapshot lambda
    // belonging to a disposed screen, or a drag from a stale gesture would write to a dead state.
    DisposableEffect(state) {
        state.onChange = { snapshot -> ui = snapshot }
        onDispose { state.onChange = null }
    }

    // One conversion, so the image area's parameters are stable across a drag. See the KDoc above.
    val photoUriString = remember(photoUri) { photoUri.toString() }

    // WHY THE WINDOW HEIGHT IS READ HERE: the slider panel's cap has to be a function of the space
    // this screen actually got, not a constant chosen on one phone. See
    // [SliderPanelMaxHeightFraction]. BoxWithConstraints is the only way to see that measurement
    // before the Column measures its children.
    BoxWithConstraints(
        modifier = modifier
            .fillMaxSize()
            .background(SightlineColors.Ink),
    ) {
        val panelMaxHeight = minOf(SliderPanelMaxHeight, maxHeight * SliderPanelMaxHeightFraction)

        Column(modifier = Modifier.fillMaxSize()) {
            DevelopTopBar(
                canUndo = ui.canUndo,
                canRedo = ui.canRedo,
                onUndo = { state.undo() },
                onRedo = { state.redo() },
                onReset = { state.reset() },
                // Read from the holder rather than from the snapshot: they are equal, but the
                // holder is the source of truth, and this is the one place the whole recipe leaves
                // the screen.
                onDone = { onDone(state.recipe) },
            )

            // The save gap, stated before the photo rather than in a toast after Done. It is shown
            // only when there is an edit, because saving an untouched photo is not a lie; and it is
            // driven by [PreviewPipeline.saveNotice], so the day the exporter lands the notice
            // disappears from here without another edit to this file.
            val edited = !PreviewPipeline.isIdentity(ui.recipe)
            val saveNotice = PreviewPipeline.saveNotice(edited = edited)
            if (saveNotice != null) {
                SaveNoticeLine(
                    text = saveNotice,
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            // The one weighted child, so it takes every pixel the other three do not claim. It is
            // also the reason the panel above is capped: an unweighted sibling that asks for more
            // than it should is what collapses this to zero height.
            //
            // The recipe is what makes the sliders work: DevelopPreview keys its GL re-render on
            // the recipe's content, so this parameter changing is the whole signal the preview
            // needs, and a recomposition that leaves the recipe alone costs it nothing.
            DevelopPreview(
                photoUri = photoUriString,
                recipe = ui.recipe,
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
            )

            SliderPanel(
                tool = ui.tool,
                state = state,
                light = ui.recipe.light,
                effects = ui.recipe.effects,
                look = ui.recipe.look,
                frame = ui.recipe.frame,
                // Every panel writes through this one door, so no panel needs to know that undo,
                // redo and drag coalescing exist - `apply` already handles all three.
                onApply = { change -> state.apply(change) },
                onGestureStart = { state.beginGesture() },
                onGestureEnd = { state.commitGesture() },
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = panelMaxHeight),
            )

            ToolStrip(
                selected = ui.tool,
                onSelect = { tool -> state.selectTool(tool) },
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding(),
            )
        }
    }
}

/**
 * The one line that says what Done will and will not save.
 *
 * WHY IT SITS HERE, ABOVE THE PHOTO, AND NOT IN A DIALOG: a dialog is dismissed and forgotten, and
 * a toast is gone before it is read. This is a standing statement about the current state of the
 * screen, so it stands where the user is already looking, for as long as the state is true. It is
 * one line of label text in the warning colour - not a banner, not a blocker - because the editor
 * is still fully usable; only the export is missing.
 *
 * WHY IT IS NOT DISMISSIBLE: dismissing it would leave the user editing a photograph that is being
 * previewed but not saved, which is exactly the experience that produced the bug report.
 */
@Composable
private fun SaveNoticeLine(
    text: String,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier
            .background(SightlineColors.Ink)
            .padding(horizontal = Space.md, vertical = Space.xs),
        contentAlignment = Alignment.CenterStart,
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            color = SightlineColors.Amber,
            maxLines = 2,
        )
    }
}

/**
 * Title on the left, undo and redo beside it, reset and done on the right.
 *
 * WHY TEXT AND NOT ARROWS: the app has no icon dependency, and an undo arrow drawn by hand is the
 * one glyph users judge an app by - a slightly wrong curve reads as "unfinished" in a way the word
 * "Undo" never does. The words also survive translation and a 2x font scale without changing shape.
 *
 * WHY THE BUTTONS STAY IN PLACE WHEN DISABLED: a control that disappears when unavailable makes the
 * bar jump and hides the affordance exactly when the user is looking for it. They are drawn in
 * [SightlineColors.TextDisabled], made non-clickable, and report `disabled()` to TalkBack, so a
 * sighted user and a screen-reader user get the same answer.
 */
@Composable
private fun DevelopTopBar(
    canUndo: Boolean,
    canRedo: Boolean,
    onUndo: () -> Unit,
    onRedo: () -> Unit,
    onReset: () -> Unit,
    onDone: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .background(SightlineColors.Ink)
            .statusBarsPadding()
            .padding(horizontal = Space.md, vertical = Space.sm),
        horizontalArrangement = Arrangement.spacedBy(Space.xs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = Title,
            style = MaterialTheme.typography.titleMedium,
            color = SightlineColors.TextPrimary,
            maxLines = 1,
            modifier = Modifier.padding(end = Space.sm),
        )

        BarAction(
            label = UndoLabel,
            description = if (canUndo) UndoDescription else UndoUnavailableDescription,
            enabled = canUndo,
            onClick = onUndo,
        )
        BarAction(
            label = RedoLabel,
            description = if (canRedo) RedoDescription else RedoUnavailableDescription,
            enabled = canRedo,
            onClick = onRedo,
        )

        // Pushes reset and done to the trailing edge whatever the title and the undo pair measure.
        Spacer(modifier = Modifier.weight(1f))

        BarAction(
            label = ResetLabel,
            description = ResetDescription,
            enabled = true,
            onClick = onReset,
        )
        BarAction(
            label = DoneLabel,
            description = DoneDescription,
            enabled = true,
            emphasised = true,
            onClick = onDone,
        )
    }
}

/**
 * A text action in the top bar.
 *
 * Height is a minimum so the target never falls below [MinTouchTarget] and the label still grows at
 * a large font scale. [emphasised] is used only by Done: it is the action that leaves the screen, so
 * it is the one that should be findable without reading every label.
 */
@Composable
private fun BarAction(
    label: String,
    description: String,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    emphasised: Boolean = false,
) {
    val shape = RoundedCornerShape(Radius.pill)
    Box(
        modifier = modifier
            .heightIn(min = MinTouchTarget)
            .clip(shape)
            .background(
                if (emphasised) SightlineColors.SurfaceHigh else SightlineColors.Surface,
            )
            .border(
                width = 1.dp,
                color = if (emphasised) SightlineColors.AmberDim else SightlineColors.Hairline,
                shape = shape,
            )
            .clickable(
                enabled = enabled,
                role = Role.Button,
                onClickLabel = description,
                onClick = onClick,
            )
            .semantics {
                contentDescription = description
                if (!enabled) disabled()
            }
            .padding(horizontal = Space.md),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = when {
                !enabled -> SightlineColors.TextDisabled
                emphasised -> SightlineColors.Amber
                else -> SightlineColors.TextPrimary
            },
            maxLines = 1,
        )
    }
}
