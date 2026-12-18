package app.sightline.feature_develop.panels

import app.sightline.edit.recipe.DateStamp
import app.sightline.edit.recipe.EditRecipe
import app.sightline.edit.recipe.EffectsRecipe
import app.sightline.edit.recipe.FrameRecipe
import app.sightline.edit.recipe.GlowEffect
import app.sightline.edit.recipe.GrainEffect
import app.sightline.edit.recipe.HalationEffect
import app.sightline.edit.recipe.LeakEffect
import app.sightline.edit.recipe.LookRecipe
import app.sightline.edit.recipe.MotionEffect
import app.sightline.edit.recipe.TextureEffect
import app.sightline.edit.recipe.VignetteEffect
import app.sightline.feature_develop.DevelopState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The tests for the wiring that can be tested without a device.
 *
 * WHY THESE AND NOT SCREENSHOT TESTS. The develop panels cannot be compiled here without the Android
 * and Compose toolchains, so nothing in them can be run. What *can* be run is the half of the wiring
 * that is pure Kotlin and that is also the half most likely to be wrong: the undo-coalescing key of
 * every control, and whether a change writes exactly one field. A duplicated key is invisible on
 * screen - the panel looks and behaves correctly until the day two sliders are dragged inside one
 * gesture and undo jumps back over an edit - so it needs a test rather than an eye.
 *
 * The fixtures below deliberately give every field a *distinct* value. A fixture with two fields at
 * the same number cannot tell "the change wrote the right field" from "the change wrote the wrong
 * field with the same value", which is precisely the copy-paste bug these tests exist to catch.
 */
class ChangeFactoryTest {

    /** An effects block where no two fields share a value. */
    private val distinctEffects = EffectsRecipe(
        grain = GrainEffect(amount = 0.11f, size = 0.22f, seed = 7),
        halation = HalationEffect(amount = 0.33f, radius = 0.44f, threshold = 0.55f),
        glow = GlowEffect(amount = 0.66f, radius = 0.77f),
        leak = LeakEffect(amount = 0.12f, hue = 0.34f, seed = 56),
        scratches = TextureEffect(amount = 0.78f, seed = 9),
        dust = TextureEffect(amount = 0.89f, seed = 10),
        motion = MotionEffect(amount = 0.13f, angle = 0.24f, length = 0.35f),
        vignette = VignetteEffect(amount = 0.46f, radius = 0.57f, feather = 0.68f),
    )

    /** A recipe with every section this factory can touch set away from its default. */
    private val baseRecipe = EditRecipe(
        effects = distinctEffects,
        look = LookRecipe(id = "relic", strength = 0.4f),
        frame = FrameRecipe(
            id = "paper",
            margin = 0.09f,
            dateStamp = DateStamp(enabled = true, font = "mono", format = "yyyy-MM-dd"),
        ),
    )

    /**
     * Every effect slider has its own key.
     *
     * This is the property that stops a grain drag from being merged into a halation drag: the state
     * holder only continues an undo entry when the key matches the one that opened the gesture.
     */
    @Test
    fun everyEffectControlHasAUniqueCoalesceKey() {
        val keys = EffectAmount.entries.map { control -> control.coalesceKey }

        assertEquals(
            "one key per effect control",
            EffectAmount.entries.size,
            keys.size,
        )
        assertEquals("effect coalescing keys must all differ", keys.size, keys.toSet().size)
        keys.forEach { key ->
            assertTrue(
                "effect key '$key' should be namespaced under 'effects.'",
                key.startsWith("effects."),
            )
        }
    }

    /**
     * The factory's published key set is exactly the set the panels can emit.
     *
     * Asserted against keys derived from the enums rather than against a hand-written list, so a new
     * control that forgets to add itself to [ChangeFactory.coalescingKeys] fails here instead of
     * shipping with a key the factory never reports.
     */
    @Test
    fun factoryPublishesEveryCoalescingKeyExactlyOnce() {
        val expected = buildSet {
            EffectAmount.entries.forEach { control -> add(control.coalesceKey) }
            add(LookStrengthKey)
            add(FrameMarginKey)
        }

        assertEquals("the whole set of coalescing keys", expected, ChangeFactory.coalescingKeys)
        assertEquals(
            "every key must be distinct across all panels",
            ChangeFactory.coalescingKeys.size,
            ChangeFactory.coalescingKeys.toList().distinct().size,
        )
        assertEquals("eight effects, look strength and frame margin", 10, ChangeFactory.coalescingKeys.size)
    }

    /**
     * A discrete action never coalesces.
     *
     * A null key is the state holder's instruction to push a new undo entry even in the middle of an
     * open gesture. A look pick that carried a key would be swallowed by a preceding strength drag,
     * and one press of undo would then restore the strength while keeping the look.
     */
    @Test
    fun discreteChangesDoNotCoalesce() {
        assertNull("a look pick is one action", ChangeFactory.look("mono").coalesceKey)
        assertNull("a frame pick is one action", ChangeFactory.frameStyle("black").coalesceKey)
        assertNull("the date toggle is one action", ChangeFactory.dateStampEnabled(false).coalesceKey)
        assertNull("a format pick is one action", ChangeFactory.dateStampFormat("dd.MM.yyyy").coalesceKey)
    }

    /**
     * An effect change writes its own field and nothing else.
     *
     * Checked three ways: the target reads back the new value; every other control still reads its
     * original value; and every sub-parameter the panel does not expose, plus every other recipe
     * section, is byte-for-byte unchanged. The third check is what catches a `copy` that replaces a
     * whole effect instead of one field of it - which would silently reset halation's threshold the
     * first time the user touched its amount.
     */
    @Test
    fun effectChangeTouchesOnlyItsOwnField() {
        EffectAmount.entries.forEach { control ->
            val after = ChangeFactory.effect(control, 0.97f).applyTo(baseRecipe)

            assertEquals(
                "$control should read back the value it was given",
                0.97f,
                control.read(after.effects),
                0f,
            )

            EffectAmount.entries.forEach { other ->
                if (other == control) return@forEach
                assertEquals(
                    "$control must not move $other",
                    other.read(distinctEffects),
                    other.read(after.effects),
                    0f,
                )
            }

            assertEquals("grain seed", 7, after.effects.grain.seed)
            assertEquals("halation radius", 0.44f, after.effects.halation.radius, 0f)
            assertEquals("halation threshold", 0.55f, after.effects.halation.threshold, 0f)
            assertEquals("glow radius", 0.77f, after.effects.glow.radius, 0f)
            assertEquals("leak hue", 0.34f, after.effects.leak.hue, 0f)
            assertEquals("leak seed", 56, after.effects.leak.seed)
            assertEquals("scratches seed", 9, after.effects.scratches.seed)
            assertEquals("dust seed", 10, after.effects.dust.seed)
            assertEquals("motion amount", 0.13f, after.effects.motion.amount, 0f)
            assertEquals("motion angle", 0.24f, after.effects.motion.angle, 0f)
            assertEquals("motion length", 0.35f, after.effects.motion.length, 0f)
            assertEquals("vignette radius", 0.57f, after.effects.vignette.radius, 0f)
            assertEquals("vignette feather", 0.68f, after.effects.vignette.feather, 0f)

            assertEquals("$control must not touch the light block", baseRecipe.light, after.light)
            assertEquals("$control must not touch the color block", baseRecipe.color, after.color)
            assertEquals("$control must not touch the look block", baseRecipe.look, after.look)
            assertEquals("$control must not touch the frame block", baseRecipe.frame, after.frame)
            assertEquals("$control must not touch the crop block", baseRecipe.crop, after.crop)
            assertEquals("$control must not touch the metadata", baseRecipe.meta, after.meta)
            assertEquals("$control must not touch the version", baseRecipe.version, after.version)
        }
    }

    /** The look strength and the look id each write their own field of `LookRecipe`. */
    @Test
    fun lookChangesTouchOnlyTheirOwnField() {
        val strengthChanged = ChangeFactory.lookStrength(0.85f).applyTo(baseRecipe)
        assertEquals(0.85f, strengthChanged.look.strength, 0f)
        assertEquals("picking a strength must keep the look", "relic", strengthChanged.look.id)

        val idChanged = ChangeFactory.look(LookCatalog.NoneId).applyTo(baseRecipe)
        assertEquals(LookCatalog.NoneId, idChanged.look.id)
        assertEquals("picking a look must keep its strength", 0.4f, idChanged.look.strength, 0f)

        assertEquals(baseRecipe.effects, strengthChanged.effects)
        assertEquals(baseRecipe.frame, strengthChanged.frame)
        assertEquals(baseRecipe.effects, idChanged.effects)
        assertEquals(baseRecipe.frame, idChanged.frame)
    }

    /** Margin, style, toggle and format each write one field of `FrameRecipe`. */
    @Test
    fun frameChangesTouchOnlyTheirOwnField() {
        val marginChanged = ChangeFactory.frameMargin(0.15f).applyTo(baseRecipe)
        assertEquals(0.15f, marginChanged.frame.margin, 0f)
        assertEquals("moving the margin must keep the frame", "paper", marginChanged.frame.id)
        assertEquals(baseRecipe.frame.dateStamp, marginChanged.frame.dateStamp)

        val styleChanged = ChangeFactory.frameStyle("black").applyTo(baseRecipe)
        assertEquals("black", styleChanged.frame.id)
        assertEquals("picking a frame must keep the margin", 0.09f, styleChanged.frame.margin, 0f)
        assertEquals(
            "picking a frame must keep the date stamp",
            baseRecipe.frame.dateStamp,
            styleChanged.frame.dateStamp,
        )

        val disabled = ChangeFactory.dateStampEnabled(false).applyTo(baseRecipe)
        assertEquals(false, disabled.frame.dateStamp.enabled)
        assertEquals("the format survives the toggle", "yyyy-MM-dd", disabled.frame.dateStamp.format)
        assertEquals("the font survives the toggle", "mono", disabled.frame.dateStamp.font)

        val reformatted = ChangeFactory.dateStampFormat("dd.MM.yyyy").applyTo(baseRecipe)
        assertEquals("dd.MM.yyyy", reformatted.frame.dateStamp.format)
        assertEquals(true, reformatted.frame.dateStamp.enabled)
        assertEquals(0.09f, reformatted.frame.margin, 0f)
        assertEquals("paper", reformatted.frame.id)

        assertEquals(baseRecipe.look, marginChanged.look)
        assertEquals(baseRecipe.effects, styleChanged.effects)
    }

    /**
     * One drag on one slider is one undo entry.
     *
     * A 60 Hz drag emits a change per frame; if each became an undo entry, one flick of the grain
     * slider would fill the 50-entry history and evict everything the user did before it.
     */
    @Test
    fun oneDragOnOneControlIsOneUndoEntry() {
        val state = DevelopState(initialRecipe = baseRecipe)

        state.beginGesture()
        state.apply(ChangeFactory.effect(EffectAmount.GRAIN_AMOUNT, 0.2f))
        state.apply(ChangeFactory.effect(EffectAmount.GRAIN_AMOUNT, 0.5f))
        state.apply(ChangeFactory.effect(EffectAmount.GRAIN_AMOUNT, 0.8f))
        state.commitGesture()

        assertEquals("one drag, one entry", 1, state.undoDepth)
        assertEquals("the last frame wins", 0.8f, state.recipe.effects.grain.amount, 0f)

        state.undo()
        assertEquals(
            "undo returns to the value before the drag",
            0.11f,
            state.recipe.effects.grain.amount,
            0f,
        )
    }

    /**
     * A second control moving inside the same open gesture starts a new entry.
     *
     * This is the concrete failure a shared coalescing key would cause, so it is asserted directly
     * on the state holder rather than only on the key strings.
     */
    @Test
    fun twoControlsInOneGestureAreTwoUndoEntries() {
        val state = DevelopState(initialRecipe = baseRecipe)

        state.beginGesture()
        state.apply(ChangeFactory.effect(EffectAmount.GRAIN_AMOUNT, 0.5f))
        state.apply(ChangeFactory.effect(EffectAmount.HALATION_AMOUNT, 0.6f))
        state.commitGesture()

        assertEquals("a different key opens a new entry", 2, state.undoDepth)

        state.undo()
        assertEquals(
            "undo reverses only the halation drag, back to its pre-drag value",
            0.33f,
            state.recipe.effects.halation.amount,
            0f,
        )
        assertEquals("the grain drag survives", 0.5f, state.recipe.effects.grain.amount, 0f)
    }

    /**
     * A discrete pick inside an open gesture starts a new entry, and undo keeps it.
     *
     * A look pick applied mid-drag must not be folded into the drag: undo has to restore a state the
     * user actually saw, which means the look stays and only the strength goes back.
     */
    @Test
    fun aLookPickInsideADragIsItsOwnUndoEntry() {
        val state = DevelopState(initialRecipe = baseRecipe)

        state.beginGesture()
        state.apply(ChangeFactory.lookStrength(0.9f))
        state.apply(ChangeFactory.look("mono"))
        state.commitGesture()

        assertEquals(2, state.undoDepth)
        assertEquals("mono", state.recipe.look.id)

        state.undo()
        assertEquals("the look pick is undone", "relic", state.recipe.look.id)
        assertEquals("the strength drag survives", 0.9f, state.recipe.look.strength, 0f)
    }

    /** Every chip the two catalogs offer names a distinct id, so no two chips select one another. */
    @Test
    fun catalogIdsAreDistinct() {
        val lookIds = LookCatalog.looks.map { look -> look.id }
        assertEquals("look ids must be distinct", lookIds.size, lookIds.toSet().size)
        assertEquals("looks the product names, plus none", 5, lookIds.size)
        assertTrue(
            "none is in the catalog",
            lookIds.contains(LookCatalog.NoneId),
        )
        assertEquals("N1600", LookCatalog.labelFor("n1600"))
        assertEquals("an unknown id shows itself", "futurelook", LookCatalog.labelFor("futurelook"))
    }
}
