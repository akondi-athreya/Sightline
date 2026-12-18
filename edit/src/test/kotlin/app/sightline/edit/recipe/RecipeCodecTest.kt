package app.sightline.edit.recipe

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Behavioural tests for [RecipeCodec].
 *
 * These are the contract for the whole app: every later phase assumes that a recipe survives a save
 * and load unchanged, and that a damaged file degrades instead of crashing. The tests therefore come
 * in pairs: fidelity on the happy path, and explicit graceful-degradation cases for bad input.
 */
class RecipeCodecTest {

    // ---- round-trip fidelity -----------------------------------------------------------------------

    @Test
    fun defaultRecipeRoundTrips() {
        val recipe = EditRecipe()
        val decoded = RecipeCodec.decode(RecipeCodec.encode(recipe))
        assertEquals(recipe, decoded)
        assertEquals(1, decoded.version)
    }

    @Test
    fun fullyPopulatedRecipeRoundTripsExactly() {
        // `version` is deliberately left at 1: it is owned by the codec, not the user, and 1 is the
        // only version this build can write. Every other field below is non-default.
        val recipe = EditRecipe(
            crop = CropRecipe(
                x = 0.05f,
                y = 0.125f,
                w = 0.8f,
                h = 0.75f,
                aspect = "16:9",
                rotationQuarterTurns = 1
            ),
            look = LookRecipe(id = "kodachrome", strength = 0.85f),
            light = LightRecipe(
                exposure = 0.35f,
                contrast = 0.2f,
                highlights = -0.15f,
                shadows = 0.4f,
                whites = 0.1f,
                blacks = -0.25f,
                fade = 0.12f,
                temperature = -0.3f,
                tint = 0.08f
            ),
            color = ColorRecipe(
                hsl = HslMixer(
                    red = HslBand(h = 0.02f, s = 0.3f, l = -0.1f),
                    orange = HslBand(h = 0.01f, s = 0.2f, l = 0.05f),
                    yellow = HslBand(h = -0.03f, s = 0.15f, l = 0.02f),
                    green = HslBand(h = 0.04f, s = -0.2f, l = 0.1f),
                    aqua = HslBand(h = -0.02f, s = 0.25f, l = -0.05f),
                    blue = HslBand(h = 0.03f, s = 0.35f, l = 0.07f),
                    purple = HslBand(h = -0.01f, s = 0.1f, l = -0.02f),
                    magenta = HslBand(h = 0.05f, s = 0.12f, l = 0.03f)
                ),
                curves = CurveSet(
                    rgb = listOf(CurvePoint(0f, 0f), CurvePoint(0.4f, 0.55f), CurvePoint(1f, 1f)),
                    r = listOf(CurvePoint(0f, 0.02f), CurvePoint(1f, 0.98f)),
                    g = listOf(CurvePoint(0f, 0f), CurvePoint(0.5f, 0.5f), CurvePoint(1f, 0.95f)),
                    b = listOf(CurvePoint(0.05f, 0f), CurvePoint(1f, 1f))
                ),
                grading = Grading(
                    shadows = GradeBand(h = 0.6f, s = 0.2f, l = -0.05f),
                    midtones = GradeBand(h = 0.1f, s = 0.05f, l = 0.02f),
                    highlights = GradeBand(h = 0.08f, s = 0.3f, l = 0.1f)
                ),
                calibration = Calibration(redPrimary = 0.1f, greenPrimary = -0.05f, bluePrimary = 0.2f)
            ),
            effects = EffectsRecipe(
                grain = GrainEffect(amount = 0.35f, size = 0.7f, seed = 1234),
                halation = HalationEffect(amount = 0.4f, radius = 0.55f, threshold = 0.8f),
                glow = GlowEffect(amount = 0.25f, radius = 0.45f),
                leak = LeakEffect(amount = 0.3f, hue = 0.15f, seed = 99),
                scratches = TextureEffect(amount = 0.2f, seed = 7),
                dust = TextureEffect(amount = 0.15f, seed = 42),
                motion = MotionEffect(amount = 0.1f, angle = 45f, length = 0.02f),
                vignette = VignetteEffect(amount = -0.3f, radius = 0.5f, feather = 0.6f)
            ),
            frame = FrameRecipe(
                id = "polaroid",
                margin = 0.09f,
                dateStamp = DateStamp(enabled = true, font = "serif", format = "yyyy-MM-dd")
            ),
            meta = ShotMeta(
                capturedAt = "2026-11-02T08:14:07+05:30",
                iso = 400,
                shutter = "1/250",
                fNumber = 1.8f,
                focalLengthMm = 26f,
                lens = "26mm f/1.8",
                device = "Pixel 9"
            )
        )

        val decoded = RecipeCodec.decode(RecipeCodec.encode(recipe))

        assertEquals(recipe, decoded)
        // Spot-check a few leaf values so a broken decode cannot pass by echoing the input back.
        assertEquals("kodachrome", decoded.look.id)
        assertEquals(0.85f, decoded.look.strength, 0f)
        assertEquals(-0.3f, decoded.effects.vignette.amount, 0f)
        assertEquals(1234, decoded.effects.grain.seed)
        assertEquals(3, decoded.color.curves.rgb.size)
        assertEquals(400, decoded.meta.iso)
        assertTrue(decoded.frame.dateStamp.enabled)
    }

    @Test
    fun curveOrderIsPreserved() {
        val points = listOf(
            CurvePoint(0.6f, 0.5f),
            CurvePoint(0f, 0f),
            CurvePoint(1f, 1f),
            CurvePoint(0.25f, 0.4f)
        )
        val recipe = EditRecipe(color = ColorRecipe(curves = CurveSet(rgb = points)))

        val decoded = RecipeCodec.decode(RecipeCodec.encode(recipe))

        assertEquals(points, decoded.color.curves.rgb)
        assertEquals(4, decoded.color.curves.rgb.size)
        // Not sorted, not deduplicated, not reversed: exactly the input order.
        assertEquals(0.6f, decoded.color.curves.rgb[0].x, 0f)
        assertEquals(0.25f, decoded.color.curves.rgb[3].x, 0f)
    }

    @Test
    fun negativeZeroDoesNotBecomePositiveZero() {
        // -0.0f and 0.0f are different bit patterns and data-class equality distinguishes them, so the
        // codec must not normalise the sign of zero away. Built by multiplication to avoid relying on
        // how a "-0.0f" literal is folded.
        val negativeZero = 0f * -1f
        val recipe = EditRecipe(light = LightRecipe(exposure = negativeZero))

        val decoded = RecipeCodec.decode(RecipeCodec.encode(recipe))

        assertEquals(recipe, decoded)
        assertTrue(
            "Negative zero was lost: " + RecipeCodec.encode(recipe),
            1f / decoded.light.exposure < 0f
        )
    }

    // ---- graceful degradation ----------------------------------------------------------------------

    @Test
    fun emptyObjectDecodesToDefaults() {
        val decoded = RecipeCodec.decode("{}")
        assertEquals(EditRecipe(), decoded)
        assertEquals(1, decoded.version)
    }

    @Test
    fun unknownKeysAreIgnored() {
        val decoded = RecipeCodec.decode("{\"version\":1,\"wat\":{\"x\":1}}")
        assertEquals(EditRecipe(), decoded)
    }

    @Test
    fun unknownKeysInsideKnownObjectsAreIgnored() {
        val decoded = RecipeCodec.decode("{\"light\":{\"exposure\":0.5,\"bloom\":0.9},\"effects\":{\"lensFlare\":3}}")
        assertEquals(0.5f, decoded.light.exposure, 0f)
        assertEquals(EditRecipe().effects, decoded.effects)
    }

    @Test
    fun wrongTypeForKnownKeyFallsBackToDefault() {
        val decoded = RecipeCodec.decode("{\"light\":{\"exposure\":\"bright\"}}")
        assertEquals(0f, decoded.light.exposure, 0f)
        assertEquals(EditRecipe(), decoded)
    }

    @Test
    fun wrongTypeForNestedObjectFallsBackToDefault() {
        // "crop" arrives as a string instead of an object: the whole block defaults, nothing throws.
        val decoded = RecipeCodec.decode("{\"crop\":\"none\"}")
        assertEquals(CropRecipe(), decoded.crop)
    }

    @Test
    fun nullValueFallsBackToDefault() {
        val decoded = RecipeCodec.decode("{\"light\":{\"exposure\":null,\"contrast\":0.5}}")
        assertEquals(0f, decoded.light.exposure, 0f)
        assertEquals(0.5f, decoded.light.contrast, 0f)
    }

    @Test
    fun fractionalValueInIntSlotFallsBackToDefault() {
        val decoded = RecipeCodec.decode("{\"crop\":{\"rotationQuarterTurns\":1.5},\"meta\":{\"iso\":800}}")
        assertEquals(0, decoded.crop.rotationQuarterTurns)
        assertEquals(800, decoded.meta.iso)
    }

    @Test
    fun numbersWithExponentsAndNegativesParse() {
        val json = "{\"light\":{\"exposure\":-1.5e-2,\"contrast\":2E+1}," +
            "\"crop\":{\"rotationQuarterTurns\":-2}," +
            "\"effects\":{\"grain\":{\"seed\":1e3,\"amount\":0.0005}}}"

        val decoded = RecipeCodec.decode(json)

        assertEquals(-0.015f, decoded.light.exposure, 1e-9f)
        assertEquals(20f, decoded.light.contrast, 0f)
        assertEquals(-2, decoded.crop.rotationQuarterTurns)
        assertEquals(1000, decoded.effects.grain.seed)
        assertEquals(0.0005f, decoded.effects.grain.amount, 1e-9f)
    }

    @Test
    fun escapedQuotesAndNewlinesRoundTrip() {
        // The JSON text below contains an escaped quote pair and an escaped newline.
        val json = "{\"look\":{\"id\":\"say \\\"cheese\\\"\"},\"meta\":{\"lens\":\"line one\\nline two\"}}"

        val decoded = RecipeCodec.decode(json)

        assertEquals("say \"cheese\"", decoded.look.id)
        assertEquals("line one\nline two", decoded.meta.lens)
        // And the re-encoded text must survive another decode unchanged.
        assertEquals(decoded, RecipeCodec.decode(RecipeCodec.encode(decoded)))
    }

    @Test
    fun unicodeEscapesAndNonAsciiRoundTrip() {
        val decoded = RecipeCodec.decode("{\"meta\":{\"device\":\"caf\\u00e9 \\ud83d\\udcf7\"}}")
        // Expected value built from escapes so this source file stays pure ASCII.
        val expected = "caf" + '\u00e9' + " " + "\uD83D\uDCF7"
        assertEquals(expected, decoded.meta.device)
        assertEquals(decoded, RecipeCodec.decode(RecipeCodec.encode(decoded)))
    }

    @Test
    fun nonObjectDocumentThrows() {
        expectFormatException("[1,2,3]", "JSON object")
        expectFormatException("\"a string\"", "JSON object")
        expectFormatException("null", "JSON object")
    }

    @Test
    fun truncatedJsonThrows() {
        expectFormatException("{\"version\":1,\"light\":{\"exposure\":0.5")
        expectFormatException("")
        expectFormatException("{\"a\":")
    }

    @Test
    fun trailingGarbageAfterDocumentThrows() {
        expectFormatException("{\"version\":1} extra", "trailing")
        expectFormatException("{\"version\":1}{}", "trailing")
    }

    @Test
    fun trailingCommaThrows() {
        expectFormatException("{\"version\":1,}", "key")
        expectFormatException("{\"color\":{\"rgb\":[{\"x\":0,\"y\":0},]}}", "Unexpected")
    }

    @Test
    fun unsupportedFutureVersionThrows() {
        val error = expectFormatException("{\"version\":99}", "99")
        assertTrue(
            "Message should also name the version this build supports",
            error.message?.contains(RecipeCodec.CURRENT_VERSION.toString()) == true
        )
    }

    @Test
    fun version2OnV1BuildThrows() {
        expectFormatException("{\"version\":2}", "2")
    }

    @Test
    fun migrateRejectsFutureVersionToo() {
        expectFormatExceptionForMigrate("{\"version\":42}", "42")
    }

    @Test
    fun migrateAcceptsCurrentAndAbsentVersion() {
        assertEquals(EditRecipe(), RecipeCodec.migrate("{}"))
        assertEquals(EditRecipe(), RecipeCodec.migrate("{\"version\":1}"))
    }

    @Test
    fun malformedNestedValueDoesNotLoseOtherFields() {
        // One broken field must cost exactly that field, not the rest of the recipe.
        val decoded = RecipeCodec.decode(
            "{\"version\":1,\"look\":{\"id\":\"portra\",\"strength\":\"lots\"}," +
                "\"light\":{\"exposure\":0.4}}"
        )
        assertEquals("portra", decoded.look.id)
        assertEquals(1f, decoded.look.strength, 0f)
        assertEquals(0.4f, decoded.light.exposure, 0f)
    }

    // ---- deterministic encoding --------------------------------------------------------------------

    @Test
    fun encodingIsDeterministicAndKeyOrderIsStable() {
        val recipe = EditRecipe(
            look = LookRecipe(id = "portra", strength = 0.6f),
            light = LightRecipe(exposure = 0.25f),
            effects = EffectsRecipe(grain = GrainEffect(amount = 0.2f, seed = 5))
        )

        val first = RecipeCodec.encode(recipe)
        val second = RecipeCodec.encode(recipe)

        assertEquals(first, second)
        // Encoding is stable across a full decode/encode cycle as well.
        assertEquals(first, RecipeCodec.encode(RecipeCodec.decode(first)))
        assertEquals(first, RecipeCodec.encode(RecipeCodec.decode(second)))

        val topLevelOrder = listOf(
            "\"version\"",
            "\"crop\"",
            "\"look\"",
            "\"light\"",
            "\"color\"",
            "\"effects\"",
            "\"frame\"",
            "\"meta\""
        )
        var previousIndex = -1
        for (key in topLevelOrder) {
            val index = first.indexOf(key)
            assertTrue("Missing key $key in $first", index >= 0)
            assertTrue("Key $key is out of order in $first", index > previousIndex)
            previousIndex = index
        }

        // No trailing commas anywhere, no whitespace padding.
        assertTrue("Unexpected trailing comma: $first", !first.contains(",}"))
        assertTrue("Unexpected trailing comma: $first", !first.contains(",]"))
        assertTrue("Unexpected whitespace: $first", !first.contains(" "))
        assertTrue(first.startsWith("{\"version\":1,"))
        assertTrue("Expected a closing brace: $first", first.endsWith("}"))
    }

    @Test
    fun differentRecipesEncodeDifferently() {
        val quiet = EditRecipe()
        val loud = EditRecipe(light = LightRecipe(exposure = 0.5f))
        val quietJson = RecipeCodec.encode(quiet)
        val loudJson = RecipeCodec.encode(loud)
        assertTrue("Recipes differing in exposure must not encode identically", quietJson != loudJson)
    }

    // ---- helpers -----------------------------------------------------------------------------------

    /**
     * Asserts that decoding [json] throws [RecipeFormatException], optionally that the message mentions
     * [mustMention]. Uses an explicit throw instead of JUnit's `fail` so the catch block stays non-empty
     * and a wrong exception type is not swallowed.
     */
    private fun expectFormatException(json: String, mustMention: String? = null): RecipeFormatException =
        captureFormatException("decode", json, mustMention) { RecipeCodec.decode(it) }

    private fun expectFormatExceptionForMigrate(
        json: String,
        mustMention: String? = null
    ): RecipeFormatException = captureFormatException("migrate", json, mustMention) { RecipeCodec.migrate(it) }

    private fun captureFormatException(
        label: String,
        json: String,
        mustMention: String?,
        call: (String) -> EditRecipe
    ): RecipeFormatException {
        // Capture rather than assert inside the catch, so the catch block does real work and the
        // happy path (no exception) is reported as a test failure instead of a swallowed error.
        val error: RecipeFormatException? = try {
            call(json)
            null
        } catch (caught: RecipeFormatException) {
            caught
        }
        if (error == null) {
            throw AssertionError("Expected RecipeFormatException from $label for [$json] but it decoded")
        }
        if (mustMention != null) {
            val message = error.message ?: ""
            assertTrue(
                "Message for $label on [$json] should mention '$mustMention' but was: $message",
                message.contains(mustMention)
            )
        }
        return error
    }
}
