package app.sightline.coach.detect

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Proves the detector preference order, so nobody can silently flip the default.
 *
 * This test is pure: it touches [chooseDetector], [DetectorKind] and
 * [DETECTOR_PREFERENCE_ORDER], none of which reference an Android type, a model file or a
 * clock. It runs in a plain JVM with kotlinc and JUnit - no emulator, no device, no
 * MediaPipe model, no ML Kit model.
 *
 * The one thing it deliberately does NOT test is whether a detector *works*; that needs a
 * device and a model asset. What it tests is the decision that picks a detector, because
 * that decision is the thing a future refactor is most likely to get wrong: promoting the
 * object-detection fallback back to the default would still compile, still pass every
 * other test in the module, and quietly restore the bug this work exists to fix.
 */
class DetectorSelectionTest {

    @Test
    fun mediaPipeAssetsWinWhenBothAreAvailable() {
        assertEquals(
            "MediaPipe must outrank ML Kit when both are available",
            DetectorKind.MEDIAPIPE_PERSON,
            chooseDetector(hasMediaPipeAssets = true, hasPlayServices = true),
        )
    }

    @Test
    fun mediaPipeAssetsAreEnoughOnTheirOwn() {
        assertEquals(
            "the bundled model needs no Play services, so assets alone must select MediaPipe",
            DetectorKind.MEDIAPIPE_PERSON,
            chooseDetector(hasMediaPipeAssets = true, hasPlayServices = false),
        )
    }

    @Test
    fun missingAssetsDegradeToObjectDetectionRatherThanToNothing() {
        assertEquals(
            "a missing model asset must degrade to the ML Kit fallback, not to no detector",
            DetectorKind.MLKIT_OBJECT,
            chooseDetector(hasMediaPipeAssets = false, hasPlayServices = true),
        )
    }

    @Test
    fun nothingAvailableSelectsNoDetector() {
        assertEquals(
            DetectorKind.NONE,
            chooseDetector(hasMediaPipeAssets = false, hasPlayServices = false),
        )
    }

    @Test
    fun selectionCoversEveryCombination() {
        // Guards against a `when` that forgets an arm: all four inputs must answer, and each
        // answer must be one of the declared kinds.
        val kinds = setOf(DetectorKind.MEDIAPIPE_PERSON, DetectorKind.MLKIT_OBJECT, DetectorKind.NONE)
        for (hasAssets in booleanArrayOf(true, false)) {
            for (hasPlay in booleanArrayOf(true, false)) {
                val kind = chooseDetector(hasMediaPipeAssets = hasAssets, hasPlayServices = hasPlay)
                assertTrue(
                    "unexpected kind for assets=$hasAssets playServices=$hasPlay",
                    kinds.contains(kind),
                )
            }
        }
    }

    @Test
    fun mlKitIsNeverSelectedWhenMediaPipeAssetsExist() {
        // The explicit anti-regression assertion: whatever else changes, a build that
        // packaged the model must never fall back to the object detector's largest-object
        // heuristic.
        assertNotEquals(
            DetectorKind.MLKIT_OBJECT,
            chooseDetector(hasMediaPipeAssets = true, hasPlayServices = true),
        )
        assertNotEquals(
            DetectorKind.MLKIT_OBJECT,
            chooseDetector(hasMediaPipeAssets = true, hasPlayServices = false),
        )
    }

    @Test
    fun noDetectorIsNeverSelectedWhenAnythingIsAvailable() {
        assertNotEquals(
            DetectorKind.NONE,
            chooseDetector(hasMediaPipeAssets = true, hasPlayServices = true),
        )
        assertNotEquals(
            DetectorKind.NONE,
            chooseDetector(hasMediaPipeAssets = true, hasPlayServices = false),
        )
        assertNotEquals(
            DetectorKind.NONE,
            chooseDetector(hasMediaPipeAssets = false, hasPlayServices = true),
        )
    }

    @Test
    fun preferenceOrderIsExplicit() {
        // This is the assertion that fails if anyone reorders the defaults. It is written as
        // a literal list on purpose: the expected order is the product decision, not a
        // consequence of the implementation.
        assertEquals(
            listOf(
                DetectorKind.MEDIAPIPE_PERSON,
                DetectorKind.MLKIT_OBJECT,
                DetectorKind.NONE,
            ),
            DETECTOR_PREFERENCE_ORDER,
        )
    }

    @Test
    fun selectionFollowsThePreferenceOrder() {
        // Walk the declared order and check that the chosen kind is the first one whose
        // requirement is satisfied. This couples the decision to the published order, so the
        // two cannot drift apart.
        for (hasAssets in booleanArrayOf(true, false)) {
            for (hasPlay in booleanArrayOf(true, false)) {
                val expected = DETECTOR_PREFERENCE_ORDER.first { kind ->
                    when (kind) {
                        DetectorKind.MEDIAPIPE_PERSON -> hasAssets
                        DetectorKind.MLKIT_OBJECT -> hasPlay
                        DetectorKind.NONE -> true
                    }
                }
                assertEquals(
                    "assets=$hasAssets playServices=$hasPlay",
                    expected,
                    chooseDetector(hasMediaPipeAssets = hasAssets, hasPlayServices = hasPlay),
                )
            }
        }
    }

    @Test
    fun selectionIsPure() {
        // Same inputs, same answer, no hidden state: the composition root may call this from
        // any thread, any number of times.
        repeat(100) {
            assertEquals(
                DetectorKind.MEDIAPIPE_PERSON,
                chooseDetector(hasMediaPipeAssets = true, hasPlayServices = false),
            )
            assertEquals(
                DetectorKind.MLKIT_OBJECT,
                chooseDetector(hasMediaPipeAssets = false, hasPlayServices = true),
            )
            assertEquals(
                DetectorKind.NONE,
                chooseDetector(hasMediaPipeAssets = false, hasPlayServices = false),
            )
        }
    }
}
