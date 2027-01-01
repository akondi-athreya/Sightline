package app.sightline.feature_develop

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.sightline.edit.Knob
import app.sightline.edit.Look
import app.sightline.edit.PhotoEdit

/** The edit being made, and the steps back to where it started. One drag of a slider is one step. */
internal class EditHistory(private val saved: PhotoEdit) {
    var now by mutableStateOf(saved)
        private set
    private val before = mutableStateListOf<PhotoEdit>()
    private var dragging: Knob? = null

    val canUndo: Boolean get() = before.isNotEmpty()
    val changed: Boolean get() = now != saved

    fun choose(look: Look) = step(now.copy(look = look))

    fun turn(knob: Knob, value: Float) {
        if (dragging == knob) now = now.with(knob, value) else step(now.with(knob, value))
        dragging = knob
    }

    fun turned() {
        dragging = null
    }

    fun undo() {
        dragging = null
        before.removeLastOrNull()?.let { now = it }
    }

    private fun step(next: PhotoEdit) {
        dragging = null
        if (next == now) return
        before.add(now)
        if (before.size > 100) before.removeAt(0)
        now = next
    }
}
