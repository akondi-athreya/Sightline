package app.sightline.coach

import app.sightline.coach.detect.DetectRect

/**
 * A [SubjectDetector] that returns whatever the test tells it to.
 *
 * WHY it lives in the test tree: it is a test double, and a test double must not
 * be shipped in the app. It was previously in main sources so that the presenter
 * could point the app at a fixed box while the ML Kit detector was still being
 * written - but a debug affordance is not a reason to put unshipped test code on
 * the release classpath, where it is dead weight, a second thing to keep
 * compiling against the detector seam, and a false impression of a detector
 * implementation to anyone reading the module. The presenter's stand-in, when it
 * still needs one, belongs in its own debug source set; this copy exists for the
 * unit tests, and it is the only copy.
 *
 * It is pure Kotlin with no dependency of its own, so moving it costs nothing.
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
    var lastFrame: CoachFrame? = null
        private set

    /** How many times [detect] has been called. */
    var callCount: Int = 0
        private set

    override fun detect(frame: CoachFrame): DetectRect? {
        lastFrame = frame
        callCount++
        return rect
    }
}
