package app.sightline.feature_develop

import android.app.ActivityManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Rect
import android.net.Uri
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.util.Log
import app.sightline.edit.recipe.EditRecipe
import app.sightline.feature_develop.gl.PassUniforms
import app.sightline.feature_develop.gl.StandardPassFactory
import app.sightline.render.export.ExportCancellation
import app.sightline.render.export.ExportFormat
import app.sightline.render.export.ExportLook
import app.sightline.render.export.ExportRequest
import app.sightline.render.export.ExportResult
import app.sightline.render.export.GraphTileBackend
import app.sightline.render.export.PngStreamingSink
import app.sightline.render.export.TilePlan
import app.sightline.render.export.TileRect
import app.sightline.render.export.TileSource
import app.sightline.render.export.TiledExporter
import app.sightline.render.graph.RenderGraph
import app.sightline.render.graph.ShaderPass
import app.sightline.render.graph.UniformValue
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/*
 * ==================================================================================================
 * THE EXPORT PATH: the look the user sees is the look they get
 * ==================================================================================================
 *
 * The editor's preview renders the recipe through GL. Until this file existed, `Done` handed the
 * caller the recipe and wrote the *original* photograph, and the screen said so in one line. That
 * line was right, and this file is what makes it removable: a full-resolution tiled export that runs
 * the same pipeline the preview runs.
 *
 * ## One translation, not two
 *
 * The single most dangerous thing this file could do is map a recipe to pixels a second time. Two
 * translations of the same recipe drift apart, and the drift shows up as "the saved photo looks
 * slightly different from the preview" - the least reportable, longest-lived bug a photo app can
 * have. So the export does not use `ExportLook` (the render module's own, simpler mapper): it calls
 * [PreviewPipeline.toUniforms], the exact function the preview calls, with
 *
 *  - `previewScale = 1.0`, because a full-resolution export renders image pixels 1:1, and
 *  - `imageSize` = the *source* dimensions, not the tile's, because every pixel-denominated effect
 *    (grain cell, blur radius, smear length) is expressed in image pixels and the tile is an
 *    implementation detail of how the image is cut up, not of how it is drawn.
 *
 * [DevelopExport.exportUniforms] is that call, and `DevelopExportTest` asserts the list it returns is
 * equal to the preview's for the same recipe. `ExportRequest.look` is deliberately left at its
 * identity: nothing in the export path reads it, and filling it in would be the second translation
 * this design exists to prevent.
 *
 * ## Never corrupt the original
 *
 * The photo being read is never the file being written. The export writes to `<destination>.part` in
 * the destination's own directory and renames it into place only once the last byte is on disk, so a
 * failed, cancelled or killed export leaves both the original photograph and any previous edited copy
 * exactly as they were. The rename is `rename(2)` on the same filesystem, which is atomic: there is
 * no instant at which the destination is a half-written file. See [DevelopExport.save].
 *
 * ## Where the GL happens, and why it is not the preview's context
 *
 * A tiled export must own the EGL context on the thread that runs it, from the first tile to the
 * last. The preview's context belongs to `GlSurfaceHost`'s render thread and is destroyed whenever
 * the Activity pauses, so sharing it would mean an export that dies when the user gets a
 * notification. [DevelopExportRunner] therefore creates its own offscreen context (a 1x1 pbuffer, no
 * window surface) on the worker thread that runs the export, and destroys it before returning. The
 * tiles are rendered into the exporter's own framebuffers, so nothing is ever presented.
 *
 * ## What this file cannot prove by itself
 *
 * GL does not run on a build machine. The policy - the recipe mapping, the progress signal, the
 * temp-and-rename commit, the identity shortcut, the tiling - is pure Kotlin and is executed by
 * `DevelopExportTest`; the GL half below it is compiled but must be verified on a device.
 */

// region Pure export policy (Android-free, executed by DevelopExportTest)
//
// WHY THIS REGION IS FREE OF ANDROID TYPES: everything that can be wrong about "save what you see"
// while still compiling is here - the recipe the export carries, the direction of the progress
// signal, and what happens to the files when the render fails. Those are ordinary arithmetic and
// `java.io`, so a JVM test can execute this real code with no device, no GPU and no Android SDK. The
// region is delimited so a harness can lift these declarations verbatim out of this file.

/**
 * What the save path actually did.
 *
 * A sealed result rather than a boolean because the four outcomes need four different things on
 * screen: a saved file name, an untouched original (the identity shortcut), a cancellation that is
 * not an error, and a failure that must say why. Collapsing them into "worked / did not work" is how
 * a cancelled export ends up reported as a crash and a failed one as a success.
 */
sealed class ExportOutcome {

    /** The edited photo is on disk at [path]. */
    data class Saved(
        val path: String,
        val bytes: Long,
        val width: Int,
        val height: Int,
    ) : ExportOutcome()

    /**
     * The recipe was the identity, so the original's bytes were copied to [path] and no GL ran.
     *
     * Distinct from [Saved] because the picture was not rendered: on an unedited photo the copy is
     * the *correct* output (see [PreviewPipeline.isIdentity]) and the screen should not claim an
     * edit was applied.
     */
    data class CopiedOriginal(val path: String, val bytes: Long) : ExportOutcome()

    /** The caller asked to stop. Nothing was written to the destination; [fraction] is how far it got. */
    data class Cancelled(val fraction: Float) : ExportOutcome()

    /** Nothing was written. [reason] is a sentence fit to show the user; [cause] is for the log. */
    data class Failed(val reason: String, val cause: Throwable?) : ExportOutcome() {

        /** A failure with no underlying throwable, for the cases that are a decision rather than an error. */
        constructor(reason: String) : this(reason, null)
    }
}

/**
 * Turns the exporter's `(completed, total)` into a 0..1 fraction that only ever moves forward.
 *
 * WHY THIS IS A CLASS AND NOT A DIVISION: the tiled exporter re-plans when a device refuses a tile
 * size - it aborts the sink, halves the tile edge and starts the count again from zero. A progress
 * bar wired straight to `completed / total` therefore jumps backwards mid-save, which reads as "the
 * save restarted" or, worse, as a frozen app that then un-freezes. The bar must be monotone even
 * when the work is not, so the highest fraction reached is what the user sees, and a re-plan shows as
 * a pause rather than a reset.
 */
class ExportProgressTracker {

    /** The highest fraction reported so far, in 0..1. Starts at 0: a save that has not begun is 0% done. */
    var fraction: Float = 0f
        private set

    /**
     * Folds one progress report in and returns the fraction to show.
     *
     * A non-positive [total] (a plan that could not be built) leaves the fraction where it is: there
     * is no denominator, so inventing one would be a lie about progress rather than a missing update.
     */
    fun update(completed: Int, total: Int): Float {
        if (total <= 0) {
            return fraction
        }
        val raw = completed.toFloat() / total.toFloat()
        val clamped = when {
            raw < 0f -> 0f
            raw > 1f -> 1f
            else -> raw
        }
        if (clamped > fraction) {
            fraction = clamped
        }
        return fraction
    }

    /** Marks the export complete and returns 1.0, whatever the tile counts said. */
    fun complete(): Float {
        fraction = 1f
        return fraction
    }
}

/**
 * The one thing [DevelopExport.save] cannot do itself: produce the rendered bytes.
 *
 * A function type behind an interface so the policy above it can be tested with a fake that writes
 * two bytes and reports whatever outcome the test needs, and so the real implementation - an
 * offscreen EGL context and a tiled render - is the only part that needs a GPU.
 *
 * [produce] must write a complete file at [tempFile] and must not touch any other path. Throwing is
 * allowed and is reported as a failure; returning [ExportResult.Failure] is the normal path.
 */
fun interface ExportProducer {

    /** Writes the rendered image to [tempFile], reporting `(completed, total)` tiles as it goes. */
    fun produce(tempFile: File, progress: (completed: Int, total: Int) -> Unit): ExportResult
}

/**
 * The export's policy: what to render, how to name it, and how to land it on disk safely.
 *
 * Pure by construction - `java.io` and the recipe model only - so every claim this file makes about
 * "the saved file is the previewed picture" and "the original is never touched" is executed by
 * `DevelopExportTest` rather than asserted in a comment.
 */
object DevelopExport {

    /**
     * The preview scale a full-resolution export renders at.
     *
     * 1.0 is not a default, it is the definition: the export draws one image pixel per output pixel,
     * so pixel-denominated effects must be mapped at their unscaled size. A preview renders the same
     * recipe at, say, 0.25 and gets quarter-sized grain; the two agree because the ratio is passed
     * through the same mapper, not because anyone adjusted a constant.
     */
    const val FULL_RESOLUTION_SCALE: Float = 1f

    /** Appended to the photo's name so the export never lands on the photo itself. */
    const val EDITED_SUFFIX: String = "-edited"

    /**
     * The container the edited file is written as.
     *
     * PNG because it is the only format this project can stream at full resolution: a scanline JPEG
     * encoder does not exist in the Android platform API (see `TileSink`'s documentation), and
     * `Bitmap.compress` needs the whole 12 MP image resident. The name is part of the promise, so the
     * file says what it is.
     */
    const val EDITED_EXTENSION: String = "png"

    /** Suffix of the in-progress file. Hidden, and in the destination's directory so the rename is atomic. */
    const val TEMP_SUFFIX: String = ".part"

    /** The name used when a photo address carries nothing usable as a file name. */
    const val FALLBACK_PHOTO_NAME: String = "photo"

    /**
     * The uniform list the export renders with: exactly what the preview renders with, at 1:1.
     *
     * This is the whole "same recipe, same pixels" argument in one expression. It calls
     * [PreviewPipeline.toUniforms] - the preview's own entry point, which sanitises and then defers
     * to `RecipeUniforms` - so there is no second translation that could drift. The only two things
     * the export chooses are the scale (1.0, see [FULL_RESOLUTION_SCALE]) and the image size, which is
     * the *source* size because a tile is a crop of the image, not a smaller image.
     */
    fun exportUniforms(
        recipe: EditRecipe,
        sourceWidth: Int,
        sourceHeight: Int,
    ): List<PassUniforms> = PreviewPipeline.toUniforms(
        recipe = recipe,
        previewScale = FULL_RESOLUTION_SCALE,
        imageSize = UniformValue.Float2(sourceWidth.toFloat(), sourceHeight.toFloat()),
    )

    /**
     * The recipe the export actually renders: the sanitised one.
     *
     * Exposed rather than inlined so the screen, the request and the uniforms all name the same
     * object, and a test can assert the export carries what [PreviewPipeline.sanitize] produced
     * rather than the raw recipe that arrived from a file.
     */
    fun sanitisedRecipe(recipe: EditRecipe): EditRecipe = PreviewPipeline.sanitize(recipe)

    /**
     * Whether this recipe needs the renderer at all.
     *
     * The same question [PreviewPipeline.shouldRenderThroughGl] asks for the preview, asked again for
     * the export because the two have different "no renderer" answers: the preview falls back to the
     * bitmap, the export falls back to copying the file. An unedited photo must never go through GL
     * on either path - see the identity shortcut in [save].
     */
    fun needsRenderer(recipe: EditRecipe): Boolean = !PreviewPipeline.isIdentity(recipe)

    /**
     * The blur overlap to plan with, in pixels.
     *
     * A halation or glow pass blurs across tile boundaries, so a tile rendered without overlap shows
     * a seam grid (see `TilePlan`). A recipe with neither effect has no blur, and paying 2 x overlap
     * on every tile edge for a blur that is not in the graph is wasted GPU work on the one operation
     * the user is waiting for - so the overlap is zero exactly when the graph has no blur in it.
     */
    fun overlapFor(recipe: EditRecipe): Int {
        val safe = PreviewPipeline.sanitize(recipe)
        val blurred = safe.effects.halation.amount > 0f || safe.effects.glow.amount > 0f
        return if (blurred) TilePlan.DEFAULT_OVERLAP else 0
    }

    /**
     * The request that describes this export.
     *
     * [ExportRequest.look] is left at its identity on purpose: the pixels come from
     * [exportUniforms], and `ExportLook` is a *different* mapper with a smaller field set. Filling it
     * in would look helpful and would be the second translation this file exists to avoid.
     */
    fun requestFor(
        recipe: EditRecipe,
        sourceWidth: Int,
        sourceHeight: Int,
        destinationPath: String,
    ): ExportRequest = ExportRequest(
        sourceWidth = sourceWidth,
        sourceHeight = sourceHeight,
        destinationPath = destinationPath,
        format = ExportFormat.PNG,
        look = ExportLook(),
        applyFrame = false,
        overlap = overlapFor(recipe),
    )

    /**
     * The file name an edited copy of [photoName] gets: `IMG_0001.jpg` becomes `IMG_0001-edited.png`.
     *
     * A new name rather than the old one for the reason this whole file exists: writing over the
     * photograph the user took is not a save, it is a destructive edit of the only copy, and a failed
     * export would then have nothing to fall back to.
     */
    fun editedFileName(photoName: String): String {
        val stem = photoName.substringBeforeLast('.', photoName).ifBlank { FALLBACK_PHOTO_NAME }
        return "$stem$EDITED_SUFFIX.$EDITED_EXTENSION"
    }

    /** Where an edited copy of [photoName] goes, inside [directory]. */
    fun destinationFor(photoName: String, directory: File): File =
        File(directory, editedFileName(photoName))

    /**
     * The in-progress file for [destination]: same directory, hidden, deterministic.
     *
     * Same directory because the commit is a rename, and a rename across filesystems is a copy - which
     * is neither atomic nor safe. Deterministic (rather than a random name) because a crashed export
     * should be findable and replaceable, and because two concurrent exports of the same photo are a
     * bug worth failing rather than interleaving.
     */
    fun tempFileFor(destination: File): File =
        File(destination.absoluteFile.parentFile, "." + destination.name + TEMP_SUFFIX)

    /**
     * Saves [recipe] applied to [source] at [destination], or explains why it could not.
     *
     * ## The temp-and-rename, and why it is not optional
     *
     * Everything is written to [tempFileFor] and only renamed onto [destination] after the producer
     * reports success. The reason is the failure this app can least afford: a 12 MP export takes
     * seconds, the user can background the app, the GPU can run out of memory, and the disk can fill.
     * Writing straight to the destination would leave a truncated PNG where a photograph used to be -
     * and if the destination were ever the photo itself, the user's only copy would be gone. With the
     * temp file, every one of those failures leaves the original and any previous export byte-identical,
     * and the rename is a single atomic directory operation, so there is no window in which the
     * destination is half a file.
     *
     * ## The identity shortcut, and why it copies instead of rendering
     *
     * An unedited recipe is the state the editor opens in and the state `Reset` returns to. Rendering
     * it through fourteen passes, two half-float targets and a present pass computes the identity at
     * full resolution - the most expensive possible way to write out a photo nobody edited - and it
     * would not even be bit-identical: RGBA16F intermediates and an sRGB round trip move a code value
     * or two, so the "unedited" export would differ from the original. Copying the bytes is both
     * faster and exactly right, and it is why [producer] is not called at all in that case.
     *
     * @param source the photograph to read. Never written to.
     * @param destination where the edited file goes. Must differ from [source].
     * @param recipe the edit to render. The identity takes the copy path.
     * @param producer the renderer, called only when the recipe is not the identity.
     * @param progress receives 0.0 first, every monotone step, and 1.0 on success.
     * @param cancelled polled between the copy and the commit; a cancelled export writes nothing.
     * @param copyOriginal the byte copy used by the identity path, injectable so a test can fail it.
     */
    fun save(
        source: File,
        destination: File,
        recipe: EditRecipe,
        producer: ExportProducer,
        progress: (Float) -> Unit = {},
        cancelled: () -> Boolean = { false },
        copyOriginal: (File, File) -> Unit = ::copyBytes,
    ): ExportOutcome {
        if (isSameFile(source, destination)) {
            return ExportOutcome.Failed(
                "Refusing to save over the photo that was read. Choose a different file name."
            )
        }

        val tracker = ExportProgressTracker()
        progress(tracker.fraction)

        val directory = destination.absoluteFile.parentFile
        if (directory != null && !directory.isDirectory && !directory.mkdirs()) {
            return ExportOutcome.Failed(
                "Could not create the folder '${directory.name}' to save the photo into."
            )
        }

        val temp = tempFileFor(destination)
        if (temp.exists() && !temp.delete()) {
            return ExportOutcome.Failed(
                "A previous save left '${temp.name}' behind and it could not be replaced."
            )
        }

        if (!needsRenderer(recipe)) {
            return saveByCopying(source, destination, temp, tracker, progress, cancelled, copyOriginal)
        }

        val result = try {
            producer.produce(temp) { completed, total ->
                progress(tracker.update(completed, total))
            }
        } catch (io: IOException) {
            discard(temp)
            return ExportOutcome.Failed(
                "The photo could not be written: ${io.javaClass.simpleName}",
                io
            )
        } catch (runtime: RuntimeException) {
            // Not swallowed: the class name reaches the user's message and the whole throwable reaches
            // the log through the screen's handler.
            discard(temp)
            return ExportOutcome.Failed(
                "The photo could not be saved: ${runtime.javaClass.simpleName}",
                runtime
            )
        }

        return when (result) {
            is ExportResult.Success -> {
                progress(tracker.complete())
                val failure = commit(temp, destination)
                if (failure == null) {
                    ExportOutcome.Saved(
                        path = destination.path,
                        bytes = result.bytesWritten,
                        width = result.width,
                        height = result.height,
                    )
                } else {
                    discard(temp)
                    ExportOutcome.Failed(failure)
                }
            }

            is ExportResult.Failure -> {
                // The exporter has already aborted its own sink; this removes the temp file it wrote
                // into, so a cancelled or failed export leaves no debris next to the photograph.
                discard(temp)
                if (result.cancelled) {
                    ExportOutcome.Cancelled(tracker.fraction)
                } else {
                    ExportOutcome.Failed(result.reason, result.cause)
                }
            }
        }
    }

    /** The identity path: copy the original's bytes into the temp file, then commit. */
    private fun saveByCopying(
        source: File,
        destination: File,
        temp: File,
        tracker: ExportProgressTracker,
        progress: (Float) -> Unit,
        cancelled: () -> Boolean,
        copyOriginal: (File, File) -> Unit,
    ): ExportOutcome {
        try {
            copyOriginal(source, temp)
        } catch (io: IOException) {
            discard(temp)
            return ExportOutcome.Failed("Could not copy the photo: ${io.javaClass.simpleName}", io)
        }
        if (cancelled()) {
            discard(temp)
            return ExportOutcome.Cancelled(tracker.fraction)
        }
        val bytes = temp.length()
        progress(tracker.complete())
        val failure = commit(temp, destination)
        return if (failure == null) {
            ExportOutcome.CopiedOriginal(destination.path, bytes)
        } else {
            discard(temp)
            ExportOutcome.Failed(failure)
        }
    }

    /**
     * Moves [temp] onto [destination]. Null on success, or a sentence explaining the failure.
     *
     * `renameTo` first, because on the same filesystem it is `rename(2)` and atomic. The copy fallback
     * exists for the odd volume where it is refused (a FAT-formatted SD card, a provider-backed
     * directory); it is slower and not atomic, which is why it is the fallback and not the plan.
     */
    private fun commit(temp: File, destination: File): String? {
        if (temp.renameTo(destination)) {
            return null
        }
        return try {
            copyBytes(temp, destination)
            discard(temp)
            null
        } catch (io: IOException) {
            "The photo was rendered but could not be moved into place: ${io.javaClass.simpleName}"
        }
    }

    /** Copies [from] to [to], replacing [to]. The stream is closed on every path. */
    @Throws(IOException::class)
    fun copyBytes(from: File, to: File) {
        from.inputStream().use { input: InputStream ->
            to.outputStream().use { output: OutputStream ->
                input.copyTo(output)
            }
        }
    }

    /**
     * Removes a partial file.
     *
     * The result is deliberately not reported: the file is hidden, named `.part`, and in the
     * destination's directory, so a failed delete is debris rather than a second failure the user
     * could act on - and turning it into an error would replace the real reason the save failed.
     */
    private fun discard(file: File) {
        if (file.exists()) {
            file.delete()
        }
    }

    /**
     * True when the two paths name the same file, so the export cannot write over its own source.
     *
     * A path that cannot be canonicalised (`IOException`: a broken symlink, a path the process cannot
     * resolve) falls back to comparing the absolute forms. That is weaker, but the guard only ever
     * refuses a save the user could not have wanted: the destination is always a derived
     * `-edited.png` name, so this check exists to catch a caller's mistake rather than to police a
     * name.
     */
    private fun isSameFile(first: File, second: File): Boolean = try {
        first.canonicalPath == second.canonicalPath
    } catch (io: IOException) {
        first.absolutePath == second.absolutePath
    }
}

// endregion

/** Logcat tag for this file's diagnostics. */
private const val TAG = "DevelopExport"

/** GLES 3.0, the version the render targets and shaders need. Same value `DevelopPreview` checks. */
private const val REQUIRED_GLES_VERSION = 0x00030000

/** `EGL_OPENGL_ES3_BIT`, which `EGL14` does not declare. */
private const val EGL_OPENGL_ES3_BIT = 0x40

/** Folder inside the APK's assets that `:render` contributes the shader sources to. */
private const val SHADER_ASSET_FOLDER = "shaders"

/** The file extension of the shader sources, appended to a pass name. */
private const val SHADER_EXTENSION = ".frag"

/** Name of the shared full-screen vertex shader, as `StandardPassFactory` names it. */
private const val VERTEX_SHADER_NAME = "fullscreen.vert"

/**
 * Runs the full-resolution export on a worker thread with its own offscreen GL context.
 *
 * ## Why a separate context, and not the preview's
 *
 * The preview's context lives on `GlSurfaceHost`'s render thread and is destroyed on every pause. An
 * export is seconds of work and must not depend on a `View` that the user can navigate away from, so
 * this class creates a 1x1 pbuffer context on the calling thread, renders every tile into the
 * exporter's framebuffers, and destroys it. Nothing is presented to a window, so there is no surface
 * to lose.
 *
 * ## Threading
 *
 * [export] blocks and must be called from a background thread - one thread for the whole call, since
 * the EGL context is current on exactly that thread. [onProgress] is invoked on that same thread;
 * posting it to the UI is the caller's job (see `DevelopScreen`).
 *
 * @param context used for the content resolver, the cache directory, the asset loader and the GLES
 *   version check. The application context is held, not an Activity.
 */
class DevelopExportRunner(context: Context) {

    private val appContext: Context = context.applicationContext

    /**
     * Whether this device can run the export at all.
     *
     * Asked before `Done` decides anything, because a device without GLES 3.0 must be told the truth
     * *before* it taps: it cannot render the edits, so it saves the original, and the screen keeps the
     * notice that says so. Reading `deviceConfigurationInfo` can throw on some OEM builds; that is
     * treated as "cannot", which degrades to the honest notice rather than a crash on the first tap.
     */
    fun canRenderEdits(): Boolean {
        val version = try {
            val manager = appContext.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            manager?.deviceConfigurationInfo?.reqGlEsVersion ?: 0
        } catch (error: RuntimeException) {
            Log.w(TAG, "Could not read the device's OpenGL ES version", error)
            0
        }
        return version >= REQUIRED_GLES_VERSION
    }

    /**
     * Exports [recipe] applied to the photo at [photoUri] to [destination].
     *
     * Blocking. See the class KDoc for the thread contract. The photo itself is never written to: the
     * `content://` case is copied into the cache first, because `BitmapRegionDecoder` needs a seekable
     * source and a provider stream is not one.
     */
    fun export(
        photoUri: String,
        recipe: EditRecipe,
        destination: File,
        onProgress: (Float) -> Unit = {},
        isCancelled: () -> Boolean = { false },
    ): ExportOutcome {
        val source = try {
            resolveSource(photoUri)
        } catch (io: IOException) {
            return ExportOutcome.Failed(
                "Could not open the photo to save it: ${io.javaClass.simpleName}",
                io
            )
        } catch (security: SecurityException) {
            return ExportOutcome.Failed(
                "Could not open the photo to save it: ${security.javaClass.simpleName}",
                security
            )
        }

        try {
            if (!DevelopExport.needsRenderer(recipe)) {
                // No GL for an unedited photo: the copy path is the correct output, not a fallback.
                return DevelopExport.save(
                    source = source.file,
                    destination = destination,
                    recipe = recipe,
                    producer = UNREACHABLE_PRODUCER,
                    progress = onProgress,
                    cancelled = isCancelled,
                )
            }
            if (!canRenderEdits()) {
                return ExportOutcome.Failed(DEVICE_CANNOT_RENDER_REASON)
            }
            val size = readSize(source.file)
                ?: return ExportOutcome.Failed(
                    "Could not read the photo's size, so it cannot be rendered. The original is " +
                        "unchanged."
                )
            val producer = ExportProducer { tempFile, progress ->
                renderTiles(source.file, size, recipe, tempFile, progress, isCancelled)
            }
            return DevelopExport.save(
                source = source.file,
                destination = destination,
                recipe = recipe,
                producer = producer,
                progress = onProgress,
                cancelled = isCancelled,
            )
        } finally {
            source.dispose()
        }
    }

    /**
     * Renders every tile of [sourceFile] into [tempFile].
     *
     * GL thread, current context: called from inside [export] on the worker thread that created the
     * context. The uniform list is computed once - it is the same for every tile, because it is
     * expressed in image pixels - and each graph that is built for a distinct tile size has it applied
     * before its first draw.
     */
    private fun renderTiles(
        sourceFile: File,
        size: SourceSize,
        recipe: EditRecipe,
        tempFile: File,
        progress: (completed: Int, total: Int) -> Unit,
        isCancelled: () -> Boolean,
    ): ExportResult {
        val request = DevelopExport.requestFor(recipe, size.width, size.height, tempFile.absolutePath)
        val uniforms = DevelopExport.exportUniforms(recipe, size.width, size.height)

        val decoder = try {
            BitmapRegionDecoder.newInstance(sourceFile.absolutePath, false)
        } catch (io: IOException) {
            return ExportResult.Failure(
                "Could not read the photo's pixels: ${io.javaClass.simpleName}",
                io
            )
        } catch (runtime: RuntimeException) {
            return ExportResult.Failure(
                "Could not read the photo's pixels: ${runtime.javaClass.simpleName}",
                runtime
            )
        } ?: return ExportResult.Failure(
            "Could not read the photo's pixels: the decoder returned nothing.",
            null
        )

        val gl = OffscreenGl()
        if (!gl.create()) {
            decoder.recycle()
            Log.w(TAG, "Could not create an offscreen GLES 3.0 context for the export")
            return ExportResult.Failure(DEVICE_CANNOT_RENDER_REASON, null)
        }

        try {
            val backend = GraphTileBackend(
                source = DecoderTileSource(decoder),
                graphFactory = { width, height -> newGraph(width, height, uniforms) },
            )
            val sink = PngStreamingSink(tempFile)
            return TiledExporter().export(
                request = request,
                backend = backend,
                sink = sink,
                progress = progress,
                cancellation = ExportCancellation { isCancelled() },
            )
        } finally {
            // Always: this leaves GL_FRAMEBUFFER bound to 0 and frees the context, so a failed export
            // cannot poison anything and the worker thread does not leak an EGL surface.
            gl.release()
        }
    }

    /**
     * Builds one graph for a tile size, with the export's uniforms already written into it.
     *
     * A new set of passes per size, because `RenderGraph` owns its passes and releases their programs:
     * sharing one set between two graphs would delete a program the other is still drawing with. A plan
     * has at most four distinct tile sizes, so this is four sets, not one per tile.
     */
    private fun newGraph(width: Int, height: Int, uniforms: List<PassUniforms>): RenderGraph {
        val passes = StandardPassFactory(::shaderSource).createPasses()
        applyUniforms(passes, uniforms)
        val graph = RenderGraph(passes)
        graph.create(width, height)
        return graph
    }

    /**
     * Writes [uniforms] into each pass's program.
     *
     * The same thing `RenderHost.applyRecipe` does for the preview, and it has to happen *after* the
     * passes exist and *before* the first draw: uniforms are program state, and a program that has
     * never had `uContrast` set is not at the identity, it is at zero - which renders white.
     */
    private fun applyUniforms(passes: List<ShaderPass>, uniforms: List<PassUniforms>) {
        val byName = LinkedHashMap<String, ShaderPass>(passes.size)
        for (pass in passes) {
            byName[pass.name] = pass
        }
        for (passUniforms in uniforms) {
            val pass = byName[passUniforms.passName]
            if (pass == null) {
                Log.w(TAG, "No pass named '${passUniforms.passName}'; its uniforms were not applied")
                continue
            }
            pass.program.use()
            for (entry in passUniforms.values) {
                pass.program.setUniform(entry.key, entry.value)
            }
        }
    }

    /**
     * Reads a shader's source out of the APK's assets.
     *
     * The files live in `:render`'s assets, which merge into the application's, so the path is the same
     * one `StandardPassFactory` documents. A missing shader throws, which `createPasses` turns into a
     * failure the user is told about rather than a black photo.
     */
    private fun shaderSource(name: String): String =
        appContext.assets.open("$SHADER_ASSET_FOLDER/$name").use { stream ->
            stream.readBytes().toString(Charsets.UTF_8)
        }

    /** Copies a `content://` photo into the cache so it can be decoded by region, or opens a file. */
    @Throws(IOException::class)
    private fun resolveSource(photoUri: String): ResolvedSource {
        val uri = Uri.parse(photoUri)
        return when (loadStrategyFor(photoUri)) {
            LoadStrategy.FILE -> {
                val path = uri.path
                if (path.isNullOrEmpty()) {
                    throw IOException("file URI has no path")
                }
                ResolvedSource(File(path), temporary = false)
            }

            LoadStrategy.CONTENT -> {
                val directory = File(appContext.cacheDir, SOURCE_CACHE_FOLDER)
                if (!directory.isDirectory && !directory.mkdirs()) {
                    throw IOException("could not create the export cache directory")
                }
                val copy = File(directory, "source-${System.nanoTime()}.img")
                val input = appContext.contentResolver.openInputStream(uri)
                    ?: throw IOException("the content provider returned no stream")
                input.use { stream ->
                    FileOutputStream(copy).use { output ->
                        stream.copyTo(output)
                    }
                }
                ResolvedSource(copy, temporary = true)
            }

            LoadStrategy.UNSUPPORTED -> throw IOException("unsupported photo address scheme")
        }
    }

    /** The photo's pixel size, or null when the header could not be read. */
    private fun readSize(file: File): SourceSize? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
            return null
        }
        return SourceSize(bounds.outWidth, bounds.outHeight)
    }

    private companion object {

        /** A producer for the identity path, which never calls it. Failing loudly beats a silent render. */
        val UNREACHABLE_PRODUCER: ExportProducer = ExportProducer { _, _ ->
            ExportResult.Failure("An unedited photo must be copied, not rendered.", null)
        }

        /** What the user is told when the device cannot render at all. */
        const val DEVICE_CANNOT_RENDER_REASON: String =
            "This device cannot render your edits at full resolution, so the original photo was " +
                "left as it is."

        /** Cache folder the `content://` source copy goes into. */
        const val SOURCE_CACHE_FOLDER: String = "export-source"
    }
}

/** A photo's pixel dimensions. */
private data class SourceSize(val width: Int, val height: Int)

/**
 * A photo on disk, plus whether this runner made the copy.
 *
 * The `content://` case is copied into the cache so `BitmapRegionDecoder` has a seekable source; the
 * copy is deleted when the export ends, on every path, because a 5 MB cache file per export is how a
 * user's storage fills up invisibly.
 */
private class ResolvedSource(val file: File, private val temporary: Boolean) {

    fun dispose() {
        if (temporary && file.exists() && !file.delete()) {
            Log.w(TAG, "Could not delete the temporary export source ${file.name}")
        }
    }
}

/**
 * The exporter's tile source, backed by `BitmapRegionDecoder`.
 *
 * Region decoding is what makes a 50 MP export possible on a phone: the whole image is never resident,
 * only the tile being rendered. [decode] returns exactly the requested rectangle, because
 * `GraphTileBackend` refuses anything else - a resampled tile would show up as a seam.
 */
private class DecoderTileSource(private val decoder: BitmapRegionDecoder) : TileSource {

    override val width: Int
        get() = decoder.width

    override val height: Int
        get() = decoder.height

    override fun decode(region: TileRect): Bitmap {
        val options = BitmapFactory.Options().apply {
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val rect = Rect(region.x, region.y, region.right, region.bottom)
        return decoder.decodeRegion(rect, options)
            ?: throw IllegalStateException(
                "The decoder returned no bitmap for the tile at ${region.x},${region.y}"
            )
    }

    override fun release() {
        decoder.recycle()
    }
}

/**
 * A 1x1 pbuffer EGL context, created on the calling thread and destroyed by [release].
 *
 * WHY A PBUFFER AND NOT A WINDOW SURFACE: every tile is rendered into a framebuffer object the
 * exporter owns and read back with `glReadPixels`. Nothing is presented, so the surface only has to
 * exist for the context to be current - and a pbuffer cannot be destroyed by the system the way a
 * window surface can when the Activity goes to the background.
 *
 * The ES3 renderable bit is passed explicitly (`EGL_OPENGL_ES3_BIT`, which `EGL14` does not declare):
 * asking for an ES2 config and hoping the driver upgrades gives a context that fails on the first
 * `RGBA16F` render target, with no error until the readback is black.
 */
private class OffscreenGl {

    private var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var context: EGLContext = EGL14.EGL_NO_CONTEXT
    private var surface: EGLSurface = EGL14.EGL_NO_SURFACE

    /** Creates the context and makes it current on this thread. False means "no GL here", never a throw. */
    fun create(): Boolean {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        if (display == EGL14.EGL_NO_DISPLAY) {
            return false
        }
        val version = IntArray(2)
        if (!EGL14.eglInitialize(display, version, 0, version, 1)) {
            return false
        }

        val configs = arrayOfNulls<EGLConfig>(1)
        val configCount = IntArray(1)
        val attributes = intArrayOf(
            EGL14.EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_NONE,
        )
        val chose = EGL14.eglChooseConfig(display, attributes, 0, configs, 0, 1, configCount, 0)
        val config = configs[0]
        if (!chose || configCount[0] < 1 || config == null) {
            return false
        }

        context = EGL14.eglCreateContext(
            display,
            config,
            EGL14.EGL_NO_CONTEXT,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE),
            0
        )
        if (context == EGL14.EGL_NO_CONTEXT) {
            return false
        }

        surface = EGL14.eglCreatePbufferSurface(
            display,
            config,
            intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE),
            0
        )
        if (surface == EGL14.EGL_NO_SURFACE) {
            return false
        }

        return EGL14.eglMakeCurrent(display, surface, surface, context)
    }

    /** Unbinds and destroys everything. Idempotent; safe to call after a failed [create]. */
    fun release() {
        if (display != EGL14.EGL_NO_DISPLAY) {
            EGL14.eglMakeCurrent(
                display,
                EGL14.EGL_NO_SURFACE,
                EGL14.EGL_NO_SURFACE,
                EGL14.EGL_NO_CONTEXT
            )
            if (surface != EGL14.EGL_NO_SURFACE) {
                EGL14.eglDestroySurface(display, surface)
            }
            if (context != EGL14.EGL_NO_CONTEXT) {
                EGL14.eglDestroyContext(display, context)
            }
            EGL14.eglTerminate(display)
        }
        display = EGL14.EGL_NO_DISPLAY
        context = EGL14.EGL_NO_CONTEXT
        surface = EGL14.EGL_NO_SURFACE
    }
}
