package app.sightline.feature_develop

import app.sightline.edit.recipe.EditRecipe
import app.sightline.edit.recipe.EffectsRecipe
import app.sightline.edit.recipe.LightRecipe
import app.sightline.edit.recipe.ShotMeta
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Tests for [DevelopState], runnable with nothing but a JDK: no Android, no Compose, no Robolectric.
 *
 * WHY THESE TESTS AND NOT SCREENSHOTS: the parts of the develop screen that are hardest to check by
 * hand on a device are undo and drag coalescing - you have to drag a slider, count what happened,
 * and remember what the value was two seconds ago. They are also pure logic, so they can be pinned
 * down here exactly, in milliseconds, on every build. The tests below are the specification of the
 * history semantics: one drag is one undo, a new change kills redo, the stack is bounded, and a
 * reset is recoverable.
 */
class DevelopStateTest {

    /**
     * A change to a *different* section of the recipe than the one the panel edits.
     *
     * It is defined here rather than in the main source on purpose: [RecipeChange] is the extension
     * point the Color, Effects, Looks and Frame panels will use, and this proves the state holder
     * really is change-agnostic. If [DevelopState] ever grew a `when (change)` over known types,
     * this test would stop compiling, which is exactly the warning we want.
     */
    private class RedPrimaryChange(private val value: Float) : RecipeChange {
        override val coalesceKey: String
            get() = "color.calibration.redPrimary"

        override fun applyTo(recipe: EditRecipe): EditRecipe = recipe.copy(
            color = recipe.color.copy(
                calibration = recipe.color.calibration.copy(redPrimary = value),
            ),
        )
    }

    private fun DevelopState.exposure(): Float = recipe.light.exposure

    @Test
    fun applyThenUndoRestoresTheOriginalRecipe() {
        val state = DevelopState()
        val original = state.recipe

        state.apply(LightChange(LightField.EXPOSURE, 0.15f))
        assertEquals(0.15f, state.exposure(), DELTA)
        assertNotEquals(original, state.recipe)
        assertTrue(state.canUndo)

        state.undo()
        assertEquals(original, state.recipe)
        assertFalse(state.canUndo)
        assertTrue(state.canRedo)
    }

    @Test
    fun undoThenRedoRestoresTheChange() {
        val state = DevelopState()
        state.apply(LightChange(LightField.CONTRAST, -0.20f))
        val edited = state.recipe

        state.undo()
        assertEquals(0f, state.recipe.light.contrast, DELTA)

        state.redo()
        assertEquals(edited, state.recipe)
        assertEquals(-0.20f, state.recipe.light.contrast, DELTA)
        assertFalse(state.canRedo)
    }

    @Test
    fun aNewChangeClearsRedo() {
        val state = DevelopState()
        state.apply(LightChange(LightField.EXPOSURE, 0.10f))
        state.apply(LightChange(LightField.EXPOSURE, 0.20f))
        state.undo()
        assertTrue(state.canRedo)

        state.apply(LightChange(LightField.SHADOWS, 0.30f))

        assertFalse("A new branch of history must invalidate the old one", state.canRedo)
        assertEquals(0, state.redoDepth)
    }

    @Test
    fun undoAtTheBottomIsANoOp() {
        val state = DevelopState()
        val original = state.recipe

        state.undo()
        state.undo()

        assertEquals(original, state.recipe)
        assertFalse(state.canUndo)
        assertFalse(state.canRedo)
    }

    @Test
    fun redoAtTheTopIsANoOp() {
        val state = DevelopState()
        state.apply(LightChange(LightField.WHITES, 0.40f))
        val edited = state.recipe

        state.redo()
        state.redo()

        assertEquals(edited, state.recipe)
        assertEquals(0.40f, state.recipe.light.whites, DELTA)
    }

    @Test
    fun theHistoryIsBoundedToTheLimit() {
        val state = DevelopState(historyLimit = 5)

        repeat(12) { step ->
            state.apply(LightChange(LightField.EXPOSURE, step / 100f))
        }

        assertEquals(5, state.undoDepth)
    }

    @Test
    fun theBoundDropsTheOldestEntryFirst() {
        val state = DevelopState(historyLimit = 3)

        // Five separate changes, each its own undo entry, against a limit of three.
        listOf(1f, 2f, 3f, 4f, 5f).forEach { value ->
            state.apply(LightChange(LightField.EXPOSURE, value))
        }
        assertEquals(3, state.undoDepth)

        state.undo()
        state.undo()
        state.undo()

        // The identity recipe is gone: the oldest surviving entry is the state before the third
        // change, i.e. exposure 2. This is the documented cost of the bound.
        assertEquals(2f, state.exposure(), DELTA)
        assertFalse(state.canUndo)
    }

    @Test
    fun aCoalescedDragOfTwoHundredStepsIsOneUndoEntry() {
        val state = DevelopState()
        val preDrag = state.recipe

        state.beginGesture()
        repeat(200) { step ->
            state.apply(LightChange(LightField.EXPOSURE, step / 200f))
        }
        state.commitGesture()

        assertEquals("A drag is one action, not one action per frame", 1, state.undoDepth)
        assertEquals(199 / 200f, state.exposure(), DELTA)

        state.undo()

        assertEquals("Undo must return to the value before the drag started", preDrag, state.recipe)
        assertEquals(0f, state.exposure(), DELTA)
        assertFalse(state.canUndo)
    }

    @Test
    fun twoSeparateDragsAreTwoUndoEntries() {
        val state = DevelopState()

        state.beginGesture()
        repeat(20) { step -> state.apply(LightChange(LightField.EXPOSURE, step / 100f)) }
        state.commitGesture()

        state.beginGesture()
        repeat(20) { step -> state.apply(LightChange(LightField.CONTRAST, step / 100f)) }
        state.commitGesture()

        assertEquals(2, state.undoDepth)

        state.undo()
        assertEquals("The contrast drag is undone first", 0f, state.recipe.light.contrast, DELTA)
        assertEquals("The exposure drag survives it", 19 / 100f, state.exposure(), DELTA)
    }

    @Test
    fun aDifferentFieldInsideOneGestureIsNotCoalesced() {
        val state = DevelopState()

        state.beginGesture()
        state.apply(LightChange(LightField.EXPOSURE, 0.5f))
        state.apply(LightChange(LightField.TINT, 0.5f))
        state.commitGesture()

        assertEquals("A different key starts a new entry", 2, state.undoDepth)
    }

    @Test
    fun aChangeWithoutAKeyIsNeverCoalesced() {
        val state = DevelopState()

        state.beginGesture()
        state.reset()
        state.reset()
        state.commitGesture()

        assertEquals(2, state.undoDepth)
    }

    @Test
    fun undoClosesAnOpenGesture() {
        val state = DevelopState()

        // A gesture whose commit never arrived: the pointer was cancelled mid-drag.
        state.beginGesture()
        state.apply(LightChange(LightField.EXPOSURE, 0.5f))
        state.apply(LightChange(LightField.EXPOSURE, 0.6f))
        assertEquals(1, state.undoDepth)

        state.undo()
        assertEquals(0f, state.exposure(), DELTA)
        assertFalse(state.canUndo)

        // The next change must be its own entry, not a continuation of the gesture that undo closed.
        state.apply(LightChange(LightField.EXPOSURE, 0.25f))
        assertEquals(1, state.undoDepth)

        state.undo()
        assertEquals(0f, state.exposure(), DELTA)
    }

    @Test
    fun resetIsUndoable() {
        val state = DevelopState()
        state.apply(LightChange(LightField.EXPOSURE, 0.75f))
        state.apply(LightChange(LightField.FADE, 0.5f))
        val edited = state.recipe

        state.reset()
        assertEquals(EditRecipe(), state.recipe)
        assertTrue(state.canUndo)

        state.undo()
        assertEquals(edited, state.recipe)
        assertEquals(0.75f, state.exposure(), DELTA)
        assertEquals(0.5f, state.recipe.light.fade, DELTA)
    }

    @Test
    fun resetKeepsTheShotMetadata() {
        val meta = ShotMeta(capturedAt = "2026-12-18T09:14:00Z", iso = 200, shutter = "1/125")
        val state = DevelopState(
            initialRecipe = EditRecipe(light = LightRecipe(exposure = 0.4f), meta = meta),
        )

        state.reset()

        assertEquals("Metadata describes the shot, not the edit", meta, state.recipe.meta)
        assertEquals(LightRecipe(), state.recipe.light)
    }

    @Test
    fun aLightChangeLeavesTheOtherSectionsAlone() {
        val state = DevelopState(
            initialRecipe = EditRecipe(effects = EffectsRecipe()),
        )
        val before = state.recipe

        state.apply(LightChange(LightField.BLACKS, -0.35f))

        assertEquals(before.color, state.recipe.color)
        assertEquals(before.effects, state.recipe.effects)
        assertEquals(before.look, state.recipe.look)
        assertEquals(before.frame, state.recipe.frame)
        assertEquals(before.crop, state.recipe.crop)
        assertEquals(before.meta, state.recipe.meta)
        assertEquals(-0.35f, state.recipe.light.blacks, DELTA)
    }

    @Test
    fun aColorChangeLeavesTheLightValuesAlone() {
        val state = DevelopState()
        state.apply(LightChange(LightField.EXPOSURE, 0.30f))
        state.apply(LightChange(LightField.HIGHLIGHTS, -0.10f))
        val lightBefore = state.recipe.light

        state.apply(RedPrimaryChange(0.8f))

        assertEquals(lightBefore, state.recipe.light)
        assertEquals(0.8f, state.recipe.color.calibration.redPrimary, DELTA)
    }

    @Test
    fun everyLightFieldRoundTripsThroughReadAndWrite() {
        LightField.entries.forEach { field ->
            val written = field.write(LightRecipe(), 0.42f)
            assertEquals("${field.label} must be readable back", 0.42f, field.read(written), DELTA)
        }
    }

    @Test
    fun writingOneLightFieldLeavesTheOtherEightUntouched() {
        val untouched = LightRecipe(
            exposure = 0.1f,
            contrast = 0.2f,
            highlights = 0.3f,
            shadows = 0.4f,
            whites = 0.5f,
            blacks = 0.6f,
            fade = 0.7f,
            temperature = 0.8f,
            tint = 0.9f,
        )

        LightField.entries.forEach { field ->
            val written = field.write(untouched, -1f)
            LightField.entries.forEach { other ->
                if (other != field) {
                    assertEquals(
                        "${field.label} must not disturb ${other.label}",
                        other.read(untouched),
                        other.read(written),
                        DELTA,
                    )
                }
            }
        }
    }

    @Test
    fun selectingAToolIsNotUndoable() {
        val state = DevelopState()
        state.apply(LightChange(LightField.EXPOSURE, 0.2f))
        val depthBefore = state.undoDepth

        state.selectTool(Tool.COLOR)

        assertEquals(Tool.COLOR, state.tool)
        assertEquals("Panel choice is navigation, not an edit", depthBefore, state.undoDepth)
    }

    @Test
    fun reselectingTheCurrentToolChangesNothing() {
        val state = DevelopState()
        var publishes = 0
        state.onChange = { publishes += 1 }

        state.selectTool(Tool.LIGHT)

        assertEquals(0, publishes)
    }

    @Test
    fun onChangeReceivesTheSnapshotAfterEveryChange() {
        val state = DevelopState()
        val snapshots = ArrayList<DevelopUiState>()
        state.onChange = { snapshot -> snapshots.add(snapshot) }

        state.apply(LightChange(LightField.EXPOSURE, 0.12f))
        state.undo()

        assertEquals(2, snapshots.size)
        assertTrue("The first snapshot has something to undo", snapshots[0].canUndo)
        assertTrue("After undo there is something to redo", snapshots[1].canRedo)
        assertEquals(0f, snapshots[1].recipe.light.exposure, DELTA)
        assertEquals(snapshots.last(), state.ui)
    }

    private companion object {
        /**
         * Tolerance for float comparisons.
         *
         * The values here are assigned and read back unchanged, so an exact comparison would pass;
         * the delta is present so that a future change to how values are stored (a clamp, a
         * quantisation to a slider step) fails a test with a readable message instead of pinning
         * the assertion to bit-identical floats.
         */
        const val DELTA = 1e-6f
    }
}
