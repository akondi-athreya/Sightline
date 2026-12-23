package app.sightline.feature_develop.gl

import android.opengl.EGL14
import android.opengl.EGLContext
import android.opengl.GLES30
import android.opengl.GLSurfaceView
import android.util.Log
import app.sightline.edit.recipe.EditRecipe
import app.sightline.feature_develop.PreviewPipeline
import app.sightline.render.graph.FullscreenQuad
import app.sightline.render.graph.GlError
import app.sightline.render.graph.GlProgram
import app.sightline.render.graph.RenderGraph
import app.sightline.render.graph.RenderTarget
import app.sightline.render.graph.ShaderPass
import app.sightline.trace.Trace
import java.util.concurrent.atomic.AtomicReference
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

/*
 * ==================================================================================================
 * THE OWNERSHIP RULE - read this before touching any GL call in this module
 * ==================================================================================================
 *
 * ONE CONTEXT, ONE THREAD, ONE OWNER.
 *
 * The EGL context is created by `GLSurfaceView` on its render thread, and it is created *for* that
 * thread: a context is current on exactly one thread at a time, and a GL object (a program, a
 * framebuffer, a texture, a buffer) belongs to the context that made it and dies with it. There is no
 * error for "you called GL with no context bound" - the call either does nothing or faults the
 * driver, and the app then dies somewhere unrelated, days later, in a stack that names nothing useful.
 *
 * So the rule is stated once, here, and everything in this module obeys it:
 *
 *  1. [RenderHost] is the only owner. It creates every GL object it uses - through [ShaderPassFactory]
 *     for the passes and their programs, [RenderGraph] for the ping-pong targets, [FullscreenQuad]
 *     for the geometry, and [TextureUploader] for the source texture - and it is the only thing that
 *     destroys them.
 *  2. Every GL call in this module happens on `GLSurfaceView`'s render thread, with the context
 *     current. That thread is the one calling [onSurfaceCreated], [onSurfaceChanged] and
 *     [onDrawFrame]; nothing else may call a method that touches GL.
 *  3. Anything that wants GL work done from another thread posts it. In practice a caller only ever
 *     hands over *data* - [submitRecipe] takes an [EditRecipe], [setSource] takes a [SourceImage] -
 *     and the host picks that data up at the top of the next frame, on the render thread. No caller
 *     ever calls `gl*` itself, which is why no method here is documented as "GL thread" and left
 *     ambiguous: the public surface is all thread-safe data handover, and the GL surface is private.
 *  4. Nothing is shared with another context, ever. There is no shared EGL context, no
 *     `setEGLContextClientVersion` dance for a second surface, and no second renderer. One preview,
 *     one context.
 *
 * The reason for the last rule is the reason for all of them: the first sign of a two-context design
 * is a texture that renders correctly in the preview and black in the export, and the debugging time
 * that costs is measured in days.
 *
 * ==================================================================================================
 * CONTEXT LOSS ON BACKGROUNDING - the case that will happen the first time a human presses Home
 * ==================================================================================================
 *
 * When the Activity is paused, `GLSurfaceView` destroys the EGL context (this host deliberately does
 * not set `preserveEGLContextOnPause`, see [GlSurfaceHost] for why). Every program, framebuffer and
 * texture this host created is now garbage: the ids still look like integers, they mean nothing, and
 * the *next* context may hand out the same integers to different objects. Deleting them is therefore
 * not just useless, it is dangerous - a `glDeleteProgram(7)` against the new context can delete a
 * live program that happens to be named 7.
 *
 * That is why there are two teardown paths and they are not interchangeable:
 *
 *  - [release] deletes, and is only ever called for objects belonging to the *current* context.
 *  - [abandonGlResources] forgets, and is what a context loss runs: the references are dropped
 *    without a single GL call, because the objects they name no longer exist.
 *
 * Recovery is then a rebuild, in this order, and the order matters:
 *
 *  1. Every program is rebuilt from source ([ShaderPassFactory.createPasses]).
 *  2. The source bitmap is re-uploaded into a fresh texture ([installSource]). The bitmap is plain
 *     heap memory and survived the loss; the texture did not.
 *  3. The last recipe is re-mapped and re-applied on the next draw ([writeUniforms]). Uniform values
 *     are program state and died with the programs, so a rebuilt program is at all-zero uniforms -
 *     and an unset `uContrast` is 0, which is not "no contrast" but "everything is white". This step
 *     is not optional.
 *  4. A frame is drawn.
 *
 * Both the last recipe and the source are held *outside* the GL objects precisely so this can work:
 * [lastRecipe] and [lastSource] are plain fields, and the whole point of keeping the decoded bitmap
 * around (rather than a texture id) is that it is the only thing that can cross the boundary.
 *
 * Detection: `GLSurfaceView` calls [onSurfaceCreated] again on resume, which is the primary and
 * reliable signal. [contextChangeDetected] adds a second, cheaper one for the case where a context is
 * lost and replaced without the callback (some driver and multi-window paths) - see its KDoc for the
 * guard that keeps it from misfiring.
 *
 * ==================================================================================================
 * DECODE AND UPLOAD ARE OFF THE MAIN THREAD
 * ==================================================================================================
 *
 * A 12 MP `ARGB_8888` bitmap is about 48 MB. Decoding that to show a preview is a stall of tens of
 * milliseconds, and doing it in a composition - which is where "the recipe changed" arrives - drops
 * frames exactly when the user is looking at the picture. So the decode is sampled to the preview
 * size and runs on `Dispatchers.IO` ([TextureUploader.decodeSampled]), and the upload happens on the
 * render thread from data handed over by [setSource]. Nothing in the draw path decodes, allocates a
 * bitmap, or touches the file system.
 *
 * ==================================================================================================
 * LATEST WINS
 * ==================================================================================================
 *
 * A slider drag produces sixty recipes a second and every one of them is stale by the time it reaches
 * the GPU. [RenderScheduler] is the one-slot mailbox that fixes that: the newest pending recipe
 * replaces any older one, at most one frame is handed out per vsync, and listeners hear about frames
 * that actually finished. The host does not keep its own queue and does not try to be clever about
 * ordering - it asks the scheduler whether a frame is due and renders whatever the newest recipe is
 * at that moment.
 *
 * ==================================================================================================
 * WHY THIS CLASS IMPLEMENTS `GLSurfaceView.Renderer` AND NOT `AndroidExternalSurface`
 * ==================================================================================================
 *
 * A Compose `AndroidExternalSurface` hands you an `android.view.Surface` and no context: you then own
 * EGL setup, the render thread, the surface lifecycle callbacks and the vsync loop yourself. That is
 * roughly four hundred lines of code whose failure modes are all "black rectangle", and it would put
 * this milestone's real risk (recovery, coalescing, the uniform contract) behind a debugging session
 * on EGL plumbing.
 *
 * `GLSurfaceView` gives all four for free, its render thread *is* the context's owner by
 * construction, and `onSurfaceCreated` is an honest, always-called hook for exactly the event this
 * task is about. The trade-off is real and worth naming: `GLSurfaceView` is a `View`, so it is hosted
 * inside the Compose tree with `AndroidView`, it cannot be transformed or clipped by Compose
 * modifiers the way a Compose-drawn surface can, and its render loop is not integrated with Compose's
 * frame clock. For a camera preview those costs are acceptable - the preview is a rectangle that
 * fills its slot, and its frames come from its own scheduler, not from recomposition.
 */

/** The one thing [RenderHost] cannot build itself: the compiled programs, from shader sources. */
fun interface ShaderPassFactory {

    /**
     * Builds every pass, in pipeline order, with its program.
     *
     * Called once per GL context generation, on the render thread with the context current - so it
     * must do its GL work inline and must not cache anything across calls: whatever it returns is
     * dead the moment the context is lost, and it will be called again to rebuild it.
     *
     * ## The uniform contract
     *
     * A pass returned from here may set **only** its sampler bindings: `uInput` (unit 0) on every
     * pass, and `uLut` / `uCurve` / `uOverlay` on the pass that samples them. Every other uniform -
     * every strength, amount, threshold and size - is written by [RecipeUniforms] when the recipe
     * changes.
     *
     * This is not a style preference, it is the only way a slider can move. [ShaderPass.uniforms] is
     * a read-only view and `GlShaderPass.render` re-applies its whole map on every frame, so a pass
     * that carries `uContrast = 1.0` would overwrite the recipe's value on every single draw and the
     * slider would appear to do nothing. [RenderHost] therefore checks the contract when the passes
     * are built and refuses to start with a message that names the offending pass and uniform.
     */
    fun createPasses(): List<ShaderPass>
}

/**
 * The single owner of the preview's EGL context, render thread and GL objects.
 *
 * See the file header for the ownership rule, the context-loss recovery order, and why this is a
 * `GLSurfaceView.Renderer`. The public methods are all thread-safe data handover; none of them touch
 * GL.
 *
 * ```kotlin
 * // in a Compose screen
 * val host = remember { GlSurfaceHost(context) }
 * AndroidView(factory = { host })
 * host.setSource(image)        // decoded off the main thread by TextureUploader
 * host.submitRecipe(recipe)    // on every slider change
 * ```
 *
 * @param passFactory rebuilds the programs for each context generation. See its KDoc for the uniform
 *   contract; violating it is caught at context creation rather than silently pinned.
 * @param onRenderRequested asks the surface for a frame. `GlSurfaceHost` wires this to
 *   `requestRender()`; a test or an export path may pass a no-op and drive [onDrawFrame] itself.
 * @param scheduler the coalescing mailbox. Injected so a caller can observe its counters, and so a
 *   test can supply a clock.
 * @param uploader decode and upload. Injected for the same reason.
 * @param checkGlErrors drains `glGetError` after program creation and after each pass. On in debug,
 *   off in release: a `glGetError` per pass is a pipeline stall and a visible frame-time regression.
 * @param log where diagnostics go. Defaults to logcat; a caller that already has a logger should pass
 *   its own.
 */
class RenderHost(
    private val passFactory: ShaderPassFactory,
    private val onRenderRequested: () -> Unit = {},
    private val scheduler: RenderScheduler<EditRecipe> = RenderScheduler(),
    private val uploader: TextureUploader = TextureUploader(),
    private val checkGlErrors: Boolean = false,
    private val log: (String, Throwable?) -> Unit = ::logToLogcat
) : GLSurfaceView.Renderer {

    /** Generation counter, bumped every time a new context is adopted. Diagnostic only. */
    @Volatile
    var contextGeneration: Int = 0
        private set

    /**
     * The last recipe submitted, kept across context loss.
     *
     * This is one of the two things that must survive the loss, and it is an [AtomicReference] rather
     * than a plain field only because the UI thread writes it and the render thread reads it. It is
     * deliberately *not* a reference to the passes' uniform maps: those die with the programs.
     */
    private val lastRecipe = AtomicReference<EditRecipe?>(null)

    /** A source handed over by another thread, picked up at the top of the next frame. */
    private val pendingSource = AtomicReference<SourceImage?>(null)

    /** The source this host has uploaded, kept across context loss. GL thread only. */
    private var lastSource: SourceImage? = null

    // ---- GL objects. Everything below belongs to the current context, or is null. GL thread only. ----

    private var graph: RenderGraph? = null
    private var sourceTarget: RenderTarget? = null
    private var presentProgram: GlProgram? = null
    private var presentQuad: FullscreenQuad? = null
    private var passesByName: Map<String, ShaderPass> = emptyMap()

    /**
     * The recipe the programs currently hold, and the geometry it was mapped for.
     *
     * WHY THIS IS AN OBJECT AND NOT A FIELD: "which recipe is applied" is only half the state. A
     * recipe is mapped to uniforms *for a source size and preview scale*, so the same recipe applied
     * before the source arrives is a different set of numbers from the same recipe applied after it -
     * and comparing recipes alone cannot tell those two apart. [PreviewPipeline.UniformApplication]
     * holds both, invalidates itself when the source is installed, and is pure enough to be tested on
     * a JVM; this host only writes the list it hands back.
     */
    private val uniformApplication = PreviewPipeline.UniformApplication()

    private var surfaceWidth: Int = 0
    private var surfaceHeight: Int = 0

    /** Set when something changed outside the recipe (a new source, a new context). */
    private var needsRedraw: Boolean = false

    private var lastEglContext: EGLContext? = null
    private var consecutiveLossDetections: Int = 0
    private var contextChangeDetectionArmed: Boolean = true

    // ---------------------------------------------------------------- public surface (any thread) --

    /**
     * Hands over the source to preview. Any thread.
     *
     * The bitmap is uploaded on the render thread at the top of the next frame. Nothing is decoded
     * here: use [TextureUploader.decodeSampled] on `Dispatchers.IO` and pass the result.
     */
    fun setSource(image: SourceImage) {
        pendingSource.set(image)
        onRenderRequested()
    }

    /**
     * Queues [recipe] as the newest thing to show. Any thread.
     *
     * Coalescing happens in the scheduler: submitting sixty recipes during a drag renders one frame
     * per vsync at most, each with the newest recipe. An identical recipe is a no-op, so a screen that
     * re-submits on every recomposition costs nothing.
     */
    fun submitRecipe(recipe: EditRecipe) {
        if (lastRecipe.getAndSet(recipe) == recipe) {
            return
        }
        scheduler.submit(recipe)
        onRenderRequested()
    }

    /** Registers a listener for finished frames. Any thread. */
    fun addFrameListener(listener: FrameListener<EditRecipe>): Boolean =
        scheduler.addFrameListener(listener)

    /** Unregisters a listener. Any thread. */
    fun removeFrameListener(listener: FrameListener<EditRecipe>): Boolean =
        scheduler.removeFrameListener(listener)

    /** The scheduler's counters, for a debug overlay. Any thread. */
    fun schedulerStats(): String =
        "pending=${scheduler.hasPending()} rendered=${scheduler.rendered} " +
            "coalesced=${scheduler.coalesced} cancelled=${scheduler.cancelled} " +
            "generation=$contextGeneration"

    /** Asks for a frame for a reason the scheduler does not know about (a resize, a re-show). */
    fun requestRender() {
        needsRedraw = true
        onRenderRequested()
    }

    /**
     * Deletes every GL object this host owns. GL thread, current context, current generation.
     *
     * Not to be called on the context-loss path - see [abandonGlResources] for why deleting there is
     * wrong. `GLSurfaceView.Renderer` has no `onSurfaceDestroyed` callback, so the only place this
     * belongs is a teardown posted to the render thread before the view goes away
     * ([GlSurfaceHost.dispose] does exactly that).
     */
    fun release() {
        graph?.release()
        sourceTarget?.release()
        presentProgram?.release()
        presentQuad?.release()
        graph = null
        sourceTarget = null
        presentProgram = null
        presentQuad = null
        passesByName = emptyMap()
        uniformApplication.forget()
    }

    // --------------------------------------------------------------------- GLSurfaceView.Renderer --

    /**
     * A new context: build everything, re-upload the source, re-apply the recipe.
     *
     * This runs both for the first surface and for every resume after a context loss, and it is
     * deliberately the same code path for both. A recovery path that only runs on a loss is a
     * recovery path that is never exercised until a user finds the one device where it is broken;
     * this one runs every time the preview comes back, so it cannot rot.
     */
    override fun onSurfaceCreated(unused: GL10?, config: EGLConfig?) {
        startNewContext("the surface was created (first frame, or resume after a context loss)")
        onRenderRequested()
    }

    override fun onSurfaceChanged(unused: GL10?, width: Int, height: Int) {
        surfaceWidth = width
        surfaceHeight = height
        needsRedraw = true
        onRenderRequested()
    }

    /**
     * One frame.
     *
     * Order: detect a lost context, take delivery of a new source, ask the scheduler whether a frame
     * is due, then draw. The only thing that can be stale here is a recipe that arrived while this
     * frame was being set up - and rendering that one instead of the one the scheduler handed out is
     * strictly better, so the host always draws the newest recipe it has.
     */
    override fun onDrawFrame(unused: GL10?) {
        if (contextChangeDetected()) {
            startNewContext("the EGL context changed without onSurfaceCreated")
        }

        val pending = pendingSource.getAndSet(null)
        if (pending != null) {
            installSource(pending)
        }

        val frameDue = scheduler.poll() != null
        if (!frameDue && !needsRedraw) {
            // The vsync gate held a request back. With RENDERMODE_WHEN_DIRTY nothing will wake the
            // loop again, so ask for the next frame explicitly - otherwise the newest recipe would
            // sit in the mailbox until the user happened to touch something.
            if (scheduler.hasPending()) {
                onRenderRequested()
            }
            return
        }

        drawFrame()
        needsRedraw = false
    }

    // ------------------------------------------------------------------------------------- drawing --

    private fun drawFrame() {
        val activeGraph = graph ?: return
        val source = sourceTarget ?: return
        if (surfaceWidth <= 0 || surfaceHeight <= 0) {
            return
        }
        if (!activeGraph.isCreated) {
            return
        }

        // A recipe always exists, even before the user touches anything: the neutral one. Rendering
        // with no uniforms set at all would not be neutral - an unset uContrast is 0, not 1 - it would
        // be a white frame.
        //
        // THE UNIFORMS ARE MAPPED HERE, NOT WHERE THE RECIPE ARRIVES. This is the frame that knows
        // which source the graph is holding, so this is the frame whose `uImageSize` and preview scale
        // are the truth. [PreviewPipeline.UniformApplication] decides whether anything is due: a new
        // recipe, a newly installed source, or a fresh context all make it due, and an unchanged
        // recipe over an unchanged source does not.
        val recipe = lastRecipe.get() ?: NEUTRAL_RECIPE
        val due = uniformApplication.dueFor(recipe)
        if (due != null) {
            writeUniforms(due)
        }

        val result = activeGraph.render(source)
        present(result)
        scheduler.onFrameRendered(recipe, contextGeneration)
    }

    /**
     * Draws the graph's result to the window.
     *
     * The graph always writes into its own targets, so the last step is unavoidable: bind framebuffer
     * 0 and draw the result texture over the whole viewport. It is a draw and not a
     * `glBlitFramebuffer` because the targets are `RGBA16F` and the window is 8-bit, and GLES 3.0
     * only permits a blit between framebuffers with matching formats - a blit here would be an
     * `INVALID_OPERATION` on a strict driver, which is a black preview with no other symptom.
     *
     * The vertical flip lives here, once, rather than in the upload. A bitmap's row 0 is its top row,
     * and GL's texture row 0 is the bottom of the screen, so the source arrives upside down and stays
     * that way through every pass (they are all identity in position) until this pass flips it. Doing
     * it in the shader is free; doing it in the bitmap would cost a full copy of the preview on the
     * decode thread for every source.
     */
    private fun present(result: RenderTarget) {
        val program = presentProgram ?: return
        val quad = presentQuad ?: return
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        GLES30.glViewport(0, 0, surfaceWidth, surfaceHeight)
        program.use()
        result.bindTexture(ShaderPass.INPUT_TEXTURE_UNIT)
        program.setInt(UNIFORM_INPUT, ShaderPass.INPUT_TEXTURE_UNIT)
        quad.draw()
    }

    // ---------------------------------------------------------------------------- recipe uniforms --

    /**
     * Writes an already-mapped uniform list into each pass's program.
     *
     * Uniforms are program state and persist until the program is relinked or the context dies, so
     * this runs when the list is due - not per frame. That is the whole reason the passes are built
     * with sampler bindings only: `GlShaderPass.render` re-applies its own map on every draw, so
     * anything baked into a pass would win over this, every frame, forever.
     *
     * The mapping itself is [PreviewPipeline.toUniforms], reached through
     * [PreviewPipeline.UniformApplication.dueFor]: this function is only the GL half, and it takes
     * numbers it did not compute so that the numbers can be checked without a context.
     */
    private fun writeUniforms(uniforms: List<PassUniforms>) {
        for (passUniforms in uniforms) {
            val pass = passesByName[passUniforms.passName] ?: continue
            pass.program.use()
            for (entry in passUniforms.values) {
                pass.program.setUniform(entry.key, entry.value)
            }
        }
    }

    // ------------------------------------------------------------------------------- context life --

    /**
     * Adopts a fresh context: forget the old objects, rebuild, restore the state that survived.
     *
     * The order is the recovery contract stated in the file header. Note that nothing here asks
     * whether the loss was "expected": the callback and the detector both land here, and the cost of
     * rebuilding when you did not have to is a few milliseconds once.
     */
    private fun startNewContext(reason: String) {
        log("RenderHost: adopting a new GL context because $reason", null)
        abandonGlResources()
        contextGeneration++
        lastEglContext = currentEglContext()
        consecutiveLossDetections = 0
        buildGlResources()

        val source = lastSource
        if (source != null) {
            installSource(source)
        }
        // The recipe is deliberately NOT applied here. The programs are new and hold zeros, so
        // [uniformApplication] has been forgotten by [abandonGlResources] and the next draw re-maps
        // the recipe against whatever source is installed by then. Applying it here is exactly the
        // ordering defect this pass fixed: at this moment the source may not exist yet, and a recipe
        // mapped without one freezes `uImageSize` at (1, 1) and the preview scale at 1.0 until the
        // user happens to move a control.
        needsRedraw = true
    }

    /**
     * Drops every GL reference without deleting anything.
     *
     * This is the whole of the "context loss" handling and it is one line of reasoning: the objects
     * these ids name belonged to a context that no longer exists, so `glDelete*` would either be
     * ignored or - worse - delete a live object of the new context that happens to have the same name.
     * The names are recycled aggressively. Forgetting is the only correct action.
     */
    private fun abandonGlResources() {
        graph = null
        sourceTarget = null
        presentProgram = null
        presentQuad = null
        passesByName = emptyMap()
        uniformApplication.forget()
    }

    /** Builds every GL object for the current context. GL thread, context current. */
    private fun buildGlResources() {
        val passes = passFactory.createPasses()
        if (passes.isEmpty()) {
            throw IllegalStateException(
                "ShaderPassFactory returned no passes; the preview would be a black rectangle"
            )
        }
        validateFactoryContract(passes)

        val byName = LinkedHashMap<String, ShaderPass>(passes.size)
        for (pass in passes) {
            if (byName.put(pass.name, pass) != null) {
                throw IllegalStateException(
                    "ShaderPassFactory returned two passes named '${pass.name}'"
                )
            }
        }
        passesByName = byName

        graph = RenderGraph(passes, checkGlErrors)
        presentProgram = GlProgram(
            LABEL_PRESENT,
            PRESENT_VERTEX_SHADER,
            PRESENT_FRAGMENT_SHADER,
            mapOf(ATTRIBUTE_POSITION to 0)
        )
        presentQuad = FullscreenQuad()
        presentQuad?.create()

        if (checkGlErrors) {
            GlError.check("RenderHost.buildGlResources")
        }
    }

    /**
     * Refuses a pass that bakes a non-sampler uniform into its own map.
     *
     * This check exists because the bug it catches is silent and looks exactly like a broken slider:
     * `GlShaderPass.render` sets its whole uniform map on every draw, so a pass built at neutral
     * contrast would overwrite the recipe's contrast sixty times a second and the picture would never
     * change. Failing at context creation, with the pass and the uniform named, turns a two-day hunt
     * into a stack trace on the first frame.
     */
    private fun validateFactoryContract(passes: List<ShaderPass>) {
        for (pass in passes) {
            for (name in pass.uniforms.keys) {
                if (!STRUCTURAL_UNIFORMS.contains(name)) {
                    throw IllegalStateException(
                        "Pass '${pass.name}' was built with uniform '$name' set. A pass may only be " +
                            "built with its sampler bindings ($STRUCTURAL_UNIFORMS); every other " +
                            "uniform is written by RecipeUniforms when the recipe changes, and a " +
                            "value baked into the pass is re-applied over it on every frame, which " +
                            "pins that control and makes the slider look broken."
                    )
                }
            }
        }
    }

    /**
     * Makes [image] the source of the preview, allocating targets to match its size. GL thread.
     *
     * The render targets are sized from the *bitmap*, not the other way round, because
     * `glTexSubImage2D` cannot resize a texture and a decoded preview is only ever approximately the
     * size you asked for (`inSampleSize` halves). Sizing the graph from the bitmap means the two can
     * never disagree, and the present pass scales whatever comes out to the viewport.
     *
     * ## The ordering guarantee this method owns
     *
     * The uniforms are mapped for a preview scale and an image size, and both come from the source -
     * so the moment the source changes, the recipe that is already on the programs is describing the
     * wrong picture. [PreviewPipeline.UniformApplication.sourceInstalled] is therefore called here,
     * before anything is drawn, and it invalidates the applied recipe; the draw that follows re-maps
     * it. Without this, a recipe applied before the first source (which `startNewContext` used to do)
     * pins `uImageSize` at (1, 1) and the scale at 1.0 forever, and every pixel-denominated effect - 
     * grain cells, halation and glow radii, smear length - is computed for a 1x1 image.
     *
     * The geometry is recorded even when the graph does not exist yet: a source posted before the
     * context was built must still be the source the first frame is mapped for, and [lastSource] is
     * what `startNewContext` re-installs when the context does arrive.
     */
    private fun installSource(image: SourceImage) {
        val bitmap = image.bitmap
        if (bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) {
            log("RenderHost: ignoring a source bitmap that is recycled or empty", null)
            return
        }

        val geometry = PreviewPipeline.PreviewGeometry(
            previewWidth = bitmap.width,
            previewHeight = bitmap.height,
            sourceWidth = image.fullWidth,
            sourceHeight = image.fullHeight,
        )
        val wasApplied = uniformApplication.appliedRecipe != null
        lastSource = image
        uniformApplication.sourceInstalled(geometry)
        needsRedraw = true
        // The ordering guarantee, as a fact a session report can check: the uniforms are now mapped
        // for THIS size, and a recipe that was applied for the previous one has been dropped so the
        // next draw re-maps it.
        Trace.info(
            PreviewPipeline.TRACE_AREA,
            "gl.uniforms.rebased",
            geometry.describe() + ", recipe_remapped=" + wasApplied,
        )

        val activeGraph = graph ?: return

        val current = sourceTarget
        val sizeMatches = current != null &&
            current.width == bitmap.width &&
            current.height == bitmap.height
        if (!sizeMatches) {
            current?.release()
            val target = RenderTarget(bitmap.width, bitmap.height, RenderTarget.Format.RGBA8)
            target.create()
            sourceTarget = target
        }
        val target = sourceTarget ?: return

        uploader.upload(image, target)

        if (activeGraph.currentWidth != bitmap.width || activeGraph.currentHeight != bitmap.height) {
            activeGraph.create(bitmap.width, bitmap.height)
        }
    }

    // ------------------------------------------------------------------------- context loss probes --

    /**
     * True when the context this thread has current is not the one this host built its objects in.
     *
     * The primary signal is [onSurfaceCreated], which `GLSurfaceView` always calls for a new context.
     * This probe covers the paths where a context is destroyed and replaced without that callback, and
     * it is guarded on purpose: `EGL14.eglGetCurrentContext` returns a *new* Java object for the same
     * native context on every call, so the comparison is only meaningful if `EGLObjectHandle.equals`
     * compares native handles (it does on AOSP, and this is one of the platform details flagged as
     * unverified in this milestone's notes). If it ever compares identity instead, this probe would
     * fire on every single frame and the host would rebuild every shader sixty times a second - so
     * after [MAX_CONSECUTIVE_LOSS_DETECTIONS] consecutive firings it disarms itself and says so,
     * leaving the callback as the only trigger rather than making the app unusable.
     */
    private fun contextChangeDetected(): Boolean {
        if (!contextChangeDetectionArmed) {
            return false
        }
        val current = currentEglContext() ?: return false
        val previous = lastEglContext ?: return false
        if (current == previous) {
            consecutiveLossDetections = 0
            return false
        }
        consecutiveLossDetections++
        if (consecutiveLossDetections >= MAX_CONSECUTIVE_LOSS_DETECTIONS) {
            contextChangeDetectionArmed = false
            log(
                "RenderHost: eglGetCurrentContext changed on $consecutiveLossDetections consecutive " +
                    "frames, which means EGLContext equality is not comparing native handles on this " +
                    "device; the draw-time context probe is now disarmed and only onSurfaceCreated " +
                    "will trigger a rebuild",
                null
            )
            return false
        }
        return true
    }

    /** The context current on this thread, or null. */
    private fun currentEglContext(): EGLContext? {
        val context = EGL14.eglGetCurrentContext()
        if (context == null || context == EGL14.EGL_NO_CONTEXT) {
            return null
        }
        return context
    }

    private companion object {

        /** The neutral recipe: no edit at all. */
        val NEUTRAL_RECIPE: EditRecipe = EditRecipe()

        /** Label for the present program in a shader info log. */
        const val LABEL_PRESENT: String = "present"

        /** The present program's only vertex attribute. See [PRESENT_VERTEX_SHADER]. */
        const val ATTRIBUTE_POSITION: String = "aPosition"

        /** The present program's input sampler. */
        const val UNIFORM_INPUT: String = "uInput"

        /**
         * The only uniforms a pass may be built with.
         *
         * All four are sampler bindings - a texture unit is a property of the pass's resource, not of
         * the recipe - which is why they are the exception to "the recipe owns the uniforms".
         */
        val STRUCTURAL_UNIFORMS: Set<String> = setOf("uInput", "uLut", "uCurve", "uOverlay")

        /** How many consecutive probe firings before the draw-time detector gives up. */
        const val MAX_CONSECUTIVE_LOSS_DETECTIONS: Int = 3

        /**
         * The present pass's vertex shader.
         *
         * `aPosition` is a full-screen triangle-strip position in clip space, and the texture
         * coordinate is derived from it rather than passed in as a second attribute: that keeps the
         * program dependent on exactly one attribute location, which is the one thing this file has to
         * assume about `FullscreenQuad`'s vertex layout. The V flip is the only place the preview is
         * turned the right way up - see [present].
         */
        const val PRESENT_VERTEX_SHADER: String = """
            #version 300 es
            layout(location = 0) in vec2 aPosition;
            out vec2 vUv;
            void main() {
                vec2 uv = aPosition * 0.5 + 0.5;
                vUv = vec2(uv.x, 1.0 - uv.y);
                gl_Position = vec4(aPosition, 0.0, 1.0);
            }
        """

        /**
         * The present pass's fragment shader: copy the result texture, drop the alpha.
         *
         * `mediump` is enough because the value is already sRGB-encoded and is going straight to an
         * 8-bit window buffer - the precision was decided by the passes, not here.
         */
        const val PRESENT_FRAGMENT_SHADER: String = """
            #version 300 es
            precision mediump float;
            uniform sampler2D uInput;
            in vec2 vUv;
            out vec4 fragColor;
            void main() {
                fragColor = vec4(texture(uInput, vUv).rgb, 1.0);
            }
        """
    }
}

/** The default log sink. A separate function so the constructor default stays a lambda reference. */
internal fun logToLogcat(message: String, error: Throwable?) {
    if (error == null) {
        Log.w(LOG_TAG, message)
    } else {
        Log.e(LOG_TAG, message, error)
    }
}

/** Logcat tag for this module's render diagnostics. */
private const val LOG_TAG: String = "SightlineRenderHost"
