package app.sightline.render.graph

import android.opengl.GLES30
import app.sightline.render.lut.CubeLut
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

/**
 * The value of one uniform, as plain data.
 *
 * This type is the reason the whole graph is testable on a machine with no GPU. A pass's parameters
 * are not closures, not `FloatArray`s poked into GL at draw time, and not a reference to a slider's
 * state: they are an immutable, comparable, printable description of "what this pass is set to right
 * now". A [PassDescription] built from these can be constructed, compared and asserted in a JVM unit
 * test, and the GL path is a single `when` in [GlProgram.setUniform] that consumes the same values.
 *
 * Only the types the pass library actually needs are here. Adding a matrix case when a pass needs one
 * is a two-line change; carrying unused variants would make the exhaustive `when` in the program
 * harder to read.
 */
sealed class UniformValue {

    /** A single float, e.g. exposure in stops. */
    data class Float1(val value: Float) : UniformValue()

    /** Two floats, e.g. a texel size. */
    data class Float2(val x: Float, val y: Float) : UniformValue()

    /** Three floats, e.g. a domain minimum. */
    data class Float3(val x: Float, val y: Float, val z: Float) : UniformValue()

    /** Four floats, e.g. a lift/gamma/gain vector with alpha. */
    data class Float4(val x: Float, val y: Float, val z: Float, val w: Float) : UniformValue()

    /** An int, e.g. a LUT lattice size. */
    data class Int1(val value: Int) : UniformValue()

    /**
     * A sampler bound to a texture unit. The texture itself is bound by a [PassResource] or by the
     * graph's input binding; this only records *which unit* the shader should read.
     */
    data class Sampler2D(val textureUnit: Int) : UniformValue()

    companion object {
        /** Shorthand for a single float uniform. */
        fun of(value: Float): UniformValue = Float1(value)

        /** Shorthand for an int uniform. */
        fun of(value: Int): UniformValue = Int1(value)
    }
}

/**
 * Receives uniforms in the exact order the graph applies them.
 *
 * The graph's real GL path and the unit tests drive the *same* ordering through this interface, so a
 * test that records into a [UniformSink] is testing the order the GPU sees, not a parallel
 * reimplementation of it.
 */
fun interface UniformSink {
    fun set(passName: String, uniformName: String, value: UniformValue)
}

/**
 * Applies a uniform map in its declaration order.
 *
 * One implementation, used by both [GlShaderPass.render] and [PingPongPlan.forEachUniform]. Uniform
 * order does not matter to GL itself, but it *does* matter when two uniforms interact (a strength
 * before the value it scales) and it certainly matters to a test asserting what the pipeline did, so
 * having a single iteration order is worth the indirection.
 */
internal inline fun forEachUniformInOrder(
    uniforms: Map<String, UniformValue>,
    action: (name: String, value: UniformValue) -> Unit
) {
    for (entry in uniforms) {
        action(entry.key, entry.value)
    }
}

/**
 * A GL resource a pass needs bound before it draws - today, the 3D LUT atlas.
 *
 * Kept separate from uniforms because a texture is not a value: it is a live GL object with its own
 * lifecycle, bound to a unit, and it must be released exactly once.
 */
interface PassResource {

    /** Binds the resource to its texture unit. Called on every frame the owning pass renders. */
    fun bind()

    /** Frees the underlying GL objects. Idempotent. */
    fun release()
}

/**
 * One step of the render pipeline: a program, the uniforms it is set to, and whether it runs.
 *
 * ## Contract with the graph
 *
 * [render] is called only for enabled passes, and only from [RenderGraph.render] on the GL thread with
 * a current context. It is responsible for binding its own output framebuffer and its own program; the
 * graph has already decided which targets are input and output.
 *
 * The input texture is bound to [INPUT_TEXTURE_UNIT] by the implementation, so a pass's fragment
 * shader can hard-code `uniform sampler2D uInput` pointing at unit 0 and any extra texture (the LUT)
 * starts at unit 1. Making the convention part of the interface is what lets the graph hand any pass
 * any target without knowing what it does.
 *
 * ## Lifecycle
 *
 * A pass is created once, with its program, and reused for every frame - nothing here allocates per
 * frame. [release] frees the program and every [PassResource]; the graph owns its passes and calls it
 * exactly once, so a pass must not be shared between two graphs.
 */
interface ShaderPass {

    /** Stable name, used in error messages, in the description model, and as the UI's handle. */
    val name: String

    /**
     * When false the graph skips this pass completely: no target bound, no uniform set, no draw. The
     * ping-pong is unaffected - see [RenderGraphDescription.plan].
     */
    var enabled: Boolean

    /** The linked program. Exposed so a debug screen can dump [GlProgram.debugReport]. */
    val program: GlProgram

    /** The uniform set this pass applies, in application order. */
    val uniforms: Map<String, UniformValue>

    /** This pass as pure data, safe to build and inspect with no GL context. */
    fun describe(): PassDescription

    /** Renders [input] into [output] using [quad]. GL thread, current context, output unbound by caller. */
    fun render(input: RenderTarget, output: RenderTarget, quad: FullscreenQuad)

    /** Frees the program and resources. Idempotent. */
    fun release()

    companion object {
        /** Unit 0 is reserved for the pass input; resources such as the LUT atlas use 1 and up. */
        const val INPUT_TEXTURE_UNIT: Int = 0
    }
}

/**
 * The only [ShaderPass] implementation: a program plus its uniform data plus its bound resources.
 *
 * Everything that varies between passes is data ([uniforms], [enabled]) or a resource list; there is
 * no subclass per effect and no per-pass Kotlin code path, which is what keeps the pipeline
 * inspectable. A new look effect is a new `.frag` file and a new [PassDescription], not a new class.
 */
class GlShaderPass(
    initial: PassDescription,
    override val program: GlProgram,
    private val resources: List<PassResource> = emptyList()
) : ShaderPass {

    override val name: String = initial.name

    /**
     * Copied into an order-preserving map: the pass owns its uniforms from here on, so mutating the
     * description that built it cannot change what the GPU receives.
     */
    override val uniforms: Map<String, UniformValue> = LinkedHashMap(initial.uniforms)

    override var enabled: Boolean = initial.enabled

    override fun describe(): PassDescription = PassDescription(name, enabled, uniforms)

    override fun render(input: RenderTarget, output: RenderTarget, quad: FullscreenQuad) {
        // Destination first: binding the FBO also sets the viewport, so nothing from the previous
        // pass's viewport can leak into this draw.
        output.bind()
        program.use()
        input.bindTexture(ShaderPass.INPUT_TEXTURE_UNIT)
        for (resource in resources) {
            resource.bind()
        }
        forEachUniformInOrder(uniforms) { uniformName, value -> program.setUniform(uniformName, value) }
        quad.draw()
    }

    override fun release() {
        for (resource in resources) {
            resource.release()
        }
        program.release()
    }
}

/**
 * A [CubeLut] uploaded as a 2D texture atlas, for `lut.frag` to sample with tetrahedral interpolation.
 *
 * ## Why an atlas and not a 3D texture
 *
 * GLES 3.0 does have `sampler3D`, but the LUT also has to work on a GLES 2.0 fallback path and on
 * drivers where 3D texture filtering is uneven, and - more importantly - tetrahedral interpolation
 * here is done by hand with `texelFetch`, so hardware filtering buys nothing. An atlas of N tiles of
 * N x N is the layout every mobile LUT engine uses and it makes the address arithmetic explicit.
 *
 * Layout: tile `b` (blue index) occupies columns `b * N .. b * N + N - 1`; within a tile, `x` is the red
 * index and `y` is the green index, matching the `.cube` file order that [CubeLut] stores (red varying
 * fastest). Texel `(b * N + r, g)` is therefore node `(r, g, b)`.
 *
 * ## Why RGBA32F and NEAREST
 *
 * 32-bit float textures are not guaranteed to be *filterable* in GLES 3.0 - that needs
 * `OES_texture_float_linear` - but `texelFetch` does not filter, so nearest sampling plus `texelFetch`
 * is both portable and exact. 32-bit storage also matters for correctness: a half-float LUT node
 * quantises at about 1e-3 near white, which is enough to put a visible step in a smooth gradient after
 * a strong look. The alpha channel is uploaded as 1.0 so the shader can fetch a `vec4` and ignore it.
 *
 * ## Lifecycle
 *
 * [create] uploads the atlas once - never per frame, because a texture upload on the main thread is
 * the first-drag jank every review of this kind of engine mentions. [release] deletes the texture and
 * is idempotent. GL thread, current context, throughout.
 */
class LutAtlas(
    private val lut: CubeLut,
    val textureUnit: Int = 1
) : PassResource {

    /** Lattice size N. */
    val size: Int = lut.size

    /** Atlas width in texels: N tiles of N columns. */
    val atlasWidth: Int = lut.size * lut.size

    /** Atlas height in texels: N rows, one per green index. */
    val atlasHeight: Int = lut.size

    /** Texture name, or 0 before [create] and after [release]. */
    var textureId: Int = 0
        private set

    init {
        if (textureUnit <= ShaderPass.INPUT_TEXTURE_UNIT) {
            throw IllegalArgumentException(
                "The LUT atlas must use a texture unit above ${ShaderPass.INPUT_TEXTURE_UNIT} " +
                    "(unit 0 is the pass input), was $textureUnit"
            )
        }
    }

    /**
     * Builds the atlas and uploads it as a `GL_RGBA32F` 2D texture.
     *
     * Idempotent. The repack costs one pass over the LUT (a 64-node LUT is 786k floats, a few
     * milliseconds) and happens once per look, not once per frame.
     */
    fun create() {
        if (textureId != 0) {
            return
        }
        val atlas = buildAtlas()

        val textures = IntArray(1)
        GLES30.glGenTextures(1, textures, 0)
        if (textures[0] == 0) {
            throw IllegalStateException(
                "glGenTextures returned 0 for a $size-node LUT atlas; the GL context is probably lost"
            )
        }
        textureId = textures[0]
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, textureId)
        GLES30.glTexImage2D(
            GLES30.GL_TEXTURE_2D,
            0,
            GLES30.GL_RGBA32F,
            atlasWidth,
            atlasHeight,
            0,
            GLES30.GL_RGBA,
            GLES30.GL_FLOAT,
            atlas
        )
        // texelFetch ignores both of these, but a driver may still validate them on sample, and a
        // mipmapped or repeating LUT atlas is never what a look wants.
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_NEAREST)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_NEAREST)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
    }

    override fun bind() {
        if (textureId == 0) {
            throw IllegalStateException("bind() called on a LUT atlas that was never created (or was released)")
        }
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0 + textureUnit)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, textureId)
    }

    override fun release() {
        if (textureId != 0) {
            val textures = intArrayOf(textureId)
            GLES30.glDeleteTextures(1, textures, 0)
            textureId = 0
        }
    }

    /** Repacks `.cube` order into tile order. Separated out so it can be reasoned about (and tested) alone. */
    private fun buildAtlas(): FloatBuffer {
        val nodes = atlasWidth * atlasHeight * 4
        val floats = FloatArray(nodes)
        for (b in 0 until size) {
            for (g in 0 until size) {
                for (r in 0 until size) {
                    val source = ((b * size + g) * size + r) * 3
                    val x = b * size + r
                    val destination = (g * atlasWidth + x) * 4
                    floats[destination] = lut.data[source]
                    floats[destination + 1] = lut.data[source + 1]
                    floats[destination + 2] = lut.data[source + 2]
                    floats[destination + 3] = 1f
                }
            }
        }
        val buffer = ByteBuffer
            .allocateDirect(nodes * BYTES_PER_FLOAT)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
        buffer.put(floats)
        buffer.position(0)
        return buffer
    }

    private companion object {
        const val BYTES_PER_FLOAT: Int = 4
    }
}
