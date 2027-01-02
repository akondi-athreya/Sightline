package app.sightline

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.SystemClock
import android.util.Log
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.sightline.trace.Trace
import app.sightline.trace.TraceReport
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** One person's first visit, on a real screen with a real camera pipeline. */
@RunWith(AndroidJUnit4::class)
class WalkTest {
    private val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val originals get() = File(context.filesDir, "originals")

    /** Photos that have really arrived; the file exists, empty, from the moment the shutter is pressed. */
    private fun photos() = originals.listFiles { file ->
        file.name.endsWith(".jpg") && listOf(".thumb", ".photo", "-edited").none { it in file.name } && file.length() > 0
    }?.size ?: 0

    /** What the app itself wrote down, for the CI log. */
    @org.junit.After
    fun keepEvents() {
        File(context.filesDir, "walk").apply { mkdirs() }.resolve("events.txt")
            .appendText(Trace.snapshot().joinToString("\n", transform = TraceReport::formatLine))
    }

    @Test
    fun firstVisit() {
        grantCameraPermission()
        context.getSharedPreferences("sightline", Context.MODE_PRIVATE).edit().clear().commit()
        app.sightline.update.Updates.source = null

        ActivityScenario.launch(MainActivity::class.java).use { activity ->
            Walk.waitFor("Let's go")
            Walk.picture("01-intro")
            Walk.press("Let's go")
            Walk.waitFor("Take the photo now")
            SystemClock.sleep(3_000)
            for (i in 1..6) {
                Walk.picture("02-camera-$i")
                SystemClock.sleep(1_000)
            }

            val before = photos()
            Walk.press("Take the photo now")
            Walk.waitUntil("a photo in storage", 45_000) { photos() > before }
            Walk.picture("03-after-shutter")

            Walk.press("More")
            Walk.waitFor("Shape")
            Walk.picture("04-more")
            Walk.press("Shape")
            Walk.press("Grid")
            Walk.picture("05-more-changed")
            Walk.press("Close")
            SystemClock.sleep(1_500)
            Walk.picture("06-grid")

            // A hot phone stops looking for photos until it has cooled down.
            if (android.os.Build.VERSION.SDK_INT >= 29) {
                Walk.shell("cmd thermalservice override-status 4")
                Walk.waitFor("Cooling down")
                Walk.picture("06-hot")
                Walk.shell("cmd thermalservice reset")
                Walk.waitUntil("the words to go", 10_000) { !Walk.sees("Cooling down") }
            }

            // Out of the app right after the shutter, and back: no photo lost, and the camera returns.
            val leaving = photos()
            Walk.press("Take the photo now", thenWait = 0)
            activity.moveToState(androidx.lifecycle.Lifecycle.State.CREATED)
            SystemClock.sleep(1_000)
            activity.moveToState(androidx.lifecycle.Lifecycle.State.RESUMED)
            SystemClock.sleep(3_000)
            Walk.picture("07-back-again")
            Walk.waitUntil("the photo taken while leaving", 30_000) { photos() > leaving }
            val again = photos()
            // Into the library right after the shutter: that photo must be there too.
            Walk.press("Take the photo now", thenWait = 0)
            Walk.press("Your photos")
            Walk.waitFor("Photo from")
            Walk.waitUntil("the last photo", 30_000) { photos() > again }
            Walk.waitUntil("all ${photos()} photos in the library") { Walk.words().count { it.startsWith("Photo from") } == photos() }
            Walk.picture("08-photos")

            // Open the newest one, give it a look, save it, then delete it.
            Walk.press("Photo from")
            Walk.waitFor("Edit")
            SystemClock.sleep(1_000)
            Walk.picture("09-one-photo")
            val screen = context.resources.displayMetrics
            fun tapTwice() {
                repeat(2) {
                    Walk.tap(screen.widthPixels * 0.4f, screen.heightPixels * 0.4f)
                    SystemClock.sleep(90)
                }
                SystemClock.sleep(1_500)
            }
            tapTwice()
            Walk.picture("09-closer")
            tapTwice()
            Walk.swipeLeft()
            Walk.picture("09-swiped")
            Walk.press("Edit")
            Walk.waitFor("Golden")
            Walk.press("Golden")
            SystemClock.sleep(1_500)
            Walk.picture("10-edit-look")
            Walk.press("Light")
            SystemClock.sleep(500)
            Walk.picture("11-edit-light")
            Walk.press("Save")
            Walk.waitUntil("the edited photo in storage", 60_000) { originals.list()!!.any { "-edited-" in it } }
            // Saving goes back to the photo, now edited.
            Walk.waitFor("Delete", 60_000)
            SystemClock.sleep(1_000)
            Walk.picture("12-photo-after-edit")
            Walk.press("Delete")
            Walk.waitFor("Delete this photo?")
            Walk.picture("13-delete")
            Walk.press("Delete")
            Walk.waitUntil("the photo and its edit gone", 15_000) { originals.list()!!.none { "-edited-" in it } && photos() >= 1 }
            Walk.waitFor("Camera")
            Walk.back()
            Walk.waitFor("Take the photo now")
            assertEquals(androidx.lifecycle.Lifecycle.State.RESUMED, activity.state)
            assertTrue(photos() >= 1)
        }
    }

    /** Everything behind the More button, both cameras and the zoom. */
    @Test
    fun everyButton() {
        grantCameraPermission()
        app.sightline.feature_camera.IntroSeen.set(context)
        app.sightline.update.Updates.source = null
        val reports = File(context.filesDir, "session")

        ActivityScenario.launch(MainActivity::class.java).use {
            Walk.waitFor("Take the photo now")
            SystemClock.sleep(3_000)

            fun more(item: String) {
                Walk.press("More")
                Walk.press(item, thenWait = 1_500)
            }

            more("Record a test clip")
            Walk.waitFor("Recording a clip")
            Walk.picture("20-recording")
            // A slow virtual phone needs a while for its first pictures.
            fun clips() = context.filesDir.walk().filter { it.extension == "slc" }.toList()
            Walk.waitUntil("pictures in the clip", 60_000) { clips().any { it.length() > 10_000 } }
            more("Stop and send the clip")
            SystemClock.sleep(2_000)
            Walk.picture("21-send-clip")
            assertTrue("no clip: ${reports.list()?.toList()}", clips().isNotEmpty())
            backToCamera()

            more("Send a report")
            SystemClock.sleep(2_000)
            Walk.picture("22-send-report")
            backToCamera()

            val dp = context.resources.displayMetrics.density
            if (Walk.sees("Zoom, now")) {
                Walk.slideZoom(45 * dp, "23-zooming")
                Walk.waitUntil("the zoom after the finger went right") { Walk.label("Zoom, now").let { it != null && it != "Zoom, now 1×" } }
                // The same way left brings it back, and so does a tap.
                Walk.slideZoom(-50 * dp, "23-zoomed-out")
                Walk.waitUntil("1x after the finger went left") { Walk.label("Zoom, now") == "Zoom, now 1×" }
                Walk.tapZoom()
                Walk.waitUntil("2x after a tap") { Walk.label("Zoom, now") == "Zoom, now 2×" }
                Walk.tapZoom()
                Walk.waitUntil("1x again") { Walk.label("Zoom, now") == "Zoom, now 1×" }
            }

            // Tap a spot, then a finger going down makes the picture darker.
            fun brightness(): Float {
                val shot = Walk.picture("23-light")!!.copy(Bitmap.Config.ARGB_8888, false)
                var sum = 0L
                for (i in 1..20) for (j in 1..20) {
                    val pixel = shot.getPixel(shot.width * i / 21, shot.height / 5 + shot.height * j / 60)
                    sum += (pixel shr 16 and 255) + (pixel shr 8 and 255) + (pixel and 255)
                }
                return sum / 1200f
            }
            val spot = android.graphics.PointF(context.resources.displayMetrics.widthPixels * 0.4f, context.resources.displayMetrics.heightPixels * 0.3f)
            val before = brightness()
            Walk.tap(spot.x, spot.y)
            SystemClock.sleep(500)
            Walk.dragUp(-150 * dp, "23-darker", spot)
            SystemClock.sleep(1_000)
            // Virtual cameras don't all obey, so this is written down and not judged.
            android.util.Log.i("SightlineWalk", "brightness from $before to ${brightness()}")

            Walk.press("Flip the camera", thenWait = 1_500)
            SystemClock.sleep(6_000)
            Walk.picture("24-selfie")
            val taken = photos()
            Walk.press("Take the photo now")
            Walk.waitUntil("a selfie in storage", 45_000) { photos() > taken }
            Walk.press("Flip the camera", thenWait = 1_500)
            SystemClock.sleep(3_000)
            Walk.picture("25-back-camera")

            more("Camera facts")
            SystemClock.sleep(2_000)
            Walk.picture("26-camera-facts")
            backToCamera()

            more("Self-test")
            SystemClock.sleep(2_000)
            Walk.picture("27-self-test")
            backToCamera()
        }
    }

    /** What was asked for and built before must still be there in every new version. */
    @Test
    fun earlierAsksStillWork() {
        grantCameraPermission()
        app.sightline.feature_camera.IntroSeen.set(context)
        app.sightline.update.Updates.source = null
        val dp = context.resources.displayMetrics.density

        // The camera's own words, which change by themselves, lie under the panel.
        fun settings() = Walk.words().filter { Regex("Flash|Shape|Grid|On|Off|Auto|[0-9]+:[0-9]+").containsMatchIn(it) }
        var panel = emptyList<String>()
        ActivityScenario.launch(MainActivity::class.java).use {
            Walk.waitFor("Take the photo now")
            SystemClock.sleep(3_000)

            // A thumb finds flip in the right corner, and the zoom around the shutter.
            val shutter = Walk.bounds("Take the photo now")
            val flip = Walk.bounds("Flip the camera")
            assertTrue("flip $flip, shutter $shutter", flip.left >= shutter.right && flip.centerY() in shutter.top..shutter.bottom)
            if (Walk.sees("Zoom, now")) {
                val zoom = Walk.bounds("Zoom, now")
                assertTrue("zoom $zoom, shutter $shutter", zoom.top < shutter.top && zoom.centerX() in shutter.left..shutter.right)
                // All the way in, and one short swipe all the way out.
                Walk.slideZoom(130 * dp, "50-zoomed-in")
                Walk.waitUntil("zoomed in") { Walk.label("Zoom, now") != "Zoom, now 1×" }
                Walk.slideZoom(-110 * dp, "50-zoomed-out")
                Walk.waitUntil("1x after one swipe") { Walk.label("Zoom, now") == "Zoom, now 1×" }
            }

            Walk.press("More")
            Walk.waitFor("Grid")
            val before = settings()
            Walk.press("Grid")
            Walk.press("Shape")
            Walk.waitUntil("other settings") { settings().let { it != before && it.isNotEmpty() } }
            SystemClock.sleep(1_000)
            panel = settings()
        }
        ActivityScenario.launch(MainActivity::class.java).use {
            Walk.waitFor("Take the photo now")
            Walk.press("More")
            Walk.waitFor("Grid")
            Walk.waitUntil("the settings from before, $panel") { settings() == panel }
            Walk.picture("51-settings-kept")
        }
    }

    /** Hold the shutter: the photos inside the photo. */
    @Test
    fun morePhotosInOne() {
        grantCameraPermission()
        app.sightline.feature_camera.IntroSeen.set(context)
        app.sightline.update.Updates.source = null
        ActivityScenario.launch(MainActivity::class.java).use {
            Walk.waitFor("Take the photo now")
            SystemClock.sleep(3_000)
            val before = photos()
            Walk.hold("Take the photo now", 1_200)
            Walk.waitUntil("the whole photo in storage", 45_000) { photos() > before }
            val from = SystemClock.elapsedRealtime()
            Walk.waitUntil("an answer", 90_000) { Walk.sees("Found ") || Walk.sees("Just the one") }
            android.util.Log.i("SightlineWalk", "frames after " + (SystemClock.elapsedRealtime() - from) + " ms: " + Walk.words())
            SystemClock.sleep(2_500)
            Walk.picture("60-frames")
            if (Walk.sees("Found ")) keepOneFrame()
            Walk.press("Next photo")
            Walk.waitFor("Take the photo now")
            SystemClock.sleep(2_000)

            // The same after a plain tap.
            Walk.press("Take the photo now")
            Walk.waitFor("Find more", 45_000)
            Walk.picture("64-find-more")
            val real = realPhotoInPlaceOfTheLast()
            Walk.press("Find more")
            Walk.waitUntil("an answer", 90_000) { Walk.sees("Found ") || Walk.sees("Just the one") }
            if (real) {
                Log.i("SightlineWalk", "a real photo: ${Walk.words()}")
                SystemClock.sleep(2_500)
                Walk.picture("67-real-photo")
                assertTrue("frames in a photo that holds more than one", Walk.sees("Found "))
                keepOneFrame()
                Walk.press("Next photo")
            } else {
                Walk.back()
            }
            Walk.waitFor("Take the photo now")

        }
    }

    /** Asking for the best spot gives a circle, or one line that says why there is none. */
    @Test
    fun bestSpotAlwaysAnswers() {
        grantCameraPermission()
        app.sightline.feature_camera.IntroSeen.set(context)
        app.sightline.update.Updates.source = null
        val lines = app.sightline.feature_camera.StandLines.all
        fun asked() = Trace.snapshot().map(TraceReport::formatLine).filter { "stand.asked" in it }
        fun answered() = Walk.sees("to the circle") || Walk.sees("Step closer") || lines.any(Walk::sees)
        ActivityScenario.launch(MainActivity::class.java).use {
            Walk.waitFor("Take the photo now")
            SystemClock.sleep(4_000)
            val picture = Walk.bounds("Camera picture")
            for ((n, height) in listOf(0.7f, 0.25f).withIndex()) {
                Walk.waitUntil("the button") { Walk.sees("Best spot") || Walk.sees("Stand here") }
                val known = Walk.sees("Stand here")
                Walk.press(if (known) "Stand here" else "Best spot", 0)
                Walk.waitUntil("an answer") { answered() }
                Walk.picture("70-best-spot-$n")
                if (!known && Walk.sees("Tap where")) {
                    val before = asked().size
                    Walk.tap(picture.exactCenterX(), picture.top + picture.height() * height)
                    Walk.waitUntil("an answer in the log", 30_000) { asked().size > before }
                    SystemClock.sleep(1_500)
                    Walk.picture("71-best-spot-tapped-$n")
                }
                Log.i("SightlineWalk", "best spot: ${asked().lastOrNull()} ${Walk.words()}")
                if (Walk.sees("Stop")) Walk.press("Stop")
            }
            Walk.waitUntil("the camera as before", 15_000) { Walk.sees("Best spot") || Walk.sees("Stand here") }
        }
    }

    /** Every look of the big button: choose it, see it kept, take a photo with it, and see what it costs. */
    @Test
    fun shutterStyles() {
        grantCameraPermission()
        app.sightline.feature_camera.IntroSeen.set(context)
        app.sightline.update.Updates.source = null
        val kept = context.getSharedPreferences("camera-settings", Context.MODE_PRIVATE)
        fun pace() = Trace.snapshot().map(TraceReport::formatLine).filter { "loop.pace" in it }
        try {
            // First with the animations off, as the thing to compare with.
            for ((scale, style) in listOf("0" to "Paper petals", "1" to "Paper petals", "1" to "Dot planet", "1" to "Living line", "1" to "Shape shifter")) {
                val name = "80-" + style.replace(' ', '-') + "-" + scale
                Walk.shell("settings put global animator_duration_scale $scale")
                SystemClock.sleep(1_000)
                ActivityScenario.launch(MainActivity::class.java).use {
                    Walk.waitFor("Take the photo now")
                    Walk.press("More")
                    Walk.press("Customize shutter")
                    Walk.waitFor(style)
                    Walk.press(style)
                    Walk.press("Find several", 1_500)
                    Walk.picture("$name-chosen")
                    Walk.back()
                    Walk.waitFor("Take the photo now")
                }
                // Another start of the app still has it.
                ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                    Walk.waitFor("Take the photo now")
                    val picture = Walk.bounds("Camera picture")
                    Walk.tap(picture.exactCenterX(), picture.exactCenterY())
                    Walk.tap(picture.exactCenterX(), picture.exactCenterY())
                    SystemClock.sleep(3_000)
                    val frames = java.util.concurrent.atomic.AtomicInteger()
                    val goes = java.util.concurrent.atomic.AtomicBoolean(true)
                    scenario.onActivity {
                        android.view.Choreographer.getInstance().postFrameCallback(object : android.view.Choreographer.FrameCallback {
                            override fun doFrame(time: Long) {
                                frames.incrementAndGet()
                                if (goes.get()) android.view.Choreographer.getInstance().postFrameCallback(this)
                            }
                        })
                    }
                    val from = SystemClock.elapsedRealtime()
                    // Three, because the first counts from before the box.
                    val lines = pace().size
                    Walk.waitUntil("the speed", 60_000) { pace().size >= lines + 3 }
                    val rate = frames.get() * 1000f / (SystemClock.elapsedRealtime() - from)
                    goes.set(false)
                    Log.i("SightlineWalk", "shutter $style scale=$scale kept=${kept.getString("shutter", null)} screen=$rate ${pace().takeLast(3)}")
                    val before = photos()
                    Walk.press("Take the photo now")
                    Walk.picture("$name-clicked")
                    Walk.waitUntil("a photo with $style", 45_000) { photos() > before }
                }
            }
            assertTrue("SHIFTER" == kept.getString("shutter", null))
        } finally {
            Walk.shell("settings put global animator_duration_scale 0")
            kept.edit().remove("shutter").commit()
        }
    }

    /** However the camera was left, it looks for photos again once it is back. */
    @Test
    fun looksAgainAfterEveryWayBack() {
        grantCameraPermission()
        app.sightline.feature_camera.IntroSeen.set(context)
        app.sightline.update.Updates.source = null
        fun lines(word: String) = Trace.snapshot().map(TraceReport::formatLine).filter { word in it }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            Walk.waitFor("Take the photo now")
            Walk.waitUntil("the loop at work", 60_000) { lines("loop.pace").isNotEmpty() }

            // Once on a real phone the loop stood still for 18 s; a menu left open does exactly that.
            Walk.press("More")
            Walk.waitFor("Where to stand")
            SystemClock.sleep(12_000)
            Walk.press("Close")
            Walk.waitUntil("the stop in the log", 30_000) { lines("loop.pace").any { "no looking for" in it } }
            val cover = lines("loop.").filter { "covered" in it }
            Log.i("SightlineWalk", "$cover ${lines("loop.pace").takeLast(2)}")
            assertTrue("$cover", "by=more" in cover[cover.size - 2] && "loop.uncovered" in cover.last())

            for (round in 1..3) {
                scenario.moveToState(if (round == 2) Lifecycle.State.STARTED else Lifecycle.State.CREATED)
                SystemClock.sleep(3_000)
                scenario.moveToState(Lifecycle.State.RESUMED)
                Walk.waitFor("Take the photo now")
                val seen = lines("loop.pace").size
                Walk.waitUntil("the loop at work after coming back, round $round", 60_000) { lines("loop.pace").size >= seen + 2 }
                Log.i("SightlineWalk", "round $round " + lines("loop.pace").last())
            }
        }
    }

    /** From the found frames: look at one, walk closer, come back, and cut it from here. */
    private fun keepOneFrame() {
        Walk.press("Frame 1 of")
        Walk.waitFor("Keep it?")
        SystemClock.sleep(800)
        Walk.picture("61-one-frame")
        Walk.press("Go closer")
        Walk.waitFor("The photo to take from closer")
        SystemClock.sleep(4_000)
        Walk.picture("62-closer")
        Walk.press("Back")
        Walk.waitFor("Keep it?")
        Walk.press("From here")
        Walk.waitFor("Keeping it")
        Walk.press("Back")
        val whole = photos()
        Walk.press("Save 1")
        Walk.waitFor("Saved it!", 60_000)
        assertEquals(whole + 1, photos())
        Walk.picture("63-saved")
    }

    /**
     * The virtual phones' own scenes hold no second photo, so the app would only ever say "Just the one" here.
     * CI puts a real photo on the phone; it takes the place of the one just taken.
     */
    private fun realPhotoInPlaceOfTheLast(): Boolean {
        val real = File("/data/local/tmp/several.jpg")
        if (!real.canRead()) return false
        val small = BitmapFactory.decodeFile(real.path)
        val last = originals.listFiles { file -> file.name.endsWith(".jpg") && "." !in file.nameWithoutExtension && file.length() > 0 }!!
            .maxBy { it.lastModified() }
        val big = Bitmap.createScaledBitmap(small, small.width * 4, small.height * 4, true)
        last.outputStream().use { big.compress(Bitmap.CompressFormat.JPEG, 95, it) }
        return true
    }

    /** A slow phone answers Back late, and a second press then leaves the app: press once, and wait for an answer. */
    private fun backToCamera() {
        for (i in 1..4) {
            // Seen twice: the camera also shows for a moment before a slow share sheet slides over it.
            if (Walk.sees("Take the photo now")) {
                SystemClock.sleep(1_500)
                if (Walk.sees("Take the photo now")) return
            }
            Walk.waitUntil("any screen", 60_000) { Walk.words().isNotEmpty() }
            val screen = Walk.words()
            Walk.back()
            Walk.waitUntil("an answer to Back", 60_000) { Walk.words().let { it.isNotEmpty() && it != screen } }
        }
        Walk.waitFor("Take the photo now")
    }
}
