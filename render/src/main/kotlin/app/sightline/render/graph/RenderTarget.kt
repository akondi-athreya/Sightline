package app.sightline.render.graph

import android.opengl.GLES30

/**
 * One offscreen colour buffer: a texture plus the framebuffer object that renders into it.
 *
 * The graph needs somewhere to put a pass's output that is not the screen, because a pass must be
 * able to read the previous pass's result while it writes the next one. GL forbids sampling the
 * texture you are currently rendering into (the result is undefined, and on tile-based mobile GPUs it
 * is usually a silent feedback loop rather than an error), so the graph owns *two* of these and
 * alternates. This class is one half of that ping-pong pair; see [RenderGraph] for the pairing.
 *
 * ## Lifecycle
 *
 * ```
 * val target = RenderTarget(1080, 1440)
 * target.create()     // needs a current GL context on this thread
 * ...                 // many frames
 * target.release()    // frees the texture and the FBO
 * ```
 *
 * [release] is idempotent: the second call is a no-op rather than a double delete. That matters
 * because the graph releases its targets from more than one place (size change, surface loss, and
 * final teardown) and a double `glDeleteFramebuffers` on a recycled name can delete a *different*
 * live object on some drivers.
 *
 * A leaked FBO is not a leak of a few kilobytes: on a camera app it keeps the EGL context alive
 * while the next capture needs its own surface, and the capture after that fails with an opaque
 * driver error. Every object created here is deleted in [release].
 *
 * ## Threading
 *
 * Every method issues GL calls and must run on the thread that owns the EGL context, with that
 * context current. Nothing here is thread-safe and nothing guards against being called off-context;
 * a GL call with no current context is undefined behaviour, not an exception.
 *
 * ## Precision
 *
 * The default format is [Format.RGBA16F] rather than RGBA8 for a reason worth stating: the passes in
 * this graph hand each other *sRGB-encoded* values (each pass decodes, does its maths in linear
 * light, and re-encodes - see the shader sources). Encoding and decoding are not exactly inverse on
 * 8-bit storage, so an 8-bit intermediate would quantise the image once per pass and the error
 * compounds down the chain. Half floats hold the encoded range with enough precision that the
 * round trips are effectively lossless, and they also leave room above 1.0 so a later pass (a
 * highlight roll-off) can keep specular detail that a clamp would have destroyed - without
 * reallocating every target.
 */
class RenderTarget(
    val width: Int,
    val height: Int,
    val format: Format = Format.RGBA16F
) {

    /** Storage formats the graph can allocate. */
    enum class Format(internal val internalFormat: Int, internal val pixelType: Int) {
        /** 8 bits per channel. Correct for a display-referred buffer that is never re-quantised. */
        RGBA8(GLES30.GL_RGBA8, GLES30.GL_UNSIGNED_BYTE),

        /**
         * 16 bits per channel (half float). The default: see the class KDoc for why intermediates
         * want more than 8 bits per encode/decode round trip, and why headroom above 1.0 is useful.
         */
        RGBA16F(GLES30.GL_RGBA16F, GLES30.GL_HALF_FLOAT)
    }

    init {
        if (width <= 0 || height <= 0) {
            throw IllegalArgumentException("RenderTarget needs a positive size, was ${width}x$height")
        }
    }

    /** Framebuffer object name, or 0 before [create] and after [release]. */
    var framebufferId: Int = 0
        private set

    /** Colour texture name, or 0 before [create] and after [release]. */
    var textureId: Int = 0
        private set

    /** True once [create] has succeeded and [release] has not been called since. */
    val isCreated: Boolean
        get() = framebufferId != 0 && textureId != 0

    /**
     * Allocates the texture and the framebuffer.
     *
     * Calling it twice is a no-op rather than an error, so a caller that is unsure whether the
     * surface was already built (a resumed Activity, a retried render job) does not have to track it.
     *
     * The framebuffer completeness check is not optional: an incomplete FBO draws nothing, silently,
     * and the symptom is a black preview with no error anywhere. A throw here names the reason at the
     * first frame instead of the hundredth.
     */
    fun create() {
        if (isCreated) {
            return
        }
        release()

        val textures = IntArray(1)
        GLES30.glGenTextures(1, textures, 0)
        if (textures[0] == 0) {
            throw IllegalStateException(
                "glGenTextures returned 0 for a ${width}x$height target; the GL context is probably lost"
            )
        }
        textureId = textures[0]
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, textureId)
        GLES30.glTexImage2D(
            GLES30.GL_TEXTURE_2D,
            0,
            format.internalFormat,
            width,
            height,
            0,
            GLES30.GL_RGBA,
            format.pixelType,
            null
        )
        // Clamp rather than repeat: a fullscreen pass samples at the very edge of the texture, and
        // repeat wrapping would fold the opposite edge of the frame into the border pixel.
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)

        val framebuffers = IntArray(1)
        GLES30.glGenFramebuffers(1, framebuffers, 0)
        if (framebuffers[0] == 0) {
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
            release()
            throw IllegalStateException(
                "glGenFramebuffers returned 0 for a ${width}x$height target; the GL context is probably lost"
            )
        }
        framebufferId = framebuffers[0]
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, framebufferId)
        GLES30.glFramebufferTexture2D(
            GLES30.GL_FRAMEBUFFER,
            GLES30.GL_COLOR_ATTACHMENT0,
            GLES30.GL_TEXTURE_2D,
            textureId,
            0
        )
        val status = GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER)

        // Unbind before reporting: leaving a half-built FBO bound would poison the next draw.
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)

        if (status != GLES30.GL_FRAMEBUFFER_COMPLETE) {
            release()
            throw IllegalStateException(
                "Framebuffer for a ${width}x$height ${format.name} target is incomplete: " +
                    describeFramebufferStatus(status)
            )
        }
    }

    /**
     * Makes this target the render destination and sets the viewport to its full size.
     *
     * The viewport is part of binding on purpose. A pass that inherits the previous pass's viewport
     * renders into a corner of the buffer, and because the buffer is offscreen the mistake is only
     * visible later as a stretched or cropped image.
     */
    fun bind() {
        if (!isCreated) {
            throw IllegalStateException("bind() called on a target that was never created (or was released)")
        }
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, framebufferId)
        GLES30.glViewport(0, 0, width, height)
    }

    /** Binds the colour texture to [unit] so a sampler can read it as the pass input. */
    fun bindTexture(unit: Int) {
        if (textureId == 0) {
            throw IllegalStateException("bindTexture() called on a target that was never created (or was released)")
        }
        if (unit < 0) {
            throw IllegalArgumentException("Texture unit must be non-negative, was $unit")
        }
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0 + unit)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, textureId)
    }

    /**
     * Deletes the framebuffer and the texture. Safe to call twice, safe to call before [create].
     *
     * The order matters: the framebuffer is deleted first so that the texture is no longer attached
     * to anything when it goes. Ids are zeroed even if the driver reports nothing, so [isCreated]
     * cannot lie afterwards.
     */
    fun release() {
        if (framebufferId != 0) {
            val framebuffers = intArrayOf(framebufferId)
            GLES30.glDeleteFramebuffers(1, framebuffers, 0)
            framebufferId = 0
        }
        if (textureId != 0) {
            val textures = intArrayOf(textureId)
            GLES30.glDeleteTextures(1, textures, 0)
            textureId = 0
        }
    }

    private companion object {
        /** Symbolic name for a `glCheckFramebufferStatus` result, for the exception message. */
        fun describeFramebufferStatus(status: Int): String = when (status) {
            GLES30.GL_FRAMEBUFFER_COMPLETE -> "GL_FRAMEBUFFER_COMPLETE"
            GLES30.GL_FRAMEBUFFER_INCOMPLETE_ATTACHMENT -> "GL_FRAMEBUFFER_INCOMPLETE_ATTACHMENT"
            GLES30.GL_FRAMEBUFFER_INCOMPLETE_MISSING_ATTACHMENT ->
                "GL_FRAMEBUFFER_INCOMPLETE_MISSING_ATTACHMENT"
            GLES30.GL_FRAMEBUFFER_INCOMPLETE_DIMENSIONS -> "GL_FRAMEBUFFER_INCOMPLETE_DIMENSIONS"
            GLES30.GL_FRAMEBUFFER_UNSUPPORTED -> "GL_FRAMEBUFFER_UNSUPPORTED"
            else -> "unknown status 0x${Integer.toHexString(status)}"
        }
    }
}
