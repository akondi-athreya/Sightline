package app.sightline.render.graph

/**
 * The film engine's pass library as pure data, in pipeline order.
 *
 * ## Why this is a separate object from [StandardPasses]
 *
 * [StandardPasses] (in `RenderGraph.kt`) already holds the first three passes this milestone shipped -
 * exposure, contrast and the LUT - and it cannot be modified by this milestone. Kotlin does not allow a
 * second `object StandardPasses` in the same package, so the ordered pipeline lives here under its own
 * name and *delegates* to [StandardPasses] for those three. Delegation rather than duplication is the
 * point: the uniform names for exposure, contrast and the LUT exist in exactly one place, so they cannot
 * drift between the old builders and the pipeline that now uses them.
 *
 * ## No GL calls, on purpose
 *
 * Nothing here touches `GLES30`, a context, or a texture. Every function returns a [PassDescription] -
 * a name, a flag, and an ordered map of [UniformValue]s - which means the entire pipeline shape can be
 * built, printed, compared and asserted in a plain JVM unit test. The GL path is
 * [GlShaderPass] plus the `when` in `GlProgram.setUniform`, and neither of them knows anything about
 * film looks. That split is what makes "the pass order is wrong" and "the uniform name is wrong" two
 * cheap, deterministic test failures instead of two bugs found by looking at a phone.
 *
 * ## The order, and why it is this order
 *
 * ```
 * exposure -> contrast -> highlights -> shadows -> whites/blacks -> fade
 *   -> temperature/tint -> hsl -> curves -> grading
 *   -> halation -> glow -> grain -> overlay -> motion -> vignette -> lut
 * ```
 *
 * The reasoning, stage by stage:
 *
 *  1. **Global tone first** (exposure, contrast). These set where the image sits in the scale; every
 *     later pass is a function of that position, so they run before anything that reads it.
 *  2. **The masked ends next** (highlights, shadows, whites/blacks, fade). Each of these is a move on a
 *     part of the scale that the previous stage has just established. Fade is last among them because
 *     it lifts the black point, and a black point lifted before the shadow controls would make their
 *     masks measure the wrong thing.
 *  3. **Colour before tone curves**: temperature/tint and HSL are per-pixel colour operations, and a
 *     tone curve applied afterwards shapes the result of the white balance rather than the other way
 *     round - which is how a colourist works (balance, then shape).
 *  4. **Curves, then grading.** The curve is the user's own hand-drawn tone map; the grade is a
 *     three-zone lift/gamma/gain on top of it. Grading after the curve means the grade's zone weights
 *     measure the tones the user actually sees.
 *  5. **The optical effects** (halation, glow). These bloom the highlights, so they must see the final
 *     tonal shape - a bloom computed before the curve would bloom the wrong pixels.
 *  6. **Grain, then overlay.** Grain sits on the image; the overlay (leaks, scratches, dust) sits on top
 *     of the grain, because that is the physical order: the grain is in the emulsion, the scratch is on
 *     the surface.
 *  7. **Motion, then vignette.** Motion spreads the fully formed image. The vignette darkens the corners
 *     of the final frame, including anything the overlay and the smear put there - a vignette before
 *     them would leave a bright leak in a darkened corner.
 *  8. **The LUT last.** A `.cube` look is authored against a finished, display-referred image. Anything
 *     after it would be applied outside the look's intended domain.
 *
 * ## Neutral is a pass-through, and that is why every pass can stay enabled
 *
 * Every shader in this library returns its input texel untouched when its strength is neutral - not
 * "mathematically close to", but bit-identical, because each one early-returns before the sRGB round
 * trip. That guarantee is what lets [ordered] hand back all seventeen passes enabled with neutral
 * values: turning an effect off is setting a number to its neutral value, with no visible jump and no
 * change in the ping-pong shape. It is also a cost: seventeen full-screen draws at neutral is seventeen
 * draws of nothing. A caller that cares about frame time should set `enabled = false` on the passes whose
 * value is neutral; [isNeutral] exists to make that a one-liner rather than a hand-written condition per
 * pass.
 */
object StandardPipeline {

    /**
     * Every uniform name this pipeline sets, in one place.
     *
     * The names are string literals because GLSL has no shared symbol with Kotlin; the only defence
     * against a rename on one side is a test that reads the `.frag` files and checks each of these names
     * appears in the shader that uses it. `StandardPassesContractTest` does exactly that. A uniform that
     * exists in only one of the two places does not fail at compile time and does not fail at link time -
     * `glGetUniformLocation` simply returns -1 and the effect silently does nothing - which is why this
     * check is worth its own test.
     */
    object UniformNames {

        /** The pass input, always on texture unit 0. Present in every shader in the library. */
        const val INPUT: String = "uInput"

        /** The single strength every new pass takes. Neutral is 0.0 for all of them. */
        const val AMOUNT: String = "uAmount"

        /** The target's pixel size, needed by any pass that works in pixels rather than in UVs. */
        const val IMAGE_SIZE: String = "uImageSize"

        /** The 256 x 1 curve ramp. */
        const val CURVE: String = "uCurve"

        /** The overlay artwork for leaks, scratches and dust. */
        const val OVERLAY: String = "uOverlay"

        /** Overlay blend mode: 0 screen, 1 add, 2 multiply. Mirrors [OverlayBlend]. */
        const val BLEND_MODE: String = "uBlendMode"

        /** Overlay scale about the frame centre. */
        const val OVERLAY_SCALE: String = "uScale"

        /** Overlay pan in frame-normalised units. */
        const val OVERLAY_OFFSET: String = "uOffset"

        /** Highlight threshold for halation and glow, on linear luma. */
        const val THRESHOLD: String = "uThreshold"

        /** Blur radius in image pixels for halation and glow. */
        const val RADIUS: String = "uRadius"

        /** Grain cell size in image pixels. */
        const val GRAIN_SIZE: String = "uGrainSize"

        /** Blend between the fine and coarse grain octaves. */
        const val GRAIN_ROUGHNESS: String = "uGrainRoughness"

        /** Noise field selector, so a render is reproducible. */
        const val SEED: String = "uSeed"

        /** Motion smear direction in radians from +x. */
        const val MOTION_ANGLE: String = "uMotionAngle"

        /** Motion smear length in image pixels. */
        const val MOTION_LENGTH: String = "uMotionLength"

        /** Vignette radius at which the falloff starts, in normalised frame units. */
        const val VIGNETTE_MIDPOINT: String = "uVignetteMidpoint"

        /** Vignette shape: 0 circular, 1 square. */
        const val VIGNETTE_ROUNDNESS: String = "uVignetteRoundness"

        /** Lift/gamma/gain for the shadows, midtones and highlights. Nine vec3s. */
        const val SHADOW_LIFT: String = "uShadowLift"
        const val SHADOW_GAMMA: String = "uShadowGamma"
        const val SHADOW_GAIN: String = "uShadowGain"
        const val MID_LIFT: String = "uMidLift"
        const val MID_GAMMA: String = "uMidGamma"
        const val MID_GAIN: String = "uMidGain"
        const val HIGH_LIFT: String = "uHighLift"
        const val HIGH_GAMMA: String = "uHighGamma"
        const val HIGH_GAIN: String = "uHighGain"

        /** The eight HSL bands, declared in the shader as `uniform vec3 uBands[8]`. */
        const val BANDS: String = "uBands"

        /**
         * The uniform name of one HSL band.
         *
         * GLSL exposes each element of a uniform array as its own location, and both `uBands[3]` and
         * `uBands` (which means element 0) are valid names for `glGetUniformLocation`. The indexed form
         * is used for every element because it is the only form that addresses elements 1 to 7, and
         * having one spelling for all eight keeps the test that checks these names against the shader
         * from needing a special case for the first one.
         */
        fun band(index: Int): String {
            require(index in 0 until HSL_BAND_COUNT) {
                "HSL band index must be 0..${HSL_BAND_COUNT - 1}, was $index"
            }
            return "$BANDS[$index]"
        }
    }

    /** Number of HSL bands: red, orange, yellow, green, aqua, blue, purple, magenta. */
    const val HSL_BAND_COUNT: Int = 8

    // Pass names. These are the identity of a pass in the description model, in the graph's duplicate
    // check, and in the UI's handle, so they are constants rather than literals at each call site.
    // The first three live in StandardPasses and are re-exported here so a caller never needs both.

    /** Exposure in stops. */
    const val NAME_EXPOSURE: String = StandardPasses.NAME_EXPOSURE

    /** Contrast about a 0.5 linear pivot. */
    const val NAME_CONTRAST: String = StandardPasses.NAME_CONTRAST

    /** Luma-masked highlight roll. */
    const val NAME_HIGHLIGHTS: String = "highlights"

    /** Luma-masked shadow lift or crush. */
    const val NAME_SHADOWS: String = "shadows"

    /** The extreme ends of the scale only. */
    const val NAME_WHITES_BLACKS: String = "whites_blacks"

    /** The matte print black point. */
    const val NAME_FADE: String = "fade"

    /** White balance. */
    const val NAME_TEMPERATURE_TINT: String = "temperature_tint"

    /** Eight-band hue, saturation and luminance. */
    const val NAME_HSL: String = "hsl"

    /** The user's tone curve, from a 256 x 1 ramp. */
    const val NAME_CURVES: String = "curves"

    /** Three-zone lift/gamma/gain. */
    const val NAME_GRADING: String = "grading"

    /** Red-orange bloom around the highlights. */
    const val NAME_HALATION: String = "halation"

    /** Tight white bloom around the highlights. */
    const val NAME_GLOW: String = "glow"

    /** Procedural film grain. */
    const val NAME_GRAIN: String = "grain"

    /** Leaks, scratches and dust, composited from a texture. */
    const val NAME_OVERLAY: String = "overlay"

    /** Directional smear. */
    const val NAME_MOTION: String = "motion"

    /** Corner falloff. */
    const val NAME_VIGNETTE: String = "vignette"

    /** The 3D LUT look. */
    const val NAME_LUT: String = StandardPasses.NAME_LUT

    /**
     * The canonical pipeline order, as pass names.
     *
     * This is the list a test asserts against, and the list [ordered] is built in. It is deliberately a
     * plain `List<String>` and not derived from [ordered] at runtime, so that a reordering of [ordered]
     * is caught rather than silently blessed.
     */
    val ORDER: List<String> = listOf(
        NAME_EXPOSURE,
        NAME_CONTRAST,
        NAME_HIGHLIGHTS,
        NAME_SHADOWS,
        NAME_WHITES_BLACKS,
        NAME_FADE,
        NAME_TEMPERATURE_TINT,
        NAME_HSL,
        NAME_CURVES,
        NAME_GRADING,
        NAME_HALATION,
        NAME_GLOW,
        NAME_GRAIN,
        NAME_OVERLAY,
        NAME_MOTION,
        NAME_VIGNETTE,
        NAME_LUT
    )

    /** Blend modes for [overlay]. Values are mirrored by the constants in `overlay.frag`. */
    enum class OverlayBlend(val glslValue: Int) {
        /** Light spilling across the frame. Adds light, never subtracts. The default. */
        SCREEN(0),

        /** A hot leak that should blow out. */
        ADD(1),

        /** Dirt, dust and scratches: they remove light rather than add it. */
        MULTIPLY(2)
    }

    /** Neutral HSL bands: no hue shift, no saturation change, no luminance change. */
    val NEUTRAL_BANDS: List<UniformValue.Float3> =
        List(HSL_BAND_COUNT) { UniformValue.Float3(0f, 0f, 0f) }

    /** Neutral lift: no offset. */
    private val NEUTRAL_LIFT = UniformValue.Float3(0f, 0f, 0f)

    /** Neutral gamma: 1.0, the identity of `pow(x, 1.0)`. */
    private val NEUTRAL_GAMMA = UniformValue.Float3(1f, 1f, 1f)

    /** Neutral gain: 1.0, the identity of a multiply. */
    private val NEUTRAL_GAIN = UniformValue.Float3(1f, 1f, 1f)


    /**
     * Exposure in stops, applied in linear light. Delegates to [StandardPasses] so the uniform name
     * exists in one place. Zero stops is the identity.
     */
    fun exposure(exposureStops: Float, enabled: Boolean = true): PassDescription =
        StandardPasses.exposure(exposureStops, enabled)

    /** Contrast about a 0.5 linear pivot. Delegates to [StandardPasses]. 1.0 is the identity. */
    fun contrast(contrast: Float, enabled: Boolean = true): PassDescription =
        StandardPasses.contrast(contrast, enabled)

    /**
     * The 3D LUT look, sampled from a 2D atlas with tetrahedral interpolation.
     *
     * Delegates to [StandardPasses]. A strength of 0.0 is a pass-through by the shader's own `mix`, so
     * this pass is safe at its neutral too.
     */
    fun lut(
        size: Int,
        strength: Float,
        textureUnit: Int,
        domainMin: UniformValue.Float3 = UniformValue.Float3(0f, 0f, 0f),
        domainMax: UniformValue.Float3 = UniformValue.Float3(1f, 1f, 1f),
        enabled: Boolean = true
    ): PassDescription = StandardPasses.lut(size, strength, textureUnit, domainMin, domainMax, enabled)

    /**
     * A luma-masked roll of the highlights.
     *
     * [amount] is -1.0 to 1.0: positive brightens the highlights by up to one stop, negative recovers
     * them. 0.0 is a pass-through. Midtones and shadows are untouched at any value, because the mask
     * closes at middle grey.
     */
    fun highlights(amount: Float, enabled: Boolean = true): PassDescription {
        val uniforms = linkedMapOf<String, UniformValue>()
        uniforms[UniformNames.INPUT] = input()
        uniforms[UniformNames.AMOUNT] = UniformValue.Float1(amount)
        return PassDescription(NAME_HIGHLIGHTS, enabled, uniforms)
    }

    /**
     * A luma-masked lift or crush of the shadows.
     *
     * [amount] is -1.0 to 1.0: positive lifts the black point, negative crushes it. 0.0 is a
     * pass-through. Midtones are untouched at any value, because the mask closes at middle grey.
     */
    fun shadows(amount: Float, enabled: Boolean = true): PassDescription {
        val uniforms = linkedMapOf<String, UniformValue>()
        uniforms[UniformNames.INPUT] = input()
        uniforms[UniformNames.AMOUNT] = UniformValue.Float1(amount)
        return PassDescription(NAME_SHADOWS, enabled, uniforms)
    }

    /**
     * The two extreme ends of the scale, and nothing between them.
     *
     * [whites] is -1.0 to 1.0 and only acts above 0.85 encoded luma; [blacks] is -1.0 to 1.0 and only
     * acts below 0.15 encoded luma. Both zero is a pass-through. They share one pass because they are
     * one operation with two masks, and a separate pass would cost a full-screen draw and a ping-pong
     * swap for the second half of a vec2.
     */
    fun whitesBlacks(whites: Float, blacks: Float, enabled: Boolean = true): PassDescription {
        val uniforms = linkedMapOf<String, UniformValue>()
        uniforms[UniformNames.INPUT] = input()
        uniforms[UniformNames.AMOUNT] = UniformValue.Float2(whites, blacks)
        return PassDescription(NAME_WHITES_BLACKS, enabled, uniforms)
    }

    /**
     * The matte film black point.
     *
     * [amount] is 0.0 (off) to 1.0 (full fade): it lifts the black point and takes a little contrast off
     * the top at the same time, which is what a faded print looks like. 0.0 is a pass-through.
     */
    fun fade(amount: Float, enabled: Boolean = true): PassDescription {
        val uniforms = linkedMapOf<String, UniformValue>()
        uniforms[UniformNames.INPUT] = input()
        uniforms[UniformNames.AMOUNT] = UniformValue.Float1(amount)
        return PassDescription(NAME_FADE, enabled, uniforms)
    }

    /**
     * White balance.
     *
     * [temperature] is -1.0 (cool) to 1.0 (warm) and [tint] is -1.0 (green) to 1.0 (magenta). Both zero
     * is a pass-through, and the matrix at zero is the identity, so the slider's midpoint is the neutral
     * of the effect as well as of the numbers.
     */
    fun temperatureTint(temperature: Float, tint: Float, enabled: Boolean = true): PassDescription {
        val uniforms = linkedMapOf<String, UniformValue>()
        uniforms[UniformNames.INPUT] = input()
        uniforms[UniformNames.AMOUNT] = UniformValue.Float2(temperature, tint)
        return PassDescription(NAME_TEMPERATURE_TINT, enabled, uniforms)
    }

    /**
     * Eight-band hue, saturation and luminance.
     *
     * [bands] has one entry per hue band - red, orange, yellow, green, aqua, blue, purple, magenta - and
     * each entry is `(hue shift in degrees, saturation delta, luminance in stops)`. All-zero bands are a
     * pass-through, and [amount] of 0.0 is a pass-through whatever the bands say, so the pass can be left
     * enabled while the band editor is open.
     *
     * Each band is set as its own indexed uniform (`uBands[0]` ... `uBands[7]`) because the graph's
     * [UniformValue] model describes one scalar, vector or sampler at a time and a uniform array is
     * addressed element by element in GL anyway.
     */
    fun hsl(
        amount: Float,
        bands: List<UniformValue.Float3> = NEUTRAL_BANDS,
        enabled: Boolean = true
    ): PassDescription {
        require(bands.size == HSL_BAND_COUNT) {
            "HSL needs exactly $HSL_BAND_COUNT bands, was ${bands.size}"
        }
        val uniforms = linkedMapOf<String, UniformValue>()
        uniforms[UniformNames.INPUT] = input()
        uniforms[UniformNames.AMOUNT] = UniformValue.Float1(amount)
        for (index in bands.indices) {
            uniforms[UniformNames.band(index)] = bands[index]
        }
        return PassDescription(NAME_HSL, enabled, uniforms)
    }

    /**
     * The user's tone curve, sampled from a 256 x 1 ramp texture.
     *
     * The ramp's channels are the red, green and blue curves, and its alpha is the composite curve -
     * see `curves.frag`. The texture is a [PassResource] owned by the caller, not a uniform value: it
     * has a lifecycle and must be released, so only the unit it is bound to is described here.
     *
     * [amount] of 0.0 is a pass-through, and so is an unedited (identity) ramp.
     */
    fun curves(amount: Float, textureUnit: Int, enabled: Boolean = true): PassDescription {
        val uniforms = linkedMapOf<String, UniformValue>()
        uniforms[UniformNames.INPUT] = input()
        uniforms[UniformNames.CURVE] = UniformValue.Sampler2D(textureUnit)
        uniforms[UniformNames.AMOUNT] = UniformValue.Float1(amount)
        return PassDescription(NAME_CURVES, enabled, uniforms)
    }

    /**
     * Three-zone lift/gamma/gain.
     *
     * Each zone takes a `(red, green, blue)` triple for each of the three controls. The neutral grade -
     * the defaults below - is lift 0, gamma 1, gain 1, which is the identity; [amount] of 0.0 is a
     * pass-through as well, so a UI that keeps the grade's values while the user is dragging its
     * strength has nothing to undo.
     */
    fun grading(
        shadowLift: UniformValue.Float3 = NEUTRAL_LIFT,
        shadowGamma: UniformValue.Float3 = NEUTRAL_GAMMA,
        shadowGain: UniformValue.Float3 = NEUTRAL_GAIN,
        midLift: UniformValue.Float3 = NEUTRAL_LIFT,
        midGamma: UniformValue.Float3 = NEUTRAL_GAMMA,
        midGain: UniformValue.Float3 = NEUTRAL_GAIN,
        highLift: UniformValue.Float3 = NEUTRAL_LIFT,
        highGamma: UniformValue.Float3 = NEUTRAL_GAMMA,
        highGain: UniformValue.Float3 = NEUTRAL_GAIN,
        amount: Float = 1f,
        enabled: Boolean = true
    ): PassDescription {
        val uniforms = linkedMapOf<String, UniformValue>()
        uniforms[UniformNames.INPUT] = input()
        uniforms[UniformNames.AMOUNT] = UniformValue.Float1(amount)
        uniforms[UniformNames.SHADOW_LIFT] = shadowLift
        uniforms[UniformNames.SHADOW_GAMMA] = shadowGamma
        uniforms[UniformNames.SHADOW_GAIN] = shadowGain
        uniforms[UniformNames.MID_LIFT] = midLift
        uniforms[UniformNames.MID_GAMMA] = midGamma
        uniforms[UniformNames.MID_GAIN] = midGain
        uniforms[UniformNames.HIGH_LIFT] = highLift
        uniforms[UniformNames.HIGH_GAMMA] = highGamma
        uniforms[UniformNames.HIGH_GAIN] = highGain
        return PassDescription(NAME_GRADING, enabled, uniforms)
    }

    /**
     * The red-orange bloom around the highlights.
     *
     * [threshold] is on linear luma: pixels below it contribute nothing to the halo, which is what keeps
     * the bloom on the highlights instead of on the whole image. [radius] is in image pixels and
     * [imageSize] is the pixel size of the target being rendered - the two together are how the shader
     * turns a radius in pixels into a UV offset, and passing the wrong size is the one way this pass
     * silently misbehaves.
     *
     * [amount] of 0.0 is a pass-through and skips the twelve texture fetches entirely.
     */
    fun halation(
        amount: Float,
        imageSize: UniformValue.Float2,
        threshold: Float = DEFAULT_HALATION_THRESHOLD,
        radiusPixels: Float = DEFAULT_HALATION_RADIUS,
        enabled: Boolean = true
    ): PassDescription {
        val uniforms = linkedMapOf<String, UniformValue>()
        uniforms[UniformNames.INPUT] = input()
        uniforms[UniformNames.AMOUNT] = UniformValue.Float1(amount)
        uniforms[UniformNames.THRESHOLD] = UniformValue.Float1(threshold)
        uniforms[UniformNames.RADIUS] = UniformValue.Float1(radiusPixels)
        uniforms[UniformNames.IMAGE_SIZE] = imageSize
        return PassDescription(NAME_HALATION, enabled, uniforms)
    }

    /**
     * The tight white bloom around the highlights. Halation's sibling: same three steps, lower threshold,
     * smaller radius, white instead of red-orange. Separate uniforms because a user dials them
     * independently.
     *
     * [amount] of 0.0 is a pass-through and skips the eight texture fetches.
     */
    fun glow(
        amount: Float,
        imageSize: UniformValue.Float2,
        threshold: Float = DEFAULT_GLOW_THRESHOLD,
        radiusPixels: Float = DEFAULT_GLOW_RADIUS,
        enabled: Boolean = true
    ): PassDescription {
        val uniforms = linkedMapOf<String, UniformValue>()
        uniforms[UniformNames.INPUT] = input()
        uniforms[UniformNames.AMOUNT] = UniformValue.Float1(amount)
        uniforms[UniformNames.THRESHOLD] = UniformValue.Float1(threshold)
        uniforms[UniformNames.RADIUS] = UniformValue.Float1(radiusPixels)
        uniforms[UniformNames.IMAGE_SIZE] = imageSize
        return PassDescription(NAME_GLOW, enabled, uniforms)
    }

    /**
     * Procedural film grain.
     *
     * [sizePixels] is the grain cell size in **image** pixels, not screen pixels, which is what makes the
     * preview and the export agree: see `grain.frag`. [roughness] blends a coarse second octave in, and
     * [seed] selects the noise field so the same recipe renders the same grain twice.
     *
     * [imageSize] must be the target's pixel size, and a preview rendered at a different resolution must
     * scale [sizePixels] by the same ratio it scaled the image by, or the grain will not match the export.
     *
     * [amount] of 0.0 is a pass-through.
     */
    fun grain(
        amount: Float,
        imageSize: UniformValue.Float2,
        sizePixels: Float = DEFAULT_GRAIN_SIZE,
        roughness: Float = DEFAULT_GRAIN_ROUGHNESS,
        seed: Float = 0f,
        enabled: Boolean = true
    ): PassDescription {
        val uniforms = linkedMapOf<String, UniformValue>()
        uniforms[UniformNames.INPUT] = input()
        uniforms[UniformNames.AMOUNT] = UniformValue.Float1(amount)
        uniforms[UniformNames.IMAGE_SIZE] = imageSize
        uniforms[UniformNames.GRAIN_SIZE] = UniformValue.Float1(sizePixels)
        uniforms[UniformNames.GRAIN_ROUGHNESS] = UniformValue.Float1(roughness)
        uniforms[UniformNames.SEED] = UniformValue.Float1(seed)
        return PassDescription(NAME_GRAIN, enabled, uniforms)
    }

    /**
     * Light leaks, scratches and dust - one pass, one artwork texture, one blend mode.
     *
     * [blend] chooses screen, add or multiply; [opacity] is 0.0 to 1.0; [scale] fits the overlay to the
     * frame at 1.0; [offset] pans it in frame-normalised units. The texture is a [PassResource] owned by
     * the caller, so only its unit appears here.
     *
     * [opacity] of 0.0 is a pass-through, and so is an overlay whose texel is fully transparent, because
     * the shader multiplies the mix by the overlay's alpha.
     */
    fun overlay(
        opacity: Float,
        textureUnit: Int,
        blend: OverlayBlend = OverlayBlend.SCREEN,
        scale: Float = 1f,
        offsetX: Float = 0f,
        offsetY: Float = 0f,
        enabled: Boolean = true
    ): PassDescription {
        val uniforms = linkedMapOf<String, UniformValue>()
        uniforms[UniformNames.INPUT] = input()
        uniforms[UniformNames.OVERLAY] = UniformValue.Sampler2D(textureUnit)
        uniforms[UniformNames.AMOUNT] = UniformValue.Float1(opacity)
        uniforms[UniformNames.BLEND_MODE] = UniformValue.Int1(blend.glslValue)
        uniforms[UniformNames.OVERLAY_SCALE] = UniformValue.Float1(scale)
        uniforms[UniformNames.OVERLAY_OFFSET] = UniformValue.Float2(offsetX, offsetY)
        return PassDescription(NAME_OVERLAY, enabled, uniforms)
    }

    /**
     * A directional smear along [angleRadians] over [lengthPixels] image pixels.
     *
     * Used sparingly: it is the only pass that moves information across pixels by more than a blur
     * radius. [amount] of 0.0 is a pass-through, and a length of 0.0 collapses every tap onto the centre
     * pixel, so both "off" and "zero length" are the identity.
     */
    fun motion(
        amount: Float,
        imageSize: UniformValue.Float2,
        angleRadians: Float = 0f,
        lengthPixels: Float = 0f,
        enabled: Boolean = true
    ): PassDescription {
        val uniforms = linkedMapOf<String, UniformValue>()
        uniforms[UniformNames.INPUT] = input()
        uniforms[UniformNames.AMOUNT] = UniformValue.Float1(amount)
        uniforms[UniformNames.MOTION_ANGLE] = UniformValue.Float1(angleRadians)
        uniforms[UniformNames.MOTION_LENGTH] = UniformValue.Float1(lengthPixels)
        uniforms[UniformNames.IMAGE_SIZE] = imageSize
        return PassDescription(NAME_MOTION, enabled, uniforms)
    }

    /**
     * The corner falloff.
     *
     * [midpoint] is the normalised radius at which the darkening starts (0.0 from the centre out, 0.9 only
     * the last tenth) and [roundness] mixes a circular falloff (0.0) towards a square one (1.0). The frame
     * is aspect-corrected inside the shader, so a round vignette stays round on a 16:9 frame.
     *
     * [amount] of 0.0 is a pass-through.
     */
    fun vignette(
        amount: Float,
        imageSize: UniformValue.Float2,
        midpoint: Float = DEFAULT_VIGNETTE_MIDPOINT,
        roundness: Float = 0f,
        enabled: Boolean = true
    ): PassDescription {
        val uniforms = linkedMapOf<String, UniformValue>()
        uniforms[UniformNames.INPUT] = input()
        uniforms[UniformNames.AMOUNT] = UniformValue.Float1(amount)
        uniforms[UniformNames.IMAGE_SIZE] = imageSize
        uniforms[UniformNames.VIGNETTE_MIDPOINT] = UniformValue.Float1(midpoint)
        uniforms[UniformNames.VIGNETTE_ROUNDNESS] = UniformValue.Float1(roundness)
        return PassDescription(NAME_VIGNETTE, enabled, uniforms)
    }

    /**
     * The whole pipeline, in [ORDER], at neutral settings.
     *
     * Every pass is returned **enabled**, because neutral is a pass-through in every shader in this
     * library: the frame that comes out is the frame that went in. That is a deliberate trade - it keeps
     * the ping-pong shape fixed while a user drags, and it makes this function a complete, assertable
     * description of the pipeline - but it does mean seventeen full-screen draws of nothing. A caller that
     * needs the frame time back should set `enabled = false` on the passes where [isNeutral] is true.
     *
     * [imageSize] is only read by the passes that work in pixels (halation, glow, grain, motion, vignette)
     * and none of them do anything at their neutral amount, so the default is harmless; pass the real
     * target size when the values are not neutral.
     */
    fun ordered(
        imageSize: UniformValue.Float2 = UniformValue.Float2(1f, 1f),
        curveTextureUnit: Int = 1,
        overlayTextureUnit: Int = 1,
        lutTextureUnit: Int = 1,
        lutSize: Int = 33
    ): List<PassDescription> = listOf(
        exposure(0f),
        contrast(1f),
        highlights(0f),
        shadows(0f),
        whitesBlacks(0f, 0f),
        fade(0f),
        temperatureTint(0f, 0f),
        hsl(0f),
        curves(0f, curveTextureUnit),
        grading(amount = 0f),
        halation(0f, imageSize),
        glow(0f, imageSize),
        grain(0f, imageSize),
        overlay(0f, overlayTextureUnit),
        motion(0f, imageSize),
        vignette(0f, imageSize),
        lut(lutSize, 0f, lutTextureUnit)
    )

    /**
     * True when [pass] is at the neutral value of its effect, i.e. its shader would return its input
     * unchanged.
     *
     * Exists so a caller can skip the work: `pass.copy(enabled = !StandardPipeline.isNeutral(pass))` turns
     * the "all seventeen enabled" default of [ordered] into a pipeline that only draws what the user
     * actually turned on. Kept as an explicit, testable predicate rather than baked into the builders,
     * because a builder that silently disables itself is impossible to assert against.
     */
    fun isNeutral(pass: PassDescription): Boolean = when (pass.name) {
        // The three original passes carry their own strength uniform rather than uAmount, so they are
        // named here instead of being guessed at from the uniform map.
        NAME_EXPOSURE -> floatOf(pass, StandardPasses.UniformNames.EXPOSURE_STOPS) == 0f
        NAME_CONTRAST -> floatOf(pass, StandardPasses.UniformNames.CONTRAST) == 1f
        NAME_LUT -> floatOf(pass, StandardPasses.UniformNames.LUT_STRENGTH) == 0f
        // A grade whose three-zone vectors are the identity is neutral even at amount 1.0, but checking
        // that means comparing nine vectors; the conservative answer (draw it) costs one pass and can
        // never produce a wrong frame, which is the right way round for a predicate used to skip work.
        else -> when (val value = pass.uniforms[UniformNames.AMOUNT]) {
            is UniformValue.Float1 -> value.value == 0f
            is UniformValue.Float2 -> value.x == 0f && value.y == 0f
            else -> false
        }
    }

    /** One float uniform out of [pass], or a value that is never neutral if it is missing. */
    private fun floatOf(pass: PassDescription, name: String): Float =
        (pass.uniforms[name] as? UniformValue.Float1)?.value ?: Float.NaN

    /** The pass input, always on texture unit 0. Spelled once so it cannot drift between builders. */
    private fun input(): UniformValue.Sampler2D =
        UniformValue.Sampler2D(ShaderPass.INPUT_TEXTURE_UNIT)

    /** Halation starts just under white: only genuinely blown highlights should bleed. */
    const val DEFAULT_HALATION_THRESHOLD: Float = 0.75f

    /** Halation's radius in image pixels. Wide on purpose - it is a bounce inside the film base. */
    const val DEFAULT_HALATION_RADIUS: Float = 24f

    /** Glow starts lower than halation: lens scatter reaches further down the scale. */
    const val DEFAULT_GLOW_THRESHOLD: Float = 0.60f

    /** Glow's radius in image pixels: about a third of halation's. */
    const val DEFAULT_GLOW_RADIUS: Float = 8f

    /** Grain cell size in image pixels. Just above 1 so it is not aliased by the pixel grid itself. */
    const val DEFAULT_GRAIN_SIZE: Float = 1.6f

    /** Half fine, half coarse grain. */
    const val DEFAULT_GRAIN_ROUGHNESS: Float = 0.5f

    /** Vignette falloff starts at 60% of the way to the corner. */
    const val DEFAULT_VIGNETTE_MIDPOINT: Float = 0.6f
}
