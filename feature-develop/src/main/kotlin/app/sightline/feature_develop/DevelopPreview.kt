package app.sightline.feature_develop

import android.app.ActivityManager
import android.content.ContentResolver
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import app.sightline.core_ui.theme.Radius
import app.sightline.core_ui.theme.SightlineColors
import app.sightline.core_ui.theme.Space
import app.sightline.edit.recipe.EditRecipe
import app.sightline.feature_develop.gl.FrameListener
import app.sightline.feature_develop.gl.GlSurfaceHost
import app.sightline.feature_develop.gl.StandardPassFactory
import app.sightline.feature_develop.gl.SourceImage
import app.sightline.render.graph.StandardPasses
import app.sightline.trace.Trace
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.max
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/** Where the shader sources live inside the APK. */
private const val SHADER_ASSET_DIRECTORY: String = "shaders"

private const val TAG = "DevelopPreview"

/** What TalkBack says about the photograph while the edits are being rendered. */
private const val EditedPhotoDescription = "Captured photo with your edits applied."

/** What TalkBack says about the photograph when the edits could not be rendered. */
private const val UneditedPhotoDescription = "Captured photo. Your edits are not shown on it."

private const val LoadingText = "Loading photo"

/** The one line shown when the preview cannot render the edits. */
private const val RendererUnsupportedNote =
    "Edits are off: this device has no OpenGL ES 3.0 preview."

private const val RendererFailedNote = "Edits are off: the preview renderer could not start."

private const val RendererSilentNote = "Edits are off: the preview renderer did not respond."

/** TalkBack for the note above; the visible line is deliberately short. */
private const val RendererNoteDescription =
    "Your edits are not shown on the photo. The preview renderer is unavailable on this device, " +
        "so the original photo is displayed instead."

/**
 * The OpenGL ES version the preview's render targets need.
 *
 * `0x00030000` is GLES 3.0, which `RenderTarget`'s half-float intermediates and the shaders'
 * `texelFetch` both require. Checked before a surface is built, because asking for a context the
 * device cannot create is the one failure mode with no callback: the view simply never draws and
 * the user sees a black rectangle with nothing in the log to explain it.
 */
private const val RequiredGlEsVersion = 0x00030000

/**
 * How long to wait for the render surface's first frame before assuming it will not arrive.
 *
 * A context that fails to create on a device that reports GLES 3.0 fails *silently*:
 * `onSurfaceCreated` is never called, no exception is thrown and nothing is logged. The bitmap stays
 * on screen (which is the graceful part), but without a deadline the app would never tell the user
 * that the edits are not being shown. Two and a half seconds is far longer than a first frame takes
 * on any working device and short enough that a user who moves a slider notices the note appear.
 */
private const val GlFirstFrameTimeoutMillis = 2_500L

/**
 * How long the one retry waits for a frame before the surface is declared silent.
 *
 * WHY THERE IS A RETRY AT ALL: the source bitmap is handed to the render host through a one-slot
 * mailbox that the first frame after the post consumes, and a post that arrives before the graph
 * exists is dropped. The composition posts it exactly once per decoded bitmap, so a single dropped
 * post used to mean the preview would never have a texture - the surface would draw nothing, the
 * decoded bitmap would stay on screen, and every slider would move a recipe that never reached a
 * pixel. Re-posting the source and the newest recipe after the first deadline costs one texture
 * upload and turns a permanent, silent failure into a 2.5-second delay. The second deadline is
 * shorter because a surface that has not answered by then is not going to.
 */
private const val GlRetryTimeoutMillis = 1_500L

/** Nanoseconds in a millisecond, for the first-frame measurement. */
private const val NANOS_PER_MILLI = 1_000_000L

/**
 * How long after a recipe change the preview may take to draw a frame before it is reported stalled.
 *
 * WHY THIS IS MEASURED AND NOT ENFORCED: "a slider drag must change the picture within one frame" is
 * the contract the whole screen rests on, and a session report that can show "a frame followed every
 * submission" is worth more than any comment. It does not switch the controls off, though: a single
 * missed frame can be a busy device, a coalesced drag or a pause, and disabling the editor on one
 * measurement would be a worse bug than the one it was guarding. Only the first-frame failure - a
 * surface that never answered at all - disables the controls, because that verdict cannot change.
 *
 * 1.2 s is roughly seventy frames: far longer than a render thread needs, short enough that the line
 * appears in the same trace as the drag that caused it.
 */
private const val StalledFrameTimeoutMillis = 1_200L

// region Pure preview policy (Android-free, executed by PreviewLoadPolicyTest)
//
// WHY THIS REGION IS FREE OF ANDROID TYPES: the two decisions that made the Develop screen show a
// blank rectangle - which scheme a photo address uses, and how far to subsample it - are ordinary
// arithmetic and string matching. Keeping them out of the decode means a JVM unit test can execute
// the real code (not a copy of it) on a build machine with no device and no Android SDK, which is
// the only way this class of bug stays fixed. The region is delimited so the test harness can lift
// these declarations verbatim out of this file.

/** The longest edge, in pixels, the preview is decoded to. */
internal const val TargetLongEdgePx = 1080

/**
 * The smallest target the sample-size maths accepts.
 *
 * WHY A FLOOR AND NOT A GUARD: a caller passing 0 (a half-initialised config, a future preview
 * size that was not set) would divide by zero in the ratio and, with a naive loop, never terminate.
 * Clamping to one pixel keeps the function total: it always returns a usable power of two.
 */
private const val MinTargetLongEdgePx = 1

private const val ContentScheme = "content://"
private const val FileScheme = "file://"

/**
 * How the bytes behind a photo address must be opened.
 *
 * WHY THIS IS A VALUE AND NOT AN `if` INSIDE THE DECODE: a `content://` URI is an opaque handle
 * into a `ContentProvider`. Its `path` is an identifier inside the provider, *not* a filesystem
 * path, so `File(uri.path)` opens nothing and returns null - which the UI draws as an empty box.
 * The scheme decision is the single point where that mistake can be made, so it is made once, in
 * one pure function, and tested for every scheme the app can actually be handed.
 */
enum class LoadStrategy {
    /** `content://`, a `MediaStore` row: must go through [ContentResolver.openInputStream]. */
    CONTENT,

    /** `file://`, the private master in `filesDir/originals`: must be opened as a file. */
    FILE,

    /** Anything else (`http://`, an empty string, a bare path): nothing this screen can open. */
    UNSUPPORTED,
}

/**
 * Chooses how [photoUri] should be opened.
 *
 * Case-insensitive because the scheme is defined that way and a hand-edited address or a provider
 * that upper-cases it must not silently fall through to [LoadStrategy.UNSUPPORTED]. A leading or
 * trailing space is not trimmed: an address with whitespace in it is broken, and quietly repairing
 * it here would hide the caller's bug.
 */
fun loadStrategyFor(photoUri: String): LoadStrategy = when {
    photoUri.startsWith(ContentScheme, ignoreCase = true) -> LoadStrategy.CONTENT
    photoUri.startsWith(FileScheme, ignoreCase = true) -> LoadStrategy.FILE
    else -> LoadStrategy.UNSUPPORTED
}

/**
 * The subsampling factor to decode a [width] x [height] photo with for a preview whose long edge
 * should be about [targetLongEdge] pixels.
 *
 * WHY THIS FORMULA: `BitmapFactory` honours only powers of two in practice, so the factor is the
 * smallest power of two that brings the long edge down to at most the target. That is the smallest
 * decode that still fills the preview - 4000 px down to 1080 subsamples by 4, giving 1000 px, which
 * is still more pixels than the preview box can show. The previous loop used the opposite rule (the
 * largest power of two that stayed *above* the target), so a 12 MP shot was decoded at 2000 px:
 * four times the pixels and memory for nothing visible.
 *
 * WHY THE GUARDS: a bounds decode that failed reports `outWidth = -1`, and a caller can pass 0 for
 * a target that was never set. Neither may reach a division or a loop that assumes a positive
 * number: a zero or negative source dimension returns 1 (nothing to subsample, and no divide by
 * zero), and the target is clamped to at least [MinTargetLongEdgePx]. The loop also refuses to
 * sample past the source itself, so the result can never be so large that the decoder is asked for
 * a zero-pixel image.
 */
fun sampleSizeFor(
    width: Int,
    height: Int,
    targetLongEdge: Int = TargetLongEdgePx,
): Int {
    if (width <= 0 || height <= 0) return 1
    val target = targetLongEdge.coerceAtLeast(MinTargetLongEdgePx)
    val longEdge = max(width, height)
    val ratio = longEdge.toDouble() / target.toDouble()
    var sample = 1
    while (sample.toLong() * 2L <= longEdge.toLong() && sample.toDouble() < ratio) {
        sample *= 2
    }
    return sample
}

// endregion

/**
 * The develop screen's preview area: the decoded photo, and - when there is an edit to show - the
 * GL surface that renders it.
 *
 * ## What changed, and why
 *
 * This used to draw the decoded bitmap and nothing else, with a permanent "preview pending" badge
 * admitting it. That badge was honest but it was also the product: a user dragged exposure, saw
 * nothing happen, and reported the app as broken - which it was. The render path (`GlSurfaceHost`,
 * `RenderHost`, `RenderGraph`, `RecipeUniforms`, `RenderScheduler`) existed and was tested; nothing
 * connected it to the screen. This composable is that connection, and [PreviewPipeline] holds the
 * decisions it makes so they can be tested without a device.
 *
 * ## The four states, and what the user sees in each
 *
 *  1. **Decoding.** The previous photo's bitmap or a one-line "Loading photo" - never a black box.
 *  2. **Loaded, nothing edited.** The plain bitmap. No GL context is created at all: rendering a
 *     photo nobody edited through fourteen passes risks a driver difference for no gain, and the
 *     first thing a user sees after taking a photo must be that photo (see
 *     [PreviewPipeline.isIdentity]).
 *  3. **Loaded, edited.** The bitmap *underneath* an `AndroidView` hosting the GL surface, which
 *     is removed only once the surface reports a finished frame. That ordering is the whole reason
 *     the user never sees a black rectangle during initialisation: a `GLSurfaceView` is opaque and
 *     draws nothing until its first frame, and the decoded bitmap covers it until then.
 *  4. **Loaded, edited, no renderer.** The plain bitmap plus one visible line saying the edits are
 *     not shown, and the slider panel replaced by the same line (see [DevelopRenderStatus]). A
 *     device that cannot render must still show the photograph, and it must not offer a control
 *     that moves a recipe nothing will draw - that is exactly the lie that produced the bug report.
 *
 * ## Why the recipe is a parameter and the photo is a String
 *
 * The photo address arrives as a [String] because Compose can only skip a composable whose
 * parameters it knows to be immutable, and `Uri` is not. The recipe must arrive as an [EditRecipe]
 * and *must* re-run this composable when it changes - that is how a slider frame reaches the GPU -
 * so it is passed by value and the decode is keyed on the address, not on it. Re-running costs a
 * key fold and a `submitRecipe` post; it does not re-decode and does not re-upload the texture.
 *
 * ## What this composable does NOT promise
 *
 * The preview renders at preview resolution. `Done` hands the caller the recipe; the exported file
 * is not re-rendered yet, and [DevelopScreen] says so on screen. See
 * [PreviewPipeline.SAVE_RENDERS_THE_LOOK].
 *
 * @param photoUri the captured photo, as produced by the camera module.
 * @param recipe the edit to show. Identity means "show the bitmap and skip GL".
 * @param modifier applied to the root box. The caller gives it the space between the top bar and
 *   the slider panel.
 * @param onRenderStatus called with the current [DevelopRenderStatus] whenever it changes, so the
 *   screen can switch its controls off instead of leaving them live. Defaulted so a caller that only
 *   wants the picture (a preview, a harness) does not have to care.
 */
@Composable
fun DevelopPreview(
    photoUri: String,
    recipe: EditRecipe,
    modifier: Modifier = Modifier,
    onRenderStatus: (DevelopRenderStatus) -> Unit = {},
) {
    val context = LocalContext.current
    val resolver = context.contentResolver

    // Keyed on the URI, so a different photo decodes once and a recomposition for any other reason
    // decodes nothing. The decode runs off the main thread because it is file I/O plus a JPEG
    // decode: doing it inline would drop frames on the very first frame of the screen.
    val preview by produceState<PreviewState>(
        initialValue = PreviewState.Loading,
        key1 = photoUri,
    ) {
        value = PreviewState.Loading
        value = withContext(Dispatchers.IO) { decodePreview(resolver, photoUri) }
    }

    val loaded = preview as? PreviewState.Loaded
    val edited = remember(recipe) { !PreviewPipeline.isIdentity(recipe) }
    val glSupported = remember(context) { deviceSupportsGlEs3(context) }

    // The device's capability, recorded once per screen: the first thing a session report has to
    // settle is whether the GL path was even reachable. A `false` here means every slider on the
    // screen is dead by construction, and the note below says so.
    LaunchedEffect(glSupported) {
        Trace.info(
            PreviewPipeline.TRACE_AREA,
            "gl.device",
            "gles3_supported=" + glSupported,
        )
    }

    // The surface is built only when there is an edit to draw on it. `remember` keyed on the
    // decision, so returning to the identity (Reset) tears the context down instead of leaving an
    // idle GL surface under a bitmap.
    val wantsGl = PreviewPipeline.shouldRenderThroughGl(recipe, glSupported)
    val decision = PreviewPipeline.glDecision(recipe, glSupported)

    // Recorded on every *transition*, not on every drag frame: a decision that flips from
    // `skipped:identity` to `render` is the moment the preview takes over from the bitmap, and it is
    // the line a report needs in order to say which half of the path was live.
    LaunchedEffect(decision) {
        Trace.info(
            PreviewPipeline.TRACE_AREA,
            "gl.decision",
            decision + ", edits=" + PreviewPipeline.editSummary(recipe),
        )
    }

    val attempt = remember(wantsGl, context) {
        if (wantsGl) buildSurfaceHost(context) else HostAttempt.NotWanted
    }
    val host = (attempt as? HostAttempt.Ready)?.host

    // True once the surface has produced a frame: the point at which the bitmap underneath can go.
    var surfaceLive by remember(host) { mutableStateOf(false) }

    // True when the surface was asked for and never answered. See [GlFirstFrameTimeoutMillis].
    var surfaceSilent by remember(host) { mutableStateOf(false) }

    val mainHandler = remember { Handler(Looper.getMainLooper()) }
    val firstFrameSeen = remember(host) { AtomicBoolean(false) }

    //
    // Every frame the surface reports, counted off the composition.
    //
    // WHY A COUNTER AND NOT COMPOSE STATE: this is written on the render thread for every frame, and
    // a snapshot write per frame would recompose the whole preview sixty times a second - a cost paid
    // for a number nobody is looking at. It is read only after a delay, by the stall check below.
    val frameCounter = remember(host) { AtomicInteger(0) }

    // The newest recipe and photo, readable from the watchdog below without re-keying it: an effect
    // restarted by every drag frame could never measure silence.
    val latestRecipe = rememberUpdatedState(recipe)
    val latestLoaded = rememberUpdatedState(loaded)

    DisposableEffect(host) {
        val active = host
        if (active == null) {
            // Nothing was built, so there is nothing to release.
            onDispose { }
        } else {
            val builtAtNanos = System.nanoTime()
            val listener = FrameListener<EditRecipe> {
                // Called on the render thread. State is written on the main thread only, which is
                // the one rule Compose's snapshot system asks a listener to follow.
                frameCounter.incrementAndGet()
                if (firstFrameSeen.compareAndSet(false, true)) {
                    // The measurement the 0.9.7 report could not produce: whether a frame ever
                    // arrived, and how long it took. Written from the render thread because that is
                    // where the fact is; the trace recorder is thread-safe for exactly this.
                    val elapsedMillis = (System.nanoTime() - builtAtNanos) / NANOS_PER_MILLI
                    Trace.info(
                        PreviewPipeline.TRACE_AREA,
                        "gl.first_frame",
                        "after_ms=" + elapsedMillis + ", edits=" +
                            PreviewPipeline.editSummary(latestRecipe.value),
                    )
                    mainHandler.post {
                        surfaceLive = true
                        surfaceSilent = false
                    }
                }
            }
            active.host.addFrameListener(listener)
            onDispose {
                active.host.removeFrameListener(listener)
                // The release is posted to the render thread by the host itself; this is the last
                // moment at which it can be done, because the renderer has no destroy callback.
                active.dispose()
            }
        }
    }

    val bitmap = loaded?.bitmap

    // A context that fails to create on a device that claims GLES 3.0 fails with no callback at
    // all. Without this deadline the app would keep drawing the original photo forever and never
    // say that the edits are missing. It also retries once (see [GlRetryTimeoutMillis]), because the
    // source hand-over is one-shot: a single dropped post is otherwise permanent.
    //
    // KEYED ON THE SOURCE AS WELL AS THE HOST: a surface with no texture cannot draw, so starting the
    // clock before the photo has decoded would report a working renderer as silent on a device that
    // is merely slow to decode - and then switch the user's controls off for no reason.
    LaunchedEffect(host, bitmap) {
        val active = host ?: return@LaunchedEffect
        if (bitmap == null) {
            return@LaunchedEffect
        }
        delay(GlFirstFrameTimeoutMillis)
        if (surfaceLive) {
            return@LaunchedEffect
        }
        Trace.warn(
            PreviewPipeline.TRACE_AREA,
            "gl.silent",
            "no frame after " + GlFirstFrameTimeoutMillis + "ms; reposting the source and recipe",
        )
        val image = latestLoaded.value?.let { state ->
            sourceImageOf(state.bitmap, state.sourceWidth, state.sourceHeight)
        }
        if (image != null) {
            active.setSource(image)
        }
        active.submitRecipe(latestRecipe.value)
        delay(GlRetryTimeoutMillis)
        if (!surfaceLive) {
            surfaceSilent = true
            Trace.warn(
                PreviewPipeline.TRACE_AREA,
                "gl.silent.given_up",
                "no frame after a retry; the edits cannot be shown on this device",
            )
        }
    }

    // The source is uploaded once per decoded bitmap, not once per slider frame: `installSource`
    // re-uploads the texture, and doing that sixty times a second would be the whole frame budget.
    LaunchedEffect(host, bitmap) {
        if (host != null && bitmap != null && loaded != null) {
            host.setSource(
                sourceImageOf(bitmap, loaded.sourceWidth, loaded.sourceHeight),
            )
        }
    }

    // Keyed on the recipe's *content*, not on the composition: a recomposition that did not change
    // the picture must not cost a frame. This is what [PreviewPipeline.renderKey] is for.
    val renderKey = PreviewPipeline.renderKey(recipe)
    LaunchedEffect(host, renderKey) {
        val summary = PreviewPipeline.editSummary(recipe)
        if (host != null) {
            val framesBefore = frameCounter.get()
            host.submitRecipe(recipe)
            // The contract the preview depends on, stated as data: what was edited, and a digest of
            // the uniforms that edit maps to. Two consecutive lines with the same digest mean the
            // recipe changed and the pipeline did not - the failure this screen was reported for,
            // and one nothing on the device could previously see.
            Trace.info(
                PreviewPipeline.TRACE_AREA,
                "recipe.submitted",
                summary + ", uniforms=" +
                    PreviewPipeline.uniformDigest(PreviewPipeline.toUniforms(recipe)),
            )
            // ... and then: did the surface actually draw it? This is the one measurement that
            // separates "the slider works" from "the slider moves", and it is the sentence the
            // 0.9.7 report could not support either way.
            delay(StalledFrameTimeoutMillis)
            if (frameCounter.get() == framesBefore && !surfaceLive) {
                Trace.warn(
                    PreviewPipeline.TRACE_AREA,
                    "gl.stalled",
                    "no frame within " + StalledFrameTimeoutMillis + "ms of a recipe change: " +
                        summary,
                )
            } else if (frameCounter.get() == framesBefore) {
                Trace.warn(
                    PreviewPipeline.TRACE_AREA,
                    "gl.stalled",
                    "the surface is live but drew nothing for " + StalledFrameTimeoutMillis +
                        "ms after a recipe change: " + summary,
                )
            }
        } else if (edited) {
            // There is an edit and nowhere to draw it. Either the device has no GLES 3.0 or the
            // surface could not be built; both are reported above, and this line ties them to the
            // user's action so a report can say "the drag arrived and was not routed".
            Trace.warn(
                PreviewPipeline.TRACE_AREA,
                "recipe.unrouted",
                summary + " (no GL surface to render it on)",
            )
        }
    }

    // The one place the screen's controls are switched off. See [DevelopRenderStatus].
    val renderStatus: DevelopRenderStatus = when {
        !glSupported -> DevelopRenderStatus.Unavailable(RendererUnsupportedNote)
        attempt is HostAttempt.Failed -> DevelopRenderStatus.Unavailable(attempt.note)
        surfaceSilent && !surfaceLive -> DevelopRenderStatus.Unavailable(RendererSilentNote)
        surfaceLive -> DevelopRenderStatus.Live
        else -> DevelopRenderStatus.Pending
    }
    LaunchedEffect(renderStatus) {
        onRenderStatus(renderStatus)
    }
    val rendererNote = (renderStatus as? DevelopRenderStatus.Unavailable)?.reason

    Box(
        modifier = modifier
            .background(SightlineColors.InkElevated)
            .padding(Space.sm),
        contentAlignment = Alignment.Center,
    ) {
        when (val state = preview) {
            is PreviewState.Loaded -> {
                if (host != null) {
                    // Keyed on the host so a rebuilt surface (after a context loss or a photo
                    // change) gets a fresh `AndroidView` rather than reusing a disposed one.
                    key(host) {
                        AndroidView(
                            factory = { host },
                            modifier = Modifier
                                .fillMaxSize()
                                // A `GLSurfaceView` is an opaque rectangle to TalkBack: it has no
                                // text and no child nodes, so without this the photograph would
                                // have no accessibility description at all once the surface takes
                                // over from the bitmap.
                                .semantics { contentDescription = EditedPhotoDescription },
                        )
                    }
                }

                // The bitmap is drawn until the surface has a frame to show, and whenever there is
                // no surface at all. This is the "never a blank frame" rule: a `GLSurfaceView`
                // draws nothing until its first frame, so without this the user's first sight of
                // the editor would be a black rectangle.
                if (host == null || !surfaceLive) {
                    PreviewBitmap(
                        bitmap = state.bitmap,
                        // While this is on screen the edits are, by definition, not on it.
                        description = UneditedPhotoDescription,
                        modifier = Modifier.fillMaxSize(),
                    )
                }

                if (rendererNote != null) {
                    RendererNote(
                        note = rendererNote,
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .padding(bottom = Space.sm),
                    )
                }
            }

            is PreviewState.Loading -> PreviewMessage(
                text = LoadingText,
                modifier = Modifier.fillMaxWidth(),
            )

            is PreviewState.Failed -> PreviewFailure(
                state = state,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

/**
 * The decoded photo, fitted inside the available box without cropping it.
 *
 * @param description what TalkBack says. It is passed in rather than fixed because the same picture
 *   is either "the photo" or "the photo, unedited, because the renderer is unavailable", and a
 *   screen-reader user must be told which.
 */
@Composable
private fun PreviewBitmap(
    bitmap: Bitmap,
    description: String,
    modifier: Modifier = Modifier,
) {
    val imageBitmap = remember(bitmap) { bitmap.asImageBitmap() }
    Image(
        bitmap = imageBitmap,
        contentDescription = description,
        contentScale = ContentScale.Fit,
        modifier = modifier,
    )
}

/**
 * The one line that says the edits are not being shown.
 *
 * WHY IT IS ALWAYS VISIBLE AND NEVER DISMISSIBLE: the failure it reports is silent by nature - the
 * photo looks fine, the sliders move, and only the picture is wrong. A toast that fades, or a badge
 * the user can swipe away, would leave them editing a photograph that is not changing. It is a
 * single line, on a surface background, non-interactive, with a longer TalkBack description.
 */
@Composable
private fun RendererNote(
    note: String,
    modifier: Modifier = Modifier,
) {
    val shape = RoundedCornerShape(Radius.md)
    Box(
        modifier = modifier
            .widthIn(max = 320.dp)
            .clip(shape)
            .background(SightlineColors.Surface.copy(alpha = 0.92f))
            .border(width = 1.dp, color = SightlineColors.Hairline, shape = shape)
            .semantics { contentDescription = RendererNoteDescription }
            .padding(horizontal = Space.md, vertical = Space.sm),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = note,
            style = MaterialTheme.typography.labelSmall,
            color = SightlineColors.Amber,
            textAlign = TextAlign.Center,
            maxLines = 2,
        )
    }
}

/** One line of secondary text for the loading state. */
@Composable
private fun PreviewMessage(
    text: String,
    modifier: Modifier = Modifier,
) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodyMedium,
        color = SightlineColors.TextSecondary,
        textAlign = TextAlign.Center,
        modifier = modifier,
    )
}

/**
 * What the user sees when the photo could not be shown.
 *
 * WHY THIS EXISTS AT ALL: the first version of this screen drew nothing on failure. A blank
 * rectangle is indistinguishable from a layout bug, so the report that came back from the device was
 * "the preview is not showing" and named no cause. This state says what failed, in words, and
 * carries the address and - when the header was readable - the pixel dimensions, so the next report
 * from a real phone contains the facts needed to fix it. It is also the documented fallback for "the
 * preview cannot be shown at all": the dimensions and the address stand in for the picture.
 */
@Composable
private fun PreviewFailure(
    state: PreviewState.Failed,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(Space.xs),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = state.reason,
            style = MaterialTheme.typography.bodyMedium,
            color = SightlineColors.Amber,
            textAlign = TextAlign.Center,
        )
        if (state.sourceWidth > 0 && state.sourceHeight > 0) {
            Text(
                text = "${state.sourceWidth} x ${state.sourceHeight} px",
                style = MaterialTheme.typography.labelSmall,
                color = SightlineColors.TextSecondary,
                textAlign = TextAlign.Center,
            )
        }
        Text(
            text = state.address,
            style = MaterialTheme.typography.labelSmall,
            color = SightlineColors.TextDisabled,
            textAlign = TextAlign.Center,
            maxLines = 3,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** What the preview area is showing. */
private sealed interface PreviewState {
    data object Loading : PreviewState

    /** A decoded bitmap plus the dimensions of the file it came from, for the failure fallback. */
    class Loaded(
        val bitmap: Bitmap,
        val sourceWidth: Int,
        val sourceHeight: Int,
    ) : PreviewState

    /**
     * The photo could not be shown.
     *
     * @param reason the cause, in the form the screen shows: a short phrase plus the exception class
     *   name, for example "Could not open the photo: SecurityException". Never empty - an unknown
     *   cause is reported as such rather than as nothing.
     * @param address the photo address that was attempted, shown so a bug report identifies the URI.
     * @param sourceWidth the file's pixel width when the header could be read, else 0.
     * @param sourceHeight the file's pixel height when the header could be read, else 0.
     */
    class Failed(
        val reason: String,
        val address: String,
        val sourceWidth: Int = 0,
        val sourceHeight: Int = 0,
    ) : PreviewState
}

/**
 * Whether this screen can show the edits, as the screen's controls need to know it.
 *
 * WHY THE CONTROLS DEPEND ON THIS AT ALL: the 0.9.7 report was not "the picture is missing" - it
 * was "I am editing the exposure and it is not working, but we are showing it". A slider that moves
 * and changes nothing is worse than no slider, because it takes the user's time and returns a lie.
 * So the decision of whether the picture can change is made in one place, reported up, and the
 * screen switches its controls off (with this reason on screen) rather than leaving them live.
 *
 * WHY [Pending] IS NOT [Unavailable]: for the first frame or two the surface has simply not answered
 * yet, and disabling every control for 2.5 seconds on a working device would be its own bug. Only a
 * decision that cannot change - no GLES 3.0, a failed build, or a surface that stayed silent through
 * the retry - turns the controls off.
 */
sealed interface DevelopRenderStatus {

    /** No verdict yet: the surface has not drawn, but nothing has failed. Controls stay live. */
    data object Pending : DevelopRenderStatus

    /** The surface is drawing the edited photo. Controls are live and mean something. */
    data object Live : DevelopRenderStatus

    /**
     * The edits cannot be shown on this device.
     *
     * @param reason the one short line shown on screen and used to disable the controls.
     */
    data class Unavailable(val reason: String) : DevelopRenderStatus
}

/**
 * The outcome of trying to build the render surface.
 *
 * A value rather than a nullable host, because "there was nothing to render" and "the renderer
 * could not be built" are different things to the user: the first needs no note at all and the
 * second needs a visible one.
 */
private sealed interface HostAttempt {
    /** No edit to show, so no surface was built and none is needed. */
    data object NotWanted : HostAttempt

    /** A surface to host. */
    class Ready(val host: GlSurfaceHost) : HostAttempt

    /**
     * The surface could not be built.
     *
     * @param note the single line shown in the preview area.
     */
    class Failed(val note: String) : HostAttempt
}

/**
 * Reads the device's declared OpenGL ES version.
 *
 * A device that reports less than [RequiredGlEsVersion] cannot host the preview's targets at all,
 * and asking it to try produces a surface that never draws and never complains. Some OEM builds
 * throw from `deviceConfigurationInfo`, which is treated as "unsupported": showing the photo with a
 * note is a better outcome than a crash on the editor's first frame.
 */
private fun deviceSupportsGlEs3(context: Context): Boolean {
    val version = try {
        val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        manager?.deviceConfigurationInfo?.reqGlEsVersion ?: 0
    } catch (error: RuntimeException) {
        Log.w(TAG, "Could not read the device's OpenGL ES version", error)
        0
    }
    return version >= RequiredGlEsVersion
}

/**
 * Builds the preview's GL surface, or reports why it could not be built.
 *
 * ## UNVERIFIED CALL SITES
 *
 * This function and [sourceImageOf] are the only two places in this file that name a symbol whose
 * exact shape was not part of this change's inputs - the shipped pass factory and `SourceImage`'s
 * constructor. Both are flagged here rather than spread through the composable so a reviewer can
 * check them in one place. Everything else in this file uses APIs whose signatures are fixed by
 * `RenderHost`/`GlSurfaceHost`.
 *
 * A construction failure is caught rather than propagated: a device on which `GLSurfaceView`
 * cannot be created must still show the photograph.
 */
private fun buildSurfaceHost(context: Context): HostAttempt {
    // The pass factory is what makes the preview render at all: nothing in the project implemented
    // ShaderPassFactory until now, so every previous build fell back to the bitmap with a notice.
    // A missing shader is caught BEFORE the surface exists, because a pass with no program draws
    // nothing and shows as a black rectangle rather than as an error.
    return try {
        val factory = StandardPassFactory { name -> readShaderAsset(context, name) }
        val missing = factory.missingShaders()
        if (missing.isNotEmpty()) {
            Log.w(TAG, "Cannot render the preview, missing shaders: " + missing.joinToString())
            // The decisive "why not" for the next session report: which shader the APK is missing.
            Trace.warn(
                PreviewPipeline.TRACE_AREA,
                "gl.host.failed",
                "missing shaders: " + missing.joinToString(),
            )
            return HostAttempt.Failed(RendererFailedNote)
        }
        val built = GlSurfaceHost(
            context = context.applicationContext,
            passFactory = factory,
        )
        Trace.info(
            PreviewPipeline.TRACE_AREA,
            "gl.host.ready",
            "passes_planned=" + factory.plan().size,
        )
        HostAttempt.Ready(built)
    } catch (error: RuntimeException) {
        Log.w(TAG, "Could not create the GL preview surface", error)
        // The class name is what a report can act on: a construction failure and a missing asset
        // produce the same one-line note on screen and need completely different fixes.
        Trace.warn(
            PreviewPipeline.TRACE_AREA,
            "gl.host.failed",
            "could not create the surface: " + error.javaClass.name + ": " + error.message,
        )
        HostAttempt.Failed(RendererFailedNote)
    }
}

/** Reads one shader from the APK's assets, or returns an empty string so the check can report it. */
private fun readShaderAsset(context: Context, name: String): String = try {
    context.assets.open(SHADER_ASSET_DIRECTORY + "/" + name)
        .use { stream -> stream.readBytes().toString(Charsets.UTF_8) }
} catch (error: java.io.IOException) {
    Log.w(TAG, "Shader asset missing: " + name, error)
    ""
}

private fun sourceImageOf(
    bitmap: Bitmap,
    sourceWidth: Int,
    sourceHeight: Int,
): SourceImage = SourceImage(
    bitmap = bitmap,
    fullWidth = sourceWidth,
    fullHeight = sourceHeight,
)

/**
 * Opens the stream behind [uri] using the strategy [loadStrategyFor] chose.
 *
 * A `content://` address goes through the [ContentResolver] because only the provider knows where
 * the bytes are. A `file://` address is opened as a file, which is both cheaper than a resolver
 * round trip and the only correct reading of the private master. Both throw [IOException] when the
 * bytes cannot be reached, so the caller has one failure path rather than two.
 */
@Throws(IOException::class)
private fun openPhotoStream(
    resolver: ContentResolver,
    uri: Uri,
    strategy: LoadStrategy,
): InputStream = when (strategy) {
    LoadStrategy.CONTENT ->
        resolver.openInputStream(uri)
            ?: throw IOException("ContentResolver returned no stream for ${uri.scheme}")

    LoadStrategy.FILE -> {
        val path = uri.path
        if (path.isNullOrEmpty()) throw IOException("file URI has no path")
        FileInputStream(File(path))
    }

    // Unreachable: decodePreview rejects UNSUPPORTED before it opens anything. Thrown rather than
    // silently returning an empty stream so a future caller that skips that check fails loudly.
    LoadStrategy.UNSUPPORTED -> throw IOException("unsupported photo address scheme")
}

/**
 * Decodes the photo at a preview-appropriate size, off the main thread.
 *
 * Two passes over the stream: the first reads only the header to learn the dimensions, the second
 * decodes with a power-of-two [BitmapFactory.Options.inSampleSize]. That is the standard way to
 * avoid the 48 MB allocation described on [TargetLongEdgePx] without loading the whole bitmap first
 * to find out how big it is.
 *
 * Every failure comes back as [PreviewState.Failed] carrying its cause and the address, and is
 * logged: an unreadable file and a missing read permission mean different things to whoever reads
 * the log (a corrupt file versus a permission bug in the host), and both must reach the screen
 * because a blank rectangle tells the user and the bug report nothing.
 */
private fun decodePreview(resolver: ContentResolver, photoUri: String): PreviewState {
    val uri = Uri.parse(photoUri)
    val strategy = loadStrategyFor(photoUri)
    if (strategy == LoadStrategy.UNSUPPORTED) {
        Log.w(TAG, "Unsupported photo address scheme: ${uri.scheme ?: "none"}")
        return PreviewState.Failed(
            reason = "Could not open the photo: unsupported address " +
                "(${uri.scheme ?: "no scheme"})",
            address = photoUri,
        )
    }

    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    try {
        openPhotoStream(resolver, uri, strategy).use { stream ->
            BitmapFactory.decodeStream(stream, null, bounds)
        }
    } catch (io: IOException) {
        return failure("Could not open the photo", io, photoUri)
    } catch (security: SecurityException) {
        return failure("Could not open the photo", security, photoUri)
    }

    val sourceWidth = bounds.outWidth
    val sourceHeight = bounds.outHeight
    if (sourceWidth <= 0 || sourceHeight <= 0) {
        // A zero or negative dimension is BitmapFactory's way of saying the bytes are not an image
        // it understands. There is nothing to retry and nothing to draw, so say so on screen.
        Log.w(TAG, "Photo has no readable dimensions: ${sourceWidth}x$sourceHeight for $photoUri")
        return PreviewState.Failed(
            reason = "Could not read the photo: the file is not an image it could read",
            address = photoUri,
        )
    }

    val decodeOptions = BitmapFactory.Options().apply {
        inSampleSize = sampleSizeFor(sourceWidth, sourceHeight)
        inPreferredConfig = Bitmap.Config.ARGB_8888
    }
    return try {
        val bitmap = openPhotoStream(resolver, uri, strategy).use { stream ->
            BitmapFactory.decodeStream(stream, null, decodeOptions)
        }
        if (bitmap == null) {
            Log.w(
                TAG,
                "Second decode returned no bitmap for $photoUri at sample " +
                    "${decodeOptions.inSampleSize}",
            )
            PreviewState.Failed(
                reason = "Could not decode the photo: the decoder returned no image",
                address = photoUri,
                sourceWidth = sourceWidth,
                sourceHeight = sourceHeight,
            )
        } else {
            PreviewState.Loaded(
                bitmap = bitmap,
                sourceWidth = sourceWidth,
                sourceHeight = sourceHeight,
            )
        }
    } catch (io: IOException) {
        failure("Could not decode the photo", io, photoUri, sourceWidth, sourceHeight)
    } catch (security: SecurityException) {
        failure("Could not decode the photo", security, photoUri, sourceWidth, sourceHeight)
    }
}

/**
 * Builds the failed state for a thrown cause, naming the exception class on screen.
 *
 * WHY THE CLASS NAME AND NOT JUST A PHRASE: the user's report could only say "the preview is not
 * showing". A message that reads "Could not open the photo: SecurityException" tells the next
 * reader that the problem is permissions rather than pixels, which is the whole difference between
 * a five-minute fix and a week of guessing.
 */
private fun failure(
    headline: String,
    cause: Throwable,
    photoUri: String,
    sourceWidth: Int = 0,
    sourceHeight: Int = 0,
): PreviewState.Failed {
    val causeName = cause.javaClass.simpleName
    Log.w(TAG, "$headline ($causeName) for $photoUri", cause)
    return PreviewState.Failed(
        reason = "$headline: $causeName",
        address = photoUri,
        sourceWidth = sourceWidth,
        sourceHeight = sourceHeight,
    )
}
