package app.sightline

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.sightline.feature_camera.SightlineTestTags
import org.junit.BeforeClass
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The shutter, on a device, end to end.
 *
 * ## Where this test runs, and why it is not in the emulator job
 *
 * This suite is **not** part of `.github/workflows/android.yml`. It runs on hardware:
 *
 * ```
 * ./gradlew :app:connectedDebugAndroidTest \
 *   -Pandroid.testInstrumentationRunnerArguments.class=app.sightline.CaptureFlowTest
 * ```
 *
 * That is a deliberate narrowing, not a disablement. What it asserts - a shutter that becomes
 * enabled only once the session reports `Bound`, a capture that produces a success URI, and a
 * screen that does not navigate away afterwards - is camera behaviour, and this project's own rule
 * (docs/BUILD_PLAN.md: "Emulator results are treated as invalid for camera behaviour") says a
 * software-rendered AVD cannot settle it. The app's own self-test agrees: it lists `capture_writes`
 * and `gallery_publish` as checks an emulator is allowed to be inconclusive about, and this test
 * gates the build on exactly those two facts. Gating a build on a fact the project has already
 * declared unprovable there is how a job ends up red forever and then ignored; the emulator job now
 * runs the launch and the self-test, which is what it can honestly prove, and this test is the
 * device gate. The file stays compiled by `:app:assembleDebugAndroidTest`, so it cannot rot.
 *
 * ## Why this test exists
 *
 * Three separate defects in this app's history share one shape: the shutter fired and nothing
 * usable came out.
 *
 *  1. **The CameraX bind.** The viewfinder reported `Bound` while the camera was not actually
 *     delivering, or the bind silently failed and the shutter was drawn enabled over a dead
 *     session. Anything wrong in `CameraSession.start()` shows up here as a shutter that never
 *     becomes enabled.
 *  2. **The writer.** "The shutter fires, the toast appears, no photo in the gallery" (the vivo
 *     report). The JPEG was written to a path the publisher never reached, or the publish failed and
 *     the confirmation lied. The thumb only appears when `CaptureResult.Success` came back with a
 *     URI, so a capture that wrote nothing cannot pass this test.
 *  3. **The permission path.** A capture through a use case bound before the grant, or a request
 *     recorded as answered when no dialog was ever shown. The grant is forced before the test and
 *     the shutter is only pressable once the session is bound, which is gated on
 *     `permission.isGranted`.
 *
 * ## Why the thumb, and not the snackbar
 *
 * The confirmation text is a product string that says different things depending on whether the
 * gallery publish worked, and asserting on it would make a copy change break the build. The
 * thumbnail is drawn if and only if a capture returned a success URI - it is a structural fact, not
 * a message.
 *
 * Note what the thumb does *not* require: `CaptureResult.Success` carries the private master in app
 * storage and reports a failed gallery publish as a field rather than as a failure, so a device
 * whose `MediaStore` refuses the row still shows a thumb. This test therefore gates the JPEG write,
 * not the gallery row; the gallery row is `SelfTestIds.GALLERY_PUBLISH`'s business.
 *
 * ## The navigation bug this also catches
 *
 * A successful capture used to navigate to the editor. That unmounted the viewfinder and released
 * the camera, so the second shot was impossible. The last assertion here is that the viewfinder is
 * still displayed after the capture, which is the only place that regression is visible
 * end to end: the JVM test (`ShellNavigationRobolectricTest`) pins the decision function, this one pins
 * the fact that the shell actually uses it.
 *
 * ## What it does not prove
 *
 * That the photo contains a picture. A camera that returns a decodable JPEG of a grey frame passes
 * every assertion here, because no test in this file looks at the pixels. The self-test's
 * `detector_finds_subject` check is the one that would notice, and it is informational for exactly
 * that reason.
 */
@RunWith(AndroidJUnit4::class)
class CaptureFlowTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    /**
     * Press the shutter once and require a photo, then require the user is still on the camera.
     */
    @Test
    fun pressingTheShutterWritesAPhotoAndLeavesTheUserOnTheViewfinder() {
        composeRule.awaitCondition(
            waitName = "the shutter to exist and be enabled, which happens only once the camera " +
                "session has bound",
            timeoutMs = CameraBindTimeoutMs,
        ) {
            shutterIsEnabled()
        }

        composeRule.onNodeWithTag(SightlineTestTags.SHUTTER).performClick()

        composeRule.awaitCondition(
            waitName = "the library thumb to appear, which happens only after a capture returned " +
                "a success URI",
            timeoutMs = CaptureTimeoutMs,
        ) {
            composeRule.onAllNodesWithTag(SightlineTestTags.THUMBNAIL)
                .fetchSemanticsNodes()
                .isNotEmpty()
        }

        composeRule.onNodeWithTag(SightlineTestTags.THUMBNAIL).assertIsDisplayed()

        // The single-flight guard has to have been released, or the second shot of a burst would be
        // dropped silently - the same class of bug as a shutter that fires and writes nothing.
        composeRule.awaitCondition(
            waitName = "the shutter to be enabled again after the capture completed",
            timeoutMs = CaptureTimeoutMs,
        ) {
            shutterIsEnabled()
        }

        // The shipped regression: a capture used to navigate to the editor, unmounting the camera.
        composeRule.onNodeWithTag(SightlineTestTags.VIEWFINDER).assertIsDisplayed()
    }

    /**
     * Whether the shutter is currently pressable.
     *
     * Read from the semantics tree rather than by calling `assertIsEnabled()` inside a
     * `waitUntil`, because an assertion throws and a `waitUntil` condition has to be a predicate
     * that can be asked the same question many times. `Shutter` publishes `Disabled` only while it
     * is not enabled, so its absence is the positive fact.
     */
    private fun shutterIsEnabled(): Boolean {
        val nodes = composeRule.onAllNodesWithTag(SightlineTestTags.SHUTTER).fetchSemanticsNodes()
        if (nodes.isEmpty()) return false
        // contains() rather than a nullable lookup: this Compose version's SemanticsConfiguration
        // has no getOrNull, and presence of the Disabled key is exactly the fact being tested.
        return !nodes.first().config.contains(SemanticsProperties.Disabled)
    }

    /**
     * Not `private`: JUnit finds `@BeforeClass` through a public static method. Granting here
     * rather than in `@Before` puts the grant before the `ActivityScenarioRule` launches
     * `MainActivity`, so the app's single automatic permission ask never opens a dialog over the
     * viewfinder. See `InstrumentedCameraSupport.grantCameraPermission`.
     */
    companion object {

        @BeforeClass
        @JvmStatic
        fun grantTheCameraPermissionBeforeTheActivityIsLaunched() {
            grantCameraPermission()
        }

        /**
         * The camera bind, plus the AVD's first-frame warm-up. The self-test allows 25 s for the
         * same bind on a cold device; this is deliberately no shorter, because a test that fails
         * because the device was slow teaches the team to ignore the job.
         */
        private const val CameraBindTimeoutMs = 30_000L

        /**
         * A JPEG write, its read-back for dimensions, and the `MediaStore` publish attempt. The
         * self-test gives `capture_writes` 30 s for the same work on the same device, so a 20 s
         * budget here was stricter than the app's own suite and would have failed a slow phone for
         * being slow. 45 s is that budget plus half again.
         */
        private const val CaptureTimeoutMs = 45_000L
    }
}
