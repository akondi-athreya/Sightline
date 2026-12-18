package app.sightline.edit.recipe

/**
 * The edit recipe: the complete, replayable description of what the user did to a shot.
 *
 * WHY IT IS SHAPED LIKE THIS
 * Nothing here is baked into pixels. The original photo plus this recipe is the whole truth, and every
 * render is `original + recipe -> bitmap`. That gives us non-destructive editing, undo for free, cheap
 * storage, and a format that can be replayed at any output resolution.
 *
 * WHY EVERY FIELD HAS A DEFAULT
 * Recipes outlive the code that wrote them. A file saved by an older build is missing keys we added
 * since, and a file saved by a newer build may contain keys we do not know. Rather than version-gate
 * every read, each field defaults to the identity of its operation: zero adjustment, unit crop, no
 * effect, neutral band. A missing or unreadable key therefore renders as "that edit was not applied",
 * which is a wrong-but-harmless picture, instead of a crash or a blank screen.
 *
 * All geometry is normalised 0..1 against the source image so a recipe is resolution independent.
 * All adjustment amounts are floats in a UI-defined range; the renderer clamps, the model does not,
 * because clamping here would silently destroy values when the UI range is widened later.
 */
data class EditRecipe(
    val version: Int = 1,
    val crop: CropRecipe = CropRecipe(),
    val look: LookRecipe = LookRecipe(),
    val light: LightRecipe = LightRecipe(),
    val color: ColorRecipe = ColorRecipe(),
    val effects: EffectsRecipe = EffectsRecipe(),
    val frame: FrameRecipe = FrameRecipe(),
    val meta: ShotMeta = ShotMeta()
)

/**
 * Geometry, in normalised source coordinates: [x],[y] is the top-left corner of the kept region and
 * [w],[h] its size, all 0..1. The defaults (0,0,1,1) mean "keep everything", so a recipe with no crop
 * section renders the full frame.
 *
 * [aspect] is kept as a label ("3:4", "1:1", "free") rather than a ratio number because it drives UI
 * state (which handle set is shown), not pixels; the actual pixels come from w/h. [rotationQuarterTurns]
 * is normalised to 0..3 by the renderer; storing it as a plain Int keeps the JSON simple.
 */
data class CropRecipe(
    val x: Float = 0f,
    val y: Float = 0f,
    val w: Float = 1f,
    val h: Float = 1f,
    val aspect: String = "3:4",
    val rotationQuarterTurns: Int = 0
)

/**
 * A named preset look (film stock, LUT bundle, ...) plus how much of it to apply.
 *
 * WHY AN ID AND NOT THE LOOK ITSELF: looks are code/assets that ship with the app and get tuned
 * between releases. Storing the id means an old recipe picks up the improved look instead of freezing
 * a stale copy, and the recipe file stays tiny. "none" with strength 1 is the identity, so an
 * untouched shot needs no special case anywhere.
 */
data class LookRecipe(
    val id: String = "none",
    val strength: Float = 1f
)

/**
 * Tone adjustments, all in a symmetric -1..1 range centred on 0.
 *
 * 0 is identity for every field, which is why the defaults are all zero: an absent light block must
 * render exactly as the original.
 *  [exposure]    overall brightness (stops-like curve, not a raw multiply)
 *  [contrast]    slope around mid grey
 *  [highlights]  bright-end recovery/boost
 *  [shadows]     dark-end lift/crush
 *  [whites]      white point
 *  [blacks]      black point
 *  [fade]        matte film lift of the black point
 *  [temperature] blue <-> yellow white balance
 *  [tint]        green <-> magenta white balance
 */
data class LightRecipe(
    val exposure: Float = 0f,
    val contrast: Float = 0f,
    val highlights: Float = 0f,
    val shadows: Float = 0f,
    val whites: Float = 0f,
    val blacks: Float = 0f,
    val fade: Float = 0f,
    val temperature: Float = 0f,
    val tint: Float = 0f
)

/** Colour work: per-hue-band mixing, tone curves, colour grading and camera calibration primaries. */
data class ColorRecipe(
    val hsl: HslMixer = HslMixer(),
    val curves: CurveSet = CurveSet(),
    val grading: Grading = Grading(),
    val calibration: Calibration = Calibration()
)

/**
 * One band of the HSL mixer. [h] shifts the hue, [s] and [l] scale saturation and luminance.
 *
 * All three default to 0 = "leave this hue alone", so an untouched band is indistinguishable from an
 * absent band, which is what lets the codec drop default bands from the file.
 */
data class HslBand(
    val h: Float = 0f,
    val s: Float = 0f,
    val l: Float = 0f
)

/**
 * The eight named hue bands of the HSL mixer.
 *
 * WHY NAMED FIELDS AND NOT A MAP: a map would let a typo'd or unknown band name enter the model and
 * silently do nothing, and would make the JSON key order depend on iteration order. Named fields give
 * compile-time safety, a fixed key order for deterministic encoding, and an obvious place for the
 * codec's per-band tolerance.
 */
data class HslMixer(
    val red: HslBand = HslBand(),
    val orange: HslBand = HslBand(),
    val yellow: HslBand = HslBand(),
    val green: HslBand = HslBand(),
    val aqua: HslBand = HslBand(),
    val blue: HslBand = HslBand(),
    val purple: HslBand = HslBand(),
    val magenta: HslBand = HslBand()
)

/** A single control point of a tone curve, both coordinates 0..1. */
data class CurvePoint(
    val x: Float,
    val y: Float
)

/**
 * Four tone curves: the composite RGB curve plus per-channel curves.
 *
 * The default is the identity curve [(0,0), (1,1)], not an empty list. An empty list would make the
 * renderer's behaviour depend on how it interprets "no points", whereas the two-point diagonal is
 * unambiguously a no-op. List order is significant and preserved exactly: the curve is interpolated
 * along the points as given, so sorting them on read would change the picture.
 *
 * The type permits an empty list, and the codec preserves one: a recipe whose curve list is empty
 * round-trips as empty rather than being "repaired" into the identity curve, while a recipe whose
 * curve key is simply missing still decodes to the identity curve above. "The user cleared this
 * curve" and "this file never mentioned this curve" are different states and stay different.
 */
data class CurveSet(
    val rgb: List<CurvePoint> = listOf(CurvePoint(0f, 0f), CurvePoint(1f, 1f)),
    val r: List<CurvePoint> = listOf(CurvePoint(0f, 0f), CurvePoint(1f, 1f)),
    val g: List<CurvePoint> = listOf(CurvePoint(0f, 0f), CurvePoint(1f, 1f)),
    val b: List<CurvePoint> = listOf(CurvePoint(0f, 0f), CurvePoint(1f, 1f))
)

/**
 * One grading band. [h] is a hue in 0..1, [s] saturation and [l] luminance, both 0..1 where 0 means
 * "no tint in this range". Separate shadows/midtones/highlights bands mirror how colourists work and
 * let one recipe produce a cool-shadow / warm-highlight split without touching the light block.
 */
data class GradeBand(
    val h: Float = 0f,
    val s: Float = 0f,
    val l: Float = 0f
)

/** Three-way colour grading. All bands default to zero strength, i.e. no tint. */
data class Grading(
    val shadows: GradeBand = GradeBand(),
    val midtones: GradeBand = GradeBand(),
    val highlights: GradeBand = GradeBand()
)

/**
 * Camera calibration: hue/saturation offsets applied to the red, green and blue primaries.
 *
 * Kept separate from [HslMixer] because it emulates how a sensor's primaries are interpreted rather
 * than how individual hues are nudged; it belongs "before" the mixer in the render order. Zero is the
 * identity, so a missing calibration block is a no-op.
 */
data class Calibration(
    val redPrimary: Float = 0f,
    val greenPrimary: Float = 0f,
    val bluePrimary: Float = 0f
)

/**
 * Every optical/analogue effect in one block.
 *
 * All amounts default to 0 so a missing effects block renders the clean image. [GrainEffect.seed] and
 * the other seeds are stored because procedural effects must be reproducible: replaying the same
 * recipe twice has to produce the same pixels, otherwise exports would never be idempotent and a
 * before/after comparison would flicker.
 */
data class EffectsRecipe(
    val grain: GrainEffect = GrainEffect(),
    val halation: HalationEffect = HalationEffect(),
    val glow: GlowEffect = GlowEffect(),
    val leak: LeakEffect = LeakEffect(),
    val scratches: TextureEffect = TextureEffect(),
    val dust: TextureEffect = TextureEffect(),
    val motion: MotionEffect = MotionEffect(),
    val vignette: VignetteEffect = VignetteEffect()
)

/** Film grain. [size] is the grain cell size in normalised units; [seed] makes it reproducible. */
data class GrainEffect(
    val amount: Float = 0f,
    val size: Float = 0.5f,
    val seed: Int = 0
)

/**
 * Halation: the red-orange bloom around bright edges caused by light scattering inside film.
 * [threshold] is the luminance above which the effect starts, [radius] the bloom spread.
 */
data class HalationEffect(
    val amount: Float = 0f,
    val radius: Float = 0.4f,
    val threshold: Float = 0.75f
)

/** Diffused bloom over highlights. [radius] is the blur spread, [amount] the mix strength. */
data class GlowEffect(
    val amount: Float = 0f,
    val radius: Float = 0.3f
)

/**
 * A light leak: a coloured gradient across part of the frame. [hue] is 0..1, [seed] picks the
 * procedural shape and gradient direction so the same recipe always produces the same leak.
 */
data class LeakEffect(
    val amount: Float = 0f,
    val hue: Float = 0f,
    val seed: Int = 0
)

/**
 * A shared shape for the two stochastic overlays (scratches and dust): a strength plus the seed that
 * makes the generated pattern reproducible. One type for both because the renderer treats them
 * identically apart from the texture it samples.
 */
data class TextureEffect(
    val amount: Float = 0f,
    val seed: Int = 0
)

/** Directional blur. [angle] is in degrees clockwise from the horizontal, [length] in normalised units. */
data class MotionEffect(
    val amount: Float = 0f,
    val angle: Float = 0f,
    val length: Float = 0f
)

/** Lens vignette. [radius] is where darkening starts, [feather] how soft the falloff is. */
data class VignetteEffect(
    val amount: Float = 0f,
    val radius: Float = 0.6f,
    val feather: Float = 0.4f
)

/**
 * The frame drawn around the photo: a border id, its margin as a fraction of the shorter side, and an
 * optional date stamp burned into the corner.
 *
 * [margin] defaults to 0.06 rather than 0 because that is the app's default border when a frame is
 * chosen; when [id] is "none" the margin is ignored by the renderer, so a non-zero default is harmless
 * and saves a key in the common case.
 */
data class FrameRecipe(
    val id: String = "none",
    val margin: Float = 0.06f,
    val dateStamp: DateStamp = DateStamp()
)

/**
 * The burned-in date stamp. [format] is a date pattern string, not a compiled formatter, so a recipe
 * stays data-only and locale handling stays in the renderer. [font] names one of the app's bundled
 * stamp fonts; an unknown font falls back to the default at render time rather than breaking the file.
 */
data class DateStamp(
    val enabled: Boolean = false,
    val font: String = "mono",
    val format: String = "dd.MM.yyyy"
)

/**
 * Capture metadata, carried for display and for the date stamp, and never for rendering the image.
 *
 * [capturedAt] is an ISO-8601 string rather than a Date/Instant so the model stays free of platform
 * and timezone types and so an unparseable value is simply shown as-is. Every field defaults to empty
 * or zero because metadata is optional: a screenshot or an imported file has none of it.
 */
data class ShotMeta(
    val capturedAt: String = "",
    val iso: Int = 0,
    val shutter: String = "",
    val fNumber: Float = 0f,
    val focalLengthMm: Float = 0f,
    val lens: String = "",
    val device: String = ""
)
