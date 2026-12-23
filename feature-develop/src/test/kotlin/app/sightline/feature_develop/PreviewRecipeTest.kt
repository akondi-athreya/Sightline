package app.sightline.feature_develop

import app.sightline.edit.recipe.EditRecipe
import app.sightline.edit.recipe.LightRecipe
import app.sightline.edit.recipe.LookRecipe
import app.sightline.feature_develop.gl.PassUniforms
import app.sightline.feature_develop.gl.RecipeUniforms
import app.sightline.feature_develop.gl.StandardPassFactory
import app.sightline.render.graph.StandardPipeline
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Test
import java.io.File

/**
 * The contract the preview depends on, asserted without a GPU.
 *
 * ## What this file is for
 *
 * The 0.9.7 report said, in the owner's words: "when I click on the picture ... and I am editing the
 * exposure or something, they are not working, but we are showing it". Two very different things can
 * produce that sentence, and they are separated by exactly one boundary:
 *
 *  1. the slider's value never becomes a *uniform* - a pure, arithmetic failure, and
 *  2. the uniform reaches a program that does not draw - a GL failure that only a device can show.
 *
 * Everything below the first boundary is decided by [PreviewPipeline.toUniforms] and
 * [RecipeUniforms], which are ordinary Kotlin, so this file executes them on a JVM and asserts the
 * property the picture actually depends on: **a non-identity recipe produces a non-empty uniform
 * list, and moving one control produces a different one.** If that ever stops being true, every
 * slider in the editor is dead for a reason a build machine can name - and if it is true (as it is),
 * the search moves to the GL half, which is what the trace events in `DevelopPreview` now record.
 *
 * ## Why it compares lists instead of reading values
 *
 * `UniformValue` belongs to the render graph and its shape is not this module's business. Every
 * assertion here is about *change*: two lists are equal or they are not. That survives a rename of
 * the payload types and still fails the day a mapping collapses a slider's range to a constant.
 *
 * ## What it cannot prove
 *
 * That a pixel changed. `glUseProgram`, `glUniform1f`, a framebuffer, a driver - none of that exists
 * here, and pretending otherwise would be the same kind of lie the bug report is about. The GL half
 * is what the device and the trace report are for; see the note at the end of this file.
 */
class PreviewRecipeTest {

    // ------------------------------------------------------------------------------- fixtures ----

    /** The neutral recipe: the state the editor opens in. */
    private val identity: EditRecipe = EditRecipe()

    /** A recipe with one light control moved, which is what a slider drag produces. */
    private fun withExposure(stops: Float): EditRecipe =
        EditRecipe(light = LightRecipe(exposure = stops))

    /** The uniforms the preview would write for [recipe], at the mapper's default scale. */
    private fun uniformsOf(recipe: EditRecipe): List<PassUniforms> =
        PreviewPipeline.toUniforms(recipe)

    /**
     * Every uniform name/value pair in [uniforms], flattened to `pass.uniform = value`.
     *
     * A flat, printable form so a failing assertion says *which* uniform changed rather than dumping
     * two nested lists.
     */
    private fun flat(uniforms: List<PassUniforms>): List<String> {
        val lines = ArrayList<String>()
        for (pass in uniforms) {
            for ((name, value) in pass.values) {
                lines.add(pass.passName + "." + name + " = " + value)
            }
        }
        return lines
    }

    // --------------------------------------------------------------------- the core contract ----

    /**
     * A non-identity recipe must produce uniforms for every pass in the pipeline.
     *
     * WHY THIS IS THE FIRST TEST: an empty or partial list means the passes exist and are never told
     * anything, which renders the *neutral* picture for any recipe - the exact symptom reported. It
     * also catches the inverse mistake: a mapper that returns one flat map would lose the fact that
     * several passes share a uniform name (`uAmount` means different things to `highlights.frag` and
     * `shadows.frag`).
     */
    @Test
    fun aNonIdentityRecipeProducesUniformsForEveryPass() {
        val uniforms = uniformsOf(withExposure(0.5f))

        assertEquals(
            "the mapper must produce one entry per pass in the pipeline, in pipeline order",
            StandardPipeline.ORDER,
            uniforms.map { it.passName },
        )
        assertTrue(
            "a non-identity recipe produced an empty uniform list, so no pass would be told anything",
            flat(uniforms).isNotEmpty(),
        )
        for (pass in uniforms) {
            assertTrue(
                "pass '${pass.passName}' was given no uniforms at all",
                pass.values.isNotEmpty(),
            )
        }
    }

    /**
     * Moving one slider must change the uniform list.
     *
     * This is the assertion that fails if a control is wired to nothing, clamped to a constant, or
     * mapped to a name the other slider also writes.
     */
    @Test
    fun changingExposureChangesTheUniforms() {
        val neutral = uniformsOf(identity)
        val brighter = uniformsOf(withExposure(0.5f))

        assertNotEquals(
            "dragging exposure to +0.5 must change what the shaders are told; it produced the " +
                "same uniform list as the identity, so the exposure slider is dead",
            flat(neutral),
            flat(brighter),
        )
    }

    /**
     * Every light control must move the uniform list on its own.
     *
     * WHY ALL NINE AND NOT JUST EXPOSURE: the report named exposure and said "or something", and a
     * panel where one row writes a field nobody reads is indistinguishable from a panel where all
     * nine do. Each field is moved alone, so a copy-paste slip that points two rows at one field
     * cannot hide behind the others.
     */
    @Test
    fun everyLightControlChangesTheUniformsOnItsOwn() {
        val neutral = flat(uniformsOf(identity))
        val fields: Map<String, LightRecipe> = mapOf(
            "exposure" to LightRecipe(exposure = 0.4f),
            "contrast" to LightRecipe(contrast = 0.4f),
            "highlights" to LightRecipe(highlights = 0.4f),
            "shadows" to LightRecipe(shadows = 0.4f),
            "whites" to LightRecipe(whites = 0.4f),
            "blacks" to LightRecipe(blacks = 0.4f),
            "fade" to LightRecipe(fade = 0.4f),
            "temperature" to LightRecipe(temperature = 0.4f),
            "tint" to LightRecipe(tint = 0.4f),
        )
        for ((name, light) in fields) {
            val moved = flat(uniformsOf(EditRecipe(light = light)))
            assertNotEquals(
                "the '$name' slider changed the recipe but not a single uniform",
                neutral,
                moved,
            )
        }
    }

    /**
     * Two different values of one control must produce two different uniform lists.
     *
     * WHY NOT JUST "differs from neutral": a mapping that saturates (or a clamp at the wrong bound)
     * makes the whole travel of a slider produce one output, and the control then works for the first
     * millimetre and does nothing for the rest. The pair below is inside the slider's own range.
     */
    @Test
    fun twoValuesOfOneControlProduceDifferentUniforms() {
        val low = flat(uniformsOf(withExposure(-0.5f)))
        val high = flat(uniformsOf(withExposure(0.5f)))

        assertNotEquals(
            "exposure -0.5 and +0.5 mapped to the same uniforms, so most of the slider's travel " +
                "would be invisible",
            low,
            high,
        )
    }

    /**
     * The identity recipe must still produce a full, neutral uniform list.
     *
     * WHY IT MATTERS EVEN THOUGH THE IDENTITY SKIPS GL: `Reset` returns to it while a surface may be
     * alive, and a program that has never been told `uContrast = 1` is at zero - which renders white,
     * not neutral. The list must exist and be complete; the *decision* not to draw it is
     * [PreviewPipeline.isIdentity]'s job, not the mapper's.
     */
    @Test
    fun theIdentityRecipeStillProducesACompleteNeutralUniformList() {
        val uniforms = uniformsOf(identity)

        assertEquals(StandardPipeline.ORDER, uniforms.map { it.passName })
        assertTrue("the neutral recipe produced no uniforms", flat(uniforms).isNotEmpty())
        assertTrue(
            "the neutral recipe must still be classified as the identity",
            PreviewPipeline.isIdentity(identity),
        )
    }

    // --------------------------------------------------------------------- the trace contract ----

    /**
     * The digest a session report carries must move when a slider moves, and stay still otherwise.
     *
     * WHY THIS IS PART OF THE SAME CONTRACT: the trace line `recipe.submitted` prints
     * [PreviewPipeline.uniformDigest], and its whole value is that two consecutive lines with the
     * same digest mean "the recipe changed and the pipeline did not". A digest that ignored values -
     * or one that differed for equal inputs - would make the next bug report unreadable in the same
     * way this one was.
     */
    @Test
    fun theUniformDigestChangesWithASliderAndIsStableForEqualRecipes() {
        val neutral = PreviewPipeline.uniformDigest(uniformsOf(identity))
        val brighter = PreviewPipeline.uniformDigest(uniformsOf(withExposure(0.5f)))

        assertNotEquals(
            "the uniform digest did not change when exposure did; a session report could not tell " +
                "a working slider from a dead one",
            neutral,
            brighter,
        )
        assertEquals(
            "the digest must be deterministic, or two reports of the same frame would disagree",
            neutral,
            PreviewPipeline.uniformDigest(uniformsOf(identity)),
        )
    }

    /**
     * The edit summary names the control the user moved, and says `none` when nothing moved.
     *
     * It is the other half of the same trace line: the digest says *that* the pipeline changed, the
     * summary says *what* changed - so a report can show "exposure=+0.50" beside the uniforms it
     * produced.
     */
    @Test
    fun theEditSummaryNamesTheControlThatMoved() {
        assertEquals(
            "an unedited recipe must summarise as 'none', or a report cannot tell a drag that " +
                "never arrived from one that did",
            "none",
            PreviewPipeline.editSummary(identity),
        )
        val summary = PreviewPipeline.editSummary(withExposure(0.5f))
        assertTrue(
            "the summary of an exposure change was '$summary', which does not name exposure",
            summary.contains("exposure="),
        )
        assertTrue(
            "the summary must carry the value, not just the field name, so a report shows how far " +
                "the slider moved; it was '$summary'",
            summary.contains("+0.50"),
        )
    }

    /** The GL decision must name the reason, because that is what the screen shows the user. */
    @Test
    fun theGlDecisionNamesWhyTheSurfaceIsOrIsNotBuilt() {
        assertEquals(
            "a device without GLES 3.0 must skip the GL path whatever the recipe says",
            "skipped:no-gles3",
            PreviewPipeline.glDecision(withExposure(0.5f), glAvailable = false),
        )
        assertEquals(
            "an unedited recipe must not spin up a context",
            "skipped:identity",
            PreviewPipeline.glDecision(identity, glAvailable = true),
        )
        assertEquals(
            "an edit on a capable device must take the GL path",
            "render",
            PreviewPipeline.glDecision(withExposure(0.5f), glAvailable = true),
        )
        assertFalse(
            "the decision and the predicate must agree, or the screen branches on one and reports " +
                "the other",
            PreviewPipeline.shouldRenderThroughGl(withExposure(0.5f), glAvailable = false),
        )
    }

    // --------------------------------------------------------------- the shader name contract ----

    /**
     * Every uniform the mapper writes must be declared by the shader that reads it.
     *
     * WHY THIS IS THE TEST THAT COULD HAVE FOUND THE REPORTED BUG BY ITSELF: the recipe's uniforms
     * are set at draw time, long after the pass plan is validated. A name spelled `uContrast` in
     * Kotlin and `uContrasts` in GLSL is not a compile error, not a link error and not a GL error -
     * `glGetUniformLocation` returns -1, the write is dropped, and the slider that drives it moves
     * while the picture does not. Nothing else in the project compares the two sides: `PassPlanTest`
     * checks the *samplers* a pass is built with, not the values the recipe writes.
     *
     * Skipped when the shader files are not beside the working directory (a bare unit-test run), for
     * the same reason `PassPlanTest` skips its on-disk check.
     */
    @Test
    fun everyRecipeUniformIsDeclaredByTheShaderThatReadsIt() {
        val directory = shaderDirectory()
        Assume.assumeTrue("no assets/shaders directory in this working directory", directory != null)
        val assets = directory ?: return

        val factory = StandardPassFactory { name ->
            val file = File(assets, name)
            if (file.isFile) file.readText() else ""
        }
        val undeclared = factory.undeclaredUniforms()

        assertEquals(
            "these uniforms are written by the recipe mapper but not declared by the shader that " +
                "should read them, so the controls that drive them do nothing: " + undeclared,
            emptyList<String>(),
            undeclared,
        )
    }

    /**
     * The mapper and the pass plan must name the same passes.
     *
     * WHY: a uniform list for a pass the plan does not build is silently skipped by the host
     * (`passesByName[name] ?: continue`), so every control belonging to that pass would be dead with
     * no error anywhere.
     */
    @Test
    fun theMapperAndThePlanNameTheSamePasses() {
        val plan = StandardPassFactory { "// stub" }.plan().map { it.passName }
        val mapped = RecipeUniforms.uniformsFor(
            recipe = EditRecipe(look = LookRecipe(id = "probe", strength = 1f)),
            previewScale = 1f,
        ).map { it.passName }

        assertEquals(
            "the recipe mapper and the pass plan disagree about which passes exist; the host skips " +
                "any uniform list whose pass it cannot find",
            plan,
            mapped,
        )
    }

    // --------------------------------------------------------------------------------- helpers ----

    /** The module's asset directory, or null when this run has no assets beside it. */
    private fun shaderDirectory(): File? {
        val candidates = listOf(
            File("src/main/assets/shaders"),
            File("render/src/main/assets/shaders"),
            File("../render/src/main/assets/shaders"),
        )
        return candidates.firstOrNull { it.isDirectory }
    }
}

/*
 * WHAT ONLY A DEVICE CAN PROVE
 *
 * Everything above is the boundary between "the recipe reached the pipeline" and "the GPU drew it".
 * The other side of that boundary cannot be executed here and is not claimed to be:
 *
 *  - that the EGL context is created at all, and that `onSurfaceCreated` runs (a context that fails
 *    on a device that reports GLES 3.0 fails with no callback and no log line);
 *  - that the seventeen programs compile and link on that driver, and that the `RGBA16F` ping-pong
 *    targets are colour-renderable there (they need EXT_color_buffer_half_float on some GPUs);
 *  - that `glUniform1f` on a resolved location actually changes the frame - which is what
 *    `gl.first_frame` and the per-submission `recipe.submitted` digests in the trace exist to show;
 *  - that the `GLSurfaceView` is composited where the layout put it (a `SurfaceView` punches a hole
 *    in the window, and this project has already met an OEM build that misplaced it);
 *  - and, above all, that a slider drag changes the picture within one frame.
 *
 * The instrument for that half is the trace, not this file: `develop` now records whether GL was
 * wanted and why, whether a host was built, how long the first frame took, whether the surface went
 * silent and whether the one retry recovered it, and - per submission - what the user edited and the
 * digest of the uniforms it produced. A session report built from those lines can answer the question
 * this bug report could not.
 */
