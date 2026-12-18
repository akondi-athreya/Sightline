package app.sightline.camera.probe

import org.json.JSONException
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

/*
 * Tests for the merged probe model.
 *
 * Everything here is plain JVM: the types under test are the pure block of CameraProbe.kt plus
 * the hand-written serialiser/parser, so no emulator and no Context are involved. The one
 * external dependency is org.json, which is on the Android runtime already and needs to be on
 * the unit-test classpath as well (see the merge report: `testImplementation("org.json:json:...")`).
 *
 * The compatibility tests read the real device reports in docs/devices/ rather than fixtures
 * written to match the code. A fixture that the code's author wrote proves only that the code
 * agrees with itself; those two files were collected on hardware before schema 2 existed, and
 * they are the actual contract this merge had to keep.
 */
class CameraProbeTest {

    // --- schema-1 compatibility -------------------------------------------------------------

    /**
     * The core compatibility claim: a report collected under schema 1 parses, and serialising
     * it again emits every key the original file carried.
     *
     * The only keys allowed to be absent are the operator-authored provenance fields, which a
     * probe cannot synthesise. They are asserted as an exact set rather than skipped, so a
     * future field cannot quietly join the excluded list.
     */
    @Test
    fun `schema 1 device reports keep every key after a parse and reserialise`() {
        val files = deviceReportFiles()
        assertTrue(
            files.isNotEmpty(),
            "No device reports found under ${DOCS_DEVICES_CANDIDATES.joinToString()} from ${File(".").absolutePath}",
        )

        for (file in files) {
            val document = file.readText()
            val original = JSONObject(document)
            val report = parseProbeReport(document)
            val output = JSONObject(report.toJson())

            val dropped = keysOf(original) - keysOf(output)
            assertEquals(
                OPERATOR_AUTHORED_REPORT_KEYS.toSet(),
                dropped,
                "${file.name}: reserialised report lost keys other than operator provenance",
            )

            val originalDevice = original.getJSONObject("device")
            val outputDevice = output.getJSONObject("device")
            assertEquals(
                emptySet<String>(),
                keysOf(originalDevice) - keysOf(outputDevice),
                "${file.name}: device block lost keys",
            )
            assertEquals(
                originalDevice.getString("model"),
                outputDevice.getString("model"),
                "${file.name}: device model changed through the round trip",
            )
            assertEquals(
                originalDevice.getInt("sdkInt"),
                outputDevice.getInt("sdkInt"),
                "${file.name}: sdkInt changed through the round trip",
            )

            val originalLenses = original.getJSONArray("lenses")
            val outputLenses = output.getJSONArray("lenses")
            assertEquals(
                originalLenses.length(),
                outputLenses.length(),
                "${file.name}: lens count changed through the round trip",
            )
            for (index in 0 until originalLenses.length()) {
                val originalLens = originalLenses.getJSONObject(index)
                val outputLens = outputLenses.getJSONObject(index)
                assertEquals(
                    emptySet<String>(),
                    keysOf(originalLens) - keysOf(outputLens),
                    "${file.name}: lens $index lost schema-1 keys",
                )
                assertEquals(
                    originalLens.getString("cameraId"),
                    outputLens.getString("cameraId"),
                    "${file.name}: lens $index cameraId changed",
                )
                assertEquals(
                    originalLens.getJSONObject("maxJpeg").getInt("w"),
                    outputLens.getJSONObject("maxJpeg").getInt("w"),
                    "${file.name}: lens $index maxJpeg.w changed",
                )
            }

            assertFalse(report.failed, "${file.name}: a schema-1 report must parse without an error")
            assertEquals(
                PROBE_SCHEMA_VERSION_1,
                report.schemaVersion,
                "${file.name}: the source version must be recorded as provenance",
            )
            assertEquals(
                PROBE_SCHEMA_VERSION,
                output.getInt("schema"),
                "${file.name}: the document emitted is a schema-2 document, whatever it was read from",
            )
        }
    }

    /**
     * Every schema-1 key name is emitted by a schema-2 document, on a report the probe itself
     * built (not one parsed out of an old file). This is the direction that matters for old
     * readers: they never see the merged model, only its JSON.
     */
    @Test
    fun `probe output carries schema 1 and schema 2 key names`() {
        val report = ProbeReport(
            device = DeviceInfo(
                manufacturer = "Google",
                model = "Pixel 7",
                device = "panther",
                sdkInt = 34,
                release = "14",
            ),
            lenses = listOf(sampleLens()),
            notes = listOf("synthetic report for key coverage"),
        )
        val output = JSONObject(report.toJson())

        assertEquals(
            emptySet<String>(),
            SCHEMA_1_REPORT_KEYS.toSet() - keysOf(output),
            "report is missing schema-1 keys",
        )
        assertEquals(
            emptySet<String>(),
            SCHEMA_1_DEVICE_KEYS.toSet() - keysOf(output.getJSONObject("device")),
            "device block is missing schema-1 keys",
        )
        val lens = output.getJSONArray("lenses").getJSONObject(0)
        assertEquals(
            emptySet<String>(),
            SCHEMA_1_LENS_KEYS.toSet() - keysOf(lens),
            "lens is missing schema-1 keys",
        )

        // Schema 2 keys, additive, on the same document.
        val schema2LensKeys = listOf(
            "id",
            "jpegWidth",
            "jpegHeight",
            "manualControlsAdvertised",
            "parentId",
            "isPhysical",
            "pixelArray",
            "rawSize",
            "highResJpeg",
            "notes",
        )
        assertEquals(emptySet<String>(), schema2LensKeys.toSet() - keysOf(lens), "lens is missing schema-2 keys")
        assertTrue(keysOf(output).contains("schemaVersion"), "report is missing schemaVersion")

        // Both version keys agree, and a schema-1 reader that compares rather than checks
        // presence sees the new version rather than a lie about being schema 1.
        assertEquals(PROBE_SCHEMA_VERSION, output.getInt("schema"))
        assertEquals(PROBE_SCHEMA_VERSION, output.getInt("schemaVersion"))
        assertEquals(2, output.getInt("schema"))
    }

    /** A schema-1 reader looking for `maxJpeg.w`/`maxJpeg.h` still finds the real maximum. */
    @Test
    fun `maxJpeg keeps the schema 1 shape and the nullable size keeps its meaning`() {
        val withSize = JSONObject(
            ProbeReport(device = sampleDevice(), lenses = listOf(sampleLens())).toJson(),
        ).getJSONArray("lenses").getJSONObject(0)
        assertEquals(4080, withSize.getJSONObject("maxJpeg").getInt("w"))
        assertEquals(3072, withSize.getJSONObject("maxJpeg").getInt("h"))
        assertEquals(4080, withSize.getInt("jpegWidth"))

        val withoutSize = JSONObject(
            ProbeReport(
                device = sampleDevice(),
                lenses = listOf(sampleLens().copy(jpegWidth = null, jpegHeight = null)),
            ).toJson(),
        ).getJSONArray("lenses").getJSONObject(0)
        assertTrue(withoutSize.isNull("maxJpeg"), "an unknown size must serialise as null, not 0x0")
        assertTrue(withoutSize.isNull("jpegWidth"), "an unknown size must stay null in schema 2")
    }

    // --- the restored device block ----------------------------------------------------------

    /**
     * A report without a device block is rejected on read, and a failure report still carries
     * one on write. Together these are the regression repair: the field is required in both
     * directions, so it cannot silently disappear again.
     */
    @Test
    fun `device is required on read and present on failure reports`() {
        val withoutDevice = """{"schema":1,"lenses":[]}"""
        var rejected = false
        try {
            parseProbeReport(withoutDevice)
        } catch (expected: JSONException) {
            rejected = true
            assertTrue(
                expected.message?.contains("device") == true,
                "the rejection must name the missing field: ${expected.message}",
            )
        }
        assertTrue(rejected, "a report without a device block must be rejected")

        val failure = ProbeReport(device = sampleDevice(), error = "cameraIdList failed")
        val output = JSONObject(failure.toJson())
        assertTrue(failure.failed)
        assertEquals("cameraIdList failed", output.getString("error"))
        assertEquals("panther", output.getJSONObject("device").getString("device"))
        assertEquals(
            emptySet<String>(),
            SCHEMA_1_DEVICE_KEYS.toSet() - keysOf(output.getJSONObject("device")),
            "a failure report must still identify the phone",
        )
    }

    // --- fix 2: the gate fails closed -------------------------------------------------------

    /**
     * The closed gate, exercised at every level. The regression this guards is a string
     * comparison: schema 1 advertised manual controls whenever the level was not literally
     * "LEGACY", so EXTERNAL and any unseen level passed.
     */
    @Test
    fun `manual controls are advertised only on levels that honour them`() {
        assertTrue(hardwareLevelFromLevelName("LEVEL_3").let { gateManual(it, true) })
        assertTrue(hardwareLevelFromLevelName("FULL").let { gateManual(it, true) })
        assertTrue(hardwareLevelFromLevelName("LIMITED").let { gateManual(it, true) })

        assertFalse(hardwareLevelFromLevelName("LEGACY").let { gateManual(it, true) })
        assertFalse(hardwareLevelFromLevelName("EXTERNAL").let { gateManual(it, true) })
        assertFalse(hardwareLevelFromLevelName("UNKNOWN").let { gateManual(it, true) })
        assertFalse(hardwareLevelFromLevelName("SOMETHING_NEW").let { gateManual(it, true) })

        // Positive evidence on both sides is required: a capable level without the capability
        // is not support either.
        assertFalse(hardwareLevelFromLevelName("LEVEL_3").let { gateManual(it, false) })

        // Raw platform integers map into the closed set, and an absent value is not a level.
        assertEquals(HardwareLevel.UNKNOWN, hardwareLevelFrom(RAW_HARDWARE_LEVEL_ABSENT))
        assertEquals(HardwareLevel.UNKNOWN, hardwareLevelFrom(99))
        assertEquals(HardwareLevel.LEVEL_3, hardwareLevelFrom(RAW_HARDWARE_LEVEL_LEVEL_3))
    }

    /** The schema-1 flag name is retained, delegates to the gate, and fails closed with it. */
    @Test
    @Suppress("DEPRECATION")
    fun `manualControlsHonest alias reports the fail closed value`() {
        val legacy = sampleLens().copy(hardwareLevel = "LEGACY", supportsManualSensor = true)
        assertFalse(legacy.manualControlsHonest, "LEGACY must no longer read as honest")
        assertFalse(legacy.manualControlsAdvertised)

        val level3 = sampleLens().copy(hardwareLevel = "LEVEL_3", supportsManualSensor = true)
        assertTrue(level3.manualControlsHonest)
        assertEquals(level3.manualControlsAdvertised, level3.manualControlsHonest)
    }

    // --- restored names as aliases ----------------------------------------------------------

    /**
     * Every restored schema-1 name reads the same value as its schema-2 counterpart. They are
     * computed properties rather than copies precisely so this cannot drift; the assertions
     * are here to fail loudly if someone converts one back into a stored field.
     */
    @Test
    fun `schema 1 aliases mirror the schema 2 fields`() {
        val lens = sampleLens()
        assertEquals(lens.cameraId, lens.id)
        assertEquals(lens.jpegWidth, lens.maxJpegWidth)
        assertEquals(lens.jpegHeight, lens.maxJpegHeight)
        assertEquals(50, lens.isoRange?.first)
        assertEquals(3200, lens.isoRange?.last)
        assertEquals(77_735L, lens.exposureRangeNs?.first)
        assertEquals(10_492_244_195L, lens.exposureRangeNs?.last)

        val unknownSize = lens.copy(jpegWidth = null, jpegHeight = null)
        assertEquals(0, unknownSize.maxJpegWidth, "an unknown width must read as schema 1's 0")
        assertEquals(0, unknownSize.maxJpegHeight)

        // A reversed range is not a range; both consumers already treat null as unavailable.
        val reversed = lens.copy(isoMin = 3200, isoMax = 50)
        assertNull(reversed.isoRange)
    }

    // --- fix 3: size and zoom resolution ----------------------------------------------------

    /**
     * The vivo I2203 case, in miniature: the binned list says 3840x2160 and the high-resolution
     * list says 8160x6120. The larger, 4:3 answer must win, because that is the sensor.
     */
    @Test
    fun `high resolution sizes are merged into the reported maximum`() {
        val binned = listOf(ProbeSize(3840, 2160), ProbeSize(4000, 3000))
        val highRes = listOf(ProbeSize(8160, 6120))
        val best = bestJpegSize(binned, highRes)
        assertNotNull(best)
        assertEquals(8160, best?.width)
        assertEquals(6120, best?.height)

        // Area decides; aspect ratio only breaks an exact tie, and then prefers 4:3.
        val tie = bestJpegSize(listOf(ProbeSize(4000, 3000)), listOf(ProbeSize(4000, 2250)))
        assertEquals(3000, tie?.height)

        // Invalid sizes are ignored rather than becoming a 0x0 maximum.
        val invalid = bestJpegSize(listOf(ProbeSize(0, 0)), emptyList())
        assertNull(invalid)

        val record = SizeRecord.of(ProbeSize(4080, 3072))
        assertNotNull(record)
        assertTrue((record?.megapixels ?: 0f) > 12f)
    }

    /** Below API 30 the zoom range key is absent, so the digital-zoom fallback must carry it. */
    @Test
    fun `zoom falls back to the digital zoom maximum below api 30`() {
        assertEquals(10f, resolveMaxZoomRatio(null, 10f))
        assertEquals(8f, resolveMaxZoomRatio(listOf(1f, 8f), 10f))
        // An unusable API-30 range falls through to the fallback instead of being reported.
        assertEquals(10f, resolveMaxZoomRatio(listOf(1f, 0.5f), 10f))
        assertNull(resolveMaxZoomRatio(listOf(1f, Float.NaN), null))
        assertNull(resolveMaxZoomRatio(null, null))
    }

    // --- round trip -------------------------------------------------------------------------

    /** A schema-2 document the probe produced can be read back to the same values. */
    @Test
    fun `schema 2 output round trips through the parser`() {
        val original = ProbeReport(
            device = sampleDevice(),
            lenses = listOf(
                sampleLens(),
                sampleLens().copy(cameraId = "0.1", parentId = "0", isPhysical = true),
            ),
            notes = listOf("physical sub-cameras walked"),
        )
        val reparsed = parseProbeReport(original.toJson())

        assertEquals(original.device, reparsed.device)
        assertEquals(original.lenses.size, reparsed.lenses.size)
        assertEquals(original.lenses[0].cameraId, reparsed.lenses[0].cameraId)
        assertEquals(original.lenses[0].jpegWidth, reparsed.lenses[0].jpegWidth)
        assertEquals(original.lenses[0].isoMin, reparsed.lenses[0].isoMin)
        assertEquals(original.lenses[0].exposureMaxNs, reparsed.lenses[0].exposureMaxNs)
        assertEquals(original.lenses[0].focalLengthsMm, reparsed.lenses[0].focalLengthsMm)
        assertEquals(original.lenses[1].parentId, reparsed.lenses[1].parentId)
        assertTrue(reparsed.lenses[1].isPhysical)
        assertEquals(original.notes, reparsed.notes)
        assertEquals(PROBE_SCHEMA_VERSION, reparsed.schemaVersion)
    }

    /** The vivo report's own numbers survive: the binned 8.3 MP maximum is preserved, not lost. */
    @Test
    fun `collected schema 1 values survive parsing`() {
        val file = deviceReportFiles().firstOrNull { it.name.contains("vivo") }
        assertTrue(file != null, "the vivo I2203 report must be present in docs/devices/")
        if (file == null) return
        val report = parseProbeReport(file.readText())

        assertEquals("vivo", report.device.manufacturer)
        assertEquals("I2203", report.device.model)
        assertEquals(2, report.lenses.size)
        val back = report.lenses[0]
        assertEquals("0", back.cameraId)
        assertEquals("0", back.id)
        assertEquals("LEVEL_3", back.hardwareLevel)
        assertTrue(back.supportsRaw)
        assertTrue(back.supportsManualSensor)
        assertTrue(back.supportsManualPostProcessing)
        assertEquals(50, back.isoMin)
        assertEquals(3200, back.isoMax)
        assertEquals(77_735L, back.exposureMinNs)
        assertEquals(10_492_244_195L, back.exposureMaxNs)
        assertEquals(3840, back.jpegWidth)
        assertEquals(2160, back.jpegHeight)
        assertEquals(90, back.sensorOrientation)
        assertTrue(back.flashAvailable)
        assertEquals(listOf(4.047f), back.focalLengthsMm)
        assertEquals(10f, back.maxZoomRatio)
    }

    // --- helpers ----------------------------------------------------------------------------

    private fun keysOf(json: JSONObject): Set<String> = json.keys().asSequence().toSet()

    private fun sampleDevice(): DeviceInfo = DeviceInfo(
        manufacturer = "Google",
        model = "Pixel 7",
        device = "panther",
        sdkInt = 34,
        release = "14",
    )

    private fun sampleLens(): LensCapabilities = LensCapabilities(
        cameraId = "0",
        lensFacing = "back",
        hardwareLevel = "LEVEL_3",
        supportsRaw = true,
        supportsManualSensor = true,
        supportsManualPostProcessing = true,
        isoMin = 50,
        isoMax = 3200,
        exposureMinNs = 77_735L,
        exposureMaxNs = 10_492_244_195L,
        maxZoomRatio = 10f,
        focalLengthsMm = listOf(4.047f),
        sensorOrientation = 90,
        flashAvailable = true,
        jpegWidth = 4080,
        jpegHeight = 3072,
        pixelArray = SizeRecord(4080, 3072, 12.534f),
        rawSize = SizeRecord(4080, 3072, 12.534f),
        highResJpeg = SizeRecord(8160, 6120, 49.939f),
        notes = emptyList(),
    )

    /**
     * The collected reports, located relative to whatever working directory the test runs in.
     *
     * A Gradle unit test in the `camera` module starts in `camera/`, while an IDE or a plain
     * JVM runner may start at the repo root, so both are tried before giving up. Giving up is
     * a failure, not a skip: the compatibility assertion is the point of this file.
     */
    private fun deviceReportFiles(): List<File> {
        for (candidate in DOCS_DEVICES_CANDIDATES) {
            val directory = File(candidate)
            if (!directory.isDirectory) continue
            val reports = directory.listFiles()?.filter { it.isFile && it.name.endsWith(".json") }
            if (!reports.isNullOrEmpty()) return reports.sortedBy { it.name }
        }
        return emptyList()
    }

    private companion object {

        /** Paths to docs/devices/ relative to the plausible test working directories. */
        val DOCS_DEVICES_CANDIDATES: List<String> = listOf(
            "docs/devices",
            "../docs/devices",
            "../../docs/devices",
        )
    }
}
