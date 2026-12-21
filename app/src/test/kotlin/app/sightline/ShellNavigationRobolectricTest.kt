package app.sightline

import android.net.Uri
import app.sightline.camera.session.CaptureResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The shell's reaction to a capture, proved on the JVM.
 *
 * ## The shipped bug
 *
 * A successful capture used to navigate to the editor unconditionally. That unmounted the
 * viewfinder, released the camera and reset the grid, the flash and the aspect - so the user could
 * not take two photos in a row, and the "Saved" confirmation appeared on the editor screen instead
 * of over the camera they were still looking at. Every camera app keeps the user on the viewfinder
 * and puts the new photo in the corner.
 *
 * ## Why Robolectric rather than a plain JUnit test
 *
 * The decision is a pure function, but its inputs and outputs are Android types: `Uri` for the
 * private master and the gallery copy, and a `CaptureResult` whose success case cannot be built
 * without one. `Uri.parse` is a stub in a plain JVM test, so a test that constructs a realistic
 * success would throw before reaching an assertion. Robolectric supplies the two lines of Android
 * runtime this needs and nothing else - no camera, no composition, no device.
 *
 * ## What this test does and does not cover
 *
 * Covers: the decision function the shell calls, for a success and for a failure. A regression that
 * makes a success return `Develop` fails here in under a second, on every push, in the fast job.
 *
 * Does not cover: the call site in `SightlineApp`. If someone bypassed [shellAfterCapture] and
 * wrote `destination = SightlineDestination.Develop` directly, this test would still pass - which is
 * why `CaptureFlowTest` asserts on a device that the viewfinder is still displayed after a shutter
 * press. The two together are the guard; either alone has a hole.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ShellNavigationRobolectricTest {

    private val masterUri: Uri = Uri.parse("file:///data/user/0/app.sightline/files/originals/master-1.jpg")

    private val galleryUri: Uri = Uri.parse("content://media/external_primary/images/media/41")

    private fun success(): CaptureResult.Success = CaptureResult.Success(
        uri = masterUri,
        width = 3024,
        height = 4032,
        capturedAt = 1797835512000L,
        galleryUri = galleryUri,
    )

    /**
     * The regression test for the shipped navigation bug.
     *
     * A capture that succeeded must leave the user where they were: on the viewfinder, looking at
     * the camera they are about to use again.
     */
    @Test
    fun aSuccessfulCaptureLeavesTheUserOnTheViewfinder() {
        val after = shellAfterCapture(
            destination = SightlineDestination.Viewfinder,
            lastShotUri = null,
            developUri = null,
            result = success(),
        )

        assertEquals(
            "a successful capture navigated away from the viewfinder, which unmounts the camera " +
                "and makes a second shot impossible",
            SightlineDestination.Viewfinder,
            after.destination,
        )
    }

    /**
     * The thumb has to learn about the new photo, because it is now the only way into the editor.
     *
     * A fix that stopped navigating but also stopped recording the shot would leave the user with
     * no route to the photo at all - the mirror image of the bug above.
     */
    @Test
    fun aSuccessfulCaptureFillsTheThumbAndTheEditorTargetWithThePrivateMaster() {
        val after = shellAfterCapture(
            destination = SightlineDestination.Viewfinder,
            lastShotUri = null,
            developUri = null,
            result = success(),
        )

        assertEquals(
            "the thumb was not given the new photo, so the capture is unreachable from the camera",
            masterUri,
            after.lastShotUri,
        )
        assertEquals(
            "the editor target is not the private master; CaptureResult's contract says editing " +
                "uses uri and sharing uses galleryUri",
            masterUri,
            after.developUri,
        )
    }

    /**
     * A failure must not disturb anything.
     *
     * The failure path used to be reachable with a photo already on screen; clearing the thumb or
     * the editor target there would throw away a good photo because a later one failed.
     */
    @Test
    fun aFailedCaptureChangesNothingAtAll() {
        val previousUri: Uri = Uri.parse("file:///data/user/0/app.sightline/files/originals/master-0.jpg")

        val after = shellAfterCapture(
            destination = SightlineDestination.Viewfinder,
            lastShotUri = previousUri,
            developUri = previousUri,
            result = CaptureResult.Failure(reason = "the session is not started yet"),
        )

        assertEquals(SightlineDestination.Viewfinder, after.destination)
        assertSame(
            "a failed capture replaced the photo the thumb was showing",
            previousUri,
            after.lastShotUri,
        )
        assertSame(
            "a failed capture replaced the photo the editor was holding",
            previousUri,
            after.developUri,
        )
    }

    /**
     * The destination is carried through, not hardcoded to the viewfinder.
     *
     * The reducer must not be a second, quieter navigator: whatever screen the shell is on when a
     * capture resolves is the screen it stays on. This pins that the function is a pass-through and
     * not "always go to the viewfinder", which would be a different bug (it would drag a user out
     * of the editor if a capture ever resolved while the editor was open).
     */
    @Test
    fun theDestinationIsCarriedThroughRatherThanForced() {
        val after = shellAfterCapture(
            destination = SightlineDestination.Develop,
            lastShotUri = null,
            developUri = masterUri,
            result = success(),
        )

        assertEquals(
            "the reducer moved the user to a destination of its own choosing",
            SightlineDestination.Develop,
            after.destination,
        )
    }

    /**
     * A fresh shell starts with no photo, so the thumb is absent rather than dimmed.
     *
     * This is the state the first capture starts from; asserting it here keeps the two tests above
     * honest about what "filled" means.
     */
    @Test
    fun aShellWithNoCaptureHasNoThumbAndNoEditorTarget() {
        val after = shellAfterCapture(
            destination = SightlineDestination.Viewfinder,
            lastShotUri = null,
            developUri = null,
            result = CaptureResult.Failure(reason = "the camera is not running"),
        )

        assertNull(after.lastShotUri)
        assertNull(after.developUri)
    }
}
