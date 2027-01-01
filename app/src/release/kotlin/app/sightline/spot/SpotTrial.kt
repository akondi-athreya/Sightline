package app.sightline.spot

import androidx.compose.runtime.Composable
import app.sightline.feature_camera.LoopDriver
import app.sightline.feature_camera.MoreItem

/** A trial that only test builds have. See the debug source set. */
object SpotTrial {
    val isOpen: Boolean get() = false

    fun moreItem(from: LoopDriver): MoreItem? = null

    @Composable
    fun Screen() = Unit
}
