package app.sightline.render.graph

import android.opengl.GLES30

/**
 * A compiled and linked GLSL ES 3.00 program, with its uniform locations cached by name.
 *
 * ## Failure has to be loud
 *
 * A shader that fails to compile or link does not throw, does not return null, and does not stop the
 * app: GL hands back a program object that draws nothing, and the only symptom is a black frame. On a
 * phone there is no console, no stack trace and no line number, so a boolean "it failed" is worthless.
 * Every failure here therefore throws an exception carrying the **complete** `glGetShaderInfoLog` /
 * `glGetProgramInfoLog` text, plus the source with line numbers so the log's `0:12(3): error:` can be
 * read without opening the file. This is the single most valuable diagnostic in the GPU pipeline.
 *
 * ## Uniforms
 *
 * Locations are looked up once and cached. A missing uniform is **not** an error: the GLSL compiler
 * removes any uniform the program does not actually read, and `glGetUniformLocation` then returns -1
 * for a name that is spelled correctly in both places. Treating that as fatal would make the graph
 * brittle against harmless shader edits. It is instead recorded, so [unresolvedUniforms] and
 * [debugReport] can show a developer that a uniform they expected to bind went nowhere - which is the
 * *other* classic silent bug (a slider that does nothing because the name was `uContrast` in one place
 * and `uContrasts` in the other).
 *
 * ## Lifecycle
 *
 * ```
 * val program = GlProgram("exposure", vertexSource, fragmentSource, ATTRIBUTE_BINDINGS)
 * program.use()
 * program.setUniform("uExposureStops", UniformValue.Float1(1.5f))
 * program.release()   // deletes exactly once
 * ```
 *
 * ## Threading
 *
 * Construction and every method issue GL calls: they need the EGL context current on the calling
 * thread. Uniform setters additionally require [use] to have been called for this program.
 */
class GlProgram(
    val label: String,
    vertexSource: String,
    fragmentSource: String,
    attributeBindings: Map<String, Int> = emptyMap()
) {

    /** GL program name, or 0 before construction completes and after [release]. */
    var programId: Int = 0
        private set

    private val uniformLocations: HashMap<String, Int> = HashMap()

    /**
     * Uniform names this program asked for that GL did not resolve, in first-asked order. Expected to
     * be non-empty whenever the shader legitimately optimises a uniform away; suspicious otherwise.
     */
    private val unresolved: LinkedHashSet<String> = LinkedHashSet()

    init {
        if (vertexSource.isBlank()) {
            throw ShaderCompileException(label, "vertex", "the source is empty", vertexSource)
        }
        if (fragmentSource.isBlank()) {
            throw ShaderCompileException(label, "fragment", "the source is empty", fragmentSource)
        }
        programId = buildProgram(vertexSource, fragmentSource, attributeBindings)
    }

    /** Makes this program the current one. Required before any uniform setter or draw. */
    fun use() {
        requireProgram()
        GLES30.glUseProgram(programId)
    }

    /**
     * Cached `glGetUniformLocation`. Returns -1 when the uniform is not active in the program, which
     * is normal for a uniform the compiler eliminated; the name is then recorded for [debugReport].
     */
    fun uniformLocation(name: String): Int {
        val cached = uniformLocations[name]
        if (cached != null) {
            return cached
        }
        requireProgram()
        val location = GLES30.glGetUniformLocation(programId, name)
        uniformLocations[name] = location
        if (location < 0) {
            unresolved.add(name)
        }
        return location
    }

    /** Sets a scalar float uniform. Ignored (and recorded) when the program does not use it. */
    fun setFloat(name: String, value: Float) {
        val location = uniformLocation(name)
        if (location >= 0) {
            GLES30.glUniform1f(location, value)
        }
    }

    /** Sets an integer uniform, including sampler bindings. */
    fun setInt(name: String, value: Int) {
        val location = uniformLocation(name)
        if (location >= 0) {
            GLES30.glUniform1i(location, value)
        }
    }

    /** Sets a `vec2` uniform. */
    fun setVec2(name: String, x: Float, y: Float) {
        val location = uniformLocation(name)
        if (location >= 0) {
            GLES30.glUniform2f(location, x, y)
        }
    }

    /** Sets a `vec3` uniform. */
    fun setVec3(name: String, x: Float, y: Float, z: Float) {
        val location = uniformLocation(name)
        if (location >= 0) {
            GLES30.glUniform3f(location, x, y, z)
        }
    }

    /** Sets a `vec4` uniform. */
    fun setVec4(name: String, x: Float, y: Float, z: Float, w: Float) {
        val location = uniformLocation(name)
        if (location >= 0) {
            GLES30.glUniform4f(location, x, y, z, w)
        }
    }

    /**
     * Sets one uniform from its plain-data description.
     *
     * The graph's passes hold their uniforms as [UniformValue] so the same pass can be described,
     * compared and tested with no GL context; this is the one place that turns that description back
     * into GL calls.
     */
    fun setUniform(name: String, value: UniformValue) {
        when (value) {
            is UniformValue.Float1 -> setFloat(name, value.value)
            is UniformValue.Float2 -> setVec2(name, value.x, value.y)
            is UniformValue.Float3 -> setVec3(name, value.x, value.y, value.z)
            is UniformValue.Float4 -> setVec4(name, value.x, value.y, value.z, value.w)
            is UniformValue.Int1 -> setInt(name, value.value)
            is UniformValue.Sampler2D -> setInt(name, value.textureUnit)
        }
    }

    /** Uniform names that GL did not resolve. Empty in the healthy case. */
    fun unresolvedUniforms(): Set<String> = LinkedHashSet(unresolved)

    /**
     * A one-line-per-uniform report for a debug log or a dump screen.
     *
     * Deliberately a String rather than a call to `android.util.Log`: this class stays free of
     * Android logging so it can be exercised by JVM tests and so the caller decides where diagnostics
     * go (logcat in debug, a crash-report breadcrumb in release).
     */
    fun debugReport(): String {
        val builder = StringBuilder()
        builder.append("GlProgram(").append(label).append(") id=").append(programId)
        builder.append(" uniforms=").append(uniformLocations.size)
        builder.append(" unresolved=").append(unresolved.size)
        for (name in unresolved) {
            builder.append("\n  unresolved uniform: ").append(name)
        }
        return builder.toString()
    }

    /**
     * Deletes the program. Idempotent: the second call is a no-op, so a graph that releases passes
     * from both its own [RenderGraph.release] and a surface-loss path cannot double-delete a name
     * that the driver may already have reused.
     */
    fun release() {
        if (programId != 0) {
            GLES30.glDeleteProgram(programId)
            programId = 0
        }
        uniformLocations.clear()
        unresolved.clear()
    }

    private fun requireProgram() {
        if (programId == 0) {
            throw IllegalStateException(
                "GlProgram '$label' has been released (or failed to build); it cannot be used"
            )
        }
    }

    private fun buildProgram(
        vertexSource: String,
        fragmentSource: String,
        attributeBindings: Map<String, Int>
    ): Int {
        val vertexShader = compileShader(GLES30.GL_VERTEX_SHADER, vertexSource, "vertex")
        val fragmentShader = try {
            compileShader(GLES30.GL_FRAGMENT_SHADER, fragmentSource, "fragment")
        } catch (failure: ShaderCompileException) {
            // A fragment failure must not leak the vertex shader that already compiled.
            GLES30.glDeleteShader(vertexShader)
            throw failure
        }

        val program = GLES30.glCreateProgram()
        if (program == 0) {
            GLES30.glDeleteShader(vertexShader)
            GLES30.glDeleteShader(fragmentShader)
            throw ShaderLinkException(label, "glCreateProgram returned 0", vertexSource, fragmentSource)
        }

        GLES30.glAttachShader(program, vertexShader)
        GLES30.glAttachShader(program, fragmentShader)
        for (binding in attributeBindings) {
            GLES30.glBindAttribLocation(program, binding.value, binding.key)
        }
        GLES30.glLinkProgram(program)

        // Shaders are always deleted, on both paths: once linked, the program owns its executable and
        // keeping the shader objects alive only leaks them.
        GLES30.glDeleteShader(vertexShader)
        GLES30.glDeleteShader(fragmentShader)

        val status = IntArray(1)
        GLES30.glGetProgramiv(program, GLES30.GL_LINK_STATUS, status, 0)
        if (status[0] != GLES30.GL_TRUE) {
            val infoLog = GLES30.glGetProgramInfoLog(program)
            GLES30.glDeleteProgram(program)
            throw ShaderLinkException(label, infoLog, vertexSource, fragmentSource)
        }
        return program
    }

    private fun compileShader(type: Int, source: String, stage: String): Int {
        val shader = GLES30.glCreateShader(type)
        if (shader == 0) {
            throw ShaderCompileException(
                label,
                stage,
                "glCreateShader returned 0; the GL context is probably lost",
                source
            )
        }
        GLES30.glShaderSource(shader, source)
        GLES30.glCompileShader(shader)
        val status = IntArray(1)
        GLES30.glGetShaderiv(shader, GLES30.GL_COMPILE_STATUS, status, 0)
        if (status[0] != GLES30.GL_TRUE) {
            val infoLog = GLES30.glGetShaderInfoLog(shader)
            GLES30.glDeleteShader(shader)
            throw ShaderCompileException(label, stage, infoLog, source)
        }
        return shader
    }
}

/** Base type for every shader build failure, so a caller can catch one thing and report it. */
sealed class GlProgramException(message: String) : RuntimeException(message) {

    protected companion object {
        /**
         * Prefixes each source line with its number.
         *
         * GLSL info logs are formatted `0:12(3): error: ...`, where 12 is a line of the *source string
         * passed to glShaderSource*. Without the numbered listing you have to count lines by hand,
         * and an off-by-one (a leading blank line, a `#version` on its own line) sends you to the
         * wrong place. The listing is what makes the log actionable.
         */
        fun numberedSource(source: String): String {
            val lines = source.split('\n')
            val builder = StringBuilder()
            for (index in lines.indices) {
                builder.append((index + 1).toString().padStart(4)).append(" | ")
                builder.append(lines[index]).append('\n')
            }
            return builder.toString()
        }
    }
}

/**
 * A vertex or fragment stage failed to compile.
 *
 * [infoLog] is the driver's text verbatim - it is the whole point of this exception.
 */
class ShaderCompileException(
    val programLabel: String,
    val stage: String,
    val infoLog: String,
    val source: String
) : GlProgramException(
    buildString {
        append("Shader compile failed for program '").append(programLabel).append("' (")
        append(stage).append(" stage)\n")
        append("--- driver info log ---\n").append(infoLog.trim()).append('\n')
        append("--- source ---\n").append(numberedSource(source))
    }
)

/** A program failed to link, usually because a varying or a uniform type disagrees across stages. */
class ShaderLinkException(
    val programLabel: String,
    val infoLog: String,
    val vertexSource: String,
    val fragmentSource: String
) : GlProgramException(
    buildString {
        append("Program link failed for '").append(programLabel).append("'\n")
        append("--- driver info log ---\n").append(infoLog.trim()).append('\n')
        append("--- vertex source ---\n").append(numberedSource(vertexSource))
        append("--- fragment source ---\n").append(numberedSource(fragmentSource))
    }
)
