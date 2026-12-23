package app.sightline.feature_develop

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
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
import app.sightline.feature_develop.hsl.HslEditor
import app.sightline.feature_develop.panels.ChangeFactory
import app.sightline.trace.Trace
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val Title = "Develop"
private const val UndoLabel = "Undo"
private const val RedoLabel = "Redo"
private const val ResetLabel = "Reset"
private const val DoneLabel = "Done"
private const val CancelLabel = "Cancel"

private const val UndoDescription = "Undo the last edit"
private const val UndoUnavailableDescription = "Undo. Nothing to undo."
private const val RedoDescription = "Redo the last undone edit"
private const val RedoUnavailableDescription = "Redo. Nothing to redo."
private const val ResetDescription = "Reset all edits"

/** Folder inside the app's files directory that edited photos are written to. */
private const val ExportFolderName = "exports"

/**
 * How long the "Saved" line stays on screen before the screen closes.
 *
 * WHY A DELAY AT ALL: the save now takes seconds, so the user needs to see that it finished and what
 * it wrote. Closing the instant the last byte lands would make a successful save and a screen that
 * crashed indistinguishable. Under a second is long enough to read four words and short enough not to
 * feel like the app is waiting for something.
 */
private const val SavedMessageMillis = 900L

/**
 * What TalkBack says about Done when the edits will be saved.
 *
 * WHY IT NAMES THE PHOTO AND NOT "THE EDITS": the promise is now specific - the *photo* that gets
 * saved carries the edits - and a label is the one place a screen-reader user learns whether tapping
 * Done will keep their work or discard it.
 */
private const val DoneSavesEditsDescription =
    "Done. Saves your edited photo and closes the editor."

/** What TalkBack says about Done on a photo nobody edited: there is nothing to render. */
private const val DoneSavesOriginalDescription = "Done. Saves the photo and closes the editor."

/**
 * What TalkBack says about Done on a device that cannot render.
 *
 * WHY IT IS A DIFFERENT SENTENCE: on a device without GLES 3.0 the export cannot run, so Done saves
 * the original. Saying "saves your edited photo" there would be the same lie this whole change is
 * about removing, only spoken.
 */
private const val DoneCannotRenderDescription =
    "Done. Saves the original photo, because this device cannot render your edits."

/** What TalkBack says about the Cancel action that Done becomes while a save is running. */
private const val CancelSaveDescription =
    "Cancel. Stops saving and leaves the original photo unchanged."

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

/** Height of the save progress bar. Thin: it reports, it does not compete with the photo. */
private val SaveProgressBarHeight = 3.dp

/**
 * The line shown in the panel's place when the preview has not said why it cannot render.
 *
 * WHY A FALLBACK EXISTS AT ALL: the panel is only replaced when [DevelopRenderStatus.Unavailable]
 * carries a reason, so this should never be read. A disabled editor that says nothing, though, is
 * the exact failure mode this screen was reported for, so the default says the true thing rather
 * than rendering an empty box.
 */
private const val RendererUnavailableFallback = "Edits are off: this device cannot render them."

/**
 * The second line under the reason: what still works.
 *
 * WHY IT IS SEPARATE FROM THE REASON: the reason is a device fact ("no OpenGL ES 3.0"), the promise
 * is about the user's photo ("Done keeps the original"). Folding them into one sentence would make a
 * long line that is truncated on a small screen at a large font scale, and the promise is the half
 * that must never be cut.
 */
private const val ControlsUnavailableDetail =
    "Your photo is unchanged. Done closes the editor and keeps the original."

/**
 * The develop screen: the editor the user lands on after taking a photo.
 *
 * Layout, top to bottom: a bar with undo, redo, reset and done; the photo; the slider panel for the
 * selected tool; the tool strip. The photo takes the space the other three do not need, which puts
 * the controls under the thumb and the image above them - the arrangement every photo editor uses,
 * because the image is what is being judged and the controls are what the hand reaches for.
 *
 * ## What Done does now
 *
 * The preview renders the edits, and `Done` saves them: [DevelopExportRunner] re-renders the same
 * recipe the preview is showing - the same `PreviewPipeline.toUniforms` list, at full resolution -
 * tile by tile into a temporary file, which is renamed onto its final name only once it is complete.
 * The original photograph is never written to, so a failed or cancelled save leaves it exactly as it
 * was and says why.
 *
 * A save is not instant on a 12 MP photo, so the screen shows it happening: a progress line with a
 * percentage that only moves forward (see [ExportProgressTracker]), and the option to cancel, which
 * leaves the original untouched.
 *
 * ## What this screen still admits, and when
 *
 * A device without OpenGL ES 3.0 cannot run the export. On such a device Done saves the original and
 * the notice from [PreviewPipeline.saveNotice] stays on screen - before, during and after the tap.
 * Falling back silently is the failure this screen exists to prevent, so the notice is a standing
 * statement about the state of the device, not a toast about an event.
 *
 * ## ALL FIVE TOOLS HAVE PANELS
 *
 * Light, Color (tone curves and the HSL mixer), Effects, Looks and Frame are wired to the recipe; the
 * screen's only job here is to hand the selected tool's recipe block down to [SliderPanel] and to
 * pass one `apply` lambda up, so no panel can reach the state holder's undo history directly.
 *
 * ## WHERE THE STATE LIVES
 *
 * One [DevelopState], remembered across recompositions, exposed to the UI as an immutable
 * [DevelopUiState] snapshot through a callback. The recipe inside that state is the only copy of any
 * value on this screen - no slider holds its own float, so a thumb cannot disagree with the recipe
 * that Done reports. Slider drags are bracketed with [DevelopState.beginGesture]/
 * [DevelopState.commitGesture] so one drag is one undo step.
 *
 * ## WHY THE PREVIEW IS GIVEN A STRING
 *
 * See [DevelopPreview]. Compose can skip a composable whose parameters are known-immutable and
 * unchanged; `Uri` is neither, so passing the `Uri` itself would make the image area re-run on every
 * frame of a slider drag. The conversion happens once, below.
 *
 * @param modifier applied to the root constraint box.
 * @param photoUri the captured photo to edit. Decoded once by [DevelopPreview] and rendered with
 *   the current recipe, then re-rendered at full resolution when Done is tapped.
 * @param initialRecipe the recipe to start from: the identity for a fresh shot, or a previously
 *   saved recipe when the user reopens one. Also the key of the state holder, so passing a different
 *   shot's recipe starts a fresh undo history rather than mixing two shots' edits.
 * @param onDone receives the final recipe when the user taps Done and the save has finished, or when
 *   it fell back to the original. The caller still owns publishing the file - this screen writes it
 *   into [exportDirectory] (or the app's own exports folder) and hands the recipe back, which keeps
 *   the gallery/MediaStore decision out of the editor.
 * @param exportDirectory where the edited file is written, or null for the app's private
 *   `files/exports` folder. A caller that wants the result in the gallery passes a directory it can
 *   publish from, or reads the file back by the name the screen reports.
 */
@Composable
fun DevelopScreen(
    modifier: Modifier = Modifier,
    photoUri: Uri,
    initialRecipe: EditRecipe = EditRecipe(),
    onDone: (EditRecipe) -> Unit,
    exportDirectory: File? = null,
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

    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val mainHandler = remember { Handler(Looper.getMainLooper()) }

    // One runner for the screen's life. It holds the application context, so it cannot leak the
    // Activity, and it is the object that knows whether this device can export at all.
    val runner = remember(context) { DevelopExportRunner(context) }

    // Measured once, not per recomposition: this reads a system service, and the answer cannot change
    // while the editor is open. A false answer is what keeps the notice on screen and Done honest.
    val canExport = remember(runner) { runner.canRenderEdits() }

    // The cancel flag is read from the export's own thread, so it is not a Compose state: a snapshot
    // write from a GL worker would be a race, and a `Boolean` in a closure would not be visible to it.
    val cancelRequested = remember(state) { AtomicBoolean(false) }

    var saveState by remember(state) { mutableStateOf<SaveState>(SaveState.Idle) }

    //
    // Whether the preview can show an edit, reported up by [DevelopPreview].
    //
    // WHY THE SCREEN HOLDS THIS: the sliders live below the preview and have no way to know that the
    // picture above them cannot change. Left live, they are the control the owner reported: "I am
    // editing the exposure and it is not working, but we are showing it". So the preview decides, the
    // screen switches the controls off, and the reason is on screen in one line.
    //
    // Seeded with Pending rather than Unavailable: on a working device the first frame arrives before
    // the user can reach a slider, and disabling the whole panel while a surface initialises would be
    // its own bug.
    var renderStatus by remember(state) {
        mutableStateOf<DevelopRenderStatus>(DevelopRenderStatus.Pending)
    }

    val rendererUnavailable = renderStatus as? DevelopRenderStatus.Unavailable
    val controlsEnabled = rendererUnavailable == null

    // Recorded once per change, so the session report shows the moment the editor stopped being
    // editable and the sentence the user was given.
    LaunchedEffect(renderStatus) {
        if (rendererUnavailable != null) {
            Trace.warn(
                PreviewPipeline.TRACE_AREA,
                "ui.controls.disabled",
                rendererUnavailable.reason,
            )
        }
    }

    // A save that is still running when the screen goes away must stop: it is holding an EGL context
    // and a temp file, and the user has left. The export checks this between tiles, so it stops within
    // one tile rather than at the end.
    DisposableEffect(state) {
        onDispose { cancelRequested.set(true) }
    }

    val edited = !PreviewPipeline.isIdentity(ui.recipe)
    val saveNotice = PreviewPipeline.saveNotice(edited = edited, exportAvailable = canExport)
    val saving = saveState is SaveState.Running

    // The save, as one action. Defined here rather than inline in the button so the fallback rules -
    // which are the honest part - are readable in one place.
    val saveEditedPhoto: () -> Unit = {
        cancelRequested.set(false)
        saveState = SaveState.Running(0f)
        val destination = exportDestination(context, photoUriString, exportDirectory)
        val recipe = state.recipe
        scope.launch {
            val outcome = withContext(Dispatchers.IO) {
                runner.export(
                    photoUri = photoUriString,
                    recipe = recipe,
                    destination = destination,
                    // Posted, not written: the export runs on a GL thread and Compose state belongs to
                    // the main thread. A progress bar is not worth a data race.
                    onProgress = { fraction ->
                        mainHandler.post { saveState = SaveState.Running(fraction) }
                    },
                    isCancelled = { cancelRequested.get() },
                )
            }
            saveState = saveStateOf(outcome)
            if (outcome is ExportOutcome.Saved || outcome is ExportOutcome.CopiedOriginal) {
                // Let the line be read before the screen closes. See [SavedMessageMillis].
                delay(SavedMessageMillis)
                onDone(recipe)
            }
        }
    }

    val onDoneClick: () -> Unit = {
        when {
            // Done becomes Cancel while a save runs: the alternative is a control that looks frozen.
            saving -> {
                cancelRequested.set(true)
                saveState = SaveState.Cancelled
            }

            // Nothing was edited, so there is nothing to render and nothing to explain.
            !edited -> onDone(state.recipe)

            // This device cannot render: fall back to the original, with the notice already on screen.
            !canExport -> onDone(state.recipe)

            // A previous attempt failed and its reason is on screen; tapping again leaves rather than
            // retrying, because a retry loop on a device that keeps failing is worse than the truth.
            saveState is SaveState.Failed -> onDone(state.recipe)

            else -> saveEditedPhoto()
        }
    }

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
                saving = saving,
                // Reset and undo change the recipe, and a recipe nothing draws is a control that
                // moves and changes nothing - so they follow the same switch as the sliders.
                controlsEnabled = controlsEnabled,
                doneLabel = if (saving) CancelLabel else DoneLabel,
                doneDescription = doneDescription(edited = edited, canExport = canExport, saving = saving),
                onUndo = { state.undo() },
                onRedo = { state.redo() },
                onReset = { state.reset() },
                onDone = onDoneClick,
            )

            // The disclosure, above the photo rather than in a toast after Done, and driven by
            // [PreviewPipeline.saveNotice] so it appears exactly when there is something to disclose:
            // a device that cannot export, or a build with the exporter switched off.
            if (saveNotice != null) {
                SaveNoticeLine(
                    text = saveNotice,
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            // What the save is doing, or what it did. Separate from the notice because the two say
            // different things: the notice is about the device, this is about the current attempt.
            SaveStatus(
                state = saveState,
                modifier = Modifier.fillMaxWidth(),
            )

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
                onRenderStatus = { status -> renderStatus = status },
            )

            if (controlsEnabled) {
                DevelopControls(
                    tool = ui.tool,
                    state = state,
                    recipe = ui.recipe,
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
            } else {
                //
                // The honest fallback: no sliders at all, and one line saying why.
                //
                // WHY THE PANEL IS REPLACED RATHER THAN GREYED OUT: a dimmed slider still invites a
                // drag, and this app cannot afford another "it looks live" control. The whole panel
                // and the tool strip are gone - there is no tool to choose because no tool can change
                // the picture - and the space they took holds the reason instead, so the layout does
                // not jump and the sentence is where the controls used to be.
                //
                // The photograph above is still shown, unedited, and Done still works: leaving the
                // editor with your original photo is honest; leaving it with a photo you believe you
                // edited is not.
                ControlsUnavailable(
                    reason = rendererUnavailable?.reason ?: RendererUnavailableFallback,
                    modifier = Modifier
                        .fillMaxWidth()
                        .navigationBarsPadding(),
                )
            }
        }
    }
}

/**
 * The panel's replacement when the preview cannot render: the reason, in one short line.
 *
 * WHY IT ALSO SAYS WHAT STILL WORKS: "edits are off" on its own reads as a broken app. The second
 * sentence says Done will keep the original, which is the same promise [PreviewPipeline.saveNotice]
 * makes above the photo - restated here because this is where the user's hand is.
 */
@Composable
private fun ControlsUnavailable(
    reason: String,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .background(SightlineColors.Surface)
            .padding(horizontal = Space.lg, vertical = Space.md),
        verticalArrangement = Arrangement.spacedBy(Space.xs),
    ) {
        Text(
            text = reason,
            style = MaterialTheme.typography.labelSmall,
            color = SightlineColors.Amber,
            maxLines = 2,
        )
        Text(
            text = ControlsUnavailableDetail,
            style = MaterialTheme.typography.labelSmall,
            color = SightlineColors.TextSecondary,
            maxLines = 2,
        )
    }
}

/** The range every effect slider spans: these are quantities, so 0 is off and 1 is full. */
private val EffectAmountRange = 0f..1f

/**
 * Why the tone curve is not on the Color panel.
 *
 * The curve pass samples a 256 x 1 ramp texture, and the pass factory binds an identity ramp because
 * nothing in this build fills it from the recipe. A curve drawn against an identity ramp renders the
 * input back, so the editor would be drawing a line that cannot change the photo.
 */
private const val CurveUnavailableNote =
    "Tone curve is off in this build: it reads an identity ramp, so a curve would not change the photo."

/**
 * Why the light leak, scratches and dust are not on the Effects panel.
 *
 * Leak drives the overlay pass, which samples an artwork texture that this build leaves transparent;
 * scratches and dust have no pass at all. All three would move a number and no pixel.
 */
private const val EffectsUnavailableNote =
    "Light leak, scratches and dust are off in this build: they read artwork nothing fills."

/**
 * Why the Looks panel holds no controls.
 *
 * The LUT pass samples an identity atlas, so a look - and the strength slider beside it - would render
 * the input back unchanged.
 */
private const val LooksUnavailableNote =
    "Looks are off in this build: the look pass reads an identity table, so a look would not change " +
        "the photo."

/**
 * The controls for the selected tool - and only the ones that can change a pixel.
 *
 * WHY THIS WRAPPER EXISTS: three of the recipe's controls - the tone curve, the look and the light
 * leak - moved a uniform that no shader can act on. `StandardPassFactory` binds an identity curve
 * ramp, an identity LUT atlas and a transparent overlay, because nothing in the app fills those
 * textures from the recipe yet, so a curve, a look and a leak are by construction sliders that cannot
 * change a pixel. Wiring them needs a texture upload this module does not own, so they are removed
 * from the screen rather than left live - a control that moves and changes nothing is the defect this
 * editor was reported for with exposure, and three more of them is not an improvement.
 *
 * The tool strip still offers all five tools, and each one now holds only honest controls: Color
 * holds the HSL mixer, Effects holds the five effects that reach a real uniform
 * ([PreviewPipeline.EffectControl]), and Looks says in one line that this build cannot render a look.
 * Light and Frame are handed unchanged to [SliderPanel], which already draws them.
 *
 * @param tool the selected tool.
 * @param state the develop state holder, which the HSL editor writes through directly.
 * @param recipe the current recipe. Panels read their values from it and hold no copy.
 * @param onApply called with a change for every edit a panel makes. Must be `DevelopState.apply`.
 * @param onGestureStart called once when a drag begins, before the first change.
 * @param onGestureEnd called once when the drag finishes.
 * @param modifier applied to the scrolling column.
 */
@Composable
private fun DevelopControls(
    tool: Tool,
    state: DevelopState,
    recipe: EditRecipe,
    onApply: (RecipeChange) -> Unit,
    onGestureStart: () -> Unit,
    onGestureEnd: () -> Unit,
    modifier: Modifier = Modifier,
) {
    when (tool) {
        Tool.LIGHT, Tool.FRAME -> SliderPanel(
            tool = tool,
            state = state,
            light = recipe.light,
            effects = recipe.effects,
            look = recipe.look,
            frame = recipe.frame,
            onApply = onApply,
            onGestureStart = onGestureStart,
            onGestureEnd = onGestureEnd,
            modifier = modifier,
        )

        Tool.COLOR -> ControlsColumn(modifier = modifier) {
            PanelHeading(text = "HSL mixer")
            HslEditor(state = state)
            Spacer(modifier = Modifier.height(Space.md))
            UnavailableControlNote(text = CurveUnavailableNote)
        }

        Tool.EFFECTS -> ControlsColumn(modifier = modifier) {
            PanelHeading(text = "Film effects")
            // The list is [PreviewPipeline.EffectControl]: the same entries the test walks to prove
            // that every slider on screen moves a uniform its shader declares.
            PreviewPipeline.EffectControl.entries.forEach { control ->
                PanelSlider(
                    label = control.label,
                    value = control.amount.read(recipe.effects),
                    range = EffectAmountRange,
                    onValueChange = { value ->
                        onApply(ChangeFactory.effect(control.amount, value))
                    },
                    onGestureStart = onGestureStart,
                    onGestureEnd = onGestureEnd,
                )
            }
            Spacer(modifier = Modifier.height(Space.md))
            UnavailableControlNote(text = EffectsUnavailableNote)
        }

        Tool.LOOKS -> ControlsColumn(modifier = modifier) {
            PanelHeading(text = "Looks")
            UnavailableControlNote(text = LooksUnavailableNote)
        }
    }
}

/**
 * The scrolling container every panel of this screen uses.
 *
 * WHY IT IS REPEATED FROM [SliderPanel] RATHER THAN REUSED: the two are the same four modifiers, but
 * the panel this screen builds must not depend on the one it delegates to, or removing a control from
 * a delegated panel would mean editing a file that also serves three others.
 */
@Composable
private fun ControlsColumn(
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(SightlineColors.Surface)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = Space.lg, vertical = Space.sm),
        content = content,
    )
}

/**
 * The one line that says why a control is not on screen.
 *
 * WHY IT IS SHOWN AT ALL: silently removing a control leaves a user who came looking for it with no
 * answer, and an answer is cheap. It is a label, not a warning: nothing is broken on this device, the
 * build simply has no artwork for that pass.
 */
@Composable
private fun UnavailableControlNote(
    text: String,
    modifier: Modifier = Modifier,
) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelSmall,
        color = SightlineColors.TextSecondary,
        maxLines = 3,
        modifier = modifier,
    )
}

/**
 * What the save is doing, as far as the screen is concerned.
 *
 * A value rather than a pair of booleans because the five states need five different lines, and
 * because "failed with a reason" and "cancelled" are different things to show a user - a cancel is
 * not an error and must not be worded like one.
 */
private sealed interface SaveState {

    /** Nothing has been attempted, or the last attempt's message has been superseded. */
    data object Idle : SaveState

    /** A save is running; [fraction] is 0..1 and never decreases. */
    data class Running(val fraction: Float) : SaveState

    /** The file was written. [name] is its file name, shown so the user can find it. */
    data class Saved(
        val name: String,
        val bytes: Long,
        val width: Int,
        val height: Int,
    ) : SaveState

    /** The user stopped it. The original is untouched. */
    data object Cancelled : SaveState

    /** Nothing was written and [reason] says why. The original is untouched. */
    data class Failed(val reason: String) : SaveState
}

/** Maps an [ExportOutcome] onto the screen's state. Total, so a new outcome breaks the compile. */
private fun saveStateOf(outcome: ExportOutcome): SaveState = when (outcome) {
    is ExportOutcome.Saved -> SaveState.Saved(
        name = File(outcome.path).name,
        bytes = outcome.bytes,
        width = outcome.width,
        height = outcome.height,
    )

    is ExportOutcome.CopiedOriginal -> SaveState.Saved(
        name = File(outcome.path).name,
        bytes = outcome.bytes,
        width = 0,
        height = 0,
    )

    is ExportOutcome.Cancelled -> SaveState.Cancelled

    is ExportOutcome.Failed -> SaveState.Failed(outcome.reason)
}

/** The line TalkBack reads for Done, which is also the one the fallback rules are written in. */
private fun doneDescription(edited: Boolean, canExport: Boolean, saving: Boolean): String = when {
    saving -> CancelSaveDescription
    !edited -> DoneSavesOriginalDescription
    canExport -> DoneSavesEditsDescription
    else -> DoneCannotRenderDescription
}

/**
 * Where the edited copy of [photoUri] goes.
 *
 * WHY NOT NEXT TO THE ORIGINAL: the original may be a `content://` row inside MediaStore, which this
 * screen has no write permission for and must not overwrite in any case. The app's own exports folder
 * is always writable, always private, and always a place a failed save can be cleaned out of; a caller
 * that wants the result published to the gallery passes [exportDirectory] and does the publishing
 * itself, which keeps a MediaStore write out of the editor.
 */
private fun exportDestination(context: Context, photoUri: String, directory: File?): File {
    val segment = Uri.parse(photoUri).lastPathSegment?.substringAfterLast(':')
    val name = if (segment.isNullOrBlank()) DevelopExport.FALLBACK_PHOTO_NAME else segment
    val target = directory ?: File(context.filesDir, ExportFolderName)
    return DevelopExport.destinationFor(name, target)
}

/**
 * The one line that says what Done will and will not save.
 *
 * WHY IT SITS HERE, ABOVE THE PHOTO, AND NOT IN A DIALOG: a dialog is dismissed and forgotten, and
 * a toast is gone before it is read. This is a standing statement about the current state of the
 * screen, so it stands where the user is already looking, for as long as the state is true. It is
 * one line of label text in the warning colour - not a banner, not a blocker - because the editor is
 * still fully usable; only the save is affected.
 *
 * WHY IT IS NOT DISMISSIBLE: dismissing it would leave the user editing a photograph whose edits will
 * not be saved, which is exactly the experience that produced the bug report.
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
 * The save's own line: a progress bar while it runs, then what happened.
 *
 * WHY A BAR AND NOT JUST A SPINNER: a full-resolution tiled export of a 12 MP photo takes seconds. A
 * spinner says "wait" and gives no way to tell a slow save from a stuck one; a percentage that only
 * moves forward says both "this is working" and "it is nearly done", which is the difference between
 * a user waiting and a user killing the app.
 */
@Composable
private fun SaveStatus(
    state: SaveState,
    modifier: Modifier = Modifier,
) {
    when (state) {
        SaveState.Idle -> Unit

        is SaveState.Running -> SaveProgressLine(
            fraction = state.fraction,
            modifier = modifier,
        )

        is SaveState.Saved -> SaveStatusLine(
            text = savedMessage(state),
            warning = false,
            modifier = modifier,
        )

        SaveState.Cancelled -> SaveStatusLine(
            text = "Save cancelled. The original photo is unchanged.",
            warning = true,
            modifier = modifier,
        )

        is SaveState.Failed -> SaveStatusLine(
            text = state.reason,
            warning = true,
            modifier = modifier,
        )
    }
}

/** "Saved IMG_0001-edited.png (4000 x 3000, 6.2 MB)", or the same without a size when unknown. */
private fun savedMessage(state: SaveState.Saved): String {
    val size = formatBytes(state.bytes)
    return if (state.width > 0 && state.height > 0) {
        "Saved ${state.name} (${state.width} x ${state.height}, $size)"
    } else {
        "Saved ${state.name} ($size)"
    }
}

/** A byte count in the units a person reads. Deliberately coarse: this is a caption, not a report. */
private fun formatBytes(bytes: Long): String {
    val kib = 1024.0
    val mib = kib * kib
    return when {
        bytes <= 0L -> "unknown size"
        bytes >= mib.toLong() -> String.format("%.1f MB", bytes / mib)
        bytes >= kib.toLong() -> String.format("%.0f KB", bytes / kib)
        else -> "$bytes bytes"
    }
}

/** The progress line: "Saving your edit 42%" over a thin bar. */
@Composable
private fun SaveProgressLine(
    fraction: Float,
    modifier: Modifier = Modifier,
) {
    val clamped = fraction.coerceIn(0f, 1f)
    val percent = (clamped * 100f).roundToInt()
    Column(
        modifier = modifier
            .background(SightlineColors.Ink)
            .padding(horizontal = Space.md, vertical = Space.xs),
        verticalArrangement = Arrangement.spacedBy(Space.xs),
    ) {
        Text(
            text = "Saving your edit $percent%",
            style = MaterialTheme.typography.labelSmall,
            color = SightlineColors.Amber,
            maxLines = 1,
        )
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(SaveProgressBarHeight)
                .clip(RoundedCornerShape(Radius.pill))
                .background(SightlineColors.Surface),
        ) {
            // fillMaxWidth(fraction) rather than an animated bar: the fraction is already the truth,
            // and animating it would make the bar disagree with the percentage beside it.
            Box(
                modifier = Modifier
                    .fillMaxWidth(clamped)
                    .height(SaveProgressBarHeight)
                    .background(SightlineColors.Amber),
            )
        }
    }
}

/** One line reporting the end of a save: the file it wrote, or why it wrote nothing. */
@Composable
private fun SaveStatusLine(
    text: String,
    warning: Boolean,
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
            color = if (warning) SightlineColors.Amber else SightlineColors.TextSecondary,
            maxLines = 3,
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
 *
 * WHY DONE'S LABEL IS A PARAMETER: while a save runs, Done is the way to stop it, and a control whose
 * label says "Done" while it cancels would be a trap. Everything else about the button - position,
 * size, emphasis - stays put so the bar does not move under the finger.
 *
 * @param controlsEnabled false when the preview cannot render the edits. Undo, redo and reset then
 *   change a recipe that nothing draws, which is the "it looks live" failure this screen was
 *   reported for, so they are disabled with the rest of the controls. Done stays live: leaving the
 *   editor with the original photo is a real thing to do.
 */
@Composable
private fun DevelopTopBar(
    canUndo: Boolean,
    canRedo: Boolean,
    saving: Boolean,
    controlsEnabled: Boolean,
    doneLabel: String,
    doneDescription: String,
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
            // Undo during a save would change the recipe the export is already rendering, so it is
            // held for the duration: what is being saved is what the user saw when they tapped Done.
            // And with no renderer, undo would change a recipe nothing draws - see [controlsEnabled].
            enabled = canUndo && !saving && controlsEnabled,
            onClick = onUndo,
        )
        BarAction(
            label = RedoLabel,
            description = if (canRedo) RedoDescription else RedoUnavailableDescription,
            enabled = canRedo && !saving && controlsEnabled,
            onClick = onRedo,
        )

        // Pushes reset and done to the trailing edge whatever the title and the undo pair measure.
        Spacer(modifier = Modifier.weight(1f))

        BarAction(
            label = ResetLabel,
            description = ResetDescription,
            enabled = !saving && controlsEnabled,
            onClick = onReset,
        )
        BarAction(
            label = doneLabel,
            description = doneDescription,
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
