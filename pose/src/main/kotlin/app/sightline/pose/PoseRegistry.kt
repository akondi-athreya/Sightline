package app.sightline.pose

/**
 * Why a manifest entry was not turned into a [PoseAsset].
 *
 * The list is closed and small on purpose: the point of counting rejections is that a
 * shrunken registry is *explained*. Without it, a manifest that half-parses looks like an app
 * that only has 3 poses.
 */
enum class SkipReason {

    /** `category` was missing or not one of the six known strings. Fail closed. */
    UNKNOWN_CATEGORY,

    /** `id` was missing or blank; without a stable id there is nothing to key a favourite on. */
    MISSING_ID,

    /** `file` was missing or blank, so there is no PNG to draw. */
    MISSING_FILE,

    /** `licence` or `source` was blank; an asset with no provenance cannot ship. */
    MISSING_PROVENANCE,

    /** An anchor was missing or outside 0..1, so the overlay could not be placed reliably. */
    BAD_ANCHORS,

    /** `width` or `height` was absent or not positive. */
    INVALID_DIMENSIONS,

    /** `figureCount` was present but not positive. */
    INVALID_FIGURE_COUNT,

    /** A second entry reused an id already claimed by an earlier entry. */
    DUPLICATE_ID,
}

/**
 * One rejected manifest entry, with enough context to fix the manifest.
 *
 * @property id the entry's id if it had one; null when the id itself was the problem.
 * @property reason the closed-set category of the defect.
 * @property detail a one-line explanation naming the offending value.
 */
data class SkippedPose(val id: String?, val reason: SkipReason, val detail: String)

/** Either a usable [PoseRegistry] or the reason it could not be built. */
sealed interface RegistryLoadResult {

    /** The manifest parsed and a registry was built; it may legitimately be empty. */
    data class Success(val registry: PoseRegistry) : RegistryLoadResult

    /**
     * The manifest could not be used at all.
     *
     * @property reason human-readable explanation, already including the offset when the
     *   failure came from the parser.
     * @property offset character offset into the manifest when the failure was positional.
     */
    data class Failure(val reason: String, val offset: Int? = null) : RegistryLoadResult
}

/**
 * The app's view of `tools/poses/poses.json`: validated assets, grouped and sorted.
 *
 * Two jobs, both fail-closed:
 *
 * 1. **Only validated assets get in.** [load] turns each raw entry into a [PoseAsset] or a
 *    [SkippedPose]; nothing half-valid reaches the overlay.
 * 2. **`devOnly` assets are gated by [includeDevOnly].** The 244 silhouettes that exist today
 *    are procedural placeholders, every one of them `"devOnly": true`. They exist so the
 *    overlay, the loader and the alignment maths could be built before the real renders.
 *    Shipping them would put blobby capsule figures in front of users as the product's face —
 *    embarrassing in a way no crash log would ever tell you about, because nothing breaks;
 *    it just looks bad and nobody notices in review.
 *
 *    So the gate is a constructor flag, and it **defaults to `false`**. The app passes
 *    `BuildConfig.DEBUG`, which means a release build excludes them even if nobody remembers
 *    this file exists. That direction of default is the whole point: the safe behaviour is
 *    what you get by doing nothing, and a debug build is the only place a mistake is visible.
 *    Filtering happens here, at the single point every pose comes through, so [byId] and
 *    [byCategory] cannot leak a placeholder that [all] would have hidden.
 *
 * @param assets validated assets, dev-only ones included; the gate is applied here.
 * @param includeDevOnly true only in debug builds. Defaults to false so the release-safe
 *   behaviour is the one you get by accident.
 * @param initialSkipped entries [load] already rejected, carried through for reporting.
 * @param declaredCount the `count` the manifest claimed, so a mismatch is visible.
 * @param manifestVersion the manifest's `schemaVersion`, for logging and bug reports.
 */
class PoseRegistry(
    assets: List<PoseAsset>,
    val includeDevOnly: Boolean = false,
    initialSkipped: List<SkippedPose> = emptyList(),
    val declaredCount: Int = assets.size,
    val manifestVersion: String = "",
) {

    private val rejected: MutableList<SkippedPose> = initialSkipped.toMutableList()

    private val visibleAssets: List<PoseAsset>

    private val assetsById: Map<String, PoseAsset>

    private val assetsByCategory: Map<PoseCategory, List<PoseAsset>>

    private val skippedSnapshot: List<SkippedPose>

    /**
     * How many assets the dev-only gate removed.
     *
     * Counted separately from [skipped] because they are not defects: in a release build of
     * today's manifest this is 244, which is expected, whereas a skipped entry is a manifest
     * bug someone should fix.
     */
    val devOnlyFilteredCount: Int

    init {
        val accepted = ArrayList<PoseAsset>(assets.size)
        val claimedIds = HashSet<String>(assets.size)
        var devOnlyDropped = 0
        for (asset in assets) {
            if (!asset.category.isDisplayable) {
                // A caller can hand-build an UNKNOWN asset; keep the fail-closed promise anyway.
                rejected += SkippedPose(
                    id = asset.id,
                    reason = SkipReason.UNKNOWN_CATEGORY,
                    detail = "category ${asset.category} has no section and cannot be shown",
                )
            } else if (!claimedIds.add(asset.id)) {
                rejected += SkippedPose(
                    id = asset.id,
                    reason = SkipReason.DUPLICATE_ID,
                    detail = "id \"${asset.id}\" is already claimed by an earlier asset",
                )
            } else if (asset.devOnly && !includeDevOnly) {
                devOnlyDropped++
            } else {
                accepted += asset
            }
        }
        val sorted = accepted.sortedBy { it.id }
        visibleAssets = sorted
        assetsById = sorted.associateBy { it.id }
        val grouped = LinkedHashMap<PoseCategory, MutableList<PoseAsset>>()
        for (asset in sorted) {
            grouped.getOrPut(asset.category) { ArrayList() } += asset
        }
        val frozen = LinkedHashMap<PoseCategory, List<PoseAsset>>(grouped.size)
        for ((category, members) in grouped) {
            frozen[category] = members.toList()
        }
        assetsByCategory = frozen
        skippedSnapshot = rejected.toList()
        devOnlyFilteredCount = devOnlyDropped
    }

    /** Number of assets this registry will show. */
    val size: Int
        get() = visibleAssets.size

    /** Every entry the manifest contained: shown, dev-only filtered, or skipped. */
    val totalEntryCount: Int
        get() = visibleAssets.size + devOnlyFilteredCount + skippedSnapshot.size

    /** Rejected entries with the reason for each, so a bad manifest is diagnosable. */
    val skipped: List<SkippedPose>
        get() = skippedSnapshot

    /** True when the manifest's declared `count` disagrees with what was actually parsed. */
    val hasCountMismatch: Boolean
        get() = declaredCount != totalEntryCount

    /** All visible assets, sorted by id for a deterministic order across builds. */
    fun all(): List<PoseAsset> = visibleAssets

    /**
     * The visible assets of one section, sorted by id.
     *
     * Returns an empty list for [PoseCategory.UNKNOWN] and for a section with nothing in it —
     * an empty section is a UI decision, not an error.
     */
    fun byCategory(category: PoseCategory): List<PoseAsset> =
        assetsByCategory[category] ?: emptyList()

    /**
     * Looks a pose up by its stable id.
     *
     * Looks only at visible assets: a dev-only placeholder must not be reachable through a
     * favourite or a deep link in a release build either.
     */
    fun byId(id: String): PoseAsset? = assetsById[id]

    /** Categories that actually have something to show, in UI order. */
    fun populatedCategories(): List<PoseCategory> =
        PoseCategory.displayable().filter { assetsByCategory.containsKey(it) }

    /** Rejection counts per reason, for a one-line diagnostic in a bug report. */
    fun skipCounts(): Map<SkipReason, Int> = skippedSnapshot.groupingBy { it.reason }.eachCount()

    /** Visible assets per category, in UI order, including empty sections. */
    fun categoryCounts(): Map<PoseCategory, Int> =
        PoseCategory.displayable().associateWith { byCategory(it).size }

    companion object {

        /** Major manifest version this build understands; a different major is rejected. */
        const val SUPPORTED_MAJOR_VERSION: Int = 1

        /**
         * Parses a manifest and builds a registry, or explains why it could not.
         *
         * @param json the manifest text, e.g. read from `tools/poses/poses.json`.
         * @param includeDevOnly pass `BuildConfig.DEBUG`. The default is `false` so a caller
         *   that forgets the argument gets the release-safe registry, never the other way
         *   round.
         */
        fun load(json: String, includeDevOnly: Boolean = false): RegistryLoadResult {
            val manifest = try {
                PoseManifest.parse(json)
            } catch (error: PoseManifestException) {
                return RegistryLoadResult.Failure(
                    reason = error.message ?: "the pose manifest is malformed",
                    offset = error.offset,
                )
            }

            val majorVersion = manifest.schemaVersion.substringBefore('.').toIntOrNull()
                ?: return RegistryLoadResult.Failure(
                    reason = "schemaVersion \"${manifest.schemaVersion}\" is not a major.minor.patch version",
                )
            if (majorVersion != SUPPORTED_MAJOR_VERSION) {
                // A major bump means the entry shape may have changed under us; guessing at
                // unknown fields would be worse than refusing to load.
                return RegistryLoadResult.Failure(
                    reason = "schemaVersion \"${manifest.schemaVersion}\" has major version " +
                        "$majorVersion, but this build understands only $SUPPORTED_MAJOR_VERSION.x.y",
                )
            }

            val assets = ArrayList<PoseAsset>(manifest.entries.size)
            val skipped = ArrayList<SkippedPose>()
            val claimedIds = HashSet<String>(manifest.entries.size)
            for (entry in manifest.entries) {
                when (val validated = validate(entry, claimedIds)) {
                    is Validation.Accepted -> assets += validated.asset
                    is Validation.Rejected -> skipped += validated.skipped
                }
            }

            return RegistryLoadResult.Success(
                PoseRegistry(
                    assets = assets,
                    includeDevOnly = includeDevOnly,
                    initialSkipped = skipped,
                    declaredCount = manifest.declaredCount,
                    manifestVersion = manifest.schemaVersion,
                ),
            )
        }

        /**
         * Turns one raw entry into a validated asset or a rejection.
         *
         * Checks run cheapest-and-most-likely-first, and every failure names the field and
         * value, because the person reading the log is looking at a generated file.
         */
        private fun validate(entry: PoseManifestEntry, claimedIds: MutableSet<String>): Validation {
            val id = entry.id?.takeIf { it.isNotBlank() }
                ?: return Validation.Rejected(
                    SkippedPose(
                        id = entry.id,
                        reason = SkipReason.MISSING_ID,
                        detail = "entry has no usable id, so it cannot be referenced",
                    ),
                )

            val category = PoseCategory.fromManifest(entry.category)
            if (!category.isDisplayable) {
                return Validation.Rejected(
                    SkippedPose(
                        id = id,
                        reason = SkipReason.UNKNOWN_CATEGORY,
                        detail = "category \"${entry.category ?: ""}\" is not one of " +
                            PoseCategory.displayable().joinToString { it.manifestName },
                    ),
                )
            }

            val file = entry.file?.takeIf { it.isNotBlank() }
                ?: return Validation.Rejected(
                    SkippedPose(
                        id = id,
                        reason = SkipReason.MISSING_FILE,
                        detail = "entry has no file path, so there is no PNG to draw",
                    ),
                )

            val licence = entry.licence?.takeIf { it.isNotBlank() }
                ?: return Validation.Rejected(
                    SkippedPose(
                        id = id,
                        reason = SkipReason.MISSING_PROVENANCE,
                        detail = "entry has an empty licence; an unlicensed asset cannot ship",
                    ),
                )

            val source = entry.source?.takeIf { it.isNotBlank() }
                ?: return Validation.Rejected(
                    SkippedPose(
                        id = id,
                        reason = SkipReason.MISSING_PROVENANCE,
                        detail = "entry has an empty source, so its licence claim cannot be checked",
                    ),
                )

            val width = entry.width ?: 0
            val height = entry.height ?: 0
            if (width < 1 || height < 1) {
                return Validation.Rejected(
                    SkippedPose(
                        id = id,
                        reason = SkipReason.INVALID_DIMENSIONS,
                        detail = "dimensions ${width}x$height are not positive, so the crop is unusable",
                    ),
                )
            }

            // Absent figureCount means one figure: that is the overwhelming case and the
            // schema treats the field as optional. A present-but-invalid count is a defect.
            val figureCount = entry.figureCount ?: 1
            if (figureCount < 1) {
                return Validation.Rejected(
                    SkippedPose(
                        id = id,
                        reason = SkipReason.INVALID_FIGURE_COUNT,
                        detail = "figureCount $figureCount is not positive",
                    ),
                )
            }

            val anchors = toAnchors(entry.anchors)
                ?: return Validation.Rejected(
                    SkippedPose(
                        id = id,
                        reason = SkipReason.BAD_ANCHORS,
                        detail = "anchors are missing a point or leave the 0..1 image box; " +
                            "the overlay could not be placed reliably",
                    ),
                )

            if (!claimedIds.add(id)) {
                return Validation.Rejected(
                    SkippedPose(
                        id = id,
                        reason = SkipReason.DUPLICATE_ID,
                        detail = "id \"$id\" is already claimed by an earlier entry",
                    ),
                )
            }

            return Validation.Accepted(
                PoseAsset(
                    id = id,
                    category = category,
                    facing = PoseFacing.fromManifest(entry.facing),
                    file = file,
                    width = width,
                    height = height,
                    anchors = anchors,
                    licence = licence,
                    source = source,
                    // Absent devOnly means "not a placeholder", matching the schema: the
                    // production pipeline writes false, only generated stand-ins write true.
                    devOnly = entry.devOnly == true,
                    figureCount = figureCount,
                ),
            )
        }

        /** Validates all four anchors at once; null if any is missing or out of range. */
        private fun toAnchors(raw: PoseManifestAnchors?): PoseAnchors? {
            if (raw == null) return null
            val head = toAnchor(raw.head) ?: return null
            val leftHand = toAnchor(raw.leftHand) ?: return null
            val rightHand = toAnchor(raw.rightHand) ?: return null
            val feet = toAnchor(raw.feet) ?: return null
            return PoseAnchors(head = head, leftHand = leftHand, rightHand = rightHand, feet = feet)
        }

        private fun toAnchor(point: PoseManifestPoint?): PoseAnchor? {
            if (point == null) return null
            val x = point.x ?: return null
            val y = point.y ?: return null
            // Reject rather than clamp: an out-of-box anchor means the crop and the anchors
            // disagree, and clamping would draw the overlay confidently in the wrong place.
            if (!x.isFinite() || !y.isFinite() || x < 0.0 || x > 1.0 || y < 0.0 || y > 1.0) return null
            return PoseAnchor(x = x.toFloat(), y = y.toFloat())
        }
    }
}

/** Outcome of validating one manifest entry. Private: only [PoseRegistry.load] builds it. */
private sealed interface Validation {

    data class Accepted(val asset: PoseAsset) : Validation

    data class Rejected(val skipped: SkippedPose) : Validation
}
