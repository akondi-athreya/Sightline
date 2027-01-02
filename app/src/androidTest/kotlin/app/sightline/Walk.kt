package app.sightline

import android.Manifest
import android.accessibilityservice.AccessibilityServiceInfo
import android.graphics.Bitmap
import android.graphics.PointF
import android.graphics.Rect
import android.os.Build
import android.os.SystemClock
import android.util.Log
import android.view.InputDevice
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File

internal fun grantCameraPermission() {
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    val app = instrumentation.targetContext.packageName
    instrumentation.uiAutomation.grantRuntimePermission(app, Manifest.permission.CAMERA)
    // Android 9 and older need this to put a photo in the gallery.
    if (Build.VERSION.SDK_INT <= 28) {
        instrumentation.uiAutomation.grantRuntimePermission(app, Manifest.permission.WRITE_EXTERNAL_STORAGE)
    }
}

/**
 * Uses the app the way a person with a screen reader does: finds things by their words and presses
 * them. Works while the camera picture never stops moving, which the Compose test rule does not.
 */
internal object Walk {
    private const val TAG = "SightlineWalk"
    private var forgotAt = 0L
    private val automation get() = InstrumentationRegistry.getInstrumentation().uiAutomation
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    fun words(): List<String> = nodes().mapNotNull { it.label() }

    fun sees(text: String): Boolean = find(text) != null

    fun waitFor(text: String, ms: Long = 20_000) = waitUntil("\"$text\" on screen", ms) { sees(text) }

    fun waitUntil(what: String, ms: Long = 20_000, done: () -> Boolean) {
        Log.i(TAG, "waiting for $what")
        val end = SystemClock.uptimeMillis() + ms
        while (!done()) {
            if (SystemClock.uptimeMillis() > end) {
                picture("failed")
                throw AssertionError("waited ${ms / 1000} s for $what; on screen: ${words()}")
            }
            // The virtual phone's own apps get stuck sometimes; their boxes cover ours. Never wave ours away.
            val stuck = words().firstOrNull { it.contains("isn't responding") }
            if (stuck != null && "Sightline" !in stuck) {
                Log.w(TAG, stuck)
                val wait = Rect().also { find("Wait")?.getBoundsInScreen(it) }
                if (!wait.isEmpty) tap(wait.exactCenterX(), wait.exactCenterY())
            }
            SystemClock.sleep(150)
        }
    }

    fun press(text: String, thenWait: Long = 500) {
        waitFor(text)
        val place = Rect().also { find(text)!!.getBoundsInScreen(it) }
        tap(place.exactCenterX(), place.exactCenterY())
        SystemClock.sleep(thenWait)
    }

    /** For Android's own boxes, whose words differ a little from phone to phone. */
    fun pressIfThere(vararg texts: String) {
        val node = nodes().firstOrNull { node -> node.isClickable && texts.any { it.equals(node.label(), ignoreCase = true) } } ?: return
        picture("43-android-asks")
        val place = Rect().also { node.getBoundsInScreen(it) }
        tap(place.exactCenterX(), place.exactCenterY())
        SystemClock.sleep(1_000)
    }

    fun tap(x: Float, y: Float) {
        val down = SystemClock.uptimeMillis()
        for ((action, at) in listOf(MotionEvent.ACTION_DOWN to down, MotionEvent.ACTION_UP to down + 60)) {
            val event = MotionEvent.obtain(down, at, action, x, y, 0).apply { source = InputDevice.SOURCE_TOUCHSCREEN }
            automation.injectInputEvent(event, true)
            event.recycle()
        }
    }

    /** A finger that stays on [text] for [ms]. */
    fun hold(text: String, ms: Long) {
        waitFor(text)
        val at = bounds(text)
        drag(PointF(at.exactCenterX(), at.exactCenterY()), PointF(at.exactCenterX(), at.exactCenterY()), "60-holding", ms)
    }

    fun swipeLeft() {
        val screen = context.resources.displayMetrics
        shell("input swipe ${screen.widthPixels * 8 / 10} ${screen.heightPixels / 2} ${screen.widthPixels * 2 / 10} ${screen.heightPixels / 2} 200")
        SystemClock.sleep(1_500)
    }

    /** A finger down at [from], over to [to], and off again after a picture called [name]. */
    fun drag(from: PointF, to: PointF, name: String, stays: Long = 0) {
        val down = SystemClock.uptimeMillis()
        fun send(action: Int, x: Float, y: Float) {
            val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, y, 0).apply { source = InputDevice.SOURCE_TOUCHSCREEN }
            automation.injectInputEvent(event, true)
            event.recycle()
        }
        send(MotionEvent.ACTION_DOWN, from.x, from.y)
        for (step in 1..20) {
            send(MotionEvent.ACTION_MOVE, from.x + (to.x - from.x) * step / 20, from.y + (to.y - from.y) * step / 20)
            SystemClock.sleep(25)
        }
        picture(name)
        SystemClock.sleep(stays)
        send(MotionEvent.ACTION_UP, to.x, to.y)
        SystemClock.sleep(600)
    }

    /** A finger down at [at], up by [up] pixels, and off again after a picture called [name]. */
    fun dragUp(up: Float, name: String, at: PointF) = drag(at, PointF(at.x, at.y - up), name)

    /** Slides along the half circle around the shutter: to the right is closer, to the left wider. */
    fun slideZoom(aside: Float, name: String) = topOfZoom().let { drag(it, PointF(it.x + aside, it.y), name) }

    fun tapZoom() {
        topOfZoom().let { tap(it.x, it.y) }
        SystemClock.sleep(1_500)
    }

    private fun topOfZoom(): PointF {
        val shutter = bounds("Take the photo now")
        return PointF(shutter.exactCenterX(), shutter.exactCenterY() - 74 * context.resources.displayMetrics.density)
    }

    fun bounds(text: String): Rect = Rect().also { find(text)!!.getBoundsInScreen(it) }

    fun label(text: String): String? = find(text)?.label()

    fun shell(command: String) {
        android.os.ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand(command)).use { it.readBytes() }
    }

    fun back() {
        automation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK)
        SystemClock.sleep(700)
    }

    /** Saves what is on screen; CI hands these out with the other results. */
    fun picture(name: String): Bitmap? {
        Log.i(TAG, "picture $name")
        val shot = automation.takeScreenshot() ?: return null
        val folder = File(context.filesDir, "walk").apply { mkdirs() }
        File(folder, "$name.png").outputStream().use { shot.compress(Bitmap.CompressFormat.PNG, 100, it) }
        return shot
    }

    private fun find(text: String): AccessibilityNodeInfo? {
        val all = nodes()
        return all.firstOrNull { it.label() == text } ?: all.firstOrNull { it.label()?.contains(text, true) == true }
    }

    private fun AccessibilityNodeInfo.label(): String? = (contentDescription ?: text)?.toString()

    private fun nodes(): List<AccessibilityNodeInfo> {
        val out = ArrayList<AccessibilityNodeInfo>()
        fun add(node: AccessibilityNodeInfo?) {
            if (node == null) return
            out.add(node)
            for (i in 0 until node.childCount) add(node.getChild(i))
        }
        // Android hands out remembered screens, and a missed event leaves an old one there for good. Setting
        // the service info again makes it forget them, on every version. Not at every look: the app then
        // describes its whole screen anew, which keeps a slow phone too busy to answer.
        val now = SystemClock.uptimeMillis()
        if (now - forgotAt > 5_000) {
            forgotAt = now
            automation.serviceInfo = automation.serviceInfo
        }
        add(automation.rootInActiveWindow)
        // Android 9 can lose track of which window is active and then shows none, with the app in plain sight.
        if (out.none { it.label() != null }) {
            automation.serviceInfo = automation.serviceInfo.apply { flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS }
            automation.windows.filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }.forEach { add(it.root) }
        }
        return out
    }
}
