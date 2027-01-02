package app.sightline.feature_camera

import android.content.Context
import androidx.camera.core.ImageCapture
import app.sightline.coach.loop.FrameShape

/** What the user chose under "More". Kept when the app is closed. */
internal class Settings(context: Context) {
    private val kept = context.getSharedPreferences("camera-settings", Context.MODE_PRIVATE)

    var grid: Boolean
        get() = kept.getBoolean("grid", false)
        set(on) = kept.edit().putBoolean("grid", on).apply()

    var flash: Int
        get() = kept.getInt("flash", ImageCapture.FLASH_MODE_OFF).takeIf { it in FLASH_MODES } ?: ImageCapture.FLASH_MODE_OFF
        set(mode) = kept.edit().putInt("flash", mode).apply()

    /** Show a circle on the floor where a photo would be better from. */
    var standHere: Boolean
        get() = kept.getBoolean("stand-here", true)
        set(on) = kept.edit().putBoolean("stand-here", on).apply()

    var shutter: ShutterStyle
        get() = kept.getString("shutter", null).let { name -> ShutterStyle.entries.firstOrNull { it.name == name } ?: ShutterStyle.PETALS }
        set(style) = kept.edit().putString("shutter", style.name).apply()

    /** Null is Auto. */
    var shape: FrameShape?
        get() = kept.getString("shape", null).let { name -> FrameShape.entries.firstOrNull { it.name == name } }
        set(shape) = kept.edit().putString("shape", shape?.name).apply()

    private companion object {
        val FLASH_MODES = listOf(ImageCapture.FLASH_MODE_OFF, ImageCapture.FLASH_MODE_AUTO, ImageCapture.FLASH_MODE_ON)
    }
}
