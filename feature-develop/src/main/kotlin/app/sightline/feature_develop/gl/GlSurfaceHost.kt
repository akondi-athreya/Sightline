package app.sightline.feature_develop.gl

import android.content.Context
import android.opengl.GLSurfaceView
import app.sightline.edit.recipe.EditRecipe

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
     * Hands the source to preview. Any thread; safe to call from a composition.
     *
     * Decode off the main thread first ([TextureUploader.decodeSampled]) - this method only posts.
     */
    fun setSource(image: SourceImage) {
        host.setSource(image)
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
}
