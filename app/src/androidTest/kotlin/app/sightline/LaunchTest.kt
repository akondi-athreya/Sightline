package app.sightline

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.lifecycle.Lifecycle
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.sightline.feature_camera.SightlineTestTags
import org.junit.Assert.assertEquals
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
 * ## What a green result proves, and what it does not
 *
 * Proves: the process starts, `MainActivity.onCreate` completes, the activity reaches RESUMED, the
 * Compose content is composed, and the viewfinder's root and its preview frame are in the semantics
 * tree. A crash anywhere up to the first frame fails the test, because `ActivityScenario` reports
 * the throwable from `onCreate` instead of hanging.
 *
 * Does not prove: that the camera bound (that is [CaptureFlowTest], which waits for the shutter to
 * enable), that anything was drawn (the emulator renders in software and the test never looks at
 * pixels), or that the app survives a rotation, a process death or a low-memory kill.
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

        composeRule.waitUntil(
            conditionDescription = "the viewfinder root to be composed",
            timeoutMillis = LaunchTimeoutMs,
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

    private companion object {
        /**
         * Generous on purpose. The first composition on a cold emulator has to inflate the theme,
         * create a PreviewView and construct a CoachViewModel; ten seconds is far beyond anything
         * healthy and still short enough that a hang is reported as a failure rather than a timeout
         * of the whole job.
         */
        const val LaunchTimeoutMs = 10_000L
    }
}
