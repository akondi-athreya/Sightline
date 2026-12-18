package app.sightline.edit.frame

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.Rect as AndroidRect
import app.sightline.edit.recipe.DateStamp as DateStampRecipe
import app.sightline.edit.recipe.FrameRecipe
import app.sightline.edit.recipe.ShotMeta
import app.sightline.edit.specs.SpecsFormatter
import app.sightline.edit.specs.SpecsStyle
import java.time.ZoneId
import kotlin.math.max
import kotlin.math.min

/**
 * Draws the frame onto pixels: border, inset photo, Specs block, date stamp.
 *
 * ## WHY THIS CLASS IS SEPARATE FROM [FrameLayout]
 *
 * [FrameLayout] answers "where does everything go" and is pure Kotlin, so it can be proven by unit
 * tests on a plain JVM. This class answers "how do I put paint on a canvas" and needs
 * `android.graphics`, so it can only run on a device or in an instrumented test. Splitting them
 * means the arithmetic that actually decides whether an export looks right — the part with the
 * off-by-one risk — is covered by fast, deterministic tests, and only the drawing is left to be
 * verified by eye.
 *
 * ## THE TWO PATHS
 *
 * 1. [compose] allocates a canvas bitmap of the framed size and draws into it. Use it when you have
 *    no canvas of your own: share sheets, the export pipeline, a shareable `Bitmap`.
 * 2. [drawInto] draws into a canvas **the caller already owns**, and allocates nothing larger than a
 *    `Paint`. Use it for the on-screen preview, where a new 12 MP bitmap per frame change would
 *    thrash the heap and drop the preview to single-digit frames per second. The caller sizes the
 *    canvas from [layoutFor] and gets back the layout that was used.
 *
 * Neither path ever copies the source bitmap: the photo is drawn with a destination rect, so the
 * GPU/Canvas scaler does the work and peak memory stays at source + output rather than
 * source + intermediate + output.
 *
 * ## WHY TEXT IS MEASURED AND NOT JUST DRAWN
 *
 * The stamp and the Specs block are drawn at a size derived from the canvas — a fraction of the
 * bottom band's height — because a fixed `sp` is meaningless in an exported image (there is no
 * density to resolve it against) and would be microscopic on a 12 MP print and enormous on a
 * 1080 px preview. Deriving the size means a 4032 px and a 1080 px render of the same recipe look
 * like the same print. Deriving it is not enough, though: metadata can be arbitrarily long, so every
 * line is measured against its column and ellipsised if it does not fit. A caption that overflows
 * the frame is worse than a truncated one — it crosses into the photo, which is the exact overlap
 * [FrameLayout.specsArea] exists to prevent.
 *
 * ## WHY MIRRORING NEVER TOUCHES TEXT
 *
 * Front-camera photos arrive mirrored: the preview the user composed was mirrored, so the saved
 * pixels are flipped back to match what they saw. When that flip has not been applied, the caller
 * passes `mirrored = true` and the *photo* is drawn flipped. The text must not follow it. A mirrored
 * date stamp is unreadable, and on a real print nobody flips the caption — the caption is applied
 * after the exposure, in the same frame of reference as the viewer. So the flip is applied to the
 * bitmap draw only and unwound before any text is painted.
 */
object FrameCompositor {

    /** Line break used by `SpecsStyle.lineSeparator`. */
    private const val LINE_BREAK: String = "\n"

    /** Ellipsis appended to a line that had to be cut. */
    private const val ELLIPSIS: String = "\u2026"

    /** Line pitch as a multiple of the font size. Loose enough to read at print size. */
    private const val LINE_SPACING: Float = 1.35f

    /** Text may never be taller than this share of the band, so a one-line block cannot fill it. */
    private const val MAX_TEXT_SHARE_OF_BAND: Float = 0.55f

    /** Below this the text is illegible on any medium; we stop shrinking and let it ellipsise. */
    private const val MIN_TEXT_PX: Float = 6f

    /** Share of the band width the Specs block keeps when the date stamp shares the line. */
    private const val SPECS_WIDTH_SHARE: Float = 0.66f

    /**
     * The Specs block layout used on the frame.
     *
     * `STACKED` rather than `COMPACT`: the band is wide but not wide enough for six facts on one
     * line at a readable size, and the semantic grouping (optics / exposure / body) is what makes a
     * three-line block read as designed rather than as a wrapped paragraph.
     */
    private val SPECS_STYLE: SpecsStyle = SpecsStyle.STACKED

    /** Grid resolution for the tone sample that fills the [FrameStyle.NEGATIVE] border. */
    private const val TONE_SAMPLE_STEPS: Int = 8

    /**
     * Computes the framed geometry for [source] under [recipe], or `null` when no frame applies.
     *
     * Exposed so a preview can size its own canvas before calling [drawInto].
     */
    fun layoutFor(source: Bitmap, recipe: FrameRecipe): FrameLayout? {
        if (source.isRecycled) {
            return null
        }
        val style = FrameStyle.fromId(recipe.id) ?: return null
        val layout = FrameLayout.compute(source.width, source.height, style, recipe.margin)
        return if (layout.isZero) null else layout
    }

    /**
     * Renders `source` into a **new** bitmap of the framed size.
     *
     * @return the framed bitmap, or `null` when the recipe asks for no frame (`"none"`, an unknown
     *   id, or a degenerate margin). `null` means "export the original": returning the source
     *   itself would be a trap, because the caller's `recycle()` would then free a bitmap it does
     *   not own.
     */
    fun compose(
        source: Bitmap,
        recipe: FrameRecipe,
        meta: ShotMeta,
        mirrored: Boolean = false,
        zone: ZoneId = ZoneId.systemDefault(),
    ): Bitmap? {
        val layout = layoutFor(source, recipe) ?: return null
        val out = Bitmap.createBitmap(
            layout.canvasWidth,
            layout.canvasHeight,
            Bitmap.Config.ARGB_8888,
        )
        drawInto(Canvas(out), source, recipe, meta, mirrored, zone)
        return out
    }

    /**
     * Draws the frame into a canvas the caller owns. Allocates no bitmap.
     *
     * The canvas must be at least [layoutFor]'s size; anything smaller is clipped rather than
     * scaled, so a mis-sized preview shows a cropped frame instead of a silently wrong margin.
     *
     * @return the layout that was drawn, or `null` when no frame applies.
     */
    fun drawInto(
        canvas: Canvas,
        source: Bitmap,
        recipe: FrameRecipe,
        meta: ShotMeta,
        mirrored: Boolean = false,
        zone: ZoneId = ZoneId.systemDefault(),
    ): FrameLayout? {
        val layout = layoutFor(source, recipe) ?: return null
        val style = FrameStyle.fromId(recipe.id) ?: return null

        val fillArgb = borderArgb(style, source)

        val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        fillPaint.style = Paint.Style.FILL
        fillPaint.color = fillArgb
        canvas.drawRect(
            0f,
            0f,
            layout.canvasWidth.toFloat(),
            layout.canvasHeight.toFloat(),
            fillPaint,
        )

        drawPhoto(canvas, source, layout, mirrored)
        drawText(canvas, layout, style, recipe, meta, fillArgb, zone)
        return layout
    }

    /** Paints the photo into [FrameLayout.image], flipping horizontally about that rect if asked. */
    private fun drawPhoto(
        canvas: Canvas,
        source: Bitmap,
        layout: FrameLayout,
        mirrored: Boolean,
    ) {
        val destination = AndroidRect(
            layout.image.left,
            layout.image.top,
            layout.image.right,
            layout.image.bottom,
        )
        val photoPaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)
        if (mirrored) {
            val pivotX = (destination.left + destination.right) / 2f
            val pivotY = (destination.top + destination.bottom) / 2f
            canvas.save()
            canvas.scale(-1f, 1f, pivotX, pivotY)
            canvas.drawBitmap(source, null, destination, photoPaint)
            canvas.restore()
        } else {
            canvas.drawBitmap(source, null, destination, photoPaint)
        }
    }

    /**
     * The border colour for [style].
     *
     * Most styles have a fixed one. [FrameStyle.NEGATIVE] derives it from the photo: the border is
     * filled with the photographic inverse of the image's average tone, so the mount reads as a
     * continuation of the negative rather than as a black rectangle behind it.
     */
    private fun borderArgb(style: FrameStyle, source: Bitmap): Int {
        if (!style.fillsBorderFromInvertedTones) {
            return style.borderArgb
        }
        val average = averageArgb(source)
        return Color.rgb(
            255 - Color.red(average),
            255 - Color.green(average),
            255 - Color.blue(average),
        )
    }

    /**
     * Averages the photo's colour over an 8x8 grid.
     *
     * A grid rather than a full scan on purpose: this runs inside the render path, and reading 12
     * million pixels to pick a border colour would cost more than drawing the whole frame. 64
     * samples of a photograph is far more than enough to land the inverted tone in the right region.
     */
    private fun averageArgb(source: Bitmap): Int {
        val steps = TONE_SAMPLE_STEPS
        var red = 0L
        var green = 0L
        var blue = 0L
        var count = 0
        for (row in 0 until steps) {
            val y = min(source.height - 1, source.height * row / steps)
            for (column in 0 until steps) {
                val x = min(source.width - 1, source.width * column / steps)
                val pixel = source.getPixel(x, y)
                red += Color.red(pixel).toLong()
                green += Color.green(pixel).toLong()
                blue += Color.blue(pixel).toLong()
                count++
            }
        }
        if (count == 0) {
            return Color.BLACK
        }
        return Color.rgb(
            (red / count).toInt(),
            (green / count).toInt(),
            (blue / count).toInt(),
        )
    }

    /**
     * Draws the Specs block and the date stamp inside the frame's text band.
     *
     * Everything is laid out inside [FrameLayout.textArea], which begins below the photo's bottom
     * edge, so no text can land on the image.
     */
    private fun drawText(
        canvas: Canvas,
        layout: FrameLayout,
        style: FrameStyle,
        recipe: FrameRecipe,
        meta: ShotMeta,
        fillArgb: Int,
        zone: ZoneId,
    ) {
        val area = layout.textArea(style, layout.canvasWidth, layout.canvasHeight)
        if (area.isEmpty) {
            return
        }

        val specsText = if (style.printsText) SpecsFormatter.format(meta, SPECS_STYLE) else ""
        val stampRecipe: DateStampRecipe = recipe.dateStamp
        val stampText = if (stampRecipe.enabled) {
            DateStamp.formatCapture(meta.capturedAt, stampRecipe.format, zone)
        } else {
            ""
        }
        if (specsText.isEmpty() && stampText.isEmpty()) {
            return
        }

        val specsLines: List<String> = if (specsText.isEmpty()) {
            emptyList()
        } else {
            specsText.split(LINE_BREAK)
        }
        val lineCount = max(1, specsLines.size)
        val textArgb = readableTextArgb(style, fillArgb)

        val specsPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        specsPaint.color = textArgb
        specsPaint.typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
        val stampPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        stampPaint.color = textArgb
        stampPaint.typeface = if (stampRecipe.font == FONT_MONO) {
            Typeface.MONOSPACE
        } else {
            Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        }

        // Size from the band, not from a constant: this is the pixels-not-dp rule applied to type.
        val baseSize = max(
            MIN_TEXT_PX,
            min(area.height * MAX_TEXT_SHARE_OF_BAND, area.height / (lineCount * LINE_SPACING)),
        )
        specsPaint.textSize = baseSize
        stampPaint.textSize = baseSize

        val bothOnOneLine = specsLines.isNotEmpty() && stampText.isNotEmpty()
        val specsBudget = if (bothOnOneLine) area.width * SPECS_WIDTH_SHARE else area.width.toFloat()
        val stampBudget = if (bothOnOneLine) area.width - specsBudget else area.width.toFloat()

        // Shrink to the column before truncating: cutting a line that would have fitted at a
        // slightly smaller size throws away facts the frame had room for.
        if (specsLines.isNotEmpty()) {
            val widest = specsLines.maxOf { specsPaint.measureText(it) }
            if (widest > specsBudget && widest > 0f) {
                specsPaint.textSize = max(MIN_TEXT_PX, specsPaint.textSize * specsBudget / widest)
            }
        }
        if (stampText.isNotEmpty()) {
            val stampWidth = stampPaint.measureText(stampText)
            if (stampWidth > stampBudget && stampWidth > 0f) {
                stampPaint.textSize = max(MIN_TEXT_PX, stampPaint.textSize * stampBudget / stampWidth)
            }
        }

        val lineHeight = max(specsPaint.textSize, stampPaint.textSize) * LINE_SPACING
        val blockHeight = lineHeight * lineCount
        val specsMetrics = specsPaint.fontMetrics
        var baseline = area.top + (area.height - blockHeight) / 2f - specsMetrics.ascent

        for (line in specsLines) {
            val fitted = ellipsize(specsPaint, line, specsBudget)
            if (fitted.isNotEmpty()) {
                canvas.drawText(fitted, area.left.toFloat(), baseline, specsPaint)
            }
            baseline += lineHeight
        }

        if (stampText.isNotEmpty()) {
            // The stamp sits on the last line's baseline, right aligned: it is a footnote to the
            // block, and a fixed corner keeps it in the same place whatever the metadata says.
            val stampBaseline = if (specsLines.isEmpty()) {
                area.top + (area.height - lineHeight) / 2f - stampPaint.fontMetrics.ascent
            } else {
                baseline - lineHeight
            }
            val fittedStamp = ellipsize(stampPaint, stampText, stampBudget)
            if (fittedStamp.isNotEmpty()) {
                val x = area.right - stampPaint.measureText(fittedStamp)
                canvas.drawText(fittedStamp, x, stampBaseline, stampPaint)
            }
        }
    }

    /**
     * Black or white, whichever reads against [fillArgb].
     *
     * Only the derived-tone styles need this: their border can be any tone in the photo, so the
     * style's own [FrameStyle.textArgb] cannot be trusted. The luminance weighting is the standard
     * Rec. 601 approximation, which is more than enough for a yes/no decision.
     */
    private fun readableTextArgb(style: FrameStyle, fillArgb: Int): Int {
        if (!style.fillsBorderFromInvertedTones) {
            return style.textArgb
        }
        val luminance = (299 * Color.red(fillArgb) + 587 * Color.green(fillArgb) + 114 * Color.blue(fillArgb)) / 1000
        return if (luminance > 140) DARK_TEXT_ARGB else LIGHT_TEXT_ARGB
    }

    /**
     * Truncates [text] to [maxWidth] with a trailing ellipsis.
     *
     * A linear back-off rather than `TextUtils.ellipsize` because the latter needs a `TextView`
     * context on some paths and this class must stay usable from a background export thread. The
     * loop is bounded by the string length (metadata labels are capped at 24 characters upstream),
     * so the quadratic measurement is a few hundred operations at most.
     */
    private fun ellipsize(paint: Paint, text: String, maxWidth: Float): String {
        if (text.isEmpty()) {
            return ""
        }
        if (paint.measureText(text) <= maxWidth) {
            return text
        }
        var end = text.length - 1
        while (end > 0) {
            val candidate = text.substring(0, end).trimEnd() + ELLIPSIS
            if (paint.measureText(candidate) <= maxWidth) {
                return candidate
            }
            end--
        }
        // Not even one character plus the ellipsis fits: print nothing rather than a lone dot.
        return ""
    }

    /** Matches `FrameRecipe.dateStamp.font` for the monospaced stamp. */
    private const val FONT_MONO: String = "mono"

    private const val DARK_TEXT_ARGB: Int = 0xFF101010.toInt()
    private const val LIGHT_TEXT_ARGB: Int = 0xFFEDEDEF.toInt()
}
