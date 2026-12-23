package app.sightline.feature_develop.gl

import android.content.Context
import android.opengl.GLSurfaceView
import app.sightline.edit.recipe.EditRecipe
import app.sightline.feature_develop.PreviewPipeline
import app.sightline.trace.Trace

/**
 * The `View` that owns the preview's EGL context and render thread, and the only thing that creates
 * a [RenderHost].
 *
 * ## Why a GLSurfaceView and not a Compose surface
 *
 * A Compose `AndroidExternalSurface` gives you an `android.view.Surface` and nothing else: you write
 * the EGL setup, the render thread, the loop and the surface lifecycle yourself, and every one of
 * those has a failure mode that looks like a black rectangle. `GLSurfaceView` already has all four,
 * and - decisively for this milestone - it calls `onSurfaceCreated` again every time the context is
 * recreated, which is exactly the hook context-loss recovery needs. The cost is that the preview is a
 * `View` inside the Compose tree via `AndroidView`, so it cannot be transformed or clipped by Compose
 * modifiers and its frames come from its own loop rather than Compose's frame clock. For a camera
 * preview that is the right trade; see the header of [RenderHost] for the full argument.
 *
 * ## Context loss, and why `preserveEGLContextOnPause` is off
 *
 * `GLSurfaceView` can be asked to try to keep its EGL context across a pause. This host deliberately
 * does not, because "try" is the operative word: on some devices the context survives, on others it
 * does not, and the result is a preview that is correct on the device in your hand and black on the
 * one in the bug report. With preservation off, the context is destroyed and recreated on every
 * backgrounding, `onSurfaceCreated` fires every time, and the recovery path runs on every resume -
 * so it is exercised constantly by everyone, including you, instead of rotting in a rarely-taken
 * branch.
 *
 * ## Rendering mode
 *
 * `RENDERMODE_WHEN_DIRTY`: a frame is drawn when someone asks for one, not sixty times a second
 * forever. An idle preview on an editing screen should cost nothing, and the scheduler's latest-wins
 * mailbox already collapses a burst of slider ticks into one frame per vsync. `CONTINUOUSLY` would
 * spend the whole GPU budget redrawing a picture that has not changed.
 *
 * ## Lifecycle
 *
 * ```kotlin
 * val host = remember { GlSurfaceHost(context, passFactory) }
 * AndroidView(factory = { host })
 * DisposableEffect(Unit) { onDispose { host.dispose() } }
 * ```
 *
 * `onPause`/`onResume` must be forwarded from the Activity (or handled by the hosting
 * `AndroidView`'s lifecycle); `dispose` is for the end of the screen's life.
 */
class GlSurfaceHost(
    context: Context,
    passFactory: ShaderPassFactory,
    checkGlErrors: Boolean = false,
    log: (String, Throwable?) -> Unit = ::logToLogcat
) : GLSurfaceView(context) {

    /**
     * The renderer. Submit recipes and sources to it from any thread; it never touches GL off the
     * render thread, which is the property the whole module is built around.
     */
    val host: RenderHost = RenderHost(
        passFactory = passFactory,
        onRenderRequested = { requestRender() },
        checkGlErrors = checkGlErrors,
        log = log
    )

    init {
        // GLES 3.0: RenderTarget's half-float intermediates and the shaders' `texelFetch` both need it.
        setEGLContextClientVersion(3)
        setEGLConfigChooser(8, 8, 8, 8, 0, 0)
        // See the class KDoc: off on purpose, so that the recovery path is the only path.
        preserveEGLContextOnPause = false
        setRenderer(host)
        setRenderMode(GLSurfaceView.RENDERMODE_WHEN_DIRTY)
    }

    /**
     * The source most recently handed over, kept so it can be re-posted when the surface comes back.
     *
     * WHY THE VIEW KEEPS IT: the hand-over to [RenderHost] is a one-slot mailbox that is *consumed* on
     * the first frame after it is posted, and a post that arrives while the graph does not yet exist is
     * dropped. Nothing in the composition ever posts it again - the effect is keyed on the decoded
     * bitmap, which does not change - so a single dropped post leaves the preview with no texture and
     * the picture frozen on the decoded bitmap, forever, with no error. Re-posting on attach costs one
     * texture upload per surface and removes that permanent failure.
     */
    private var lastImage: SourceImage? = null

    /**
     * Hands the source to preview. Any thread; safe to call from a composition.
     *
     * Decode off the main thread first ([TextureUploader.decodeSampled]) - this method only posts.
     */
    fun setSource(image: SourceImage) {
        lastImage = image
        host.setSource(image)
        Trace.info(
            PreviewPipeline.TRACE_AREA,
            "gl.source.posted",
            image.previewWidth.toString() + "x" + image.previewHeight + " from " +
                image.fullWidth + "x" + image.fullHeight
        )
    }

    /** Queues [recipe] as the newest thing to show. Any thread; coalesced by the scheduler. */
    fun submitRecipe(recipe: EditRecipe) {
        host.submitRecipe(recipe)
    }

    /**
     * Deletes the host's GL objects. Call once, when the screen is finished with the preview.
     *
     * The release is posted to the render thread, which is the only thread that may run it. It has to
     * happen *before* the view's context goes away, which is why it is a post and not a call:
     * `GLSurfaceView.Renderer` has no destroy callback, so there is no later opportunity. If it is
     * never called the objects are still freed when the context dies - a leak bounded by the context
     * itself - so this is tidiness rather than correctness.
     */
    fun dispose() {
        queueEvent { host.release() }
    }

    /**
     * Pauses the render thread. No GL call may be made from here.
     *
     * `super.onPause()` destroys the EGL context (preservation is off), which is the event the whole
     * recovery path exists for: everything the host created is now garbage, and it will be rebuilt in
     * `onSurfaceCreated` on resume.
     */
    override fun onPause() {
        super.onPause()
    }

    /** Resumes the render thread. The context is recreated and the preview redrawn from scratch. */
    override fun onResume() {
        super.onResume()
    }

    /**
     * Starts the surface with the view, and re-posts the source it already has.
     *
     * WHY THIS OVERRIDE EXISTS AT ALL: `GLSurfaceView` requires its owner to forward `onResume` and
     * `onPause`, and this view is hosted by an `AndroidView` inside Compose, where nobody does. The
     * consequence was documented in `STATE.md` as a known defect - "press Home in Develop and the
     * image dies" - because the render thread keeps a context that the window has already destroyed. A
     * `View` is attached and detached exactly when it is shown and hidden, so those two callbacks are
     * the honest place to forward the lifecycle from, and they need no Activity plumbing.
     *
     * The re-post after `super.onAttachedToWindow()` matters for the reason on [lastImage]: attaching
     * starts a fresh render thread with an empty mailbox, and a recipe submitted before attach has no
     * texture to draw it on.
     */
    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        onResume()
        val image = lastImage
        if (image != null) {
            host.setSource(image)
        }
        Trace.info(
            PreviewPipeline.TRACE_AREA,
            "gl.host.attached",
            "generation=" + host.contextGeneration + ", source_reposted=" + (image != null)
        )
    }

    /**
     * Pauses the render thread with the view, so the context is destroyed deliberately rather than
     * being torn down underneath a live render thread.
     *
     * The order is the reverse of [onAttachedToWindow]: pause first, then let the framework detach. A
     * paused `GLSurfaceView` keeps its last frame and recreates everything in `onSurfaceCreated` when it
     * is attached again, which is the path this screen needs to work every time.
     */
    override fun onDetachedFromWindow() {
        Trace.info(PreviewPipeline.TRACE_AREA, "gl.host.detached", null)
        onPause()
        super.onDetachedFromWindow()
    }
}
