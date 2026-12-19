package app.sightline.coach.detect

/**
 * What one detection run concluded, in a form the rest of the coach can hold on to.
 *
 * WHY this type exists at all when [SubjectDetector][app.sightline.coach.SubjectDetector]
 * already answers with a [DetectRect]: the rectangle is the only thing the controller
 * *decides* on, but the detector also has to remember the answer between runs (see the
 * throttle in `MlKitSubjectDetector`) and the debugging story needs to know which engine
 * produced it and when. This value carries exactly that, and nothing that a caller could
 * use to couple itself to ML Kit.
 *
 * It is pure Kotlin on purpose - no Android, no ML Kit, no clock. That is what lets
 * [DetectionMathTest] compile and run in a plain JVM with kotlinc and JUnit, with no
 * emulator and no device.
 *
 * @property bounds the detected subject box in normalised `0f..1f` frame coordinates, or
 *   null when the run found no subject. Null is the honest "nothing here" answer; a
 *   zero-area or NaN rect is not (see [DetectRect.INVALID]).
 * @property confidence a `0f..1f` score for [bounds]. `0f` when the engine found a box but
 *   publishes no score for it - that is [DetectionBox.UNSCORED], which means "not
 *   measured", not "certainly wrong". Read it as a relative ordering hint only.
 * @property source which engine produced this, e.g. `mlkit-object-detection:17.0.2`. A
 *   plain string rather than an enum so that a new engine does not change a sealed type
 *   that the whole coach would have to be recompiled against.
 * @property timestampMs the `CoachFrame.timestampMs` of the frame this result came from.
 *   This is the frame's capture clock, not the completion clock, so a result can be aged
 *   against later frames. `0L` for [NONE].
 */
data class DetectionResult(
    val bounds: DetectRect?,
    val confidence: Float,
    val source: String,
    val timestampMs: Long,
) {

    companion object {

        /** The empty result: nothing detected, no score, no engine, no timestamp. */
        val NONE: DetectionResult = DetectionResult(
            bounds = null,
            confidence = 0f,
            source = SOURCE_NONE,
            timestampMs = 0L,
        )

        /** [source] value for a result that did not come from an engine at all. */
        const val SOURCE_NONE: String = "none"
    }
}

/**
 * One axis-aligned detection box in PIXEL coordinates of the image that was handed to the
 * engine, with an optional score.
 *
 * WHY a separate type from [DetectRect]: [DetectRect] is normalised and unit-free by
 * definition, and its KDoc is explicit that it never validates or clamps implicitly. A
 * raw engine box is the opposite - pixels, possibly outside the image, and sometimes with
 * a score and sometimes without. Keeping the two apart means the pixel-space box can be
 * checked and normalised in one pure function ([normalise]) instead of every caller
 * remembering which space it is holding.
 *
 * @property left pixel x of the left edge. May be negative or exceed the image width.
 * @property top pixel y of the top edge. May be negative or exceed the image height.
 * @property right pixel x of the right edge.
 * @property bottom pixel y of the bottom edge.
 * @property confidence the engine's score for this box, or [UNSCORED] when it publishes
 *   none.
 */
data class DetectionBox(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
    val confidence: Float = UNSCORED,
) {

    /**
     * Area in square pixels, never negative.
     *
     * A box whose corners are the wrong way round (right < left) or degenerate has zero
     * area rather than a negative one, so that [largestRegionToRect] can compare areas
     * without a special case for corrupt input.
     */
    val area: Float
        get() = maxOf(0f, right - left) * maxOf(0f, bottom - top)

    companion object {

        /**
         * Score used when the engine found a box but publishes no confidence for it.
         *
         * ML Kit's object detector exposes confidences per *label*, never per bounding
         * box, so a box can legitimately arrive unscored. `0f` is chosen over `1f`
         * because a consumer that thresholds on confidence should treat "not measured" as
         * "do not trust this", which is the fail-safe direction.
         */
        const val UNSCORED: Float = 0f
    }
}

/**
 * Picks the largest box by area, or null when there is nothing to pick.
 *
 * Deterministic by construction, because the same frame must always produce the same
 * answer or the coach's smoothing will see phantom motion:
 *
 * 1. larger area wins;
 * 2. on exactly equal area, the higher [DetectionBox.confidence] wins;
 * 3. on equal area and equal confidence, the earlier index wins - the scan keeps the
 *    incumbent and only replaces it on a strictly better candidate, so a tie never
 *    promotes the later box.
 *
 * Comparisons are exact (`>`), not epsilon-based, for the same determinism reason: an
 * epsilon would make the winner depend on the order of near-equal areas in a way that is
 * invisible at the call site. Engine boxes are integer pixels converted to float, so exact
 * ties are the common case and are handled by rules 2 and 3.
 *
 * @param rects candidate boxes, in engine order. Empty or degenerate boxes (zero area) are
 *   still eligible only if every candidate is degenerate, in which case the first one
 *   wins; callers that want them excluded should filter before calling.
 * @return the winning box, or null when [rects] is empty.
 */
fun largestRegionToRect(rects: List<DetectionBox>): DetectionBox? {
    var best: DetectionBox? = null
    for (candidate in rects) {
        val incumbent = best
        if (incumbent == null) {
            best = candidate
            continue
        }
        if (candidate.area > incumbent.area) {
            best = candidate
        } else if (candidate.area == incumbent.area && candidate.confidence > incumbent.confidence) {
            best = candidate
        }
    }
    return best
}

/**
 * Converts a pixel-space [box] into a normalised [DetectRect] by dividing by the image
 * dimensions and clamping into the unit square.
 *
 * WHY the clamp lives here and not in [DetectRect]: `DetectRect` deliberately does not
 * validate implicitly, so the policy has to be stated exactly once, at the boundary where
 * pixel data from an engine becomes coach data. Clamping is delegated to
 * [DetectRect.clamped] so that there is one implementation of "force into 0..1 and keep
 * left <= right" in the codebase.
 *
 * A box that lies entirely outside the image collapses onto the nearest edge and comes
 * back with zero area, which is a legitimate "nothing visible" answer rather than an
 * error. A non-finite coordinate has no meaningful clamp, so it also comes back invalid.
 *
 * @param box the pixel box from the engine.
 * @param imageWidth width of the image the box is expressed in, `> 0`.
 * @param imageHeight height of the image the box is expressed in, `> 0`.
 * @return the normalised rect, or [DetectRect.INVALID] when either dimension is not
 *   positive (a zero dimension would divide by zero and produce NaN/infinity, which must
 *   never leak into the scorer).
 */
fun normalise(box: DetectionBox, imageWidth: Int, imageHeight: Int): DetectRect {
    if (imageWidth <= 0 || imageHeight <= 0) {
        return DetectRect.INVALID
    }
    val w = imageWidth.toFloat()
    val h = imageHeight.toFloat()
    return DetectRect(
        left = box.left / w,
        top = box.top / h,
        right = box.right / w,
        bottom = box.bottom / h,
    ).clamped()
}

/**
 * [normalise], corrected for the frame's rotation.
 *
 * WHY this is not folded into [normalise]: the rotation swap is a property of *how the
 * image was handed to the engine*, not of the maths. An engine that is given
 * `rotationDegrees` and applies it internally reports its boxes in the UPRIGHT image, so
 * for a 90 or 270 degree rotation the upright image is `height x width`, not
 * `width x height`. Dividing by the unrotated dimensions there yields a rect that is
 * silently wrong by an aspect-ratio factor, which the controller would then try to match
 * against a target box - a bug that looks like a badly placed overlay rather than a maths
 * error.
 *
 * @param box the pixel box from the engine, in upright image coordinates.
 * @param imageWidth width of the UNROTATED buffer that was fed to the engine, `> 0`.
 * @param imageHeight height of the UNROTATED buffer that was fed to the engine, `> 0`.
 * @param rotationDegrees the rotation applied to that buffer to make it upright.
 * @return the normalised rect, or [DetectRect.INVALID] for a non-positive dimension.
 */
fun normaliseUpright(
    box: DetectionBox,
    imageWidth: Int,
    imageHeight: Int,
    rotationDegrees: Int,
): DetectRect {
    val quarterTurn = ((rotationDegrees % FULL_TURN_DEGREES) + FULL_TURN_DEGREES) % FULL_TURN_DEGREES
    val swapped = quarterTurn == QUARTER_TURN_DEGREES || quarterTurn == THREE_QUARTER_TURN_DEGREES
    return if (swapped) {
        normalise(box, imageHeight, imageWidth)
    } else {
        normalise(box, imageWidth, imageHeight)
    }
}

/**
 * True when a detection run is allowed to start now, i.e. when at least [minIntervalMs]
 * has elapsed since [lastRunMs].
 *
 * WHY a backwards clock returns true: [lastRunMs] is a frame timestamp, and a frame stream
 * can restart (a new camera session, a new analyser, a sensor reset) so that the next
 * timestamp is *smaller* than the last one. Freezing in that case would mean the detector
 * never runs again for the life of the process - a silent, permanent "no subject" that no
 * log line would explain. Running one extra detection is the cheap failure; freezing is
 * the expensive one. The same rule covers arithmetic overflow when [lastRunMs] is
 * [Long.MIN_VALUE] (the "never run" sentinel), because the difference comes back negative.
 *
 * A negative or zero [minIntervalMs] means "no throttle" and therefore always runs.
 *
 * @param lastRunMs the timestamp of the last accepted run, or [Long.MIN_VALUE] if none.
 * @param nowMs the timestamp of the frame under consideration, from
 *   `CoachFrame.timestampMs`.
 * @param minIntervalMs minimum spacing between runs, in milliseconds.
 * @return true when the detector should start a run for this frame.
 */
fun shouldRun(lastRunMs: Long, nowMs: Long, minIntervalMs: Long): Boolean {
    val elapsed = nowMs - lastRunMs
    if (elapsed < 0L) {
        // Either the clock went backwards or the subtraction overflowed from a sentinel.
        // Both mean "we cannot prove the interval has elapsed", and running is safer.
        return true
    }
    return elapsed >= minIntervalMs
}

/** Degrees in a full turn, for [normaliseUpright]'s modulo. */
private const val FULL_TURN_DEGREES: Int = 360

/** One quarter turn in degrees. */
private const val QUARTER_TURN_DEGREES: Int = 90

/** Three quarter turns in degrees. */
private const val THREE_QUARTER_TURN_DEGREES: Int = 270
