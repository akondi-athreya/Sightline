package app.sightline.feature_develop

import app.sightline.edit.recipe.Calibration
import app.sightline.edit.recipe.ColorRecipe
import app.sightline.edit.recipe.CropRecipe
import app.sightline.edit.recipe.CurvePoint
import app.sightline.edit.recipe.CurveSet
import app.sightline.edit.recipe.DateStamp
import app.sightline.edit.recipe.EditRecipe
import app.sightline.edit.recipe.EffectsRecipe
import app.sightline.edit.recipe.FrameRecipe
import app.sightline.edit.recipe.GlowEffect
import app.sightline.edit.recipe.GradeBand
import app.sightline.edit.recipe.Grading
import app.sightline.edit.recipe.GrainEffect
import app.sightline.edit.recipe.HalationEffect
import app.sightline.edit.recipe.HslBand
import app.sightline.edit.recipe.HslMixer
import app.sightline.edit.recipe.LeakEffect
import app.sightline.edit.recipe.LightRecipe
import app.sightline.edit.recipe.LookRecipe
import app.sightline.edit.recipe.MotionEffect
import app.sightline.edit.recipe.ShotMeta
import app.sightline.edit.recipe.TextureEffect
import app.sightline.edit.recipe.VignetteEffect
import app.sightline.feature_develop.gl.PassUniforms
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The tests for [PreviewPipeline].
 *
 * These are JVM tests with no Android, no Robolectric and no device: [PreviewPipeline] is pure, so
 * the three decisions that made the editor silently not work - what reaches a shader, when the GL
 * path is worth taking, and when a re-render is actually needed - are executed here rather than
 * reasoned about.
 *
 * They deliberately never look inside a uniform's payload. `UniformValue` belongs to the render
 * graph, its shape is not this file's business, and a test that asserted on `Float1.value` would
 * break the day that type is renamed. Instead the clamping is proven by *equivalence*: the uniforms
 * for an out-of-range recipe must be the uniforms for the clamped one, and the uniforms for a NaN
 * must be the uniforms for the neutral recipe. That is the property the shader actually cares
 * about, and it holds whatever `UniformValue` looks like.
 */
class PreviewPipelineTest {

    // ------------------------------------------------------------------------------ identity ----

    @Test
    fun defaultRecipeIsIdentity() {
        assertTrue(
            "A fresh EditRecipe must be the identity: it is what a just-taken photo carries",
            PreviewPipeline.isIdentity(EditRecipe()),
        )
    }

    @Test
    fun identityIsFalseWhenAnyPixelAffectingFieldMoves() {
        val mutations = pixelMutations()
        assertTrue(
            "The mutation table has shrunk to ${mutations.size} entries; it is supposed to cover " +
                "every field that can change a pixel",
            mutations.size >= 60,
        )
        for ((label, recipe) in mutations) {
            assertFalse("isIdentity was true after '$label'", PreviewPipeline.isIdentity(recipe))
        }
    }

    @Test
    fun identityIgnoresCaptureMetadata() {
        val withMetadata = EditRecipe(
            meta = ShotMeta(
                capturedAt = "2026-12-21T09:15:00+05:30",
                iso = 400,
                shutter = "1/125",
                fNumber = 1.8f,
                focalLengthMm = 26f,
                lens = "wide",
                device = "Sightline Test Device",
            )
        )
        assertTrue(
            "Metadata describes the photograph, not an edit; a real capture always carries it, so " +
                "counting it as an edit would disable the bitmap shortcut for every photo",
            PreviewPipeline.isIdentity(withMetadata),
        )
    }

    @Test
    fun identityIsTrueForAnExplicitlyEmptyLookAndCrop() {
        val recipe = EditRecipe(
            look = LookRecipe(id = PreviewPipeline.NO_LOOK_ID, strength = 1f),
            crop = CropRecipe(x = 0f, y = 0f, w = 1f, h = 1f, aspect = "3:4", rotationQuarterTurns = 0),
        )
        assertTrue(PreviewPipeline.isIdentity(recipe))
    }

    // ------------------------------------------------------------------------------ renderKey ----

    @Test
    fun renderKeyIsEqualForEqualRecipes() {
        val first = editedRecipe()
        val second = editedRecipe()
        assertEquals(first, second)
        assertEquals(
            "Two equal recipes must key the same or the preview would re-render for no reason",
            PreviewPipeline.renderKey(first),
            PreviewPipeline.renderKey(second),
        )
    }

    @Test
    fun renderKeyIsStableAcrossRepeatedCalls() {
        val recipe = editedRecipe()
        val key = PreviewPipeline.renderKey(recipe)
        repeat(4) {
            assertEquals(key, PreviewPipeline.renderKey(recipe))
        }
    }

    @Test
    fun renderKeyChangesForEveryPixelAffectingField() {
        val base = PreviewPipeline.renderKey(EditRecipe())
        for ((label, recipe) in pixelMutations()) {
            assertFalse(
                "renderKey did not change after '$label', so the preview would keep showing the " +
                    "previous frame",
                base == PreviewPipeline.renderKey(recipe),
            )
        }
    }

    @Test
    fun renderKeyIgnoresMetadata() {
        val base = EditRecipe()
        val withMetadata = base.copy(meta = ShotMeta(capturedAt = "2026-12-21T09:15:00+05:30"))
        assertEquals(
            "Metadata cannot change a pixel, so changing it must not cost a frame",
            PreviewPipeline.renderKey(base),
            PreviewPipeline.renderKey(withMetadata),
        )
    }

    @Test
    fun renderKeySeparatesEveryMutatedRecipe() {
        val keys = pixelMutations().map { (_, recipe) -> PreviewPipeline.renderKey(recipe) }
        assertEquals(
            "Two different single-field edits produced the same 64-bit key",
            keys.size,
            keys.toSet().size,
        )
    }

    // ------------------------------------------------------------------------------ sanitize ----

    @Test
    fun sanitizeClampsExposureBeyondItsRange() {
        for (value in listOf(5f, 12f, 1_000_000f, Float.MAX_VALUE)) {
            val exposure = PreviewPipeline.sanitize(
                EditRecipe(light = LightRecipe(exposure = value))
            ).light.exposure
            assertEquals(
                "Exposure $value must land on the shader's ceiling",
                PreviewPipeline.MAX_EXPOSURE_STOPS,
                exposure,
                0f,
            )
        }
        for (value in listOf(-5f, -12f, -1_000_000f, -Float.MAX_VALUE)) {
            val exposure = PreviewPipeline.sanitize(
                EditRecipe(light = LightRecipe(exposure = value))
            ).light.exposure
            assertEquals(
                "Exposure $value must land on the shader's floor",
                -PreviewPipeline.MAX_EXPOSURE_STOPS,
                exposure,
                0f,
            )
        }
    }

    @Test
    fun sanitizeClampsEveryLightAmount() {
        val hot = EditRecipe(
            light = LightRecipe(
                exposure = 0.5f,
                contrast = 9f,
                highlights = -9f,
                shadows = 9f,
                whites = -9f,
                blacks = 9f,
                fade = 9f,
                temperature = -9f,
                tint = 9f,
            )
        )
        val light = PreviewPipeline.sanitize(hot).light
        assertEquals(1f, light.contrast, 0f)
        assertEquals(-1f, light.highlights, 0f)
        assertEquals(1f, light.shadows, 0f)
        assertEquals(-1f, light.whites, 0f)
        assertEquals(1f, light.blacks, 0f)
        assertEquals(1f, light.fade, 0f)
        assertEquals(-1f, light.temperature, 0f)
        assertEquals(1f, light.tint, 0f)
        assertEquals("A value already in range must survive untouched", 0.5f, light.exposure, 0f)
    }

    @Test
    fun sanitizeClampsEffectAmountsRadiiAndAngles() {
        val recipe = EditRecipe(
            effects = EffectsRecipe(
                grain = GrainEffect(amount = 4f, size = -3f, seed = 7),
                halation = HalationEffect(amount = 4f, radius = 9f, threshold = -1f),
                glow = GlowEffect(amount = -4f, radius = 12f),
                leak = LeakEffect(amount = 3f, hue = 4f, seed = 2),
                scratches = TextureEffect(amount = -1f, seed = 3),
                dust = TextureEffect(amount = 8f, seed = 4),
                motion = MotionEffect(amount = 2f, angle = 1000f, length = -2f),
                vignette = VignetteEffect(amount = 2f, radius = 5f, feather = -1f),
            )
        )
        val effects = PreviewPipeline.sanitize(recipe).effects
        assertEquals(1f, effects.grain.amount, 0f)
        assertEquals(0f, effects.grain.size, 0f)
        assertEquals(7, effects.grain.seed)
        assertEquals(1f, effects.halation.amount, 0f)
        assertEquals(1f, effects.halation.radius, 0f)
        assertEquals(0f, effects.halation.threshold, 0f)
        assertEquals(0f, effects.glow.amount, 0f)
        assertEquals(1f, effects.glow.radius, 0f)
        assertEquals(1f, effects.leak.amount, 0f)
        assertEquals(1f, effects.leak.hue, 0f)
        assertEquals(0f, effects.scratches.amount, 0f)
        assertEquals(1f, effects.dust.amount, 0f)
        assertEquals(1f, effects.motion.amount, 0f)
        assertEquals(PreviewPipeline.MAX_MOTION_ANGLE_DEGREES, effects.motion.angle, 0f)
        assertEquals(0f, effects.motion.length, 0f)
        assertEquals(1f, effects.vignette.amount, 0f)
        assertEquals(1f, effects.vignette.radius, 0f)
        assertEquals(0f, effects.vignette.feather, 0f)
    }

    @Test
    fun sanitizeTurnsNaNIntoTheNeutralValue() {
        val recipe = EditRecipe(
            look = LookRecipe(id = "kodak", strength = Float.NaN),
            crop = CropRecipe(x = Float.NaN, y = Float.NaN, w = Float.NaN, h = Float.NaN),
            light = LightRecipe(
                exposure = Float.NaN,
                contrast = Float.NaN,
                highlights = Float.NaN,
                shadows = Float.NaN,
                whites = Float.NaN,
                blacks = Float.NaN,
                fade = Float.NaN,
                temperature = Float.NaN,
                tint = Float.NaN,
            ),
            effects = EffectsRecipe(
                grain = GrainEffect(amount = Float.NaN, size = Float.NaN, seed = 1),
                halation = HalationEffect(
                    amount = Float.NaN,
                    radius = Float.NaN,
                    threshold = Float.NaN,
                ),
                glow = GlowEffect(amount = Float.NaN, radius = Float.NaN),
                motion = MotionEffect(amount = Float.NaN, angle = Float.NaN, length = Float.NaN),
                vignette = VignetteEffect(
                    amount = Float.NaN,
                    radius = Float.NaN,
                    feather = Float.NaN,
                ),
            ),
            frame = FrameRecipe(margin = Float.NaN),
        )
        val safe = PreviewPipeline.sanitize(recipe)
        val defaults = EditRecipe()

        // A NaN becomes what an untouched control holds - not the nearest bound. Sending a corrupt
        // exposure to +4 stops would show a blown frame the user never asked for.
        assertEquals(defaults.light.exposure, safe.light.exposure, 0f)
        assertEquals(defaults.light.contrast, safe.light.contrast, 0f)
        assertEquals(defaults.light.highlights, safe.light.highlights, 0f)
        assertEquals(defaults.light.shadows, safe.light.shadows, 0f)
        assertEquals(defaults.light.whites, safe.light.whites, 0f)
        assertEquals(defaults.light.blacks, safe.light.blacks, 0f)
        assertEquals(defaults.light.fade, safe.light.fade, 0f)
        assertEquals(defaults.light.temperature, safe.light.temperature, 0f)
        assertEquals(defaults.light.tint, safe.light.tint, 0f)
        assertEquals(defaults.look.strength, safe.look.strength, 0f)
        assertEquals("The look id is a string and must not be replaced", "kodak", safe.look.id)
        assertEquals(defaults.crop.x, safe.crop.x, 0f)
        assertEquals(defaults.crop.w, safe.crop.w, 0f)
        assertEquals(defaults.effects.grain.amount, safe.effects.grain.amount, 0f)
        assertEquals(defaults.effects.grain.size, safe.effects.grain.size, 0f)
        assertEquals(defaults.effects.halation.radius, safe.effects.halation.radius, 0f)
        assertEquals(defaults.effects.halation.threshold, safe.effects.halation.threshold, 0f)
        assertEquals(defaults.effects.glow.radius, safe.effects.glow.radius, 0f)
        assertEquals(defaults.effects.motion.angle, safe.effects.motion.angle, 0f)
        assertEquals(defaults.effects.vignette.radius, safe.effects.vignette.radius, 0f)
        assertEquals(defaults.effects.vignette.feather, safe.effects.vignette.feather, 0f)
        assertEquals(defaults.frame.margin, safe.frame.margin, 0f)
    }

    @Test
    fun sanitizeTurnsInfinityIntoTheNeutralValue() {
        val safe = PreviewPipeline.sanitize(
            EditRecipe(light = LightRecipe(exposure = Float.POSITIVE_INFINITY))
        )
        assertEquals(0f, safe.light.exposure, 0f)
        val negative = PreviewPipeline.sanitize(
            EditRecipe(light = LightRecipe(contrast = Float.NEGATIVE_INFINITY))
        )
        assertEquals(0f, negative.light.contrast, 0f)
    }

    @Test
    fun sanitizeProducesNoNonFiniteValueAnywhere() {
        val hostile = EditRecipe(
            light = LightRecipe(exposure = Float.NaN, contrast = Float.NEGATIVE_INFINITY),
            color = ColorRecipe(
                hsl = HslMixer(red = HslBand(h = Float.NaN, s = Float.POSITIVE_INFINITY, l = 40f)),
                curves = CurveSet(
                    rgb = listOf(CurvePoint(Float.NaN, 0.5f), CurvePoint(2f, -3f)),
                ),
                grading = Grading(shadows = GradeBand(h = Float.NaN, s = 5f, l = -5f)),
                calibration = Calibration(redPrimary = Float.NaN),
            ),
            effects = EffectsRecipe(
                motion = MotionEffect(angle = Float.POSITIVE_INFINITY),
                vignette = VignetteEffect(radius = Float.NaN, feather = 3f),
            ),
        )
        val safe = PreviewPipeline.sanitize(hostile)

        val values = mutableListOf<Float>()
        values.add(safe.light.exposure)
        values.add(safe.light.contrast)
        values.add(safe.color.hsl.red.h)
        values.add(safe.color.hsl.red.s)
        values.add(safe.color.hsl.red.l)
        values.add(safe.color.grading.shadows.h)
        values.add(safe.color.grading.shadows.s)
        values.add(safe.color.grading.shadows.l)
        values.add(safe.color.calibration.redPrimary)
        values.add(safe.effects.motion.angle)
        values.add(safe.effects.vignette.radius)
        values.add(safe.effects.vignette.feather)
        for (point in safe.color.curves.rgb) {
            values.add(point.x)
            values.add(point.y)
        }
        for (value in values) {
            assertFalse("A non-finite value survived sanitize: $value", value.isNaN())
            assertFalse("A non-finite value survived sanitize: $value", value.isInfinite())
        }
        // An infinity becomes the neutral value, exactly as a NaN does; a merely out-of-range
        // number is clamped to the nearest bound instead. The two are different failures.
        assertEquals(0f, safe.color.hsl.red.s, 0f)
        assertEquals(1f, safe.color.hsl.red.l, 0f)
        assertEquals(1f, safe.color.grading.shadows.s, 0f)
        assertEquals(0f, safe.color.grading.shadows.l, 0f)
        assertEquals(1f, safe.effects.vignette.feather, 0f)
    }

    @Test
    fun sanitizeNormalisesTheLookIdAndTheRotation() {
        val blank = PreviewPipeline.sanitize(EditRecipe(look = LookRecipe(id = "")))
        assertEquals(PreviewPipeline.NO_LOOK_ID, blank.look.id)

        val whitespace = PreviewPipeline.sanitize(EditRecipe(look = LookRecipe(id = "   ")))
        assertEquals(PreviewPipeline.NO_LOOK_ID, whitespace.look.id)

        val kept = PreviewPipeline.sanitize(EditRecipe(look = LookRecipe(id = "portra")))
        assertEquals("portra", kept.look.id)

        assertEquals(
            1,
            PreviewPipeline.sanitize(
                EditRecipe(crop = CropRecipe(rotationQuarterTurns = 5))
            ).crop.rotationQuarterTurns,
        )
        assertEquals(
            3,
            PreviewPipeline.sanitize(
                EditRecipe(crop = CropRecipe(rotationQuarterTurns = -1))
            ).crop.rotationQuarterTurns,
        )
    }

    @Test
    fun sanitizeIsIdempotent() {
        val once = PreviewPipeline.sanitize(editedRecipe())
        val twice = PreviewPipeline.sanitize(once)
        assertEquals("sanitize must be a projection, not a transformation", once, twice)
    }

    @Test
    fun sanitizeKeepsCurveOrderAndEmptiness() {
        val ordered = listOf(CurvePoint(1f, 0.9f), CurvePoint(0.2f, 0.1f), CurvePoint(0.5f, 0.6f))
        val safe = PreviewPipeline.sanitize(
            EditRecipe(color = ColorRecipe(curves = CurveSet(rgb = ordered, r = emptyList())))
        )
        assertEquals(ordered, safe.color.curves.rgb)
        assertTrue(
            "An explicitly cleared curve must stay cleared; CurveSet treats it as a distinct state",
            safe.color.curves.r.isEmpty(),
        )
    }

    // ------------------------------------------------------------------------------ uniforms ----

    @Test
    fun uniformsAreIdenticalForAnOutOfRangeRecipeAndItsClampedForm() {
        val beyond = EditRecipe(light = LightRecipe(exposure = 12f, contrast = 9f))
        val atBound = EditRecipe(
            light = LightRecipe(
                exposure = PreviewPipeline.MAX_EXPOSURE_STOPS,
                contrast = 1f,
            )
        )
        assertEquals(
            "Clamping must happen before the mapping, or the shader sees a value its own clamp " +
                "would have to fix",
            PreviewPipeline.toUniforms(atBound),
            PreviewPipeline.toUniforms(beyond),
        )
    }

    @Test
    fun uniformsForANaNRecipeAreTheUniformsOfTheNeutralRecipe() {
        val corrupted = EditRecipe(light = LightRecipe(exposure = Float.NaN, contrast = Float.NaN))
        assertEquals(
            PreviewPipeline.toUniforms(EditRecipe()),
            PreviewPipeline.toUniforms(corrupted),
        )
    }

    @Test
    fun anAbsentLookMapsToTheIdentityLut() {
        val untouched = PreviewPipeline.toUniforms(EditRecipe())
        val blankLook = PreviewPipeline.toUniforms(EditRecipe(look = LookRecipe(id = "")))
        val explicitNone = PreviewPipeline.toUniforms(
            EditRecipe(look = LookRecipe(id = PreviewPipeline.NO_LOOK_ID, strength = 1f))
        )
        assertEquals(untouched, blankLook)
        assertEquals(untouched, explicitNone)
    }

    @Test
    fun uniformsAreDeterministic() {
        val recipe = editedRecipe()
        val first: List<PassUniforms> = PreviewPipeline.toUniforms(recipe, previewScale = 0.25f)
        val second: List<PassUniforms> = PreviewPipeline.toUniforms(recipe, previewScale = 0.25f)
        assertEquals(first, second)
        assertEquals(first.size, second.size)
    }

    @Test
    fun everyPassCarriesAtLeastOneUniformAndAName() {
        val uniforms = PreviewPipeline.toUniforms(editedRecipe(), previewScale = 0.5f)
        assertTrue("The pipeline maps more than a handful of passes", uniforms.size >= 10)
        for (pass in uniforms) {
            assertTrue("A pass was mapped with an empty name", pass.passName.isNotBlank())
            assertTrue(
                "Pass '${pass.passName}' was mapped with no uniforms, so it can never change",
                pass.values.isNotEmpty(),
            )
        }
    }

    @Test
    fun aNonFinitePreviewScaleCannotReachTheUniforms() {
        val recipe = editedRecipe()
        val sane = PreviewPipeline.toUniforms(recipe, previewScale = 0.5f)
        val neutralScale = PreviewPipeline.toUniforms(recipe, previewScale = 1f)
        assertEquals(
            PreviewPipeline.toUniforms(recipe, previewScale = 1f),
            PreviewPipeline.toUniforms(recipe, previewScale = Float.NaN),
        )
        assertFalse(sane == neutralScale)
    }

    // -------------------------------------------------------------------------- preview policy ----

    @Test
    fun anUneditedPhotoSkipsGlEvenWhenItIsAvailable() {
        assertFalse(
            PreviewPipeline.shouldRenderThroughGl(EditRecipe(), glAvailable = true),
        )
        assertTrue(
            PreviewPipeline.shouldRenderThroughGl(editedRecipe(), glAvailable = true),
        )
        assertFalse(
            "With no GL surface there is nothing to render through",
            PreviewPipeline.shouldRenderThroughGl(editedRecipe(), glAvailable = false),
        )
    }

    @Test
    fun previewScaleFallsBackToOneForAnUnreadableSource() {
        assertEquals(1f, PreviewPipeline.previewScaleFor(0, 0, 1080, 810), 0f)
        assertEquals(1f, PreviewPipeline.previewScaleFor(-1, -1, 1080, 810), 0f)
        assertEquals(1f, PreviewPipeline.previewScaleFor(4000, 3000, 1080, 0), 0f)
        assertEquals(
            0.25f,
            PreviewPipeline.previewScaleFor(4000, 3000, 1000, 750),
            0.0001f,
        )
        assertEquals(
            "An absurd scale is clamped, not passed through",
            PreviewPipeline.MAX_PREVIEW_SCALE,
            PreviewPipeline.previewScaleFor(100, 10, 1000, 1000),
            0f,
        )
    }

    // -------------------------------------------------------------------------- save honesty ----

    @Test
    fun theSaveNoticeIsOnlyShownForAnEditedPhoto() {
        assertNull(
            "Saving the original when nothing was edited is not a lie",
            PreviewPipeline.saveNotice(edited = false),
        )
        // The save applies the look now, so an edited photo on a capable device needs NO notice.
        assertNull(
            "The save applies the look, so there is nothing to warn about",
            PreviewPipeline.saveNotice(edited = true, exportAvailable = true),
        )
        // A device that cannot render at full size must still say so, and say it in one line.
        val notice = PreviewPipeline.saveNotice(edited = true, exportAvailable = false)
        assertNotNull(
            "A device that cannot render the edit at full size must say the save keeps the original",
            notice,
        )
        val text: String = notice ?: ""
        assertTrue("The notice must say something", text.isNotBlank())
        assertFalse(
            "The notice must be one line; it is not a paragraph",
            text.contains("\n"),
        )
    }

    @Test
    fun theSaveFlagMatchesWhetherANoticeIsNeeded() {
        if (PreviewPipeline.SAVE_RENDERS_THE_LOOK) {
            assertNull(
                "Once the exporter renders the look, the disclosure must disappear with it",
                PreviewPipeline.saveNotice(edited = true),
            )
        } else {
            assertEquals(PreviewPipeline.SAVE_NOTICE, PreviewPipeline.saveNotice(edited = true))
        }
    }

    // -------------------------------------------------------------------------------- helpers ----

    /** A recipe with something moved in every section, used wherever "an edit" is needed. */
    private fun editedRecipe(): EditRecipe = EditRecipe(
        crop = CropRecipe(x = 0.1f, y = 0.1f, w = 0.8f, h = 0.8f, aspect = "1:1"),
        look = LookRecipe(id = "portra", strength = 0.6f),
        light = LightRecipe(
            exposure = 0.4f,
            contrast = 0.3f,
            highlights = -0.2f,
            shadows = 0.2f,
            whites = 0.1f,
            blacks = -0.1f,
            fade = 0.15f,
            temperature = 0.25f,
            tint = -0.1f,
        ),
        color = ColorRecipe(
            hsl = HslMixer(blue = HslBand(h = 0.1f, s = 0.2f, l = -0.1f)),
            curves = CurveSet(
                rgb = listOf(CurvePoint(0f, 0f), CurvePoint(0.5f, 0.6f), CurvePoint(1f, 1f)),
            ),
            grading = Grading(shadows = GradeBand(h = 0.6f, s = 0.2f, l = 0.1f)),
            calibration = Calibration(redPrimary = 0.1f),
        ),
        effects = EffectsRecipe(
            grain = GrainEffect(amount = 0.3f, size = 0.6f, seed = 11),
            halation = HalationEffect(amount = 0.2f, radius = 0.5f, threshold = 0.8f),
            glow = GlowEffect(amount = 0.2f, radius = 0.4f),
            leak = LeakEffect(amount = 0.2f, hue = 0.3f, seed = 5),
            scratches = TextureEffect(amount = 0.1f, seed = 6),
            dust = TextureEffect(amount = 0.1f, seed = 7),
            motion = MotionEffect(amount = 0.2f, angle = 45f, length = 0.3f),
            vignette = VignetteEffect(amount = 0.3f, radius = 0.5f, feather = 0.5f),
        ),
        frame = FrameRecipe(
            id = "film",
            margin = 0.08f,
            dateStamp = DateStamp(enabled = true, font = "sans", format = "dd MMM yyyy"),
        ),
        meta = ShotMeta(capturedAt = "2026-12-21T09:15:00+05:30"),
    )

    /**
     * One single-field change per field that can alter a pixel, each from the identity recipe.
     *
     * The point of the table is coverage, not elegance: a field that is missing here is a field
     * whose change could silently fail to re-render or to leave the identity path. The size of the
     * table is asserted in [identityIsFalseWhenAnyPixelAffectingFieldMoves] so a deletion is caught.
     */
    private fun pixelMutations(): List<Pair<String, EditRecipe>> {
        val base = EditRecipe()
        val mutations = mutableListOf<Pair<String, EditRecipe>>()

        // Crop geometry and the frame: geometry, not a colour pass, but still a change to the shot.
        mutations.add("crop.x" to base.copy(crop = CropRecipe(x = 0.1f)))
        mutations.add("crop.y" to base.copy(crop = CropRecipe(y = 0.1f)))
        mutations.add("crop.w" to base.copy(crop = CropRecipe(w = 0.5f)))
        mutations.add("crop.h" to base.copy(crop = CropRecipe(h = 0.5f)))
        mutations.add("crop.aspect" to base.copy(crop = CropRecipe(aspect = "1:1")))
        mutations.add("crop.rotation" to base.copy(crop = CropRecipe(rotationQuarterTurns = 1)))

        // Look.
        mutations.add("look.id" to base.copy(look = LookRecipe(id = "portra")))
        mutations.add("look.strength" to base.copy(look = LookRecipe(id = "portra", strength = 0.5f)))

        // The nine light controls.
        mutations.add("light.exposure" to base.copy(light = LightRecipe(exposure = 0.5f)))
        mutations.add("light.contrast" to base.copy(light = LightRecipe(contrast = 0.5f)))
        mutations.add("light.highlights" to base.copy(light = LightRecipe(highlights = -0.5f)))
        mutations.add("light.shadows" to base.copy(light = LightRecipe(shadows = 0.5f)))
        mutations.add("light.whites" to base.copy(light = LightRecipe(whites = 0.5f)))
        mutations.add("light.blacks" to base.copy(light = LightRecipe(blacks = -0.5f)))
        mutations.add("light.fade" to base.copy(light = LightRecipe(fade = 0.5f)))
        mutations.add("light.temperature" to base.copy(light = LightRecipe(temperature = 0.5f)))
        mutations.add("light.tint" to base.copy(light = LightRecipe(tint = -0.5f)))

        // Eight hue bands, three channels each.
        for (index in 0 until HSL_BAND_COUNT) {
            for (channel in 0 until HSL_CHANNEL_COUNT) {
                val name = hslBandNames()[index]
                val channelName = hslChannelNames()[channel]
                mutations.add(
                    "color.hsl.$name.$channelName" to
                        base.copy(color = ColorRecipe(hsl = mixerWith(index, channel, 0.5f))),
                )
            }
        }

        // Curves: one point moved on each of the four curves.
        mutations.add(
            "color.curves.rgb" to base.copy(
                color = ColorRecipe(
                    curves = CurveSet(rgb = listOf(CurvePoint(0f, 0.1f), CurvePoint(1f, 1f))),
                )
            )
        )
        mutations.add(
            "color.curves.r" to base.copy(
                color = ColorRecipe(
                    curves = CurveSet(r = listOf(CurvePoint(0f, 0.1f), CurvePoint(1f, 1f))),
                )
            )
        )
        mutations.add(
            "color.curves.g" to base.copy(
                color = ColorRecipe(
                    curves = CurveSet(g = listOf(CurvePoint(0f, 0.1f), CurvePoint(1f, 1f))),
                )
            )
        )
        mutations.add(
            "color.curves.b" to base.copy(
                color = ColorRecipe(
                    curves = CurveSet(b = listOf(CurvePoint(0f, 0.1f), CurvePoint(1f, 1f))),
                )
            )
        )

        // Grading: three bands, three channels each.
        for (index in 0 until GRADE_BAND_COUNT) {
            for (channel in 0 until GRADE_CHANNEL_COUNT) {
                val name = gradeBandNames()[index]
                val channelName = hslChannelNames()[channel]
                mutations.add(
                    "color.grading.$name.$channelName" to
                        base.copy(color = ColorRecipe(grading = gradingWith(index, channel, 0.5f))),
                )
            }
        }

        // Calibration.
        mutations.add(
            "color.calibration.red" to base.copy(
                color = ColorRecipe(calibration = Calibration(redPrimary = 0.5f)),
            )
        )
        mutations.add(
            "color.calibration.green" to base.copy(
                color = ColorRecipe(calibration = Calibration(greenPrimary = 0.5f)),
            )
        )
        mutations.add(
            "color.calibration.blue" to base.copy(
                color = ColorRecipe(calibration = Calibration(bluePrimary = 0.5f)),
            )
        )

        // Effects.
        mutations.add(
            "effects.grain.amount" to base.copy(
                effects = EffectsRecipe(grain = GrainEffect(amount = 0.5f)),
            )
        )
        mutations.add(
            "effects.grain.size" to base.copy(
                effects = EffectsRecipe(grain = GrainEffect(amount = 0.5f, size = 0.9f)),
            )
        )
        mutations.add(
            "effects.grain.seed" to base.copy(
                effects = EffectsRecipe(grain = GrainEffect(amount = 0.5f, seed = 9)),
            )
        )
        mutations.add(
            "effects.halation.amount" to base.copy(
                effects = EffectsRecipe(halation = HalationEffect(amount = 0.5f)),
            )
        )
        mutations.add(
            "effects.halation.radius" to base.copy(
                effects = EffectsRecipe(halation = HalationEffect(amount = 0.5f, radius = 0.9f)),
            )
        )
        mutations.add(
            "effects.halation.threshold" to base.copy(
                effects = EffectsRecipe(halation = HalationEffect(amount = 0.5f, threshold = 0.2f)),
            )
        )
        mutations.add(
            "effects.glow.amount" to base.copy(
                effects = EffectsRecipe(glow = GlowEffect(amount = 0.5f)),
            )
        )
        mutations.add(
            "effects.glow.radius" to base.copy(
                effects = EffectsRecipe(glow = GlowEffect(amount = 0.5f, radius = 0.9f)),
            )
        )
        mutations.add(
            "effects.leak.amount" to base.copy(
                effects = EffectsRecipe(leak = LeakEffect(amount = 0.5f)),
            )
        )
        mutations.add(
            "effects.leak.hue" to base.copy(
                effects = EffectsRecipe(leak = LeakEffect(amount = 0.5f, hue = 0.7f)),
            )
        )
        mutations.add(
            "effects.leak.seed" to base.copy(
                effects = EffectsRecipe(leak = LeakEffect(amount = 0.5f, seed = 4)),
            )
        )
        mutations.add(
            "effects.scratches.amount" to base.copy(
                effects = EffectsRecipe(scratches = TextureEffect(amount = 0.5f)),
            )
        )
        mutations.add(
            "effects.scratches.seed" to base.copy(
                effects = EffectsRecipe(scratches = TextureEffect(amount = 0.5f, seed = 4)),
            )
        )
        mutations.add(
            "effects.dust.amount" to base.copy(
                effects = EffectsRecipe(dust = TextureEffect(amount = 0.5f)),
            )
        )
        mutations.add(
            "effects.dust.seed" to base.copy(
                effects = EffectsRecipe(dust = TextureEffect(amount = 0.5f, seed = 4)),
            )
        )
        mutations.add(
            "effects.motion.amount" to base.copy(
                effects = EffectsRecipe(motion = MotionEffect(amount = 0.5f)),
            )
        )
        mutations.add(
            "effects.motion.angle" to base.copy(
                effects = EffectsRecipe(motion = MotionEffect(amount = 0.5f, angle = 30f)),
            )
        )
        mutations.add(
            "effects.motion.length" to base.copy(
                effects = EffectsRecipe(motion = MotionEffect(amount = 0.5f, length = 0.5f)),
            )
        )
        mutations.add(
            "effects.vignette.amount" to base.copy(
                effects = EffectsRecipe(vignette = VignetteEffect(amount = 0.5f)),
            )
        )
        mutations.add(
            "effects.vignette.radius" to base.copy(
                effects = EffectsRecipe(vignette = VignetteEffect(amount = 0.5f, radius = 0.9f)),
            )
        )
        mutations.add(
            "effects.vignette.feather" to base.copy(
                effects = EffectsRecipe(vignette = VignetteEffect(amount = 0.5f, feather = 0.9f)),
            )
        )

        // The frame.
        mutations.add("frame.id" to base.copy(frame = FrameRecipe(id = "film")))
        mutations.add("frame.margin" to base.copy(frame = FrameRecipe(id = "film", margin = 0.1f)))
        mutations.add(
            "frame.dateStamp.enabled" to base.copy(
                frame = FrameRecipe(id = "film", dateStamp = DateStamp(enabled = true)),
            )
        )
        mutations.add(
            "frame.dateStamp.font" to base.copy(
                frame = FrameRecipe(id = "film", dateStamp = DateStamp(font = "sans")),
            )
        )
        mutations.add(
            "frame.dateStamp.format" to base.copy(
                frame = FrameRecipe(id = "film", dateStamp = DateStamp(format = "yyyy-MM-dd")),
            )
        )

        return mutations
    }

    private fun hslBandNames(): List<String> = listOf(
        "red", "orange", "yellow", "green", "aqua", "blue", "purple", "magenta",
    )

    private fun hslChannelNames(): List<String> = listOf("h", "s", "l")

    private fun gradeBandNames(): List<String> = listOf("shadows", "midtones", "highlights")

    private fun mixerWith(index: Int, channel: Int, value: Float): HslMixer {
        val defaults = HslMixer()
        fun change(band: HslBand): HslBand = when (channel) {
            0 -> band.copy(h = value)
            1 -> band.copy(s = value)
            else -> band.copy(l = value)
        }
        return HslMixer(
            red = if (index == 0) change(defaults.red) else defaults.red,
            orange = if (index == 1) change(defaults.orange) else defaults.orange,
            yellow = if (index == 2) change(defaults.yellow) else defaults.yellow,
            green = if (index == 3) change(defaults.green) else defaults.green,
            aqua = if (index == 4) change(defaults.aqua) else defaults.aqua,
            blue = if (index == 5) change(defaults.blue) else defaults.blue,
            purple = if (index == 6) change(defaults.purple) else defaults.purple,
            magenta = if (index == 7) change(defaults.magenta) else defaults.magenta,
        )
    }

    private fun gradingWith(index: Int, channel: Int, value: Float): Grading {
        val defaults = Grading()
        fun change(band: GradeBand): GradeBand = when (channel) {
            0 -> band.copy(h = value)
            1 -> band.copy(s = value)
            else -> band.copy(l = value)
        }
        return Grading(
            shadows = if (index == 0) change(defaults.shadows) else defaults.shadows,
            midtones = if (index == 1) change(defaults.midtones) else defaults.midtones,
            highlights = if (index == 2) change(defaults.highlights) else defaults.highlights,
        )
    }

    private companion object {
        const val HSL_BAND_COUNT: Int = 8
        const val HSL_CHANNEL_COUNT: Int = 3
        const val GRADE_BAND_COUNT: Int = 3
        const val GRADE_CHANNEL_COUNT: Int = 3
    }
}
