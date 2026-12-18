package app.sightline.edit.recipe

import java.nio.charset.StandardCharsets
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Behavioural tests for [RecipeCodec].
 *
 * These are the contract for the whole app: every later phase assumes that a recipe survives a save
 * and load unchanged, and that a damaged file degrades instead of crashing. The tests therefore come
 * in pairs: fidelity on the happy path, and explicit graceful-degradation cases for bad input.
 *
 * The last four sections are the regression tests for an independent QA pass that found three silent
 * data-loss bugs in the codec: a version that could not be read decoded as version 1, a lone surrogate
 * survived a parse but was destroyed by the UTF-8 save, and an empty curve list did not round-trip.
 * Every one of those tests fails against the code as it was before the fix, which is the only thing
 * that makes them worth having.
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

    // ---- F1: the version gate: absent defaults, unreadable throws -----------------------------------

    @Test
    fun unreadableVersionIsRejectedRatherThanDowngraded() {
        // Each document below declares *some* version. None of them is a v1 document. Each one used
        // to fall through the tolerant intOr reader and decode as version 1, silently dropping the
        // fields a newer build had written and then re-encoding that loss back over the user's file.
        // The message must quote the value, so a field report identifies the document that broke.
        expectFormatException("{\"version\":1.5}", "1.5")
        expectFormatException("{\"version\":\"2\"}", "\"2\"")
        expectFormatException("{\"version\":null}", "null")
        expectFormatException("{\"version\":true}", "true")
        expectFormatException("{\"version\":[2]}", "[2]")
        expectFormatException("{\"version\":2147483648}", "2147483648")
        // Overflow to infinity and a nested object are unreadable in the same way.
        expectFormatException("{\"version\":1e999}", "1e999")
        expectFormatException("{\"version\":{\"n\":2}}", "{\"n\":2}")
    }

    @Test
    fun unreadableVersionMessageSaysWhyItIsFatal() {
        val error = expectFormatException("{\"version\":\"2\"}", "\"2\"")
        val message = error.message ?: ""
        assertTrue("Message should name the field: $message", message.contains("version"))
        assertTrue(
            "Message should say an absent version is the only default: $message",
            message.contains("absent")
        )
    }

    @Test
    fun unreadableVersionDoesNotDecodeAndReEncodeAsOne() {
        // The bug's actual shape: it was not that the value was ignored, it was that the document was
        // accepted and then rewritten with "version":1, erasing the evidence.
        val documents = listOf(
            "{\"version\":\"2\",\"effects\":{\"grain\":{\"amount\":0.4}}}",
            "{\"version\":2.5,\"light\":{\"exposure\":0.4}}"
        )
        for (document in documents) {
            val rejected: RecipeFormatException? = try {
                RecipeCodec.decode(document)
                null
            } catch (caught: RecipeFormatException) {
                caught
            }
            if (rejected == null) {
                throw AssertionError("Unreadable version was decoded instead of rejected: $document")
            }
        }
    }

    @Test
    fun absentVersionDefaultsToOne() {
        // The other half of the rule: absence is not an error, it is the pre-versioning format.
        assertEquals(1, RecipeCodec.decode("{}").version)
        val noVersionKey = RecipeCodec.decode("{\"light\":{\"exposure\":0.5}}")
        assertEquals(1, noVersionKey.version)
        assertEquals(0.5f, noVersionKey.light.exposure, 0f)
        // Whole numbers written in other legal spellings are still read as that version.
        assertEquals(1, RecipeCodec.decode("{\"version\":1.0}").version)
        assertEquals(1, RecipeCodec.decode("{\"version\":1e0}").version)
        assertEquals(1, RecipeCodec.decode("{\"version\":1,\"light\":{\"exposure\":0.5}}").version)
    }

    @Test
    fun outOfRangeVersionStillThrowsWithItsOwnMessage() {
        // Range checking is unchanged by the strict read: 0 and 99 are readable numbers, just not
        // versions this build can use, and they keep their specific messages.
        expectFormatException("{\"version\":0}", "0")
        expectFormatException("{\"version\":99}", "99")
        expectFormatException("{\"version\":-1}", "-1")
    }

    // ---- F2: lone surrogates are rejected, valid pairs survive UTF-8 -------------------------------

    @Test
    fun loneHighSurrogateIsRejectedAtParseTime() {
        // "\uD83D" is half of the camera glyph. In memory it is a 1-char String holding 0xD83D; the
        // moment it is written as UTF-8 it becomes 0x3F, '?'. It is refused rather than repaired.
        val error = expectJsonFormatException("\"\\uD83D\"", "surrogate")
        val message = error.message ?: ""
        assertTrue("Message should name the offset: $message", message.contains("index"))
        assertTrue("Message should name the code unit: $message", message.contains("D83D"))
    }

    @Test
    fun loneLowSurrogateIsRejectedAtParseTime() {
        expectJsonFormatException("\"\\uDCF7\"", "surrogate")
    }

    @Test
    fun rawLoneSurrogateInDocumentIsRejected() {
        // Not escaped: the unpaired unit arrives literally in the text, and is caught the same way.
        val loneHigh = "\"" + '\uD83D' + "\""
        expectJsonFormatException(loneHigh, "surrogate")
    }

    @Test
    fun highSurrogateFollowedByOrdinaryCharacterIsRejected() {
        expectJsonFormatException("\"\\uD83Dabc\"", "surrogate")
        expectJsonFormatException("\"\\uD83D\\uD83D\"", "surrogate")
    }

    @Test
    fun loneSurrogateInARecipeIsRejectedToo() {
        // Through the codec, not just the parser: a device name is a String like any other.
        expectFormatException("{\"meta\":{\"device\":\"cam \\uD83D\"}}", "surrogate")
    }

    @Test
    fun validSurrogatePairRoundTripsThroughUtf8Bytes() {
        val text = "{\"meta\":{\"device\":\"cam \\ud83d\\udcf7\"}}"
        val decoded = RecipeCodec.decode(text)
        val expected = "cam " + "\uD83D\uDCF7"
        assertEquals(expected, decoded.meta.device)

        val encoded = RecipeCodec.encode(decoded)
        val bytes = encoded.toByteArray(StandardCharsets.UTF_8)
        val reread = RecipeCodec.decode(String(bytes, StandardCharsets.UTF_8))

        assertEquals(decoded, reread)
        // The glyph survives as its four UTF-8 bytes, not as one '?'.
        assertTrue("The pair was mangled: $encoded", encoded.contains(expected))
        assertTrue("The pair was mangled in the bytes", String(bytes, StandardCharsets.UTF_8).contains(expected))
        assertEquals(encoded, RecipeCodec.encode(reread))
    }

    @Test
    fun encodingARecipeWithALoneSurrogateIsRejected() {
        // The parse-side fix stops a file producing this, but a tree can also be built in code. The
        // writer must not turn it into '?' either.
        val recipe = EditRecipe(meta = ShotMeta(device = "cam " + '\uD83D'))
        val error = captureEncodeException(recipe)
        assertTrue(
            "Message should name the surrogate: " + error.message,
            error.message?.contains("surrogate") == true
        )
    }

    @Test
    fun fullRecipeSurvivesTheUtf8PersistencePath() {
        // The documented save path is encode -> UTF-8 bytes -> file -> UTF-8 string -> decode.
        val recipe = EditRecipe(
            look = LookRecipe(id = "caf\u00e9 " + "\uD83D\uDCF7", strength = 0.5f),
            meta = ShotMeta(lens = "\u00b5" + "4/3 12-40", device = "Pixel 9 \u2014 \u00e9dition")
        )
        val bytes = RecipeCodec.encode(recipe).toByteArray(StandardCharsets.UTF_8)
        assertEquals(recipe, RecipeCodec.decode(String(bytes, StandardCharsets.UTF_8)))
    }

    // ---- F3: an empty curve list is a value, not a fallback ----------------------------------------

    @Test
    fun emptyCurveListRoundTripsAsEmpty() {
        val recipe = EditRecipe(
            color = ColorRecipe(
                curves = CurveSet(rgb = emptyList(), r = emptyList(), g = emptyList(), b = emptyList())
            )
        )
        val encoded = RecipeCodec.encode(recipe)
        assertTrue("Encoder should write an empty array: $encoded", encoded.contains("\"rgb\":[]"))

        val decoded = RecipeCodec.decode(encoded)
        assertEquals(emptyList<CurvePoint>(), decoded.color.curves.rgb)
        assertEquals(emptyList<CurvePoint>(), decoded.color.curves.r)
        assertEquals(emptyList<CurvePoint>(), decoded.color.curves.g)
        assertEquals(emptyList<CurvePoint>(), decoded.color.curves.b)
        assertEquals(recipe, decoded)
        // Fixed point: encode -> decode -> encode is byte-identical.
        assertEquals(encoded, RecipeCodec.encode(decoded))
    }

    @Test
    fun absentCurveKeyGivesIdentityCurve() {
        // The distinction the fix turns on: absent means identity, empty means empty.
        val decoded = RecipeCodec.decode("{\"color\":{\"curves\":{}}}")
        assertEquals(CurveSet(), decoded.color.curves)
        assertEquals(
            listOf(CurvePoint(0f, 0f), CurvePoint(1f, 1f)),
            decoded.color.curves.rgb
        )

        val emptyCurves = EditRecipe(
            color = ColorRecipe(
                curves = CurveSet(rgb = emptyList(), r = emptyList(), g = emptyList(), b = emptyList())
            )
        )
        assertTrue(
            "An absent curve key and an empty curve list must not encode identically",
            RecipeCodec.encode(decoded) != RecipeCodec.encode(emptyCurves)
        )
        assertTrue(RecipeCodec.decode(RecipeCodec.encode(decoded)) != emptyCurves)
    }

    @Test
    fun oneEmptyCurveAmongPopulatedOnesRoundTrips() {
        val curves = CurveSet(
            rgb = emptyList(),
            r = listOf(CurvePoint(0f, 0.1f), CurvePoint(1f, 0.9f)),
            g = emptyList(),
            b = listOf(CurvePoint(0.5f, 0.5f))
        )
        val recipe = EditRecipe(color = ColorRecipe(curves = curves))
        val decoded = RecipeCodec.decode(RecipeCodec.encode(recipe))
        assertEquals(recipe, decoded)
        assertEquals(emptyList<CurvePoint>(), decoded.color.curves.g)
        assertEquals(2, decoded.color.curves.r.size)
    }

    @Test
    fun curveArrayOfUnusablePointsStillFallsBackToIdentity() {
        // Unchanged policy, pinned here so the empty-list fix cannot be read as "any junk is empty":
        // a non-empty array with no usable point is a corrupt curve, not a cleared one.
        val decoded = RecipeCodec.decode("{\"color\":{\"curves\":{\"rgb\":[1,2,3]}}}")
        assertEquals(listOf(CurvePoint(0f, 0f), CurvePoint(1f, 1f)), decoded.color.curves.rgb)
    }

    // ---- F4: non-finite floats are rejected, never written as 0 -----------------------------------

    @Test
    fun nonFiniteFloatIsRejectedAtEncode() {
        // Writing 0 for NaN is silent data loss: the file would decode to a different recipe than the
        // one that was encoded. Rejected at the writer, so every Float field is covered at once.
        assertEncodeRejectsNonFinite(EditRecipe(light = LightRecipe(exposure = Float.NaN)), "NaN")
        assertEncodeRejectsNonFinite(
            EditRecipe(light = LightRecipe(contrast = Float.POSITIVE_INFINITY)),
            "+Infinity"
        )
        assertEncodeRejectsNonFinite(
            EditRecipe(light = LightRecipe(highlights = Float.NEGATIVE_INFINITY)),
            "-Infinity"
        )
        // Not just the light block: a curve point is a Float too.
        assertEncodeRejectsNonFinite(
            EditRecipe(
                color = ColorRecipe(
                    curves = CurveSet(rgb = listOf(CurvePoint(0f, Float.NaN)))
                )
            ),
            "NaN"
        )
    }

    @Test
    fun finiteExtremesStillEncodeAndRoundTrip() {
        // The guard is about non-finite values only: the largest and smallest finite Floats, and a
        // value that is merely very large, are all writable and must survive.
        val recipe = EditRecipe(
            light = LightRecipe(
                exposure = Float.MAX_VALUE,
                contrast = -Float.MAX_VALUE,
                highlights = Float.MIN_VALUE,
                shadows = 1.0e-38f
            )
        )
        assertEquals(recipe, RecipeCodec.decode(RecipeCodec.encode(recipe)))
    }

    // ---- F5: duplicate keys are rejected (documented behaviour) -----------------------------------

    @Test
    fun duplicateKeysAreRejectedRatherThanLastWins() {
        // DOCUMENTED BEHAVIOUR: a duplicate key in one object is a syntax error. Last-wins would be
        // silent data loss of the exact kind this module exists to prevent - the second value would
        // replace the first with nothing in the result to say a value was dropped. No writer in this
        // app emits duplicates, so a document containing them was hand-edited or corrupted.
        val error = expectFormatException("{\"version\":1,\"version\":99}", "Duplicate object key")
        assertTrue(
            "Message should name the key: " + error.message,
            error.message?.contains("\"version\"") == true
        )
        expectFormatException("{\"light\":{\"exposure\":0.5,\"exposure\":0}}", "Duplicate")
        expectFormatException("{\"a\":{\"b\":1,\"b\":2}}", "Duplicate")
        expectFormatException("{\"a\":1,\"b\":2,\"a\":3}", "Duplicate")
    }

    @Test
    fun sameKeyInDifferentObjectsIsNotADuplicate() {
        // Only one object's own key list is checked; the same name nested elsewhere is normal.
        val decoded = RecipeCodec.decode(
            "{\"look\":{\"id\":\"portra\"},\"frame\":{\"id\":\"polaroid\"}}"
        )
        assertEquals("portra", decoded.look.id)
        assertEquals("polaroid", decoded.frame.id)
    }

    // ---- F6: a leading BOM is stripped ------------------------------------------------------------

    @Test
    fun leadingBomIsStrippedBeforeParsing() {
        val bom = '\uFEFF'
        val decoded = RecipeCodec.decode(bom + "{\"version\":1,\"light\":{\"exposure\":0.25}}")
        assertEquals(0.25f, decoded.light.exposure, 0f)
        assertEquals(1, decoded.version)
        assertEquals(EditRecipe(), RecipeCodec.decode(bom + "{}"))
        // A BOM after whitespace is still a leading BOM.
        assertEquals(EditRecipe(), RecipeCodec.decode(bom + "  {}"))
        // Only a leading one: anywhere else it is still an error, and a document of nothing but a
        // BOM is still empty.
        expectFormatException("{}" + bom, "trailing")
        expectFormatException(bom.toString())
    }

    // ---- F8: the writer's depth guard -------------------------------------------------------------

    @Test
    fun deepHandBuiltTreeFailsCleanlyInsteadOfOverflowingTheStack() {
        // Built iteratively on purpose: the recursion under test is the writer's, not this test's.
        var tree: JsonValue = Json.str("bottom")
        var depth = 0
        while (depth < 10_000) {
            tree = Json.arr(listOf(tree))
            depth++
        }

        val error: RecipeFormatException? = try {
            Json.write(tree)
            null
        } catch (caught: RecipeFormatException) {
            caught
        }
        if (error == null) {
            throw AssertionError("Expected RecipeFormatException for a 10000-deep tree, but it was written")
        }
        assertTrue(
            "Message should name the depth limit: " + error.message,
            error.message?.contains("Nesting deeper than") == true
        )
    }

    @Test
    fun writerDepthLimitMatchesTheReader() {
        // The reader has always refused to descend past its limit; the writer now agrees with it, so
        // anything this build writes is something this build can read. Boundary pinned exactly.
        val allowed = nest(64)
        val written = Json.write(allowed)
        assertEquals(64, written.count { character -> character == '[' })
        Json.parse(written)

        val tooDeep = nest(65)
        val error: RecipeFormatException? = try {
            Json.write(tooDeep)
            null
        } catch (caught: RecipeFormatException) {
            caught
        }
        if (error == null) {
            throw AssertionError("Expected RecipeFormatException at 65 levels of nesting")
        }
        // And the reader rejects that same depth, so the two limits really are the same number.
        val deepText = "[".repeat(66) + "\"bottom\"" + "]".repeat(66)
        expectJsonFormatException(deepText, "Nesting deeper than")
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

    /** Asserts that parsing [text] as raw JSON throws, optionally that the message mentions [mustMention]. */
    private fun expectJsonFormatException(text: String, mustMention: String? = null): RecipeFormatException {
        val error: RecipeFormatException? = try {
            Json.parse(text)
            null
        } catch (caught: RecipeFormatException) {
            caught
        }
        if (error == null) {
            throw AssertionError("Expected RecipeFormatException from Json.parse for [$text] but it parsed")
        }
        if (mustMention != null) {
            val message = error.message ?: ""
            assertTrue(
                "Message for Json.parse on [$text] should mention '$mustMention' but was: $message",
                message.contains(mustMention)
            )
        }
        return error
    }

    /** Asserts that encoding [recipe] throws, and returns the exception so the message can be checked. */
    private fun captureEncodeException(recipe: EditRecipe): RecipeFormatException {
        val error: RecipeFormatException? = try {
            RecipeCodec.encode(recipe)
            null
        } catch (caught: RecipeFormatException) {
            caught
        }
        if (error == null) {
            throw AssertionError("Expected RecipeFormatException from encode but it succeeded")
        }
        return error
    }

    private fun assertEncodeRejectsNonFinite(recipe: EditRecipe, mustMention: String) {
        val error = captureEncodeException(recipe)
        val message = error.message ?: ""
        assertTrue(
            "Message should name '$mustMention' but was: $message",
            message.contains(mustMention)
        )
    }

    /** A tree of [levels] nested single-element arrays around a string, built without recursion. */
    private fun nest(levels: Int): JsonValue {
        var tree: JsonValue = Json.str("bottom")
        for (index in 0 until levels) {
            tree = Json.arr(listOf(tree))
        }
        return tree
    }

    private fun captureFormatException(
        label: String,
        json: String,
        mustMention: String?,
        call: (String) -> Unit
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
