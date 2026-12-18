package app.sightline.render.export

/*
 * What to export, as data.
 *
 * Nothing in this file touches Android, GL, a bitmap or a file handle - it describes an export and
 * nothing more. That is what lets the export screen show an accurate size/time estimate before a
 * single GL call happens, lets the work be queued and re-run, and lets a failed export be retried from
 * the same immutable description.
 *
 * The destination is a `String` path rather than a `File` or a `Uri` for the same reason: a
 * `content://` URI is an Android type with a permission lifetime attached to it, and resolving it is
 * the caller's job at the moment of writing. The exporter is told where to put bytes, not how to get
 * permission to put them there.
 */

/**
 * The container to write.
 *
 * The exporter itself does not branch on this: it produces tiles, and the caller supplies a [TileSink]
 * that knows how to encode them. The format is carried here because the result, the UI and the file
 * extension all need it, and because a request that did not say what it wanted would be a request the
 * caller has to remember things about.
 *
 * JPEG is the app's default output and needs a streaming encoder (scanline writer); PNG can be
 * streamed with `java.util.zip.Deflater` alone, which is why [PngStreamingSink] exists in this module
 * and the JPEG sink is still a gap - see [TileSink]'s documentation.
 */
enum class ExportFormat {

    /** Lossy, quality 1..100. Small files, and what the app shares by default. */
    JPEG,

    /** Lossless RGBA, larger files, no quality setting. */
    PNG
}

/**
 * The render parameters for an export, independent of resolution.
 *
 * This is deliberately *not* `EditRecipe` from `:edit` (P3). The dependency direction is
 * feature -> render: `:render` cannot import `:edit` without inverting it and dragging the recipe's
 * serialisation, versioning and undo history into the render module. So this is the subset of a recipe
 * that the render graph actually consumes, and the export screen maps a recipe onto it in one
 * function. When the recipe model grows a field that affects pixels, it lands here too, and that
 * mapping is the one place that has to be kept honest.
 *
 * Every value is at its identity by default, so `ExportLook()` renders the source unchanged - which is
 * the "export without editing" path the product promises must always work.
 */
data class ExportLook(

    /** Exposure in stops, applied in linear light. Zero is the identity. */
    val exposureStops: Float = 0f,

    /** Contrast around a 0.5 pivot. 1.0 is the identity. */
    val contrast: Float = 1f,

    /** Name of the LUT to apply, or null for none. A name, not a [app.sightline.render.lut.CubeLut]: the recipe is data. */
    val lutName: String? = null,

    /** How far to mix towards the looked image, 0..1. Ignored when [lutName] is null. */
    val lutStrength: Float = 1f,

    /** Halation strength, 0..1. Non-zero means the graph has a blur pass, which is why overlap matters. */
    val halationStrength: Float = 0f,

    /** Glow strength, 0..1. Also a blur pass, also a reason for overlap. */
    val glowStrength: Float = 0f,

    /** Grain strength, 0..1. Scaled by image pixels, never by viewport pixels, so export matches preview. */
    val grainStrength: Float = 0f,

    /** Vignette strength, 0..1. Computed in normalised image coordinates, so it is resolution-independent. */
    val vignetteStrength: Float = 0f
) {

    init {
        require(exposureStops.isFinite()) { "Exposure must be finite, was $exposureStops" }
        require(contrast > 0f && contrast.isFinite()) { "Contrast must be positive and finite, was $contrast" }
        require(lutStrength in 0f..1f) { "LUT strength must be in 0..1, was $lutStrength" }
        require(halationStrength in 0f..1f) { "Halation must be in 0..1, was $halationStrength" }
        require(glowStrength in 0f..1f) { "Glow must be in 0..1, was $glowStrength" }
        require(grainStrength in 0f..1f) { "Grain must be in 0..1, was $grainStrength" }
        require(vignetteStrength in 0f..1f) { "Vignette must be in 0..1, was $vignetteStrength" }
    }

    /**
     * True when this look contains a blur, i.e. when a tile rendered without overlap would show a
     * seam. The export screen uses it to decide whether to warn about a zero overlap.
     */
    val hasBlur: Boolean
        get() = halationStrength > 0f || glowStrength > 0f
}

/**
 * One export job: what to read, how to render it, what to write, and where.
 *
 * Constructing an invalid request throws [IllegalArgumentException] - these are programming errors
 * (a zero dimension, a quality of 0, no destination) caught at the call site, in the editor, not on the
 * GL thread. Runtime problems (a full disk, a lost context, a cancelled export) come back as
 * [ExportResult.Failure]; [TiledExporter.export] never throws.
 */
data class ExportRequest(

    /** Source width in pixels. 8160 for a 50 MP 4:3 sensor. */
    val sourceWidth: Int,

    /** Source height in pixels. 6120 for the same sensor. */
    val sourceHeight: Int,

    /** Where to write the bytes. Resolved by the caller, which owns the permission for it. */
    val destinationPath: String,

    /** Container to produce. The caller builds a [TileSink] that matches. */
    val format: ExportFormat = ExportFormat.JPEG,

    /** JPEG quality, 1..100. Ignored for [ExportFormat.PNG]. 92 is a good print/screen compromise. */
    val jpegQuality: Int = DEFAULT_JPEG_QUALITY,

    /** The render parameters. Identity by default. */
    val look: ExportLook = ExportLook(),

    /** Whether to composite the film frame border. Changes the output size; see [framedWidth]. */
    val applyFrame: Boolean = false,

    /** Which frame, when [applyFrame] is on. Null means the recipe's current frame. */
    val frameName: String? = null,

    /**
     * Whether to burn the date stamp into the image.
     *
     * The stamp text is carried on the request rather than read from the clock at render time: an
     * export must be reproducible from its recipe, and a timestamp read inside the renderer would make
     * the same recipe produce different pixels tomorrow.
     */
    val applyDateStamp: Boolean = false,

    /** The stamp text, e.g. "18 12 '26". Required when [applyDateStamp] is on. */
    val dateStampText: String? = null,

    /**
     * Blur-correctness overlap in pixels; see [TilePlan]'s file header for why it exists.
     *
     * Defaults to [TilePlan.DEFAULT_OVERLAP], which covers this graph's widest kernel. A look with no
     * blur ([ExportLook.hasBlur] false) may pass 0 and save the GPU work.
     */
    val overlap: Int = TilePlan.DEFAULT_OVERLAP,

    /**
     * Ceiling on the tile edge, or null to let the exporter choose from the hardware limit and its
     * memory budget.
     *
     * This is a *cap*, not a target: the effective tile is the smallest of this, the hardware limit and
     * the exporter's memory policy. It exists so a caller that knows it is on a low-memory device can
     * ask for smaller tiles without the exporter guessing.
     */
    val maxTileSize: Int? = null
) {

    init {
        require(sourceWidth >= 1) { "Source width must be at least 1, was $sourceWidth" }
        require(sourceHeight >= 1) { "Source height must be at least 1, was $sourceHeight" }
        require(destinationPath.isNotBlank()) { "An export needs a destination path" }
        require(jpegQuality in 1..100) { "JPEG quality must be in 1..100, was $jpegQuality" }
        require(overlap >= 0) { "Overlap must not be negative, was $overlap" }
        require(maxTileSize == null || maxTileSize > 0) { "maxTileSize must be positive or null, was $maxTileSize" }
        if (applyDateStamp) {
            require(!dateStampText.isNullOrBlank()) { "A date stamp was requested with no text to stamp" }
        }
    }

    /** Total pixels. A [Long] so a future 200 MP sensor does not overflow an Int mid-calculation. */
    val pixelCount: Long
        get() = sourceWidth.toLong() * sourceHeight.toLong()

    /** Width of the written image, including the frame border when one is applied. */
    val framedWidth: Int
        get() = if (applyFrame) sourceWidth + FRAME_BORDER_PX * 2 else sourceWidth

    /** Height of the written image, including the frame border when one is applied. */
    val framedHeight: Int
        get() = if (applyFrame) sourceHeight + FRAME_BORDER_PX * 2 else sourceHeight

    /**
     * The tile grid for a given texture limit.
     *
     * The plan is over the *image* area, not the framed area: the frame border is drawn by the sink or
     * the frame pass, not tiled, so it must not inflate the tile count.
     */
    fun plan(maxTextureSize: Int): TilePlan =
        TilePlan.create(sourceWidth, sourceHeight, maxTextureSize, overlap)

    companion object {

        /** Default JPEG quality. High enough to be indistinguishable in print, small enough to share. */
        const val DEFAULT_JPEG_QUALITY: Int = 92

        /** Width of the film frame border in pixels, when [applyFrame] is on. */
        const val FRAME_BORDER_PX: Int = 64
    }
}
