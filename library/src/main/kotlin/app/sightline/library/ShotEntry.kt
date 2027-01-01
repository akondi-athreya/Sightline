package app.sightline.library

/**
 * Raised when shot-library JSON cannot be read, does not satisfy the schema,
 * or was written by a build that this one cannot safely interpret.
 *
 * One exception type for the whole library on purpose: every caller reaction
 * is the same (refuse, keep the old bytes, tell the user), and a hierarchy of
 * narrow types would invite callers to catch the one they expect and let a
 * sibling escape as a crash. [IllegalArgumentException] is the supertype so
 * that a caller treating malformed input as a programming error still works.
 */
class ShotFormatException(message: String) : IllegalArgumentException(message)

/**
 * One row of the shot library index: everything needed to reopen a shot and
 * replay its edits later, plus enough context to draw a grid cell without
 * touching the file system.
 *
 * [recipeJson] is inline rather than in a side file on purpose. The index has
 * to be self-contained: if the index and a recipe directory can disagree (a
 * crash between the two writes, a cleaner deleting the recipe file, a user
 * restoring an older index), a shot survives with its edits silently gone.
 * One document, one atomic write, no cross-file consistency problem. The JSON
 * is opaque here - this class never parses or rewrites it - so the recipe
 * codec stays the only owner of that format and can migrate independently of
 * the index schema.
 *
 * @property id stable, opaque identifier. Deliberately not derived from a
 *   path: paths change when the app is reinstalled or the user moves storage,
 *   and an id that changed would orphan the thumbnail and the edit history.
 * @property originalPath the private master copy under `filesDir/originals`.
 *   Every edit replays from this file, never from the gallery copy, because
 *   the gallery copy may have been transcoded by another app or edited by the
 *   user's gallery.
 * @property photoPath the photo as framed, when it is only a part of [originalPath]; null when the
 *   photo is the whole original.
 * @property editedPath the photo with the user's edit in it, or null when it isn't edited.
 * @property editedGalleryUri the gallery copy of the edited photo.
 * @property galleryUri the `content://` URI of the copy the user owns. It is
 *   recorded so the shot can be shown and shared, and so a re-save can replace
 *   it, but the library never deletes it: see [ShotStore.deleteShot].
 * @property recipeJson the edit as one line of text (`PhotoEdit.toText`), empty when there is none.
 * @property capturedAt epoch milliseconds, the ordering key of the index.
 */
data class ShotEntry(
    val id: String,
    val originalPath: String,
    val galleryUri: String? = null,
    val thumbnailPath: String? = null,
    val recipeJson: String = "",
    val capturedAt: Long = 0L,
    val width: Int = 0,
    val height: Int = 0,
    val cameraId: String? = null,
    val deviceModel: String? = null,
    val photoPath: String? = null,
    val editedPath: String? = null,
    val editedGalleryUri: String? = null,
) {

    /** The picture the user thinks of as this shot. */
    val shownPath: String get() = editedPath ?: framedPath

    /** The photo as framed and before any edit; every edit starts from here. */
    val framedPath: String get() = photoPath ?: originalPath

    /** Every private file this shot owns. */
    val ownedPaths: List<String> get() = listOfNotNull(originalPath, photoPath, editedPath, thumbnailPath)

    /**
     * Hand-written JSON: no `org.json`, which is an Android platform class and
     * is not on the JVM unit-test classpath. The index and its codec must be
     * testable on a plain JVM, so the library carries its own writer.
     *
     * Null optional fields are omitted rather than written as `null`. That
     * keeps the file smaller and, more importantly, makes the on-disk format
     * forward-compatible: a reader from an older build sees a missing key it
     * already defaults, not an explicit null it may not understand.
     */
    fun toJson(): String {
        val out = StringBuilder()
        out.append('{')
        out.append("\"id\":").append(JsonText.quote(id))
        out.append(",\"originalPath\":").append(JsonText.quote(originalPath))
        if (galleryUri != null) {
            out.append(",\"galleryUri\":").append(JsonText.quote(galleryUri))
        }
        if (thumbnailPath != null) {
            out.append(",\"thumbnailPath\":").append(JsonText.quote(thumbnailPath))
        }
        if (photoPath != null) {
            out.append(",\"photoPath\":").append(JsonText.quote(photoPath))
        }
        if (editedPath != null) {
            out.append(",\"editedPath\":").append(JsonText.quote(editedPath))
        }
        if (editedGalleryUri != null) {
            out.append(",\"editedGalleryUri\":").append(JsonText.quote(editedGalleryUri))
        }
        out.append(",\"recipeJson\":").append(JsonText.quote(recipeJson))
        out.append(",\"capturedAt\":").append(capturedAt)
        out.append(",\"width\":").append(width)
        out.append(",\"height\":").append(height)
        if (cameraId != null) {
            out.append(",\"cameraId\":").append(JsonText.quote(cameraId))
        }
        if (deviceModel != null) {
            out.append(",\"deviceModel\":").append(JsonText.quote(deviceModel))
        }
        out.append('}')
        return out.toString()
    }

    companion object {

        /**
         * Parses one row. Unknown fields are ignored (a newer build may have
         * added some) and missing optional fields take their defaults; only
         * [id] and [originalPath] are required, because a row without them
         * cannot be reopened or deleted and is therefore not a shot.
         */
        fun fromJson(text: String): ShotEntry = fromValue(JsonText.parse(text))

        /** Parses a row from an already-parsed JSON value. */
        internal fun fromValue(value: Any?): ShotEntry {
            val root = JsonText.asObject(value, WHAT)
            return ShotEntry(
                id = JsonText.requireString(root, "id", WHAT),
                originalPath = JsonText.requireString(root, "originalPath", WHAT),
                galleryUri = JsonText.optionalString(root, "galleryUri", WHAT),
                thumbnailPath = JsonText.optionalString(root, "thumbnailPath", WHAT),
                recipeJson = JsonText.optionalString(root, "recipeJson", WHAT) ?: "",
                capturedAt = JsonText.optionalLong(root, "capturedAt", WHAT, 0L),
                width = JsonText.optionalInt(root, "width", WHAT, 0),
                height = JsonText.optionalInt(root, "height", WHAT, 0),
                cameraId = JsonText.optionalString(root, "cameraId", WHAT),
                deviceModel = JsonText.optionalString(root, "deviceModel", WHAT),
                photoPath = JsonText.optionalString(root, "photoPath", WHAT),
                editedPath = JsonText.optionalString(root, "editedPath", WHAT),
                editedGalleryUri = JsonText.optionalString(root, "editedGalleryUri", WHAT),
            )
        }

        private const val WHAT = "shot entry"
    }
}
