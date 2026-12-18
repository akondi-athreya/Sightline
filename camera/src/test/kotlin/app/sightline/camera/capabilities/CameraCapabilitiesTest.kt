package app.sightline.camera.capabilities

import app.sightline.camera.probe.LensCapabilities
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for the capability gate.
 *
 * These run on a plain JVM: [CameraCapabilities] deliberately holds no Android types, so the
 * "can the UI offer this slider" decision is verified without a device or an emulator. Each test
 * states an outcome that would flip if the gate were inverted or short-circuited.
 */
class CameraCapabilitiesTest {

    /** A lens report with everything a healthy high-end device would expose, overridable per test. */
    private fun lens(
        cameraId: String = "0",
        lensFacing: String = "BACK",
        hardwareLevel: String = "FULL",
        supportsRaw: Boolean = true,
        supportsManualSensor: Boolean = true,
        supportsManualPostProcessing: Boolean = true,
        isoMin: Int? = 50,
        isoMax: Int? = 6400,
        exposureMinNs: Long? = 1_000L,
        exposureMaxNs: Long? = 500_000_000L,
        maxZoomRatio: Float? = 8f,
        focalLengthsMm: List<Float>? = listOf(4.3f, 6.0f),
        sensorOrientation: Int = 90,
        flashAvailable: Boolean = true,
        jpegWidth: Int = 4032,
        jpegHeight: Int = 3024,
    ): LensCapabilities = LensCapabilities(
        cameraId = cameraId,
        lensFacing = lensFacing,
        hardwareLevel = hardwareLevel,
        supportsRaw = supportsRaw,
        supportsManualSensor = supportsManualSensor,
        supportsManualPostProcessing = supportsManualPostProcessing,
        isoMin = isoMin,
        isoMax = isoMax,
        exposureMinNs = exposureMinNs,
        exposureMaxNs = exposureMaxNs,
        maxZoomRatio = maxZoomRatio,
        focalLengthsMm = focalLengthsMm,
        sensorOrientation = sensorOrientation,
        flashAvailable = flashAvailable,
        jpegWidth = jpegWidth,
        jpegHeight = jpegHeight,
    )

    @Test
    fun legacyDeviceThatClaimsManualSensorCannotExposeIsoControl() {
        val capabilities = CameraCapabilities.from(
            lens(hardwareLevel = "LEGACY", supportsRaw = false),
        )

        assertFalse(
            "LEGACY hardware reports manual sensor support and then ignores it; ISO must stay gated",
            capabilities.canSetIso,
        )
        assertFalse("shutter control must be gated by the same manual-control decision", capabilities.canSetShutter)
        assertFalse("manual focus must be gated by the same manual-control decision", capabilities.canSetManualFocus)
        assertFalse(capabilities.canUseManualControls)
        assertFalse(capabilities.canShootRaw)
        assertFalse("nothing manual is on offer, so the pro section must be hidden", capabilities.supportsAnyManualControl)

        // The reported range is still a fact about the hardware and is kept for diagnostics,
        // even though the control it would drive is disabled.
        assertEquals(50..6400, capabilities.isoRange)
    }

    @Test
    fun legacyHardwareStaysGatedEvenWhenTheProbeIsOptimistic() {
        val capabilities = CameraCapabilities(
            hardwareLevel = "LEGACY",
            supportsRawCapture = true,
            supportsManualSensor = true,
            manualControlsHonest = true,
            isoRange = 50..6400,
            shutterRangeNs = 1_000L..500_000_000L,
            maxZoomRatio = 8f,
            flashAvailable = true,
            sensorJpegWidth = 4032,
            sensorJpegHeight = 3024,
        )

        assertFalse(
            "an optimistic honesty flag must not be able to un-gate LEGACY hardware",
            capabilities.canSetIso,
        )
        assertFalse(capabilities.canSetShutter)
        assertFalse(capabilities.canUseManualControls)
    }

    @Test
    fun dishonestProbeDisablesManualControlsOnFullHardware() {
        val capabilities = CameraCapabilities(
            hardwareLevel = "FULL",
            supportsRawCapture = true,
            supportsManualSensor = true,
            manualControlsHonest = false,
            isoRange = 50..6400,
            shutterRangeNs = 1_000L..500_000_000L,
            maxZoomRatio = 8f,
            flashAvailable = true,
            sensorJpegWidth = 4032,
            sensorJpegHeight = 3024,
        )

        assertFalse("the honesty verdict must be able to disable ISO on its own", capabilities.canSetIso)
        assertFalse(capabilities.canSetShutter)
        assertFalse(capabilities.canSetManualFocus)
        assertTrue("RAW capture is not a manual control, so it stays available", capabilities.canShootRaw)
    }

    @Test
    fun lensWithoutRawSupportCannotShootRaw() {
        val capabilities = CameraCapabilities.from(lens(supportsRaw = false))

        assertFalse(capabilities.canShootRaw)
        assertTrue("the rest of a FULL lens must be unaffected by the missing RAW support", capabilities.canSetIso)
        assertTrue(capabilities.canSetShutter)
    }

    @Test
    fun missingRangesDisableControlsInsteadOfCrashing() {
        val capabilities = CameraCapabilities.from(
            lens(isoMin = null, isoMax = null, exposureMinNs = null, exposureMaxNs = null, maxZoomRatio = null),
        )

        // Ranges are reported hardware facts and stay populated for diagnostics; the gate is
        // what refuses them. A reversed range must never enable a control.
        assertEquals(6400..50, capabilities.isoRange)
        assertFalse("a reversed ISO range must not enable ISO", capabilities.canSetIso)
        assertFalse("a reversed shutter range must not enable shutter", capabilities.canSetShutter)
        assertFalse(CameraCapabilities.isUsable(capabilities.isoRange))
        assertFalse(capabilities.canZoom)
        // Manual focus does not depend on the ISO or shutter ranges, so it survives their absence.
        assertTrue(capabilities.canSetManualFocus)
        assertTrue(capabilities.supportsAnyManualControl)
        assertTrue("RAW capture does not depend on the manual ranges", capabilities.canShootRaw)
    }

    @Test
    fun reversedRangesAreRejectedRatherThanTrusted() {
        val capabilities = CameraCapabilities.from(
            lens(isoMin = 6400, isoMax = 50, exposureMinNs = 500_000_000L, exposureMaxNs = 1_000L),
        )

        // Ranges are reported hardware facts and stay populated for diagnostics; the gate is
        // what refuses them. A reversed range must never enable a control.
        assertEquals(6400..50, capabilities.isoRange)
        assertFalse("a reversed ISO range must not enable ISO", capabilities.canSetIso)
        assertFalse("a reversed shutter range must not enable shutter", capabilities.canSetShutter)
        assertFalse(CameraCapabilities.isUsable(capabilities.isoRange))
    }

    @Test
    fun fullDeviceWithRawExposesEveryControl() {
        val capabilities = CameraCapabilities.from(lens())

        assertTrue(capabilities.canShootRaw)
        assertTrue(capabilities.canSetIso)
        assertTrue(capabilities.canSetShutter)
        // EV is not derivable from the probe record; it is refined from ExposureState at bind
        // time, so a freshly-built capability set must fail closed rather than assume it.
        assertFalse("EV stays unknown until the session refines it", capabilities.canSetEv)
        assertTrue(capabilities.canSetManualFocus)
        assertTrue(capabilities.canZoom)
        assertTrue(capabilities.canUseManualControls)
        assertTrue(capabilities.supportsAnyManualControl)
        assertTrue(capabilities.flashAvailable)
        assertFalse(capabilities.isLegacyHardware)

        assertEquals(50..6400, capabilities.isoRange)
        assertEquals(1_000L..500_000_000L, capabilities.shutterRangeNs)
        assertEquals(8f, capabilities.maxZoomRatio ?: 0f, 0.0001f)
    }

    @Test
    fun zoomNeedsARangeAboveOne() {
        val noZoom = CameraCapabilities.from(lens(maxZoomRatio = 1f))
        assertFalse("a fixed-focus, non-zooming lens must not offer a zoom control", noZoom.canZoom)

        val zoom = CameraCapabilities.from(lens(maxZoomRatio = 1.01f))
        assertTrue(zoom.canZoom)
    }

    @Test
    fun aspectRatiosFollowSensorGeometry() {
        val fourByThreeSensor = CameraCapabilities.from(lens(jpegWidth = 4032, jpegHeight = 3024))
        assertEquals(
            listOf(
                CaptureAspectRatio.RATIO_4_3,
                CaptureAspectRatio.RATIO_16_9,
                CaptureAspectRatio.RATIO_1_1,
            ),
            fourByThreeSensor.aspectRatios,
        )

        // A small 4:3 sensor can still crop to 4:3 and to 1:1, but a 16:9 crop would be 360 px tall.
        val smallSensor = CameraCapabilities.from(lens(jpegWidth = 640, jpegHeight = 480))
        assertEquals(
            listOf(CaptureAspectRatio.RATIO_4_3, CaptureAspectRatio.RATIO_1_1),
            smallSensor.aspectRatios,
        )

        val unknownGeometry = CameraCapabilities.from(lens(jpegWidth = 0, jpegHeight = 0))
        assertTrue("unknown sensor size must offer no ratio at all", unknownGeometry.aspectRatios.isEmpty())
    }
}
