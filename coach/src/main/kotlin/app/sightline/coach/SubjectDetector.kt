package app.sightline.coach

import app.sightline.coach.analysis.AnalysisFrame
import app.sightline.coach.detect.DetectRect

/**
 * The seam between the coach and whatever finds the subject.
 *
 * WHY an interface with no Android in it: the real implementation is ML Kit
 * subject segmentation running on the analysis executor, and it cannot be
 * instantiated, configured or awaited in a JVM unit test. Everything the coach
 * decides depends only on the rectangle this returns, so the rectangle is the
 * whole contract - the controller never asks how it was produced, never asks for
 * a confidence, and never holds the detector alive.
 *
 * The contract for an implementation:
 *
 * - **Pure with respect to the frame.** [detect] must be a function of [frame]
 *   alone (plus whatever model state the implementation owns). It must not
 *   read the clock, because the controller drives all timing from frame
 *   timestamps and a detector with its own notion of now makes the two
 *   disagree.
 * - **Synchronous and non-blocking.** It is called once per preview frame on
 *   the analysis thread. An implementation that needs an inference budget
 *   should skip frames itself and return null rather than block.
 * - **Honest about failure.** Return null when there is no subject. Do NOT
 *   return a zero-area or NaN rect as a stand-in: the controller treats those
 *   as "no detection" anyway (see [CoachController]), but returning null is the
 *   contract and the cheap path.
 * - **Frame coordinates.** The rect is normalised `0f..1f` with the origin at
 *   the top-left of the ANALYSED frame - the same space as
 *   [app.sightline.coach.score.SceneFeatures.subjectBounds] and the same space
 *   the scanned target box is in, so the two can be compared directly. It is
 *   NOT screen space; the controller does the sensor-to-screen mapping itself
 *   when it needs to draw something.
 */
fun interface SubjectDetector {

    /**
     * Finds the subject in [frame], or returns null when there is none.
     *
     * @param frame the analysis frame the detector should look at. The same
     *   object the coach was given for this frame.
     * @return the subject box in normalised frame coordinates, or null.
     */
    fun detect(frame: AnalysisFrame): DetectRect?
}

/**
 * A [SubjectDetector] that returns whatever the test tells it to.
 *
 * WHY it lives in main sources rather than in the test file: the same double is
 * useful to the presenter while the ML Kit detector is still being written
 * (point the app at a fixed box and prove the whole loop - scan, guide, zoom,
 * capture - before any model exists), and a test double that only exists inside
 * one test class gets copied into the next one. It is pure Kotlin and adds no
 * dependency.
 *
 * Not thread safe, like the detector contract it stands in for: set [rect]
 * before feeding the frame.
 *
 * @param rect the rectangle [detect] returns. Assign a new value at any time;
 *   null means "no subject this frame".
 */
class FakeDetector(
    var rect: DetectRect? = null,
) : SubjectDetector {

    /** The last frame [detect] was called with, for assertions. */
    var lastFrame: AnalysisFrame? = null
        private set

    /** How many times [detect] has been called. */
    var callCount: Int = 0
        private set

    override fun detect(frame: AnalysisFrame): DetectRect? {
        lastFrame = frame
        callCount++
        return rect
    }
}
