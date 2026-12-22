package app.sightline.feature_camera.zoom

import app.sightline.camera.capabilities.isZoomStopSafe
import kotlin.math.abs

/**
 * The maths behind manual zoom, as pure functions.
 *
 * WHY this file exists at all: everything a camera app gets wrong about zoom is arithmetic, and
 * arithmetic buried in a `pointerInput` lambda cannot be tested - the gesture detector needs a
 * Compose runtime and a device, so a regression in the accumulation or the clamping would only
 * ever be found by a human pinching a phone. Kept here, the rules are compiled and asserted by
 * [ZoomGestureTest] on a plain JVM, and the composable in `ViewfinderScreen` is left with nothing
 * but "read the pointer events, call these three functions".
 *
 * The file is deliberately pure Kotlin: no Compose, no Android, no camera object. That is what
 * lets `:feature-camera`'s unit tests run without an emulator.
 */

/**
 * The zoom stops a chip row may offer, widest first.
 *
 * These are the ratios every phone camera actually labels on its zoom control, and the reason the
 * list is fixed rather than derived from the lens is that a chip row is read by position: a user
 * learns "0.5x 1x 2x" and expects the same three pills on every device. A lens that cannot reach
 * one of them simply does not draw it - see [visibleStops] - so the row never promises a ratio the
 * hardware will clamp away.
 */
private val ZOOM_STOP_LADDER: List<Float> = listOf(0.5f, 1f, 2f, 5f)

/**
 * How far the applied ratio may sit from a stop and still mark that stop as active.
 *
 * Relative, not absolute: 5% of 5x is a quarter of a ratio point, which is below what the readout
 * can display, while 5% of 1x is 0.05 - small enough that a 1.4x pinch does not light up "1x".
 */
private const val STOP_ACTIVE_TOLERANCE = 0.05f

/**
 * The ratio a pinch gesture asks for, from the ratio it started at.
 *
 * ## WHY the accumulation is anchored to the START ratio
 *
 * A pinch arrives as a stream of small multiplicative deltas - the gesture detector reports "this
 * event scaled by 1.02" dozens of times a second. The obvious implementation multiplies the LIVE
 * zoom level by each delta, and it is wrong: the live value is whatever the camera has got round to
 * applying, which lags the gesture, and the next delta is applied on top of a value that already
 * contains the previous one. The gesture then feeds back on itself. In practice the zoom runs away
 * - a slow pinch races to the lens's maximum in a few frames - or sticks, because a request that
 * has not landed yet is multiplied again by the next one.
 *
 * So the caller captures [startRatio] ONCE, at the moment the gesture begins, multiplies the
 * gesture's own cumulative factor by itself, and passes the product here. The result is a pure
 * function of where the fingers started and how far they have moved, which means:
 *
 *  - the same finger separation always means the same ratio, however fast or slow the gesture is;
 *  - two identical steps from the same start produce the same answer (nothing is compounded);
 *  - a dropped or rejected intermediate request cannot desynchronise the gesture from the lens,
 *    because no step reads back a value it wrote.
 *
 * ## Degenerate input
 *
 * A scale that is zero, negative, NaN or infinite is not a zoom, it is a broken event - a
 * cancelled pointer stream, a division by a zero distance between two fingers that are in the same
 * place. Returning [startRatio] leaves the lens exactly where the user found it, which is the only
 * honest answer: no ratio can be derived, so none should be invented.
 *
 * @param startRatio the ratio the lens was at when the gesture began. Non-finite input is returned
 *   unchanged, so a caller that lost track cannot turn the lens into a NaN.
 * @param scale the gesture's cumulative scale since it began: `currentSpan / spanAtStart`, or the
 *   product of the per-event zoom deltas. 2.0 means "fingers twice as far apart as at the start".
 * @param range the lens's usable range, i.e. `CameraSession.zoomRange`. The result is clamped into
 *   it, so a 1.0..4.0 lens is never asked for 8.0.
 * @return the ratio to apply, inside [range]; or [startRatio] when no ratio can be derived.
 */
fun pinchToRatio(
    startRatio: Float,
    scale: Float,
    range: ClosedFloatingPointRange<Float>,
): Float {
    // A gesture whose own numbers are not numbers has no answer. Guarding the start ratio as well
    // as the scale keeps one bad value from propagating into the camera.
    if (startRatio.isNaN() || scale.isNaN()) return startRatio
    if (startRatio.isInfinite() || scale.isInfinite()) return startRatio
    // Zero or negative: two fingers that have swapped sides, or a span that collapsed to nothing.
    if (scale <= 0f) return startRatio
    // An inverted range is not a range. `coerceIn` would throw, and throwing from a gesture handler
    // crashes the app mid-pinch.
    if (range.start > range.endInclusive) return startRatio

    // The multiplication may overflow to infinity for an absurd scale; the clamp absorbs it.
    return (startRatio * scale).coerceIn(range.start, range.endInclusive)
}

/**
 * The zoom stops the chips should offer for a lens, ascending.
 *
 * A stop is offered only when the lens can actually reach it: a 1.0..2.0 lens draws `1x  2x`, and a
 * front camera fixed at 1.0 draws a single chip - which the screen then hides, because a row of one
 * chip cannot change anything (see `ZoomUiState.showsStops`).
 *
 * A stop is ALSO offered only when the SENSOR can deliver it, which is a different question from
 * whether the lens can. [maxSafeZoom] is the ratio past which the capture is inventing pixels, so a
 * 5x chip on a phone whose sensor runs out of real detail at 2.08x is a chip that produces a
 * visibly soft photograph - and the row is a promise, so it must not offer one. The two limits are
 * applied together because either one alone would lie: the lens range says "this hardware can go
 * to 5x", the ceiling says "not with pixels it can't".
 *
 * 1.0 is the anchor: it is the lens's native field of view and the ratio every camera app treats as
 * "no zoom", so it is included whenever the range contains it. It is NOT invented when the range
 * does not contain it - a lens whose minimum is 2.0 genuinely cannot show 1x, and a chip that
 * silently clamps to 2.0 would be a lie about the hardware. It is also never removed by the
 * ceiling, because the ceiling is floored at 1.0 by construction (`maxSafeZoom`).
 *
 * @param range the lens's usable range. An inverted range yields no stops rather than throwing.
 * @param maxSafeZoom the sensor's safe ceiling for the CURRENT capture size, i.e.
 *   `CameraCapabilities.safeZoomFor(outputWidth, outputHeight)`. Default
 *   [Float.POSITIVE_INFINITY] = "no ceiling known", which keeps the lens-range-only behaviour for
 *   callers that have not measured one - so this stays source-compatible, but a caller that has a
 *   probe MUST pass it or the row will keep offering stops the sensor cannot fill.
 * @return the reachable and deliverable stops, ascending and deduplicated; empty when the lens
 *   cannot reach any of them, which the screen renders as no chip row at all.
 */
fun visibleStops(
    range: ClosedFloatingPointRange<Float>,
    maxSafeZoom: Float = Float.POSITIVE_INFINITY,
): List<Float> {
    if (range.start > range.endInclusive) return emptyList()
    if (range.start.isNaN() || range.endInclusive.isNaN()) return emptyList()
    return ZOOM_STOP_LADDER
        .filter { stop ->
            stop >= range.start &&
                stop <= range.endInclusive &&
                isZoomStopSafe(stop, maxSafeZoom)
        }
        .distinct()
        .sorted()
}

/**
 * Whether the coach may still drive the zoom for the current target.
 *
 * ## WHY this is a rule and not a detail
 *
 * The coach zooms the lens to make the subject fill the target, and it keeps doing so for as long
 * as it has a target. That is right until the user touches the zoom: a camera that keeps pulling
 * the focal length back to where a solver wants it, while two fingers are holding it somewhere
 * else, is worse than a camera that never zooms at all. The user is standing in front of the
 * subject and the solver is looking at a 640x480 thumbnail; when they disagree, the user wins, and
 * the app must stop arguing immediately rather than on the next frame it feels like.
 *
 * The override is scoped to the current target, not to the session: the next scan is a new
 * decision about a new subject, and the coach gets its zoom back then. Clearing it on `scan()` is
 * what keeps "the user wins" from becoming "auto-zoom is dead until the app restarts".
 *
 * @param userOverrode true once the user has pinched or tapped a zoom chip for the current target.
 * @return true when the coach may issue `SetZoom`, false when the user's ratio stands.
 */
fun autoZoomAllowed(userOverrode: Boolean): Boolean = !userOverrode

/**
 * True when [stop] is close enough to [ratio] to be drawn as the active chip.
 *
 * @param ratio the ratio the lens actually applied.
 * @param stop a chip's ratio.
 */
fun isStopActive(ratio: Float, stop: Float): Boolean {
    if (!ratio.isFinite() || !stop.isFinite() || stop <= 0f) return false
    return abs(ratio - stop) <= stop * STOP_ACTIVE_TOLERANCE
}

/**
 * The stop to mark active for [ratio], or null when the lens is between stops.
 *
 * Null is a real answer and the screen draws it: at 1.7x no chip is the current one, and lighting
 * up "2x" would claim the lens is somewhere it is not.
 *
 * @param ratio the ratio the lens actually applied.
 * @param stops the stops drawn, as returned by [visibleStops].
 */
fun activeStop(ratio: Float, stops: List<Float>): Float? =
    stops.filter { stop -> isStopActive(ratio, stop) }
        .minByOrNull { stop -> abs(ratio - stop) }
