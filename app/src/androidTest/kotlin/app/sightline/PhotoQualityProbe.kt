package app.sightline

import android.Manifest
import android.content.Context
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Rect
import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.activity.ComponentActivity
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Takes the same picture in each of CameraX's ways and logs how long it took and how clear it is
 * (tag SightlineQuality). For a phone that stands still and looks at something with fine detail.
 * The photos stay in the app's cache and are deleted, unless `-e keep true` is given.
 */
@RunWith(AndroidJUnit4::class)
class PhotoQualityProbe {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    @Test
    fun compare() {
        instrumentation.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.CAMERA)
        val keep = InstrumentationRegistry.getArguments().getString("keep") == "true"
        val folder = File(context.cacheDir, "quality").apply { deleteRecursively(); mkdirs() }
        say("${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.SDK_INT}")
        ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
            val provider = ProcessCameraProvider.getInstance(context).get(20, TimeUnit.SECONDS)
            // There and back again, so that changing light or a phone warming up doesn't favour one.
            for (round in 1..2) for (way in if (round == 1) WAYS else WAYS.reversed()) {
                val capture = ImageCapture.Builder()
                    .setCaptureMode(way.mode)
                    .setJpegQuality(95)
                    .setResolutionSelector(
                        ResolutionSelector.Builder()
                            .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                            .setAllowedResolutionMode(way.sizes)
                            .build(),
                    ).build()
                var bound = false
                scenario.onActivity { activity ->
                    val view = PreviewView(activity)
                    activity.setContentView(view)
                    val preview = Preview.Builder().build().apply { setSurfaceProvider(view.surfaceProvider) }
                    provider.unbindAll()
                    bound = runCatching { provider.bindToLifecycle(activity, CameraSelector.DEFAULT_BACK_CAMERA, preview, capture) }
                        .onFailure { say("${way.name}: can't, $it") }.isSuccess
                }
                if (!bound) continue
                SystemClock.sleep(3_000)
                for (shot in 1..3) take(capture, way.name, File(folder, "${way.name}-$round-$shot.jpg"))
            }
            instrumentation.runOnMainSync { provider.unbindAll() }
        }
        if (!keep) folder.deleteRecursively()
    }

    private fun take(capture: ImageCapture, name: String, file: File) {
        val done = CountDownLatch(1)
        val asked = SystemClock.elapsedRealtime()
        var started = 0L
        var saved = 0L
        var problem: String? = null
        capture.takePicture(
            ImageCapture.OutputFileOptions.Builder(file).build(),
            { it.run() },
            object : ImageCapture.OnImageSavedCallback {
                override fun onCaptureStarted() {
                    started = SystemClock.elapsedRealtime()
                }

                override fun onImageSaved(results: ImageCapture.OutputFileResults) {
                    saved = SystemClock.elapsedRealtime()
                    done.countDown()
                }

                override fun onError(exception: ImageCaptureException) {
                    problem = exception.toString()
                    done.countDown()
                }
            },
        )
        if (!done.await(30, TimeUnit.SECONDS)) problem = "no answer in 30 s"
        if (problem != null) return say("$name: failed, $problem")
        val size = BitmapFactory.Options().apply { inJustDecodeBounds = true }.also { BitmapFactory.decodeFile(file.path, it) }
        val (detail, grain) = clearness(file, size.outWidth, size.outHeight)
        say(
            String.format(
                Locale.ROOT, "%s: started=%dms saved=%dms size=%dx%d bytes=%d detail=%.2f grain=%.2f",
                name, started - asked, saved - asked, size.outWidth, size.outHeight, file.length(), detail, grain,
            ),
        )
    }

    /**
     * From the middle of the photo: how strong its strongest edges are (sharpness), and how restless
     * its smoothest places are (grain). Blocks of 16 pixels; the top and bottom tenth of them.
     */
    @Suppress("DEPRECATION")
    private fun clearness(file: File, width: Int, height: Int): Pair<Float, Float> {
        val side = minOf(width, height, 1600) / 16 * 16
        val left = (width - side) / 2
        val top = (height - side) / 2
        val decoder = BitmapRegionDecoder.newInstance(file.path, false) ?: return 0f to 0f
        val middle = decoder.decodeRegion(Rect(left, top, left + side, top + side), null)
        val pixels = IntArray(side * side)
        middle.getPixels(pixels, 0, side, 0, 0, side, side)
        for (i in pixels.indices) pixels[i] = pixels[i].let { ((it shr 16 and 255) * 3 + (it shr 8 and 255) * 6 + (it and 255)) / 10 }
        val blocks = ArrayList<Float>()
        for (by in 0 until side / 16) for (bx in 0 until side / 16) {
            var sum = 0
            for (y in by * 16 until by * 16 + 15) for (x in bx * 16 until bx * 16 + 15) {
                val at = y * side + x
                sum += abs(pixels[at] - pixels[at + 1]) + abs(pixels[at] - pixels[at + side])
            }
            blocks.add(sum / 450f)
        }
        blocks.sort()
        val tenth = blocks.size / 10
        return blocks.takeLast(tenth).average().toFloat() to blocks.take(tenth).average().toFloat()
    }

    private fun say(line: String) {
        Log.i("SightlineQuality", line)
    }

    private class Way(val name: String, val mode: Int, val sizes: Int)

    private companion object {
        const val USUAL = ResolutionSelector.PREFER_CAPTURE_RATE_OVER_HIGHER_RESOLUTION
        const val BIGGEST = ResolutionSelector.PREFER_HIGHER_RESOLUTION_OVER_CAPTURE_RATE
        val WAYS = listOf(
            Way("fast", ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY, USUAL),
            Way("best", ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY, USUAL),
            Way("best-big", ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY, BIGGEST),
        )
    }
}
