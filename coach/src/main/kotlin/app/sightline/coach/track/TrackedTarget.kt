package app.sightline.coach.track

import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * An axis-aligned subject rectangle in normalised frame coordinates, where
 * (0,0) is the top-left of the analysed frame and (1,1) is the bottom-right.
 *
 * This type is deliberately local to the track package rather than shared with
 * `coach.guidance`. The tracker must be testable and compilable on its own: the
 * moment it imports the guidance model, every tracker test drags in the solver,
 * and a change in the solver's coordinate conventions can silently reinterpret
 * tracker state. One small rect type on each side of that boundary is cheaper
 * than the coupling.
 *
 * The rect is not clamped to 0..1. A detector may legitimately report a box
 * that pokes off the edge of the frame, and clamping inside the value type
 * would hide that from the tracker; [isValid] therefore checks well-formedness
 * (finite, positive extent) and not containment.
 */
data class TrackRect(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
) {
    /** Horizontal centre, in normalised units. */
    val cx: Float
        get() = (left + right) * 0.5f

    /** Vertical centre, in normalised units. */
    val cy: Float
        get() = (top + bottom) * 0.5f

    /** Width in normalised units; may be negative or zero for a malformed rect. */
    val width: Float
        get() = right - left

    /** Height in normalised units; may be negative or zero for a malformed rect. */
    val height: Float
        get() = bottom - top

    /** Area in normalised units squared, and 0 for anything degenerate. */
    val area: Float
        get() = if (width <= 0f || height <= 0f) 0f else width * height

    /**
     * True when the rect is usable as a subject box: every edge is finite and
     * the rect encloses a non-trivial area.
     *
     * The tolerance is [MIN_EXTENT] rather than exactly zero so that a detector
     * rounding a box down to a hairline (a sub-pixel subject at the far edge of
     * the frame) is rejected too. A box that thin carries no positional
     * information worth smoothing, and letting it through would divide by a
     * near-zero union inside [iou].
     */
    fun isValid(): Boolean =
        left.isFinite() && top.isFinite() && right.isFinite() && bottom.isFinite() &&
            width > MIN_EXTENT && height > MIN_EXTENT

    /**
     * Intersection over union with [other], in 0..1.
     *
     * Returns 0 when either rect is invalid, and 0 rather than NaN whenever the
     * arithmetic stops being representable, because association runs this on
     * every incoming detection and a NaN leaking into a threshold comparison
     * silently evaluates every `>=` as false - which restarts the tracker on
     * every frame instead of coasting.
     *
     * The finiteness checks are not decoration. `isValid()` only requires the
     * edges to be finite, and `area` is `width * height` in [Float]: at
     * coordinates around 1e19 the area overflows to `Infinity`, the union
     * becomes `Inf + Inf - Inf = NaN`, and `coerceIn(0f, 1f)` passes NaN
     * straight through. That is reachable from a detector that emits absurd
     * coordinates, and it is the one input the contract above promised to
     * handle.
     */
    fun iou(other: TrackRect): Float {
        if (!isValid() || !other.isValid()) return 0f
        val overlapX = min(right, other.right) - max(left, other.left)
        val overlapY = min(bottom, other.bottom) - max(top, other.top)
        if (overlapX <= 0f || overlapY <= 0f) return 0f
        val intersection = overlapX * overlapY
        if (!intersection.isFinite()) return 0f
        val union = area + other.area - intersection
        if (!union.isFinite() || union <= 0f) return 0f
        val ratio = intersection / union
        return if (ratio.isFinite()) ratio.coerceIn(0f, 1f) else 0f
    }

    /**
     * The rect grown outward by [by] normalised units on every edge.
     *
     * Negative values are clamped to zero so this is never a silent shrink; a
     * caller asking for a halo wants a halo.
     */
    fun expanded(by: Float): TrackRect {
        val d = max(0f, by)
        return TrackRect(left = left - d, top = top - d, right = right + d, bottom = bottom + d)
    }

    /**
     * Euclidean distance between this rect's centre and [other]'s, in
     * normalised frame units.
     *
     * This is the metric the tracker uses for re-acquisition. IoU is a poor
     * gate for that job: after a few coasted frames the stale rect may sit
     * beside the subject rather than on it, so a genuine re-sighting can score
     * a near-zero IoU purely because the boxes barely overlap, even though the
     * centres are centimetres apart on screen. Centre distance degrades
     * gracefully in exactly that case.
     */
    fun centerDistance(other: TrackRect): Float {
        val dx = cx - other.cx
        val dy = cy - other.cy
        return sqrt(dx * dx + dy * dy)
    }

    companion object {
        /** Smallest extent, in normalised units, that counts as a real box. */
        private const val MIN_EXTENT = 1e-4f
    }
}

/**
 * Where a [TrackedTarget]'s rectangle came from on the frame that produced it.
 *
 * The guidance solver uses this to soften its instructions: a COASTED box is a
 * stale truth and should not drive a new "move left" command, whereas a
 * DETECTED box is a fresh measurement.
 */
enum class TrackSource {
    /** Measured this frame and trusted as the same subject. */
    DETECTED,

    /**
     * Measured this frame but only weakly associated with the tracked subject,
     * so the emitted rect is mostly the previous estimate with a small
     * correction (see [TargetTracker]'s hysteresis band).
     */
    PREDICTED,

    /** Not measured this frame; the last known rect is being held. */
    COASTED,
}

/**
 * One frame's view of the tracked subject.
 *
 * @param rect the rect to draw / hand to the solver.
 * @param confidence 0..1, how much the tracker believes this frame. It is 1.0
 *   on a fresh measurement, dips inside the hysteresis band, and multiplies by
 *   [TrackerConfig.confidenceDecay] on every coasted frame.
 * @param ageFrames updates since this subject was established: 0 on the frame
 *   it was first seen, +1 on every later update including coasted ones. It is
 *   the tracker's identity token - if it resets, the subject was replaced, and
 *   the tests use exactly that to prove no identity swap happened.
 * @param missingFrames consecutive frames with no usable measurement.
 * @param source how [rect] was produced this frame.
 */
data class TrackedTarget(
    val rect: TrackRect,
    val confidence: Float,
    val ageFrames: Int,
    val missingFrames: Int,
    val source: TrackSource,
)
