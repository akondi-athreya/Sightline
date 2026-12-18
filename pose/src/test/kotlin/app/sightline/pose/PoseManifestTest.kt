package app.sightline.pose

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths

/**
 * Tests the registry against the **real** `tools/poses/poses.json`, not a fixture.
 *
 * The manifest is generated data that the app ships, so a fixture would only ever prove that
 * the parser agrees with itself. Reading the file the build actually packages is what catches
 * a regenerated manifest that broke the contract: a renamed category, an anchor that drifted
 * outside the image box, a placeholder that lost its `devOnly` flag.
 *
 * The file is located at `tools/poses/poses.json` relative to the module or any of its
 * parents, so the same test runs from Gradle and from a bare `kotlinc` + JUnit invocation.
 * `-Dsightline.poseManifest=<path>` overrides the search.
 */
class PoseManifestTest {

    // ---------------------------------------------------------------- the real manifest

    @Test
    fun realManifestParsesInto244UsableAssets() {
        val registry = loadRealRegistry(includeDevOnly = true)

        assertEquals(244, registry.size, "the shipped manifest is the 244-entry placeholder set")
        assertTrue(registry.skipped.isEmpty(), "no entry of the shipped manifest may be skipped: ${registry.skipped}")
        assertEquals(0, registry.devOnlyFilteredCount, "every placeholder is kept when devOnly is included")
        assertEquals(244, registry.declaredCount, "the manifest's own count field")
        assertFalse(registry.hasCountMismatch, "declared count must match the entries actually parsed")
        assertEquals(244, registry.totalEntryCount)
        assertEquals("1.0.0", registry.manifestVersion)
    }

    @Test
    fun everyCategoryIsPresentAndCarriesAtLeastEightPoses() {
        val registry = loadRealRegistry(includeDevOnly = true)
        val counts = registry.categoryCounts()

        assertEquals(
            PoseCategory.displayable().toSet(),
            counts.filterValues { it > 0 }.keys,
            "all six sections must exist; a missing section means the manifest lost a category",
        )
        for ((category, count) in counts) {
            assertTrue(count >= 8, "category ${category.name} has $count poses, the product floor is 8")
        }
        assertEquals(
            244,
            counts.values.sum(),
            "every pose must land in exactly one section: $counts",
        )
    }

    @Test
    fun poseIdsAreUnique() {
        val registry = loadRealRegistry(includeDevOnly = true)
        val ids = registry.all().map { it.id }

        assertEquals(ids.size, ids.toSet().size, "ids key favourites and analytics, so they must be unique")
        assertTrue(registry.skipCounts()[SkipReason.DUPLICATE_ID] == null, "a duplicate id would have been skipped")
    }

    @Test
    fun anchorsAreNormalisedAndFeetSitOnTheBottomRow() {
        val registry = loadRealRegistry(includeDevOnly = true)

        for (asset in registry.all()) {
            for ((name, anchor) in listOf(
                "head" to asset.anchors.head,
                "leftHand" to asset.anchors.leftHand,
                "rightHand" to asset.anchors.rightHand,
                "feet" to asset.anchors.feet,
            )) {
                assertTrue(anchor.isNormalised(), "${asset.id} $name ($anchor) must be inside 0..1")
            }
            // The pipeline crops tightly, so the foot line is the bottom row of pixels and the
            // overlay pins feet.y to the bottom of the detected box. An anchor well above 1.0
            // would float the figure above the ground.
            assertTrue(
                asset.anchors.feet.y > 0.9f,
                "${asset.id} feet.y is ${asset.anchors.feet.y}; the sole should sit on the bottom row",
            )
        }
    }

    @Test
    fun byIdFindsAKnownPoseAndItsCategory() {
        val registry = loadRealRegistry(includeDevOnly = true)
        val asset = registry.byId("solo_standing_front_01")

        assertNotNull(asset, "solo_standing_front_01 is in the shipped manifest")
        assertEquals(PoseCategory.SOLO, asset?.category)
        assertTrue(asset?.file?.endsWith(".png") == true, "the entry points at a PNG")
        assertNull(registry.byId("no_such_pose"), "an unknown id must return null, not throw")
    }

    // ---------------------------------------------------------------- the devOnly gate

    @Test
    fun releaseBuildDropsEveryDevOnlyPlaceholder() {
        // Every one of the 244 shipped entries is a generated placeholder with devOnly: true.
        // A release build must therefore show nothing at all rather than capsule art.
        val registry = loadRealRegistry(includeDevOnly = false)

        assertEquals(0, registry.size, "a release build must never show placeholder silhouettes")
        assertTrue(registry.all().isEmpty())
        assertEquals(244, registry.devOnlyFilteredCount, "all 244 entries are gated, and counted")
        assertTrue(registry.skipped.isEmpty(), "gating is not a defect, so nothing is reported as skipped")
        assertNull(
            registry.byId("solo_standing_front_01"),
            "the gate must also close byId, or a favourite could resurrect a placeholder",
        )
        for (category in PoseCategory.displayable()) {
            assertTrue(registry.byCategory(category).isEmpty(), "${category.name} must be empty in release")
        }
    }

    @Test
    fun debugBuildKeepsEveryPlaceholder() {
        val registry = loadRealRegistry(includeDevOnly = true)

        assertEquals(244, registry.size)
        assertEquals(0, registry.devOnlyFilteredCount)
        assertNotNull(registry.byId("solo_standing_front_01"))
    }

    @Test
    fun devOnlyDefaultsToFalseSoTheSafeBuildIsTheAccidentalOne() {
        // No flag passed: the caller forgot, so the registry must behave like a release build.
        val result = PoseRegistry.load(RealManifest.text)

        val registry = when (result) {
            is RegistryLoadResult.Success -> result.registry
            is RegistryLoadResult.Failure -> throw AssertionError("the real manifest failed to load: ${result.reason}")
        }
        assertFalse(registry.includeDevOnly, "includeDevOnly must default to false")
        assertEquals(0, registry.size)
        assertEquals(244, registry.devOnlyFilteredCount)
    }

    // ---------------------------------------------------------------- malformed input

    @Test
    fun truncatedManifestThrowsWithAnOffsetAndFailsToLoad() {
        val full = RealManifest.text
        val truncated = full.substring(0, full.length / 2)

        val error = assertThrows<PoseManifestException> { PoseManifest.parse(truncated) }
        val message = error.message ?: ""
        assertTrue(message.contains("offset"), "the message must name the offset, was: $message")
        assertTrue(
            message.contains(error.offset.toString()),
            "the message must contain the offset value ${error.offset}, was: $message",
        )
        assertTrue(error.offset in 0..truncated.length, "offset ${error.offset} must point inside the input")

        val result = PoseRegistry.load(truncated)
        assertTrue(result is RegistryLoadResult.Failure, "a truncated manifest must not yield a registry")
        val failure = result as RegistryLoadResult.Failure
        assertEquals(error.offset, failure.offset, "the failure carries the parser's offset")
    }

    @Test
    fun entryWithAnUnknownCategoryIsSkippedAndCounted() {
        val json = manifestWith(
            poseEntry(id = "solo_test_front_01"),
            poseEntry(id = "yoga_test_front_01", category = "yoga"),
        )

        val registry = loadRegistry(json, includeDevOnly = true)

        assertEquals(1, registry.size, "only the known-category pose survives")
        assertEquals(1, registry.skipped.size)
        assertEquals(SkipReason.UNKNOWN_CATEGORY, registry.skipped[0].reason)
        assertEquals("yoga_test_front_01", registry.skipped[0].id)
        assertEquals(1, registry.skipCounts()[SkipReason.UNKNOWN_CATEGORY])
        assertTrue(registry.byCategory(PoseCategory.UNKNOWN).isEmpty(), "UNKNOWN is never a rendered section")
        assertFalse(registry.hasCountMismatch, "a skipped entry is still an entry that was seen")
    }

    @Test
    fun entryWithZeroWidthIsSkippedAndCounted() {
        val json = manifestWith(
            poseEntry(id = "solo_test_front_01"),
            poseEntry(id = "solo_zero_front_01", width = 0),
        )

        val registry = loadRegistry(json, includeDevOnly = true)

        assertEquals(1, registry.size)
        assertEquals(1, registry.skipped.size)
        assertEquals(SkipReason.INVALID_DIMENSIONS, registry.skipped[0].reason)
        assertEquals(1, registry.skipCounts()[SkipReason.INVALID_DIMENSIONS])
        assertNull(registry.byId("solo_zero_front_01"))
    }

    @Test
    fun entryWithAnOutOfBoxAnchorIsSkippedAndCounted() {
        val json = manifestWith(poseEntry(id = "solo_bad_anchor_front_01", feetY = 1.4))

        val registry = loadRegistry(json, includeDevOnly = true)

        assertEquals(0, registry.size, "an unplaceable overlay is worse than a missing card")
        assertEquals(SkipReason.BAD_ANCHORS, registry.skipped[0].reason)
    }

    @Test
    fun manifestWithAnUnknownMajorVersionIsRejected() {
        val json = manifestWith(poseEntry(id = "solo_test_front_01"))
            .replace("\"1.0.0\"", "\"2.0.0\"")

        val result = PoseRegistry.load(json)

        assertTrue(result is RegistryLoadResult.Failure, "a future major version must be refused, not guessed at")
    }

    // ---------------------------------------------------------------- ordering

    @Test
    fun soloCategoryIsSortedById() {
        val registry = loadRealRegistry(includeDevOnly = true)
        val ids = registry.byCategory(PoseCategory.SOLO).map { it.id }

        assertTrue(ids.isNotEmpty(), "solo is the largest section and cannot be empty")
        assertEquals(ids.sorted(), ids, "the picker's order must be deterministic across builds")
        assertEquals(registry.all().map { it.id }.sorted(), registry.all().map { it.id })
    }

    // ---------------------------------------------------------------- helpers

    /** Loads the real manifest and fails the test with the reason if it cannot be loaded. */
    private fun loadRealRegistry(includeDevOnly: Boolean): PoseRegistry =
        loadRegistry(RealManifest.text, includeDevOnly)

    private fun loadRegistry(json: String, includeDevOnly: Boolean): PoseRegistry =
        when (val result = PoseRegistry.load(json, includeDevOnly = includeDevOnly)) {
            is RegistryLoadResult.Success -> result.registry
            is RegistryLoadResult.Failure -> throw AssertionError("expected a registry, got: ${result.reason}")
        }

    /** Wraps entries in a valid manifest envelope so each test only has to state what it varies. */
    private fun manifestWith(vararg entries: String): String = buildString {
        append("{\"schemaVersion\":\"1.0.0\",\"generator\":\"tools/poses/test\",\"seed\":1,")
        append("\"count\":").append(entries.size).append(",\"poses\":[")
        append(entries.joinToString(","))
        append("]}")
    }

    /** A complete, valid entry; every test varies exactly one field from this shape. */
    private fun poseEntry(
        id: String,
        category: String = "solo",
        width: Int = 146,
        height: Int = 361,
        feetY: Double = 0.9972,
        devOnly: Boolean = false,
    ): String = buildString {
        append("{\"id\":\"").append(id).append("\",")
        append("\"category\":\"").append(category).append("\",")
        append("\"facing\":\"front\",")
        append("\"anchors\":{")
        append("\"head\":{\"x\":0.5145,\"y\":0.0661},")
        append("\"leftHand\":{\"x\":0.0797,\"y\":0.459},")
        append("\"rightHand\":{\"x\":0.9208,\"y\":0.4593},")
        append("\"feet\":{\"x\":0.485,\"y\":").append(feetY).append("}},")
        append("\"width\":").append(width).append(",")
        append("\"height\":").append(height).append(",")
        append("\"file\":\"placeholders/").append(id).append(".png\",")
        append("\"licence\":\"CC0-1.0\",")
        append("\"source\":\"Sightline test fixture\",")
        append("\"figureCount\":1,")
        append("\"devOnly\":").append(devOnly)
        append("}")
    }
}

/**
 * Finds and caches the real manifest.
 *
 * Search order: the `sightline.poseManifest` system property, then `tools/poses/poses.json`
 * or `poses.json` in the working directory or up to eight levels above it. The walk up matters
 * because Gradle runs tests with the module directory as the working directory while a manual
 * invocation usually runs from the repo root.
 */
private object RealManifest {

    // Files.readString is Java 11+ and absent from Android's java.nio.file stub, so read bytes.
    val text: String by lazy { Files.readAllBytes(locate()).toString(Charsets.UTF_8) }

    private fun locate(): Path {
        val override = System.getProperty("sightline.poseManifest")
        if (!override.isNullOrBlank()) {
            val path = Paths.get(override)
            check(Files.isRegularFile(path)) { "sightline.poseManifest points at $path, which is not a file" }
            return path
        }

        val candidates = listOf("tools/poses/poses.json", "poses.json")
        var directory: Path? = Paths.get("").toAbsolutePath()
        var levels = 0
        while (directory != null && levels < 8) {
            for (candidate in candidates) {
                val path = directory.resolve(candidate)
                if (Files.isRegularFile(path)) return path
            }
            directory = directory.parent
            levels++
        }
        throw IllegalStateException(
            "could not find tools/poses/poses.json from ${Paths.get("").toAbsolutePath()}; " +
                "pass -Dsightline.poseManifest=<path> to point at it",
        )
    }
}
