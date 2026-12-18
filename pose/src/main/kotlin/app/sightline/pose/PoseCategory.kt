package app.sightline.pose

/**
 * The six pose browser sections, in the order they appear in the UI.
 *
 * Declaration order is deliberate: the pose picker renders sections in this order, so
 * changing it here changes the app's navigation. [UNKNOWN] is last on purpose — it is never
 * a section, it is the bucket a bad manifest entry falls into.
 *
 * The enum **fails closed**. A manifest string this build does not recognise maps to
 * [UNKNOWN], and [PoseRegistry] drops every [UNKNOWN] pose from the registry and records it
 * as a skipped entry. The alternative — defaulting an unknown category to, say, [SOLO] —
 * would show a pose in the wrong section with no trace that anything went wrong. A missing
 * card is a visible, countable, fixable bug; a card in the wrong section looks like the app
 * working. The manifest is a build-time asset, so strictness costs nothing at runtime.
 *
 * @property manifestName the lowercase string used in `poses.json`, or "" for [UNKNOWN].
 */
enum class PoseCategory(val manifestName: String) {
    SOLO("solo"),
    COUPLE("couple"),
    GROUP("group"),
    TRAVEL("travel"),
    SELFIE("selfie"),
    SEATED("seated"),

    /** Bucket for a category string this build does not know. Never rendered. */
    UNKNOWN("");

    /**
     * Whether this category can be shown as a section.
     *
     * False only for [UNKNOWN]; callers use it instead of comparing against [UNKNOWN]
     * directly so the rule lives in one place.
     */
    val isDisplayable: Boolean
        get() = this != UNKNOWN

    companion object {

        /**
         * Maps a manifest string to a category, returning [UNKNOWN] for anything unrecognised.
         *
         * Matching is exact and case-sensitive: the schema's enum is lowercase, so "Solo" or
         * " solo" is a manifest defect worth surfacing rather than papering over with a
         * normalisation that would hide a broken generator.
         */
        fun fromManifest(value: String?): PoseCategory {
            if (value == null) return UNKNOWN
            for (category in entries) {
                if (category != UNKNOWN && category.manifestName == value) return category
            }
            return UNKNOWN
        }

        /** The displayable categories in UI order, i.e. everything except [UNKNOWN]. */
        fun displayable(): List<PoseCategory> = entries.filter { it.isDisplayable }
    }
}
