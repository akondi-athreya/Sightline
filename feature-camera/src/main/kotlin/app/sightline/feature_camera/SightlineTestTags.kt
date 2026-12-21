package app.sightline.feature_camera

/**
 * The test tags the viewfinder exposes to instrumentation tests.
 *
 * ## Why these exist
 *
 * Before this file, the only way an instrumented test could name a control on the viewfinder was by
 * its English content description ("Take photo") or by guessing at a layout position. Both are
 * wrong for the thing the emulator job has to prove: the shutter's description is a product string
 * that a localisation or a copy review can change, and a position is not a name. A tag is stable,
 * has no user-visible meaning, and cannot be changed by accident without this file being edited -
 * which is also where the test that depends on it is written down.
 *
 * ## Why they are public, and why they are here
 *
 * Public because the tests that use them live in `:app` (`app/src/androidTest`), and `internal`
 * members of this module are not visible from another module's test compilation. They are declared
 * in `:feature-camera` rather than in `:app` because that is where the composables are: a tag
 * object in the app module could drift from the screens it names, and the whole point of a tag is
 * that it is attached at the call site that draws the control.
 *
 * ## Why `testTag` and not a semantic role
 *
 * `testTag` is invisible to accessibility services, to TalkBack and to any user. It is compiled
 * into the release build (there is no build-type switch for a Modifier) and costs one string per
 * node, which is why the set below is deliberately small: only the nodes a test has to name, not
 * every control on the screen.
 */
object SightlineTestTags {

    /**
     * The root of the viewfinder screen.
     *
     * WHY a test needs it: "the app did not navigate away" is only provable by asserting that this
     * node is still on screen after a capture. That is the shipped bug this tag exists to catch - a
     * successful capture used to switch the shell to the editor, which unmounted the viewfinder and
     * released the camera, so the user could not take a second photo.
     */
    const val VIEWFINDER: String = "sightline.viewfinder"

    /**
     * The photo frame: the box that hosts the `PreviewView` and the guidance overlay.
     *
     * WHY a test needs it: it is the surface the camera actually binds to. A test that finds this
     * node and still cannot get a frame is looking at a camera problem, not a layout problem, and
     * that distinction is the difference between a five-minute fix and a day of guessing.
     */
    const val PREVIEW: String = "sightline.viewfinder.preview"

    /**
     * The shutter.
     *
     * WHY a test needs it: pressing it is the only way to exercise the bind, the writer and the
     * permission path together. It is also how a test learns that the camera is ready: the shutter
     * is drawn disabled until the session reports `Bound`, so "the shutter is enabled" is a
     * stronger statement than "the screen was drawn".
     */
    const val SHUTTER: String = "sightline.viewfinder.shutter"

    /**
     * The library thumb, drawn only once there is a photo to open.
     *
     * WHY a test needs it: it appears if and only if a capture returned `CaptureResult.Success`, so
     * its presence is the end-to-end proof that the JPEG was written and the shell was told about
     * it. Asserting on a "Saved" snackbar would be weaker - the snackbar text is a product string
     * and it also appears when publishing failed.
     */
    const val THUMBNAIL: String = "sightline.viewfinder.thumbnail"

    /**
     * Whichever full-screen explanation panel is currently covering the viewfinder: "starting",
     * "permission needed", or "the camera would not open".
     *
     * WHY a test needs it: when the shutter never becomes enabled, the difference between "still
     * binding" and "the bind failed" is exactly what a CI log has to say, and the panel's copy is
     * the only place that distinction is written down on screen.
     */
    const val STATUS_PANEL: String = "sightline.viewfinder.status"
}
