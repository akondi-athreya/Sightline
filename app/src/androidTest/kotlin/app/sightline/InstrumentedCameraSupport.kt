package app.sightline

import android.Manifest
import androidx.test.platform.app.InstrumentationRegistry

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
