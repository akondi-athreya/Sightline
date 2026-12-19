package app.sightline.feature_camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the two decisions that were wrong in the shipped shell.
 *
 * The cases below are written as the sequences that actually occurred: first launch, a refusal, a
 * navigation away and back, and a request attempted before the launcher existed.
 */
class PermissionRequestPolicyTest {

    // region status

    @Test
    fun `granted wins over every other signal`() {
        assertEquals(
            CameraPermissionStatus.Granted,
            PermissionRequestPolicy.status(
                isGranted = true,
                hasRequestedOnce = true,
                shouldShowRationale = false,
            ),
        )
    }

    @Test
    fun `never asked is not a refusal even though the rationale flag is false`() {
        // A fresh install: shouldShowRequestPermissionRationale is false before the first ask, so
        // treating that as "permanently denied" would send a first-time user to Settings.
        assertEquals(
            CameraPermissionStatus.NotYetAsked,
            PermissionRequestPolicy.status(
                isGranted = false,
                hasRequestedOnce = false,
                shouldShowRationale = false,
            ),
        )
    }

    @Test
    fun `refused with the dialog still available is refusable`() {
        assertEquals(
            CameraPermissionStatus.DeniedRefusable,
            PermissionRequestPolicy.status(
                isGranted = false,
                hasRequestedOnce = true,
                shouldShowRationale = true,
            ),
        )
    }

    @Test
    fun `refused with no dialog left is permanent`() {
        assertEquals(
            CameraPermissionStatus.DeniedPermanent,
            PermissionRequestPolicy.status(
                isGranted = false,
                hasRequestedOnce = true,
                shouldShowRationale = false,
            ),
        )
    }

    // endregion

    // region shouldAutoRequest

    @Test
    fun `first entry with the launcher ready asks`() {
        assertTrue(
            PermissionRequestPolicy.shouldAutoRequest(
                isGranted = false,
                hasRequestedOnce = false,
                isLauncherReady = true,
            ),
        )
    }

    @Test
    fun `re-entering the screen after a refusal does not ask again`() {
        // Viewfinder -> Probe -> back. The screen is disposed and rebuilt; the persisted flag is
        // the only thing that stops the system dialog popping unprompted.
        assertFalse(
            PermissionRequestPolicy.shouldAutoRequest(
                isGranted = false,
                hasRequestedOnce = true,
                isLauncherReady = true,
            ),
        )
    }

    @Test
    fun `no ask before the launcher is registered`() {
        // A request on this path is swallowed by the platform, so it must not count as having
        // asked. The caller re-evaluates once the launcher is ready.
        assertFalse(
            PermissionRequestPolicy.shouldAutoRequest(
                isGranted = false,
                hasRequestedOnce = false,
                isLauncherReady = false,
            ),
        )
    }

    @Test
    fun `granted permission is never asked for`() {
        assertFalse(
            PermissionRequestPolicy.shouldAutoRequest(
                isGranted = true,
                hasRequestedOnce = false,
                isLauncherReady = true,
            ),
        )
    }

    @Test
    fun `the automatic ask happens exactly once across a screen rebuild`() {
        // Simulates the sequence the app performs: compose the screen, ask, dispose it, compose it
        // again. `asked` stands in for the value that rememberSaveable persists.
        var asked = false
        val firstEntry = PermissionRequestPolicy.shouldAutoRequest(
            isGranted = false,
            hasRequestedOnce = asked,
            isLauncherReady = true,
        )
        if (firstEntry) {
            asked = true
        }
        val secondEntry = PermissionRequestPolicy.shouldAutoRequest(
            isGranted = false,
            hasRequestedOnce = asked,
            isLauncherReady = true,
        )
        assertTrue(firstEntry)
        assertFalse(secondEntry)
    }

    // endregion
}
