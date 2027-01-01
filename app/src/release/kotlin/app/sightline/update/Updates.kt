package app.sightline.update

import androidx.compose.runtime.Composable
import app.sightline.feature_camera.MoreItem

/** The store updates a release build. See the debug source set for the real one. */
object Updates {
    val isShowing: Boolean get() = false

    fun moreItem(): MoreItem? = null

    @Composable
    fun Popup() = Unit
}
