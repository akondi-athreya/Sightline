package app.sightline.feature_develop.gl

import app.sightline.edit.recipe.CurvePoint
import app.sightline.edit.recipe.EditRecipe
import app.sightline.edit.recipe.HslBand
import app.sightline.render.graph.StandardPasses
import app.sightline.render.graph.StandardPipeline
import app.sightline.render.graph.UniformValue

/*
 * The recipe-to-uniform mapper: the only place in the app where a user's edit becomes numbers a
 * shader can read.
 *
 * WHY THIS IS PURE, AND WHY THAT IS THE WHOLE POINT
 *
 * Everything here is a function of (EditRecipe, previewScale, imageSize) and nothing else. No GL
 * context, no Android type, no mutable state, no clock, no I/O. That is not tidiness for its own
 * sake: this is the file where "the slider does not move the photo" gets diagnosed, and it has to be
 * diagnosable without a phone. A wrong uniform name, a value in the wrong unit, a sign flip, a
 * missing clamp - every one of those is invisible at runtime (GLSL has no shared symbol with Kotlin,
 * and `glGetUniformLocation` returns -1 for a name the shader does not declare, so a typo simply
 * does nothing) but is a one-line failure in `RecipeUniformsTest`.
 *
 * The mapper therefore returns plain data. `RecipeUniformsTest` asserts four properties against it:
 * a neutral recipe maps to the values that make every pass a no-op, a recipe value of +1.0 exposure
 * becomes exactly one stop, out-of-range recipe values land inside the shader's documented range,
 * and every uniform name emitted is a name the pipeline actually declares.
 *
 * WHAT IT DELIBERATELY DOES NOT MAP
 *
 * A recipe is a superset of what the shipped pipeline can express. Where the two do not overlap, the
 * mapper drops the field rather than inventing a translation, and says so here. A dropped field is a
 * known, visible gap; an invented translation is a wrong picture that looks plausible.
 *
 *  - `color.calibration` (three primary hue offsets): no calibration pass exists.
 *  - `color.grading`'s hue and saturation: the shipped `grading.frag` takes lift/gamma/gain vec3s and
 *    nothing else. Only the luminance component of each band is mapped. Folding hue into a lift
 *    vector would be inventing a colour model the shader does not implement.
 *  - `effects.scratches` and `effects.dust`: the pipeline ships one `overlay` pass with one artwork
 *    texture. The leak block drives it. Summing three unrelated artworks into one pass would
 *    composite them into each other.
 *  - `effects.vignette.feather`: the shipped vignette has a fixed falloff and takes only a midpoint
 *    and a roundness; `feather` is not the roundness and is not approximated into it.
 *  - `effects.leak.hue`: `overlay.frag` takes artwork, opacity, blend, scale and offset; the hue is
 *    baked into the artwork, not a uniform.
 *  - `frame` (border, date stamp): geometry, not a colour pass; drawn by the exporter, not here.
 *
 * UNITS, STATED ONCE
 *
 *  - exposure: stops (EV), i.e. the shader multiplies linear light by 2^stops. The recipe's exposure
 *    is in the same unit, so the mapping is the identity plus a clamp. +1.0 in the recipe is +1 stop,
 *    a doubling of linear light.
 *  - contrast: a multiplier around a 0.5 linear pivot, where 1.0 is the identity. The recipe's
 *    contrast is a -1..1 amount, so it is mapped as `1 + amount * 0.5`.
 *  - every "amount"/"strength": 0.0 is a pass-through (that is the pipeline's own convention, see
 *    `StandardPipeline.isNeutral`), 1.0 is the full effect.
 *  - pixel-denominated uniforms (grain cell size, blur radii, smear length) are in *image* pixels of
 *    the target being rendered, which is why they are all multiplied by [previewScale]: a preview
 *    rendered at a quarter of the source's height must use a quarter of the pixels, or the preview
 *    will not match the export.
 */

/**
 * One pass's uniform values, as data: the pass name plus the uniforms that pass reads.
 *
 * Keyed by pass name rather than returned as one flat map because several passes share a uniform
 * name - `uAmount` means "highlight roll" to `highlights.frag` and "shadow lift" to `shadows.frag`,
 * and a flat map would silently give both the same value.
 */
data class PassUniforms(
    val passName: String,
    val values: Map<String, UniformValue>
)

/**
 * Maps an [EditRecipe] onto the uniform values the shipped shader library expects.
 *
 * Stateless and pure: see the file header for why, and for the list of recipe fields it deliberately
 * does not map. Every returned value is clamped to the range its shader documents, so a corrupt or
 * out-of-range recipe produces a bounded picture rather than a black frame, a NaN, or a hung `pow`.
 */
object RecipeUniforms {

    /**
     * The image size a caller gets when it does not know the target's pixel size.
     *
     * (1, 1) matches `StandardPipeline.ordered`'s own default and is harmless: the only passes that
     * read `uImageSize` do nothing at their neutral amount, so the value is never used in that case.
     */
    val NEUTRAL_IMAGE_SIZE: UniformValue.Float2 = UniformValue.Float2(1f, 1f)

    /**
     * Maps [recipe] to one [PassUniforms] per pass, in `StandardPipeline.ORDER`.
     *
     * [previewScale] is the ratio of the preview's pixel height to the source's, and is what makes
     * pixel-denominated effects look the same in the preview as in a full-resolution export.
     * [imageSize] is the preview target's pixel size, which cannot be derived from [previewScale]
     * alone - pass the real size, or leave it neutral when every pixel effect is off.
     */
    fun uniformsFor(
        recipe: EditRecipe,
        previewScale: Float,
        imageSize: UniformValue.Float2 = NEUTRAL_IMAGE_SIZE
    ): List<PassUniforms> {
        val scale = clamp(previewScale, MIN_PREVIEW_SCALE, MAX_PREVIEW_SCALE)
        val light = recipe.light
        val color = recipe.color
        val effects = recipe.effects
        val result = ArrayList<PassUniforms>(StandardPipeline.ORDER.size)

        // 1. Exposure, in stops. The recipe's unit is already stops, so this is the identity plus the
        //    documented clamp: a recipe carrying +1.0 renders one stop brighter (linear gain 2.0).
        result.add(
            PassUniforms(
                StandardPipeline.NAME_EXPOSURE,
                linkedMapOf(
                    StandardPasses.UniformNames.EXPOSURE_STOPS to UniformValue.Float1(
                        clamp(light.exposure, -MAX_EXPOSURE_STOPS, MAX_EXPOSURE_STOPS)
                    )
                )
            )
        )

        // 2. Contrast, as a slope around the 0.5 linear pivot. 1.0 is the identity, so the recipe's
        //    symmetric -1..1 amount becomes a symmetric multiplier around it.
        result.add(
            PassUniforms(
                StandardPipeline.NAME_CONTRAST,
                linkedMapOf(
                    StandardPasses.UniformNames.CONTRAST to UniformValue.Float1(
                        clamp(
                            1f + light.contrast * CONTRAST_PER_RECIPE_UNIT,
                            MIN_CONTRAST,
                            MAX_CONTRAST
                        )
                    )
                )
            )
        )

        // 3. Highlights. -1..1, 0 is a pass-through.
        result.add(
            PassUniforms(
                StandardPipeline.NAME_HIGHLIGHTS,
                linkedMapOf(
                    StandardPipeline.UniformNames.AMOUNT to UniformValue.Float1(
                        clamp(light.highlights, -1f, 1f)
                    )
                )
            )
        )

        // 4. Shadows. Same convention as highlights; a separate pass, hence a separate uAmount.
        result.add(
            PassUniforms(
                StandardPipeline.NAME_SHADOWS,
                linkedMapOf(
                    StandardPipeline.UniformNames.AMOUNT to UniformValue.Float1(
                        clamp(light.shadows, -1f, 1f)
                    )
                )
            )
        )

        // 5. Whites and blacks share one pass and one vec2, because they are one operation with two
        //    masks and a second pass would cost a full-screen draw for the other half of a vec2.
        result.add(
            PassUniforms(
                StandardPipeline.NAME_WHITES_BLACKS,
                linkedMapOf(
                    StandardPipeline.UniformNames.AMOUNT to UniformValue.Float2(
                        clamp(light.whites, -1f, 1f),
                        clamp(light.blacks, -1f, 1f)
                    )
                )
            )
        )

        // 6. Fade. The shader's amount is 0..1 (0 = off), while the recipe's is symmetric -1..1. Only
        //    the positive half is meaningful - a matte black point is lifted, never lowered - so a
        //    negative recipe value is clamped to "off" rather than being remapped to something that
        //    would move the neutral point off zero.
        result.add(
            PassUniforms(
                StandardPipeline.NAME_FADE,
                linkedMapOf(
                    StandardPipeline.UniformNames.AMOUNT to UniformValue.Float1(
                        clamp(light.fade, 0f, 1f)
                    )
                )
            )
        )

        // 7. White balance. -1..1 each, both zero is the identity matrix in the shader.
        result.add(
            PassUniforms(
                StandardPipeline.NAME_TEMPERATURE_TINT,
                linkedMapOf(
                    StandardPipeline.UniformNames.AMOUNT to UniformValue.Float2(
                        clamp(light.temperature, -1f, 1f),
                        clamp(light.tint, -1f, 1f)
                    )
                )
            )
        )

        // 8. HSL. One indexed uniform per band, in the shader's band order (red first).
        result.add(
            PassUniforms(
                StandardPipeline.NAME_HSL,
                hslUniforms(color.hsl.red, color.hsl.orange, color.hsl.yellow, color.hsl.green,
                    color.hsl.aqua, color.hsl.blue, color.hsl.purple, color.hsl.magenta)
            )
        )

        // 9. Curves. The ramp itself is a texture owned by a PassResource; the only thing the recipe
        //    contributes is whether the pass should run at all.
        result.add(
            PassUniforms(
                StandardPipeline.NAME_CURVES,
                linkedMapOf(
                    StandardPipeline.UniformNames.AMOUNT to UniformValue.Float1(
                        if (curvesAreIdentity(recipe)) 0f else 1f
                    )
                )
            )
        )

        // 10. Grading. Lift/gamma/gain per zone; the recipe band's luminance becomes the lift and the
        //     other two controls stay at their identity (see the file header for why hue and
        //     saturation are not folded in).
        result.add(
            PassUniforms(
                StandardPipeline.NAME_GRADING,
                gradingUniforms(recipe)
            )
        )

        // 11. Halation. Threshold on linear luma, radius in image pixels.
        result.add(
            PassUniforms(
                StandardPipeline.NAME_HALATION,
                linkedMapOf(
                    StandardPipeline.UniformNames.AMOUNT to UniformValue.Float1(
                        clamp(effects.halation.amount, 0f, 1f)
                    ),
                    StandardPipeline.UniformNames.THRESHOLD to UniformValue.Float1(
                        clamp(effects.halation.threshold, 0f, 1f)
                    ),
                    StandardPipeline.UniformNames.RADIUS to UniformValue.Float1(
                        clamp(
                            clamp(effects.halation.radius, 0f, 1f) * HALATION_RADIUS_PER_UNIT * scale,
                            0f,
                            MAX_HALATION_RADIUS_PX
                        )
                    ),
                    StandardPipeline.UniformNames.IMAGE_SIZE to imageSize
                )
            )
        )

        // 12. Glow. The recipe's glow block carries no threshold, so the pipeline's own default is
        //     used rather than a number invented here.
        result.add(
            PassUniforms(
                StandardPipeline.NAME_GLOW,
                linkedMapOf(
                    StandardPipeline.UniformNames.AMOUNT to UniformValue.Float1(
                        clamp(effects.glow.amount, 0f, 1f)
                    ),
                    StandardPipeline.UniformNames.THRESHOLD to UniformValue.Float1(
                        StandardPipeline.DEFAULT_GLOW_THRESHOLD
                    ),
                    StandardPipeline.UniformNames.RADIUS to UniformValue.Float1(
                        clamp(
                            clamp(effects.glow.radius, 0f, 1f) * GLOW_RADIUS_PER_UNIT * scale,
                            0f,
                            MAX_GLOW_RADIUS_PX
                        )
                    ),
                    StandardPipeline.UniformNames.IMAGE_SIZE to imageSize
                )
            )
        )

        // 13. Grain. The cell size is in image pixels so the preview and the export agree; the seed
        //     is carried through as a float so the same recipe renders the same grain twice.
        result.add(
            PassUniforms(
                StandardPipeline.NAME_GRAIN,
                linkedMapOf(
                    StandardPipeline.UniformNames.AMOUNT to UniformValue.Float1(
                        clamp(effects.grain.amount, 0f, 1f)
                    ),
                    StandardPipeline.UniformNames.IMAGE_SIZE to imageSize,
                    StandardPipeline.UniformNames.GRAIN_SIZE to UniformValue.Float1(
                        clamp(
                            grainSizePixels(effects.grain.size) * scale,
                            MIN_GRAIN_SIZE_PX,
                            MAX_GRAIN_SIZE_PX
                        )
                    ),
                    StandardPipeline.UniformNames.GRAIN_ROUGHNESS to UniformValue.Float1(
                        StandardPipeline.DEFAULT_GRAIN_ROUGHNESS
                    ),
                    StandardPipeline.UniformNames.SEED to UniformValue.Float1(
                        effects.grain.seed.toFloat()
                    )
                )
            )
        )

        // 14. Overlay. One artwork, one blend mode. The leak block drives it; scratches and dust have
        //     no pass of their own (see the file header).
        result.add(
            PassUniforms(
                StandardPipeline.NAME_OVERLAY,
                linkedMapOf(
                    StandardPipeline.UniformNames.AMOUNT to UniformValue.Float1(
                        clamp(effects.leak.amount, 0f, 1f)
                    ),
                    StandardPipeline.UniformNames.BLEND_MODE to UniformValue.Int1(
                        StandardPipeline.OverlayBlend.SCREEN.glslValue
                    ),
                    StandardPipeline.UniformNames.OVERLAY_SCALE to UniformValue.Float1(1f),
                    StandardPipeline.UniformNames.OVERLAY_OFFSET to UniformValue.Float2(0f, 0f)
                )
            )
        )

        // 15. Motion. The recipe measures degrees clockwise from the horizontal in image space (y
        //     down); the shader measures radians counter-clockwise from +x in GL space (y up). The
        //     same visual direction is therefore the negated angle, which is why the sign flips.
        result.add(
            PassUniforms(
                StandardPipeline.NAME_MOTION,
                linkedMapOf(
                    StandardPipeline.UniformNames.AMOUNT to UniformValue.Float1(
                        clamp(effects.motion.amount, 0f, 1f)
                    ),
                    StandardPipeline.UniformNames.MOTION_ANGLE to UniformValue.Float1(
                        -clamp(effects.motion.angle, -MAX_MOTION_ANGLE_DEGREES, MAX_MOTION_ANGLE_DEGREES) *
                            DEGREES_TO_RADIANS
                    ),
                    StandardPipeline.UniformNames.MOTION_LENGTH to UniformValue.Float1(
                        clamp(
                            clamp(effects.motion.length, 0f, 1f) * MAX_MOTION_LENGTH_PX * scale,
                            0f,
                            MAX_MOTION_LENGTH_PX
                        )
                    ),
                    StandardPipeline.UniformNames.IMAGE_SIZE to imageSize
                )
            )
        )

        // 16. Vignette. The recipe's radius is the normalised point where darkening starts, which is
        //     exactly the shader's midpoint. Feather has no uniform (see the file header).
        result.add(
            PassUniforms(
                StandardPipeline.NAME_VIGNETTE,
                linkedMapOf(
                    StandardPipeline.UniformNames.AMOUNT to UniformValue.Float1(
                        clamp(effects.vignette.amount, 0f, 1f)
                    ),
                    StandardPipeline.UniformNames.IMAGE_SIZE to imageSize,
                    StandardPipeline.UniformNames.VIGNETTE_MIDPOINT to UniformValue.Float1(
                        clamp(effects.vignette.radius, 0f, 1f)
                    ),
                    StandardPipeline.UniformNames.VIGNETTE_ROUNDNESS to UniformValue.Float1(0f)
                )
            )
        )

        // 17. The LUT, last, because a .cube look is authored against a finished image.
        result.add(
            PassUniforms(
                StandardPipeline.NAME_LUT,
                lutUniforms(recipe)
            )
        )

        return result
    }

    /**
     * The LUT pass's uniforms.
     *
     * The strength is always emitted, because the shader needs a defined value and 0.0 is its
     * pass-through. The lattice size and domain are emitted only when a look is actually applied:
     * they describe the atlas the host must upload, and at strength 0 the shader mixes straight back
     * to the input, so there is nothing for them to describe. Emitting them unconditionally would
     * also invite the host to trust a lattice size the atlas never agreed to.
     */
    private fun lutUniforms(recipe: EditRecipe): Map<String, UniformValue> {
        val uniforms = linkedMapOf<String, UniformValue>()
        val strength = if (recipe.look.id == NO_LOOK_ID) 0f else clamp(recipe.look.strength, 0f, 1f)
        uniforms[StandardPasses.UniformNames.LUT_STRENGTH] = UniformValue.Float1(strength)
        if (strength > 0f) {
            uniforms[StandardPasses.UniformNames.LUT_SIZE] = UniformValue.Int1(LUT_LATTICE_SIZE)
            uniforms[StandardPasses.UniformNames.DOMAIN_MIN] = UniformValue.Float3(0f, 0f, 0f)
            uniforms[StandardPasses.UniformNames.DOMAIN_MAX] = UniformValue.Float3(1f, 1f, 1f)
        }
        return uniforms
    }

    /**
     * The HSL pass's uniforms: a global amount plus one `vec3` per band.
     *
     * The amount is derived from the bands rather than carried in the recipe, because the recipe has
     * no global HSL strength - the mixer's strength is the bands themselves. Emitting 0 when every
     * band is zero is what makes a neutral recipe a genuine pass-through here instead of a draw that
     * happens to compute the identity.
     */
    private fun hslUniforms(vararg bands: HslBand): Map<String, UniformValue> {
        val uniforms = linkedMapOf<String, UniformValue>()
        var anyNonZero = false
        for (index in bands.indices) {
            val band = bands[index]
            if (band.h != 0f || band.s != 0f || band.l != 0f) {
                anyNonZero = true
            }
            uniforms[StandardPipeline.UniformNames.band(index)] = UniformValue.Float3(
                clamp(band.h, -1f, 1f) * HUE_DEGREES_PER_UNIT,
                clamp(band.s, -1f, 1f),
                clamp(band.l, -1f, 1f)
            )
        }
        uniforms[StandardPipeline.UniformNames.AMOUNT] = UniformValue.Float1(if (anyNonZero) 1f else 0f)
        return uniforms
    }

    /**
     * The grading pass's uniforms: nine `vec3`s plus an amount.
     *
     * A zone's recipe luminance becomes its lift; gamma and gain stay at their identities. The amount
     * is derived from the bands for the same reason as the HSL amount - and it is the amount, not the
     * nine vectors, that makes a neutral grade free: `grading.frag` returns its input at amount 0
     * before it touches the vectors.
     */
    private fun gradingUniforms(recipe: EditRecipe): Map<String, UniformValue> {
        val grading = recipe.color.grading
        val uniforms = linkedMapOf<String, UniformValue>()
        val shadow = grading.shadows
        val mid = grading.midtones
        val high = grading.highlights
        val anyNonZero = shadow.l != 0f || mid.l != 0f || high.l != 0f ||
            shadow.h != 0f || shadow.s != 0f ||
            mid.h != 0f || mid.s != 0f ||
            high.h != 0f || high.s != 0f
        uniforms[StandardPipeline.UniformNames.AMOUNT] = UniformValue.Float1(if (anyNonZero) 1f else 0f)
        uniforms[StandardPipeline.UniformNames.SHADOW_LIFT] = liftOf(shadow.l)
        uniforms[StandardPipeline.UniformNames.SHADOW_GAMMA] = NEUTRAL_GAMMA
        uniforms[StandardPipeline.UniformNames.SHADOW_GAIN] = NEUTRAL_GAIN
        uniforms[StandardPipeline.UniformNames.MID_LIFT] = liftOf(mid.l)
        uniforms[StandardPipeline.UniformNames.MID_GAMMA] = NEUTRAL_GAMMA
        uniforms[StandardPipeline.UniformNames.MID_GAIN] = NEUTRAL_GAIN
        uniforms[StandardPipeline.UniformNames.HIGH_LIFT] = liftOf(high.l)
        uniforms[StandardPipeline.UniformNames.HIGH_GAMMA] = NEUTRAL_GAMMA
        uniforms[StandardPipeline.UniformNames.HIGH_GAIN] = NEUTRAL_GAIN
        return uniforms
    }

    /** A zone lift is an achromatic offset: the same value in all three channels. */
    private fun liftOf(luminance: Float): UniformValue.Float3 {
        val value = clamp(luminance, 0f, 1f)
        return UniformValue.Float3(value, value, value)
    }

    /**
     * True when every curve in [recipe] is the canonical two-point diagonal.
     *
     * Deliberately conservative: a hand-edited curve that happens to be collinear is treated as an
     * edit and the pass runs. Drawing a pass that does nothing costs one full-screen draw; skipping
     * one that does something is a wrong picture.
     */
    private fun curvesAreIdentity(recipe: EditRecipe): Boolean {
        val curves = recipe.color.curves
        return curves.rgb == IDENTITY_CURVE &&
            curves.r == IDENTITY_CURVE &&
            curves.g == IDENTITY_CURVE &&
            curves.b == IDENTITY_CURVE
    }

    /** The grain cell size in image pixels, before the preview scale is applied. */
    private fun grainSizePixels(recipeSize: Float): Float =
        StandardPipeline.DEFAULT_GRAIN_SIZE * (GRAIN_SIZE_AT_ZERO + clamp(recipeSize, 0f, 1f))

    /**
     * Clamps [value] into [min]..[max], treating NaN as [min].
     *
     * A NaN reaching a uniform is worse than a wrong number: `pow(nan, ...)` and `mix(..., nan)`
     * propagate it across the whole frame, and on some drivers a NaN in a fragment shader's output
     * leaves the buffer undefined. A recipe is decoded from a file, so NaN is a real possibility.
     */
    private fun clamp(value: Float, min: Float, max: Float): Float {
        if (value.isNaN()) {
            return min
        }
        if (value < min) {
            return min
        }
        if (value > max) {
            return max
        }
        return value
    }

    /** The recipe's "no look" sentinel, from `LookRecipe`'s default. */
    const val NO_LOOK_ID: String = "none"

    /** The most exposure a recipe can ask for, in stops. Two doublings is already a lot of light. */
    const val MAX_EXPOSURE_STOPS: Float = 4f

    /** How much contrast one unit of the recipe's -1..1 amount buys. */
    const val CONTRAST_PER_RECIPE_UNIT: Float = 0.5f

    /** Contrast below this flattens the image to nothing; above it, the shader's pivot inverts. */
    const val MIN_CONTRAST: Float = 0.25f

    /** Contrast's ceiling. Past this the image is two-tone, and `pow` starts losing precision. */
    const val MAX_CONTRAST: Float = 4f

    /** Hue degrees per unit of a band's `h`, so a full-band edit is a half turn. */
    const val HUE_DEGREES_PER_UNIT: Float = 180f

    /** The recipe's default halation radius, which [HALATION_RADIUS_PER_UNIT] is anchored to. */
    const val DEFAULT_HALATION_RECIPE_RADIUS: Float = 0.4f

    /** The recipe's default glow radius, which [GLOW_RADIUS_PER_UNIT] is anchored to. */
    const val DEFAULT_GLOW_RECIPE_RADIUS: Float = 0.3f

    /**
     * Halation radius in image pixels per unit of the recipe's normalised radius.
     *
     * Anchored to the pipeline's own default so the two cannot drift: a recipe at its default radius
     * produces exactly `StandardPipeline.DEFAULT_HALATION_RADIUS` pixels at full resolution.
     */
    const val HALATION_RADIUS_PER_UNIT: Float =
        StandardPipeline.DEFAULT_HALATION_RADIUS / DEFAULT_HALATION_RECIPE_RADIUS

    /** Halation's radius ceiling in image pixels; twelve taps per pixel get expensive past this. */
    const val MAX_HALATION_RADIUS_PX: Float = 96f

    /** Glow radius in image pixels per unit of the recipe's normalised radius. */
    const val GLOW_RADIUS_PER_UNIT: Float =
        StandardPipeline.DEFAULT_GLOW_RADIUS / DEFAULT_GLOW_RECIPE_RADIUS

    /** Glow's radius ceiling in image pixels. */
    const val MAX_GLOW_RADIUS_PX: Float = 64f

    /** Grain cell size multiplier at a recipe size of 0: half the pipeline's default. */
    const val GRAIN_SIZE_AT_ZERO: Float = 0.5f

    /** Smallest grain cell, in image pixels. Below a pixel the noise aliases into the grid. */
    const val MIN_GRAIN_SIZE_PX: Float = 0.25f

    /** Largest grain cell, in image pixels. */
    const val MAX_GRAIN_SIZE_PX: Float = 32f

    /** Motion smear length in image pixels at a recipe length of 1.0. */
    const val MAX_MOTION_LENGTH_PX: Float = 64f

    /** Motion angles beyond a full turn are clamped rather than wrapped, so a bad recipe is visible. */
    const val MAX_MOTION_ANGLE_DEGREES: Float = 360f

    /** The lattice the host's atlas must be built at when a look is applied. */
    const val LUT_LATTICE_SIZE: Int = 33

    /** A preview smaller than this fraction of the source is a bug, not a preview. */
    const val MIN_PREVIEW_SCALE: Float = 0.01f

    /** A preview larger than this multiple of the source would mean upscaling; clamp it. */
    const val MAX_PREVIEW_SCALE: Float = 4f

    private const val DEGREES_TO_RADIANS: Float = 0.017453292519943295f

    private val IDENTITY_CURVE: List<CurvePoint> = listOf(CurvePoint(0f, 0f), CurvePoint(1f, 1f))

    private val NEUTRAL_GAMMA: UniformValue.Float3 = UniformValue.Float3(1f, 1f, 1f)

    private val NEUTRAL_GAIN: UniformValue.Float3 = UniformValue.Float3(1f, 1f, 1f)
}
