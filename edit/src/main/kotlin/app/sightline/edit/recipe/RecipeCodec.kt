package app.sightline.edit.recipe

/**
 * The on-disk form of an [EditRecipe].
 *
 * TWO POLICIES, DELIBERATELY DIFFERENT
 *
 * 1. SYNTAX IS STRICT. Text that is not valid JSON throws a single [RecipeFormatException] carrying
 *    the byte offset of the problem. We cannot invent a recipe out of half a document: a truncated
 *    file is a bug (interrupted write, truncated transfer, a corrupted preference), and the honest
 *    response is to report it so the caller can fall back to "no edits" and let the user know, rather
 *    than to apply a half-read recipe and show a picture nobody asked for.
 *
 * 2. SCHEMA IS TOLERANT. Inside a syntactically valid document:
 *      - unknown keys are ignored,
 *      - missing keys fall back to the model default,
 *      - a key whose value has the wrong type falls back to the model default,
 *      - EXCEPT `version`, which is absent-or-unreadable-fatal (see [migrate] and [readVersion]).
 *    WHY: recipes are written by many builds of this app and read by many others. A build that adds
 *    `effects.bloom` must not break an older build reading its files, and a key that arrives as
 *    `"0.5"` instead of `0.5` (an earlier build, a hand-edited file, a schema slip) must not cost the
 *    user the other forty edits in the recipe. Tolerance is per-field, not per-document, precisely so
 *    that one bad value degrades one adjustment instead of the whole picture. The failure mode is
 *    always "this edit did not apply", never "the app crashed" and never "the recipe was discarded".
 *    The one thing tolerance must NOT do is silently accept a recipe from a *newer* format, because
 *    that would drop edits the newer build made and then save the lossy result back. Hence the
 *    version check below is fatal (see [migrate]).
 *
 * ENCODING IS DETERMINISTIC AND COMPLETE. Every key is written, in a fixed order, including keys
 * whose value equals the default. That is slightly larger on disk and buys three things: the text is
 * byte-identical for equal recipes (so it can be hashed or diffed), it is self-describing when a human
 * opens it, and the reader never has to guess whether an absent key meant "default" or "unknown to the
 * writer". The size cost is trivial next to the JPEG the recipe belongs to.
 *
 * No reflection, no external library: the JSON layer is [Json], written by hand for this module.
 */
object RecipeCodec {

    /**
     * The recipe format this build writes and the newest it can read.
     *
     * Bump this only together with a new `migrateFromN` hop, so that every version below it still
     * decodes: an old file must keep opening in a new build forever.
     */
    const val CURRENT_VERSION: Int = 1

    // ---- writing -----------------------------------------------------------------------------------

    /** Serialises [recipe] to compact JSON with a stable key order and no trailing commas. */
    fun encode(recipe: EditRecipe): String = Json.write(
        Json.obj(
            "version" to Json.num(recipe.version),
            "crop" to encodeCrop(recipe.crop),
            "look" to encodeLook(recipe.look),
            "light" to encodeLight(recipe.light),
            "color" to encodeColor(recipe.color),
            "effects" to encodeEffects(recipe.effects),
            "frame" to encodeFrame(recipe.frame),
            "meta" to encodeMeta(recipe.meta)
        )
    )

    private fun encodeCrop(crop: CropRecipe): JsonObject = Json.obj(
        "x" to Json.num(crop.x),
        "y" to Json.num(crop.y),
        "w" to Json.num(crop.w),
        "h" to Json.num(crop.h),
        "aspect" to Json.str(crop.aspect),
        "rotationQuarterTurns" to Json.num(crop.rotationQuarterTurns)
    )

    private fun encodeLook(look: LookRecipe): JsonObject = Json.obj(
        "id" to Json.str(look.id),
        "strength" to Json.num(look.strength)
    )

    private fun encodeLight(light: LightRecipe): JsonObject = Json.obj(
        "exposure" to Json.num(light.exposure),
        "contrast" to Json.num(light.contrast),
        "highlights" to Json.num(light.highlights),
        "shadows" to Json.num(light.shadows),
        "whites" to Json.num(light.whites),
        "blacks" to Json.num(light.blacks),
        "fade" to Json.num(light.fade),
        "temperature" to Json.num(light.temperature),
        "tint" to Json.num(light.tint)
    )

    private fun encodeColor(color: ColorRecipe): JsonObject = Json.obj(
        "hsl" to encodeHsl(color.hsl),
        "curves" to encodeCurves(color.curves),
        "grading" to encodeGrading(color.grading),
        "calibration" to encodeCalibration(color.calibration)
    )

    private fun encodeHsl(hsl: HslMixer): JsonObject = Json.obj(
        "red" to encodeHslBand(hsl.red),
        "orange" to encodeHslBand(hsl.orange),
        "yellow" to encodeHslBand(hsl.yellow),
        "green" to encodeHslBand(hsl.green),
        "aqua" to encodeHslBand(hsl.aqua),
        "blue" to encodeHslBand(hsl.blue),
        "purple" to encodeHslBand(hsl.purple),
        "magenta" to encodeHslBand(hsl.magenta)
    )

    private fun encodeHslBand(band: HslBand): JsonObject = Json.obj(
        "h" to Json.num(band.h),
        "s" to Json.num(band.s),
        "l" to Json.num(band.l)
    )

    private fun encodeCurves(curves: CurveSet): JsonObject = Json.obj(
        "rgb" to encodeCurve(curves.rgb),
        "r" to encodeCurve(curves.r),
        "g" to encodeCurve(curves.g),
        "b" to encodeCurve(curves.b)
    )

    private fun encodeCurve(points: List<CurvePoint>): JsonArray = Json.arr(
        points.map { point ->
            Json.obj(
                "x" to Json.num(point.x),
                "y" to Json.num(point.y)
            )
        }
    )

    private fun encodeGrading(grading: Grading): JsonObject = Json.obj(
        "shadows" to encodeGradeBand(grading.shadows),
        "midtones" to encodeGradeBand(grading.midtones),
        "highlights" to encodeGradeBand(grading.highlights)
    )

    private fun encodeGradeBand(band: GradeBand): JsonObject = Json.obj(
        "h" to Json.num(band.h),
        "s" to Json.num(band.s),
        "l" to Json.num(band.l)
    )

    private fun encodeCalibration(calibration: Calibration): JsonObject = Json.obj(
        "redPrimary" to Json.num(calibration.redPrimary),
        "greenPrimary" to Json.num(calibration.greenPrimary),
        "bluePrimary" to Json.num(calibration.bluePrimary)
    )

    private fun encodeEffects(effects: EffectsRecipe): JsonObject = Json.obj(
        "grain" to Json.obj(
            "amount" to Json.num(effects.grain.amount),
            "size" to Json.num(effects.grain.size),
            "seed" to Json.num(effects.grain.seed)
        ),
        "halation" to Json.obj(
            "amount" to Json.num(effects.halation.amount),
            "radius" to Json.num(effects.halation.radius),
            "threshold" to Json.num(effects.halation.threshold)
        ),
        "glow" to Json.obj(
            "amount" to Json.num(effects.glow.amount),
            "radius" to Json.num(effects.glow.radius)
        ),
        "leak" to Json.obj(
            "amount" to Json.num(effects.leak.amount),
            "hue" to Json.num(effects.leak.hue),
            "seed" to Json.num(effects.leak.seed)
        ),
        "scratches" to Json.obj(
            "amount" to Json.num(effects.scratches.amount),
            "seed" to Json.num(effects.scratches.seed)
        ),
        "dust" to Json.obj(
            "amount" to Json.num(effects.dust.amount),
            "seed" to Json.num(effects.dust.seed)
        ),
        "motion" to Json.obj(
            "amount" to Json.num(effects.motion.amount),
            "angle" to Json.num(effects.motion.angle),
            "length" to Json.num(effects.motion.length)
        ),
        "vignette" to Json.obj(
            "amount" to Json.num(effects.vignette.amount),
            "radius" to Json.num(effects.vignette.radius),
            "feather" to Json.num(effects.vignette.feather)
        )
    )

    private fun encodeFrame(frame: FrameRecipe): JsonObject = Json.obj(
        "id" to Json.str(frame.id),
        "margin" to Json.num(frame.margin),
        "dateStamp" to Json.obj(
            "enabled" to Json.bool(frame.dateStamp.enabled),
            "font" to Json.str(frame.dateStamp.font),
            "format" to Json.str(frame.dateStamp.format)
        )
    )

    private fun encodeMeta(meta: ShotMeta): JsonObject = Json.obj(
        "capturedAt" to Json.str(meta.capturedAt),
        "iso" to Json.num(meta.iso),
        "shutter" to Json.str(meta.shutter),
        "fNumber" to Json.num(meta.fNumber),
        "focalLengthMm" to Json.num(meta.focalLengthMm),
        "lens" to Json.str(meta.lens),
        "device" to Json.str(meta.device)
    )

    // ---- reading -----------------------------------------------------------------------------------

    /**
     * Reads a recipe, applying the tolerance policy documented on this object.
     *
     * Version checking is part of decoding rather than a separate opt-in step, because a caller that
     * forgot to call [migrate] would otherwise silently drop every field a newer build wrote.
     *
     * @throws RecipeFormatException if the text is not valid JSON, is not a JSON object, or declares a
     * version this build cannot represent.
     */
    fun decode(json: String): EditRecipe = migrate(json)

    /**
     * Reads the declared version and walks it forward to [CURRENT_VERSION].
     *
     * ABSENT AND UNREADABLE ARE DIFFERENT, AND THE DIFFERENCE IS THE WHOLE POINT
     *
     * An absent `version` means version 1. Recipes predate nothing else, `{}` has always meant "the
     * identity recipe", and every file written before the key existed is a v1 file. Defaulting to 1
     * there is not a guess: it is the only reading that keeps those files opening.
     *
     * A *present* `version` that is not a whole number is not a v1 file, and must not be treated as
     * one. `{"version":"2"}`, `{"version":2.5}`, `{"version":null}` and `{"version":2147483648}` are
     * all documents written by something that meant *some* version, and every one of them used to
     * fall through the tolerant [intOr] reader and decode as version 1. That is the worst possible
     * outcome: the fields a newer build wrote are dropped by the tolerant field readers (they do not
     * exist in v1), the recipe is then re-encoded as `"version":1`, and the loss is written back over
     * the user's file. The user sees a photo with some edits missing and no error at all. So an
     * unreadable version throws, naming the offending value, exactly like a version that is too new.
     * The tolerant-schema policy above is deliberately per *field*, and this field is not one of
     * them: it is the field that tells us whether the other fields mean what we think they mean.
     *
     * A version *newer* than this build throws, naming both numbers, for the same reason: we cannot
     * represent fields we do not know about, so decoding would silently discard a newer build's edits
     * and then re-encode the lossy result over the user's file. Failing loudly lets the caller keep
     * the file intact and tell the user to update.
     *
     * [migrateFrom1] is the seam for future hops. When version 2 arrives it will rewrite a v1 document
     * into v2 shape and call the next hop, so this function's shape never changes and v1 files keep
     * working forever.
     *
     * @throws RecipeFormatException if the text is not valid JSON, is not a JSON object, declares a
     * version that is present but not a whole number, or declares one this build cannot represent.
     */
    fun migrate(json: String): EditRecipe {
        val root = Json.parse(json) as? JsonObject
            ?: throw RecipeFormatException("Recipe document must be a JSON object")
        val version = readVersion(root)
        if (version < 1) {
            throw RecipeFormatException("Recipe version $version is invalid; the lowest supported version is 1")
        }
        if (version > CURRENT_VERSION) {
            throw RecipeFormatException(
                "Recipe version $version is newer than this build supports (highest supported version is $CURRENT_VERSION)"
            )
        }
        val upgraded = migrateFrom1(root)
        return decodeCurrent(upgraded, version)
    }

    /**
     * Reads `version` strictly: absent is 1, present must be a whole number this build can hold.
     *
     * This is the one reader in the file that throws, and it exists because [intOr] cannot answer the
     * question that matters. `intOr("version", 1)` collapses "no key" and "a key holding a string, a
     * fraction, null, a boolean, an array or an out-of-range integer" into the same answer, 1, and the
     * second group is a document from a format we do not understand being decoded as if it were ours.
     * [JsonObject.has] separates them: absence defaults, presence must be readable.
     *
     * A present value is accepted only when it is a [JsonNumber] whose literal is integral and inside
     * Int range. `2.0` and `2e0` are accepted as 2 because they are whole numbers; `1.5`, `1e999`,
     * `"2"`, `null`, `true` and `[2]` are rejected, and the message quotes the value so a bug report
     * from the field says which document shape broke.
     *
     * @throws RecipeFormatException if the key is present but not a whole number.
     */
    private fun readVersion(root: JsonObject): Int {
        if (!root.has("version")) return 1
        val raw = root["version"]
        val number = raw as? JsonNumber
        val parsed = number?.toIntOrNull()
        if (parsed == null) {
            throw RecipeFormatException(
                "Recipe version must be a whole number, but was " + describeValue(raw) +
                    "; only an absent version may default to $CURRENT_VERSION"
            )
        }
        return parsed
    }

    /**
     * Renders a parsed value compactly and unambiguously for an error message.
     *
     * Depth is capped so that a hostile or corrupt document cannot make an error message itself the
     * expensive part of failing, and so that no recursion here can overflow the stack on a document
     * the parser was willing to accept.
     */
    private fun describeValue(value: JsonValue?, depth: Int = 0): String = when (value) {
        null -> "absent"
        is JsonNumber -> value.literal
        is JsonString -> "\"" + value.value + "\""
        is JsonBoolean -> value.value.toString()
        JsonNull -> "null"
        is JsonArray -> if (depth >= 2) {
            "[...]"
        } else {
            "[" + value.items.joinToString(",") { describeValue(it, depth + 1) } + "]"
        }

        is JsonObject -> if (depth >= 2) {
            "{...}"
        } else {
            "{" + value.fields.entries.joinToString(",") { (key, child) ->
                "\"" + key + "\":" + describeValue(child, depth + 1)
            } + "}"
        }
    }

    /**
     * Version 1 is the current shape, so this hop is the identity today. It exists so the migration
     * chain is in place before it is needed: the day version 2 lands, this becomes a real rewrite and
     * nothing else in this file moves.
     */
    private fun migrateFrom1(root: JsonObject): JsonObject = root

    /**
     * Maps a document already at [CURRENT_VERSION] onto the model.
     *
     * [version] is passed through rather than forced to the current constant so that decoding a v1
     * file yields a v1 recipe and re-encoding it is a byte-for-byte no-op. The value has already been
     * range-checked by [migrate].
     */
    private fun decodeCurrent(root: JsonObject, version: Int): EditRecipe = EditRecipe(
        version = version,
        crop = decodeCrop(root.childObject("crop")),
        look = decodeLook(root.childObject("look")),
        light = decodeLight(root.childObject("light")),
        color = decodeColor(root.childObject("color")),
        effects = decodeEffects(root.childObject("effects")),
        frame = decodeFrame(root.childObject("frame")),
        meta = decodeMeta(root.childObject("meta"))
    )

    private fun decodeCrop(source: JsonObject?): CropRecipe {
        val fallback = CropRecipe()
        if (source == null) return fallback
        return CropRecipe(
            x = source.floatOr("x", fallback.x),
            y = source.floatOr("y", fallback.y),
            w = source.floatOr("w", fallback.w),
            h = source.floatOr("h", fallback.h),
            aspect = source.stringOr("aspect", fallback.aspect),
            rotationQuarterTurns = source.intOr("rotationQuarterTurns", fallback.rotationQuarterTurns)
        )
    }

    private fun decodeLook(source: JsonObject?): LookRecipe {
        val fallback = LookRecipe()
        if (source == null) return fallback
        return LookRecipe(
            id = source.stringOr("id", fallback.id),
            strength = source.floatOr("strength", fallback.strength)
        )
    }

    private fun decodeLight(source: JsonObject?): LightRecipe {
        val fallback = LightRecipe()
        if (source == null) return fallback
        return LightRecipe(
            exposure = source.floatOr("exposure", fallback.exposure),
            contrast = source.floatOr("contrast", fallback.contrast),
            highlights = source.floatOr("highlights", fallback.highlights),
            shadows = source.floatOr("shadows", fallback.shadows),
            whites = source.floatOr("whites", fallback.whites),
            blacks = source.floatOr("blacks", fallback.blacks),
            fade = source.floatOr("fade", fallback.fade),
            temperature = source.floatOr("temperature", fallback.temperature),
            tint = source.floatOr("tint", fallback.tint)
        )
    }

    private fun decodeColor(source: JsonObject?): ColorRecipe {
        val fallback = ColorRecipe()
        if (source == null) return fallback
        return ColorRecipe(
            hsl = decodeHsl(source.childObject("hsl")),
            curves = decodeCurves(source.childObject("curves")),
            grading = decodeGrading(source.childObject("grading")),
            calibration = decodeCalibration(source.childObject("calibration"))
        )
    }

    private fun decodeHsl(source: JsonObject?): HslMixer {
        val fallback = HslMixer()
        if (source == null) return fallback
        return HslMixer(
            red = decodeHslBand(source.childObject("red"), fallback.red),
            orange = decodeHslBand(source.childObject("orange"), fallback.orange),
            yellow = decodeHslBand(source.childObject("yellow"), fallback.yellow),
            green = decodeHslBand(source.childObject("green"), fallback.green),
            aqua = decodeHslBand(source.childObject("aqua"), fallback.aqua),
            blue = decodeHslBand(source.childObject("blue"), fallback.blue),
            purple = decodeHslBand(source.childObject("purple"), fallback.purple),
            magenta = decodeHslBand(source.childObject("magenta"), fallback.magenta)
        )
    }

    private fun decodeHslBand(source: JsonObject?, fallback: HslBand): HslBand {
        if (source == null) return fallback
        return HslBand(
            h = source.floatOr("h", fallback.h),
            s = source.floatOr("s", fallback.s),
            l = source.floatOr("l", fallback.l)
        )
    }

    private fun decodeCurves(source: JsonObject?): CurveSet {
        val fallback = CurveSet()
        if (source == null) return fallback
        return CurveSet(
            rgb = decodeCurve(source["rgb"], fallback.rgb),
            r = decodeCurve(source["r"], fallback.r),
            g = decodeCurve(source["g"], fallback.g),
            b = decodeCurve(source["b"], fallback.b)
        )
    }

    /**
     * Reads one curve, preserving the order the points were written in.
     *
     * THREE INPUTS, THREE DELIBERATELY DIFFERENT ANSWERS - the distinction is the point of this method:
     *
     *  - key ABSENT (or not an array): [fallback], i.e. the model's identity curve. An old file that
     *    never mentioned curves is a file with no curve, which renders as the diagonal.
     *  - key present as an EMPTY array `[]`: the empty list. "No curve" and "a curve with no control
     *    points" are not the same statement, and the writer emits `[]` for an empty list, so decoding
     *    it as the identity curve would mean `decode(encode(r)) != r` for every recipe whose curve the
     *    user cleared. That is the fixed-point property the whole persistence layer rests on, and it
     *    held for every field but this one.
     *  - key present as a NON-EMPTY array: the usable points, in order. A point missing either
     *    coordinate is skipped rather than defaulted, because (0,0) is a meaningful control point, not
     *    a neutral placeholder, and inventing one would bend the curve. If no usable point survives
     *    (every element was junk), the identity curve is returned so a corrupt curve renders as "no
     *    curve" instead of collapsing the image to black.
     */
    private fun decodeCurve(value: JsonValue?, fallback: List<CurvePoint>): List<CurvePoint> {
        val items = (value as? JsonArray)?.items ?: return fallback
        if (items.isEmpty()) return emptyList()
        val points = ArrayList<CurvePoint>(items.size)
        for (item in items) {
            val point = item as? JsonObject ?: continue
            val x = point.floatOrNull("x") ?: continue
            val y = point.floatOrNull("y") ?: continue
            points.add(CurvePoint(x, y))
        }
        return if (points.isEmpty()) fallback else points
    }

    private fun decodeGrading(source: JsonObject?): Grading {
        val fallback = Grading()
        if (source == null) return fallback
        return Grading(
            shadows = decodeGradeBand(source.childObject("shadows"), fallback.shadows),
            midtones = decodeGradeBand(source.childObject("midtones"), fallback.midtones),
            highlights = decodeGradeBand(source.childObject("highlights"), fallback.highlights)
        )
    }

    private fun decodeGradeBand(source: JsonObject?, fallback: GradeBand): GradeBand {
        if (source == null) return fallback
        return GradeBand(
            h = source.floatOr("h", fallback.h),
            s = source.floatOr("s", fallback.s),
            l = source.floatOr("l", fallback.l)
        )
    }

    private fun decodeCalibration(source: JsonObject?): Calibration {
        val fallback = Calibration()
        if (source == null) return fallback
        return Calibration(
            redPrimary = source.floatOr("redPrimary", fallback.redPrimary),
            greenPrimary = source.floatOr("greenPrimary", fallback.greenPrimary),
            bluePrimary = source.floatOr("bluePrimary", fallback.bluePrimary)
        )
    }

    private fun decodeEffects(source: JsonObject?): EffectsRecipe {
        val fallback = EffectsRecipe()
        if (source == null) return fallback
        return EffectsRecipe(
            grain = decodeGrain(source.childObject("grain")),
            halation = decodeHalation(source.childObject("halation")),
            glow = decodeGlow(source.childObject("glow")),
            leak = decodeLeak(source.childObject("leak")),
            scratches = decodeTexture(source.childObject("scratches")),
            dust = decodeTexture(source.childObject("dust")),
            motion = decodeMotion(source.childObject("motion")),
            vignette = decodeVignette(source.childObject("vignette"))
        )
    }

    private fun decodeGrain(source: JsonObject?): GrainEffect {
        val fallback = GrainEffect()
        if (source == null) return fallback
        return GrainEffect(
            amount = source.floatOr("amount", fallback.amount),
            size = source.floatOr("size", fallback.size),
            seed = source.intOr("seed", fallback.seed)
        )
    }

    private fun decodeHalation(source: JsonObject?): HalationEffect {
        val fallback = HalationEffect()
        if (source == null) return fallback
        return HalationEffect(
            amount = source.floatOr("amount", fallback.amount),
            radius = source.floatOr("radius", fallback.radius),
            threshold = source.floatOr("threshold", fallback.threshold)
        )
    }

    private fun decodeGlow(source: JsonObject?): GlowEffect {
        val fallback = GlowEffect()
        if (source == null) return fallback
        return GlowEffect(
            amount = source.floatOr("amount", fallback.amount),
            radius = source.floatOr("radius", fallback.radius)
        )
    }

    private fun decodeLeak(source: JsonObject?): LeakEffect {
        val fallback = LeakEffect()
        if (source == null) return fallback
        return LeakEffect(
            amount = source.floatOr("amount", fallback.amount),
            hue = source.floatOr("hue", fallback.hue),
            seed = source.intOr("seed", fallback.seed)
        )
    }

    private fun decodeTexture(source: JsonObject?): TextureEffect {
        val fallback = TextureEffect()
        if (source == null) return fallback
        return TextureEffect(
            amount = source.floatOr("amount", fallback.amount),
            seed = source.intOr("seed", fallback.seed)
        )
    }

    private fun decodeMotion(source: JsonObject?): MotionEffect {
        val fallback = MotionEffect()
        if (source == null) return fallback
        return MotionEffect(
            amount = source.floatOr("amount", fallback.amount),
            angle = source.floatOr("angle", fallback.angle),
            length = source.floatOr("length", fallback.length)
        )
    }

    private fun decodeVignette(source: JsonObject?): VignetteEffect {
        val fallback = VignetteEffect()
        if (source == null) return fallback
        return VignetteEffect(
            amount = source.floatOr("amount", fallback.amount),
            radius = source.floatOr("radius", fallback.radius),
            feather = source.floatOr("feather", fallback.feather)
        )
    }

    private fun decodeFrame(source: JsonObject?): FrameRecipe {
        val fallback = FrameRecipe()
        if (source == null) return fallback
        return FrameRecipe(
            id = source.stringOr("id", fallback.id),
            margin = source.floatOr("margin", fallback.margin),
            dateStamp = decodeDateStamp(source.childObject("dateStamp"))
        )
    }

    private fun decodeDateStamp(source: JsonObject?): DateStamp {
        val fallback = DateStamp()
        if (source == null) return fallback
        return DateStamp(
            enabled = source.boolOr("enabled", fallback.enabled),
            font = source.stringOr("font", fallback.font),
            format = source.stringOr("format", fallback.format)
        )
    }

    private fun decodeMeta(source: JsonObject?): ShotMeta {
        val fallback = ShotMeta()
        if (source == null) return fallback
        return ShotMeta(
            capturedAt = source.stringOr("capturedAt", fallback.capturedAt),
            iso = source.intOr("iso", fallback.iso),
            shutter = source.stringOr("shutter", fallback.shutter),
            fNumber = source.floatOr("fNumber", fallback.fNumber),
            focalLengthMm = source.floatOr("focalLengthMm", fallback.focalLengthMm),
            lens = source.stringOr("lens", fallback.lens),
            device = source.stringOr("device", fallback.device)
        )
    }
}

// ---- tolerant field readers ------------------------------------------------------------------------
//
// Every reader returns the supplied default when the key is absent, when the value is JSON null, or
// when the value is of a different JSON type than the field needs. There is no throwing path here by
// design: the only errors that abort a decode come from the syntax layer, never from a field.
//
// `version` is NOT read with these. It is the one field whose unreadability is fatal, and it has its
// own reader (RecipeCodec.readVersion) precisely so that the difference between "absent" and "present
// but unreadable" survives: intOr answers 1 to both, and answering 1 to the second is data loss.

private fun JsonObject.childObject(key: String): JsonObject? = this[key] as? JsonObject

private fun JsonObject.floatOr(key: String, fallback: Float): Float =
    floatOrNull(key) ?: fallback

private fun JsonObject.floatOrNull(key: String): Float? =
    (this[key] as? JsonNumber)?.toFloatOrNull()

private fun JsonObject.intOr(key: String, fallback: Int): Int =
    (this[key] as? JsonNumber)?.toIntOrNull() ?: fallback

private fun JsonObject.stringOr(key: String, fallback: String): String =
    (this[key] as? JsonString)?.value ?: fallback

private fun JsonObject.boolOr(key: String, fallback: Boolean): Boolean =
    (this[key] as? JsonBoolean)?.value ?: fallback
