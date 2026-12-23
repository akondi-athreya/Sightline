package app.sightline.render.export

import android.graphics.Bitmap
import android.opengl.GLES30
import android.opengl.GLUtils
import app.sightline.render.graph.GlError
import app.sightline.render.graph.RenderGraph
import app.sightline.render.graph.RenderTarget
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32
import java.util.zip.Deflater

/*
 * The tiled exporter: a 50 MP photo rendered through the graph, tile by tile, without ever holding the
 * whole result in memory.
 *
 * ## The numbers that force this design
 *
 * 8160 x 6120 is 49.9 MP. As an ARGB_8888 bitmap that is 199 MB - more than the heap of a 4 GB phone,
 * so a single full-size bitmap is not an option and neither is a single full-size texture: many
 * mid-range GPUs cap `GL_MAX_TEXTURE_SIZE` at 4096, and 8160 > 4096. Both limits point the same way:
 * render the image in pieces, write each piece out, and free it.
 *
 * ## Peak memory, stated as arithmetic rather than as a hope
 *
 * At a tile edge of 1024 px, per tile:
 * - source target (RGBA8, 1024^2 x 4)                              4.2 MB
 * - graph ping-pong pair (RGBA16F, 2 x 1024^2 x 8)                 16.8 MB
 * - readback buffer (RGBA8, 1024^2 x 4)                            4.2 MB
 * - one decoded source tile bitmap (ARGB_8888)                     4.2 MB
 *                                                                  ------
 *                                                                  ~29 MB
 *
 * plus the sink's band buffer, which is the largest term and the one people forget: a scanline encoder
 * (PNG, JPEG) can only emit rows in order, so it must hold a full-width band of the image, not a single
 * row. At 8160 wide and a 1024 px band that is 33 MB. Total peak is therefore ~62 MB - a tenth of the
 * naive bitmap, and bounded by the tile size rather than by the image size, which is the whole point.
 *
 * [ExportPolicy.estimatedPeakBytes] computes this so the number is checkable instead of asserted. Note
 * what the arithmetic says about using the hardware limit as the tile size: at 4096 the same sum is
 * 402 MB of GPU-side buffers plus a 134 MB band. The GPU would accept it and the process would be
 * killed. That is why the default cap is 1024, well under what the hardware allows.
 *
 * ## Where the policy ends and the GL begins
 *
 * [TiledExporter] - planning, progress, cancellation, re-planning, cleanup, result construction - is
 * plain Kotlin over two interfaces, [TileRenderBackend] and [TileSink]. Only [GraphTileBackend] issues
 * GL calls. The split exists because a test on a machine with no GPU can drive the exporter's entire
 * control flow with a fake backend, and because the GL half is then small enough to read in one sitting
 * and check against the context rules in `RenderGraph.kt`.
 *
 * ## Threading
 *
 * Every method that touches GL must run on the thread that owns the EGL context, with that context
 * current. That means the whole of [TiledExporter.export] when it is given a [GraphTileBackend]: plan,
 * render, read back, encode and write, start to finish, on one thread. The exporter is written for that
 * - it is synchronous and blocking, with no internal threads - and the caller runs it on a worker with
 * a shared context, not on the main thread. The one thing it does not do is assume it can talk to the
 * UI thread: progress is delivered as a callback on the calling thread, and posting it is the caller's
 * job.
 */

/**
 * Asks an in-flight export to stop between tiles.
 *
 * A function type rather than `android.os.CancellationSignal` for two reasons: the exporter's loop must
 * be drivable from a JVM test, and a `CancellationSignal` carries an Android `Handler` contract that
 * would leak a thread assumption into the loop. The caller wires it to whatever it already has
 * (`signal.setOnCancelListener { cancelled = true }` for the framework class).
 *
 * The check happens *between* tiles, never mid-draw: a half-rendered tile has no meaning and there is
 * nothing to save by aborting inside one. Worst case a cancel waits for one tile - tens of
 * milliseconds - which is what makes cancelling feel instant.
 */
fun interface ExportCancellation {

    /** True when the caller wants the export to stop before the next tile. */
    fun isCancelled(): Boolean

    companion object {

        /** An export that can never be cancelled, for one-shot background jobs. */
        val NEVER: ExportCancellation = ExportCancellation { false }
    }
}

/**
 * Supplies the pixels for one tile from the original image.
 *
 * A 50 MP source is decoded region by region, not all at once: `BitmapRegionDecoder` does exactly this
 * for a JPEG or DNG-backed preview, and it is the only way to read a 199 MB image on a phone. The
 * interface is that capability, narrowed to one method.
 *
 * [decode] is called once per tile, on the GL thread, and the returned bitmap is recycled by the
 * backend as soon as it has been uploaded - so an implementation must not cache it and must not hand
 * out a bitmap it still holds a reference to. That contract is what keeps peak memory at one tile.
 */
interface TileSource {

    /** Full image width in pixels. Must match [ExportRequest.sourceWidth]. */
    val width: Int

    /** Full image height in pixels. */
    val height: Int

    /**
     * Decodes [region] at full resolution, top-down, exactly that many pixels wide and high.
     *
     * The region is always inside the image (see [Tile.sourceRect]) and may be any size up to the tile
     * limit, so an implementation backed by a decoder must handle arbitrary rects, including the
     * clipped ones at the right and bottom edges.
     */
    fun decode(region: TileRect): Bitmap

    /** Frees any decoder state. Idempotent. */
    fun release()
}

/**
 * Thrown by a backend when the GPU refuses a tile of the requested size.
 *
 * This is the runtime half of the `GL_MAX_TEXTURE_SIZE` problem. The limit is queried up front, but a
 * driver can still refuse a size (a lower `GL_MAX_RENDERBUFFER_SIZE`, a memory failure inside the
 * driver, a context on a different adapter than the one queried). The export re-plans at half the size
 * instead of dying - see [TiledExporter]'s retry loop - and this exception is how the backend says
 * "smaller", as opposed to "broken".
 */
class TileTooLargeException(
    val width: Int,
    val height: Int,
    cause: Throwable? = null
) : Exception("GPU refused a ${width}x$height tile", cause)

/**
 * The GL half of the exporter, narrowed to four methods.
 *
 * Everything here needs a current context on the calling thread. The exporter owns the backend for the
 * duration of one [TiledExporter.export] call and calls [release] on every path, including failure and
 * cancellation, so a backend must not be reused after an export and must leave `GL_FRAMEBUFFER` bound
 * to 0 when it is released - an FBO left bound after a cancelled export poisons the next frame the
 * preview draws.
 */
interface TileRenderBackend {

    /**
     * The largest tile edge this device can render, in pixels.
     *
     * Queried from GL on the first call and cached. Zero or negative means the device reported
     * nonsense, which the exporter reports as a failure rather than guessing.
     */
    fun maxTileSize(): Int

    /**
     * Renders [tile] through the graph and returns its pixels.
     *
     * The returned buffer holds the *whole rendered tile* - `tile.sourceRect.width` by
     * `tile.sourceRect.height` - as RGBA8, one row after another, with **row 0 the bottom row of the
     * tile**: that is `glReadPixels` order, and flipping it here would cost a full-tile copy for
     * nothing. The sink flips, using [Tile.cropInTile] to pick the kept region.
     *
     * The buffer is owned by the backend and reused for the next tile of the same size, so the caller
     * must consume it (or copy from it) before calling again. Its position is 0 on return.
     *
     * Throws [TileTooLargeException] when the device refuses the size, and [GlException] from the graph
     * when a pass fails.
     */
    fun renderTile(tile: Tile, plan: TilePlan): ByteBuffer

    /**
     * Frees the cached targets, graphs and buffers but keeps the backend usable.
     *
     * Called between re-planning attempts: the second attempt uses smaller tiles, so the larger
     * allocations would otherwise sit in the cache while the smaller ones are made, doubling peak
     * memory at exactly the moment memory has already proved tight.
     */
    fun discardCachedTargets()

    /** Frees everything and unbinds the framebuffer. Idempotent. */
    fun release()
}

/**
 * Where rendered tiles go.
 *
 * ## Contract
 *
 * - [open] is called once before the first tile, with the destination's dimensions and the offset at
 *   which the image's (0,0) pixel sits. With no frame border the offset is (0,0) and the sizes match;
 *   with a frame, the border is the sink's padding to fill.
 * - [writeTile] receives tiles in row-major order (see [TilePlan]) and a buffer holding the whole
 *   rendered tile, bottom-up, RGBA8. It must write only `tile.cropInTile` of it, at
 *   `tile.outputRect` plus the offset. It must not retain the buffer.
 * - [close] finishes the file and returns the byte count; [abort] discards whatever was written.
 *
 * ## Why the sink is progressive
 *
 * The sink is the other half of the memory argument. If it buffered the whole image it would undo
 * everything the tiler did, so both implementations here hold at most one band (PNG, because a
 * scanline encoder must emit rows in order) or one row (bitmap, which writes into memory it does not
 * own). A sink that wants the whole frame in memory is a sink that reintroduces the OOM this class
 * exists to prevent.
 *
 * ## The JPEG gap
 *
 * PNG can be streamed here with `java.util.zip.Deflater` alone, which is why [PngStreamingSink] is
 * implemented in this module. Android has no public streaming JPEG encoder: `Bitmap.compress` needs the
 * entire image resident, and `YuvImage` needs a full-frame NV21 buffer. So a full-resolution JPEG sink
 * must be a thin NDK wrapper over libjpeg-turbo's `jpeg_write_scanlines` (or a MediaCodec surface
 * encoder), which is P2.6's remaining piece and is *not* in this file. The interface is the seam it
 * plugs into: it needs the same three calls and nothing else.
 */
interface TileSink {

    /**
     * Prepares the destination.
     *
     * Called again after a re-planning restart, so it must truncate rather than append.
     */
    fun open(destinationWidth: Int, destinationHeight: Int, imageOffsetX: Int, imageOffsetY: Int)

    /** Writes one tile's kept region. See the interface documentation for the buffer's layout. */
    fun writeTile(tile: Tile, pixels: ByteBuffer)

    /** Finishes the file and returns how many bytes it is. */
    fun close(): Long

    /** Discards the partial output. Must not throw, and must leave no half-written file behind. */
    fun abort()
}

/**
 * Pure policy: how big a tile to use, and what it will cost.
 *
 * Separated from the exporter because these two functions are the parts of the memory decision that can
 * be asserted without a device, and because "why is the tile 1024 and not 4096" should have an answer
 * with numbers in it rather than a constant with no comment.
 */
object ExportPolicy {

    /**
     * Default ceiling on the tile edge.
     *
     * Not the hardware limit: see the file header's arithmetic. At 1024 the GPU-side buffers are ~29 MB
     * and the sink's band is 33 MB at 8160 px wide; at 4096 they are 402 MB and 134 MB and the process
     * is killed on a 4 GB phone that would happily allocate each texture individually.
     */
    const val DEFAULT_MAX_TILE: Int = 1024

    /** Never re-plan below this. A tile this small means something is wrong, not that we need smaller. */
    const val MIN_TILE: Int = 128

    /**
     * The tile edge to plan with: the smallest of the hardware limit, the caller's cap, and the memory
     * policy's default.
     *
     * `glMaxRenderbuffer` is included because a colour target is a renderbuffer attachment on some
     * drivers, and its limit can be lower than `GL_MAX_TEXTURE_SIZE`; planning against the texture limit
     * alone produces a target that creates fine and fails to attach.
     *
     * Returns 0 when the device reports a non-positive limit - nonsense that the exporter must not paper
     * over with a guess, because every tile size would then be a coin flip.
     */
    fun effectiveTileCap(glMaxTexture: Int, glMaxRenderbuffer: Int, requested: Int?): Int {
        if (glMaxTexture <= 0 || glMaxRenderbuffer <= 0) {
            return 0
        }
        val hardware = minOf(glMaxTexture, glMaxRenderbuffer)
        val policy = if (requested != null && requested > 0) requested else DEFAULT_MAX_TILE
        return minOf(hardware, policy)
    }

    /**
     * Estimated peak bytes for an export at [tileSize] over an image [imageWidth] px wide.
     *
     * Counts the source target (RGBA8), the graph's RGBA16F ping-pong pair, the readback buffer and the
     * sink's full-width band. Deliberately an estimate and deliberately conservative - it is for a
     * warning threshold and for the file header's arithmetic, not for a hard limit.
     */
    fun estimatedPeakBytes(tileSize: Int, imageWidth: Int): Long {
        val tile = tileSize.toLong() * tileSize.toLong()
        val sourceTarget = tile * 4L
        val pingPong = tile * 8L * 2L
        val readback = tile * 4L
        val band = imageWidth.toLong() * tileSize.toLong() * 4L
        return sourceTarget + pingPong + readback + band
    }
}

/**
 * Keeps the progress signal monotone across a re-plan.
 *
 * WHY THIS EXISTS: when a device refuses a tile size the exporter throws the partial output away,
 * halves the tile edge and starts the count again from zero. A progress bar wired straight to
 * `completed / total` then jumps backwards mid-save - which the user reads as "it restarted" or, worse,
 * as a frozen app that suddenly un-freezes - and a listener that treats progress as a fraction
 * (every progress bar, and the screen's own state) has no way to tell a legitimate restart from a bug.
 * The work genuinely restarts; the *signal* must not. A fraction that is not strictly greater than the
 * last one reported is dropped, so the bar holds still through the re-plan and continues from there.
 *
 * The gate is per export, not per exporter: one [TiledExporter] serves many exports and each must
 * start at zero.
 */
class ProgressGate(private val onProgress: ((completed: Int, total: Int) -> Unit)?) {

    private var lastFraction: Float = -1f

    /** Reports one pair unless it would move the fraction backwards or repeat it. */
    fun report(completed: Int, total: Int) {
        if (onProgress == null || total <= 0) {
            return
        }
        val fraction = completed.toFloat() / total.toFloat()
        if (fraction <= lastFraction) {
            return
        }
        lastFraction = fraction
        onProgress.invoke(completed, total)
    }
}

/**
 * Renders an image tile by tile and hands each tile to a sink.
 *
 * Stateless between exports apart from the re-plan floor: one instance can serve many exports, as long
 * as they run one at a time (they must - the GL context is single-threaded).
 *
 * ## What this class guarantees
 *
 * - **Bounded memory.** One tile's worth of GPU buffers, one decoded tile, one readback buffer, plus
 *   whatever the sink holds (documented per sink).
 * - **A plan that fits.** The tile edge is the minimum of the hardware limit, the caller's cap and the
 *   memory policy, and a device that still refuses it gets a re-plan at half the size.
 * - **No throw.** Every failure comes back as [ExportResult.Failure]; the exporter catches, cleans up
 *   and reports.
 * - **No leak on cancel.** Cancellation is checked between tiles, and the `finally` path aborts the
 *   sink, releases the backend and leaves the framebuffer unbound.
 * - **Progress that only moves forward.** `(completed, total)` before the first tile and after every
 *   tile, on the calling thread - and never a pair whose fraction is below one already reported. See
 *   [ProgressGate] for why the re-planning path would otherwise send the bar backwards.
 */
class TiledExporter(

    /** Floor for the re-planning search. Below this the export fails rather than shrinking forever. */
    private val minTileSize: Int = ExportPolicy.MIN_TILE,

    /** How many times to halve the tile size before giving up on a device that keeps refusing. */
    private val maxReplans: Int = 3
) {

    /**
     * Runs one export to completion, or to a reported failure.
     *
     * Blocking, synchronous, GL-thread-only when [backend] is a [GraphTileBackend]. [backend] is
     * released before this returns, on every path - success, failure and cancellation alike - so it
     * must not be used again afterwards.
     */
    fun export(
        request: ExportRequest,
        backend: TileRenderBackend,
        sink: TileSink,
        progress: ((completed: Int, total: Int) -> Unit)? = null,
        cancellation: ExportCancellation = ExportCancellation.NEVER
    ): ExportResult {
        val startedNs = System.nanoTime()
        var sinkOpen = false
        var completed = 0
        var total = 0
        // Every emission goes through the gate: see [ProgressGate] for why a re-plan must not be
        // allowed to send the caller's progress bar backwards.
        val progressGate = ProgressGate(progress)

        try {
            var cap = backend.maxTileSize()
            if (cap < 1) {
                return ExportResult.Failure(
                    "This device did not report a usable maximum texture size, so the photo cannot be " +
                        "rendered in tiles.",
                    null
                )
            }

            var replans = 0
            while (true) {
                val plan = request.plan(cap)
                if (plan.isEmpty) {
                    return ExportResult.Failure(
                        "Cannot split a ${request.sourceWidth}x${request.sourceHeight} photo into " +
                            "tiles of at most $cap px" +
                            if (request.overlap > 0) " with ${request.overlap}px of overlap." else ".",
                        null
                    )
                }

                total = plan.tileCount()
                if (!sinkOpen) {
                    val offsetX = (request.framedWidth - request.sourceWidth) / 2
                    val offsetY = (request.framedHeight - request.sourceHeight) / 2
                    sink.open(request.framedWidth, request.framedHeight, offsetX, offsetY)
                    sinkOpen = true
                }
                progressGate.report(0, total)

                var replan = false
                for (tile in plan.tiles) {
                    if (cancellation.isCancelled()) {
                        // The finally block aborts the sink and releases the backend; returning here
                        // rather than throwing keeps the cleanup in one place.
                        return ExportResult.Failure.cancelled(completed, total)
                    }
                    val pixels = try {
                        backend.renderTile(tile, plan)
                    } catch (tooLarge: TileTooLargeException) {
                        // The device refused this size after all. Throw the partial output away and
                        // start again smaller, rather than crashing on a phone whose limit was
                        // reported optimistically.
                        if (replans >= maxReplans || cap / 2 < minTileSize) {
                            return ExportResult.Failure(
                                "This device cannot render a tile of ${tooLarge.width}x" +
                                    "${tooLarge.height} px and could not go smaller.",
                                tooLarge
                            )
                        }
                        replans++
                        cap /= 2
                        backend.discardCachedTargets()
                        sink.abort()
                        sinkOpen = false
                        replan = true
                        break
                    }
                    sink.writeTile(tile, pixels)
                    completed++
                    progressGate.report(completed, total)
                }
                if (replan) {
                    completed = 0
                    continue
                }

                val bytes = sink.close()
                sinkOpen = false
                val durationMs = (System.nanoTime() - startedNs) / NANOS_PER_MILLI
                return ExportResult.Success(
                    path = request.destinationPath,
                    width = request.framedWidth,
                    height = request.framedHeight,
                    bytesWritten = bytes,
                    durationMs = durationMs,
                    tileCount = total
                )
            }
        } catch (gl: Exception) {
            // Includes GlException from a pass, an IllegalStateException from a target that failed to
            // create, and any IOException from the sink. The message goes to the log; the user gets the
            // sentence below.
            return ExportResult.Failure(
                "The photo could not be saved. The renderer reported: ${gl.message ?: gl.javaClass.simpleName}",
                gl
            )
        } catch (outOfMemory: OutOfMemoryError) {
            // Caught deliberately, and the only Error caught in this module: an export is the one place
            // where running out of memory is an expected, recoverable outcome - the app survives and
            // the user is told to try a smaller size, instead of the process being killed with no
            // message at all.
            return ExportResult.Failure(
                "Not enough memory to save this photo at full size. Try exporting at a smaller size.",
                outOfMemory
            )
        } finally {
            if (sinkOpen) {
                sink.abort()
            }
            // Always, including after cancellation: this is what leaves GL_FRAMEBUFFER bound to 0 and
            // frees the FBOs, so a cancelled export cannot poison the next preview frame.
            backend.release()
        }
    }

    private companion object {

        /** Nanoseconds per millisecond, named so the duration arithmetic reads as arithmetic. */
        const val NANOS_PER_MILLI: Long = 1_000_000L
    }
}

/**
 * The GL implementation of [TileRenderBackend].
 *
 * Owns, per distinct tile size, exactly one source target, one [RenderGraph] (whose ping-pong pair is
 * the two render targets) and one readback buffer. A plan has at most four distinct tile sizes - full,
 * right-edge, bottom-edge and bottom-right corner - so a 6x5 grid allocates four sets, not thirty. That
 * is the difference between a working export and an OOM: allocating per tile would leak 30 sets of
 * RGBA16F targets into a cache the driver does not reclaim promptly.
 *
 * ## The source target is RGBA8, on purpose
 *
 * The graph's intermediates are RGBA16F (see `RenderTarget`) because passes round-trip through
 * sRGB-encoded values. The *source* has no such need: it is a decoded 8-bit bitmap. It is also the only
 * one of the pair that is written by `glTexSubImage2D`, and ES 3.0 does not accept
 * `GL_RGBA`/`GL_UNSIGNED_BYTE` uploads into an RGBA16F texture - the call fails with
 * `GL_INVALID_OPERATION` and the export silently renders a black tile. An RGBA8 source target is both
 * legal to upload into and half the memory.
 */
class GraphTileBackend(

    private val source: TileSource,

    /**
     * Builds a graph sized for one tile.
     *
     * A factory rather than a graph, because [RenderGraph.create] fixes a size and the exporter needs up
     * to four. The composition root supplies it and compiles the pass programs there - `RenderGraph`
     * owns its passes and releases them, so each graph needs its own pass instances rather than a shared
     * set, which is why this is a lambda the caller controls and not something built here.
     */
    private val graphFactory: (width: Int, height: Int) -> RenderGraph,

    /** The caller's ceiling on tile size, or null for the policy default. */
    private val requestedMaxTile: Int? = null,

    /** Drains `glGetError` around target creation and each render. Debug builds only; a pipeline stall. */
    private val checkGlErrors: Boolean = GlError.enabled
) : TileRenderBackend {

    private val graphs = HashMap<Long, RenderGraph>(SIZE_CACHE_CAPACITY)
    private val sourceTargets = HashMap<Long, RenderTarget>(SIZE_CACHE_CAPACITY)
    private val readbackBuffers = HashMap<Long, ByteBuffer>(SIZE_CACHE_CAPACITY)
    private var queriedMaxTileSize = 0

    override fun maxTileSize(): Int {
        if (queriedMaxTileSize == 0) {
            val maxTexture = queryInteger(GLES30.GL_MAX_TEXTURE_SIZE)
            val maxRenderbuffer = queryInteger(GLES30.GL_MAX_RENDERBUFFER_SIZE)
            queriedMaxTileSize = ExportPolicy.effectiveTileCap(maxTexture, maxRenderbuffer, requestedMaxTile)
        }
        return queriedMaxTileSize
    }

    override fun renderTile(tile: Tile, plan: TilePlan): ByteBuffer {
        val width = tile.sourceRect.width
        val height = tile.sourceRect.height
        if (width > maxTileSize() || height > maxTileSize()) {
            throw TileTooLargeException(width, height)
        }
        val key = keyOf(width, height)

        val sourceTarget = sourceTargets.getOrPut(key) {
            // RGBA8 for the upload-compatibility reason in the class documentation.
            RenderTarget(width, height, RenderTarget.Format.RGBA8).also { it.create() }
        }
        val graph = graphs.getOrPut(key) { graphFactory(width, height) }
        val pixels = readbackBuffers.getOrPut(key) { newReadbackBuffer(width, height) }

        val bitmap = source.decode(tile.sourceRect)
        try {
            if (bitmap.width != width || bitmap.height != height) {
                throw IllegalStateException(
                    "The source decoder returned ${bitmap.width}x${bitmap.height} for a " +
                        "${width}x$height region; the tile would be resampled and every seam would " +
                        "come back"
                )
            }
            upload(bitmap, sourceTarget, width, height)

            if (checkGlErrors) {
                GlError.clear()
            }
            val result = graph.render(sourceTarget)
            if (checkGlErrors) {
                GlError.check("export tile ${tile.column},${tile.row}")
            }

            // Bind before reading: a graph whose passes are all disabled returns the source by
            // identity, and reading from whatever framebuffer happened to be bound would produce
            // garbage that looks like a render bug.
            result.bind()
            pixels.clear()
            GLES30.glReadPixels(
                0,
                0,
                width,
                height,
                GLES30.GL_RGBA,
                GLES30.GL_UNSIGNED_BYTE,
                pixels
            )
            pixels.position(0)
            return pixels
        } finally {
            // One bitmap per tile, recycled immediately: this is the "peak is one tile" promise.
            bitmap.recycle()
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        }
    }

    /**
     * Uploads a decoded tile into the source target's texture.
     *
     * `GLUtils.texSubImage2D` rather than a hand-rolled `glTexSubImage2D` because of byte order:
     * `Bitmap.copyPixelsToBuffer` on an ARGB_8888 bitmap writes B,G,R,A on a little-endian device, and
     * feeding that to `GL_RGBA`/`GL_UNSIGNED_BYTE` swaps the red and blue channels - a whole exported
     * photo with a blue cast, and nothing anywhere reports an error. `GLUtils` handles the conversion.
     */
    private fun upload(bitmap: Bitmap, target: RenderTarget, width: Int, height: Int) {
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, target.textureId)
        // No need to allocate: the texture was sized by RenderTarget.create(), so this is a sub-image
        // write into the top-left corner, which is exactly the whole tile.
        GLUtils.texSubImage2D(GLES30.GL_TEXTURE_2D, 0, 0, 0, bitmap)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
        if (checkGlErrors) {
            GlError.check("export upload ${width}x$height")
        }
    }

    override fun discardCachedTargets() {
        for (graph in graphs.values) {
            graph.release()
        }
        graphs.clear()
        for (target in sourceTargets.values) {
            target.release()
        }
        sourceTargets.clear()
        // Direct buffers are reclaimed by the GC, not by an explicit free, but dropping the reference
        // is what lets that happen; holding them while smaller ones are allocated is what turns a
        // tight export into a dead one.
        readbackBuffers.clear()
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
    }

    override fun release() {
        discardCachedTargets()
        source.release()
        queriedMaxTileSize = 0
    }

    private fun newReadbackBuffer(width: Int, height: Int): ByteBuffer =
        ByteBuffer.allocateDirect(width * height * BYTES_PER_PIXEL).order(ByteOrder.nativeOrder())

    private fun queryInteger(name: Int): Int {
        val value = IntArray(1)
        GLES30.glGetIntegerv(name, value, 0)
        return value[0]
    }

    private companion object {

        /** RGBA8. */
        const val BYTES_PER_PIXEL: Int = 4

        /** At most four distinct tile sizes per plan; a small map is enough and needs no tuning. */
        const val SIZE_CACHE_CAPACITY: Int = 4

        /** Cache key for a tile size. Two ints in one long, so the map has no allocation per lookup. */
        fun keyOf(width: Int, height: Int): Long =
            (width.toLong() shl 32) or (height.toLong() and 0xFFFFFFFFL)
    }
}

/**
 * Writes tiles into a PNG file, one band of rows at a time.
 *
 * PNG is the format this module can stream with no native code: the container is a chunk stream and the
 * pixels are a zlib stream of filtered scanlines, both of which `java.util.zip.Deflater` produces
 * incrementally. Nothing here needs the whole image resident - it holds one full-width band, because
 * PNG requires rows in order and a column of tiles delivers them out of order.
 *
 * ## Filtering and compression
 *
 * Filter type 0 (None) for every scanline. Adaptive filtering would compress better, but choosing a
 * filter per row requires the row above and a heuristic pass; on a phone export with a six-second budget
 * the trade is wrong way round - `BEST_SPEED` deflate on unfiltered RGBA is the right call for a photo
 * that is about to be shared, and the file is a few percent larger.
 *
 * ## Row order
 *
 * Tiles arrive bottom-up (GL readback order) and PNG wants top-down, so every row is written to its
 * mirrored position. This is the single flip in the whole export path; the upload's v flip is the other
 * one, and they are documented in one place each so a future change cannot double one of them.
 */
class PngStreamingSink(

    /** Where the file goes. Parent directories are created if needed. */
    private val destination: File
) : TileSink {

    private var stream: OutputStream? = null
    private var written = 0L

    private var destinationWidth = 0
    private var destinationHeight = 0
    private var imageWidth = 0
    private var imageOffsetX = 0
    private var imageOffsetY = 0

    private var bandPixels: ByteArray = ByteArray(0)
    private var bandTop = -1
    private var bandHeight = 0
    private var bandRowsComplete = 0
    private var rowFill: IntArray = IntArray(0)

    private var nextDestinationRow = 0
    private var scanline: ByteArray = ByteArray(0)
    private var blankRow: ByteArray = ByteArray(0)

    private var deflater: Deflater? = null
    private var idat: ByteArray = ByteArray(IDAT_CHUNK_BYTES)
    private var idatFill = 0
    private val crc = CRC32()

    override fun open(destinationWidth: Int, destinationHeight: Int, imageOffsetX: Int, imageOffsetY: Int) {
        require(destinationWidth > 0 && destinationHeight > 0) {
            "A PNG needs a positive size, was ${destinationWidth}x$destinationHeight"
        }
        this.destinationWidth = destinationWidth
        this.destinationHeight = destinationHeight
        this.imageOffsetX = imageOffsetX
        this.imageOffsetY = imageOffsetY
        this.imageWidth = destinationWidth - imageOffsetX * 2

        destination.parentFile?.mkdirs()
        val output = FileOutputStream(destination)
        stream = output
        written = 0L
        output.write(PNG_SIGNATURE)
        written += PNG_SIGNATURE.size
        writeChunk(TYPE_IHDR, ihdr(destinationWidth, destinationHeight), IHDR_LENGTH)

        deflater = Deflater(Deflater.BEST_SPEED)
        idatFill = 0
        bandPixels = ByteArray(0)
        bandTop = -1
        bandHeight = 0
        bandRowsComplete = 0
        rowFill = IntArray(0)
        nextDestinationRow = 0
        scanline = ByteArray(1 + destinationWidth * BYTES_PER_PIXEL)
        blankRow = newBlankRow(destinationWidth)
    }

    override fun writeTile(tile: Tile, pixels: ByteBuffer) {
        if (stream == null) {
            throw IllegalStateException("writeTile() called before open()")
        }
        ensureBand(tile)

        val crop = tile.cropInTile
        val sourceWidth = tile.sourceRect.width
        val sourceHeight = tile.sourceRect.height
        val rowBytes = crop.width * BYTES_PER_PIXEL
        val bandRowStride = imageWidth * BYTES_PER_PIXEL

        for (offsetY in 0 until crop.height) {
            // The rendered tile's row 0 is the bottom of the region, so the kept rows are mirrored.
            val bufferRow = sourceHeight - 1 - crop.y - offsetY
            val imageY = tile.outputRect.y + offsetY
            val bandRow = imageY - bandTop
            val destinationOffset = bandRow * bandRowStride + tile.outputRect.x * BYTES_PER_PIXEL
            pixels.position(bufferRow * sourceWidth * BYTES_PER_PIXEL + crop.x * BYTES_PER_PIXEL)
            pixels.get(bandPixels, destinationOffset, rowBytes)

            rowFill[bandRow] += crop.width
            if (rowFill[bandRow] == imageWidth) {
                bandRowsComplete++
            }
        }

        if (bandRowsComplete == bandHeight) {
            flushBand()
        }
    }

    override fun close(): Long {
        flushBand()
        writeBlankRows(destinationHeight)

        val compressor = deflater ?: throw IllegalStateException("close() called before open()")
        compressor.finish()
        while (true) {
            val produced = compressor.deflate(idat, idatFill, idat.size - idatFill)
            if (produced > 0) {
                idatFill += produced
                if (idatFill == idat.size) {
                    flushIdat()
                }
            }
            if (compressor.finished()) {
                break
            }
            if (produced == 0 && idatFill < idat.size) {
                break
            }
        }
        flushIdat()
        compressor.end()
        deflater = null

        writeChunk(TYPE_IEND, EMPTY_CHUNK, 0)
        val output = stream ?: throw IllegalStateException("close() called before open()")
        output.flush()
        output.close()
        stream = null

        val total = written
        written = 0L
        return total
    }

    override fun abort() {
        // Closing the stream is all the cleanup a partial file needs; deleting it is what stops a
        // truncated PNG from reaching the gallery, where it would show as a corrupt image the user
        // cannot explain.
        val output = stream
        stream = null
        runCatching { output?.close() }
        runCatching { deflater?.end() }
        deflater = null
        written = 0L
        bandPixels = ByteArray(0)
        bandTop = -1
        bandHeight = 0
        bandRowsComplete = 0
        rowFill = IntArray(0)
        nextDestinationRow = 0
        runCatching { destination.delete() }
    }

    /** Allocates the band for a new row of tiles, flushing whatever was there. */
    private fun ensureBand(tile: Tile) {
        if (bandTop == tile.outputRect.y && bandHeight == tile.outputRect.height) {
            return
        }
        flushBand()
        bandTop = tile.outputRect.y
        bandHeight = tile.outputRect.height
        bandPixels = ByteArray(imageWidth * bandHeight * BYTES_PER_PIXEL)
        rowFill = IntArray(bandHeight)
        bandRowsComplete = 0
    }

    /** Emits the band's rows in destination order, then releases it. */
    private fun flushBand() {
        if (bandHeight <= 0) {
            return
        }
        writeBlankRows(imageOffsetY + bandTop)
        // Seeded with the blank row once per band, not per row: the frame border and the right-hand
        // padding are the same bytes on every row of this band, and only the middle is rewritten.
        // Without this the border columns keep whatever the previous row left there - a smear of the
        // image down each edge, which is exactly what the first run of the JVM harness produced.
        System.arraycopy(blankRow, 0, scanline, 0, scanline.size)
        val bandRowStride = imageWidth * BYTES_PER_PIXEL
        for (bandRow in 0 until bandHeight) {
            System.arraycopy(
                bandPixels,
                bandRow * bandRowStride,
                scanline,
                1 + imageOffsetX * BYTES_PER_PIXEL,
                bandRowStride
            )
            deflateScanline(scanline)
            nextDestinationRow++
        }
        bandPixels = ByteArray(0)
        bandTop = -1
        bandHeight = 0
        bandRowsComplete = 0
        rowFill = IntArray(0)
    }

    /**
     * Writes black rows up to [until].
     *
     * This is how the frame border and any gap in the tiling are filled. A gap should never happen - the
     * planner guarantees exact coverage - but writing black rather than leaving the row out means a
     * planning bug produces a visible black line instead of a corrupt PNG that will not open.
     */
    private fun writeBlankRows(until: Int) {
        if (until <= nextDestinationRow) {
            return
        }
        System.arraycopy(blankRow, 0, scanline, 0, scanline.size)
        while (nextDestinationRow < until) {
            deflateScanline(scanline)
            nextDestinationRow++
        }
    }

    /**
     * A full-width row of opaque black, filter byte included.
     *
     * Opaque, not transparent: this is what the frame border and any unfilled row is written as, and a
     * transparent strip down the edge of a photo is a bug the user sees as a hole in the image. Alpha
     * is 0xFF on every pixel; RGB stays 0.
     */
    private fun newBlankRow(width: Int): ByteArray {
        val row = ByteArray(1 + width * BYTES_PER_PIXEL)
        row[0] = FILTER_NONE
        for (pixel in 0 until width) {
            row[1 + pixel * BYTES_PER_PIXEL + 3] = 0xFF.toByte()
        }
        return row
    }

    private fun deflateScanline(row: ByteArray) {
        val compressor = deflater ?: throw IllegalStateException("Deflater is not open")
        compressor.setInput(row, 0, row.size)
        while (!compressor.needsInput()) {
            val produced = compressor.deflate(idat, idatFill, idat.size - idatFill)
            if (produced == 0) {
                break
            }
            idatFill += produced
            if (idatFill == idat.size) {
                flushIdat()
            }
        }
    }

    private fun flushIdat() {
        if (idatFill == 0) {
            return
        }
        writeChunk(TYPE_IDAT, idat, idatFill)
        idatFill = 0
    }

    /** Writes one PNG chunk: length, type, data, CRC over type+data. */
    private fun writeChunk(type: ByteArray, data: ByteArray, length: Int) {
        val output = stream ?: throw IllegalStateException("PNG stream is not open")
        val lengthBytes = ByteArray(4)
        putInt(lengthBytes, 0, length)
        output.write(lengthBytes)
        output.write(type)
        output.write(data, 0, length)

        crc.reset()
        crc.update(type)
        crc.update(data, 0, length)
        val crcBytes = ByteArray(4)
        putInt(crcBytes, 0, crc.value.toInt())
        output.write(crcBytes)

        written += 12L + length
    }

    private fun ihdr(width: Int, height: Int): ByteArray {
        val header = ByteArray(IHDR_LENGTH)
        putInt(header, 0, width)
        putInt(header, 4, height)
        header[8] = BIT_DEPTH_8
        header[9] = COLOR_TYPE_RGBA
        header[10] = COMPRESSION_DEFLATE
        header[11] = FILTER_ADAPTIVE
        header[12] = INTERLACE_NONE
        return header
    }

    private fun putInt(target: ByteArray, offset: Int, value: Int) {
        target[offset] = ((value ushr 24) and 0xFF).toByte()
        target[offset + 1] = ((value ushr 16) and 0xFF).toByte()
        target[offset + 2] = ((value ushr 8) and 0xFF).toByte()
        target[offset + 3] = (value and 0xFF).toByte()
    }

    private companion object {

        const val BYTES_PER_PIXEL: Int = 4

        /** 64 KB IDAT chunks: large enough to keep the chunk overhead negligible, small enough to stream. */
        const val IDAT_CHUNK_BYTES: Int = 64 * 1024

        const val IHDR_LENGTH: Int = 13

        const val FILTER_NONE: Byte = 0

        const val BIT_DEPTH_8: Byte = 8

        /** Colour type 6: truecolour with alpha. */
        const val COLOR_TYPE_RGBA: Byte = 6

        const val COMPRESSION_DEFLATE: Byte = 0
        const val FILTER_ADAPTIVE: Byte = 0
        const val INTERLACE_NONE: Byte = 0

        val PNG_SIGNATURE: ByteArray =
            byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)

        val TYPE_IHDR: ByteArray = byteArrayOf(0x49, 0x48, 0x44, 0x52)
        val TYPE_IDAT: ByteArray = byteArrayOf(0x49, 0x44, 0x41, 0x54)
        val TYPE_IEND: ByteArray = byteArrayOf(0x49, 0x45, 0x4E, 0x44)
        val EMPTY_CHUNK: ByteArray = ByteArray(0)
    }
}

/**
 * Writes tiles into an existing [Bitmap], one row at a time.
 *
 * The sink for the cases where the whole image does fit - a 12 MP preview-resolution export, a
 * screenshot, a test - and for a framed export, because the bitmap can carry the border the streaming
 * sink would have to write as blank rows.
 *
 * It is explicitly **not** the 50 MP path: the bitmap it writes into is already 199 MB, so using this
 * for a 50 MP export reintroduces the OOM the tiler exists to avoid. [PngStreamingSink] is the full-size
 * path.
 *
 * Peak extra memory here is one row of ARGB ints, because `Bitmap.setPixels` takes a row and a stride:
 * the tile never becomes a second full-size buffer.
 */
class BitmapRegionSink(

    /** Destination bitmap. Its size is the destination size passed to [open]. */
    private val bitmap: Bitmap
) : TileSink {

    private var row: IntArray = IntArray(0)
    private var imageOffsetX = 0
    private var imageOffsetY = 0

    override fun open(destinationWidth: Int, destinationHeight: Int, imageOffsetX: Int, imageOffsetY: Int) {
        require(bitmap.width == destinationWidth && bitmap.height == destinationHeight) {
            "The destination bitmap is ${bitmap.width}x${bitmap.height} but the export wants " +
                "${destinationWidth}x$destinationHeight"
        }
        require(!bitmap.isRecycled) { "The destination bitmap has already been recycled" }
        this.imageOffsetX = imageOffsetX
        this.imageOffsetY = imageOffsetY
        row = IntArray(destinationWidth)
        if (imageOffsetX > 0 || imageOffsetY > 0) {
            // The frame border: one erase, then the tiles paint over the middle.
            bitmap.eraseColor(FRAME_COLOR)
        }
    }

    override fun writeTile(tile: Tile, pixels: ByteBuffer) {
        val crop = tile.cropInTile
        val sourceWidth = tile.sourceRect.width
        val sourceHeight = tile.sourceRect.height

        for (offsetY in 0 until crop.height) {
            val bufferRow = sourceHeight - 1 - crop.y - offsetY
            val rowBase = bufferRow * sourceWidth * BYTES_PER_PIXEL
            for (offsetX in 0 until crop.width) {
                val index = rowBase + (crop.x + offsetX) * BYTES_PER_PIXEL
                val red = pixels.get(index).toInt() and 0xFF
                val green = pixels.get(index + 1).toInt() and 0xFF
                val blue = pixels.get(index + 2).toInt() and 0xFF
                row[offsetX] = (0xFF shl 24) or (red shl 16) or (green shl 8) or blue
            }
            // One row at a time, with the destination's stride: this is the "one row buffer" promise.
            bitmap.setPixels(
                row,
                0,
                crop.width,
                imageOffsetX + tile.outputRect.x,
                imageOffsetY + tile.outputRect.y + offsetY,
                crop.width,
                1
            )
        }
    }

    override fun close(): Long = bitmap.width.toLong() * bitmap.height.toLong() * BYTES_PER_PIXEL

    override fun abort() {
        // The bitmap belongs to the caller and cannot be "unwritten"; clearing it is the closest thing
        // to discarding the output, and it stops a cancelled export from leaving half a photo in a
        // bitmap the caller might still show.
        bitmap.eraseColor(FRAME_COLOR)
    }

    private companion object {

        const val BYTES_PER_PIXEL: Int = 4

        /** Opaque black: what the frame border is on every frame this app ships. */
        const val FRAME_COLOR: Int = 0xFF000000.toInt()
    }
}
