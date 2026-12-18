package app.sightline.feature_develop

import app.sightline.edit.recipe.ColorRecipe
import app.sightline.edit.recipe.CropRecipe
import app.sightline.edit.recipe.EditRecipe
import app.sightline.edit.recipe.EffectsRecipe
import app.sightline.edit.recipe.FrameRecipe
import app.sightline.edit.recipe.LightRecipe
import app.sightline.edit.recipe.LookRecipe

/**
 * The five panels of the develop screen, in the order the tool strip draws them.
 *
 * WHY AN ENUM WITH THE LABEL ATTACHED: the strip, the slider panel and the accessibility description
 * all need the same word for the same tool. Keeping the label here means a rename is one edit and the
 * three cannot drift apart. The enum order is also the strip order, so there is no second list to
 * keep in sync when a sixth tool arrives.
 */
enum class Tool(val label: String) {
    LIGHT("Light"),
    COLOR("Color"),
    EFFECTS("Effects"),
    LOOKS("Looks"),
    FRAME("Frame"),
}

/**
 * The nine tone sliders of the Light panel, as a nameable handle on one field of [LightRecipe].
 *
 * WHY THIS EXISTS AT ALL: the panel draws nine identical rows that differ only in which field they
 * read and write. Without this enum the difference would have to live in nine copies of a lambda,
 * and a copy-paste slip in one of them (exposure's row writing contrast) would be invisible in
 * review and would ship. Here the field is data, so [read] and [write] are the single place a field
 * is named, and a test can walk the enum and assert that every field round-trips.
 *
 * [write] uses `copy` rather than constructing a [LightRecipe] from scratch: the other eight values
 * must survive a change to the ninth, which is exactly the property that a positional constructor
 * call gets wrong the day a field is added.
 */
enum class LightField(val label: String) {
    EXPOSURE("Exposure"),
    CONTRAST("Contrast"),
    HIGHLIGHTS("Highlights"),
    SHADOWS("Shadows"),
    WHITES("Whites"),
    BLACKS("Blacks"),
    FADE("Fade"),
    TEMPERATURE("Temperature"),
    TINT("Tint");

    /** The current value of this field in [light]. */
    fun read(light: LightRecipe): Float = when (this) {
        EXPOSURE -> light.exposure
        CONTRAST -> light.contrast
        HIGHLIGHTS -> light.highlights
        SHADOWS -> light.shadows
        WHITES -> light.whites
        BLACKS -> light.blacks
        FADE -> light.fade
        TEMPERATURE -> light.temperature
        TINT -> light.tint
    }

    /** A copy of [light] with this field replaced by [value], every other field untouched. */
    fun write(light: LightRecipe, value: Float): LightRecipe = when (this) {
        EXPOSURE -> light.copy(exposure = value)
        CONTRAST -> light.copy(contrast = value)
        HIGHLIGHTS -> light.copy(highlights = value)
        SHADOWS -> light.copy(shadows = value)
        WHITES -> light.copy(whites = value)
        BLACKS -> light.copy(blacks = value)
        FADE -> light.copy(fade = value)
        TEMPERATURE -> light.copy(temperature = value)
        TINT -> light.copy(tint = value)
    }
}

/**
 * One edit the user can make, expressed as a function from recipe to recipe.
 *
 * WHY A FUNCTION AND NOT A SETTER: [DevelopState] never needs to know what a change means. It stores
 * the recipe before the change, hands the current recipe to [applyTo], and stores the result. That
 * is the whole undo mechanism, and it stays correct for controls that do not exist yet - a curve
 * point drag, a crop handle, a look pick - without DevelopState growing a branch per tool.
 *
 * WHY [coalesceKey]: a slider drag emits one change per frame. Every one of those changes is real
 * (the picture must follow the finger) but only the *first* deserves an undo entry, so the state
 * holder needs a way to tell "the next frame of the same gesture" from "a new action". The key is
 * that way: changes carrying the same key inside one gesture collapse into a single undo entry.
 * A null key means "this change never coalesces", which is the right answer for anything discrete
 * (reset, a look pick) where every application is a separate thing the user did.
 */
interface RecipeChange {
    /** Identifies a run of changes that belong to one gesture. Null means never coalesce. */
    val coalesceKey: String?
        get() = null

    /** Returns [recipe] with this change applied. Must be pure: same input, same output. */
    fun applyTo(recipe: EditRecipe): EditRecipe
}

/**
 * Moves one Light slider.
 *
 * The key is per field, not per panel, so that two different sliders can never be collapsed into one
 * another even if a future input device manages to drive both at once.
 */
data class LightChange(
    val field: LightField,
    val value: Float,
) : RecipeChange {

    // An initialiser rather than a getter: inside an accessor body `field` is the soft keyword for
    // the property's own backing field, so `get() = "light." + field.name` would silently refer to
    // this property instead of the constructor parameter and never compile.
    override val coalesceKey: String = "light." + field.name

    override fun applyTo(recipe: EditRecipe): EditRecipe =
        recipe.copy(light = field.write(recipe.light, value))
}

/**
 * Returns every *edit* section to its identity, keeping [EditRecipe.meta].
 *
 * WHY META SURVIVES: metadata describes the photograph (when it was taken, with what), not what the
 * user did to it. Wiping it would empty the date stamp's source and lose the shot's provenance to
 * an action the user reads as "remove my adjustments". `version` is likewise kept, because it
 * describes the file format, and a reset must not make a v1 recipe claim to be something else.
 *
 * The key is null: a reset is one discrete action and every press of it is its own undo entry.
 */
object ResetChange : RecipeChange {

    override fun applyTo(recipe: EditRecipe): EditRecipe = recipe.copy(
        crop = CropRecipe(),
        look = LookRecipe(),
        light = LightRecipe(),
        color = ColorRecipe(),
        effects = EffectsRecipe(),
        frame = FrameRecipe(),
    )
}

/**
 * Everything the screen needs to draw, as one immutable value.
 *
 * WHY A SNAPSHOT AND NOT THE LIVE STATE OBJECT: Compose can only skip work when it can tell that a
 * value did not change. A snapshot is a data class, so equality is structural and a screen that is
 * handed the same snapshot twice does no work. It also gives the screen exactly one thing to read,
 * which is what keeps the recipe the single source of truth - there is no second copy of a value
 * anywhere in the UI to drift out of step with the model.
 */
data class DevelopUiState(
    val recipe: EditRecipe,
    val tool: Tool,
    val canUndo: Boolean,
    val canRedo: Boolean,
)

/**
 * The develop screen's state holder: the recipe, the selected tool, and the undo history.
 *
 * WHY THIS IS PLAIN KOTLIN: the two things most likely to be wrong in an editor are the undo
 * semantics and the drag coalescing, and both are pure logic. Keeping them in a class with no
 * Android, no Compose and no coroutines means they can be compiled and run on a laptop in
 * milliseconds (see `DevelopStateTest`), so the behaviour that is hardest to check by hand on a
 * phone is the behaviour that is checked on every build. The screen gets a snapshot through
 * [onChange]; nothing here knows a `Uri`, a `Slider` or a `Modifier` exists.
 *
 * THE RECIPE IS THE ONLY SOURCE OF TRUTH. There is no `var exposure: Float` here and none in the UI:
 * a slider's position is read out of [recipe] every time it is drawn, so the picture, the undo stack
 * and the sliders cannot disagree. A parallel copy of a value is how editors end up showing a
 * slider at +0.3 while the saved file says +0.15.
 *
 * WHY THE HISTORY IS BOUNDED ([historyLimit], default [DEFAULT_HISTORY_LIMIT]). Undo entries are
 * whole [EditRecipe] values. A recipe is small (a few hundred bytes of floats and strings), but the
 * stack is unbounded in time: a user who edits for an hour, or a process that keeps a develop screen
 * alive in the back stack, would grow it without limit, and the growth is invisible until the app
 * is killed for memory. 50 entries is far more than anyone reaches for (people undo two or three
 * steps, not thirty) while capping the cost at 50 small immutable objects. The trade-off is explicit
 * and worth stating: past 50 steps the oldest entry is dropped, so a long session cannot be undone
 * all the way back to the original photo. That is the intended behaviour - an editor that promises
 * infinite undo and then dies of memory has given the user less, not more.
 *
 * WHY DRAGS COALESCE, AND HOW. A slider drag emits a change per frame: at 60 Hz a two-second drag is
 * about 120 changes. Without coalescing, each becomes an undo entry, so one drag fills the whole
 * history and "undo" becomes "step back one frame at a time" - unusable, and it silently evicts
 * everything the user did before the drag. The fix is to treat a *gesture* as the unit of undo:
 * [beginGesture] opens one, every [apply] inside it shares an undo entry, and [commitGesture] closes
 * it. The [RecipeChange.coalesceKey] guards the edges: a change whose key differs from the key that
 * opened the gesture (a second control moving, a discrete action) starts a new entry rather than
 * being swallowed by the open one.
 *
 * WHAT A MISSED [commitGesture] COSTS. Compose reports a slider's drag end through
 * `onValueChangeFinished`, which may not arrive if the pointer is cancelled - a system gesture
 * steals the touch, the screen is destroyed mid-drag. The history cannot be corrupted by that:
 * [undo], [redo] and [reset] all close an open gesture first, and [beginGesture] on an already-open
 * gesture restarts it rather than nesting a second one. The residual cost is bounded and worth
 * naming rather than hiding: if the commit never arrives and that control is then dragged again
 * without its own start being reported, the second drag continues the first drag's entry, so two
 * drags collapse into one undo step. That is a coalescing excess - one press of undo goes back
 * slightly too far - not a lost edit, and not a jump to a recipe the user never saw. The
 * alternative, a timer that guesses when a drag ended, would make the undo history depend on
 * wall-clock time: worse, and untestable.
 *
 * NOT UNDOABLE, DELIBERATELY: [selectTool]. Which panel is showing is navigation, not an edit; a
 * user who taps Color and then presses undo expects their exposure change to come back, not for the
 * panel to switch. It is still part of the snapshot so the strip redraws.
 */
class DevelopState(
    initialRecipe: EditRecipe = EditRecipe(),
    private val historyLimit: Int = DEFAULT_HISTORY_LIMIT,
) {

    init {
        require(historyLimit > 0) {
            "historyLimit must be at least 1, was $historyLimit"
        }
    }

    private val undoStack = ArrayDeque<EditRecipe>()
    private val redoStack = ArrayDeque<EditRecipe>()

    /**
     * True while a gesture is open. Set by [beginGesture], cleared by [commitGesture], and also
     * cleared by [undo]/[redo] so an undo in the middle of a drag cannot leave a half-open gesture
     * that the next drag would extend.
     */
    private var gestureOpen: Boolean = false

    /** The key of the change that opened the current undo entry, or null if it had none. */
    private var gestureKey: String? = null

    /**
     * True once the open gesture has pushed its undo entry. The entry is pushed by the first change
     * of the gesture, not by [beginGesture], so a gesture that never moves anything (a tap on a
     * slider that lands exactly where it already was, a drag that is cancelled before the first
     * move) costs no undo entry at all.
     */
    private var gestureRecorded: Boolean = false

    /** The current edit state. Replaced, never mutated, so a snapshot taken earlier stays valid. */
    var recipe: EditRecipe = initialRecipe
        private set

    /** Which panel is showing. Not part of the undo history; see the class KDoc. */
    var tool: Tool = Tool.LIGHT
        private set

    /**
     * Called with a fresh [DevelopUiState] after every change.
     *
     * A callback rather than a `StateFlow` because it keeps this class free of coroutines and of a
     * lifecycle it would have to own. The screen assigns it inside a `DisposableEffect` and clears
     * it there too, so a screen that leaves composition cannot be updated by a stale state holder.
     * It is called synchronously on the caller's thread - the UI thread during a drag - because the
     * slider must move in the same frame as the finger.
     */
    var onChange: ((DevelopUiState) -> Unit)? = null

    /** True when there is something to undo. Drives the disabled state of the undo button. */
    val canUndo: Boolean
        get() = undoStack.isNotEmpty()

    /** True when there is something to redo. Drives the disabled state of the redo button. */
    val canRedo: Boolean
        get() = redoStack.isNotEmpty()

    /** Number of entries that can still be undone. Exposed for tests and for debugging. */
    val undoDepth: Int
        get() = undoStack.size

    /** Number of entries that can still be redone. Exposed for tests and for debugging. */
    val redoDepth: Int
        get() = redoStack.size

    /** The current snapshot, equal by value to the last one passed to [onChange]. */
    val ui: DevelopUiState
        get() = DevelopUiState(recipe = recipe, tool = tool, canUndo = canUndo, canRedo = canRedo)

    /**
     * Switches the visible panel. Not undoable, and a no-op when the tool is already selected, so
     * re-tapping the selected tool does not churn the composition.
     */
    fun selectTool(next: Tool) {
        if (next == tool) return
        tool = next
        publish()
    }

    /**
     * Opens a gesture: every [apply] from now until [commitGesture] shares one undo entry.
     *
     * Calling this while a gesture is already open simply restarts it. That is what makes a lost
     * [commitGesture] harmless (see the class KDoc) and it means the caller never has to track
     * whether a gesture is open - the screen can call this on every drag start unconditionally.
     */
    fun beginGesture() {
        gestureOpen = true
        gestureKey = null
        gestureRecorded = false
    }

    /**
     * Closes the gesture opened by [beginGesture], so the next change starts a new undo entry.
     *
     * Safe to call when no gesture is open, which is what lets the screen call it from
     * `onValueChangeFinished` without knowing whether a drag actually happened.
     */
    fun commitGesture() {
        gestureOpen = false
        gestureKey = null
        gestureRecorded = false
    }

    /**
     * Applies [change] and records it for undo.
     *
     * The previous recipe goes onto the undo stack, the redo stack is cleared (a new branch of
     * history invalidates the old one - keeping it would let redo jump to a recipe that never
     * followed from the one on screen), and the new recipe becomes current.
     *
     * Inside a gesture the previous recipe is pushed only once, by the first change: see the class
     * KDoc for why a drag must not produce one entry per frame.
     */
    fun apply(change: RecipeChange) {
        val previous = recipe
        val key = change.coalesceKey
        val continuesGesture = gestureOpen && gestureRecorded && key != null && key == gestureKey
        if (!continuesGesture) {
            pushUndo(previous)
            redoStack.clear()
            if (gestureOpen) {
                gestureRecorded = true
                gestureKey = key
            }
        }
        recipe = change.applyTo(previous)
        publish()
    }

    /**
     * Steps back one entry. A no-op at the bottom of the stack, so a disabled-looking button and a
     * tapped button agree: the caller does not have to gate the call on [canUndo].
     *
     * Closes any open gesture first, because undoing mid-drag must not leave a gesture whose entry
     * has already been popped - the next frame of that drag would then extend the *previous*
     * entry's boundary and merge two unrelated actions.
     */
    fun undo() {
        commitGesture()
        val previous = undoStack.removeLastOrNull() ?: return
        pushRedo(recipe)
        recipe = previous
        publish()
    }

    /**
     * Steps forward one entry, undoing an [undo]. A no-op at the top of the stack.
     *
     * Symmetric with [undo], including the gesture close: redo mid-drag has the same hazard.
     */
    fun redo() {
        commitGesture()
        val next = redoStack.removeLastOrNull() ?: return
        pushUndo(recipe)
        recipe = next
        publish()
    }

    /**
     * Returns to the identity recipe as one undoable action, so a mis-tap on reset is recoverable
     * with the undo button the user already knows.
     */
    fun reset() {
        apply(ResetChange)
    }

    private fun pushUndo(entry: EditRecipe) {
        undoStack.addLast(entry)
        while (undoStack.size > historyLimit) {
            undoStack.removeFirst()
        }
    }

    private fun pushRedo(entry: EditRecipe) {
        redoStack.addLast(entry)
        while (redoStack.size > historyLimit) {
            redoStack.removeFirst()
        }
    }

    private fun publish() {
        onChange?.invoke(ui)
    }

    companion object {
        /**
         * How many undo entries are kept.
         *
         * Chosen against the two costs: memory (50 immutable recipes is tens of kilobytes, so it is
         * not the binding constraint) and reachability (a user who has made 50 edits and wants to go
         * back further than that is re-editing, not undoing). See the class KDoc for the trade-off
         * this makes explicit.
         */
        const val DEFAULT_HISTORY_LIMIT: Int = 50
    }
}
