package app.sightline

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.lifecycle.Lifecycle
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.sightline.feature_camera.SightlineTestTags
import org.junit.Assert.assertEquals
import org.junit.BeforeClass
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The app starts on a real Android device.
 *
 * ## Why this test exists
 *
 * Nothing in this repository had ever launched the app. CI assembled an APK and ran ~924 JVM unit
 * tests, none of which touch `Activity.onCreate`, a `ComponentActivity`, a `ComposeView`, a
 * `PreviewView` or the `ProcessCameraProvider` - so a crash in any of those was first seen by the
 * one person who installs the app: the non-technical user who owns the only phone. A
 * `NullPointerException` in a `remember` block, a missing `androidx.activity` entry in the manifest,
 * a `PreviewView` that cannot inflate on this image, a theme that does not resolve: all of those
 * are "the app does not open" and all of them were invisible to CI.
 *
 * This test is the cheapest possible thing that closes that hole. It launches the real activity
 * through the real manifest entry point, which is the same path the launcher icon takes.
 *
 * ## Why the camera permission is granted before the activity is launched
 *
 * Without the grant the app does what it is supposed to do - it asks, once, through the system
 * permission dialog - and that dialog is a second activity on top of this one, which takes
 * `MainActivity` out of RESUMED and makes the first assertion below fail for a reason that has
 * nothing to do with the app. Granting in `@BeforeClass` rather than in `@Before` matters: JUnit
 * runs `@BeforeClass` before the `ActivityScenarioRule` launches the activity, so
 * `PermissionRequestPolicy.shouldAutoRequest` already sees a granted permission and no dialog is
 * ever shown. In `@Before` the activity would already be up and the dialog would already be
 * appearing.
 *
 * ## What a green result proves, and what it does not
 *
 * Proves: the process starts, `MainActivity.onCreate` completes, the activity reaches RESUMED, the
 * Compose content is composed, and the viewfinder's root and its preview frame are in the semantics
 * tree. A crash anywhere up to the first frame fails the test, because `ActivityScenario` reports
 * the throwable from `onCreate` instead of hanging.
 *
 * Does not prove: that the camera bound (that is `SelfTestInstrumentedTest`'s `camera_bind` row and,
 * on hardware, [CaptureFlowTest]), that anything was drawn (the emulator renders in software and
 * the test never looks at pixels), or that the app survives a rotation, a process death or a
 * low-memory kill.
 */
@RunWith(AndroidJUnit4::class)
class LaunchTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    /**
     * The launch itself.
     *
     * The rule launches `MainActivity` before this body runs, so reaching it at all already means
     * `onCreate` did not throw. The assertions below make that explicit rather than implied, so a
     * future refactor that moves work out of `onCreate` (and into a coroutine that throws later)
     * still fails here instead of passing by luck.
     */
    @Test
    fun theAppStartsReachesResumedAndShowsTheViewfinder() {
        assertEquals(
            "MainActivity did not reach RESUMED: the app started but something in onCreate or the " +
                "first composition left it in a different state",
            Lifecycle.State.RESUMED,
            composeRule.activityRule.scenario.state,
        )

        composeRule.awaitCondition(
            waitName = "the viewfinder root to be composed",
            timeoutMs = LaunchTimeoutMs,
        ) {
            composeRule.onAllNodesWithTag(SightlineTestTags.VIEWFINDER)
                .fetchSemanticsNodes()
                .isNotEmpty()
        }

        composeRule.onNodeWithTag(SightlineTestTags.VIEWFINDER).assertIsDisplayed()

        // The frame that hosts the PreviewView. If this node is missing the screen composed a shell
        // with no camera surface, which is the "black screen with dimmed chrome" failure a user
        // cannot tell apart from a crash.
        composeRule.onNodeWithTag(SightlineTestTags.PREVIEW).assertIsDisplayed()
    }

    /**
     * Not `private`: JUnit finds `@BeforeClass` through a public static method, and a private
     * companion object would make the `@JvmStatic` bridge private, so the grant would silently
     * never run and the permission dialog would be back. The members stay private; only the entry
     * point is public. Same arrangement as `SelfTestInstrumentedTest`.
     */
    companion object {

        @BeforeClass
        @JvmStatic
        fun grantTheCameraPermissionBeforeTheActivityIsLaunched() {
            grantCameraPermission()
        }

        /**
         * Generous on purpose, and more generous than it was. The first composition on a cold,
         * software-rendered emulator has to inflate the theme, create a `PreviewView`, construct a
         * `CoachViewModel` and get through CameraX's first bind attempt; ten seconds was a number
         * chosen on a workstation and it is the wrong number on a SwiftShader AVD. Thirty seconds
         * is still short enough that a hang is reported as a failure rather than as a job timeout,
         * and the wait names itself and the status panel when it gives up.
         */
        private const val LaunchTimeoutMs = 30_000L
    }
}
