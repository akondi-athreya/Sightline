package app.sightline.render.graph

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Tests for the render graph's description model - the part that has no GL in it.
 *
 * ## What these tests can and cannot prove
 *
 * They prove the *shape* of the pipeline: which passes run, in what order, which offscreen target each
 * one reads and writes, what happens when a pass is switched off, and that a graph with nothing
 * enabled hands back its input rather than a copy. Those are the properties that decide whether the
 * image is right, and they are exactly the ones that used to be discovered by staring at a black
 * preview on a phone.
 *
 * They cannot prove anything about the GL code itself - the programs, the framebuffers, the draws, the
 * shaders. That needs a device with a GPU and an EGL context, and this test suite deliberately does not
 * pretend otherwise: it never constructs a [RenderGraph], a [RenderTarget] or a [GlProgram].
 *
 * The link between what is tested here and what runs on the GPU is [PingPongPlan]: [RenderGraph.render]
 * executes the plan this model produces and applies uniforms through the same iteration order that
 * [PingPongPlan.forEachUniform] exposes, so an ordering assertion here is an assertion about the real
 * pipeline.
 */
class RenderGraphDescriptionTest {

    // ---------------------------------------------------------------- helpers

    private fun pass(
        name: String,
        enabled: Boolean = true,
        uniforms: List<Pair<String, UniformValue>> = emptyList()
    ): PassDescription {
        val map = LinkedHashMap<String, UniformValue>(uniforms.size)
        for (pair in uniforms) {
            map[pair.first] = pair.second
        }
        return PassDescription(name, enabled, map)
    }

    /** Records every uniform the plan applies, in order, as `pass.uniform=value` strings. */
    private class RecordingSink : UniformSink {
        val events: MutableList<String> = ArrayList()

        override fun set(passName: String, uniformName: String, value: UniformValue) {
            events.add("$passName.$uniformName=$value")
        }
    }

    private fun planOf(vararg passes: PassDescription): PingPongPlan =
        RenderGraphDescription(passes.toList()).plan()

    // ---------------------------------------------------------------- ordering

    @Test
    fun enabledPassesRunInDescriptionOrder() {
        val plan = planOf(
            pass("exposure"),
            pass("contrast"),
            pass("lut")
        )

        assertEquals(listOf("exposure", "contrast", "lut"), plan.passNames)
        assertEquals(3, plan.steps.size)
    }

    @Test
    fun passesAlternateAcrossThePingPongPair() {
        val plan = planOf(
            pass("exposure"),
            pass("contrast"),
            pass("lut")
        )

        // First pass reads the caller's source, then A and B swap roles every step.
        assertEquals(TargetSlot.SOURCE, plan.steps[0].input)
        assertEquals(TargetSlot.A, plan.steps[0].output)
        assertEquals(TargetSlot.A, plan.steps[1].input)
        assertEquals(TargetSlot.B, plan.steps[1].output)
        assertEquals(TargetSlot.B, plan.steps[2].input)
        assertEquals(TargetSlot.A, plan.steps[2].output)

        // The result is whichever slot the last enabled pass wrote.
        assertEquals(TargetSlot.A, plan.result)
    }

    @Test
    fun singlePassReadsTheSourceAndWritesTheFirstSlot() {
        val plan = planOf(pass("exposure"))

        assertEquals(1, plan.steps.size)
        assertEquals(TargetSlot.SOURCE, plan.steps[0].input)
        assertEquals(TargetSlot.A, plan.steps[0].output)
        assertEquals(TargetSlot.A, plan.result)
    }

    // ---------------------------------------------------------------- skipping

    @Test
    fun disabledPassIsSkippedEntirely() {
        val plan = planOf(
            pass("exposure"),
            pass("contrast", enabled = false),
            pass("lut")
        )

        assertEquals(listOf("exposure", "lut"), plan.passNames)
        assertEquals(2, plan.steps.size)
    }

    @Test
    fun skippingAPassDoesNotCorruptThePingPong() {
        // With the middle pass off, "lut" must read what "exposure" wrote (A), not what the disabled
        // pass would have written (B). A naive implementation that assigns slots by pass position
        // rather than by enabled order gets this wrong and renders a stale frame - the half-black
        // preview that only appears when one particular slider is at its default.
        val plan = planOf(
            pass("exposure"),
            pass("contrast", enabled = false),
            pass("lut")
        )

        assertEquals(TargetSlot.A, plan.steps[1].input)
        assertEquals(TargetSlot.B, plan.steps[1].output)
        assertEquals(TargetSlot.B, plan.result)
    }

    @Test
    fun aDisabledPassNeverAppliesItsUniforms() {
        val sink = RecordingSink()
        val plan = planOf(
            pass("exposure", uniforms = listOf("uExposureStops" to UniformValue.Float1(1f))),
            pass(
                "contrast",
                enabled = false,
                uniforms = listOf("uContrast" to UniformValue.Float1(2f))
            ),
            pass("lut", uniforms = listOf("uStrength" to UniformValue.Float1(0.5f)))
        )

        plan.forEachUniform(sink)

        assertEquals(
            listOf(
                "exposure.uExposureStops=Float1(value=1.0)",
                "lut.uStrength=Float1(value=0.5)"
            ),
            sink.events
        )
    }

    // ---------------------------------------------------------------- nothing enabled

    @Test
    fun noEnabledPassesReturnsTheSourceUnchanged() {
        val plan = planOf(
            pass("exposure", enabled = false),
            pass("contrast", enabled = false),
            pass("lut", enabled = false)
        )

        // Empty plan and a SOURCE result is precisely "return the source you were given": RenderGraph
        // short-circuits on isEmpty and hands the caller's own target back, by identity, with no copy.
        assertTrue(plan.isEmpty)
        assertTrue(plan.steps.isEmpty())
        assertEquals(TargetSlot.SOURCE, plan.result)
        assertTrue(plan.passNames.isEmpty())
    }

    @Test
    fun anEmptyGraphIsAlsoAPassThrough() {
        val plan = RenderGraphDescription(emptyList()).plan()

        assertTrue(plan.isEmpty)
        assertEquals(TargetSlot.SOURCE, plan.result)
    }

    @Test
    fun reEnablingAPassRestoresTheFullChain() {
        val description = RenderGraphDescription(
            listOf(pass("exposure"), pass("contrast"), pass("lut"))
        )

        val off = description.withEnabled("contrast", false)
        assertEquals(listOf("exposure", "lut"), off.plan().passNames)

        val onAgain = off.withEnabled("contrast", true)
        assertEquals(listOf("exposure", "contrast", "lut"), onAgain.plan().passNames)
        assertEquals(3, onAgain.plan().steps.size)
    }

    // ---------------------------------------------------------------- uniforms

    @Test
    fun uniformsAreAppliedInPassOrder() {
        val sink = RecordingSink()
        val plan = planOf(
            pass(
                "exposure",
                uniforms = listOf("uInput" to UniformValue.Sampler2D(0), "uExposureStops" to UniformValue.Float1(1.5f))
            ),
            pass(
                "contrast",
                uniforms = listOf("uInput" to UniformValue.Sampler2D(0), "uContrast" to UniformValue.Float1(1.2f))
            )
        )

        plan.forEachUniform(sink)

        assertEquals(
            listOf(
                "exposure.uInput=Sampler2D(textureUnit=0)",
                "exposure.uExposureStops=Float1(value=1.5)",
                "contrast.uInput=Sampler2D(textureUnit=0)",
                "contrast.uContrast=Float1(value=1.2)"
            ),
            sink.events
        )
    }

    @Test
    fun uniformOrderWithinAPassIsDeclarationOrder() {
        // Two uniforms that interact (a size before the value indexed by it) must reach the program in
        // the order the pass declared them, which is why the uniform map is order-preserving.
        val sink = RecordingSink()
        val plan = planOf(
            pass(
                "lut",
                uniforms = listOf(
                    "uLutSize" to UniformValue.Int1(33),
                    "uStrength" to UniformValue.Float1(0.75f)
                )
            )
        )

        plan.forEachUniform(sink)

        assertEquals(
            listOf("lut.uLutSize=Int1(value=33)", "lut.uStrength=Float1(value=0.75)"),
            sink.events
        )
    }

    // ---------------------------------------------------------------- indices

    @Test
    fun stepsAddressTheOriginalPassList() {
        // RenderGraph finds the live ShaderPass by indexing the original list with passIndex, so the
        // indices must survive the disabled passes being dropped from the plan.
        val plan = planOf(
            pass("exposure"),
            pass("contrast", enabled = false),
            pass("lut")
        )

        assertEquals(listOf(0, 2), plan.steps.map { it.passIndex })
        assertEquals("exposure", plan.steps[0].pass.name)
        assertEquals("lut", plan.steps[1].pass.name)
    }

    // ---------------------------------------------------------------- invariants

    @Test
    fun aStepMayNotWriteTheSourceSlot() {
        val failure = assertThrows(IllegalArgumentException::class.java) {
            PassStep(
                passIndex = 0,
                pass = pass("exposure"),
                input = TargetSlot.B,
                output = TargetSlot.SOURCE
            )
        }
        assertTrue(failure.message.orEmpty().contains("cannot write the source"))
    }

    @Test
    fun aStepMayNotReadAndWriteTheSameSlot() {
        val failure = assertThrows(IllegalArgumentException::class.java) {
            PassStep(
                passIndex = 0,
                pass = pass("exposure"),
                input = TargetSlot.A,
                output = TargetSlot.A
            )
        }
        assertTrue(failure.message.orEmpty().contains("same slot"))
    }

    @Test
    fun aPassMustHaveAName() {
        val failure = assertThrows(IllegalArgumentException::class.java) {
            PassDescription("  ")
        }
        assertTrue(failure.message.orEmpty().contains("non-blank name"))
    }

    // ---------------------------------------------------------------- standard passes

    @Test
    fun standardPassesCarryTheUniformContractTheShadersExpect() {
        // The names here are the ones the .frag files declare. If a shader renames a uniform, this test
        // still passes but GlProgram.debugReport will list it as unresolved - which is the tripwire.
        val exposure = StandardPasses.exposure(exposureStops = 1.5f)
        assertEquals(StandardPasses.NAME_EXPOSURE, exposure.name)
        assertTrue(exposure.enabled)
        assertEquals(
            linkedMapOf(
                "uInput" to UniformValue.Sampler2D(0),
                "uExposureStops" to UniformValue.Float1(1.5f)
            ),
            exposure.uniforms
        )

        val contrast = StandardPasses.contrast(contrast = 1.25f)
        assertEquals(StandardPasses.NAME_CONTRAST, contrast.name)
        assertEquals(
            linkedMapOf(
                "uInput" to UniformValue.Sampler2D(0),
                "uContrast" to UniformValue.Float1(1.25f)
            ),
            contrast.uniforms
        )

        val lut = StandardPasses.lut(size = 33, strength = 0.6f, textureUnit = 1)
        assertEquals(StandardPasses.NAME_LUT, lut.name)
        assertEquals(
            linkedMapOf(
                "uInput" to UniformValue.Sampler2D(0),
                "uLut" to UniformValue.Sampler2D(1),
                "uLutSize" to UniformValue.Int1(33),
                "uStrength" to UniformValue.Float1(0.6f),
                "uDomainMin" to UniformValue.Float3(0f, 0f, 0f),
                "uDomainMax" to UniformValue.Float3(1f, 1f, 1f)
            ),
            lut.uniforms
        )
    }

    @Test
    fun aStandardLutPassRefusesADegenerateLattice() {
        val failure = assertThrows(IllegalArgumentException::class.java) {
            StandardPasses.lut(size = 1, strength = 1f, textureUnit = 1)
        }
        assertTrue(failure.message.orEmpty().contains("at least 2 nodes"))
    }

    @Test
    fun theThreeStandardPassesChainInTheOrderThePipelineNeeds() {
        // Exposure, then contrast, then the look: each one's maths assumes the previous one finished,
        // and the LUT in particular must see the already-graded image.
        val description = RenderGraphDescription(
            listOf(
                StandardPasses.exposure(exposureStops = 0.5f),
                StandardPasses.contrast(contrast = 1.1f),
                StandardPasses.lut(size = 33, strength = 1f, textureUnit = 1)
            )
        )

        val plan = description.plan()
        assertEquals(listOf("exposure", "contrast", "lut"), plan.passNames)
        assertEquals(TargetSlot.A, plan.result)
        assertFalse(plan.isEmpty)
    }
}
