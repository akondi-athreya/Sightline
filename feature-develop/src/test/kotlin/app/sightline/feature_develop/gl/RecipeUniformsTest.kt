package app.sightline.feature_develop.gl

import app.sightline.edit.recipe.EditRecipe
import app.sightline.edit.recipe.EffectsRecipe
import app.sightline.edit.recipe.GrainEffect
import app.sightline.edit.recipe.HalationEffect
import app.sightline.edit.recipe.LightRecipe
import app.sightline.edit.recipe.LookRecipe
import app.sightline.render.graph.StandardPasses
import app.sightline.render.graph.StandardPipeline
import app.sightline.render.graph.UniformValue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The uniform contract, checked where it can be checked: on a JVM with no GPU.
 *
 * Four properties, and each one is a bug class that is otherwise invisible:
 *
 *  1. A neutral recipe maps to the values that make every pass a no-op. This is the "no pass changes
 *     anything" property - if it fails, an unedited photo comes out wrong, which is the worst kind of
 *     wrong because it looks like a broken camera rather than a broken edit.
 *  2. A recipe value of +1.0 exposure becomes exactly one stop, because the shader multiplies linear
 *     light by 2^stops. A mapper that forgot the unit would produce a preview that is subtly wrong and
 *     an export that is wrong in the same way, so nobody would ever notice.
 *  3. Out-of-range recipe values land inside the range the shader documents. A recipe is decoded from
 *     a file, so 99 and NaN are both reachable.
 *  4. Every uniform name emitted is a name the pipeline actually declares. GLSL has no shared symbol
 *     with Kotlin and `glGetUniformLocation` returns -1 for an unknown name, so a typo is a control
 *     that silently does nothing - no error, no warning, no clue.
 */
class RecipeUniformsTest {

    // ------------------------------------------------------------------- the neutral no-op property --

    @Test
    fun neutralRecipeMakesEveryPassANoOp() {
        val uniforms = uniforms(EditRecipe())

        // Tone. Exposure 0 stops and contrast 1.0 are the identities of their shaders.
        assertEquals(0f, float(uniforms, "exposure", "uExposureStops"), 0f)
        assertEquals(1f, float(uniforms, "contrast", "uContrast"), 0f)
        assertEquals(0f, float(uniforms, "highlights", "uAmount"), 0f)
        assertEquals(0f, float(uniforms, "shadows", "uAmount"), 0f)
        assertEquals(UniformValue.Float2(0f, 0f), value(uniforms, "whites_blacks", "uAmount"))
        assertEquals(0f, float(uniforms, "fade", "uAmount"), 0f)
        assertEquals(UniformValue.Float2(0f, 0f), value(uniforms, "temperature_tint", "uAmount"))

        // HSL: the amount is off and every band is zero, so the pass returns its input.
        assertEquals(0f, float(uniforms, "hsl", "uAmount"), 0f)
        for (index in 0 until StandardPipeline.HSL_BAND_COUNT) {
            assertEquals(
                UniformValue.Float3(0f, 0f, 0f),
                value(uniforms, "hsl", StandardPipeline.UniformNames.band(index))
            )
        }

        // Curves and grading: off by their amounts, and their vectors are the identities anyway.
        assertEquals(0f, float(uniforms, "curves", "uAmount"), 0f)
        assertEquals(0f, float(uniforms, "grading", "uAmount"), 0f)
        for (zone in listOf("Shadow", "Mid", "High")) {
            assertEquals(
                UniformValue.Float3(0f, 0f, 0f),
                value(uniforms, "grading", "u${zone}Lift")
            )
            assertEquals(
                UniformValue.Float3(1f, 1f, 1f),
                value(uniforms, "grading", "u${zone}Gamma")
            )
            assertEquals(
                UniformValue.Float3(1f, 1f, 1f),
                value(uniforms, "grading", "u${zone}Gain")
            )
        }

        // The optical effects: every amount is 0, which is the early-return path in each shader.
        assertEquals(0f, float(uniforms, "halation", "uAmount"), 0f)
        assertEquals(0f, float(uniforms, "glow", "uAmount"), 0f)
        assertEquals(0f, float(uniforms, "grain", "uAmount"), 0f)
        assertEquals(0f, float(uniforms, "overlay", "uAmount"), 0f)
        assertEquals(0f, float(uniforms, "motion", "uAmount"), 0f)
        assertEquals(0f, float(uniforms, "vignette", "uAmount"), 0f)

        // The look: strength 0 makes the LUT pass a mix straight back to its input.
        assertEquals(0f, float(uniforms, "lut", "uStrength"), 0f)
    }

    @Test
    fun neutralRecipeStillSetsTheParametersItsPassesRead() {
        // A neutral amount is not an excuse to omit the other uniforms: a shader that reads uRadius
        // before it checks its amount would divide by an undefined value. These are the pipeline's own
        // defaults at the recipe's own defaults, so the preview matches a full-resolution render.
        val uniforms = uniforms(EditRecipe())

        assertEquals(0.75f, float(uniforms, "halation", "uThreshold"), 1e-6f)
        assertEquals(24f, float(uniforms, "halation", "uRadius"), 1e-3f)
        assertEquals(0.60f, float(uniforms, "glow", "uThreshold"), 1e-6f)
        assertEquals(8f, float(uniforms, "glow", "uRadius"), 1e-3f)
        assertEquals(1.6f, float(uniforms, "grain", "uGrainSize"), 1e-6f)
        assertEquals(0.5f, float(uniforms, "grain", "uGrainRoughness"), 1e-6f)
        assertEquals(0f, float(uniforms, "grain", "uSeed"), 0f)
        assertEquals(0.6f, float(uniforms, "vignette", "uVignetteMidpoint"), 1e-6f)
        assertEquals(0f, float(uniforms, "vignette", "uVignetteRoundness"), 0f)
        assertEquals(UniformValue.Int1(0), value(uniforms, "overlay", "uBlendMode"))
        assertEquals(1f, float(uniforms, "overlay", "uScale"), 0f)
        assertEquals(UniformValue.Float2(0f, 0f), value(uniforms, "overlay", "uOffset"))
        assertEquals(0f, float(uniforms, "motion", "uMotionAngle"), 0f)
        assertEquals(0f, float(uniforms, "motion", "uMotionLength"), 0f)
    }

    // ---------------------------------------------------------------------------------- units --

    @Test
    fun oneUnitOfRecipeExposureIsOneStop() {
        // The shader's unit is stops (EV): it multiplies linear light by 2^uExposureStops. The recipe's
        // exposure is in the same unit, so +1.0 in the recipe must arrive as +1.0 and double the light.
        val uniforms = uniforms(EditRecipe(light = LightRecipe(exposure = 1f)))
        assertEquals(1f, float(uniforms, "exposure", "uExposureStops"), 0f)

        val darker = uniforms(EditRecipe(light = LightRecipe(exposure = -1f)))
        assertEquals(-1f, float(darker, "exposure", "uExposureStops"), 0f)
    }

    @Test
    fun contrastIsASlopeAroundOne() {
        // 1.0 is the identity, so the recipe's symmetric amount becomes a symmetric multiplier.
        val more = uniforms(EditRecipe(light = LightRecipe(contrast = 1f)))
        assertEquals(1.5f, float(more, "contrast", "uContrast"), 1e-6f)

        val less = uniforms(EditRecipe(light = LightRecipe(contrast = -1f)))
        assertEquals(0.5f, float(less, "contrast", "uContrast"), 1e-6f)
    }

    @Test
    fun previewScaleShrinksPixelDenominatedUniforms() {
        // A preview at a quarter of the source's height must use a quarter of the pixels, or the grain
        // and the blooms in the preview are four times too coarse and the export does not match it.
        val recipe = EditRecipe(
            effects = EffectsRecipe(halation = HalationEffect(amount = 1f, radius = 0.4f))
        )
        assertEquals(24f, float(uniforms(recipe, 1f), "halation", "uRadius"), 1e-3f)
        assertEquals(6f, float(uniforms(recipe, 0.25f), "halation", "uRadius"), 1e-3f)
    }

    @Test
    fun imageSizeIsPassedThroughToThePassesThatWorkInPixels() {
        val mapped = RecipeUniforms.uniformsFor(
            EditRecipe(),
            1f,
            UniformValue.Float2(1080f, 1440f)
        )
        val byName = mapped.associate { it.passName to it.values }
        for (passName in listOf("halation", "glow", "grain", "motion", "vignette")) {
            assertEquals(
                "pass '$passName' must receive the target's pixel size",
                UniformValue.Float2(1080f, 1440f),
                value(byName, passName, "uImageSize")
            )
        }
    }

    // ------------------------------------------------------------------------------- clamping --

    @Test
    fun outOfRangeRecipeValuesAreClampedToTheDocumentedRange() {
        val extreme = EditRecipe(
            look = LookRecipe(id = "k1600", strength = 99f),
            light = LightRecipe(
                exposure = 99f,
                contrast = 99f,
                highlights = -99f,
                shadows = 99f,
                whites = -99f,
                blacks = 99f,
                fade = -5f,
                temperature = 99f,
                tint = -99f
            ),
            effects = EffectsRecipe(grain = GrainEffect(amount = 99f, size = 99f))
        )
        val uniforms = uniforms(extreme)

        assertEquals(RecipeUniforms.MAX_EXPOSURE_STOPS, float(uniforms, "exposure", "uExposureStops"), 0f)
        assertEquals(RecipeUniforms.MAX_CONTRAST, float(uniforms, "contrast", "uContrast"), 0f)
        assertEquals(-1f, float(uniforms, "highlights", "uAmount"), 0f)
        assertEquals(1f, float(uniforms, "shadows", "uAmount"), 0f)
        assertEquals(UniformValue.Float2(-1f, 1f), value(uniforms, "whites_blacks", "uAmount"))
        // Fade is a lift of the black point: a negative recipe value means "off", not "lower than off".
        assertEquals(0f, float(uniforms, "fade", "uAmount"), 0f)
        assertEquals(UniformValue.Float2(1f, -1f), value(uniforms, "temperature_tint", "uAmount"))
        assertEquals(1f, float(uniforms, "lut", "uStrength"), 0f)
        assertEquals(1f, float(uniforms, "grain", "uAmount"), 0f)
        assertTrue(
            "grain size must be clamped to its ceiling",
            float(uniforms, "grain", "uGrainSize") <= RecipeUniforms.MAX_GRAIN_SIZE_PX
        )
    }

    @Test
    fun aNaNInARecipeNeverReachesAUniform() {
        // A recipe is decoded from a file; NaN is reachable through a corrupt value. A NaN uniform
        // propagates through pow and mix and can leave a frame undefined, so it is clamped like any
        // other out-of-range number.
        val uniforms = uniforms(
            EditRecipe(
                light = LightRecipe(exposure = Float.NaN, contrast = Float.NaN),
                effects = EffectsRecipe(grain = GrainEffect(amount = Float.NaN, size = Float.NaN))
            )
        )
        val exposure = float(uniforms, "exposure", "uExposureStops")
        val contrast = float(uniforms, "contrast", "uContrast")
        val grainAmount = float(uniforms, "grain", "uAmount")
        assertFalse("exposure must not be NaN", exposure.isNaN())
        assertFalse("contrast must not be NaN", contrast.isNaN())
        assertFalse("grain amount must not be NaN", grainAmount.isNaN())
        assertTrue(exposure >= -RecipeUniforms.MAX_EXPOSURE_STOPS)
        assertTrue(exposure <= RecipeUniforms.MAX_EXPOSURE_STOPS)
        assertTrue(contrast >= RecipeUniforms.MIN_CONTRAST)
        assertTrue(contrast <= RecipeUniforms.MAX_CONTRAST)
        assertTrue(grainAmount >= 0f)
        assertTrue(grainAmount <= 1f)
    }

    // ---------------------------------------------------------------------------------- the LUT --

    @Test
    fun aLookIdProducesTheLutUniforms() {
        val uniforms = uniforms(EditRecipe(look = LookRecipe(id = "k1600", strength = 0.6f)))
        assertEquals(0.6f, float(uniforms, "lut", "uStrength"), 1e-6f)
        // The lattice and the domain describe the atlas the host must upload for this look.
        assertEquals(
            UniformValue.Int1(RecipeUniforms.LUT_LATTICE_SIZE),
            value(uniforms, "lut", "uLutSize")
        )
        assertEquals(UniformValue.Float3(0f, 0f, 0f), value(uniforms, "lut", "uDomainMin"))
        assertEquals(UniformValue.Float3(1f, 1f, 1f), value(uniforms, "lut", "uDomainMax"))
    }

    @Test
    fun aRecipeWithNoLookDoesNotProduceTheLutAtlasUniforms() {
        val uniforms = uniforms(EditRecipe(look = LookRecipe(id = "none")))
        val lut = uniforms.getValue("lut")
        assertEquals(0f, float(uniforms, "lut", "uStrength"), 0f)
        // At strength 0 the shader mixes straight back to its input, so there is no atlas to describe.
        assertFalse("no look must not claim a lattice size", lut.containsKey("uLutSize"))
        assertFalse("no look must not claim a domain", lut.containsKey("uDomainMin"))
        assertFalse("no look must not claim a domain", lut.containsKey("uDomainMax"))
        // The sampler binding is the pass's own, not the recipe's, so it is absent here too.
        assertFalse("the sampler unit belongs to the pass, not the recipe", lut.containsKey("uLut"))
    }

    @Test
    fun theLutLatticeMatchesThePipelineDefault() {
        // The mapper's lattice size and the pipeline's own default are two numbers that must agree;
        // they are in two files, so this is the assertion that keeps them from drifting.
        val pipelineLutSize = StandardPipeline.ordered()
            .first { it.name == StandardPipeline.NAME_LUT }
            .uniforms[StandardPasses.UniformNames.LUT_SIZE]
        assertEquals(UniformValue.Int1(RecipeUniforms.LUT_LATTICE_SIZE), pipelineLutSize)
    }

    // ------------------------------------------------------------------------ structural invariants --

    @Test
    fun theMapperCoversTheWholePipelineInOrder() {
        val passNames = RecipeUniforms.uniformsFor(EditRecipe(), 1f).map { it.passName }
        assertEquals(StandardPipeline.ORDER, passNames)
    }

    @Test
    fun theMapperEmitsOnlyUniformsThePipelineDeclares() {
        // The typo check: every name here must exist in the pipeline's own description of the pass, or
        // the shader will silently ignore it and the control will appear to do nothing.
        val recipe = EditRecipe(
            look = LookRecipe(id = "k1600", strength = 1f),
            light = LightRecipe(exposure = 1f, contrast = 1f),
            effects = EffectsRecipe(grain = GrainEffect(amount = 1f, size = 1f))
        )
        val declared = StandardPipeline.ordered().associate { it.name to it.uniforms.keys }
        for (passUniforms in RecipeUniforms.uniformsFor(recipe, 1f)) {
            val declaredNames = declared[passUniforms.passName]
                ?: throw AssertionError(
                    "the pipeline declares no pass named '${passUniforms.passName}'"
                )
            for (name in passUniforms.values.keys) {
                assertTrue(
                    "pass '${passUniforms.passName}' emits uniform '$name', which the pipeline does " +
                        "not declare for that pass - the shader would ignore it",
                    declaredNames.contains(name)
                )
            }
        }
    }

    @Test
    fun everyUniformThePassReadsIsSuppliedByEitherTheRecipeOrThePass() {
        // The other half of the contract: nothing the pipeline expects is left unset. A pass gets its
        // sampler bindings from ShaderPassFactory and everything else from here.
        val samplerBindings = setOf("uInput", "uLut", "uCurve", "uOverlay")
        val recipe = EditRecipe(
            look = LookRecipe(id = "k1600", strength = 1f),
            light = LightRecipe(exposure = 1f),
            effects = EffectsRecipe(grain = GrainEffect(amount = 1f))
        )
        val mapped = RecipeUniforms.uniformsFor(recipe, 1f).associate { it.passName to it.values.keys }
        for (pass in StandardPipeline.ordered()) {
            val supplied = HashSet<String>(samplerBindings)
            supplied.addAll(mapped[pass.name] ?: emptySet())
            for (name in pass.uniforms.keys) {
                assertTrue(
                    "pass '${pass.name}' reads '$name' but nothing supplies it",
                    supplied.contains(name)
                )
            }
        }
    }

    // ----------------------------------------------------------------------------------- helpers --

    private fun uniforms(
        recipe: EditRecipe,
        previewScale: Float = 1f
    ): Map<String, Map<String, UniformValue>> =
        RecipeUniforms.uniformsFor(recipe, previewScale).associate { it.passName to it.values }

    private fun value(
        uniforms: Map<String, Map<String, UniformValue>>,
        passName: String,
        uniformName: String
    ): UniformValue {
        val pass = uniforms[passName]
            ?: throw AssertionError("the mapper emitted no uniforms for pass '$passName'")
        return pass[uniformName]
            ?: throw AssertionError("pass '$passName' does not set '$uniformName'")
    }

    private fun float(
        uniforms: Map<String, Map<String, UniformValue>>,
        passName: String,
        uniformName: String
    ): Float {
        val value = value(uniforms, passName, uniformName)
        assertTrue(
            "'$passName.$uniformName' should be a single float but was $value",
            value is UniformValue.Float1
        )
        return (value as UniformValue.Float1).value
    }
}
