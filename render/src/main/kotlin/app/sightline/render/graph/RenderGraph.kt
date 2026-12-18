package app.sightline.render.graph

/*
 * The render graph: an ordered list of passes plus a ping-pong pair of offscreen targets.
 *
 * (A plain comment rather than KDoc: Kotlin cannot attach KDoc to a file, and this contract is about
 * the module as a whole. The class that implements it carries the same requirement in its own KDoc.)
 *
 * ## Thread and context requirement - read this first
 *
 * Every method that touches GL ([RenderGraph.create], [RenderGraph.render], [RenderGraph.release],
 * and everything on [RenderTarget], [GlProgram], [FullscreenQuad] and [LutAtlas]) must be called on the
 * **single thread that owns the EGL context**, with that context **current**. GL has no error for "you
 * called me with no context bound" - the call either does nothing or faults the driver, and the app
 * then dies somewhere unrelated. In practice this means: create the graph in
 * `GLSurfaceView.Renderer.onSurfaceCreated`, render in `onDrawFrame`, release in `onSurfaceDestroyed`,
 * and hand results to other threads only as finished bitmaps.
 *
 * Nothing here is thread-safe, and nothing pretends to be with locks: a lock around a GL call gives a
 * false sense of safety while the real constraint is the context, not the object.
 *
 * ## What the graph does
 *
 * ```
 * source texture
 *   -> pass 1 (exposure)  : read source, write target A
 *   -> pass 2 (contrast)  : read A,      write target B
 *   -> pass 3 (lut)       : read B,      write A
 * returns A
 * ```
 *
 * A pass cannot read the texture it writes - sampling the bound render target is undefined and on
 * tile-based mobile GPUs is usually a silent feedback loop - so two targets alternate and the result
 * is whichever target the last enabled pass wrote. Disabled passes are removed from the plan before
 * the alternation is computed, so skipping a pass in the middle cannot leave a stale target bound or
 * swap the roles of A and B (the bug this design exists to prevent: a half-black preview that only
 * appears when the user turns *one particular* slider off).
 *
 * ## Why the description model exists
 *
 * The pipeline's shape - which passes run, in what order, with what values - is pure data
 * ([RenderGraphDescription]). The GL execution is a thin loop over the plan that model produces. That
 * split is not decoration: it means the ordering, the skipping and the ping-pong assignment can be
 * unit-tested on a machine with no GPU at all, which is the only kind of test available before the app
 * runs on a phone. `RenderGraphDescriptionTest` asserts exactly those properties against
 * [PingPongPlan].
 *
 * ## Allocation
 *
 * Targets, programs, the quad and the LUT atlas are created once (in [RenderGraph.create]) and reused
 * every frame. [RenderGraph.render] allocates nothing at all in the steady state - the pass plan is
 * cached and rebuilt only when a pass is switched on or off - so a slider drag produces no garbage on
 * the render thread.
 *
 * ## Lifecycle
 *
 * ```
 * val graph = RenderGraph(passes, checkGlErrors = BuildConfig.DEBUG)
 * graph.create(width, height)          // GL thread, context current
 * val result = graph.render(source)    // once per frame
 * graph.release()                      // frees targets, quad and every pass's program
 * ```
 *
 * [release] is idempotent, and the graph owns its passes: their programs are deleted here, so a pass
 * must belong to exactly one graph.
 */

/**
 * One pass as pure data: its name, whether it runs, and the uniforms it applies.
 *
 * This is the unit of the description model. It can be built, compared, printed and asserted with no
 * GL context, which is what makes the pipeline's behaviour testable off-device.
 *
 * [uniforms] is a [Map] and its iteration order is the application order; build it with a
 * `linkedMapOf` or `mapOf` (which preserves insertion order for up to a handful of entries) when the
 * order matters, as it does for `uStrength`-style pairs.
 */
data class PassDescription(
    val name: String,
    val enabled: Boolean = true,
    val uniforms: Map<String, UniformValue> = emptyMap()
) {
    init {
        if (name.isBlank()) {
            throw IllegalArgumentException("A pass description needs a non-blank name")
        }
    }
}

/** Which buffer a step reads or writes. [SOURCE] is the caller's input texture; A and B are the pair. */
enum class TargetSlot {
    /** The target the caller passed to [RenderGraph.render]. Read-only; never a step's output. */
    SOURCE,

    /** First offscreen target of the ping-pong pair. */
    A,

    /** Second offscreen target of the ping-pong pair. */
    B
}

/**
 * One enabled pass, resolved against the ping-pong pair.
 *
 * [passIndex] addresses the *original* pass list, so [RenderGraph] can find the [ShaderPass] object that
 * matches this description even though disabled passes were dropped from [PingPongPlan.steps].
 */
data class PassStep(
    val passIndex: Int,
    val pass: PassDescription,
    val input: TargetSlot,
    val output: TargetSlot
) {
    init {
        if (output == TargetSlot.SOURCE) {
            throw IllegalArgumentException(
                "Pass '${pass.name}' cannot write the source target; a pass must render into A or B"
            )
        }
        if (input == output) {
            throw IllegalArgumentException(
                "Pass '${pass.name}' reads and writes the same slot ($output); " +
                    "sampling the bound render target is undefined"
            )
        }
    }
}

/**
 * The execution order the graph will follow, computed with no GL at all.
 *
 * [result] is [TargetSlot.SOURCE] exactly when [steps] is empty - the "nothing to do" case, where
 * [RenderGraph.render] must hand back the source it was given, unchanged and un-copied.
 */
data class PingPongPlan(
    val steps: List<PassStep>,
    val result: TargetSlot
) {

    /** True when no pass is enabled, i.e. the graph is a pass-through. */
    val isEmpty: Boolean
        get() = steps.isEmpty()

    /** Names of the enabled passes, in execution order. */
    val passNames: List<String>
        get() = steps.map { it.pass.name }

    /**
     * Feeds every uniform of every enabled pass to [sink], in pass order and in uniform order.
     *
     * This is the pure twin of what [GlShaderPass.render] does inside a pass, and the same iteration
     * helper is used by both, so a test recording into a sink observes the order the GPU observes.
     */
    fun forEachUniform(sink: UniformSink) {
        for (step in steps) {
            forEachUniformInOrder(step.pass.uniforms) { name, value ->
                sink.set(step.pass.name, name, value)
            }
        }
    }
}

/**
 * The whole pipeline as data: an ordered list of [PassDescription]s.
 *
 * [plan] derives the ping-pong assignment. The rule is simple and is the reason a disabled pass cannot
 * corrupt anything: the alternation is computed over the *enabled* passes only, starting from
 * [TargetSlot.SOURCE] and alternating A, B, A, B. A pass therefore always reads the target the
 * previous *enabled* pass wrote, whatever was switched off in between.
 */
data class RenderGraphDescription(
    val passes: List<PassDescription>
) {

    /** Enabled passes in declaration order. */
    val enabledPasses: List<PassDescription>
        get() = passes.filter { it.enabled }

    /**
     * Resolves the ordered passes against the two offscreen targets.
     *
     * Zero enabled passes yields an empty plan whose result is [TargetSlot.SOURCE] - the graph is a
     * pass-through, and [RenderGraph.render] returns the caller's target by identity rather than
     * copying it into A and back out (which would cost a full-frame blit per frame for nothing).
     */
    fun plan(): PingPongPlan {
        val steps = ArrayList<PassStep>(passes.size)
        var input = TargetSlot.SOURCE
        for (index in passes.indices) {
            val pass = passes[index]
            if (!pass.enabled) {
                continue
            }
            val output = if (input == TargetSlot.A) TargetSlot.B else TargetSlot.A
            steps.add(PassStep(index, pass, input, output))
            input = output
        }
        val result = if (steps.isEmpty()) TargetSlot.SOURCE else steps[steps.size - 1].output
        return PingPongPlan(steps, result)
    }

    /** A copy with one pass's enabled flag changed; unknown names are ignored. */
    fun withEnabled(passName: String, enabled: Boolean): RenderGraphDescription =
        RenderGraphDescription(
            passes.map { pass ->
                if (pass.name == passName) pass.copy(enabled = enabled) else pass
            }
        )
}

/**
 * Builders for the three passes this milestone ships, as pure data.
 *
 * They exist so the uniform contract between Kotlin and each `.frag` file is written down in one place,
 * in code the compiler and the tests can check, instead of being spelled out twice as string literals.
 * The names here must match the `uniform` declarations in `shaders/exposure.frag`,
 * `shaders/contrast.frag` and `shaders/lut.frag`; changing one without the other is the failure mode
 * [GlProgram.debugReport] is designed to surface (the uniform goes unresolved and the effect silently
 * does nothing).
 *
 * The GL side wraps each of these in a [GlShaderPass] with the compiled program and, for the LUT, a
 * [LutAtlas].
 */
object StandardPasses {

    /** Uniform names shared by every pass; the pass input is always on texture unit 0. */
    object UniformNames {
        const val INPUT: String = "uInput"
        const val EXPOSURE_STOPS: String = "uExposureStops"
        const val CONTRAST: String = "uContrast"
        const val LUT: String = "uLut"
        const val LUT_SIZE: String = "uLutSize"
        const val LUT_STRENGTH: String = "uStrength"
        const val DOMAIN_MIN: String = "uDomainMin"
        const val DOMAIN_MAX: String = "uDomainMax"
    }

    /**
     * Exposure in stops, applied in linear light.
     *
     * Zero stops is the identity, so the pass can stay enabled while the slider sits at 0 - one less
     * branch in the plan, and the ping-pong shape stays the same while the user drags.
     */
    fun exposure(exposureStops: Float, enabled: Boolean = true): PassDescription {
        val uniforms = linkedMapOf<String, UniformValue>()
        uniforms[UniformNames.INPUT] = UniformValue.Sampler2D(ShaderPass.INPUT_TEXTURE_UNIT)
        uniforms[UniformNames.EXPOSURE_STOPS] = UniformValue.Float1(exposureStops)
        return PassDescription(NAME_EXPOSURE, enabled, uniforms)
    }

    /** Contrast around a 0.5 pivot, applied in linear light. 1.0 is the identity. */
    fun contrast(contrast: Float, enabled: Boolean = true): PassDescription {
        val uniforms = linkedMapOf<String, UniformValue>()
        uniforms[UniformNames.INPUT] = UniformValue.Sampler2D(ShaderPass.INPUT_TEXTURE_UNIT)
        uniforms[UniformNames.CONTRAST] = UniformValue.Float1(contrast)
        return PassDescription(NAME_CONTRAST, enabled, uniforms)
    }

    /**
     * A 3D LUT sampled from a 2D atlas with tetrahedral interpolation.
     *
     * [strength] mixes between the untouched input (0) and the full look (1); it is a mix rather than
     * a scale of the LUT's effect because a look is not linear in its own parameters - a "50% N1600"
     * has to be 50% of the way from the original colour to the looked colour, which is exactly what
     * `mix` computes.
     */
    fun lut(
        size: Int,
        strength: Float,
        textureUnit: Int,
        domainMin: UniformValue.Float3 = UniformValue.Float3(0f, 0f, 0f),
        domainMax: UniformValue.Float3 = UniformValue.Float3(1f, 1f, 1f),
        enabled: Boolean = true
    ): PassDescription {
        if (size < 2) {
            throw IllegalArgumentException("A LUT needs at least 2 nodes per axis, was $size")
        }
        val uniforms = linkedMapOf<String, UniformValue>()
        uniforms[UniformNames.INPUT] = UniformValue.Sampler2D(ShaderPass.INPUT_TEXTURE_UNIT)
        uniforms[UniformNames.LUT] = UniformValue.Sampler2D(textureUnit)
        uniforms[UniformNames.LUT_SIZE] = UniformValue.Int1(size)
        uniforms[UniformNames.LUT_STRENGTH] = UniformValue.Float1(strength)
        uniforms[UniformNames.DOMAIN_MIN] = domainMin
        uniforms[UniformNames.DOMAIN_MAX] = domainMax
        return PassDescription(NAME_LUT, enabled, uniforms)
    }

    /** Name of the exposure pass, used as its identity in the description and in error messages. */
    const val NAME_EXPOSURE: String = "exposure"

    /** Name of the contrast pass. */
    const val NAME_CONTRAST: String = "contrast"

    /** Name of the LUT pass. */
    const val NAME_LUT: String = "lut"
}

/**
 * Runs [ShaderPass]es in order through a ping-pong pair of offscreen targets.
 *
 * ## Thread and context
 *
 * Every GL-touching method must run on the single thread that owns the EGL context, with that context
 * current - `create` in `onSurfaceCreated`, `render` in `onDrawFrame`, `release` in
 * `onSurfaceDestroyed`. GL does not report "no current context": the call silently does nothing or
 * faults the driver, and the app dies somewhere unrelated. Nothing here is thread-safe and nothing
 * pretends to be with a lock, because the constraint is the context, not the object. The file header
 * of `RenderGraph.kt` states the same contract for the whole module.
 *
 * This class is the only place that issues draws, and it issues exactly one per enabled pass.
 *
 * [checkGlErrors] turns on [GlError] draining after program creation and after every pass. It is a
 * constructor flag rather than a `BuildConfig` read because this module cannot see the app module's
 * generated `BuildConfig`; the composition root passes `BuildConfig.DEBUG` and release builds pay
 * nothing for it. Leave it off in release: `glGetError` is a pipeline stall, and a per-pass stall at
 * 30 fps is a visible frame-time regression.
 */
class RenderGraph(
    private val passes: List<ShaderPass>,
    private val checkGlErrors: Boolean = GlError.enabled
) {

    private var width: Int = 0
    private var height: Int = 0

    private var targetA: RenderTarget? = null
    private var targetB: RenderTarget? = null
    private var quad: FullscreenQuad? = null

    /**
     * The last plan built from [description], plus the enabled flags it was built from.
     *
     * The plan is rebuilt only when a pass is switched on or off - a user action, not a frame - so the
     * per-frame path allocates nothing. Checking the flags is a loop over a handful of booleans, which
     * is far cheaper than the list of [PassStep]s it saves.
     */
    private var cachedPlan: PingPongPlan = description().plan()
    private val cachedEnabledFlags: BooleanArray = BooleanArray(passes.size) { passes[it].enabled }

    init {
        if (passes.isEmpty()) {
            throw IllegalArgumentException("A RenderGraph needs at least one pass")
        }
        val names = HashSet<String>(passes.size)
        for (pass in passes) {
            if (!names.add(pass.name)) {
                throw IllegalArgumentException("Duplicate pass name '${pass.name}' in the render graph")
            }
        }
    }

    /** Target width in pixels, or 0 before [create]. */
    val currentWidth: Int
        get() = width

    /** Target height in pixels, or 0 before [create]. */
    val currentHeight: Int
        get() = height

    /** True once [create] has succeeded and [release] has not been called since. */
    val isCreated: Boolean
        get() = targetA?.isCreated == true && targetB?.isCreated == true && quad?.isCreated == true

    /** The passes, in order. Live objects: toggling [ShaderPass.enabled] here changes the next frame. */
    fun passes(): List<ShaderPass> = passes

    /**
     * The pipeline as pure data, in current pass order with current enabled flags.
     *
     * Allocates a description and a uniform map per pass, so it is for debug dumps and for the
     * plan cache - not for the per-frame path. Dumping this next to [PingPongPlan.passNames] is how you
     * see that a slider is being applied by a pass that is switched off.
     */
    fun description(): RenderGraphDescription =
        RenderGraphDescription(passes.map { it.describe() })

    /**
     * The plan for the current enabled flags, rebuilt only if one of them changed since last frame.
     */
    private fun currentPlan(): PingPongPlan {
        var stale = false
        for (index in passes.indices) {
            val enabled = passes[index].enabled
            if (cachedEnabledFlags[index] != enabled) {
                cachedEnabledFlags[index] = enabled
                stale = true
            }
        }
        if (stale) {
            cachedPlan = description().plan()
        }
        return cachedPlan
    }

    /**
     * Allocates both targets and the quad.
     *
     * Calling it again with a different size resizes the pipeline (a rotation, or a preview quality
     * change) by releasing the old targets first - deliberately not a per-frame operation. Requires a
     * current GL context on this thread.
     */
    fun create(width: Int, height: Int) {
        if (width <= 0 || height <= 0) {
            throw IllegalArgumentException("RenderGraph needs a positive size, was ${width}x$height")
        }
        // Only the buffers are torn down here, never the passes: their programs survive a resize, and
        // releasing them would leave every pass holding a deleted program after the first rotation.
        releaseTargets()
        this.width = width
        this.height = height

        val first = RenderTarget(width, height)
        val second = RenderTarget(width, height)
        val geometry = FullscreenQuad()
        first.create()
        second.create()
        geometry.create()

        targetA = first
        targetB = second
        quad = geometry
        if (checkGlErrors) {
            GlError.check("RenderGraph.create")
        }
    }

    /**
     * Runs the enabled passes in order and returns the target holding the result.
     *
     * If no pass is enabled the source is returned **by identity**: not a copy, not a blit into A. That
     * is what makes "the graph with everything off" a genuine pass-through, and it is asserted in the
     * description test via [PingPongPlan.result].
     *
     * [source] must be a created target whose size matches the size given to [create]; the graph does
     * not resize itself per frame.
     */
    fun render(source: RenderTarget): RenderTarget {
        val plan = currentPlan()
        if (plan.isEmpty) {
            return source
        }
        if (!isCreated) {
            throw IllegalStateException("render() called before create(), or after release()")
        }
        if (source.width != width || source.height != height) {
            throw IllegalStateException(
                "Source is ${source.width}x${source.height} but the graph was created for " +
                    "${width}x$height; call create() with the new size instead of per-frame resizing"
            )
        }
        val geometry = quad ?: throw IllegalStateException("render() called before create()")

        var result: RenderTarget = source
        for (step in plan.steps) {
            val pass = passes[step.passIndex]
            val input = targetFor(step.input, source)
            val output = targetFor(step.output, source)

            if (checkGlErrors) {
                // Clear first so an error left over from the previous pass is not blamed on this one.
                GlError.clear()
            }
            pass.render(input, output, geometry)
            if (checkGlErrors) {
                GlError.check("pass '${pass.name}'")
            }
            result = output
        }
        return result
    }

    /** Sets one pass's enabled flag. Returns false if no pass has that name. */
    fun setPassEnabled(passName: String, enabled: Boolean): Boolean {
        for (pass in passes) {
            if (pass.name == passName) {
                pass.enabled = enabled
                return true
            }
        }
        return false
    }

    /**
     * Frees the targets, the quad and every pass's program. Idempotent.
     *
     * Ownership is stated here because a leaked FBO on a camera app is not a small leak: the context
     * stays alive holding the surface the next capture needs, and the capture fails. Every object the
     * graph created is deleted here, exactly once, and the pass list is considered dead afterwards.
     */
    fun release() {
        releaseTargets()
        for (pass in passes) {
            pass.release()
        }
    }

    /** Frees the ping-pong pair and the quad; leaves the passes (and their programs) intact. */
    private fun releaseTargets() {
        targetA?.release()
        targetB?.release()
        quad?.release()
        targetA = null
        targetB = null
        quad = null
        width = 0
        height = 0
    }

    private fun targetFor(slot: TargetSlot, source: RenderTarget): RenderTarget = when (slot) {
        TargetSlot.SOURCE -> source
        TargetSlot.A -> targetA ?: throw IllegalStateException("Target A is not created")
        TargetSlot.B -> targetB ?: throw IllegalStateException("Target B is not created")
    }
}
