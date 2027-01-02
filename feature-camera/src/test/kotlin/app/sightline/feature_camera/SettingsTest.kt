package app.sightline.feature_camera

import androidx.camera.core.ImageCapture
import app.sightline.coach.loop.FrameShape
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SettingsTest {
    @Test
    fun `choices are still there the next time`() {
        val app = RuntimeEnvironment.getApplication()
        Settings(app).apply {
            assertNull(shape)
            grid = true
            flash = ImageCapture.FLASH_MODE_AUTO
            shape = FrameShape.SQUARE
        }
        val next = Settings(app)
        assertTrue(next.grid)
        assertEquals(ImageCapture.FLASH_MODE_AUTO, next.flash)
        assertEquals(FrameShape.SQUARE, next.shape)
        next.shape = null
        assertNull(Settings(app).shape)
    }
}
