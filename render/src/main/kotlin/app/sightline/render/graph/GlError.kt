package app.sightline.render.graph

import android.opengl.GLES30

/**
 * Drains the GL error queue and turns it into an exception that names the call site.
 *
 * ## Why this exists at all
 *
 * `glGetError` is a *synchronous* query: on most mobile drivers it forces the pipeline to flush so
 * the driver can report whether the command you just issued was accepted. Called after every draw it
 * costs real milliseconds, which is why the graph only calls it in debug builds. The trade is
 * deliberate and it is the right one: in debug, an error attributed to `pass 'lut'` saves an afternoon
 * of bisecting a black screen, and in release nobody pays for it.
 *
 * ## Why it needs a label
 *
 * GL's error state is a single queue with no notion of who caused it. An error left over from an
 * earlier call is reported against whatever runs next, which sends you looking in the wrong shader.
 * So the graph *clears* the queue before a pass and *drains* it after: everything reported then
 * belongs to that pass. [clear] exists for exactly that and should always precede a [check].
 *
 * The [enabled] flag is the debug switch. It defaults to `false` because the render module cannot see
 * the app's `BuildConfig.DEBUG` (that class is generated per Gradle module), and reflection to find it
 * is worse than asking the caller for one boolean. The composition root passes `BuildConfig.DEBUG`
 * into [RenderGraph].
 */
object GlError {

    /** When false, [check] does nothing. Set once at graph construction, never per frame. */
    var enabled: Boolean = false

    /**
     * Some drivers return a non-zero code forever (a latched error from a lost context). The drain is
     * capped so a broken device throws a useful exception instead of spinning the render thread.
     */
    private const val MAX_ERRORS_PER_DRAIN: Int = 16

    /** Empties the error queue without reporting it, so the next [check] blames the right call. */
    fun clear() {
        if (!enabled) {
            return
        }
        var drained = 0
        while (drained < MAX_ERRORS_PER_DRAIN && GLES30.glGetError() != GLES30.GL_NO_ERROR) {
            drained++
        }
    }

    /**
     * Drains the error queue and throws [GlException] if anything was in it.
     *
     * [label] names the operation that just ran, e.g. `pass 'exposure'` or `create`. It goes into the
     * exception message verbatim because that string is what a developer greps for in a logcat dump.
     */
    fun check(label: String) {
        if (!enabled) {
            return
        }
        val codes = ArrayList<Int>(4)
        var drained = 0
        while (drained < MAX_ERRORS_PER_DRAIN) {
            val code = GLES30.glGetError()
            if (code == GLES30.GL_NO_ERROR) {
                break
            }
            codes.add(code)
            drained++
        }
        if (codes.isNotEmpty()) {
            throw GlException(label, codes)
        }
    }

    /** Symbolic GL name for an error code, so messages read `GL_INVALID_OPERATION`, not `1282`. */
    fun nameOf(code: Int): String = when (code) {
        GLES30.GL_NO_ERROR -> "GL_NO_ERROR"
        GLES30.GL_INVALID_ENUM -> "GL_INVALID_ENUM"
        GLES30.GL_INVALID_VALUE -> "GL_INVALID_VALUE"
        GLES30.GL_INVALID_OPERATION -> "GL_INVALID_OPERATION"
        GLES30.GL_INVALID_FRAMEBUFFER_OPERATION -> "GL_INVALID_FRAMEBUFFER_OPERATION"
        GLES30.GL_OUT_OF_MEMORY -> "GL_OUT_OF_MEMORY"
        else -> "GL_UNKNOWN_ERROR"
    }
}

/**
 * A GL error attributed to one labelled operation.
 *
 * [codes] keeps every code drained in one check, because a pass that fails validation usually fails
 * it several times in the same draw and seeing all of them is what reveals the pattern.
 */
class GlException(
    val label: String,
    val codes: List<Int>
) : RuntimeException(buildMessage(label, codes)) {

    private companion object {
        fun buildMessage(label: String, codes: List<Int>): String {
            val names = codes.joinToString(", ") { code ->
                "${GlError.nameOf(code)} (0x${Integer.toHexString(code)})"
            }
            return "OpenGL error after $label: $names"
        }
    }
}
