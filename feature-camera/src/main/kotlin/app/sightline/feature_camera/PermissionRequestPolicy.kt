package app.sightline.feature_camera

/**
 * What the camera-permission UI should be saying, derived from three facts.
 *
 * Why an enum and not a pair of booleans: the panel's two shapes (ask again, or send the user to
 * Settings) are exclusive, and "not yet asked" is a third state that must never be described as a
 * refusal. Naming the three states makes the mapping below total and reviewable.
 */
internal enum class CameraPermissionStatus {
    /** The camera may be opened. */
    Granted,

    /**
     * Nothing has been asked yet, so nothing has been refused.
     *
     * This is the state that is easy to get wrong: the system reports
     * `shouldShowRequestPermissionRationale == false` both before the first ask and after a
     * permanent refusal, so the rationale flag alone cannot tell them apart.
     */
    NotYetAsked,

    /** The user refused and the system will still show the dialog. Offer "Try again". */
    DeniedRefusable,

    /** The user refused and the system will no longer show the dialog. Offer "Open settings". */
    DeniedPermanent,
}

/**
 * The decisions the camera-permission flow makes, as pure functions.
 *
 * Why this is separated from [CameraPermissionState]: the state holder needs an Activity, a
 * Context and a launcher, so every branch of its logic used to be reachable only by running the app
 * on a device. These two decisions are the ones that were wrong in the field - a dialog that
 * re-fired on every screen entry, and a "Try again" button for a dialog that never appeared - and
 * both are pure functions of flags, so they live here where a unit test can pin them down.
 */
internal object PermissionRequestPolicy {

    /**
     * Maps the observable facts onto the UI state.
     *
     * @param isGranted whether the permission is currently granted.
     * @param hasRequestedOnce whether the system dialog has ever been shown for this app.
     * @param shouldShowRationale the system's answer to `shouldShowRequestPermissionRationale`,
     *   or `true` when there is no Activity to ask (the permissive default: offering "Try again"
     *   is recoverable, sending the user to Settings for a dialog that still exists is not).
     */
    fun status(
        isGranted: Boolean,
        hasRequestedOnce: Boolean,
        shouldShowRationale: Boolean,
    ): CameraPermissionStatus = when {
        isGranted -> CameraPermissionStatus.Granted
        !hasRequestedOnce -> CameraPermissionStatus.NotYetAsked
        shouldShowRationale -> CameraPermissionStatus.DeniedRefusable
        else -> CameraPermissionStatus.DeniedPermanent
    }

    /**
     * Whether entering the camera screen may open the system dialog without the user asking.
     *
     * Why [isLauncherReady] is part of the question and not checked separately by the caller: a
     * request made before the launcher is registered is swallowed by the platform. Recording "we
     * asked" on that path left the app convinced the user had refused a dialog that never appeared,
     * which is what put "Try again" in front of a first-time user.
     *
     * @param isGranted whether the permission is already granted.
     * @param hasRequestedOnce whether the dialog has ever been shown; `true` suppresses the
     *   automatic ask for the rest of the app's life, which is what stops a refusal bouncing
     *   straight back into a second dialog.
     * @param isLauncherReady whether a request can actually be shown right now.
     */
    fun shouldAutoRequest(
        isGranted: Boolean,
        hasRequestedOnce: Boolean,
        isLauncherReady: Boolean,
    ): Boolean = !isGranted && !hasRequestedOnce && isLauncherReady
}
