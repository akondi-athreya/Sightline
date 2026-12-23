package app.sightline.feature_develop

import app.sightline.edit.recipe.EditRecipe
import app.sightline.edit.recipe.EffectsRecipe
import app.sightline.edit.recipe.GlowEffect
import app.sightline.edit.recipe.GrainEffect
import app.sightline.edit.recipe.HalationEffect
import app.sightline.edit.recipe.LightRecipe
import app.sightline.render.export.ExportRequest
import app.sightline.render.export.ExportResult
import app.sightline.render.export.Tile
import app.sightline.render.export.TilePlan
import app.sightline.render.graph.UniformValue
import java.io.File
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * The tests for the export path: [DevelopExport], [ExportProgressTracker] and the notice policy.
 *
 * These are JVM tests with no device, no GPU and no Android SDK. That is not a compromise, it is the
 * point: the four claims this change makes are all checkable without a phone, and every one of them
 * is a claim whose failure is silent on a device.
 *
 *  - **"The saved photo is the previewed picture."** Asserted as an equality of uniform lists: the
 *    export's list must *be* the list `PreviewPipeline.toUniforms` produces for the same recipe, so
 *    there cannot be a second translation drifting away from the preview's.
 *  - **"The user can see it working."** The progress signal is asserted monotone through the case that
 *    would break it - a re-plan that restarts the tile count - and to end at exactly 1.0.
 *  - **"The original is never corrupted."** A cancelled export, a failed export and a refused
 *    destination are each asserted to leave the source file byte-identical and to leave no partial
 *    file at the destination.
 *  - **"An unedited photo never goes near GL."** The identity path is asserted with a producer that
 *    throws if it is ever called.
 *
 * What these tests cannot cover, and must not pretend to: the GL half of `DevelopExportRunner`
 * (offscreen EGL, the pass factory, the tile render). That needs a device.
 */
class DevelopExportTest {

    @get:Rule
    val folder = TemporaryFolder()

    // ------------------------------------------------------------------ the recipe the export carries ----

    @Test
    fun exportUniformsAreExactlyThePreviewUniforms() {
        val recipe = editedRecipe()

        val exported = DevelopExport.exportUniforms(recipe, SOURCE_WIDTH, SOURCE_HEIGHT)
        val previewed = PreviewPipeline.toUniforms(
            recipe = PreviewPipeline.sanitize(recipe),
            previewScale = DevelopExport.FULL_RESOLUTION_SCALE,
            imageSize = UniformValue.Float2(SOURCE_WIDTH.toFloat(), SOURCE_HEIGHT.toFloat()),
        )

        // The whole "same recipe, same pixels" argument, as an equality of the two lists. If anyone
        // ever re-implements the mapping for the export, this is the test that fails.
        assertEquals(
            "The export must render the uniform list the preview renders, not a second translation",
            previewed,
            exported,
        )
        assertFalse("A test recipe with no edits would make this assertion vacuous", exported.isEmpty())
    }

    @Test
    fun exportUniformsUseTheSanitisedRecipe() {
        // A recipe that a corrupt file could produce: NaN exposure, contrast far past its range.
        val corrupt = EditRecipe(
            light = LightRecipe(exposure = Float.NaN, contrast = 40f, shadows = -9f),
            effects = EffectsRecipe(grain = GrainEffect(amount = 2f, size = Float.NaN)),
        )

        val sanitised = PreviewPipeline.sanitize(corrupt)
        assertFalse("sanitize() must actually change this recipe", sanitised == corrupt)

        assertEquals(
            PreviewPipeline.toUniforms(
                sanitised,
                DevelopExport.FULL_RESOLUTION_SCALE,
                UniformValue.Float2(SOURCE_WIDTH.toFloat(), SOURCE_HEIGHT.toFloat()),
            ),
            DevelopExport.exportUniforms(corrupt, SOURCE_WIDTH, SOURCE_HEIGHT),
        )
        assertEquals(sanitised, DevelopExport.sanitisedRecipe(corrupt))
    }

    @Test
    fun exportUniformsAreMappedAtFullResolutionNotAtPreviewScale() {
        // Grain is denominated in image pixels and is scaled by previewScale, so a full-resolution
        // export must differ from a quarter-scale preview of the same recipe. If these two were equal,
        // the scale argument would not be reaching the mapper and the grain in the saved file would be
        // four times too coarse.
        val grainy = EditRecipe(effects = EffectsRecipe(grain = GrainEffect(amount = 1f, size = 0.5f)))

        val fullResolution = DevelopExport.exportUniforms(grainy, SOURCE_WIDTH, SOURCE_HEIGHT)
        val quarterPreview = PreviewPipeline.toUniforms(
            grainy,
            0.25f,
            UniformValue.Float2((SOURCE_WIDTH / 4).toFloat(), (SOURCE_HEIGHT / 4).toFloat()),
        )

        assertFalse(
            "A pixel-denominated effect must map differently at 1:1 than at quarter scale",
            fullResolution == quarterPreview,
        )
        assertEquals(1f, DevelopExport.FULL_RESOLUTION_SCALE, 0f)
    }

    @Test
    fun requestDescribesThePhotoAndIsNotTheOtherMapper() {
        val recipe = editedRecipe()
        val request: ExportRequest = DevelopExport.requestFor(
            recipe = recipe,
            sourceWidth = SOURCE_WIDTH,
            sourceHeight = SOURCE_HEIGHT,
            destinationPath = "/tmp/IMG_0001-edited.png",
        )

        assertEquals(SOURCE_WIDTH, request.sourceWidth)
        assertEquals(SOURCE_HEIGHT, request.sourceHeight)
        assertEquals(SOURCE_WIDTH.toLong() * SOURCE_HEIGHT, request.pixelCount)
        assertFalse("The export does not composite a frame yet", request.applyFrame)
        // `ExportLook` is the render module's simpler mapper. The request carries its identity
        // because the pixels come from the recipe's own uniform list; filling it in would be the
        // second translation these tests exist to prevent.
        assertEquals(DevelopExport.requestFor(recipe, 1, 1, "/tmp/a.png").look, request.look)
    }

    @Test
    fun overlapIsZeroWithoutBlurAndTheDefaultWithIt() {
        // No blur pass in the graph, so paying 2 x overlap per tile edge would be wasted GPU work.
        val sharp = EditRecipe(light = LightRecipe(exposure = 0.5f))
        assertEquals(0, DevelopExport.overlapFor(sharp))

        val halation = EditRecipe(effects = EffectsRecipe(halation = HalationEffect(amount = 0.4f)))
        assertEquals(TilePlan.DEFAULT_OVERLAP, DevelopExport.overlapFor(halation))

        val glow = EditRecipe(effects = EffectsRecipe(glow = GlowEffect(amount = 0.4f)))
        assertEquals(TilePlan.DEFAULT_OVERLAP, DevelopExport.overlapFor(glow))

        // A negative amount is not a blur: sanitize() clamps it to zero, so the overlap follows.
        val negative = EditRecipe(effects = EffectsRecipe(halation = HalationEffect(amount = -3f)))
        assertEquals(0, DevelopExport.overlapFor(negative))
    }

    // ------------------------------------------------------------------------------ progress ----

    @Test
    fun progressStartsAtZeroEndsAtOneAndNeverGoesBackwards() {
        val tracker = ExportProgressTracker()
        assertEquals("A save that has not begun is 0% done", 0f, tracker.fraction, 0f)

        val seen = ArrayList<Float>()
        seen.add(tracker.update(0, 12))
        for (completed in 1..12) {
            seen.add(tracker.update(completed, 12))
        }
        // The case that breaks a naive bar: the device refused a tile size, so the exporter aborted,
        // halved the edge and restarted the count. The work restarts; the signal must not.
        seen.add(tracker.update(0, 30))
        for (completed in 1..30) {
            seen.add(tracker.update(completed, 30))
        }

        for (index in 1 until seen.size) {
            assertTrue(
                "Progress went backwards at step $index: ${seen[index - 1]} then ${seen[index]}",
                seen[index] >= seen[index - 1],
            )
        }
        assertEquals(0f, seen.first(), 0f)
        assertEquals(1f, seen.last(), 0f)
        assertEquals(1f, tracker.complete(), 0f)
    }

    @Test
    fun progressIgnoresAnEmptyPlanAndClampsNonsense() {
        val tracker = ExportProgressTracker()
        assertEquals("No denominator means no progress to report", 0f, tracker.update(3, 0), 0f)
        assertEquals(0f, tracker.fraction, 0f)
        assertEquals(1f, tracker.update(99, 10), 0f)
        assertEquals("A fraction already at 1.0 cannot move", 1f, tracker.update(1, 10), 0f)
        assertEquals(0f, ExportProgressTracker().update(-4, 10), 0f)
    }

    // ------------------------------------------------------------------ the original is untouched ----

    @Test
    fun cancelledExportLeavesTheOriginalByteIdentical() {
        val source = photoFile()
        val original = source.readBytes()
        val destination = File(folder.root, "IMG_0001-edited.png")

        val outcome = DevelopExport.save(
            source = source,
            destination = destination,
            recipe = editedRecipe(),
            producer = ExportProducer { tempFile, progress ->
                // A half-written file, exactly what a cancel mid-export leaves behind.
                tempFile.writeBytes(ByteArray(32) { 0x7F })
                progress(3, 10)
                ExportResult.Failure.cancelled(3, 10)
            },
        )

        assertTrue("A cancel is not a failure", outcome is ExportOutcome.Cancelled)
        val fraction = (outcome as ExportOutcome.Cancelled).fraction
        assertEquals(0.3f, fraction, 0.0001f)
        assertArrayEquals("The original photograph must be untouched", original, source.readBytes())
        assertFalse("Nothing may be left at the destination", destination.exists())
        assertFalse(
            "The partial file must be cleaned up",
            DevelopExport.tempFileFor(destination).exists(),
        )
    }

    @Test
    fun failedExportReportsAReasonAndLeavesTheOriginalByteIdentical() {
        val source = photoFile()
        val original = source.readBytes()
        val destination = File(folder.root, "IMG_0001-edited.png")
        val cause = IllegalStateException("glGetError returned 0x502 after pass 'lut'")

        val outcome = DevelopExport.save(
            source = source,
            destination = destination,
            recipe = editedRecipe(),
            producer = ExportProducer { tempFile, _ ->
                tempFile.writeBytes(ByteArray(8))
                ExportResult.Failure("The photo could not be saved. The renderer reported: 0x502", cause)
            },
        )

        assertTrue(outcome is ExportOutcome.Failed)
        val failed = outcome as ExportOutcome.Failed
        assertEquals("The photo could not be saved. The renderer reported: 0x502", failed.reason)
        assertTrue("The reason must be a sentence, not an empty string", failed.reason.isNotBlank())
        assertNotNull("The cause is kept for the log", failed.cause)
        assertArrayEquals(original, source.readBytes())
        assertFalse(destination.exists())
        assertFalse(DevelopExport.tempFileFor(destination).exists())
    }

    @Test
    fun aProducerThatThrowsIsReportedAndWritesNothing() {
        val source = photoFile()
        val original = source.readBytes()
        val destination = File(folder.root, "IMG_0001-edited.png")

        val outcome = DevelopExport.save(
            source = source,
            destination = destination,
            recipe = editedRecipe(),
            producer = ExportProducer { _, _ ->
                throw IllegalStateException("no EGL context")
            },
        )

        assertTrue(outcome is ExportOutcome.Failed)
        assertTrue((outcome as ExportOutcome.Failed).reason.contains("IllegalStateException"))
        assertArrayEquals(original, source.readBytes())
        assertFalse(destination.exists())
    }

    @Test
    fun aSuccessfulExportReplacesTheDestinationOnlyAtTheEnd() {
        val source = photoFile()
        val original = source.readBytes()
        val destination = File(folder.root, "IMG_0001-edited.png")
        // A previous export of the same photo: it must survive a failed save, and be replaced by a
        // successful one.
        destination.writeBytes(ByteArray(4) { 0x11 })

        val failed = DevelopExport.save(
            source = source,
            destination = destination,
            recipe = editedRecipe(),
            producer = ExportProducer { _, _ -> ExportResult.Failure("out of memory", null) },
        )
        assertTrue(failed is ExportOutcome.Failed)
        assertArrayEquals(
            "A failed re-export must not damage the previous edited copy",
            ByteArray(4) { 0x11 },
            destination.readBytes(),
        )

        val saved = DevelopExport.save(
            source = source,
            destination = destination,
            recipe = editedRecipe(),
            producer = ExportProducer { tempFile, progress ->
                tempFile.writeBytes(ByteArray(24) { 0x42 })
                progress(4, 4)
                ExportResult.Success(
                    path = tempFile.absolutePath,
                    width = SOURCE_WIDTH,
                    height = SOURCE_HEIGHT,
                    bytesWritten = 24,
                    durationMs = 5,
                    tileCount = 4,
                )
            },
        )
        assertTrue(saved is ExportOutcome.Saved)
        assertArrayEquals(ByteArray(24) { 0x42 }, destination.readBytes())
        assertArrayEquals("The photograph itself is still untouched", original, source.readBytes())
    }

    @Test
    fun saveRefusesToWriteOverThePhotoItRead() {
        val source = photoFile()
        val original = source.readBytes()

        val outcome = DevelopExport.save(
            source = source,
            destination = source,
            recipe = editedRecipe(),
            producer = ExportProducer { _, _ -> fail("the producer must not run"); ExportResult.Failure("x", null) },
        )

        assertTrue(outcome is ExportOutcome.Failed)
        assertTrue((outcome as ExportOutcome.Failed).reason.contains("Refusing"))
        assertArrayEquals(original, source.readBytes())
    }

    // ------------------------------------------------------------------------- the identity path ----

    @Test
    fun identityRecipeSkipsTheRendererEntirelyAndCopiesTheFile() {
        val source = photoFile()
        val original = source.readBytes()
        val destination = File(folder.root, "IMG_0001-edited.png")

        val outcome = DevelopExport.save(
            source = source,
            destination = destination,
            recipe = EditRecipe(),
            // An Error, not a RuntimeException: `save` reports runtime failures, so an AssertionError
            // propagates and fails the test rather than being swallowed as an export failure.
            producer = ExportProducer { _, _ ->
                throw AssertionError("An unedited photo must never be rendered through GL")
            },
        )

        assertTrue("The identity path reports a copy, not a render", outcome is ExportOutcome.CopiedOriginal)
        assertEquals(destination.path, (outcome as ExportOutcome.CopiedOriginal).path)
        assertArrayEquals("The copy must be the original's bytes", original, destination.readBytes())
        assertArrayEquals(original, source.readBytes())
        assertFalse(DevelopExport.needsRenderer(EditRecipe()))
        assertTrue(DevelopExport.needsRenderer(editedRecipe()))
    }

    @Test
    fun aFailedCopyLeavesTheOriginalAndTheDestinationAlone() {
        val source = photoFile()
        val original = source.readBytes()
        val destination = File(folder.root, "IMG_0001-edited.png")

        val outcome = DevelopExport.save(
            source = source,
            destination = destination,
            recipe = EditRecipe(),
            producer = ExportProducer { _, _ -> ExportResult.Failure("unused", null) },
            copyOriginal = { _, _ -> throw java.io.IOException("disk full") },
        )

        assertTrue(outcome is ExportOutcome.Failed)
        assertTrue((outcome as ExportOutcome.Failed).reason.contains("IOException"))
        assertArrayEquals(original, source.readBytes())
        assertFalse(destination.exists())
    }

    // ------------------------------------------------------------------------------- the tiling ----

    @Test
    fun theTilePlanCoversEveryPixelExactlyOnceWithNoOverlap() {
        val width = 500
        val height = 300
        val request = DevelopExport.requestFor(
            recipe = EditRecipe(effects = EffectsRecipe(halation = HalationEffect(amount = 0.5f))),
            sourceWidth = width,
            sourceHeight = height,
            destinationPath = "/tmp/tiled.png",
        )
        assertEquals(TilePlan.DEFAULT_OVERLAP, request.overlap)

        val plan = request.plan(128)
        assertFalse("A 500x300 image must be tileable at 128 px with 32 px of overlap", plan.isEmpty)
        assertCoveredExactlyOnce(plan, width, height)

        // The same guarantee for the no-blur plan, whose core size is the whole tile because no
        // overlap is paid - a different grid, and it must partition just as exactly.
        val sharp = DevelopExport.requestFor(
            recipe = EditRecipe(light = LightRecipe(exposure = 0.5f)),
            sourceWidth = width,
            sourceHeight = height,
            destinationPath = "/tmp/sharp.png",
        )
        assertEquals(0, sharp.overlap)
        assertCoveredExactlyOnce(sharp.plan(128), width, height)
    }

    @Test
    fun theTilePlanKeepsEveryTilesSourceRectAroundItsOutputRect() {
        val request = DevelopExport.requestFor(editedRecipe(), 500, 300, "/tmp/tiled.png")
        val plan = request.plan(128)

        for (tile in plan.tiles) {
            val output = tile.outputRect
            val source = tile.sourceRect
            assertTrue(
                "Tile ${tile.column},${tile.row} renders outside the image",
                source.x >= 0 && source.y >= 0 && source.right <= 500 && source.bottom <= 300,
            )
            assertTrue(
                "Tile ${tile.column},${tile.row} must render at least its own output rect",
                source.x <= output.x && source.y <= output.y &&
                    source.right >= output.right && source.bottom >= output.bottom,
            )
            val crop = tile.cropInTile
            assertEquals(output.width, crop.width)
            assertEquals(output.height, crop.height)
            assertEquals(output.x - source.x, crop.x)
            assertEquals(output.y - source.y, crop.y)
        }
    }

    // --------------------------------------------------------------------------- naming and safety ----

    @Test
    fun theEditedNameNeverReusesThePhotosOwnName() {
        assertEquals("IMG_0001-edited.png", DevelopExport.editedFileName("IMG_0001.jpg"))
        assertEquals("IMG_0001-edited.png", DevelopExport.editedFileName("IMG_0001"))
        assertEquals("photo-edited.png", DevelopExport.editedFileName(""))
        assertEquals(
            "DSC_0042-edited.png",
            DevelopExport.editedFileName("DSC_0042.ARW"),
        )
    }

    @Test
    fun theDestinationAndTheTempFileLiveInTheSameDirectory() {
        val directory = folder.newFolder("exports")
        val destination = DevelopExport.destinationFor("IMG_0001.jpg", directory)
        val temp = DevelopExport.tempFileFor(destination)

        assertEquals(directory.absoluteFile, destination.absoluteFile.parentFile)
        assertEquals(
            "The temp file must be beside the destination, or the rename is a copy",
            destination.absoluteFile.parentFile,
            temp.absoluteFile.parentFile,
        )
        assertTrue("The temp file must be hidden and recognisable", temp.name.startsWith("."))
        assertTrue(temp.name.endsWith(DevelopExport.TEMP_SUFFIX))
        assertFalse("The temp file must not be the destination", temp.name == destination.name)
    }

    // --------------------------------------------------------------------------- the notice policy ----

    @Test
    fun thePreviewOnlyNoticeIsGoneOnADeviceThatCanExport() {
        assertTrue("The export path is real, so the flag must say so", PreviewPipeline.SAVE_RENDERS_THE_LOOK)
        assertNull(
            "An edited photo on a capable device has nothing to disclose",
            PreviewPipeline.saveNotice(edited = true, exportAvailable = true),
        )
        assertNull(
            "The default is the capable case",
            PreviewPipeline.saveNotice(edited = true),
        )
    }

    @Test
    fun theNoticeStaysOnADeviceThatCannotExport() {
        assertEquals(
            PreviewPipeline.SAVE_UNAVAILABLE_NOTICE,
            PreviewPipeline.saveNotice(edited = true, exportAvailable = false),
        )
        assertTrue(
            "The fallback notice must say the original is what gets saved",
            PreviewPipeline.SAVE_UNAVAILABLE_NOTICE.contains("original"),
        )
        assertNull(
            "An unedited photo is never a lie, on any device",
            PreviewPipeline.saveNotice(edited = false, exportAvailable = false),
        )
    }

    // ------------------------------------------------------------------------------------ helpers ----

    /** A photo file with deterministic, non-uniform bytes so a corruption is visible to the assertion. */
    private fun photoFile(): File {
        val file = folder.newFile("IMG_0001.jpg")
        file.writeBytes(ByteArray(PHOTO_BYTES) { index -> (index * 7).toByte() })
        return file
    }

    /** An edited recipe that touches every block the mapper reads something from. */
    private fun editedRecipe(): EditRecipe = EditRecipe(
        light = LightRecipe(exposure = 0.4f, contrast = 0.2f, shadows = -0.1f),
        effects = EffectsRecipe(
            grain = GrainEffect(amount = 0.3f, size = 0.4f),
            halation = HalationEffect(amount = 0.2f),
        ),
    )

    /** Asserts the plan's output rects partition the image: every pixel covered once, none twice. */
    private fun assertCoveredExactlyOnce(plan: TilePlan, width: Int, height: Int) {
        val covered = ByteArray(width * height)
        for (tile in plan.tiles) {
            for (y in tile.outputRect.y until tile.outputRect.bottom) {
                for (x in tile.outputRect.x until tile.outputRect.right) {
                    val index = y * width + x
                    if (covered[index].toInt() != 0) {
                        fail("Pixel $x,$y is covered by more than one tile (${tile.column},${tile.row})")
                    }
                    covered[index] = 1
                }
            }
        }
        for (y in 0 until height) {
            for (x in 0 until width) {
                if (covered[y * width + x].toInt() == 0) {
                    fail("Pixel $x,$y is not covered by any tile")
                }
            }
        }
        assertEquals(width.toLong() * height, plan.tiles.sumOf { it.outputRect.area })
    }

    private companion object {

        /** A 12 MP photo's dimensions, the case the export is designed for. */
        const val SOURCE_WIDTH: Int = 4000

        const val SOURCE_HEIGHT: Int = 3000

        /** Small enough to be obviously fake, large enough that a partial copy is visible. */
        const val PHOTO_BYTES: Int = 512
    }
}
