package app.sightline.coach.score

/**
 * Everything the frame scorer is allowed to know about the scene.
 *
 * This is a pure input record: no bitmaps, no sensor handles, no coroutines. The analyser
 * that produces it runs once per scan (subject detection, saliency, horizon estimate,
 * histogram clip fractions) and the scorer then explores candidate crops against this record
 * alone. Keeping the record flat and immutable is what makes the whole scoring pass a
 * referentially transparent function of five numbers and two boxes, and therefore testable
 * to the frame without a device.
 *
 * @property subjectBounds union of the detected subjects - person, pet, product - in frame
 *   coordinates. Null when nothing was detected. This is the anchor for placement, headroom
 *   and tangency, and its absence (together with a null saliency box) is the one condition
 *   under which the scorer refuses to invent a frame.
 * @property saliencyCentroid bounding box of the high-saliency region (what the eye is drawn
 *   to first). Null when the saliency map was flat. Used to offer a candidate the subject
 *   detector missed, and to score how much of the interesting region a crop keeps.
 * @property horizonDegrees estimated horizon tilt in degrees, signed, 0 = level. A tenth of a
 *   degree matters here - see [CompositionTerms.horizon].
 * @property clippedHighlights fraction of pixels, 0..1, blown to pure white (any channel
 *   saturated). Unrecoverable in post.
 * @property clippedShadows fraction of pixels, 0..1, crushed to pure black.
 * @property faceBounds detected faces, largest-first, so the headroom term can measure the
 *   space above the top of the head rather than above the top of the body.
 * @property frameAspect sensor/preview aspect as width / height. A 4:3 landscape preview is
 *   1.333. Needed because a normalised rect is not a pixel rect: a 3:4 crop of a 4:3 frame is
 *   0.5625 wide in normalised units, not 0.75.
 */
data class SceneFeatures(
    val subjectBounds: NormRect?,
    val saliencyCentroid: NormRect?,
    val horizonDegrees: Float,
    val clippedHighlights: Float,
    val clippedShadows: Float,
    val faceBounds: List<NormRect> = emptyList(),
    val frameAspect: Float = DEFAULT_FRAME_ASPECT
) {

    /** True when a usable subject box was supplied. */
    val hasSubject: Boolean get() = subjectBounds?.isValid() == true

    /** True when a usable saliency box was supplied. */
    val hasSaliency: Boolean get() = saliencyCentroid?.isValid() == true

    /**
     * True when there is something worth framing.
     *
     * The scorer returns null rather than a "best" crop when this is false: a frame with no
     * subject and no salient region has no right answer, and inventing one would hand the
     * guidance solver a target the user never asked for.
     */
    val hasAnythingToFrame: Boolean get() = hasSubject || hasSaliency

    /** The subject box if it is usable, otherwise null. */
    val usableSubject: NormRect? get() = subjectBounds?.takeIf { it.isValid() }

    /** The saliency box if it is usable, otherwise null. */
    val usableSaliency: NormRect? get() = saliencyCentroid?.takeIf { it.isValid() }

    /**
     * Top of the highest head, when faces were detected.
     *
     * Falls back to the subject top so that a scene with a person but no face landmark still
     * gets a headroom reading; null when there is neither.
     */
    val topOfHead: Float?
        get() {
            val faces = faceBounds.filter { it.isValid() }
            if (faces.isNotEmpty()) return faces.minOf { it.top }
            return usableSubject?.top
        }

    /** Frame aspect clamped to a sane value; a zero or negative aspect would divide by zero. */
    val safeFrameAspect: Float
        get() = if (frameAspect.isFinite() && frameAspect > 0f) frameAspect else DEFAULT_FRAME_ASPECT

    companion object {
        /** A phone camera in landscape: 4:3, width / height. */
        const val DEFAULT_FRAME_ASPECT: Float = 4f / 3f
    }
}
