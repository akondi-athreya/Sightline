package app.sightline.feature_develop.gl

import android.opengl.GLES30
import app.sightline.edit.recipe.EditRecipe
import app.sightline.edit.recipe.LookRecipe
import app.sightline.feature_develop.PreviewPipeline
import app.sightline.render.graph.UniformValue
import app.sightline.render.graph.StandardPasses
import app.sightline.render.graph.PassResource
import app.sightline.render.graph.GlShaderPass
import app.sightline.render.graph.ShaderPass
import app.sightline.render.graph.GlProgram
import app.sightline.render.graph.PassDescription
import app.sightline.render.graph.StandardPipeline
import app.sightline.trace.Trace
import java.nio.Buffer
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

/*
 * ==================================================================================================
 * THE MISSING KEYSTONE: who builds the programs
 * ==================================================================================================
 *
 * `RenderHost` owns the EGL context, the targets and the draw loop, but it cannot compile a shader:
 * it takes a [ShaderPassFactory] and calls it once per context generation. Until this file existed,
 * nothing in the project implemented that interface, so `GlSurfaceHost` - which requires one - had
 * never been constructed outside a test, and the editor had never rendered a pixel. Every slider was
 * wired to a recipe that was mapped to uniforms that were written to programs that were never built.
 *
 * This factory is deliberately the *dumbest* possible implementation of that interface, and each
 * piece of dumbness is load-bearing:
 *
 *  1. It builds nothing at construction. All GL work happens inside [createPasses], which `RenderHost`
 *     calls on the render thread with the context current. See the no-caching rule below.
 *  2. It takes shader sources as a `(name) -> String` function rather than a `Context`. That is what
 *     lets [plan] and [validate] - the two thirds of this class that matter most - run in a JVM unit
 *     test with no device, no context and no assets, so a broken pass plan fails CI instead of
 *     producing a black rectangle on someone's phone.
 *  3. It sets nothing but sampler bindings on a pass. The reason is the uniform contract, below.
 *
 * ==================================================================================================
 * THE UNIFORM CONTRACT - why a pass may set only its samplers
 * ==================================================================================================
 *
 * A pass may be built with **only** its sampler bindings: `uInput` on every pass, and `uLut` /
 * `uCurve` / `uOverlay` on the one pass that samples them. Every other uniform - every amount,
 * strength, threshold, radius and size - belongs to `RecipeUniforms`, which writes it when the recipe
 * changes.
 *
 * This is not a style rule, it is the difference between a slider that works and a slider that does
 * nothing. `GlShaderPass.render` re-applies its whole uniform map on *every* draw, after
 * `RecipeUniforms` has set the recipe's values on the program. A pass built with `uContrast = 1.0`
 * would therefore overwrite the user's contrast sixty times a second, and the picture would never
 * change - with no error, no log line and no exception, because the uniform name is spelled
 * correctly and the value is legal. It looks exactly like a broken slider.
 *
 * `RenderHost.validateFactoryContract` refuses to start with such a pass and names it. This file makes
 * the same rule checkable without a GPU ([validate]) so the failure is caught in CI, and it satisfies
 * the rule by construction: [plan] builds each pass's uniform map by *filtering* the pipeline's
 * declared uniforms down to the [UniformValue.Sampler2D] entries, so a non-sampler cannot reach a
 * pass even if one is added to `StandardPipeline` later.
 *
 * ==================================================================================================
 * NO CACHING, ACROSS CALLS OR ACROSS CONTEXTS
 * ==================================================================================================
 *
 * [createPasses] builds its programs inline and caches nothing on this object - not the compiled
 * programs, not the shader source strings, not the placeholder textures. Two independent reasons:
 *
 *  - A GL object belongs to the context that created it and dies with it. `GLSurfaceView` destroys
 *    the context on every pause (`preserveEGLContextOnPause` is off, see `GlSurfaceHost`), and the
 *    next context recycles the same integer names. A cached `GlProgram` would hold an id that now
 *    names somebody else's object; drawing it is undefined and deleting it is destructive. Holding
 *    the *strings* across generations would be harmless but would encourage holding the objects.
 *  - `RenderHost` calls this once per context generation and treats the returned list as dead the
 *    moment the context goes. Anything cached here would have to be invalidated by a callback this
 *    class does not receive, and an invalidation that can be forgotten is a black preview.
 *
 * The placeholder textures are the one exception that proves the rule: they are created lazily on the
 * render thread at the first [PassResource.bind], inside the generation that owns them, and dropped
 * by [PassResource.release]. They never outlive their context either.
 *
 * ==================================================================================================
 * THE SHADER NAME CONVENTION
 * ==================================================================================================
 *
 * One fragment shader per pass, named `<passName>.frag`, plus one shared vertex shader
 * ([VERTEX_SHADER]). All seventeen passes are the same full-screen triangle strip and differ only in
 * the fragment stage, so the vertex shader is loaded once and linked into every program. The fragment
 * shaders are the only files that carry per-pass logic.
 */

/**
 * One pass, as pure data: the shaders it is built from and the uniform bindings it is created with.
 *
 * This is the unit [StandardPassFactory.validate] reasons about and the unit the tests assert against,
 * and it exists so that "the pass plan is wrong" is a JVM test failure rather than a black frame. It
 * carries [uniforms] rather than only the sampler map because the contract is about *everything* a
 * pass is built with: a spec that pins `uContrast` has to be representable before it can be rejected.
 *
 * [uniforms] holds the pass's complete initial uniform map - in the healthy case, sampler bindings
 * only. [samplers] is the same data as `name -> texture unit`, which is the form the GL side and the
 * tests actually use.
 */
data class PassSpec(
    /** The pass's identity: its name in `StandardPipeline.ORDER` and its file stem. */
    val passName: String,

    /** The shared full-screen vertex shader's source name. */
    val vertexShader: String,

    /** This pass's fragment shader source name. */
    val fragmentShader: String,

    /** The uniforms the pass is *built* with. Sampler bindings only - see the class KDoc. */
    val uniforms: Map<String, UniformValue> = emptyMap()
) {

    init {
        if (passName.isBlank()) {
            throw IllegalArgumentException("A pass spec needs a non-blank pass name")
        }
        if (vertexShader.isBlank()) {
            throw IllegalArgumentException("Pass '$passName' needs a vertex shader source name")
        }
        if (fragmentShader.isBlank()) {
            throw IllegalArgumentException("Pass '$passName' needs a fragment shader source name")
        }
    }

    /** The sampler bindings of this pass, as `uniform name -> texture unit`, in declaration order. */
    val samplers: Map<String, Int>
        get() {
            val result = LinkedHashMap<String, Int>(uniforms.size)
            for ((name, value) in uniforms) {
                if (value is UniformValue.Sampler2D) {
                    result[name] = value.textureUnit
                }
            }
            return result
        }

    /** The texture unit [name] is bound to, or null when this pass does not bind it as a sampler. */
    fun samplerUnit(name: String): Int? = (uniforms[name] as? UniformValue.Sampler2D)?.textureUnit

    /** The non-sampler uniforms in this spec. Empty is the only healthy value. */
    fun nonSamplerUniforms(): List<String> =
        uniforms.entries.filter { it.value !is UniformValue.Sampler2D }.map { it.key }
}

/**
 * Builds every pass of the standard pipeline, in `StandardPipeline.ORDER`, from shader sources.
 *
 * See the file header for the uniform contract, the no-caching rule and the shader name convention.
 *
 * @param shaderSource supplies a shader's source text by name (`"lut.frag"`, `"fullscreen.vert"`). A
 *   function rather than a `Context` so this class has no Android dependency and so the whole plan can
 *   be validated in a unit test. The real caller reads `assets/shaders/<name>`; a test passes a map.
 *   It must return the source verbatim - [GlProgram] throws with the numbered listing on a compile
 *   failure, and that listing is only useful if the text is the file's actual text.
 */
class StandardPassFactory(
    private val shaderSource: (name: String) -> String
) : ShaderPassFactory {

    // ------------------------------------------------------------------------------ the pure plan --

    /**
     * The pipeline as pure data: one [PassSpec] per pass, in `StandardPipeline.ORDER`.
     *
     * Pure - no GL call, no I/O, no `Context` - which is the point: CI can assert the pass order, the
     * sampler bindings and the absence of pinned uniforms on a machine with no GPU.
     *
     * The uniforms are derived from [StandardPipeline.ordered] and then filtered to samplers, rather
     * than written out by hand here. Deriving means the texture units cannot drift between the
     * pipeline's declared descriptions and the passes that are actually built, and filtering means a
     * non-sampler value can never be baked into a pass - which is exactly the bug the contract exists
     * to prevent.
     */
    fun plan(): List<PassSpec> {
        val neutral = StandardPipeline.ordered(
            curveTextureUnit = CURVE_TEXTURE_UNIT,
            overlayTextureUnit = OVERLAY_TEXTURE_UNIT,
            lutTextureUnit = LUT_TEXTURE_UNIT,
            lutSize = LUT_LATTICE_SIZE
        )
        val described = neutral.map { it.name }
        if (described != StandardPipeline.ORDER) {
            // A plan that does not cover ORDER is a pass the preview silently does not run, so this is
            // a refusal rather than a warning.
            throw IllegalStateException(
                "StandardPipeline.ordered() describes $described but ORDER is " +
                    "${StandardPipeline.ORDER}; the pass plan would not match the pipeline"
            )
        }
        return neutral.map { description ->
            PassSpec(
                passName = description.name,
                vertexShader = VERTEX_SHADER,
                fragmentShader = fragmentShaderName(description.name),
                uniforms = samplersOf(description)
            )
        }
    }

    /**
     * Every way [plan] breaks the uniform contract, as human-readable lines. Empty means valid.
     *
     * Four rules, all of them silent at runtime and all of them fatal to the preview:
     *
     *  1. A pass may bind only a sampler in [ALLOWED_SAMPLERS]. Any other sampler name is a uniform the
     *     shader does not declare (or one bound to the wrong unit), and `glGetUniformLocation` returns
     *     -1 for it - a no-op the driver never reports.
     *  2. A pass may carry **no** non-sampler uniform at all. This is the contract: `GlShaderPass`
     *     re-applies its map every frame, so a pinned value wins over `RecipeUniforms` forever.
     *  3. Every pass must bind `uInput` on unit 0. Without it the fragment shader samples whatever
     *     texture happens to be bound to unit 0, which after the previous pass is a plausible-looking
     *     wrong image rather than an obvious black one.
     *  4. A pass may bind only the resource its own shader samples - the LUT pass `uLut`, the curve
     *     pass `uCurve`, the overlay pass `uOverlay`. A second pass binding `uLut` would sample an
     *     atlas it never asked for and shadow the pass that owns it.
     *
     * @return one line per violation, naming the pass and the uniform. Never null, never a throw: the
     *   caller decides whether a violation is a crash (the factory, at context creation) or a test
     *   failure (CI).
     */
    fun validate(plan: List<PassSpec>): List<String> {
        val violations = ArrayList<String>()
        val seenPassNames = HashSet<String>(plan.size)
        for (spec in plan) {
            if (!seenPassNames.add(spec.passName)) {
                violations.add("Pass '${spec.passName}' appears more than once in the plan")
            }
            for (name in spec.nonSamplerUniforms()) {
                val value = spec.uniforms[name]
                violations.add(
                    "Pass '${spec.passName}' declares non-sampler uniform '$name' = $value. A pass " +
                        "may be built with its sampler bindings only ($ALLOWED_SAMPLERS); every other " +
                        "uniform is written by RecipeUniforms when the recipe changes, and a value " +
                        "baked into the pass is re-applied on every frame, which pins that control " +
                        "and makes the slider look broken."
                )
            }
            for ((name, unit) in spec.samplers) {
                if (name !in ALLOWED_SAMPLERS) {
                    violations.add(
                        "Pass '${spec.passName}' binds sampler '$name', which is not one of " +
                            "$ALLOWED_SAMPLERS. An unknown sampler name is a uniform the shader does " +
                            "not declare, so the binding silently does nothing."
                    )
                    continue
                }
                if (name == StandardPipeline.UniformNames.INPUT) {
                    if (unit != ShaderPass.INPUT_TEXTURE_UNIT) {
                        violations.add(
                            "Pass '${spec.passName}' binds '${StandardPipeline.UniformNames.INPUT}' " +
                                "to unit $unit, but the graph binds every pass's input to unit " +
                                "${ShaderPass.INPUT_TEXTURE_UNIT}"
                        )
                    }
                    continue
                }
                if (unit <= ShaderPass.INPUT_TEXTURE_UNIT) {
                    violations.add(
                        "Pass '${spec.passName}' binds '$name' to unit $unit; unit " +
                            "${ShaderPass.INPUT_TEXTURE_UNIT} is the pass input, so a resource must " +
                            "use a higher unit"
                    )
                }
                val owner = RESOURCE_OWNER[name]
                if (owner != spec.passName) {
                    violations.add(
                        "Pass '${spec.passName}' binds '$name', which belongs to pass '$owner'. A " +
                            "pass may bind only the resource its own fragment shader samples."
                    )
                }
            }
            if (spec.samplerUnit(StandardPipeline.UniformNames.INPUT) == null) {
                violations.add(
                    "Pass '${spec.passName}' does not bind '${StandardPipeline.UniformNames.INPUT}'. " +
                        "Every pass must sample the graph's input on unit " +
                        "${ShaderPass.INPUT_TEXTURE_UNIT}."
                )
            }
        }
        return violations
    }

    /**
     * The shaders [plan] needs that [shaderSource] cannot supply, one line each. Empty means complete.
     *
     * A missing shader is the one failure a plan cannot see: the pass would either be built from a
     * blank source (which [GlProgram] rejects) or, worse, be dropped from the pipeline by a caller
     * that decides to skip what it cannot load - and a dropped pass in the middle of a seventeen-pass
     * chain is a preview that renders without that effect and never says so. So the factory reports
     * the gap and refuses to build, and this method is what makes that checkable in CI.
     *
     * A loader that throws is recorded as missing *with the exception's class*, because "the asset is
     * absent" and "the loader threw" are different bugs and a bare `false` would hide which one.
     */
    fun missingShaders(plan: List<PassSpec> = plan()): List<String> {
        val missing = ArrayList<String>()
        val reported = HashSet<String>()
        for (spec in plan) {
            for (shader in listOf(spec.vertexShader, spec.fragmentShader)) {
                if (!reported.add(shader)) {
                    continue
                }
                val reason = unavailableReason(shader)
                if (reason != null) {
                    missing.add(
                        "shader '$shader' (needed by pass '${spec.passName}') is unavailable: $reason"
                    )
                }
            }
        }
        return missing
    }

    // ---------------------------------------------------------------------- the recipe contract --

    /**
     * Every uniform `RecipeUniforms` writes for [recipe] that the pass's own fragment shader does not
     * declare, as human-readable lines. Empty means the whole recipe reaches the GPU.
     *
     * ## Why this check exists, and why it is the one that was missing
     *
     * [validate] checks what a pass is *built* with (samplers only), and `PassPlanTest` checks that
     * those samplers are declared by the shader that binds them. Neither says anything about the
     * **recipe** uniforms - `uExposureStops`, `uContrast`, `uBands[3]`, `uStrength` - which are written
     * by `RecipeUniforms` at draw time, long after the plan is validated. If one of those names is
     * spelled differently in Kotlin than in GLSL, `glGetUniformLocation` returns -1, `setUniform`
     * silently does nothing, and the slider that drives it moves while the picture does not. That is
     * the exact symptom this screen was reported for, and until now nothing in the project could see
     * it: not the compiler (two languages, no shared symbol), not the linker (an undeclared name is
     * not an error), not the driver (it answers -1 and says nothing).
     *
     * ## Why the names come from the mapper and not from a list here
     *
     * A hand-written list would be the fourth copy of the same names and the first to go stale. The
     * names are taken from `RecipeUniforms.uniformsFor` - the function that actually writes them - so
     * a rename there is a failure here on the next test run rather than a dead control on the next
     * build.
     *
     * [recipe] defaults to a probe that touches every block: a look is selected (which is the only
     * way `uLutSize`, `uDomainMin` and `uDomainMax` are emitted) and every other block is at its
     * default, which still emits all of its uniforms because the mapper is unconditional.
     *
     * @return one line per missing declaration, naming the pass, the uniform and the shader file.
     */
    fun undeclaredUniforms(recipe: EditRecipe = PROBE_RECIPE): List<String> {
        val violations = ArrayList<String>()
        val shaderFileByPass = HashMap<String, String>()
        for (spec in plan()) {
            shaderFileByPass[spec.passName] = spec.fragmentShader
        }
        // One read per shader, cached: `missingShaders` and the compile loop read the same sources,
        // and an asset read is not free on a device.
        val sourceByShader = HashMap<String, String>()
        for (passUniforms in RecipeUniforms.uniformsFor(recipe, 1f)) {
            val shader = shaderFileByPass[passUniforms.passName]
            if (shader == null) {
                violations.add(
                    "RecipeUniforms writes uniforms for pass '${passUniforms.passName}', which the " +
                        "plan does not build; those uniforms go nowhere"
                )
                continue
            }
            val source = sourceByShader[shader] ?: readOrReport(shader, violations).also {
                sourceByShader[shader] = it
            }
            val declared = declaredUniformNames(source)
            for (name in passUniforms.values.keys) {
                val stem = name.substringBefore('[')
                if (!declared.contains(stem)) {
                    violations.add(
                        "Pass '${passUniforms.passName}' is given '$name', but $shader does not " +
                            "declare 'uniform ... $stem'; glGetUniformLocation returns -1 for it and " +
                            "the control that sets it silently does nothing"
                    )
                }
            }
        }
        return violations
    }

    /**
     * [shader]'s source, or an empty string with the failure recorded in [violations].
     *
     * A loader that throws is reported as a violation rather than propagated: this check runs inside
     * `createPasses`, and a diagnostic that can crash the preview would be worse than the bug it is
     * looking for.
     */
    private fun readOrReport(shader: String, violations: MutableList<String>): String = try {
        shaderSource(shader)
    } catch (failure: RuntimeException) {
        violations.add(
            "shader '$shader' could not be read to check its uniforms: " +
                failure.javaClass.name + ": " + failure.message
        )
        ""
    }

    // ------------------------------------------------------------------------------------ GL side --

    /**
     * Compiles every pass's program and returns the passes in pipeline order.
     *
     * Called by `RenderHost` once per context generation, on the render thread with the context
     * current, and it does all of its GL work inline: see the file header for why nothing may be
     * cached here.
     *
     * The plan is validated and its shader sources checked *before* the first `glCreateShader`, so a
     * contract violation or a missing asset is reported as itself rather than as a shader compile
     * error in a file nobody edited.
     */
    override fun createPasses(): List<ShaderPass> {
        val specs = plan()

        val violations = validate(specs)
        if (violations.isNotEmpty()) {
            Trace.warn(
                PreviewPipeline.TRACE_AREA,
                "gl.pass_plan.invalid",
                violations.joinToString(" | ")
            )
            throw IllegalStateException(
                "The pass plan violates the uniform contract:\n  " + violations.joinToString("\n  ")
            )
        }
        val missing = missingShaders(specs)
        if (missing.isNotEmpty()) {
            Trace.warn(
                PreviewPipeline.TRACE_AREA,
                "gl.shaders.missing",
                missing.joinToString(" | ")
            )
            throw IllegalStateException(
                "The pass plan is missing shader sources, which would render as a black frame:\n  " +
                    missing.joinToString("\n  ")
            )
        }
        // The recipe contract, checked against the sources that are actually in the APK. A violation
        // here is a control that moves and changes nothing, so it is reported once, loudly, before
        // the first program is compiled - and the passes are still built, because a preview that
        // renders every effect except the broken one is better than no preview at all.
        val undeclared = undeclaredUniforms()
        if (undeclared.isNotEmpty()) {
            Trace.warn(
                PreviewPipeline.TRACE_AREA,
                "gl.recipe_uniforms.undeclared",
                undeclared.joinToString(" | ")
            )
        }

        // One load of the shared vertex shader, linked into all seventeen programs: every pass is the
        // same full-screen quad and differs only in the fragment stage.
        val vertex = shaderSource(VERTEX_SHADER)
        val passes = ArrayList<ShaderPass>(specs.size)
        for (spec in specs) {
            val program = GlProgram(
                spec.passName,
                vertex,
                shaderSource(spec.fragmentShader),
                ATTRIBUTE_BINDINGS
            )
            passes.add(
                GlShaderPass(
                    PassDescription(spec.passName, true, spec.uniforms),
                    program,
                    resourcesFor(spec)
                )
            )
        }
        // The decisive fact for "the picture does not change": if this line is absent from a session
        // report, no program was ever compiled and no pixel could have been drawn.
        Trace.info(
            PreviewPipeline.TRACE_AREA,
            "gl.passes.built",
            passes.size.toString() + " passes, shaders=" + specs.size +
                ", undeclared_recipe_uniforms=" + undeclared.size
        )
        return passes
    }

    /**
     * The [PassResource]s this pass needs bound before it draws.
     *
     * Only three passes own a texture beyond the graph's input, and today no caller installs a real
     * curve ramp, overlay artwork or LUT atlas - the recipe is the only thing wired end to end. The
     * placeholder resources below are the *identity* version of each of those textures, which is what
     * makes the three passes well-defined (a sampler bound to no texture is undefined behaviour, and
     * `lut.frag` fetches from `uLut` unconditionally) and neutral (an identity ramp, a transparent
     * overlay and an identity LUT all render their input unchanged).
     *
     * This is a stated gap rather than a hidden one: with a placeholder atlas, applying a look renders
     * as no look. Wiring a real [LutAtlas] is the job of whoever owns look loading; it swaps the
     * resource here, and nothing else about this file changes.
     */
    private fun resourcesFor(spec: PassSpec): List<PassResource> {
        val resources = ArrayList<PassResource>(1)
        for ((name, unit) in spec.samplers) {
            when (name) {
                StandardPipeline.UniformNames.INPUT -> Unit // Bound by the graph, per frame.
                StandardPipeline.UniformNames.CURVE -> resources.add(identityCurveRamp(unit))
                StandardPipeline.UniformNames.OVERLAY -> resources.add(transparentOverlay(unit))
                StandardPasses.UniformNames.LUT -> resources.add(identityLutAtlas(unit))
                else -> throw IllegalStateException(
                    "Pass '${spec.passName}' binds '$name', which no resource here can satisfy. " +
                        "validate() should have rejected this plan."
                )
            }
        }
        return resources
    }

    /** Why [shader] cannot be loaded, or null when it can. Never swallows a failure silently. */
    private fun unavailableReason(shader: String): String? {
        val source = try {
            shaderSource(shader)
        } catch (failure: RuntimeException) {
            // Not swallowed: the class name goes into the report, because "the asset is absent" and
            // "the loader threw an IOException" are different bugs with the same symptom.
            return "the loader threw ${failure.javaClass.name}: ${failure.message}"
        }
        if (source.isBlank()) {
            return "the loader returned a blank source"
        }
        return null
    }

    /** The pass's uniform map, filtered to sampler bindings. See the file header on the contract. */
    private fun samplersOf(description: PassDescription): Map<String, UniformValue> {
        val samplers = LinkedHashMap<String, UniformValue>()
        for ((name, value) in description.uniforms) {
            if (value is UniformValue.Sampler2D) {
                samplers[name] = value
            }
        }
        return samplers
    }

    companion object {

        /**
         * The shared vertex shader.
         *
         * Not stated in the files this milestone was handed, so it is named here as a convention: the
         * loader must be able to supply it, and [missingShaders] reports it if not. It is the source
         * that feeds `in vec2 vTexCoord` to every fragment shader in the library and takes the same
         * single `aPosition` attribute `RenderHost`'s present pass uses.
         */
        const val VERTEX_SHADER: String = "fullscreen.vert"

        /**
         * The only uniforms a pass may be built with.
         *
         * All four are sampler bindings: a texture unit is a property of the pass's resource, not of
         * the recipe, which is why they are the exception to "the recipe owns the uniforms". This set
         * must stay equal to `RenderHost.STRUCTURAL_UNIFORMS` - the host enforces the same contract at
         * context creation and its copy is private to that file, so the two are kept in step by the
         * test that asserts this plan validates cleanly.
         */
        val ALLOWED_SAMPLERS: Set<String> = setOf(
            StandardPipeline.UniformNames.INPUT,
            StandardPasses.UniformNames.LUT,
            StandardPipeline.UniformNames.CURVE,
            StandardPipeline.UniformNames.OVERLAY
        )

        /**
         * Which pass owns each resource sampler.
         *
         * One owner each: a texture is a live object with a lifecycle, and a second pass binding it
         * would sample an atlas its shader was never written for and shadow the pass that owns it.
         */
        val RESOURCE_OWNER: Map<String, String> = mapOf(
            StandardPipeline.UniformNames.CURVE to StandardPipeline.NAME_CURVES,
            StandardPipeline.UniformNames.OVERLAY to StandardPipeline.NAME_OVERLAY,
            StandardPasses.UniformNames.LUT to StandardPipeline.NAME_LUT
        )

        /** Texture unit for the curve ramp. Unit 0 is the pass input, so resources start at 1. */
        const val CURVE_TEXTURE_UNIT: Int = 1

        /** Texture unit for the overlay artwork. A different pass, so unit 1 is free. */
        const val OVERLAY_TEXTURE_UNIT: Int = 1

        /** Texture unit for the LUT atlas. A different pass, so unit 1 is free. */
        const val LUT_TEXTURE_UNIT: Int = 1

        /**
         * Lattice size of the placeholder LUT atlas.
         *
         * Must equal `RecipeUniforms.LUT_LATTICE_SIZE`, which is what the recipe writes to `uLutSize`
         * when a look is applied. The two are constants in different modules (the render module
         * cannot see `RecipeUniforms`), so they are stated here with this note rather than imported -
         * a mismatch would make `lut.frag` index past the atlas.
         */
        const val LUT_LATTICE_SIZE: Int = 33

        /** The one vertex attribute every pass program binds: the quad's clip-space position. */
        const val ATTRIBUTE_POSITION: String = "aPosition"

        /** Attribute bindings shared by every pass program. Same single attribute as the present pass. */
        val ATTRIBUTE_BINDINGS: Map<String, Int> = mapOf(ATTRIBUTE_POSITION to 0)

        /** Fragment shader source name for [passName]: one `.frag` per pass, named after the pass. */
        fun fragmentShaderName(passName: String): String = "$passName.frag"

        /**
         * The recipe [undeclaredUniforms] probes with when the caller does not supply one.
         *
         * A look is selected because `uLutSize`, `uDomainMin` and `uDomainMax` are emitted only when
         * the LUT pass actually runs, and those three are exactly the names most likely to drift:
         * they live in `StandardPasses.UniformNames` and are read by `lut.frag`, which no other check
         * covers. Everything else is at its default and still emits its uniforms, because the mapper
         * writes every pass's map unconditionally.
         */
        val PROBE_RECIPE: EditRecipe = EditRecipe(look = LookRecipe(id = "probe", strength = 1f))

        /**
         * Every uniform name [source] declares, by stem (an array's `uBands` rather than `uBands[3]`).
         *
         * A regex over the declaration rather than a token search: `uniform float uAmount;` must
         * count, and the word `uAmount` appearing in a comment must not. Precision qualifiers are
         * allowed for because GLSL ES 3.00 permits `uniform lowp float x;` in a fragment shader and a
         * shader that uses one is not a bug.
         */
        fun declaredUniformNames(source: String): Set<String> {
            val names = HashSet<String>()
            val pattern = Regex("uniform\\s+(?:(?:lowp|mediump|highp)\\s+)?[A-Za-z_][A-Za-z0-9_]*\\s+([A-Za-z_][A-Za-z0-9_]*)")
            for (match in pattern.findAll(source)) {
                names.add(match.groupValues[1])
            }
            return names
        }

        // -------------------------------------------------------------------------- placeholders --

        /** A 256 x 1 identity tone curve: `x/255` in every channel, so the pass is a pass-through. */
        fun identityCurveRamp(textureUnit: Int): PassResource =
            GeneratedTexture(
                label = "identity curve ramp",
                textureUnit = textureUnit,
                width = CURVE_RAMP_WIDTH,
                height = 1,
                internalFormat = GLES30.GL_RGBA8,
                format = GLES30.GL_RGBA,
                type = GLES30.GL_UNSIGNED_BYTE,
                pixels = identityCurvePixels()
            )

        /** A 1 x 1 fully transparent overlay: the shader's `mix` by alpha then leaves the input. */
        fun transparentOverlay(textureUnit: Int): PassResource =
            GeneratedTexture(
                label = "transparent overlay",
                textureUnit = textureUnit,
                width = 1,
                height = 1,
                internalFormat = GLES30.GL_RGBA8,
                format = GLES30.GL_RGBA,
                type = GLES30.GL_UNSIGNED_BYTE,
                pixels = transparentPixels()
            )

        /**
         * An identity LUT atlas at [LUT_LATTICE_SIZE]: node `(r, g, b)` holds `(r, g, b)` normalised.
         *
         * Same layout `lut.frag` and `LutAtlas` document - tile `b` at columns `b * N .. b * N + N - 1`,
         * `x` the red index, `y` the green index, `RGBA32F` with NEAREST because `texelFetch` does not
         * filter. An identity atlas renders as no look, which is the neutral value of the pass.
         */
        fun identityLutAtlas(textureUnit: Int): PassResource =
            GeneratedTexture(
                label = "identity LUT atlas",
                textureUnit = textureUnit,
                width = LUT_LATTICE_SIZE * LUT_LATTICE_SIZE,
                height = LUT_LATTICE_SIZE,
                internalFormat = GLES30.GL_RGBA32F,
                format = GLES30.GL_RGBA,
                type = GLES30.GL_FLOAT,
                pixels = identityLutPixels()
            )

        /** Width of the identity curve ramp, in texels. One texel per 8-bit code. */
        const val CURVE_RAMP_WIDTH: Int = 256

        private fun identityCurvePixels(): Buffer {
            val bytes = ByteArray(CURVE_RAMP_WIDTH * BYTES_PER_RGBA8_TEXEL)
            for (x in 0 until CURVE_RAMP_WIDTH) {
                val value = x.toByte()
                val offset = x * BYTES_PER_RGBA8_TEXEL
                bytes[offset] = value
                bytes[offset + 1] = value
                bytes[offset + 2] = value
                bytes[offset + 3] = 255.toByte()
            }
            return ByteBuffer.allocateDirect(bytes.size).order(ByteOrder.nativeOrder()).put(bytes).also {
                it.position(0)
            }
        }

        private fun transparentPixels(): Buffer {
            val bytes = ByteArray(BYTES_PER_RGBA8_TEXEL)
            return ByteBuffer.allocateDirect(bytes.size).order(ByteOrder.nativeOrder()).put(bytes).also {
                it.position(0)
            }
        }

        private fun identityLutPixels(): Buffer {
            val size = LUT_LATTICE_SIZE
            val width = size * size
            val texels = width * size
            val floats = FloatArray(texels * FLOATS_PER_RGBA32F_TEXEL)
            val lastNode = (size - 1).toFloat()
            for (b in 0 until size) {
                for (g in 0 until size) {
                    for (r in 0 until size) {
                        val x = b * size + r
                        val offset = (g * width + x) * FLOATS_PER_RGBA32F_TEXEL
                        floats[offset] = r / lastNode
                        floats[offset + 1] = g / lastNode
                        floats[offset + 2] = b / lastNode
                        floats[offset + 3] = 1f
                    }
                }
            }
            val buffer: FloatBuffer = ByteBuffer
                .allocateDirect(floats.size * BYTES_PER_FLOAT)
                .order(ByteOrder.nativeOrder())
                .asFloatBuffer()
            buffer.put(floats)
            buffer.position(0)
            return buffer
        }

        private const val BYTES_PER_RGBA8_TEXEL: Int = 4
        private const val FLOATS_PER_RGBA32F_TEXEL: Int = 4
        private const val BYTES_PER_FLOAT: Int = 4
    }
}

/**
 * A texture generated from CPU data, uploaded lazily on the first bind.
 *
 * Lazy because [StandardPassFactory.createPasses] is called on the render thread with the context
 * current, but nothing forces it to be called *only* there by a caller that gets the lifecycle wrong -
 * and the first [PassResource.bind] of the first frame is unambiguously inside the generation that
 * owns the texture. Uploading once, not per frame, is the same rule `LutAtlas` follows: a texture
 * upload in the draw path is the first-drag jank every review of this kind of engine mentions.
 *
 * [release] is idempotent and terminal: a released texture refuses to bind rather than uploading a
 * second copy against a context that may already have recycled its name.
 */
private class GeneratedTexture(
    private val label: String,
    private val textureUnit: Int,
    private val width: Int,
    private val height: Int,
    private val internalFormat: Int,
    private val format: Int,
    private val type: Int,
    private val pixels: Buffer
) : PassResource {

    private var textureId: Int = 0
    private var released: Boolean = false

    init {
        if (textureUnit <= ShaderPass.INPUT_TEXTURE_UNIT) {
            throw IllegalArgumentException(
                "The $label must use a texture unit above ${ShaderPass.INPUT_TEXTURE_UNIT} " +
                    "(unit 0 is the pass input), was $textureUnit"
            )
        }
    }

    override fun bind() {
        if (textureId == 0) {
            if (released) {
                throw IllegalStateException(
                    "bind() called on the $label after release(); its GL name now belongs to " +
                        "whoever the driver gave it to"
                )
            }
            upload()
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
        released = true
    }

    private fun upload() {
        val textures = IntArray(1)
        GLES30.glGenTextures(1, textures, 0)
        if (textures[0] == 0) {
            throw IllegalStateException(
                "glGenTextures returned 0 for the $label; the GL context is probably lost"
            )
        }
        textureId = textures[0]
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, textureId)
        pixels.position(0)
        GLES30.glTexImage2D(
            GLES30.GL_TEXTURE_2D,
            0,
            internalFormat,
            width,
            height,
            0,
            format,
            type,
            pixels
        )
        // A generated placeholder is read exactly and never tiled: NEAREST plus CLAMP_TO_EDGE is both
        // what the identity LUT needs (texelFetch) and what keeps a 1 x 1 overlay from repeating.
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_NEAREST)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_NEAREST)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
    }
}
