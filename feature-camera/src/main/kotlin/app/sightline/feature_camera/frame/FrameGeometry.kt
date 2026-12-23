package app.sightline.feature_camera.frame

import kotlin.math.abs

/**
 * The maths behind the yellow guidance frame, as pure functions.
 *
 * ## WHAT the frame is
 *
 * The frame is not a design constant and it has no "correct" size. It is the rectangle the coach's
 * analysis says would make an aesthetic photograph, drawn over the live preview exactly where and at
 * exactly what size the analysis reports. As the user pans, the coach publishes a new rectangle, the
 * frame follows the scene, and when it reaches the centre of the viewfinder the app aligns, zooms in
 * and shoots. A frame covering a third of the preview and a frame covering a twelfth are both drawn
 * correctly, because the size is an OUTPUT of the analysis and never an input.
 *
 * The corner handle is a refinement on top of that: it lets the user nudge a rectangle the analysis
 * has already suggested. It is not the way the frame gets its size, and it is not the only way to set
 * one - see [resolveFrame] for which rectangle is drawn when both a coach rectangle and a manual
 * adjustment exist.
 *
 * ## The one invariant
 *
 * **The frame is always wholly inside the preview.** It is a crop of what is currently on screen, so a
 * frame that overhung the picture would be promising a crop of something the user cannot see. Every
 * function here that produces a rect clamps it: [frameRectOf] scales an oversized analysed rect down to
 * fit and translates a displaced one back in, [resizeFromDrag] and [moveFromDrag] stop at the edges, and
 * `FrameGeometryTest` asserts the invariant directly.
 *
 * ## What the UI may not say
 *
 * No instruction that asks the user to change their distance from the subject is ever drawn - see
 * [asksToChangeDistance]. The user may be against a wall or on a cliff edge, and the frame's whole job is
 * to find an aesthetic crop of the view they already have.
 *
 * ## WHY this file exists
 *
 * Every rule that makes the frame behave is arithmetic: what a manual drag does to the rectangle,
 * where the handle's hit target is, how far the horizon line runs, when a manual adjustment gives way
 * to the next analysis frame. Arithmetic buried inside a Compose `pointerInput` lambda can only be
 * checked by a human dragging a phone; kept here it is compiled and asserted by `FrameGeometryTest`
 * on a plain JVM.
 *
 * ## WHY the file is pure Kotlin
 *
 * No Compose, no Android, no camera object, and deliberately not even `androidx.compose.ui.geometry`
 * types. [Offset] and [FrameRect] are declared here rather than borrowed from Compose because
 * `ui-geometry` ships in an Android artifact: importing it would make this file impossible to compile
 * without the Android SDK, which is exactly the property the unit test needs. The composables convert
 * at the call site, and that one conversion per gesture is the whole cost.
 *
 * ## The two captioned states
 *
 * | state | what a drag does | caption |
 * |---|---|---|
 * | [FrameState.Sizing] | the corner handle resizes, anchored at the top-left | "Size the frame. It locks when you let go." |
 * | [FrameState.Positioning] | a drag anywhere inside moves the frame | "Snap the frame. It locks when you're set." |
 * | no state (null) | nothing: the coach's rectangle is what is drawn | the coach's line |
 *
 * "Nothing being manipulated" is a null [FrameState] rather than a third enum value, so [captionFor]
 * can never be asked for a caption for a frame nobody is touching: its `when` has exactly the two
 * branches that have copy.
 */

/**
 * A point, or a drag delta, in preview pixels.
 *
 * Same coordinate space as the preview box the frame is drawn over: origin at its top-left, +x to the
 * right, +y down. Declared here instead of reusing `androidx.compose.ui.geometry.Offset` so this file
 * compiles on a bare JVM - see the file KDoc.
 */
data class Offset(val x: Float, val y: Float) {

    /** The zero drag: a gesture that has not moved yet. */
    companion object {
        val Zero: Offset = Offset(0f, 0f)
    }
}

/**
 * An axis-aligned rectangle in preview pixels, as edges rather than as an origin plus a size.
 *
 * WHY edges: every clamp in this file is "this edge may not pass that line", and an edge-based value
 * states those clamps directly. An origin-plus-size rect forces each one through an addition and a
 * subtraction, and the place a sign error hides is exactly there.
 *
 * [left] is strictly less than [right] and [top] strictly less than [bottom] for any rect this file
 * produces: [frameRectOf] only scales, [resizeFromDrag] cannot invert and [moveFromDrag] only
 * translates. A rect handed in inverted is treated as the caller's bug, not silently repaired,
 * because repairing it would hide the analysis defect that produced it.
 */
data class FrameRect(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
) {

    /** Drawn width in pixels. */
    val width: Float
        get() = right - left

    /** Drawn height in pixels. */
    val height: Float
        get() = bottom - top

    /** The horizontal centre. */
    val centreX: Float
        get() = left + width / 2f

    /**
     * The vertical centre: the horizon line's y, at whatever height the analysis put the frame.
     *
     * It is the frame's own centre rather than the preview's, because the level reference belongs to
     * the window the user is composing in - and that window moves.
     */
    val centreY: Float
        get() = top + height / 2f

    /** True when [point] lies on or inside the frame. Used to decide "move" from "ignore". */
    fun contains(point: Offset): Boolean =
        point.x >= left && point.x <= right && point.y >= top && point.y <= bottom

    /** This rect moved by [drag], without any clamping. */
    fun translatedBy(drag: Offset): FrameRect =
        FrameRect(left + drag.x, top + drag.y, right + drag.x, bottom + drag.y)

    companion object {

        /** A rect from an origin and a size. */
        fun ofSize(left: Float, top: Float, width: Float, height: Float): FrameRect =
            FrameRect(left = left, top = top, right = left + width, bottom = top + height)

        /**
         * The whole of a coordinate space: no clamping at all.
         *
         * WHY a named value rather than a nullable preview: every clamp below is expressed as
         * `coerceIn(preview.left - x, preview.right - x)`, and an infinite preview makes those bounds
         * infinite, which is the arithmetic identity for "unclamped". A nullable preview would need a
         * branch in each function, and a branch is a path that can be forgotten in a test.
         *
         * The screen never uses this: it always passes the real preview box. It exists as the default
         * so the functions can be called and reasoned about without inventing a preview.
         */
        val Unbounded: FrameRect = FrameRect(
            left = Float.NEGATIVE_INFINITY,
            top = Float.NEGATIVE_INFINITY,
            right = Float.POSITIVE_INFINITY,
            bottom = Float.POSITIVE_INFINITY,
        )
    }
}

/**
 * Which manual manipulation the frame is in the middle of, if any.
 *
 * Two values, because only two of them have copy to say. "The coach's rectangle is what is drawn and
 * nobody is touching it" is the absence of a state (null), not a third value: see the file KDoc.
 */
enum class FrameState {

    /**
     * The corner handle is being dragged, or is live to be dragged: it resizes the frame, anchored at
     * its top-left.
     *
     * The top-left is the anchor because the frame marks something in the scene, and that something
     * does not move when the user grows the window around it. Anchoring the centre would make the
     * subject drift out from under the user's eye on every drag.
     */
    Sizing,

    /**
     * Locked after a resize: the handle no longer resizes, and a drag inside the frame moves it.
     *
     * WHY a lock at all, and why it is the release that sets it: while the handle is live, a drag
     * that starts a few pixels inside the frame does nothing and a drag that starts on the dot
     * resizes - two nearly identical gestures with opposite outcomes, chosen by a 20 dp target. The
     * release resolves that: the user has finished sizing, so the whole frame becomes a move target
     * and there is no longer any way to resize by accident. A tap sets the frame and hands it back to
     * the coach, which is the escape hatch for "I nudged it wrong".
     */
    Positioning,
}

// ---- Measurements, read off the iOS recording ------------------------------------------------

/**
 * The frame's stroke, in dp: 4 dp, per `docs/FRAMED_UX_SPEC.md`.
 *
 * Heavier than the 1.5 dp guide stroke the rest of the overlay uses, and deliberately so. The frame
 * is a control the user may grab, not a hint: it has to read as an object on the picture at arm's
 * length, over any scene, and it is the only yellow shape on screen.
 */
const val FrameStrokeDp: Float = 4f

/** Corner radius, in dp: 12 dp, per the spec. Round enough to read as a window, not as a crop box. */
const val FrameCornerRadiusDp: Float = 12f

/**
 * The corner handle's diameter, in dp: 20 dp, per the spec.
 *
 * The dot is centred on the bottom-right corner, so half of it overhangs the frame. That overhang is
 * the point: it makes the corner read as a grab point rather than as decoration inside the box.
 */
const val FrameHandleDiameterDp: Float = 20f

/**
 * How much wider than the dot its touch target is, as a multiple of the dot's radius.
 *
 * 2.4 turns a 20 dp dot into a 48 dp target, which is `SightlineTokens.IconButtonTargetDp` - the
 * app's minimum interactive size. A finger cannot reliably hit a 20 dp circle on a phone held at arm's
 * length in daylight, and a resize handle that misses is worse than no handle: the user concludes the
 * frame is broken rather than that they missed.
 */
const val HandleHitFactor: Float = 2.4f

/**
 * The horizon line's length as a fraction of the frame's width: 35%, per the spec.
 *
 * It starts at the frame's right edge, outside the box, so it can never be mistaken for a third edge
 * of the frame, and it scales with the frame so a large analysed rectangle gets a long reference and a
 * small one gets a tick that does not swamp it.
 */
const val HorizonLengthFraction: Float = 0.35f

/**
 * The smallest a MANUAL resize may take the frame: 32 dp on its shorter side.
 *
 * This is a floor on the user's own drag, never on the coach's rectangle. The analysis may legitimately
 * ask for a window smaller than this - a distant face, a detail at the far end of a room - and
 * [frameRectOf] draws whatever it asks for, unchanged.
 *
 * WHY the floor exists at all, for the manual case only. Two reasons, and both are about the gesture:
 *
 *  1. **A frame smaller than the handle cannot be resized.** The dot is 20 dp and its touch target is
 *     48 dp; once the frame is narrower than the dot, the handle's target covers the whole frame, so
 *     every drag that starts on the frame is a resize and there is no part of the box left to move it
 *     by. The user would be stuck with a speck they cannot grow back, because the only way to grow it
 *     is a target that has swallowed the thing it belongs to.
 *  2. **A window has to be a window.** Below about 32 dp there is nothing visible inside the frame -
 *     the 4 dp stroke on two sides and the 20 dp dot take most of it - so it stops being something
 *     the user can aim at a detail.
 *
 * 32 dp is `SightlineTokens.ChipHeightDp`: the smallest box this app already draws a control in, so the
 * floor is the design system's own, not a number invented for this file.
 */
const val MinFrameSizeDp: Float = 32f

// ---- What is drawn ---------------------------------------------------------------------------

/**
 * The rectangle to draw, from the analysis's normalised edges and the preview box.
 *
 * ## The two rules this function states
 *
 *  1. **The supplied rectangle is drawn as supplied.** No minimum, no aspect correction, no rounding to
 *     a grid, no "small window" assumption. The four numbers the coach published are the four numbers
 *     this returns, scaled from the normalised space it publishes in to the pixels it is drawn in.
 *     Everything else in this file operates on the result of this function, so a manual drag can never
 *     quietly disagree with the analysis about where the frame is.
 *  2. **The result is always wholly inside the preview.** This is a hard invariant, not a nicety: the
 *     frame is a crop of what is currently on screen, so a frame that extended past the picture would be
 *     showing the user a crop of something they cannot see. A rectangle that arrives partly outside is
 *     translated back in, and a rectangle that arrives larger than the preview is scaled down to fit -
 *     never clipped, because clipping would silently change the crop the analysis asked for, while
 *     scaling keeps its shape and its framing.
 *
 * The scale-down is uniform, so the frame keeps the aspect ratio the analysis chose; it is applied about
 * the rectangle's own centre, so the subject the analysis centred stays centred. In every other case the
 * scale factor is exactly 1 and the rect passes through unchanged.
 *
 * @param left the analysis's left edge, normalised 0..1 of the preview's width.
 * @param top the analysis's top edge, normalised 0..1 of the preview's height.
 * @param right the analysis's right edge, normalised.
 * @param bottom the analysis's bottom edge, normalised.
 * @param preview the preview box in pixels.
 * @return a rect wholly inside [preview]. A rect with no area returns an empty rect at the preview's
 *   origin, which the overlay draws as nothing rather than as an inside-out box.
 */
fun frameRectOf(
    left: Float,
    top: Float,
    right: Float,
    bottom: Float,
    preview: FrameRect,
): FrameRect {
    if (preview.width <= 0f || preview.height <= 0f) {
        return FrameRect(preview.left, preview.top, preview.left, preview.top)
    }

    val rawWidth = (right - left) * preview.width
    val rawHeight = (bottom - top) * preview.height
    if (rawWidth <= 0f || rawHeight <= 0f) {
        return FrameRect(preview.left, preview.top, preview.left, preview.top)
    }

    // 1.0 unless the analysed rect is larger than the picture it is a crop of.
    val fit = minOf(1f, preview.width / rawWidth, preview.height / rawHeight)
    val width = rawWidth * fit
    val height = rawHeight * fit

    val centreX = preview.left + (left + right) / 2f * preview.width
    val centreY = preview.top + (top + bottom) / 2f * preview.height

    return clampInside(
        rect = FrameRect(
            left = centreX - width / 2f,
            top = centreY - height / 2f,
            right = centreX + width / 2f,
            bottom = centreY + height / 2f,
        ),
        preview = preview,
    )
}

/**
 * [rect] translated the least distance that puts it wholly inside [preview].
 *
 * WHY this is a function of its own rather than a call to [moveFromDrag]: the invariant it enforces - a
 * frame is always a crop of what is on screen - is asserted directly by `FrameGeometryTest`, and it
 * should be assertable without inventing a drag. It is the same arithmetic: a zero drag, clamped.
 */
fun clampInside(rect: FrameRect, preview: FrameRect): FrameRect =
    moveFromDrag(start = rect, drag = Offset.Zero, preview = preview)

/**
 * Which rectangle is on screen: the coach's, or the user's manual adjustment.
 *
 * ## Which wins, and why
 *
 *  - **The coach wins whenever it has published a rectangle and the user is not dragging.** The
 *    frame's whole purpose is to show the window the analysis says would make a good photograph, and
 *    that answer changes as the user pans. A manual adjustment that outlived the analysis frame it was
 *    made against would pin the frame to a stale opinion about a scene that has already moved - the
 *    user would keep aiming at a rectangle the app no longer believes in.
 *  - **A manual adjustment wins only while the user is dragging it.** Their fingers are on the frame;
 *    letting a background analysis frame yank it out from under them mid-drag is the one case where
 *    the coach's freshness is worse than the user's intent.
 *  - **The manual rectangle survives a coach update only until the update arrives.** See
 *    `ViewfinderScreen`: a new analysed rectangle clears the manual one, which is the same rule stated
 *    at the state level. So the handle is a refinement the user applies and then keeps for as long as
 *    the scene holds still - and the moment the app has something new to say, it says it.
 *  - **With neither, there is no frame**, and nothing is drawn. That is the state before a scan, and
 *    the state after the X.
 *
 * @param coach the analysed rectangle in pixels, or null when the coach has no target.
 * @param manual the user's adjusted rectangle in pixels, or null when they have not adjusted it.
 * @param dragging true while a resize or move drag is in progress.
 * @return the rectangle to draw, or null when there is no frame at all.
 */
fun resolveFrame(
    coach: FrameRect?,
    manual: FrameRect?,
    dragging: Boolean,
): FrameRect? = if (dragging) manual ?: coach else coach ?: manual

// ---- The manual adjustment -------------------------------------------------------------------

/**
 * The frame after a manual resize drag, anchored at its top-left.
 *
 * ## The rules, and why each one is here
 *
 *  - **Anchored top-left.** Only the right and bottom edges follow the drag. The frame marks something
 *    in the scene and that something sits where it sits; a resize that also moved the top-left would
 *    drag the subject out of the window the user is trying to grow around it.
 *  - **Never below [minSize].** See [MinFrameSizeDp]: a frame smaller than its own handle cannot be
 *    grown again, so the floor is what keeps the gesture reversible.
 *  - **Never inverted.** A drag up and to the left is a legitimate way to shrink the frame, and past
 *    the floor it would put `right` to the left of `left`. The clamp below stops at the floor, so the
 *    rect cannot turn inside out - there is no path in this function that produces a negative width.
 *  - **Clamped to the preview.** The bottom-right may not leave the preview, because a frame the user
 *    cannot see the edge of cannot be sized by eye. The top-left needs no clamp: it is anchored and it
 *    started inside.
 *  - **The minimum beats the preview edge.** If the preview is itself narrower than [minSize], the
 *    frame is kept at [minSize] and is allowed to overhang. The alternative - honouring the edge and
 *    going below the floor - would produce a frame that cannot be grabbed, and a frame that is
 *    slightly too big is recoverable while one that is too small is not.
 *
 * @param start the rect at the moment the drag began, in preview pixels.
 * @param drag the cumulative drag since then: +x right, +y down. The caller passes the total from
 *   gesture start, not the per-event delta, so a dropped event cannot accumulate drift.
 * @param minSize [MinFrameSizeDp] in pixels, from the caller's density.
 * @param preview the preview box the frame must stay inside.
 */
fun resizeFromDrag(
    start: FrameRect,
    drag: Offset,
    minSize: Float,
    preview: FrameRect = FrameRect.Unbounded,
): FrameRect {
    // How much room is left between the anchored edges and the preview's far edges.
    val roomX = preview.right - start.left
    val roomY = preview.bottom - start.top

    // The ceiling may not fall below the floor: see "the minimum beats the preview edge" above.
    val ceilingX = maxOf(roomX, minSize)
    val ceilingY = maxOf(roomY, minSize)

    val width = (start.width + drag.x).coerceIn(minSize, ceilingX)
    val height = (start.height + drag.y).coerceIn(minSize, ceilingY)

    return FrameRect(
        left = start.left,
        top = start.top,
        right = start.left + width,
        bottom = start.top + height,
    )
}

/**
 * The frame after a manual move drag, clamped so it stays wholly inside the preview.
 *
 * A frame half outside the preview is a frame the user cannot size by eye and cannot see the effect
 * of: the part of the window that matters may be off-screen. The clamp is applied to the drag rather
 * than to the result so the frame slides along an edge and keeps moving on the other axis, instead of
 * sticking when one component would overshoot - dragging diagonally into a corner should still take
 * the frame to that corner.
 *
 * If the frame is wider or taller than the preview (a preview that shrank under a set frame, e.g. a
 * rotation into split screen), it cannot fit at all; it is then pinned to the preview's top-left
 * rather than being pushed off the other edge, which is the only position where part of it is
 * reachable.
 *
 * @param start the rect at the moment the drag began.
 * @param drag the cumulative drag since then.
 * @param preview the box the frame must stay inside.
 */
fun moveFromDrag(
    start: FrameRect,
    drag: Offset,
    preview: FrameRect = FrameRect.Unbounded,
): FrameRect {
    val shiftX = clampShift(
        shift = drag.x,
        low = preview.left - start.left,
        high = preview.right - start.right,
    )
    val shiftY = clampShift(
        shift = drag.y,
        low = preview.top - start.top,
        high = preview.bottom - start.bottom,
    )
    return start.translatedBy(Offset(shiftX, shiftY))
}

/**
 * The centre of the corner handle: the point the dot is drawn about and the point a hit test uses.
 *
 * The dot is centred ON the bottom-right corner, so half of it sits outside the frame. That overhang is
 * what makes the corner read as a grab point, and it is also why this function returns the corner itself
 * rather than an inset one. It works for a frame of any size, because it is derived from the rect.
 *
 * [handleRadius] is taken here rather than applied by the caller because the centre and the radius are
 * two halves of one hit target: a caller that computed the centre without the radius could accept a drag
 * outside the dot it can see. It also bounds the one degenerate case - a rect narrower than the dot,
 * which [resizeFromDrag] cannot produce but the analysis can - by pulling the centre inside the rect, so
 * the grab point never sits outside the thing it grabs.
 *
 * @param rect the frame.
 * @param handleRadius [FrameHandleDiameterDp] / 2, in pixels.
 */
fun handleCentre(rect: FrameRect, handleRadius: Float): Offset {
    val insetX = minOf(handleRadius, rect.width)
    val insetY = minOf(handleRadius, rect.height)
    return Offset(
        x = rect.right.coerceIn(rect.left + insetX, rect.right),
        y = rect.bottom.coerceIn(rect.top + insetY, rect.bottom),
    )
}

/**
 * Whether [point] is on the handle's touch target.
 *
 * The target is a circle of `handleRadius * [HandleHitFactor]` about [handleCentre]: 48 dp for the
 * spec's 20 dp dot. A circular target rather than a square one because the dot is round, and a square
 * target's corners would claim drags that visibly started on the picture beside it.
 *
 * @param rect the frame.
 * @param point the pointer-down position, in preview pixels.
 * @param handleRadius [FrameHandleDiameterDp] / 2, in pixels.
 */
fun isOnHandle(rect: FrameRect, point: Offset, handleRadius: Float): Boolean {
    val centre = handleCentre(rect, handleRadius)
    val reach = handleRadius * HandleHitFactor
    val dx = point.x - centre.x
    val dy = point.y - centre.y
    // Compared squared, so the test costs no square root and cannot be fooled by rounding at the rim.
    return dx * dx + dy * dy <= reach * reach
}

/**
 * The horizon line: a level reference at the frame's vertical centre, outside its right edge.
 *
 * It starts at the frame's right edge rather than inside the box so it can never be read as a third
 * edge of the frame, and it runs [HorizonLengthFraction] of the frame's width - which keeps it
 * proportional, at whatever size the analysis asked for and at whatever height it placed the frame.
 *
 * The far end is clamped to [previewWidth] so a frame at the preview's right edge does not draw its
 * reference off the picture. The clamp never inverts the line: a frame already past the preview's edge
 * gets a zero-length line, which draws nothing rather than a line pointing backwards.
 *
 * @param rect the frame.
 * @param previewWidth the preview's width in pixels.
 * @return start and end points, in preview pixels.
 */
fun horizonLine(rect: FrameRect, previewWidth: Float): Pair<Offset, Offset> {
    val y = rect.centreY
    val start = Offset(rect.right, y)
    val end = Offset(
        x = maxOf(start.x, minOf(rect.right + rect.width * HorizonLengthFraction, previewWidth)),
        y = y,
    )
    return start to end
}

/**
 * The length of the horizon line for [rect]: 35% of its width.
 *
 * Kept because the reference's length is stated in the spec as a fraction of the frame, and a test can
 * assert it without a preview box. The drawing path uses [horizonLine], which clamps the same figure to
 * the preview.
 */
fun horizonLength(rect: FrameRect): Float = abs(rect.width * HorizonLengthFraction)

// ---- The drawn rect: arriving, and aligned ----------------------------------------------------

/**
 * The rectangle the overlay should actually paint, given the analysis's rect and the motion state.
 *
 * ## WHY this is here and not inside the drawing lambda
 *
 * It used to live in `ViewfinderOverlay`'s `DrawScope`, which meant the two rules it encodes could
 * only be checked by looking at a phone: how far the alignment inset may eat into a small frame, and
 * how the arrive animation scales the box about its own centre. Those are arithmetic, and arithmetic
 * in a draw lambda is arithmetic nobody can test. Here it is compiled and asserted on a bare JVM, and
 * the overlay is left with the drawing only.
 *
 * ## The two rules
 *
 * 1. **The alignment inset is drawn, never applied.** When the framing is aligned the frame is drawn
 *    `SightlineTokens.FrameArmedInsetDp` smaller on every side, which reads as "the app is holding
 *    still". It must never be subtracted from the rect the gestures and the analysis use - the user's
 *    frame would jump under their fingers and the reported target would stop matching the picture.
 * 2. **The inset is clamped to a quarter of the box.** A face at the far end of a room is only a few
 *    dp wide; a fixed 4 dp inset on four sides would turn it inside out. The clamp is what keeps a
 *    small frame drawable, and the null return below is the case where even a quarter is too much.
 *
 * The scale is about the frame's own centre, so a frame that arrives at 1.06x settles onto the scene
 * it measured instead of sliding in from somewhere the subject never was.
 *
 * @param rect the resolved frame, in preview pixels.
 * @param appear 0..1 progress of the arrive animation; 0 is invisible-and-enlarged, 1 is settled.
 * @param insetPx how far the frame is drawn inwards (the alignment tightening), in pixels.
 * @param startScale the scale the frame starts at, > 1 (see `SightlineTokens.FrameStartScale`).
 * @return the rect to paint, or null when there is nothing drawable at this size - the caller draws
 *   nothing rather than a degenerate box.
 */
fun drawnFrame(
    rect: FrameRect,
    appear: Float,
    insetPx: Float,
    startScale: Float,
): FrameRect? {
    if (rect.width <= 0f || rect.height <= 0f) return null

    val progress = appear.coerceIn(0f, 1f)
    val maxInset = minOf(rect.width / 4f, rect.height / 4f)
    val inset = insetPx.coerceIn(0f, maxInset)

    val left = rect.left + inset
    val top = rect.top + inset
    val right = rect.right - inset
    val bottom = rect.bottom - inset
    if (right <= left || bottom <= top) return null

    // 1.06 at appear = 0, 1.00 at appear = 1: the frame drops into place, it never springs.
    val scale = startScale - (startScale - 1f) * progress
    val centreX = rect.centreX
    val centreY = rect.centreY
    fun x(value: Float): Float = centreX + (value - centreX) * scale
    fun y(value: Float): Float = centreY + (value - centreY) * scale

    return FrameRect(
        left = x(left),
        top = y(top),
        right = x(right),
        bottom = y(bottom),
    )
}

/**
 * The frame's opacity at [appear]: a linear fade, so the shape's edge is steady while it settles.
 *
 * Kept beside [drawnFrame] because the two are always used together: the frame fades and scales on the
 * same curve, and splitting them would let one be changed without the other.
 *
 * @param appear 0..1 progress of the arrive animation.
 * @param coreAlpha the alpha of the accent at rest (always 1 in practice, passed in so this stays
 *   independent of the palette).
 */
fun drawnFrameAlpha(appear: Float, coreAlpha: Float): Float =
    coreAlpha * appear.coerceIn(0f, 1f)

// ---- The captions ----------------------------------------------------------------------------

/**
 * The caption the frame owns while it is being manipulated manually.
 *
 * The two sentences are the spec's, verbatim: they are the app's only instruction for the handle, and
 * each one names both the gesture and what releasing does, because the lock is invisible until the user
 * tries to resize a frame that is already locked.
 *
 * The `when` is exhaustive over [FrameState], so a third manipulation cannot be added without copy being
 * written for it. There is no branch for "nobody is touching the frame" because that is a null
 * [FrameState], which the caller resolves against the coach's line - see [instructionLine].
 */
fun captionFor(state: FrameState): String = when (state) {
    FrameState.Sizing -> "Size the frame. It locks when you let go."
    FrameState.Positioning -> "Snap the frame. It locks when you're set."
}

/**
 * Phrases that ask the user to change how far they stand from the subject.
 *
 * Matched case-insensitively as substrings, because the coach's copy is a product string that can be
 * edited in `CoachController.instructionFor` without this file being touched - the two verbs that render
 * as distance advice today are "Step back" and "Step closer".
 */
private val DistanceInstructionPhrases: List<String> = listOf(
    "step back",
    "step closer",
    "move back",
    "move closer",
    "get closer",
    "get further",
    "back up",
    "too far",
    "too close",
)

/**
 * Whether [instruction] asks the user to change their distance from the subject.
 *
 * ## WHY this is filtered out of the UI entirely
 *
 * The user may be against a wall, on a cliff edge, in a crowded room, or photographing something that
 * cannot be approached. "Step back" is then not advice - it is an instruction that cannot be followed,
 * printed where the app's one line of guidance goes, and the user is left holding a phone at an app that
 * keeps asking for something they cannot give it. An impossible instruction is worse than none: it tells
 * the user they are doing it wrong when they are not, and it hides the guidance that would actually help.
 *
 * The frame already answers the underlying problem. It is a crop of what is on screen, drawn at the size
 * the analysis says is aesthetic for THIS view, so the picture can be framed correctly from wherever the
 * user is standing. Nothing needs to be asked of their feet.
 *
 * The comparison ignores case and surrounding whitespace; a null or blank instruction is not a distance
 * instruction (it is no instruction at all, which the caller handles separately).
 */
fun asksToChangeDistance(instruction: String): Boolean {
    val normalised = instruction.trim().lowercase()
    return DistanceInstructionPhrases.any { phrase -> normalised.contains(phrase) }
}

/**
 * The one line of text below the preview: the coach's instruction, or the frame's caption.
 *
 * ## How the three cases are arbitrated
 *
 *  1. **The coach's copy wins whenever it has something usable to say.** Its sentence is about the
 *     photograph ("pan left", "tilt down"), the frame's caption is about the handle, and a user being
 *     told how to move the phone needs that sentence more than a reminder of what releasing does.
 *  2. **A distance instruction is never rendered.** See [asksToChangeDistance]: the user may not be able
 *     to step anywhere, so the neutral frame caption takes the line instead - it is still true, still
 *     useful, and asks nothing of the user's feet.
 *  3. **With the coach silent, the frame's caption is the fallback** while the user is manipulating the
 *     frame, and with nothing being manipulated and nothing to say, the line is empty.
 *
 * A blank or whitespace-only coach instruction counts as silence: the coach publishes from analysis frames
 * and can legitimately publish an empty string while it is thinking, and a line of spaces is not a caption.
 *
 * @param coachInstruction the coach's instruction for this frame, or null.
 * @param manipulation the manual manipulation in progress, or null when nobody is touching the frame.
 * @return the line to draw, or null when there is nothing to say at all.
 */
fun instructionLine(coachInstruction: String?, manipulation: FrameState?): String? {
    val spoken = coachInstruction?.takeIf { instruction -> instruction.isNotBlank() }
    if (spoken != null) {
        return if (asksToChangeDistance(spoken)) captionFor(FrameState.Positioning) else spoken
    }
    return manipulation?.let(::captionFor)
}

/**
 * Clamps one axis of a translation to a range that may be empty.
 *
 * `Float.coerceIn` throws when its lower bound is above its upper bound, and that happens legitimately
 * here: a frame wider than its preview has `preview.right - start.right` below
 * `preview.left - start.left`. Rather than guard at each call site, an empty range collapses to its
 * lower bound - the frame's leading edge goes to the preview's leading edge - which is the only
 * position where part of an oversized frame is reachable.
 */
private fun clampShift(shift: Float, low: Float, high: Float): Float =
    if (low > high) low else shift.coerceIn(low, high)
