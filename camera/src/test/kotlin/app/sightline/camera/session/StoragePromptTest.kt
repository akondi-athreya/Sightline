package app.sightline.camera.session

import android.app.Activity
import android.os.Looper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Android 9 only saves to the gallery after asking, and it turns down a fragment that isn't public. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class StoragePromptTest {

    @Test
    fun `the storage question really shows on Android 9`() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        // What the app targets; the check is only made for apps that target Android 8 and newer.
        activity.applicationInfo.targetSdkVersion = 36
        val answer = CoroutineScope(Dispatchers.Unconfined).async { ActivityLegacyWritePermissionRequester(activity).request() }
        shadowOf(Looper.getMainLooper()).idle()

        val shown = shadowOf(activity).peekNextStartedActivityForResult()?.intent?.action
        answer.cancel()
        assertEquals("android.content.pm.action.REQUEST_PERMISSIONS", shown)
    }
}
