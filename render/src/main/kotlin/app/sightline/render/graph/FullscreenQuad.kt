package app.sightline.render.graph

import android.opengl.GLES30
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

/**
 * The geometry every pass draws: one oversized triangle that covers the viewport.
 *
 * ## Why a triangle and not a quad
 *
 * A fullscreen quad is normally two triangles, which needs six vertices, two draw ranges and a shared
 * diagonal edge. Rasterisers process that diagonal twice, and where the two triangles meet the
 * interpolated texture coordinates can differ in the last bit, producing a hairline seam that is
 * invisible in the preview and glaring in a 12 MP export - especially after a LUT, which amplifies a
 * one-LSB difference into a visible band. A single triangle has no interior edge at all: three
 * vertices, one `glDrawArrays`, nothing to seam.
 *
 * The triangle is deliberately larger than the clip volume. Its vertices are at (-1,-1), (3,-1) and
 * (-1,3) in normalised device coordinates, so the part inside the viewport is exactly the full screen
 * and the texture coordinates that survive clipping run 0..1 across it. The overhang is clipped away
 * by the hardware and costs nothing.
 *
 * ## Ownership and lifecycle
 *
 * One instance is shared by every pass in a [RenderGraph] - it is immutable state, so there is nothing
 * to duplicate. Create it once with [create], draw with [draw] as often as there are passes, and free
 * it with [release] (idempotent) when the graph tears down.
 *
 * ## Attribute locations
 *
 * The vertex shader declares `layout(location = 0) in vec2 aPosition` and
 * `layout(location = 1) in vec2 aTexCoord`. Every program the graph builds is also linked with those
 * names explicitly bound (see [attributeBindings]), so the two agree even if a shader is edited to drop
 * its layout qualifiers. That is why [draw] needs no program argument.
 *
 * ## Threading
 *
 * GL calls throughout: EGL context current on this thread, no exceptions.
 */
class FullscreenQuad {

    /** Vertex array object name, or 0 before [create] and after [release]. */
    var vertexArrayId: Int = 0
        private set

    /** Vertex buffer object name, or 0 before [create] and after [release]. */
    var vertexBufferId: Int = 0
        private set

    /** True once [create] has succeeded and [release] has not been called since. */
    val isCreated: Boolean
        get() = vertexArrayId != 0 && vertexBufferId != 0

    /**
     * Uploads the triangle and records the attribute layout in a VAO.
     *
     * The attribute pointers are set up here, once, while the VAO is bound: the VAO captures them, so
     * a draw is a bind plus a `glDrawArrays` and touches no attribute state. Doing it per frame is
     * three redundant GL calls per pass per frame for no benefit. A VAO also stops one pass's attribute
     * enable state from leaking into the next.
     *
     * Idempotent, like the rest of the lifecycle.
     */
    fun create() {
        if (isCreated) {
            return
        }
        release()

        val buffers = IntArray(1)
        GLES30.glGenBuffers(1, buffers, 0)
        if (buffers[0] == 0) {
            throw IllegalStateException(
                "glGenBuffers returned 0 for the fullscreen triangle; the GL context is probably lost"
            )
        }
        vertexBufferId = buffers[0]

        val vertices = ByteBuffer
            .allocateDirect(VERTICES.size * BYTES_PER_FLOAT)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
        vertices.put(VERTICES)
        vertices.position(0)

        val arrays = IntArray(1)
        GLES30.glGenVertexArrays(1, arrays, 0)
        if (arrays[0] == 0) {
            vertices.clear()
            release()
            throw IllegalStateException(
                "glGenVertexArrays returned 0 for the fullscreen triangle; the GL context is probably lost"
            )
        }
        vertexArrayId = arrays[0]

        GLES30.glBindVertexArray(vertexArrayId)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, vertexBufferId)
        GLES30.glBufferData(
            GLES30.GL_ARRAY_BUFFER,
            VERTICES.size * BYTES_PER_FLOAT,
            vertices,
            GLES30.GL_STATIC_DRAW
        )
        GLES30.glEnableVertexAttribArray(ATTRIB_POSITION)
        GLES30.glVertexAttribPointer(
            ATTRIB_POSITION,
            2,
            GLES30.GL_FLOAT,
            false,
            STRIDE_BYTES,
            0
        )
        GLES30.glEnableVertexAttribArray(ATTRIB_TEX_COORD)
        GLES30.glVertexAttribPointer(
            ATTRIB_TEX_COORD,
            2,
            GLES30.GL_FLOAT,
            false,
            STRIDE_BYTES,
            2 * BYTES_PER_FLOAT
        )
        GLES30.glBindVertexArray(0)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0)
    }

    /**
     * Draws the triangle into whatever framebuffer is currently bound.
     *
     * The caller is responsible for having bound the destination and the program; this only emits
     * geometry.
     */
    fun draw() {
        if (!isCreated) {
            throw IllegalStateException("draw() called on a quad that was never created (or was released)")
        }
        GLES30.glBindVertexArray(vertexArrayId)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, VERTEX_COUNT)
        GLES30.glBindVertexArray(0)
    }

    /** Deletes the VAO and the VBO. Idempotent, and safe before [create]. */
    fun release() {
        if (vertexArrayId != 0) {
            val arrays = intArrayOf(vertexArrayId)
            GLES30.glDeleteVertexArrays(1, arrays, 0)
            vertexArrayId = 0
        }
        if (vertexBufferId != 0) {
            val buffers = intArrayOf(vertexBufferId)
            GLES30.glDeleteBuffers(1, buffers, 0)
            vertexBufferId = 0
        }
    }

    companion object {
        /** Location of `aPosition` (xy in clip space). */
        const val ATTRIB_POSITION: Int = 0

        /** Location of `aTexCoord` (uv in 0..1 over the visible viewport). */
        const val ATTRIB_TEX_COORD: Int = 1

        /**
         * Attribute name to location, for [GlProgram]'s pre-link binding. Kept next to the geometry
         * so the vertex shader's `layout(location = ...)` and the VBO cannot drift apart silently.
         */
        val attributeBindings: Map<String, Int> = mapOf(
            "aPosition" to ATTRIB_POSITION,
            "aTexCoord" to ATTRIB_TEX_COORD
        )

        private const val VERTEX_COUNT: Int = 3
        private const val FLOATS_PER_VERTEX: Int = 4
        private const val BYTES_PER_FLOAT: Int = 4
        private const val STRIDE_BYTES: Int = FLOATS_PER_VERTEX * BYTES_PER_FLOAT

        /**
         * Interleaved position and texture coordinate per vertex: `x, y, u, v`.
         *
         * The coordinates above 1 are what make the clipped region sample 0..1 exactly; clamping them
         * to the triangle's visible corners instead would leave the top-right of the screen
         * un-covered.
         */
        private val VERTICES: FloatArray = floatArrayOf(
            -1f, -1f, 0f, 0f,
            3f, -1f, 2f, 0f,
            -1f, 3f, 0f, 2f
        )
    }
}
