package app.sightline.camera.session

/**
 * The runtime-permission rule for the legacy gallery publish, expressed as a pure decision so it
 * can be compiled and asserted on a plain JVM.
 *
 * ## Why this type exists at all
 *
 * `minSdk` is 28, so Android 9 is a supported OS version, and API 28 is the *only* level where the
 * pre-Q publish branch runs: `IS_PENDING` and `RELATIVE_PATH` were both added in API 29, so on API
 * 28 there is no permission-free way to put a photo into the shared gallery. Both legacy attempts
 * in [MediaStoreWriter] (the `DATA`-column insert and the direct `Pictures/Sightline` write) need
 * `WRITE_EXTERNAL_STORAGE`, which is a dangerous permission: declaring it in the manifest grants
 * nothing, and the platform throws `SecurityException` on the write without it.
 *
 * The manifest, the writer's KDoc and the audit all describe a runtime request. Before this file
 * the request did not exist anywhere in the tree: `PublishPolicy.needsLegacyWritePermission` computed
 * the rule and was called only from a test, so on every Android 9 phone each save fell back to
 * "Saved to app only" and the user's photo never reached their gallery. A rule that nothing consults
 * is not a rule, so the rule now lives here as a value the capture path has to consume.
 *
 * ## Why the decision is a value rather than a boolean
 *
 * "Do I need this permission" has four answers on the capture path, and they lead to four different
 * actions: skip the whole question (modern API level), publish immediately (already granted), show
 * the system prompt (needed and not granted), and stop with a message the user can act on (asked
 * and refused). Collapsing those into a boolean is what produced the original defect - a refused
 * grant became "publish failed", which tells the user nothing they can do.
 *
 * ## Why every entry point accepts a nullable API level and a nullable grant
 *
 * The two inputs come from different places at different times (`Build.VERSION.SDK_INT` and a
 * `checkSelfPermission` call, or a persisted flag in a test), and neither can be trusted to be
 * present in every caller. A crash in the shutter path because a permission probe returned an
 * unexpected value would be a worse outcome than the defect being fixed, so an unknown input is a
 * decision, not an exception:
 *
 *  - **Unknown API level** is treated as *not* the legacy branch. The legacy branch is only ever
 *    entered when the writer was constructed with a concrete level at or below
 *    [LAST_LEGACY_API_LEVEL]; there is no device on which "unknown" means "Android 9", and
 *    requesting a permission that does not exist on the running platform would show the user a
 *    prompt for a capability the app does not need.
 *  - **Unknown grant on a legacy level** is treated as *not granted*, i.e. ask. Requesting an
 *    already-granted permission is a no-op on Android (the callback fires immediately with
 *    `GRANTED` and no dialog is shown), whereas assuming a grant that is not there ends in a
 *    `SecurityException` and a lost gallery copy. Asking is the recoverable mistake.
 */
object LegacyWritePermission {

    /**
     * The lowest API level the app runs on, i.e. `minSdk`.
     *
     * Named rather than inlined because it is the *reason* the window below is one level wide. If
     * `minSdk` ever drops, this constant must drop with it or the permission will silently not be
     * requested on the newly supported levels.
     */
    const val FIRST_SUPPORTED_API_LEVEL: Int = 28

    /**
     * The last API level whose gallery publish goes through the legacy `DATA` column.
     *
     * `MediaStore.Images.Media.IS_PENDING` and `RELATIVE_PATH` are both API 29, so this is exactly
     * one below them. It is the same boundary as [MediaStoreNaming.isPendingSupported] and
     * deliberately stated independently: that one is a protocol rule, this one is a permission
     * rule, and they must agree.
     */
    const val LAST_LEGACY_API_LEVEL: Int = 28

    /** What the capture path should do next about `WRITE_EXTERNAL_STORAGE`. */
    enum class Decision {

        /**
         * This API level never needs the permission. The modern publish path writes only rows it
         * owns through `MediaStore`, which needs no storage permission at all.
         */
        NOT_NEEDED,

        /** The permission is needed and already held: publish now. */
        PROCEED,

        /** The permission is needed and not held: show the system prompt, then ask again. */
        REQUEST,

        /**
         * The prompt was shown and the grant did not arrive. Never returned by [decide]: it is the
         * outcome of [afterRequest], because "refused" only exists after somebody asked.
         */
        REFUSED,
    }

    /**
     * True when [apiLevel] is inside the window where the legacy publish runs, i.e. where the
     * permission is required.
     *
     * The window is a single API level *because* `minSdk` is 28. A level below
     * [FIRST_SUPPORTED_API_LEVEL] cannot run this app at all, so returning `true` there would make
     * the capture path ask for a permission on a device that cannot exist and then report a
     * refusal the user could do nothing about.
     */
    fun requiresGrant(apiLevel: Int?): Boolean =
        apiLevel != null && apiLevel in FIRST_SUPPORTED_API_LEVEL..LAST_LEGACY_API_LEVEL

    /**
     * The decision before any prompt has been shown.
     *
     * @param apiLevel `Build.VERSION.SDK_INT`, or null when unknown.
     * @param granted whether `WRITE_EXTERNAL_STORAGE` is currently held, or null when the probe has
     *   not run or could not answer. Only consulted when [requiresGrant] is true, so a caller that
     *   cannot cheaply check on API 29+ can pass null there and get [Decision.NOT_NEEDED].
     */
    fun decide(apiLevel: Int?, granted: Boolean?): Decision {
        if (!requiresGrant(apiLevel)) return Decision.NOT_NEEDED
        return if (granted == true) Decision.PROCEED else Decision.REQUEST
    }

    /**
     * The decision after the prompt returned.
     *
     * A null [granted] here means the request finished without telling us the grant state - the
     * prompt was dismissed with the dialog still open, the Activity went away, or the request timed
     * out. That is treated as a refusal, not as a grant: publishing on an assumption would throw
     * `SecurityException` inside the write and lose the gallery copy, whereas reporting the refusal
     * keeps the private master and tells the user what to do.
     */
    fun afterRequest(apiLevel: Int?, granted: Boolean?): Decision {
        if (!requiresGrant(apiLevel)) return Decision.NOT_NEEDED
        return if (granted == true) Decision.PROCEED else Decision.REFUSED
    }

    /**
     * The one line the user is shown when the grant did not arrive.
     *
     * Deliberately not "publish failed": the publish never ran, the photo is safe in app storage,
     * and the user's next action is a settings change. The wording names the capability
     * ("storage access") rather than the Android permission constant, which means nothing outside
     * a developer's head.
     */
    fun refusalMessage(): String =
        "Saved to app only - allow storage access so Sightline can add photos to your gallery"

    /** Why the prompt is being shown, for the log line that precedes it. */
    fun requestRationale(): String =
        "This device is Android 9 (API 28), where the gallery copy has to be written into " +
            "Pictures/Sightline directly and needs WRITE_EXTERNAL_STORAGE. Asking for it now, " +
            "before the first publish, so the photo can reach the gallery instead of falling back " +
            "to app-only storage."

    /**
     * The technical reason a publish was skipped, for the log and for the
     * [MediaStoreWriteException] carried on the result. Separate from [refusalMessage] because one
     * is read by a user and this one is read by whoever debugs the next report.
     */
    fun refusalDetail(apiLevel: Int?): String {
        val level = if (apiLevel == null) "an unknown API level" else "API $apiLevel"
        return "WRITE_EXTERNAL_STORAGE is not granted and $level has no permission-free way to " +
            "add a photo to the shared gallery, so the publish was not attempted. The private " +
            "master is unaffected."
    }

    /**
     * Why the gallery copy is skipped when no requester is wired, for the log.
     *
     * A capture path with no way to show the prompt must still say so out loud: the alternative is
     * the defect this change fixes, where the app quietly decides the gallery is not available.
     */
    fun noRequesterDetail(): String =
        "No permission requester is attached to the capture path, so the storage prompt cannot be " +
            "shown. The photo is saved to app storage only. Attach a LegacyWritePermissionRequester " +
            "(the default one needs an Activity) to fix this."
}

/**
 * Shows the `WRITE_EXTERNAL_STORAGE` prompt and reports what the user chose.
 *
 * The capture path takes this as a parameter rather than reaching for an Activity itself, for two
 * reasons: `CaptureController` must stay constructible with a plain `Context` in tests and in
 * previews, and on API 29+ the whole permission question is skipped, so a capture on a modern
 * device never touches this interface.
 *
 * Implementations must be safe to call from the capture coroutine (i.e. off the main thread is
 * fine) and must return false rather than throw when no UI is available: a shutter press must not
 * fail because a prompt could not be shown.
 */
fun interface LegacyWritePermissionRequester {

    /** @return true when the user granted `WRITE_EXTERNAL_STORAGE`. */
    suspend fun request(): Boolean
}
