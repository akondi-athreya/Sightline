package app.sightline.feature_camera

import android.Manifest
import android.app.Activity
import android.app.Application
import android.content.Context
import androidx.compose.runtime.mutableStateOf
import androidx.core.app.ActivityCompat
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * The camera-permission state machine, on the JVM.
 *
 * ## Why this exists
 *
 * `PermissionRequestPolicyTest` already proves the two pure decisions. This file proves the
 * *holder*: the object that asks the platform what the grant currently is, remembers whether the
 * system dialog was ever shown, and decides what the viewfinder should draw. That object needs a
 * `Context`, an `Activity` and a `PackageManager` - the three things Robolectric supplies - and it
 * is where the two field bugs actually lived:
 *
 *  1. **A dialog that re-fired on every entry to the camera screen.** `requestPermission()` recorded
 *     "we have asked" *before* launching, so a request made before the launcher was registered was
 *     recorded as an ask that never happened. The user then saw "Try again" for a prompt they had
 *     never been shown, and the automatic ask was suppressed forever.
 *  2. **A "Try again" button for a dialog that no longer existed.** Without an Activity the platform
 *     cannot answer `shouldShowRequestPermissionRationale`, and treating that "no" as a permanent
 *     refusal sent a first-time user to Settings for a dialog that was still available.
 *
 * ## Why Robolectric and not a device
 *
 * Both bugs are about state, not about a camera: they need a `Context` and a package manager, and
 * nothing else. Robolectric makes them reproducible in milliseconds and - unlike the emulator job -
 * they run in the fast job on every push.
 *
 * The SDK is pinned rather than inherited from `targetSdk` so the tests keep meaning the same thing
 * when the app's `targetSdk` moves: `grantPermissions` and the rationale flags are answered per API
 * level, and a test that silently changes platform underneath itself is a test nobody can read.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CameraPermissionRobolectricTest {

    /**
     * Typed as [Application], not [Context]: `Shadows.shadowOf` has no overload for a plain
     * `Context`, and the grant/deny helpers below need the shadow of the application's context
     * wrapper. The narrower type is what makes the shadow lookup compile against the API that
     * actually exists.
     */
    private val application: Application = ApplicationProvider.getApplicationContext()

    /**
     * A granted permission is reported as granted, and nothing else is claimed about it.
     *
     * WHAT WOULD HAVE CAUGHT: a viewfinder that shows the "Camera access needed" panel to a user who
     * has already granted the permission - the panel is drawn from `isGranted`, so a stale read of
     * the grant hides the camera behind an explanation of a problem that does not exist.
     */
    @Test
    fun aGrantedPermissionIsReportedAsGranted() {
        grantCamera()

        val state = permissionState(activity = null, requestedOnce = false)
        state.refresh()

        assertTrue("a granted CAMERA permission was not reported as granted", state.isGranted)
        assertFalse("a granted permission was also reported as refused once", state.isDeniedOnce)
        assertFalse(
            "a granted permission was also reported as permanently refused",
            state.isPermanentlyDenied,
        )
    }

    /**
     * The launcher-not-ready bug.
     *
     * WHAT WOULD HAVE CAUGHT: the "dialog that re-fired" report. A request made before the launcher
     * is registered is swallowed by the platform; recording it as an ask made the app believe the
     * user had refused a dialog they never saw, and the panel then offered "Try again" instead of
     * asking.
     */
    @Test
    fun aRequestBeforeTheLauncherIsReadyIsNotRecordedAsAnAsk() {
        denyCamera()
        val state = permissionState(activity = null, requestedOnce = false)

        // No launcher has been registered yet: `launchRequest` is still null.
        assertFalse("the launcher is unexpectedly ready before registration", state.isLauncherReady)

        state.requestPermission()

        assertFalse(
            "a request that could not show a dialog was recorded as an ask, which is what put " +
                "'Try again' in front of a first-time user",
            state.hasRequestedOnce,
        )
        assertFalse(
            "the app decided the user had refused a dialog it never showed",
            state.isDeniedOnce,
        )
    }

    /**
     * Once a launcher is registered, one request launches exactly one dialog and is recorded.
     *
     * WHAT WOULD HAVE CAUGHT: the mirror image of the bug above - a fix that stopped recording the
     * ask entirely, which would make the automatic request fire again on every entry to the screen.
     */
    @Test
    fun aRequestWithALauncherRegisteredLaunchesOnceAndRecordsTheAsk() {
        denyCamera()
        val state = permissionState(activity = null, requestedOnce = false)
        var launches = 0
        state.launchRequest = { launches += 1 }

        state.requestPermission()

        assertEquals("the system dialog was not launched exactly once", 1, launches)
        assertTrue("the ask was not recorded", state.hasRequestedOnce)
    }

    /**
     * Without an Activity, a refusal is treated as refusable, not permanent.
     *
     * WHAT WOULD HAVE CAUGHT: a first-time user being sent to Settings for a dialog that was still
     * available. `shouldShowRequestPermissionRationale` needs an Activity; the permissive default is
     * the recoverable one, because offering "Try again" costs a tap and offering Settings costs the
     * user the belief that the app is broken.
     */
    @Test
    fun withoutAnActivityARefusalIsRefusableRatherThanPermanent() {
        denyCamera()
        val state = permissionState(activity = null, requestedOnce = true)

        state.refresh()

        assertTrue(
            "a refusal was reported as refusable, but the state did not record it",
            state.isDeniedOnce,
        )
        assertFalse(
            "with no Activity to ask, the refusal was called permanent and the panel would send " +
                "the user to Settings",
            state.isPermanentlyDenied,
        )
    }

    /**
     * With an Activity, the flags agree with the policy for whatever the platform actually says.
     *
     * The platform's answer is read first and the expectation derived from it, so this test is not
     * a tautology about a constant: it asserts that the holder and
     * [PermissionRequestPolicy] cannot disagree, and that the two flags stay mutually exclusive.
     * A holder that set both, or that set permanent where the policy says refusable, fails here.
     *
     * WHAT THIS PROVES, after the repair: with a refused CAMERA permission and an Activity in
     * front of the holder, the refusal is classified exactly once - as permanent and not as
     * refusable - and the holder agrees with [PermissionRequestPolicy] about it. The first real run
     * is why this is written down: the holder used to set `isDeniedOnce = true` on the permanent
     * branch as well, which contradicts its own KDoc ("the system still permits another prompt")
     * and made the exclusivity assertion below fail.
     *
     * Why this one method pins API 35 while the class pins 34: creating an Activity window on the
     * API 34 image throws `NoClassDefFoundError: android/companion/virtual/
     * VirtualDeviceManager$VirtualDeviceListener`. That class first ships in API 35, and
     * Robolectric 4.18.1's `ShadowVirtualDeviceManager` names it in a method signature, so the
     * shadow cannot be built against the API 34 image at all. Nothing here depends on the API
     * level: the expectation is derived from the platform's own answer rather than hard-coded.
     */
    @Test
    @Config(sdk = [35])
    fun withAnActivityTheFlagsAgreeWithThePolicyAndAreExclusive() {
        denyCamera()
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val rationale = ActivityCompat.shouldShowRequestPermissionRationale(
            activity,
            Manifest.permission.CAMERA,
        )
        // Observed on the pinned SDK, not assumed: the shadowed PackageManager keeps no record of
        // a refusal, so the platform answers `false` here and the policy calls this a permanent
        // refusal. If a future Robolectric starts answering `true`, this assertion says so instead
        // of silently re-pointing the test at the other branch.
        assertFalse(
            "the shadowed platform reported a rationale for a refused permission, so the " +
                "expectations below would be describing a different branch than they claim",
            rationale,
        )
        val expected = PermissionRequestPolicy.status(
            isGranted = false,
            hasRequestedOnce = true,
            shouldShowRationale = rationale,
        )
        assertEquals(
            "the policy no longer classifies a refusal with no rationale as permanent",
            CameraPermissionStatus.DeniedPermanent,
            expected,
        )

        val state = permissionState(activity = activity, requestedOnce = true)
        state.refresh()

        assertEquals(
            "the holder disagrees with the policy about a refusal the system still lets us ask " +
                "about again",
            expected == CameraPermissionStatus.DeniedRefusable,
            state.isDeniedOnce,
        )
        assertEquals(
            "the holder disagrees with the policy about a refusal the system will no longer show",
            expected == CameraPermissionStatus.DeniedPermanent,
            state.isPermanentlyDenied,
        )
        assertFalse(
            "a permanent refusal was also reported as refusable (observed after the repair: " +
                "isDeniedOnce=false, isPermanentlyDenied=true), so the panel would draw two " +
                "contradictory actions",
            state.isDeniedOnce,
        )
        assertFalse(
            "the refusal was recorded as both refusable and permanent at once, so the panel would " +
                "draw two contradictory actions",
            state.isDeniedOnce && state.isPermanentlyDenied,
        )
    }

    /**
     * Granting in Settings recovers the screen.
     *
     * WHAT WOULD HAVE CAUGHT: a user who grants the permission from Settings and returns to an app
     * that still says it needs camera access, because the refusal flags were never cleared on the
     * granted path.
     */
    @Test
    fun grantingAfterARefusalClearsTheRefusalFlags() {
        denyCamera()
        val state = permissionState(activity = null, requestedOnce = true)
        state.refresh()
        assertTrue("the refusal was not recorded, so this test proves nothing", state.isDeniedOnce)

        grantCamera()
        state.refresh()

        assertTrue("the grant was not picked up by refresh()", state.isGranted)
        assertFalse("the app still believes the user refused after they granted", state.isDeniedOnce)
        assertFalse(
            "the app still believes the refusal is permanent after the user granted",
            state.isPermanentlyDenied,
        )
    }

    private fun permissionState(
        activity: Activity?,
        requestedOnce: Boolean,
    ): CameraPermissionState {
        val requested = mutableStateOf(requestedOnce)
        val context: Context = activity ?: application
        return CameraPermissionState(context = context, requestedOnce = requested)
    }

    private fun grantCamera() {
        shadowOf(application).grantPermissions(Manifest.permission.CAMERA)
    }

    private fun denyCamera() {
        shadowOf(application).denyPermissions(Manifest.permission.CAMERA)
    }
}
