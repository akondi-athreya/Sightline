package app.sightline.feature_develop.gl

import app.sightline.render.graph.StandardPipeline
import app.sightline.render.graph.StandardPasses
import app.sightline.render.graph.ShaderPass
import app.sightline.render.graph.UniformValue
import app.sightline.render.graph.GlShaderPass
import app.sightline.feature_develop.gl.StandardPassFactory

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Test
import java.io.File

/*
 * ==================================================================================================
 * WHY THESE TESTS EXIST
 * ==================================================================================================
 *
 * Every failure this file checks for is silent on a device. A pass built with a pinned uniform makes a
 * slider do nothing, with no error. A sampler bound under a name the shader does not declare is a
 * `glGetUniformLocation` of -1, which GL never reports. A shader file that is not in the APK renders as
 * a black rectangle. A pass dropped from the middle of the chain renders a picture that is subtly
 * missing an effect and says nothing at all.
 *
 * None of that is observable without a phone in your hand, and none of it can be debugged there,
 * because there is no console and no stack trace. So the plan is pure data - no GL, no `Context`, no
 * assets - and these tests assert the properties that would otherwise only show up as "the preview is
 * black" or "the contrast slider is dead". They are the CI half of the contract `RenderHost` enforces
 * at context creation.
 *
 * The GL calls themselves (program creation, texture upload, drawing) cannot be executed off-device
 * and are not attempted here: they are covered by the fact that the plan and the sources are checked
 * before the first `glCreateShader` runs.
 */
class PassPlanTest {

    // ---------------------------------------------------------------------------------- fixtures --

    /**
     * The shader files this repo ships under `assets/shaders`: one fragment shader per pass, named
     * after the pass, plus the one shared vertex shader.
     *
     * Spelled out as a literal list rather than derived from the plan on purpose. Deriving it would
     * make the "every shader in the plan exists" assertion compare the plan with itself; a literal
     * inventory is the second, independent statement of the same fact, so a rename on one side fails.
     */
    private val shaderInventory: List<String> = listOf(
        "exposure.frag",
        "contrast.frag",
        "highlights.frag",
        "shadows.frag",
        "whites_blacks.frag",
        "fade.frag",
        "temperature_tint.frag",
        "hsl.frag",
        "curves.frag",
        "grading.frag",
        "halation.frag",
        "glow.frag",
        "grain.frag",
        "overlay.frag",
        "motion.frag",
        "vignette.frag",
        "lut.frag",
        StandardPassFactory.VERTEX_SHADER
    )

    /** A loader that answers from [shaderInventory], pretending every source compiles cleanly. */
    private fun shaderLoader(omitting: Set<String> = emptySet()): (String) -> String = { name ->
        if (name in omitting) {
            throw IllegalArgumentException("no such shader: $name")
        }
        "// $name"
    }

    /** The factory under test, with a complete loader. */
    private fun factory(omitting: Set<String> = emptySet()): StandardPassFactory =
        StandardPassFactory(shaderLoader(omitting))

    // -------------------------------------------------------------------------- the pass plan --

    @Test
    fun planCoversEveryPassInTheCanonicalOrder() {
        val planned = factory().plan().map { it.passName }
        assertEquals(StandardPipeline.ORDER, planned)
    }

    @Test
    fun everyPassBindsItsInputOnTextureUnitZero() {
        for (spec in factory().plan()) {
            assertEquals(
                "pass '${spec.passName}' must sample the graph's input on unit 0",
                ShaderPass.INPUT_TEXTURE_UNIT,
                spec.samplerUnit(StandardPipeline.UniformNames.INPUT)
            )
        }
    }

    @Test
    fun onlyTheLutCurveAndOverlayPassesBindATheirOwnResource() {
        val plan = factory().plan()
        val expected = mapOf(
            StandardPasses.UniformNames.LUT to listOf(StandardPipeline.NAME_LUT),
            StandardPipeline.UniformNames.CURVE to listOf(StandardPipeline.NAME_CURVES),
            StandardPipeline.UniformNames.OVERLAY to listOf(StandardPipeline.NAME_OVERLAY)
        )
        for ((sampler, owners) in expected) {
            val boundBy = plan.filter { it.samplerUnit(sampler) != null }.map { it.passName }
            assertEquals("passes binding '$sampler'", owners, boundBy)
        }
        for (spec in plan) {
            for (sampler in spec.samplers.keys) {
                assertTrue(
                    "pass '${spec.passName}' binds '$sampler', which is not a sampler a pass may set",
                    sampler in StandardPassFactory.ALLOWED_SAMPLERS
                )
            }
        }
    }

    /**
     * The contract itself: no pass may be built with a non-sampler uniform.
     *
     * This is the assertion that would have caught the original bug class - a pass constructed at
     * `uContrast = 1.0`, which `GlShaderPass.render` re-applies over the recipe's value on every
     * frame, making the slider look broken with no error anywhere.
     */
    @Test
    fun noPassIsBuiltWithANonSamplerUniform() {
        for (spec in factory().plan()) {
            assertEquals(
                "pass '${spec.passName}' is built with non-sampler uniforms",
                emptyList<String>(),
                spec.nonSamplerUniforms()
            )
            for ((name, value) in spec.uniforms) {
                assertTrue(
                    "pass '${spec.passName}' pins '$name' = $value; only sampler bindings are allowed",
                    value is UniformValue.Sampler2D
                )
            }
        }
    }

    @Test
    fun theShippedPlanValidatesCleanly() {
        val factory = factory()
        assertEquals(emptyList<String>(), factory.validate(factory.plan()))
    }

    // -------------------------------------------------------------------------------- validate --

    @Test
    fun validateReportsAPassThatPinsAContrastUniform() {
        val pinned = PassSpec(
            passName = StandardPipeline.NAME_CONTRAST,
            vertexShader = StandardPassFactory.VERTEX_SHADER,
            fragmentShader = "contrast.frag",
            uniforms = linkedMapOf(
                StandardPipeline.UniformNames.INPUT to UniformValue.Sampler2D(ShaderPass.INPUT_TEXTURE_UNIT),
                StandardPasses.UniformNames.CONTRAST to UniformValue.Float1(1f)
            )
        )
        val violations = factory().validate(listOf(pinned))
        assertEquals("exactly one violation for one pinned uniform: $violations", 1, violations.size)
        val message = violations[0]
        assertTrue("must name the offending uniform: $message", message.contains("uContrast"))
        assertTrue("must name the offending pass: $message", message.contains(StandardPipeline.NAME_CONTRAST))
        assertTrue("must say it is a non-sampler uniform: $message", message.contains("non-sampler"))
    }

    @Test
    fun validateReportsAnUnknownSamplerName() {
        val typo = PassSpec(
            passName = StandardPipeline.NAME_LUT,
            vertexShader = StandardPassFactory.VERTEX_SHADER,
            fragmentShader = "lut.frag",
            uniforms = linkedMapOf(
                StandardPipeline.UniformNames.INPUT to UniformValue.Sampler2D(ShaderPass.INPUT_TEXTURE_UNIT),
                "uLutAtlas" to UniformValue.Sampler2D(2)
            )
        )
        val violations = factory().validate(listOf(typo))
        assertEquals("exactly one violation for one unknown sampler: $violations", 1, violations.size)
        val message = violations[0]
        assertTrue("must name the unknown sampler: $message", message.contains("uLutAtlas"))
        assertTrue("must say it is not an allowed sampler: $message", message.contains("not one of"))
    }

    @Test
    fun validateReportsAPassThatBindsAnotherPassesResource() {
        val borrowed = PassSpec(
            passName = StandardPipeline.NAME_GRAIN,
            vertexShader = StandardPassFactory.VERTEX_SHADER,
            fragmentShader = "grain.frag",
            uniforms = linkedMapOf(
                StandardPipeline.UniformNames.INPUT to UniformValue.Sampler2D(ShaderPass.INPUT_TEXTURE_UNIT),
                StandardPasses.UniformNames.LUT to UniformValue.Sampler2D(1)
            )
        )
        val violations = factory().validate(listOf(borrowed))
        assertEquals("exactly one violation: $violations", 1, violations.size)
        assertTrue(
            "must say which pass owns the resource: ${violations[0]}",
            violations[0].contains(StandardPipeline.NAME_LUT)
        )
    }

    @Test
    fun validateReportsAPassThatDoesNotBindItsInput() {
        val noInput = PassSpec(
            passName = StandardPipeline.NAME_EXPOSURE,
            vertexShader = StandardPassFactory.VERTEX_SHADER,
            fragmentShader = "exposure.frag"
        )
        val violations = factory().validate(listOf(noInput))
        assertEquals("exactly one violation: $violations", 1, violations.size)
        assertTrue(violations[0].contains("uInput"))
    }

    // --------------------------------------------------------------------------------- sources --

    @Test
    fun everyShaderInThePlanExistsInTheShaderInventory() {
        val factory = factory()
        val plan = factory.plan()
        val needed = LinkedHashSet<String>()
        for (spec in plan) {
            needed.add(spec.vertexShader)
            needed.add(spec.fragmentShader)
        }
        val unknown = needed.filter { it !in shaderInventory }
        assertEquals("shader names the plan uses that the repo does not ship", emptyList<String>(), unknown)
        assertEquals("a complete loader must report nothing missing", emptyList<String>(), factory.missingShaders())
    }

    @Test
    fun fragmentShaderNameFollowsThePassNameConvention() {
        for (spec in factory().plan()) {
            assertEquals("${spec.passName}.frag", spec.fragmentShader)
        }
    }

    /**
     * A missing shader is reported, never silently skipped.
     *
     * The failure mode this rules out is the worst one available: a caller that drops the passes it
     * cannot load and renders a sixteen-pass chain, so the picture is missing an effect and the app is
     * convinced it succeeded.
     */
    @Test
    fun aPassWhoseShaderIsMissingIsReportedRatherThanSkipped() {
        val factory = factory(omitting = setOf("grain.frag"))

        val missing = factory.missingShaders()
        assertEquals("exactly one shader is missing: $missing", 1, missing.size)
        assertTrue("must name the file: ${missing[0]}", missing[0].contains("grain.frag"))
        assertTrue("must name the pass: ${missing[0]}", missing[0].contains(StandardPipeline.NAME_GRAIN))

        // The pass is still in the plan - it is reported, not removed.
        assertEquals(StandardPipeline.ORDER, factory.plan().map { it.passName })

        // And the factory refuses to build instead of returning a short list.
        val failure = assertThrows(IllegalStateException::class.java) { factory.createPasses() }
        assertTrue(
            "the refusal must name the missing shader: ${failure.message}",
            failure.message.orEmpty().contains("grain.frag")
        )
    }

    @Test
    fun aLoaderThatThrowsIsReportedWithItsExceptionClass() {
        val factory = StandardPassFactory { name ->
            if (name == "glow.frag") {
                throw IllegalStateException("asset not found")
            }
            "// $name"
        }
        val missing = factory.missingShaders()
        assertEquals(1, missing.size)
        assertTrue(missing[0].contains("glow.frag"))
        assertTrue(
            "the loader's exception class must be reported, not swallowed: ${missing[0]}",
            missing[0].contains(IllegalStateException::class.java.name)
        )
    }

    /**
     * The uniform names in the plan must exist in the shader that reads them.
     *
     * This is the only test here that needs the real files, so it is skipped when they are not in the
     * working directory (a bare unit-test run outside the module). In the module it checks every
     * fragment shader that is present: a sampler declared as `uCurve` in Kotlin and `uCurves` in GLSL
     * is a binding that goes nowhere and an effect that never runs.
     */
    @Test
    fun everySamplerThePlanBindsIsDeclaredByItsFragmentShader() {
        val assets = shaderDirectory()
        Assume.assumeTrue("no assets/shaders directory in this working directory", assets != null)
        val directory = assets ?: return

        var checked = 0
        for (spec in factory().plan()) {
            val file = File(directory, spec.fragmentShader)
            if (!file.isFile) {
                continue
            }
            val source = file.readText()
            for (sampler in spec.samplers.keys) {
                val declaration = Regex("uniform\\s+sampler2D\\s+" + Regex.escape(sampler) + "\\b")
                assertTrue(
                    "${spec.fragmentShader} does not declare 'uniform sampler2D $sampler', " +
                        "which the plan binds",
                    declaration.containsMatchIn(source)
                )
            }
            checked++
        }
        Assume.assumeTrue("no fragment shaders on disk to check", checked > 0)
    }

    /** The module's asset directory, or null when this run has no assets beside it. */
    private fun shaderDirectory(): File? {
        val candidates = listOf(
            File("src/main/assets/shaders"),
            File("render/src/main/assets/shaders")
        )
        return candidates.firstOrNull { it.isDirectory }
    }
}
