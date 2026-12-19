package app.sightline.coach.detect

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

/**
 * Pins the detector selection rule.
 *
 * WHY this test exists: the choice of detector is a product decision, not an implementation
 * detail. When the model asset is packaged the app uses MediaPipe person segmentation; when it
 * is not, the app runs the camera with no subject finder rather than shipping a worse detector.
 * An edit that quietly changes either branch fails here.
 */
class DetectorSelectionTest {

    @Test
    fun `model asset present selects the MediaPipe person detector`() {
        assertEquals(DetectorKind.MEDIAPIPE_PERSON, chooseDetector(hasMediaPipeAssets = true))
    }

    @Test
    fun `model asset absent selects no detector rather than a worse one`() {
        assertEquals(DetectorKind.NONE, chooseDetector(hasMediaPipeAssets = false))
    }

    @Test
    fun `the preference order is MediaPipe then nothing`() {
        assertEquals(
            listOf(DetectorKind.MEDIAPIPE_PERSON, DetectorKind.NONE),
            DETECTOR_PREFERENCE_ORDER,
        )
    }

    @Test
    fun `NONE is the last resort, never the first choice`() {
        assertEquals(DetectorKind.NONE, DETECTOR_PREFERENCE_ORDER.last())
        assertEquals(DetectorKind.MEDIAPIPE_PERSON, DETECTOR_PREFERENCE_ORDER.first())
    }

    @Test
    fun `selection is pure`() {
        repeat(100) {
            assertEquals(DetectorKind.MEDIAPIPE_PERSON, chooseDetector(hasMediaPipeAssets = true))
            assertEquals(DetectorKind.NONE, chooseDetector(hasMediaPipeAssets = false))
        }
    }

    @Test
    fun `every input answers`() {
        assertEquals(2, DetectorKind.entries.size)
        DetectorKind.entries.forEach { kind ->
            assertEquals(kind, DetectorKind.valueOf(kind.name))
        }
    }
}
