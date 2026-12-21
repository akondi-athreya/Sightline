package app.sightline

import android.net.Uri
import app.sightline.camera.session.CaptureResult

/**
 * What the shell holds after one shutter press has been resolved.
 *
 * WHY this is a value and not three assignments inside the capture lambda: the capture path is the
 * one place in the app that has shipped a navigation bug, and a bug that lives inside a `suspend`
 * lambda composed from a device's camera cannot be tested on a build machine at all. Moving the
 * decision into a function of (where we are, what the capture said) makes it a thing a JVM test can
 * call with a fabricated `CaptureResult.Success`.
 *
 * @param destination where the shell should be showing afterwards.
 * @param lastShotUri the photo the library thumb should offer, unchanged on a failure.
 * @param developUri the photo the editor should open, unchanged on a failure.
 */
internal data class ShellAfterCapture(
    val destination: SightlineDestination,
    val lastShotUri: Uri?,
    val developUri: Uri?,
)

/**
 * Decides what a capture does to the shell.
 *
 * ## The bug this encodes
 *
 * A successful capture used to navigate to the editor unconditionally. That unmounted the
 * viewfinder, which released the camera, and reset the grid, the flash and the aspect on the way
 * back - so a user could not take two photos in a row, and the "Saved" confirmation appeared on the
 * editor screen rather than over the camera they were still holding. The fix is that a capture
 * changes WHICH PHOTO is current and never WHERE the user is: the thumbnail is the way into the
 * editor, and it is one tap away.
 *
 * ## Why the `when` is exhaustive with no `else`
 *
 * Deliberately unlike `SelfTest`, which uses `is` checks so that a new result type cannot break the
 * build of a diagnostic feature. Here the opposite is wanted: if `CaptureResult` ever grows a third
 * case, the navigation decision for it has to be made by a person, and the compiler is the cheapest
 * way to insist on that.
 *
 * @param destination the destination the shell is showing when the capture resolves.
 * @param lastShotUri the photo currently offered by the thumb, or null before the first shot.
 * @param developUri the photo the editor currently holds, or null.
 * @param result what the capture controller returned.
 * @return the shell state after the press. On success the destination is the one passed in.
 */
internal fun shellAfterCapture(
    destination: SightlineDestination,
    lastShotUri: Uri?,
    developUri: Uri?,
    result: CaptureResult,
): ShellAfterCapture = when (result) {
    is CaptureResult.Success -> ShellAfterCapture(
        // Intentionally the current destination, not `Develop`. See the class KDoc: this line is
        // the whole fix, and ShellNavigationRobolectricTest is the test that pins it.
        destination = destination,
        // Edit the private master, not the gallery share copy: CaptureResult's contract says
        // sharing uses galleryUri and editing uses uri, and the publisher may still be finalising
        // the gallery row when the editor opens.
        lastShotUri = result.uri,
        developUri = result.uri,
    )

    // A failed capture changes nothing at all: there is no new photo, so the thumb keeps the last
    // good one and the editor keeps the photo it had. Reporting the failure is the caller's job.
    is CaptureResult.Failure -> ShellAfterCapture(
        destination = destination,
        lastShotUri = lastShotUri,
        developUri = developUri,
    )
}
