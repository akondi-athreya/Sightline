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
import app.sightline.edit.recipe.TextureEffect
import app.sightline.edit.recipe.VignetteEffect
import app.sightline.feature_develop.gl.PassUniforms
import app.sightline.feature_develop.gl.RecipeUniforms
import app.sightline.feature_develop.panels.EffectAmount
import app.sightline.render.graph.StandardPipeline
import app.sightline.render.graph.UniformValue
import java.util.Locale

/**
 * The conductor between the editor's recipe and the preview's pixels.
 *
 * ## What was missing, and what this file is
 *
 * `RenderHost`, `RenderGraph`, `RecipeUniforms` and `RenderScheduler` were all written, tested and
 * correct - and nothing called them. `DevelopPreview` decoded a bitmap with `BitmapFactory` and drew
 * it, so the sliders moved, the recipe updated, and the photograph never changed. That is the exact
 * report that came back from a real user.
 *
 * The missing piece was not a renderer, it was the *decisions* between the two: which recipe values
 * are legal, when the GL path is worth taking at all, and when the preview actually needs a new
 * frame. Those decisions are the ones that go wrong silently - a NaN uniform is a black preview on
 * one driver and a washed-out one on another, and a preview that re-renders on every recomposition
 * burns the GPU while a finger rests on a slider - so they live here, in a file with no Android
 * type, no GL call and no coroutine in it, and `PreviewPipelineTest` executes this real code on a
 * plain JVM.
 *
 * ## Why the mapping itself is not re-implemented here
 *
 * [RecipeUniforms] already maps a recipe to per-pass uniforms, with the unit conversions documented
 * and tested. Writing a second mapper here would be the worst possible outcome for the bug in the
 * report: two translations of the same recipe, drifting apart, one of them right. [toUniforms] is
 * therefore a thin, total function - sanitise, then delegate - and the only thing this file adds to
 * the mapping is the guarantee that what reaches [RecipeUniforms] is already finite and in range.
 */
object PreviewPipeline {

    /**
     * The recipe every value is measured against: the identity, i.e. "the user has edited nothing".
     *
     * Used as the neutral value for a NaN input as well as the comparison for [isIdentity], because
     * both questions have the same answer - "what does an untouched control look like?". Reusing the
     * data class defaults means the neutral value of a control is stated once, in `EditRecipe`, and
     * cannot drift from it here.
     */
    private val NEUTRAL: EditRecipe = EditRecipe()

    // --------------------------------------------------------------------------------- ranges ----
    //
    // Every bound below is a recipe *input* range, and each is taken from the model that documents
    // it rather than invented here: `EditRecipe` states the -1..1 symmetric range for the light
    // block and the 0..1 ranges for amounts, and [RecipeUniforms] states the shader-side limits it
    // clamps to. Where the two differ (exposure is stored in stops and the shader accepts at most
    // four), the shader's limit wins: clamping to a value the shader would clamp again would make
    // this boundary decorative.

    /** Exposure's ceiling, in stops. Shared with the mapper so the two cannot disagree. */
    const val MAX_EXPOSURE_STOPS: Float = RecipeUniforms.MAX_EXPOSURE_STOPS

    /** The recipe's symmetric amount range for the light block (see `LightRecipe`). */
    const val MAX_LIGHT_AMOUNT: Float = 1f

    /** The recipe's range for every "amount" / "strength" in the effects block. */
    const val MAX_EFFECT_AMOUNT: Float = 1f

    /** The range for the normalised 0..1 fields: radii, thresholds, sizes, hues, margins. */
    const val MAX_UNIT_AMOUNT: Float = 1f

    /**
     * The magnitude allowed for the three-way grading bands (0..1, per `GradeBand`) and for the
     * camera calibration offsets, which are symmetric around their identity of zero.
     */
    const val MAX_TINT_AMOUNT: Float = 1f

    /** The recipe's motion angle range, in degrees clockwise from the horizontal. */
    const val MAX_MOTION_ANGLE_DEGREES: Float = RecipeUniforms.MAX_MOTION_ANGLE_DEGREES

    /**
     * The smallest crop extent that still renders something.
     *
     * A crop of zero width is not "keep nothing", it is a division by zero in the geometry, so it is
     * clamped up rather than allowed through. This is the same reasoning as the preview's sample-size
     * floor: a total function beats a guard at every call site.
     */
    const val MIN_CROP_EXTENT: Float = 0.01f

    /** The recipe's "no look" sentinel, shared with the mapper. */
    const val NO_LOOK_ID: String = RecipeUniforms.NO_LOOK_ID

    /** A preview scale below this is a bug rather than a preview. Shared with the mapper. */
    const val MIN_PREVIEW_SCALE: Float = RecipeUniforms.MIN_PREVIEW_SCALE

    /** A preview scale above this would mean upscaling the source to preview it. */
    const val MAX_PREVIEW_SCALE: Float = RecipeUniforms.MAX_PREVIEW_SCALE

    // ---------------------------------------------------------------------------- save honesty ----

    /**
     * Whether the save path re-renders the recipe at full resolution.
     *
     * **It does, as of the tiled export in `DevelopExport`.** The flag used to be `false`, and while
     * it was, `Done` wrote the original photograph and the screen said so - because a screen that
     * shows an edited picture and saves an unedited one is lying to the user in the most expensive
     * way possible: they find out after the shot is gone.
     *
     * The flip is not a promise, it is a description: `DevelopExportRunner` renders the same uniform
     * list the preview renders ([toUniforms], at 1:1) through the same pass factory, tile by tile,
     * into a temporary file that is renamed into place only on success. A device that cannot create a
     * GLES 3.0 context cannot do that, and on such a device the notice comes back - see
     * [SAVE_UNAVAILABLE_NOTICE] and [saveNotice]'s `exportAvailable` argument. The honest statement
     * is per-device, so the constant alone is not allowed to be the whole answer.
     */
    const val SAVE_RENDERS_THE_LOOK: Boolean = true

    /**
     * The line the screen shows when the export path itself does not exist.
     *
     * Kept although [SAVE_RENDERS_THE_LOOK] is now true: it is the fallback for a build where the
     * exporter is switched off again, and it is what [saveNotice] returns in that case, so turning
     * the flag back off cannot leave the screen silent about it.
     */
    const val SAVE_NOTICE: String =
        "Preview only. Done saves your edit list; the saved photo is still the original."

    /**
     * The line the screen shows when *this device* cannot render the edits at full resolution.
     *
     * A device without GLES 3.0 can still edit - the sliders move, the recipe is recorded - but it
     * cannot render, so `Done` saves the original. That is a different sentence from [SAVE_NOTICE]
     * and it is not a bug report: it says what this device will do, not that a feature is missing.
     * It is shown for as long as the state is true, including at the moment `Done` is tapped, because
     * falling back to the original silently is the exact failure this whole file exists to prevent.
     */
    const val SAVE_UNAVAILABLE_NOTICE: String =
        "This device cannot render your edits at full size. Done saves the original photo."

    // ------------------------------------------------------------------------------------ API ----

    /**
     * Returns [recipe] with every value finite and inside the range its control documents.
     *
     * ## Why the clamp is here, once, and not at every consumer
     *
     * A uniform is not a number the app can be careless with. GLSL has no way to report a bad value:
     * `mix(x, y, nan)` is `nan` for the whole frame, `pow(negative, fraction)` is undefined, and a
     * NaN written into a fragment shader's output leaves the buffer undefined - which on one driver
     * is a black rectangle and on another is a washed-out one. A recipe is decoded from a file, so a
     * NaN or a `1e30` is not hypothetical: a corrupt file, a future UI range, a codec that parsed a
     * JSON `null` into a default-constructed float can all produce one.
     *
     * The fix has to be in exactly one place. Clamping in the UI, again in the mapper and again in
     * the host would mean three ranges to keep in step and no way to say which one is authoritative
     * when they disagree; clamping *after* the mapper would leave the mapper's own conversions (a
     * multiply by 180, a `pow`) running on garbage. So the boundary is here: the recipe is made
     * legal first, and everything downstream - [toUniforms], [RecipeUniforms], the host, the shaders -
     * is allowed to assume it is.
     *
     * ## The two choices inside it
     *
     * A NaN or an infinity becomes the **neutral** value, not the nearest bound. Sending a corrupt
     * `exposure = +inf` to the top of its range would show the user a blown-out frame they never
     * asked for; sending it to zero shows them the frame they had before, which is the failure mode
     * `EditRecipe` itself chose ("wrong but harmless"). For the same reason `-0.0` is normalised to
     * `0.0`: the two compare equal but hash differently, and [renderKey] must not see a difference
     * the user cannot make.
     *
     * Fields that carry no numeric risk - strings, the grain seed, the rotation - are passed through
     * or normalised, never invented: a recipe field this function does not understand must not be
     * silently replaced.
     */
    fun sanitize(recipe: EditRecipe): EditRecipe {
        val neutral = NEUTRAL
        return EditRecipe(
            version = recipe.version,
            crop = CropRecipe(
                x = finite(recipe.crop.x, neutral.crop.x, 0f, MAX_UNIT_AMOUNT),
                y = finite(recipe.crop.y, neutral.crop.y, 0f, MAX_UNIT_AMOUNT),
                w = finite(recipe.crop.w, neutral.crop.w, MIN_CROP_EXTENT, MAX_UNIT_AMOUNT),
                h = finite(recipe.crop.h, neutral.crop.h, MIN_CROP_EXTENT, MAX_UNIT_AMOUNT),
                aspect = recipe.crop.aspect,
                rotationQuarterTurns = quarterTurns(recipe.crop.rotationQuarterTurns),
            ),
            look = LookRecipe(
                id = lookId(recipe.look.id),
                strength = finite(
                    recipe.look.strength,
                    neutral.look.strength,
                    0f,
                    MAX_EFFECT_AMOUNT,
                ),
            ),
            light = LightRecipe(
                exposure = finite(
                    recipe.light.exposure,
                    neutral.light.exposure,
                    -MAX_EXPOSURE_STOPS,
                    MAX_EXPOSURE_STOPS,
                ),
                contrast = finite(
                    recipe.light.contrast,
                    neutral.light.contrast,
                    -MAX_LIGHT_AMOUNT,
                    MAX_LIGHT_AMOUNT,
                ),
                highlights = finite(
                    recipe.light.highlights,
                    neutral.light.highlights,
                    -MAX_LIGHT_AMOUNT,
                    MAX_LIGHT_AMOUNT,
                ),
                shadows = finite(
                    recipe.light.shadows,
                    neutral.light.shadows,
                    -MAX_LIGHT_AMOUNT,
                    MAX_LIGHT_AMOUNT,
                ),
                whites = finite(
                    recipe.light.whites,
                    neutral.light.whites,
                    -MAX_LIGHT_AMOUNT,
                    MAX_LIGHT_AMOUNT,
                ),
                blacks = finite(
                    recipe.light.blacks,
                    neutral.light.blacks,
                    -MAX_LIGHT_AMOUNT,
                    MAX_LIGHT_AMOUNT,
                ),
                // Fade is the one light control whose useful half is positive: it lifts the black
                // point, and a negative value has no meaning the shader implements. The mapper
                // already clamps it to 0..1, so clamping to the same range here keeps this the only
                // boundary - and makes a recipe carrying fade = -0.5 render as the identity it
                // actually is.
                fade = finite(
                    recipe.light.fade,
                    neutral.light.fade,
                    0f,
                    MAX_LIGHT_AMOUNT,
                ),
                temperature = finite(
                    recipe.light.temperature,
                    neutral.light.temperature,
                    -MAX_LIGHT_AMOUNT,
                    MAX_LIGHT_AMOUNT,
                ),
                tint = finite(
                    recipe.light.tint,
                    neutral.light.tint,
                    -MAX_LIGHT_AMOUNT,
                    MAX_LIGHT_AMOUNT,
                ),
            ),
            color = ColorRecipe(
                hsl = hsl(
                    recipe.color.hsl,
                    neutral.color.hsl,
                ),
                curves = curves(recipe.color.curves),
                grading = grading(recipe.color.grading),
                calibration = Calibration(
                    redPrimary = finite(
                        recipe.color.calibration.redPrimary,
                        neutral.color.calibration.redPrimary,
                        -MAX_TINT_AMOUNT,
                        MAX_TINT_AMOUNT,
                    ),
                    greenPrimary = finite(
                        recipe.color.calibration.greenPrimary,
                        neutral.color.calibration.greenPrimary,
                        -MAX_TINT_AMOUNT,
                        MAX_TINT_AMOUNT,
                    ),
                    bluePrimary = finite(
                        recipe.color.calibration.bluePrimary,
                        neutral.color.calibration.bluePrimary,
                        -MAX_TINT_AMOUNT,
                        MAX_TINT_AMOUNT,
                    ),
                ),
            ),
            effects = effects(recipe.effects, neutral.effects),
            frame = FrameRecipe(
                id = recipe.frame.id,
                margin = finite(
                    recipe.frame.margin,
                    neutral.frame.margin,
                    0f,
                    MAX_UNIT_AMOUNT,
                ),
                dateStamp = DateStamp(
                    enabled = recipe.frame.dateStamp.enabled,
                    font = recipe.frame.dateStamp.font,
                    format = recipe.frame.dateStamp.format,
                ),
            ),
            // Metadata describes the photograph, not the edit, and nothing here can make it
            // unrenderable: it is carried through untouched.
            meta = recipe.meta,
        )
    }

    /**
     * True when [recipe] asks for no change at all, so the preview can show the plain bitmap.
     *
     * ## Why this shortcut exists
     *
     * Two reasons, and the second is the one that gets forgotten.
     *
     * **Speed.** An untouched shot is the state the editor opens in, and it is the state a user
     * returns to after `Reset`. Routing it through fourteen passes, two half-float targets and a
     * present pass costs a full-screen draw per pass to compute the identity, and buys nothing.
     *
     * **Agreement.** A render path that is *supposed* to be a no-op is only a no-op if every pass,
     * every shader and every driver agrees it is. They do not always: `RGBA16F` intermediates and an
     * sRGB present pass can shift the picture by a code value or two, and the user's first look at
     * the editor would then differ from the photo they just took. On a photo nobody edited there is
     * nothing to gain from that risk, so the shortcut avoids the round trip entirely.
     *
     * The comparison is made on the *sanitised* recipe, so a NaN that [sanitize] has just turned
     * into a neutral value counts as no edit - which is right: a corrupt field renders as nothing.
     *
     * [EditRecipe.meta] and [EditRecipe.version] are deliberately not compared. Every real capture
     * carries a timestamp and a device name, so including them would make `isIdentity` false for
     * every photograph the app has ever taken and the shortcut would never fire. They cannot change
     * a pixel; they are not edits.
     *
     * A field this predicate does not know about errs towards "not identity" (any difference in a
     * compared section is an edit), because a needless GL frame is a wasted frame while a missed one
     * is a wrong picture.
     */
    fun isIdentity(recipe: EditRecipe): Boolean {
        val safe = sanitize(recipe)
        return safe.crop == NEUTRAL.crop &&
            safe.look == NEUTRAL.look &&
            safe.light == NEUTRAL.light &&
            safe.color == NEUTRAL.color &&
            safe.effects == NEUTRAL.effects &&
            safe.frame == NEUTRAL.frame
    }

    /**
     * A 64-bit key that is equal for equal recipes and different for any recipe that renders
     * differently.
     *
     * ## Why a key and not "submit on every recomposition"
     *
     * The preview is a `View` with its own frame loop, but the *decision to ask it for a frame* is
     * made from the composition. A composition re-runs for reasons that have nothing to do with the
     * picture - a scroll, a tool change, a theme change, a parent recomposing - and submitting on
     * every run means a texture-uniform write and a `requestRender()` per slider frame even when the
     * recipe is byte-identical. With a key, the effect that submits is keyed on the recipe's
     * *content*, so a recomposition that did not change the picture does nothing at all.
     *
     * ## Why FNV-1a over the fields instead of `hashCode()`
     *
     * `data class` hashCode is 32 bits, so a collision between two different recipes is a one-in-
     * four-billion event per comparison - which sounds safe and is not, because the failure mode is
     * the worst one available: a slider that stops updating because the new recipe hashed to the old
     * one. This folds 64 bits over the raw bit patterns of every pixel-affecting field in a fixed
     * order, which makes collisions vanishingly unlikely and makes the key stable across processes
     * and runs (no identity hash, no `String.hashCode` on a salted JVM).
     *
     * ## What it deliberately excludes
     *
     * [EditRecipe.meta] and [EditRecipe.version] cannot change a pixel, so changing them must not
     * cost a frame. Every field that *can* change a pixel - crop geometry, look, the whole light
     * block, HSL, curves, grading, calibration, every effect, the frame - is folded in, so any edit
     * the user can make produces a different key.
     */
    fun renderKey(recipe: EditRecipe): Long {
        val safe = sanitize(recipe)
        val key = RenderKeyBuilder()

        key.addFloat(safe.crop.x)
        key.addFloat(safe.crop.y)
        key.addFloat(safe.crop.w)
        key.addFloat(safe.crop.h)
        key.addString(safe.crop.aspect)
        key.addInt(safe.crop.rotationQuarterTurns)

        key.addString(safe.look.id)
        key.addFloat(safe.look.strength)

        key.addFloat(safe.light.exposure)
        key.addFloat(safe.light.contrast)
        key.addFloat(safe.light.highlights)
        key.addFloat(safe.light.shadows)
        key.addFloat(safe.light.whites)
        key.addFloat(safe.light.blacks)
        key.addFloat(safe.light.fade)
        key.addFloat(safe.light.temperature)
        key.addFloat(safe.light.tint)

        key.addBand(safe.color.hsl.red)
        key.addBand(safe.color.hsl.orange)
        key.addBand(safe.color.hsl.yellow)
        key.addBand(safe.color.hsl.green)
        key.addBand(safe.color.hsl.aqua)
        key.addBand(safe.color.hsl.blue)
        key.addBand(safe.color.hsl.purple)
        key.addBand(safe.color.hsl.magenta)

        key.addCurve(safe.color.curves.rgb)
        key.addCurve(safe.color.curves.r)
        key.addCurve(safe.color.curves.g)
        key.addCurve(safe.color.curves.b)

        key.addGrade(safe.color.grading.shadows)
        key.addGrade(safe.color.grading.midtones)
        key.addGrade(safe.color.grading.highlights)

        key.addFloat(safe.color.calibration.redPrimary)
        key.addFloat(safe.color.calibration.greenPrimary)
        key.addFloat(safe.color.calibration.bluePrimary)

        key.addFloat(safe.effects.grain.amount)
        key.addFloat(safe.effects.grain.size)
        key.addInt(safe.effects.grain.seed)

        key.addFloat(safe.effects.halation.amount)
        key.addFloat(safe.effects.halation.radius)
        key.addFloat(safe.effects.halation.threshold)

        key.addFloat(safe.effects.glow.amount)
        key.addFloat(safe.effects.glow.radius)

        key.addFloat(safe.effects.leak.amount)
        key.addFloat(safe.effects.leak.hue)
        key.addInt(safe.effects.leak.seed)

        key.addFloat(safe.effects.scratches.amount)
        key.addInt(safe.effects.scratches.seed)

        key.addFloat(safe.effects.dust.amount)
        key.addInt(safe.effects.dust.seed)

        key.addFloat(safe.effects.motion.amount)
        key.addFloat(safe.effects.motion.angle)
        key.addFloat(safe.effects.motion.length)

        key.addFloat(safe.effects.vignette.amount)
        key.addFloat(safe.effects.vignette.radius)
        key.addFloat(safe.effects.vignette.feather)

        key.addString(safe.frame.id)
        key.addFloat(safe.frame.margin)
        key.addInt(if (safe.frame.dateStamp.enabled) 1 else 0)
        key.addString(safe.frame.dateStamp.font)
        key.addString(safe.frame.dateStamp.format)

        return key.value()
    }

    /**
     * The shader uniforms for [recipe], as the render host consumes them.
     *
     * This is the one call that turns an edit into pixels, and it is deliberately four lines: the
     * recipe is sanitised (see [sanitize] for why that happens first and only there), the preview
     * scale is made finite and in range, and the translation itself is [RecipeUniforms]' job.
     *
     * [previewScale] is the ratio of the preview's pixel height to the source's - it is what makes
     * pixel-denominated effects (grain cells, blur radii, smear length) look the same in the preview
     * as in a full-resolution export. [imageSize] is the preview target's size; the host builds it
     * from the bitmap it actually uploaded, so it is never a number this file has to guess.
     *
     * Deterministic by construction: same recipe, same arguments, same list - which is what lets a
     * test assert that calling it twice cannot differ, and what makes a uniform write idempotent.
     */
    fun toUniforms(
        recipe: EditRecipe,
        previewScale: Float = 1f,
        imageSize: UniformValue.Float2 = RecipeUniforms.NEUTRAL_IMAGE_SIZE,
    ): List<PassUniforms> = RecipeUniforms.uniformsFor(
        recipe = sanitize(recipe),
        previewScale = clampPreviewScale(previewScale),
        imageSize = imageSize,
    )

    /**
     * The preview scale for a source of [sourceWidth] x [sourceHeight] previewed at
     * [previewWidth] x [previewHeight].
     *
     * Uses the height ratio because the preview is decoded by a power-of-two sample size, so its
     * width and height can be off by a rounding step; the height is the axis every pixel-denominated
     * effect is measured on. A source with no readable size returns 1.0 rather than a division by
     * zero - the decode reports `-1` for a header it could not parse.
     */
    fun previewScaleFor(
        sourceWidth: Int,
        sourceHeight: Int,
        previewWidth: Int,
        previewHeight: Int,
    ): Float {
        if (sourceWidth <= 0 || sourceHeight <= 0 || previewHeight <= 0) {
            return 1f
        }
        return clampPreviewScale(previewHeight.toFloat() / sourceHeight.toFloat())
    }

    /**
     * The geometry a set of preview uniforms was computed for.
     *
     * WHY THIS IS A VALUE AND NOT TWO ARGUMENTS passed around separately: the defect this type exists
     * to fix was exactly a pair of numbers that were read from "whatever source exists right now",
     * which before the first source arrives is nothing - so the uniforms were mapped for a 1x1 image at
     * scale 1.0 and every pixel-denominated effect (grain cell size, halation and glow radii, smear
     * length) was computed for a picture that does not exist. A value that can only be built from real
     * dimensions cannot be built from nothing, and [UniformApplication] refuses to hold uniforms that
     * were mapped without one.
     *
     * @param previewWidth the width of the bitmap the host actually uploaded, in pixels.
     * @param previewHeight its height. This is the size of every render target the graph allocates.
     * @param sourceWidth the width of the photograph the preview was decoded from.
     * @param sourceHeight its height. See [previewScaleFor] for why the height ratio is the scale.
     */
    data class PreviewGeometry(
        val previewWidth: Int,
        val previewHeight: Int,
        val sourceWidth: Int,
        val sourceHeight: Int,
    ) {

        /** Preview height as a fraction of the source height. See [RecipeUniforms] on pixel units. */
        val scale: Float = previewScaleFor(
            sourceWidth = sourceWidth,
            sourceHeight = sourceHeight,
            previewWidth = previewWidth,
            previewHeight = previewHeight,
        )

        /** The `uImageSize` this geometry hands every pass that reads one. */
        val imageSize: UniformValue.Float2 = UniformValue.Float2(
            previewWidth.toFloat(),
            previewHeight.toFloat(),
        )

        /** One line for a trace report: what the uniforms were mapped for, and from what. */
        fun describe(): String = "preview=" + previewWidth + "x" + previewHeight +
            " scale=" + String.format(Locale.ROOT, "%.3f", scale) +
            " source=" + sourceWidth + "x" + sourceHeight
    }

    /**
     * The recipe whose uniforms are currently on the shaders, and the geometry they were mapped for.
     *
     * ## The ordering defect this class exists to make impossible
     *
     * `RenderHost` used to apply the recipe in `startNewContext` - before any source had been
     * installed - and then skip the write on every later frame because the recipe had not changed.
     * The uniforms were therefore mapped with `previewScale = 1.0` and `imageSize = (1, 1)` and stayed
     * that way until the user moved a control: every pixel-denominated effect was computed for a 1x1
     * image, which is not a subtle difference in grain, it is no grain. And because `submitRecipe`
     * early-returns on an identical recipe, no caller could force the rewrite.
     *
     * The fix is an invalidation, and it belongs where the source arrives: [sourceInstalled] forgets
     * which recipe is applied, so the next frame re-maps it against the geometry that now exists. The
     * state lives here, in a file with no GL call and no Android type in it, so the ordering can be
     * executed by a plain JVM test rather than only observed on a phone.
     *
     * Not thread-safe by construction, and deliberately so: exactly one thread owns it, the render
     * thread, in the same way it owns the programs the uniforms are written into.
     */
    class UniformApplication {

        /** The geometry the applied uniforms were mapped for, or null before the first source. */
        var geometry: PreviewGeometry? = null
            private set

        /** The recipe currently written into the programs, or null when they hold nothing of ours. */
        var appliedRecipe: EditRecipe? = null
            private set

        /**
         * Records the source the uniforms must be mapped for, and invalidates what is applied.
         *
         * WHY INVALIDATION AND NOT A DIRECT RE-APPLY: this is called from the middle of
         * `installSource`, where the render targets are being resized and the texture uploaded; the
         * uniforms cannot be written until the graph is ready to draw. Dropping [appliedRecipe] means
         * the draw that follows this call is the one that writes them, against the geometry just
         * recorded - one write, in the frame that needs it, in the order the frame actually runs.
         */
        fun sourceInstalled(geometry: PreviewGeometry) {
            this.geometry = geometry
            appliedRecipe = null
        }

        /**
         * Forgets what is applied without forgetting the geometry.
         *
         * This is the context-loss path: the programs are new and every uniform in them is zero, so
         * nothing is applied even though the recipe and the source are both still known. The geometry
         * survives because the bitmap did - it is heap memory, not a GL object.
         */
        fun forget() {
            appliedRecipe = null
        }

        /**
         * The uniforms to write for [recipe], or null when the programs already hold them.
         *
         * Returns non-null exactly when something the uniforms depend on has changed: the recipe, or
         * the geometry ([sourceInstalled] and [forget] both clear [appliedRecipe]). Equality is by
         * value, so a stream of identical submissions costs nothing, and the returned list is what
         * the caller writes to the programs in one pass.
         */
        fun dueFor(recipe: EditRecipe): List<PassUniforms>? {
            if (recipe == appliedRecipe) {
                return null
            }
            val active = geometry
            val uniforms = toUniforms(
                recipe = recipe,
                previewScale = active?.scale ?: 1f,
                imageSize = active?.imageSize ?: RecipeUniforms.NEUTRAL_IMAGE_SIZE,
            )
            appliedRecipe = recipe
            return uniforms
        }
    }

    // ------------------------------------------------------- what is on screen, and what it moves ----

    /**
     * One effect slider the Effects panel still draws, paired with the uniform it moves.
     *
     * WHY THE PAIRING LIVES IN THIS FILE: the bug this list answers was a control that moved and
     * changed no pixel, and the only way to make that impossible to reintroduce is for the panel and
     * the test to read *the same list*. The panel draws exactly these entries; `PreviewSourceOrderTest`
     * walks the same entries and asserts that each one moves a uniform its pass declares. A control
     * that is not here cannot be drawn, and a control that is here cannot be dead.
     *
     * The three effects the recipe still models but this list omits - leak, scratches and dust - have
     * no uniform of their own that reaches a pixel: leak drives the `overlay` pass, which samples an
     * artwork texture, and scratches and dust have no pass at all ([RecipeUniforms] drops them for
     * exactly that reason). With nothing filling that texture, their sliders moved and the picture
     * did not.
     *
     * @param label the word shown beside the slider.
     * @param amount the [EffectAmount] entry that reads and writes the field, so the coalescing key
     *   and the recipe path stay in one place.
     * @param passName the pass whose shader reads [uniformName].
     * @param uniformName the uniform this control moves, as the pass declares it.
     */
    enum class EffectControl(
        val label: String,
        val amount: EffectAmount,
        val passName: String,
        val uniformName: String,
    ) {
        /** How much grain is mixed over the image. */
        GRAIN(
            "Grain",
            EffectAmount.GRAIN_AMOUNT,
            StandardPipeline.NAME_GRAIN,
            StandardPipeline.UniformNames.AMOUNT,
        ),

        /** Grain cell size, in image pixels before the preview scale is applied. */
        GRAIN_SIZE(
            "Grain size",
            EffectAmount.GRAIN_SIZE,
            StandardPipeline.NAME_GRAIN,
            StandardPipeline.UniformNames.GRAIN_SIZE,
        ),

        /** Red-orange bloom around highlights. */
        HALATION(
            "Halation",
            EffectAmount.HALATION_AMOUNT,
            StandardPipeline.NAME_HALATION,
            StandardPipeline.UniformNames.AMOUNT,
        ),

        /** Diffused bloom over highlights. */
        GLOW(
            "Glow",
            EffectAmount.GLOW_AMOUNT,
            StandardPipeline.NAME_GLOW,
            StandardPipeline.UniformNames.AMOUNT,
        ),

        /** Corner darkening. */
        VIGNETTE(
            "Vignette",
            EffectAmount.VIGNETTE_AMOUNT,
            StandardPipeline.NAME_VIGNETTE,
            StandardPipeline.UniformNames.AMOUNT,
        ),
    }

    /**
     * The passes whose only extra input is a placeholder texture that nothing fills from the recipe.
     *
     * WHY THIS IS NAMED AT ALL: `StandardPassFactory` binds an identity curve ramp, an identity LUT
     * atlas and a transparent overlay so those three passes are well-defined, and a pass with an
     * identity input renders its own input back. A slider that moves one of their uniforms is
     * therefore a slider that cannot change a pixel - the failure this screen was reported for - so no
     * control may be attached to these passes until a real texture is uploaded for them. Naming them
     * here turns that rule into a test instead of a comment.
     */
    val PLACEHOLDER_TEXTURE_PASSES: List<String> = listOf(
        StandardPipeline.NAME_CURVES,
        StandardPipeline.NAME_LUT,
        StandardPipeline.NAME_OVERLAY,
    )

    /**
     * Whether the preview should render through GL rather than show the decoded bitmap.
     *
     * Both halves matter and both have been wrong in this app's history: rendering an unedited photo
     * through the graph risks a driver difference on a picture nobody edited (see [isIdentity]), and
     * rendering through a context that could not be created shows a black rectangle where a photo
     * should be. Only "there is an edit to show *and* there is a surface to show it on" takes the GL
     * path.
     */
    fun shouldRenderThroughGl(recipe: EditRecipe, glAvailable: Boolean): Boolean =
        glAvailable && !isIdentity(recipe)

    /**
     * The line the screen must show about what `Done` will actually save, or null when there is
     * nothing to disclose.
     *
     * Returns null for an unedited photo: saving the original when the user edited nothing is not a
     * lie. For an edited photo it returns [SAVE_NOTICE] when the export path does not exist
     * ([SAVE_RENDERS_THE_LOOK] false), [SAVE_UNAVAILABLE_NOTICE] when this device cannot run the
     * export, and null otherwise - so the disclosure cannot be forgotten in one place and removed in
     * another.
     *
     * [exportAvailable] defaults to `true` because "the exporter exists" is the compile-time fact;
     * the device's own capability is the caller's to measure (`DevelopExportRunner.canRenderEdits`)
     * and it is the caller's to pass. A default of `false` would make every caller that forgot the
     * argument silently claim the device cannot export, which is the same class of lie in the other
     * direction.
     */
    fun saveNotice(edited: Boolean, exportAvailable: Boolean = true): String? = when {
        !edited -> null
        !SAVE_RENDERS_THE_LOOK -> SAVE_NOTICE
        !exportAvailable -> SAVE_UNAVAILABLE_NOTICE
        else -> null
    }

    // ----------------------------------------------------------------- trace and diagnostics ----
    //
    // WHY THESE LIVE HERE, IN THE PURE FILE: the question this screen could not answer for the
    // 0.9.7 bug report was "did the edit reach the pipeline, and did the pipeline change anything?"
    // Answering it needs a *statement about a recipe and a uniform list* - two plain values - not a
    // GL call. Keeping the statements here means the trace lines the next session report is built
    // from are produced by code a JVM test executes, so a report that says "the uniforms did not
    // change" is a claim something has checked, not a claim a human typed into a comment.

    /**
     * The trace area every event from this screen is written under.
     *
     * One area for the whole editor - the composable, the host and the pass factory - because a
     * session report is read as a sequence: "GL wanted -> host built -> first frame -> a slider
     * changed the recipe -> the uniforms changed -> a frame was drawn". Splitting that across two
     * areas would make the reader interleave it by hand.
     */
    const val TRACE_AREA: String = "develop"

    /**
     * The longest edit summary a trace line carries before it is truncated.
     *
     * WHY A CAP: a drag emits one submission per frame, and the trace ring is bounded. An unbounded
     * summary of a recipe with nine light fields, eight HSL bands and ten effects is long enough
     * that a burst of drags would evict the events that matter - the ones from before the drag.
     */
    private const val MAX_EDIT_SUMMARY_PARTS: Int = 8

    /**
     * A short, stable description of what [recipe] actually edits, e.g. `exposure=+0.30,hsl`.
     *
     * WHY A SUMMARY AND NOT THE WHOLE RECIPE: a trace line is read by a person looking for the
     * moment a control stopped working. "exposure=+0.30" answers "did the drag reach the recipe?"
     * at a glance; a serialised recipe answers it only after being decoded. `none` is returned for
     * an unedited recipe, so a line that says `none` next to a slider the user moved is itself the
     * finding: the change never arrived.
     *
     * Allocation: one string per call. It is called once per *submitted* recipe - one per drag frame
     * - which is the same order of work as the uniform mapping the frame already does.
     */
    fun editSummary(recipe: EditRecipe): String {
        val safe = sanitize(recipe)
        val neutral = NEUTRAL
        val parts = ArrayList<String>()

        if (safe.crop != neutral.crop) parts.add("crop")
        if (safe.look != neutral.look) parts.add("look=" + safe.look.id)

        val light = safe.light
        val base = neutral.light
        if (light.exposure != base.exposure) parts.add("exposure=" + signed(light.exposure))
        if (light.contrast != base.contrast) parts.add("contrast=" + signed(light.contrast))
        if (light.highlights != base.highlights) parts.add("highlights=" + signed(light.highlights))
        if (light.shadows != base.shadows) parts.add("shadows=" + signed(light.shadows))
        if (light.whites != base.whites) parts.add("whites=" + signed(light.whites))
        if (light.blacks != base.blacks) parts.add("blacks=" + signed(light.blacks))
        if (light.fade != base.fade) parts.add("fade=" + signed(light.fade))
        if (light.temperature != base.temperature) {
            parts.add("temperature=" + signed(light.temperature))
        }
        if (light.tint != base.tint) parts.add("tint=" + signed(light.tint))

        if (safe.color.hsl != neutral.color.hsl) parts.add("hsl")
        if (safe.color.curves != neutral.color.curves) parts.add("curves")
        if (safe.color.grading != neutral.color.grading) parts.add("grading")
        if (safe.color.calibration != neutral.color.calibration) parts.add("calibration")

        val effects = safe.effects
        val effectsBase = neutral.effects
        if (effects.grain != effectsBase.grain) parts.add("grain=" + signed(effects.grain.amount))
        if (effects.halation != effectsBase.halation) {
            parts.add("halation=" + signed(effects.halation.amount))
        }
        if (effects.glow != effectsBase.glow) parts.add("glow=" + signed(effects.glow.amount))
        if (effects.leak != effectsBase.leak) parts.add("leak=" + signed(effects.leak.amount))
        if (effects.scratches != effectsBase.scratches) parts.add("scratches")
        if (effects.dust != effectsBase.dust) parts.add("dust")
        if (effects.motion != effectsBase.motion) parts.add("motion=" + signed(effects.motion.amount))
        if (effects.vignette != effectsBase.vignette) {
            parts.add("vignette=" + signed(effects.vignette.amount))
        }

        if (safe.frame != neutral.frame) parts.add("frame")

        if (parts.isEmpty()) return "none"
        if (parts.size <= MAX_EDIT_SUMMARY_PARTS) return parts.joinToString(",")
        val shown = parts.subList(0, MAX_EDIT_SUMMARY_PARTS).joinToString(",")
        return shown + ",+${parts.size - MAX_EDIT_SUMMARY_PARTS}"
    }

    /**
     * A one-line digest of [uniforms]: how many passes and uniforms it holds, and a 64-bit fold of
     * every name and value.
     *
     * WHY A DIGEST AND NOT THE UNIFORMS: the question is only ever "did the numbers the shaders
     * receive change between these two frames?", and a digest makes that answerable from two trace
     * lines of fixed length. It is the same FNV-1a fold [renderKey] uses over a recipe, applied to
     * the mapped output instead of the input - so a session report can show, side by side, that the
     * recipe changed *and* that the uniforms changed, which is exactly the gap the 0.9.7 report fell
     * into ("we are showing it" - but nobody could say what the pipeline received).
     *
     * Deterministic and platform-independent: no identity hashes, no float formatting.
     */
    fun uniformDigest(uniforms: List<PassUniforms>): String {
        var hash = FNV_OFFSET_BASIS
        var count = 0
        for (passUniforms in uniforms) {
            hash = foldText(hash, passUniforms.passName)
            for ((name, value) in passUniforms.values) {
                hash = foldText(hash, name)
                hash = foldValue(hash, value)
                count++
            }
        }
        return uniforms.size.toString() + " passes, " + count + " uniforms, " +
            "0x" + java.lang.Long.toHexString(hash)
    }

    /**
     * What the preview decided to do with [recipe] on a device that reports [glAvailable], as a
     * word for a trace line.
     *
     * A third statement of [shouldRenderThroughGl] rather than a replacement for it: the predicate
     * is what the composable branches on, and this says *why* in the one place a report can quote.
     * The two cannot disagree because this calls the predicate.
     */
    fun glDecision(recipe: EditRecipe, glAvailable: Boolean): String = when {
        !glAvailable -> "skipped:no-gles3"
        isIdentity(recipe) -> "skipped:identity"
        else -> "render"
    }

    // ------------------------------------------------------------------------------- internals ----

    /** [value] as a signed, two-decimal number with an ASCII dot on every device. */
    private fun signed(value: Float): String = String.format(Locale.ROOT, "%+.2f", value)

    /** Folds a string into [hash], one character at a time. See [uniformDigest]. */
    private fun foldText(hash: Long, text: String): Long {
        var result = hash
        for (character in text) {
            result = (result xor character.code.toLong()) * FNV_PRIME
        }
        return result
    }

    /** Folds one uniform's payload into [hash]. Every variant is folded by its raw bits. */
    private fun foldValue(hash: Long, value: UniformValue): Long {
        var result = hash
        when (value) {
            is UniformValue.Float1 -> result = foldText(result, value.value.toRawBits().toString())
            is UniformValue.Float2 -> {
                result = foldText(result, value.x.toRawBits().toString())
                result = foldText(result, value.y.toRawBits().toString())
            }
            is UniformValue.Float3 -> {
                result = foldText(result, value.x.toRawBits().toString())
                result = foldText(result, value.y.toRawBits().toString())
                result = foldText(result, value.z.toRawBits().toString())
            }
            is UniformValue.Float4 -> {
                result = foldText(result, value.x.toRawBits().toString())
                result = foldText(result, value.y.toRawBits().toString())
                result = foldText(result, value.z.toRawBits().toString())
                result = foldText(result, value.w.toRawBits().toString())
            }
            is UniformValue.Int1 -> result = foldText(result, value.value.toString())
            is UniformValue.Sampler2D -> result = foldText(result, value.textureUnit.toString())
        }
        return result
    }

    /**
     * Clamps [value] into [min]..[max], replacing NaN and the infinities with [neutral].
     *
     * See [sanitize] for why a non-finite value becomes the neutral value rather than the nearest
     * bound. `-0.0` is folded to `0.0` so that two recipes the user cannot tell apart do not hash
     * apart.
     */
    private fun finite(value: Float, neutral: Float, min: Float, max: Float): Float {
        val safe = if (value.isNaN() || value.isInfinite()) neutral else value
        val clamped = when {
            safe < min -> min
            safe > max -> max
            else -> safe
        }
        // `-0.0f == 0.0f` is true but their bit patterns differ, so return the canonical zero.
        return if (clamped == 0f) 0f else clamped
    }

    /** A rotation of any number of quarter turns, folded into the 0..3 the renderer expects. */
    private fun quarterTurns(value: Int): Int {
        val wrapped = value % QUARTER_TURNS_PER_TURN
        return if (wrapped < 0) wrapped + QUARTER_TURNS_PER_TURN else wrapped
    }

    /**
     * A look id with the "nothing selected" spellings normalised to [NO_LOOK_ID].
     *
     * The mapper tests `look.id == "none"` to decide whether the LUT pass is a pass-through, so a
     * blank id or a `null` that a lenient codec turned into `""` would otherwise be read as *some*
     * look, and the pass would try to sample an atlas the host never built. Normalising here is what
     * makes "no look" and "an absent look" the same state.
     */
    private fun lookId(id: String): String = if (id.isBlank()) NO_LOOK_ID else id

    private fun hsl(mixer: HslMixer, neutral: HslMixer): HslMixer = HslMixer(
        red = band(mixer.red, neutral.red),
        orange = band(mixer.orange, neutral.orange),
        yellow = band(mixer.yellow, neutral.yellow),
        green = band(mixer.green, neutral.green),
        aqua = band(mixer.aqua, neutral.aqua),
        blue = band(mixer.blue, neutral.blue),
        purple = band(mixer.purple, neutral.purple),
        magenta = band(mixer.magenta, neutral.magenta),
    )

    private fun band(band: HslBand, neutral: HslBand): HslBand = HslBand(
        h = finite(band.h, neutral.h, -MAX_LIGHT_AMOUNT, MAX_LIGHT_AMOUNT),
        s = finite(band.s, neutral.s, -MAX_LIGHT_AMOUNT, MAX_LIGHT_AMOUNT),
        l = finite(band.l, neutral.l, -MAX_LIGHT_AMOUNT, MAX_LIGHT_AMOUNT),
    )

    /**
     * Sanitises the four curves without changing their shape.
     *
     * Order is preserved exactly - the curve is interpolated along the points as given, so sorting
     * or deduplicating here would change the picture. An empty list stays empty: `CurveSet` treats
     * "the user cleared this curve" and "this file never mentioned it" as different states and so
     * does this function.
     */
    private fun curves(set: CurveSet): CurveSet = CurveSet(
        rgb = curve(set.rgb),
        r = curve(set.r),
        g = curve(set.g),
        b = curve(set.b),
    )

    private fun curve(points: List<CurvePoint>): List<CurvePoint> {
        val result = ArrayList<CurvePoint>(points.size)
        for (point in points) {
            result.add(
                CurvePoint(
                    x = finite(point.x, 0f, 0f, MAX_UNIT_AMOUNT),
                    y = finite(point.y, 0f, 0f, MAX_UNIT_AMOUNT),
                )
            )
        }
        return result
    }

    private fun grading(grading: Grading): Grading = Grading(
        shadows = gradeBand(grading.shadows),
        midtones = gradeBand(grading.midtones),
        highlights = gradeBand(grading.highlights),
    )

    private fun gradeBand(band: GradeBand): GradeBand = GradeBand(
        h = finite(band.h, 0f, 0f, MAX_TINT_AMOUNT),
        s = finite(band.s, 0f, 0f, MAX_TINT_AMOUNT),
        l = finite(band.l, 0f, 0f, MAX_TINT_AMOUNT),
    )

    private fun effects(effects: EffectsRecipe, neutral: EffectsRecipe): EffectsRecipe =
        EffectsRecipe(
            grain = GrainEffect(
                amount = finite(
                    effects.grain.amount,
                    neutral.grain.amount,
                    0f,
                    MAX_EFFECT_AMOUNT,
                ),
                size = finite(effects.grain.size, neutral.grain.size, 0f, MAX_UNIT_AMOUNT),
                seed = effects.grain.seed,
            ),
            halation = HalationEffect(
                amount = finite(
                    effects.halation.amount,
                    neutral.halation.amount,
                    0f,
                    MAX_EFFECT_AMOUNT,
                ),
                radius = finite(
                    effects.halation.radius,
                    neutral.halation.radius,
                    0f,
                    MAX_UNIT_AMOUNT,
                ),
                threshold = finite(
                    effects.halation.threshold,
                    neutral.halation.threshold,
                    0f,
                    MAX_UNIT_AMOUNT,
                ),
            ),
            glow = GlowEffect(
                amount = finite(
                    effects.glow.amount,
                    neutral.glow.amount,
                    0f,
                    MAX_EFFECT_AMOUNT,
                ),
                radius = finite(effects.glow.radius, neutral.glow.radius, 0f, MAX_UNIT_AMOUNT),
            ),
            leak = LeakEffect(
                amount = finite(
                    effects.leak.amount,
                    neutral.leak.amount,
                    0f,
                    MAX_EFFECT_AMOUNT,
                ),
                hue = finite(effects.leak.hue, neutral.leak.hue, 0f, MAX_UNIT_AMOUNT),
                seed = effects.leak.seed,
            ),
            scratches = TextureEffect(
                amount = finite(
                    effects.scratches.amount,
                    neutral.scratches.amount,
                    0f,
                    MAX_EFFECT_AMOUNT,
                ),
                seed = effects.scratches.seed,
            ),
            dust = TextureEffect(
                amount = finite(
                    effects.dust.amount,
                    neutral.dust.amount,
                    0f,
                    MAX_EFFECT_AMOUNT,
                ),
                seed = effects.dust.seed,
            ),
            motion = MotionEffect(
                amount = finite(
                    effects.motion.amount,
                    neutral.motion.amount,
                    0f,
                    MAX_EFFECT_AMOUNT,
                ),
                angle = finite(
                    effects.motion.angle,
                    neutral.motion.angle,
                    -MAX_MOTION_ANGLE_DEGREES,
                    MAX_MOTION_ANGLE_DEGREES,
                ),
                length = finite(effects.motion.length, neutral.motion.length, 0f, MAX_UNIT_AMOUNT),
            ),
            vignette = VignetteEffect(
                amount = finite(
                    effects.vignette.amount,
                    neutral.vignette.amount,
                    0f,
                    MAX_EFFECT_AMOUNT,
                ),
                radius = finite(
                    effects.vignette.radius,
                    neutral.vignette.radius,
                    0f,
                    MAX_UNIT_AMOUNT,
                ),
                feather = finite(
                    effects.vignette.feather,
                    neutral.vignette.feather,
                    0f,
                    MAX_UNIT_AMOUNT,
                ),
            ),
        )

    /** Clamps a preview scale into the range the mapper accepts, treating a bad one as 1.0. */
    private fun clampPreviewScale(scale: Float): Float =
        finite(scale, 1f, MIN_PREVIEW_SCALE, MAX_PREVIEW_SCALE)

    /** Quarter turns in a full turn. */
    private const val QUARTER_TURNS_PER_TURN: Int = 4

    /** FNV-1a's 64-bit offset basis and prime. Chosen for a stable, well-mixed fold. */
    private const val FNV_OFFSET_BASIS: Long = -0x340d631b7bdddcdbL
    private const val FNV_PRIME: Long = 0x100000001b3L

    /**
     * Folds a recipe's fields into 64 bits in a fixed order.
     *
     * Floats are folded by raw bit pattern rather than by a formatted string: `toString` on a float
     * loses precision (and allocates once per field per slider frame), and `hashCode` is 32 bits.
     * Strings fold character by character with a length prefix, so a concatenation cannot collide
     * with two adjacent fields.
     */
    private class RenderKeyBuilder {
        private var hash: Long = FNV_OFFSET_BASIS

        fun addInt(value: Int) {
            var remaining = value
            repeat(INT_BYTES) {
                hash = (hash xor (remaining and BYTE_MASK).toLong()) * FNV_PRIME
                remaining = remaining shr BITS_PER_BYTE
            }
        }

        fun addFloat(value: Float) {
            addInt(value.toRawBits())
        }

        fun addString(value: String) {
            addInt(value.length)
            for (character in value) {
                addInt(character.code)
            }
        }

        fun addCurve(points: List<CurvePoint>) {
            addInt(points.size)
            for (point in points) {
                addFloat(point.x)
                addFloat(point.y)
            }
        }

        fun addBand(band: HslBand) {
            addFloat(band.h)
            addFloat(band.s)
            addFloat(band.l)
        }

        fun addGrade(band: GradeBand) {
            addFloat(band.h)
            addFloat(band.s)
            addFloat(band.l)
        }

        fun value(): Long = hash

        private companion object {
            const val INT_BYTES: Int = 4
            const val BITS_PER_BYTE: Int = 8
            const val BYTE_MASK: Int = 0xFF
        }
    }
}
