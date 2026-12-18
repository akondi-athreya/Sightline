package app.sightline.core_ui.theme

import androidx.compose.ui.unit.dp

/** Spacing scale. Everything in the app is a multiple of 4. */
object Space {
    val xs = 4.dp
    val sm = 8.dp
    val md = 12.dp
    val lg = 16.dp
    val xl = 24.dp
    val xxl = 32.dp
}

object Radius {
    val sm = 6.dp
    val md = 12.dp
    val lg = 20.dp
    val pill = 999.dp
}

/** Minimum interactive size. Never go below: one-handed use, outdoors, in a hurry. */
val MinTouchTarget = 48.dp
