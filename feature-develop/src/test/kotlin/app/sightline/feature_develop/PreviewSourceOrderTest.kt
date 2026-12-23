package app.sightline.feature_develop

import app.sightline.edit.recipe.EditRecipe
import app.sightline.edit.recipe.EffectsRecipe
import app.sightline.edit.recipe.GrainEffect
import app.sightline.edit.recipe.HalationEffect
import app.sightline.edit.recipe.LightRecipe
import app.sightline.edit.recipe.MotionEffect
import app.sightline.feature_develop.gl.PassUniforms
import app.sightline.feature_develop.panels.EffectAmount
import app.sightline.render.graph.StandardPasses
import app.sightline.render.graph.StandardPipeline
import app.sightline.render.graph.UniformValue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The two defects this screen shipped with, as properties a JVM can execute.
 *
 * ## Defect 1: the recipe was applied before the image existed
 *
 * `RenderHost.startNewContext` applied the recipe and recorded it as applied, and the source was
 * installed afterwards. `previewScale` and `imageSize` were therefore frozen at `1.0` and `(1, 1)`
 * until the user moved a control, because `submitRecipe` early-returns on an identical recipe and
 * nothing else could force a rewrite. Every pixel-denominated effect - grain cell size, halation and
 * glow radii, smear length - was computed for a 1x1 image, which for grain means no grain at all.
 *
 * The fix is in [PreviewPipeline.UniformApplication]: installing a source invalidates the applied
 * recipe, so the draw that follows re-maps it against the size that now exists. The first three tests
 * here fail on the old ordering: `aRecipeAppliedBeforeTheSourceArrivesIsReappliedWhenItArrives` is the
 * one that fails hardest, because with the invalidation removed the second `dueFor` returns null and
 * the uniforms keep the 1x1 numbers for the life of the screen.
 *
 * ## Defect 2: three sliders could not change a pixel by construction
 *
 * The curve, look and leak controls moved uniforms whose input is a placeholder texture - an identity
 * ramp, an identity LUT atlas, a transparent overlay - that nothing fills from the recipe. A pass that
 * samples an identity texture returns its input, so those three sliders were arithmetic with no
 * consequence. They are now off the screen, and the last three tests are the guard: every control the
 * Effects panel still draws moves a uniform its shader declares, none of them is attached to a
 * placeholder-texture pass, and the three dead effect fields are absent from the list the panel draws.
 *
 * What this file deliberately cannot cover: that the GL path actually writes those uniforms, and that
 * the picture on the glass changes. There is no EGL context on a JVM. That is the device's half of the
 * contract, and it is named in the report rather than pretended here.
 */
class PreviewSourceOrderTest {

    // ---------------------------------------------------------- the source's real size, in uniforms --

    @Test
    fun aFourThousandByThreeThousandSourceAtQuarterScaleReachesTheUniforms() {
        val application = PreviewPipeline.UniformApplication()
        application.sourceInstalled(geometry())
        val uniforms = requireUniforms(application.dueFor(grainyRecipe()), "the first source")

        assertEquals(
            "the preview scale must be the preview height over the source height",
            0.25f,
            requireGeometry(application).scale,
            0.0001f,
        )

        // The headline of the defect: (1, 1) is what the uniforms used to carry, and it is what every
        // pixel-denominated shader used as the size of the picture it was drawing.
        assertEquals(
            "uImageSize must be the preview's real pixel size, not the neutral 1x1",
            UniformValue.Float2(1000f, 750f),
            value(uniforms, StandardPipeline.NAME_GRAIN, StandardPipeline.UniformNames.IMAGE_SIZE),
        )
        assertEquals(
            "halation reads the same size",
            UniformValue.Float2(1000f, 750f),
            value(uniforms, StandardPipeline.NAME_HALATION, StandardPipeline.UniformNames.IMAGE_SIZE),
        )
        assertEquals(
            "motion reads the same size",
            UniformValue.Float2(1000f, 750f),
            value(uniforms, StandardPipeline.NAME_MOTION, StandardPipeline.UniformNames.IMAGE_SIZE),
        )

        // And the pixel-denominated values themselves are a quarter of what the same recipe maps to at
        // 1:1, which is the property the export depends on: a preview at a quarter of the height must
        // use a quarter of the pixels or the grain the user approves is four times too coarse.
        val fullSize = PreviewPipeline.toUniforms(
            recipe = grainyRecipe(),
            previewScale = 1f,
            imageSize = UniformValue.Float2(4000f, 3000f),
        )
        assertEquals(
            "the grain cell must shrink with the preview",
            float(fullSize, StandardPipeline.NAME_GRAIN, StandardPipeline.UniformNames.GRAIN_SIZE) * 0.25f,
            float(uniforms, StandardPipeline.NAME_GRAIN, StandardPipeline.UniformNames.GRAIN_SIZE),
            0.0001f,
        )
        assertEquals(
            "the halation radius must shrink with the preview",
            float(fullSize, StandardPipeline.NAME_HALATION, StandardPipeline.UniformNames.RADIUS) * 0.25f,
            float(uniforms, StandardPipeline.NAME_HALATION, StandardPipeline.UniformNames.RADIUS),
            0.0001f,
        )
        assertEquals(
            "the smear length must shrink with the preview",
            float(fullSize, StandardPipeline.NAME_MOTION, StandardPipeline.UniformNames.MOTION_LENGTH) *
                0.25f,
            float(uniforms, StandardPipeline.NAME_MOTION, StandardPipeline.UniformNames.MOTION_LENGTH),
            0.0001f,
        )
    }

    @Test
    fun aRecipeAppliedBeforeTheSourceArrivesIsReappliedWhenItArrives() {
        val application = PreviewPipeline.UniformApplication()
        val recipe = grainyRecipe()

        // The old order: the recipe is applied by the context, before any source exists. The numbers
        // are necessarily the neutral ones - there is nothing to derive a scale from.
        val beforeTheSource = requireUniforms(application.dueFor(recipe), "the pre-source application")
        assertEquals(
            "with no source there is no size to map for",
            UniformValue.Float2(1f, 1f),
            value(beforeTheSource, StandardPipeline.NAME_GRAIN, StandardPipeline.UniformNames.IMAGE_SIZE),
        )
        assertNull(
            "an identical recipe is not re-mapped on its own",
            application.dueFor(recipe),
        )

        // The source arrives. THIS is the fix: the applied recipe is invalidated, so the next frame
        // re-maps it. Without it this call returns null and the 1x1 uniforms stay on the programs
        // until the user happens to drag a slider.
        application.sourceInstalled(geometry())
        val afterTheSource = requireUniforms(application.dueFor(recipe), "the post-source re-application")

        assertEquals(
            "the recipe applied before the source must be re-mapped for the real size",
            UniformValue.Float2(1000f, 750f),
            value(afterTheSource, StandardPipeline.NAME_GRAIN, StandardPipeline.UniformNames.IMAGE_SIZE),
        )
        assertEquals(
            "and the recipe that is now applied is the same one, for the new geometry",
            recipe,
            application.appliedRecipe,
        )
        assertNotEquals(
            "the two mappings must not be the same numbers",
            PreviewPipeline.uniformDigest(beforeTheSource),
            PreviewPipeline.uniformDigest(afterTheSource),
        )
    }

    @Test
    fun aContextLossReappliesTheRecipeForTheGeometryThatSurvived() {
        val application = PreviewPipeline.UniformApplication()
        application.sourceInstalled(geometry())
        requireUniforms(application.dueFor(grainyRecipe()), "the first application")

        // The context died: the programs are new and every uniform in them is zero. The bitmap did
        // not die with it, so the geometry must survive the loss along with the recipe.
        application.forget()
        val afterTheLoss = requireUniforms(application.dueFor(grainyRecipe()), "the post-loss application")

        assertEquals(
            "the geometry is heap state and survives a context loss",
            UniformValue.Float2(1000f, 750f),
            value(afterTheLoss, StandardPipeline.NAME_GRAIN, StandardPipeline.UniformNames.IMAGE_SIZE),
        )
        assertEquals(0.25f, requireGeometry(application).scale, 0.0001f)
    }

    // ------------------------------------------------------------------ a changed slider still moves --

    @Test
    fun aChangedSliderStillProducesADifferentUniformDigest() {
        val application = PreviewPipeline.UniformApplication()
        application.sourceInstalled(geometry())
        val before = requireUniforms(
            application.dueFor(EditRecipe()),
            "the neutral recipe",
        )
        val after = requireUniforms(
            application.dueFor(EditRecipe(light = LightRecipe(exposure = 1f))),
            "one stop of exposure",
        )

        assertEquals(
            "one stop of exposure must reach the shader as one stop",
            1f,
            float(after, StandardPipeline.NAME_EXPOSURE, StandardPasses.UniformNames.EXPOSURE_STOPS),
            0f,
        )
        assertNotEquals(
            "a moved slider must change the numbers the shaders receive",
            PreviewPipeline.uniformDigest(before),
            PreviewPipeline.uniformDigest(after),
        )
    }

    // --------------------------------------------------- every control on screen can change a pixel --

    @Test
    fun everyControlOnScreenMovesAUniformItsShaderDeclares() {
        val declared = StandardPipeline.ordered().associate { pass -> pass.name to pass.uniforms.keys }
        assertTrue(
            "the pipeline must declare the passes the panel drives",
            declared.keys.containsAll(PreviewPipeline.EffectControl.entries.map { it.passName }),
        )

        for (control in PreviewPipeline.EffectControl.entries) {
            val declaredNames = declared[control.passName]
                ?: throw AssertionError("the pipeline declares no pass named '${control.passName}'")
            assertTrue(
                "'${control.label}' moves '${control.uniformName}', which pass '${control.passName}' " +
                    "does not declare - the shader would ignore it and the slider would be dead",
                declaredNames.contains(control.uniformName),
            )

            // The other half, and the one the reported bug failed: the uniform must actually move.
            val off = PreviewPipeline.toUniforms(
                recipe = EditRecipe(effects = control.amount.write(EffectsRecipe(), 0f)),
                previewScale = 1f,
            )
            val on = PreviewPipeline.toUniforms(
                recipe = EditRecipe(effects = control.amount.write(EffectsRecipe(), 1f)),
                previewScale = 1f,
            )
            assertNotEquals(
                "'${control.label}' is on screen but its uniform does not change between 0 and 1, " +
                    "so it cannot change a pixel",
                value(off, control.passName, control.uniformName),
                value(on, control.passName, control.uniformName),
            )
        }
    }

    @Test
    fun noControlOnScreenDrivesAPassWhoseTextureNothingFills() {
        for (control in PreviewPipeline.EffectControl.entries) {
            assertFalse(
                "'${control.label}' drives pass '${control.passName}', which samples a placeholder " +
                    "texture that nothing fills from the recipe - the pass would render its input back",
                PreviewPipeline.PLACEHOLDER_TEXTURE_PASSES.contains(control.passName),
            )
        }

        // The three passes the placeholder rule is about, named so a rename cannot quietly empty it.
        assertEquals(
            listOf(
                StandardPipeline.NAME_CURVES,
                StandardPipeline.NAME_LUT,
                StandardPipeline.NAME_OVERLAY,
            ),
            PreviewPipeline.PLACEHOLDER_TEXTURE_PASSES,
        )
    }

    @Test
    fun theEffectsWhoseTextureNothingFillsAreNotOnScreen() {
        val onScreen = PreviewPipeline.EffectControl.entries.map { control -> control.amount }.toSet()

        // The three fields that moved a uniform and no pixel: leak samples the transparent overlay,
        // scratches and dust have no pass at all.
        assertFalse(
            "the light leak reads the overlay artwork, which nothing fills, so it must not be on screen",
            onScreen.contains(EffectAmount.LEAK_AMOUNT),
        )
        assertFalse(
            "scratches have no pass, so the control must not be on screen",
            onScreen.contains(EffectAmount.SCRATCHES_AMOUNT),
        )
        assertFalse(
            "dust has no pass, so the control must not be on screen",
            onScreen.contains(EffectAmount.DUST_AMOUNT),
        )

        // ... and what is left is exactly the five effects that do reach a shader.
        assertEquals(
            setOf(
                EffectAmount.GRAIN_AMOUNT,
                EffectAmount.GRAIN_SIZE,
                EffectAmount.HALATION_AMOUNT,
                EffectAmount.GLOW_AMOUNT,
                EffectAmount.VIGNETTE_AMOUNT,
            ),
            onScreen,
        )
    }

    // ----------------------------------------------------------------------------------- helpers --

    /** 4000 x 3000 decoded to a 1000 x 750 preview: exactly a quarter on each axis. */
    private fun geometry(): PreviewPipeline.PreviewGeometry = PreviewPipeline.PreviewGeometry(
        previewWidth = 1000,
        previewHeight = 750,
        sourceWidth = 4000,
        sourceHeight = 3000,
    )

    /** A recipe whose pixel-denominated effects are all on, so their uniforms carry real numbers. */
    private fun grainyRecipe(): EditRecipe = EditRecipe(
        effects = EffectsRecipe(
            grain = GrainEffect(amount = 1f, size = 1f),
            halation = HalationEffect(amount = 1f, threshold = 0.5f, radius = 0.4f),
            motion = MotionEffect(amount = 1f, angle = 0f, length = 0.5f),
        ),
    )

    private fun requireGeometry(
        application: PreviewPipeline.UniformApplication,
    ): PreviewPipeline.PreviewGeometry {
        val geometry = application.geometry
        if (geometry == null) {
            throw AssertionError("the application recorded no geometry")
        }
        return geometry
    }

    private fun requireUniforms(
        uniforms: List<PassUniforms>?,
        description: String,
    ): List<PassUniforms> {
        if (uniforms == null) {
            throw AssertionError("$description produced no uniforms, so nothing was re-mapped")
        }
        return uniforms
    }

    private fun value(
        uniforms: List<PassUniforms>,
        passName: String,
        uniformName: String,
    ): UniformValue {
        val pass = uniforms.firstOrNull { it.passName == passName }
            ?: throw AssertionError("no uniforms were mapped for pass '$passName'")
        return pass.values[uniformName]
            ?: throw AssertionError("pass '$passName' was mapped without '$uniformName'")
    }

    private fun float(
        uniforms: List<PassUniforms>,
        passName: String,
        uniformName: String,
    ): Float {
        val uniform = value(uniforms, passName, uniformName)
        if (uniform !is UniformValue.Float1) {
            throw AssertionError("'$passName.$uniformName' is $uniform, not a single float")
        }
        return uniform.value
    }
}
