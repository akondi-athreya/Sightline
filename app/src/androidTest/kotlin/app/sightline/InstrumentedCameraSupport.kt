package app.sightline

import android.Manifest
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.test.platform.app.InstrumentationRegistry
import app.sightline.feature_camera.SightlineTestTags

/**
 * Grants the camera permission before a test that needs a live camera.
 *
 * ## Why this is not just an `adb` line in the workflow
 *
 * The workflow grants CAMERA with `adb shell pm grant` before the run, and that is the documented,
 * inspectable way to do it. This function exists as well because the two paths fail differently:
 * `pm grant` is applied to the installed package, and `connectedDebugAndroidTest` reinstalls the
 * APK before it runs the tests. A reinstall normally keeps runtime grants (it is an update, not an
 * uninstall), but "normally" is exactly the kind of assumption that turns into an emulator job that
 * fails for a reason nobody can see in the log - the app would show its "Camera access needed"
 * panel and every camera assertion would fail with "the shutter was never enabled".
 *
 * `UiAutomation.grantRuntimePermission` runs inside the instrumentation process, immediately before
 * the test, and is idempotent: granting an already-granted permission is a no-op rather than an
 * error. So the grant is either already there (the `adb` step worked) or it is made here.
 *
 * Deliberately not wrapped in a try/catch: if the platform refuses to grant, the test must fail
 * with the platform's own message. A swallowed grant would turn every camera test into a timeout
 * on a shutter that never enables, which reads like a camera bug and is not one.
 */
internal fun grantCameraPermission() {
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    instrumentation.uiAutomation.grantRuntimePermission(
        instrumentation.targetContext.packageName,
        Manifest.permission.CAMERA,
    )
}

/**
 * Waits for [condition], and when it never comes true says what the screen was showing.
 *
 * ## Why this wraps `waitUntil` at all
 *
 * `waitUntil` already names the wait: the `conditionDescription` reaches the thrown
 * `ComposeTimeoutException` through `buildWaitUntilTimeoutMessage`, so a timeout is never anonymous.
 * What it cannot say is *why*. "The shutter never became enabled" has three completely different
 * causes - the bind is still in flight, the permission is missing, or the bind failed - and the
 * screen writes which one it is into the status panel, under [SightlineTestTags.STATUS_PANEL], and
 * nowhere else. A CI log that stops at "condition still not satisfied" makes the reader guess
 * between those three, which is a day per guess for someone with no device.
 *
 * So the timeout is rethrown as an [AssertionError] carrying the same sentence plus the panel's
 * own copy. The original exception is kept as the cause, so the Compose stack trace is not lost.
 *
 * ## Why `ComposeTimeoutException` and not `Exception`
 *
 * It extends `Throwable` directly, not `Exception`, so a `catch (error: Exception)` would miss it
 * and the panel text would never be attached. This is the one place in these tests where the
 * exception type has to be named exactly.
 */
internal fun ComposeTestRule.awaitCondition(
    waitName: String,
    timeoutMs: Long,
    condition: () -> Boolean,
) {
    try {
        waitUntil(
            conditionDescription = waitName,
            timeoutMillis = timeoutMs,
            condition = condition,
        )
    } catch (timeout: ComposeTimeoutException) {
        throw AssertionError(
            waitName + " did not happen within " + timeoutMs + " ms. " + describeStatusPanel(),
            timeout,
        )
    }
}

/**
 * The copy on whichever full-screen panel is covering the viewfinder, as one line.
 *
 * Best-effort on purpose: this runs on the failure path, where the UI may be the very thing that is
 * broken (a busy main thread, no composition at all). Reading it must never replace the failure it
 * is describing, so any throwable from the read is turned into a sentence and returned, never
 * rethrown.
 *
 * @return a sentence naming the panel's text, or why it could not be read. Never empty.
 */
private fun ComposeTestRule.describeStatusPanel(): String {
    val nodes = try {
        onAllNodesWithTag(SightlineTestTags.STATUS_PANEL)
            .fetchSemanticsNodes(atLeastOneRootRequired = false)
    } catch (error: Exception) {
        return "The status panel could not be read (" + error.javaClass.simpleName + "), so the " +
            "screen state is unknown; see the logcat artifact for the trace under SightlineUI."
    }
    if (nodes.isEmpty()) {
        return "No status panel was on screen, so the viewfinder itself was drawn."
    }
    val config = nodes.first().config
    // Text first: the panel is written as text. ContentDescription second, because a future panel
    // may be announced rather than drawn. Both are lists of strings in this Compose version.
    val words = when {
        config.contains(SemanticsProperties.Text) ->
            config[SemanticsProperties.Text].joinToString(" ") { annotated -> annotated.text }
        config.contains(SemanticsProperties.ContentDescription) ->
            config[SemanticsProperties.ContentDescription].joinToString(" ")
        else -> ""
    }
    if (words.isBlank()) {
        return "A status panel was on screen but carried no readable text."
    }
    return "The status panel said: " + words
}
