package app.sightline.feature_camera

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import kotlin.math.abs
import kotlin.math.hypot

/** Draws every shutter in every state, to `build/looks/shutter`. SHUTTER_GOLDEN=<folder> compares them with the design's pictures. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35])
class ShutterArtTest {
    private val states = mapOf<String, ShutterState.() -> Unit>(
        "rest" to {},
        "press" to { press = 1f },
        "shut" to { snap = 1f },
        "shut-half" to { snap = 0.5f },
        "looking" to { look = 1f; t = 2.35f },
        "found-1" to { found = 1f; n = 1 },
        "found-3" to { found = 1f; n = 3 },
        "found-4" to { found = 1f; n = 4 },
        "aim-far" to { lock = 1f; dx = 0.8f; dy = -0.5f },
        "aim-near" to { lock = 1f; aim = 0.66f; dx = 0.25f; dy = -0.15f },
        "aim-there" to { lock = 1f; aim = 1f },
        "auto-shut" to { lock = 1f; aim = 1f; snap = 1f },
        "wave" to { wave = 0.5f },
    )

    private fun draw(style: ShutterStyle, state: ShutterState, turns: Int = 0, side: Int = 184): Bitmap {
        val shot = Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888)
        val art = style.art().also { it.turns = turns }
        shot.eraseColor(0xFF111111.toInt())
        CanvasDrawScope().draw(Density(2f), LayoutDirection.Ltr, androidx.compose.ui.graphics.Canvas(Canvas(shot)), Size(side.toFloat(), side.toFloat())) {
            art.draw(this, state)
        }
        return shot
    }

    @Test
    fun `every shutter in every state looks as designed`() {
        val out = File("build/looks/shutter").apply { mkdirs() }
        val golden = System.getenv("SHUTTER_GOLDEN")?.let(::File)
        val seen = HashSet<Int>()
        for (style in ShutterStyle.entries) for ((name, set) in states) {
            val shot = draw(style, ShutterState().apply(set))
            val file = style.name.lowercase() + "-" + name + ".png"
            out.resolve(file).outputStream().use { shot.compress(Bitmap.CompressFormat.PNG, 100, it) }
            val pixels = IntArray(184 * 184).also { shot.getPixels(it, 0, 184, 0, 0, 184, 184) }
            // Paper has no ripple.
            if (file != "petals-wave.png") assertTrue("$file looks like another", seen.add(pixels.contentHashCode()))
            for (y in 0 until 184 step 2) for (x in 0 until 184 step 2) {
                if (hypot(x - 91.5f, y - 91.5f) > 94) assertEquals("$file outside the button", 0xFF111111.toInt(), pixels[y * 184 + x])
            }
            if (golden != null) {
                val want = IntArray(184 * 184).also { BitmapFactory.decodeFile(golden.resolve(file).path).getPixels(it, 0, 184, 0, 0, 184, 184) }
                val off = pixels.indices.sumOf { i -> (0..16 step 8).sumOf { abs((pixels[i] shr it and 255) - (want[i] shr it and 255)) } } / (pixels.size * 3f)
                println("SHUTTER $file off by $off")
                assertTrue("$file is off by $off", off < 3f)
            }
        }
    }

    @Test
    fun `the number turns with the words`() {
        fun lit(bitmap: Bitmap) = (0 until 184).flatMap { y -> (0 until 184).filter { bitmap.getPixel(it, y) == 0xFFFFD60A.toInt() }.map { it to y } }.toSet()
        val upright = lit(draw(ShutterStyle.DOTS, ShutterState().apply { found = 1f; n = 4 }))
        val turned = lit(draw(ShutterStyle.DOTS, ShutterState().apply { found = 1f; n = 4 }, turns = 1))
        // Words on a phone turned clockwise are drawn a quarter turn back.
        val expected = upright.map { (x, y) -> y to 183 - x }.toSet()
        assertTrue("${(turned intersect expected).size} of ${expected.size}", (turned intersect expected).size > expected.size * 0.97)
    }

    @Test
    fun `a photo shuts it and lets it go, and a hold fills the ring at half a second`() {
        val motion = ShutterMotion()
        fun play(seconds: Float, still: Boolean = false): Boolean {
            var busy = false
            repeat((seconds * 60).toInt()) { busy = motion.step(1 / 60f, still) }
            return busy
        }
        motion.press(true)
        play(0.1f)
        assertEquals(0f, motion.state.hold, 0f)
        play(0.42f)
        assertEquals(1f, motion.state.hold, 0.01f)
        motion.press(false)
        motion.snap()
        play(0.15f)
        assertEquals(1f, motion.state.snap, 0f)
        assertTrue(!play(1.5f) && motion.state.snap == 0f && motion.state.wave == -1f && motion.state.press == 0f)

        motion.aimAt(1f, 0f, 0f)
        play(1f)
        motion.snap(auto = true)
        motion.noAim()
        play(0.5f)
        assertEquals("yellow for a moment", 1f, motion.state.lock, 0.01f)
        play(2f)
        assertEquals(0f, motion.state.lock, 0f)

        motion.snap()
        play(0.1f, still = true)
        assertTrue(motion.state.snap == 1f && motion.state.wave == -1f && motion.state.t == ShutterState.REST_T)
    }
}
