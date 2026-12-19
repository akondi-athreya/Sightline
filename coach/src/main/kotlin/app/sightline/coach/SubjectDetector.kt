package app.sightline.coach

import app.sightline.coach.detect.DetectRect

/**
 * The seam between the coach and whatever finds the subject.
 *
 * WHY an interface with no Android in it: the real implementation is ML Kit subject
 * detection running on the analysis executor, and it cannot be instantiated, configured or
 * awaited in a JVM unit test. Everything the coach decides depends only on the rectangle
 * this returns, so the rectangle is the whole contract - the controller never asks how it
 * was produced, never asks for a confidence, and never holds the detector alive.
 *
 * The frame it is handed is the coach's own [CoachFrame], not the camera module's
 * `AnalysisFrame`: the coach module is pure Kotlin and must not depend on the Android camera
 * module (see [CoachFrame] for the boundary and the one-line mapping the camera module
 * performs). A detector therefore sees the same pixels the coach measures its exposure
 * from, without either side owning the other's type.
 *
 * The contract for an implementation:
 *
 * - **Pure with respect to the frame.** [detect] must be a function of [frame] alone (plus
 *   whatever model state the implementation owns). It must not read the wall clock -
 *   `System.currentTimeMillis`, `SystemClock.elapsedRealtime`, `nanoTime` - because the
 *   controller drives all timing from frame timestamps and a detector with its own notion of
 *   now makes the two disagree. [CoachFrame.timestampMs] is the one permitted time source,
 *   and it is monotonic: an implementation that throttles itself must measure its interval
 *   on it, not on a clock of its own.
 * - **Synchronous and non-blocking.** It is called once per preview frame on the analysis
 *   thread. An implementation that needs an inference budget should skip frames itself and
 *   return null rather than block. "Non-blocking" is literal: no `Future.get`, no
 *   `Task.get`, no latch await, no lock held across the call. Inference belongs on another
 *   thread; [detect] only decides whether to start it.
 * - **Possibly stale, by design.** Because inference is asynchronous and [detect] may not
 *   block, an implementation is allowed to return the rectangle it found on an *earlier*
 *   frame while the current run is still in flight, and it is expected to do so rather than
 *   return null - a null here means "no subject", which the controller treats as a lost
 *   subject and re-seeds its smoothing for. A returned rect is therefore at most one
 *   throttle interval old. Implementations must document that interval, and callers must
 *   treat the rect as "the subject as last seen", not "the subject in this exact frame".
 * - **Honest about failure.** Return null when there is no subject. Do NOT return a
 *   zero-area or NaN rect as a stand-in: the controller treats those as "no detection"
 *   anyway (see `CoachController`), but returning null is the contract and the cheap path.
 *   Conversely, an implementation that *did* find a subject on a previous frame and has
 *   nothing newer keeps returning that rect; only a completed run that finds nothing, or
 *   the start of the stream, yields null.
 * - **Frame coordinates.** The rect is normalised `0f..1f` with the origin at the top-left
 *   of the ANALYSED frame - the same space as
 *   [app.sightline.coach.score.SceneFeatures.subjectBounds] and the same space the scanned
 *   target box is in, so the two can be compared directly. It is NOT screen space; the
 *   controller does the sensor-to-screen mapping itself when it needs to draw something. An
 *   implementation that hands the frame to an engine which applies
 *   [CoachFrame.rotationDegrees] internally must divide by the *upright* dimensions, not the
 *   buffer's own.
 * - **Read-only buffer.** [CoachFrame.luma] is borrowed, not owned. Read it, never write to
 *   it. An implementation that needs a different layout must copy.
 * - **Fail soft.** [detect] must not throw. It is called from the camera's analysis path, so
 *   an escaping exception does not lose one detection - it tears down the analyser and the
 *   preview with it. Any failure (a malformed frame, an engine that is unavailable or has
 *   been closed, a failed or cancelled inference) maps to "no subject" and a log line naming
 *   the exception class.
 * - **Lifetime.** An implementation that owns native resources exposes a `close()` and
 *   documents it; the controller does not close the detector, its owner does.
 *
 * The shipped implementation is
 * [app.sightline.coach.detect.MlKitSubjectDetector], which is asynchronous, throttled to
 * 10 runs per second, and returns the last known rect between runs.
 */
fun interface SubjectDetector {

    /**
     * Finds the subject in [frame], or returns null when there is none.
     *
     * @param frame the frame the detector should look at. The same object the coach was
     *   given for this frame.
     * @return the subject box in normalised frame coordinates, or null.
     */
    fun detect(frame: CoachFrame): DetectRect?
}
