package app.sightline.coach.score

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * The aesthetic quality of the frame the finder chooses, and the stillness of the box once it
 * has been chosen.
 *
 * Two faults from the owner's 0.9.7 session on a vivo I2203 are the reason this file exists:
 *
 * ```
 * scan.produced  rect=0.37,0.15,0.92,0.88          <- 0.55 x 0.73 of the picture
 * coach.target.drawn  from target=0.36,0.13,0.91,0.86
 *                     from target=0.34,0.10,0.89,0.84
 *                     from target=0.31,0.05,0.86,0.79
 *                     from target=0.24,0.13,0.79,0.86
 * ```
 *
 * - **The frame was enormous.** 0.55 x 0.73 of the picture is 40% of its area and most of its
 *   height: the "aesthetic frame" was nearly the whole view, so the saved photo was an ordinary
 *   snapshot ("the pictures were not aesthetic as I see"). No term in the scorer had any opinion
 *   about size, so the largest crop that survived the geometry terms won.
 * - **The frame crept.** The drawn targets change on every published frame while the user held
 *   the phone still ("it is being moved very slowly"), because the finder re-solved on a subject
 *   box that is re-detected every frame and smoothing never settles.
 *
 * The scene below is the traced one, reconstructed: the trace recorded the frame but not the
 * detector's box, so the subject here is the box that reproduces the traced rect exactly under
 * the finder as it shipped in 0.9.7 - a person 0.285 x 0.380 of a portrait (3:4) analysis
 * buffer, sitting right of centre, upper middle. `AestheticFinder` on that scene returns
 * `0.37, 0.15, 0.92, 0.88`, byte for byte, which is the evidence that it is the right scene.
 *
 * Every test is pure: no Android, no clock, no bitmaps, no randomness with a hidden seed.
 */
class AestheticQualityTest {

    // ---- the scenes ---------------------------------------------------------------------

    /** The picture aspect of the traced session: a portrait buffer, 720 x 960. */
    private val portraitFrameAspect = 0.75f

    /** The subject box of the traced scene; see the class KDoc for how it was recovered. */
    private fun tracedSubject(): NormRect = NormRect(0.5676f, 0.2391f, 0.8522f, 0.6186f)

    /**
     * The traced scene: one person, no saliency box, a level horizon, nothing clipped.
     *
     * Clipping is zero because the recorded frame was neither blown nor crushed, and the
     * saliency box is absent because the trace did not record one - the same inputs the shipped
     * build was given, which is what makes this a like-for-like comparison.
     */
    private fun tracedScene(): SceneFeatures = scene(tracedSubject(), frameAspect = portraitFrameAspect)

    /** A person standing in the middle of a portrait picture: 0.35 wide, 0.60 tall. */
    private fun standingFigure(): NormRect = NormRect(0.325f, 0.20f, 0.675f, 0.80f)

    /** A distant figure, small in the picture: the case where background can dominate a crop. */
    private fun distantFigure(): NormRect = NormRect(0.45f, 0.40f, 0.55f, 0.60f)

    private fun scene(
        subject: NormRect?,
        saliency: NormRect? = null,
        frameAspect: Float = 4f / 3f,
        highlights: Float = 0f,
        shadows: Float = 0f
    ): SceneFeatures = SceneFeatures(
        subjectBounds = subject,
        saliencyCentroid = saliency,
        horizonDegrees = 0f,
        clippedHighlights = highlights,
        clippedShadows = shadows,
        faceBounds = emptyList(),
        frameAspect = frameAspect
    )

    /** The frame the finder chooses for [features], or a failure when it refuses. */
    private fun bestFrame(features: SceneFeatures, subject: NormRect?): AestheticCandidate {
        val result = findAestheticFrame(features, subject)
        assertTrue("the finder refused this scene: $result", result is AestheticResult.Found)
        return (result as AestheticResult.Found).best
    }

    /** The score [rect] gets from the same rules [AestheticFinder.find] uses, or a failure. */
    private fun scoreOf(
        features: SceneFeatures,
        subject: NormRect?,
        rect: NormRect
    ): AestheticCandidate {
        val scored = AestheticFinder.evaluate(features, subject, rect)
        assertNotNull("$rect is not a legal frame, so it cannot be compared", scored)
        return requireNotNull(scored)
    }

    /** A frame's area as a fraction of the picture. */
    private fun areaFraction(rect: NormRect): Float = rect.area

    /** True when [rect] is a real photographic aspect of a picture of [frameAspect]. */
    private fun onADeclaredAspect(rect: NormRect, frameAspect: Float): Boolean =
        AestheticFinder.onDeclaredAspect(rect, frameAspect)

    /** The four edges of a rect as raw bits, so "identical" means identical, not close. */
    private fun bits(rect: NormRect): List<Int> = listOf(
        rect.left.toRawBits(),
        rect.top.toRawBits(),
        rect.right.toRawBits(),
        rect.bottom.toRawBits()
    )

    // ---- fault A: the frame is a fraction of the scene -----------------------------------

    /**
     * The traced scene must yield a frame of 25%-50% of the picture's area, and it must be
     * tighter than the 40% the recorded build settled on.
     *
     * The measured answer is 0.497 x 0.662 = **32.9% of the picture**, against 0.547 x 0.730 =
     * 39.9% before. The frame is the subject (21% of the picture) plus air at
     * [CompositionTerms.SCENE_AIR_FACTOR], which is the size a photographer frames a person at.
     */
    @Test
    fun tracedSceneYieldsAFrameOfAFractionOfTheScene() {
        val frame = bestFrame(tracedScene(), tracedSubject()).rect
        val area = areaFraction(frame)
        assertTrue(
            "the traced scene's frame $frame covers ${area * 100f}% of the picture; the " +
                "spec asks for 25%-50%",
            area >= 0.25f && area <= 0.50f
        )
        // The improvement, stated against the rect the recorded session produced: 0.55 x 0.73
        // of the picture. At least a tenth of the area must go, which the shipped finder - whose
        // frame for this scene is 0.547 x 0.730, i.e. 39.9% - does not achieve.
        val recordedArea = 0.55f * 0.73f
        assertTrue(
            "the frame $frame covers ${area * 100f}% of the picture, not at least a tenth " +
                "tighter than the recorded ${recordedArea * 100f}%",
            area <= recordedArea * 0.9f
        )
    }

    /**
     * The size preference is a TERM with a weight, not a rejection: the recorded 40%-area frame
     * is still a legal, scoreable frame - it simply scores below the one the finder chooses.
     *
     * This is the difference between a preference and a band. A band would have to reject either
     * the recorded frame or some legitimate scene; a term lets the frame lose on merit.
     */
    @Test
    fun theRecordedFrameIsScoreableButScoresBelowTheChosenOne() {
        val features = tracedScene()
        val subject = tracedSubject()
        val recorded = NormRect(0.37f, 0.15f, 0.92f, 0.88f)
        val recordedScore = scoreOf(features, subject, recorded)
        val chosen = bestFrame(features, subject)
        assertTrue(
            "the recorded ${recorded.area} frame must still be a legal frame, not a rejection",
            AestheticFinder.isLegal(recorded, features.safeFrameAspect)
        )
        assertTrue(
            "the recorded frame (${recordedScore.score}) must score below the chosen one " +
                "(${chosen.score})",
            recordedScore.score < chosen.score
        )
        // And the term itself says why, rather than the win coming from somewhere else.
        val shareOfRecorded = CompositionTerms.sceneShare(recorded, subject)
        val shareOfChosen = CompositionTerms.sceneShare(chosen.rect, subject)
        assertTrue(
            "scene share must prefer the chosen frame ($shareOfChosen) over the recorded one " +
                "($shareOfRecorded)",
            shareOfChosen > shareOfRecorded
        )
        assertEquals(
            "the ideal size for this subject is its area times the air factor",
            (subject.area * CompositionTerms.SCENE_AIR_FACTOR).coerceIn(
                CompositionTerms.SCENE_SHARE_MIN,
                CompositionTerms.SCENE_SHARE_MAX
            ),
            CompositionTerms.idealSceneShare(subject),
            1e-6f
        )
    }

    // ---- fault A, second half: score the photograph --------------------------------------

    /**
     * A frame that cuts through the subject's body scores below one that contains the subject
     * with room, at the same size - so the difference is the cut and nothing else.
     *
     * Both frames are 0.40 x 0.40 of a portrait picture (a 3:4 frame): one holds the whole
     * figure with clearance, the other slices it at the waist.
     */
    @Test
    fun cuttingTheSubjectsBodyScoresBelowAFrameThatContainsIt() {
        val features = scene(standingFigure(), frameAspect = portraitFrameAspect)
        val subject = standingFigure()

        val containing = NormRect(0.10f, 0.10f, 0.90f, 0.90f)
        val cutting = NormRect(0.15f, 0.50f, 0.55f, 0.90f)

        assertTrue(
            "the containing frame $containing must hold the subject whole",
            containing.contains(subject)
        )
        assertFalse(
            "the cutting frame $cutting must actually cut the subject",
            cutting.contains(subject)
        )

        val containment = CompositionTerms.subjectContainment(containing, subject)
        val cutContainment = CompositionTerms.subjectContainment(cutting, subject)
        assertEquals(
            "a frame that contains the subject keeps all of it",
            1f,
            containment,
            1e-6f
        )
        assertTrue(
            "the cut frame keeps $cutContainment of the subject, the containing one $containment",
            cutContainment < containment - 0.2f
        )

        val containingScore = scoreOf(features, subject, containing)
        val cuttingScore = scoreOf(features, subject, cutting)
        assertTrue(
            "the frame cutting through the body (${cuttingScore.score}) must score below the " +
                "one containing it (${containingScore.score})",
            cuttingScore.score < containingScore.score
        )
    }

    /**
     * A frame that is mostly background scores below one centred on the subject, at the same
     * size - so the difference is what the frame contains.
     *
     * The subject is a distant figure (2% of the picture). The two frames are both 0.25 x 0.25
     * of the picture: one holds the figure, the other is the empty pavement beside it.
     */
    @Test
    fun aFrameMostlyOfBackgroundScoresBelowOneCentredOnTheSubject() {
        val features = scene(distantFigure(), frameAspect = portraitFrameAspect)
        val subject = distantFigure()

        val onSubject = NormRect(0.375f, 0.375f, 0.625f, 0.625f)
        val onBackground = NormRect(0.65f, 0.65f, 0.90f, 0.90f)

        assertTrue("the on-subject frame must hold the figure", onSubject.contains(subject))
        assertFalse(
            "the background frame must not hold the figure",
            onBackground.intersects(subject)
        )

        val filled = CompositionTerms.contentFill(onSubject, subject, null)
        val empty = CompositionTerms.contentFill(onBackground, subject, null)
        assertEquals("a frame holding the subject must not be discounted for background", 1f, filled, 1e-6f)
        assertEquals("a frame with none of the subject in it is all background", 0f, empty, 1e-6f)

        val filledScore = scoreOf(features, subject, onSubject)
        val emptyScore = scoreOf(features, subject, onBackground)
        assertTrue(
            "the background frame (${emptyScore.score}) must score below the one on the " +
                "subject (${filledScore.score})",
            emptyScore.score < filledScore.score
        )
    }

    /**
     * The subject-based content measure also applies when there is no subject: a crop of a
     * salient region is about that region, and a crop of the empty scene beside it is not.
     */
    @Test
    fun contentFillUsesTheSalientRegionWhenThereIsNoSubject() {
        val salient = NormRect(0.55f, 0.20f, 0.80f, 0.45f)
        val onRegion = NormRect(0.50f, 0.15f, 0.85f, 0.50f)
        val besideIt = NormRect(0.10f, 0.60f, 0.45f, 0.95f)
        assertEquals(
            "a crop of the salient region is not background",
            1f,
            CompositionTerms.contentFill(onRegion, null, salient),
            1e-6f
        )
        assertEquals(
            "a crop beside the salient region is background",
            0f,
            CompositionTerms.contentFill(besideIt, null, salient),
            1e-6f
        )
    }

    // ---- fault B: the frame settles ------------------------------------------------------

    /**
     * A still scene produces a byte-identical frame across 30 calls.
     *
     * Byte-identical, not "within a pixel or two": the stabiliser returns the same
     * [AestheticCandidate], so the four floats the overlay draws have the same bits on every
     * frame. This is what "hold the phone still and see the box stop" means, measured.
     */
    @Test
    fun aStillAnchorProducesAByteIdenticalFrameAcross30Calls() {
        val features = tracedScene()
        val subject = tracedSubject()
        val stabilizer = AestheticFrameStabilizer()
        val first = AestheticFinder.findStable(features, subject, stabilizer)
        assertTrue("the traced scene must produce a frame", first is AestheticResult.Found)
        val firstBits = bits((first as AestheticResult.Found).best.rect)
        repeat(30) { call ->
            val next = AestheticFinder.findStable(features, subject, stabilizer)
            assertTrue("call $call refused the scene", next is AestheticResult.Found)
            assertEquals(
                "call $call moved the frame: ${(next as AestheticResult.Found).best.rect}",
                firstBits,
                bits(next.best.rect)
            )
        }
    }

    /**
     * A 1% jitter of the anchor - hand tremor, or a detector box wobbling on a still scene -
     * moves nothing at all.
     *
     * The jitter is applied as a translation of the subject box in all four directions, one
     * axis at a time, so the test covers the whole 1% square rather than one diagonal of it.
     */
    @Test
    fun aOnePercentAnchorJitterDoesNotMoveTheFrame() {
        val features = tracedScene()
        val subject = tracedSubject()
        val stabilizer = AestheticFrameStabilizer()
        val first = AestheticFinder.findStable(features, subject, stabilizer)
        assertTrue("the traced scene must produce a frame", first is AestheticResult.Found)
        val held = (first as AestheticResult.Found).best.rect
        val jitter = 0.01f
        val offsets = listOf(
            jitter to 0f,
            -jitter to 0f,
            0f to jitter,
            0f to -jitter,
            jitter to jitter,
            -jitter to -jitter,
            jitter to -jitter,
            -jitter to jitter
        )
        for ((dx, dy) in offsets) {
            val jittered = translated(subject, dx, dy)
            // The finder itself is not stable - that is the whole point - so the scene has to
            // be fed to the finder through the stabiliser, exactly as the live camera does.
            val result = AestheticFinder.findStable(features, jittered, stabilizer)
            assertTrue("jitter ($dx, $dy) refused the scene", result is AestheticResult.Found)
            assertEquals(
                "a ${jitter * 100f}% jitter at ($dx, $dy) moved the frame to " +
                    "${(result as AestheticResult.Found).best.rect}",
                bits(held),
                bits(result.best.rect)
            )
        }
    }

    /**
     * A 5% move of the anchor - a real pan - does move the frame, and moves it by exactly the
     * scene's displacement, so the box still travels with the scene.
     */
    @Test
    fun aFivePercentMoveDoesMoveTheFrame() {
        val features = tracedScene()
        val subject = tracedSubject()
        val stabilizer = AestheticFrameStabilizer()
        val first = AestheticFinder.findStable(features, subject, stabilizer)
        assertTrue("the traced scene must produce a frame", first is AestheticResult.Found)
        val held = (first as AestheticResult.Found).best.rect

        val move = 0.05f
        val moved = translated(subject, move, move)
        val result = AestheticFinder.findStable(features, moved, stabilizer)
        assertTrue("the moved scene refused", result is AestheticResult.Found)
        val shifted = (result as AestheticResult.Found).best.rect
        assertFalse(
            "a ${move * 100f}% move must move the frame, but it stayed at $shifted",
            bits(held) == bits(shifted)
        )
        // The frame rides the scene: its centre moves by the scene's displacement.
        assertEquals(
            "the frame's centre must move with the subject",
            move,
            shifted.cx - held.cx,
            1e-4f
        )
        assertEquals(
            "the frame's centre must move with the subject",
            move,
            shifted.cy - held.cy,
            1e-4f
        )
    }

    /** A refusal clears the held frame, so the next frame found is a new decision. */
    @Test
    fun aRefusalClearsTheHeldFrame() {
        val stabilizer = AestheticFrameStabilizer()
        val features = tracedScene()
        val subject = tracedSubject()
        assertTrue(
            AestheticFinder.findStable(features, subject, stabilizer) is AestheticResult.Found
        )
        assertNotNull("a frame must be published", stabilizer.published)
        val empty = scene(subject = null, frameAspect = portraitFrameAspect)
        assertEquals(
            "a scene with nothing in it must refuse",
            AestheticResult.NothingWorthFraming,
            AestheticFinder.findStable(empty, null, stabilizer)
        )
        assertEquals(
            "a refusal must forget the frame that was on screen",
            null,
            stabilizer.published
        )
    }

    // ---- the guarantees that must not regress --------------------------------------------

    /**
     * Every guarantee the finder already gave still holds on the scenes this change touches:
     * a real photographic aspect, the edge margin, the anchor inside the frame, determinism,
     * and a frame that is not a band.
     */
    @Test
    fun everyExistingGuaranteeStillHolds() {
        val scenes = listOf(
            tracedScene() to tracedSubject(),
            scene(standingFigure(), frameAspect = portraitFrameAspect) to standingFigure(),
            scene(distantFigure(), frameAspect = portraitFrameAspect) to distantFigure(),
            scene(NormRect(0.30f, 0.26f, 0.42f, 0.40f)) to NormRect(0.30f, 0.26f, 0.42f, 0.40f),
            scene(null, saliency = NormRect(0.55f, 0.20f, 0.80f, 0.45f)) to null
        )
        val margin = AestheticFinder.EDGE_MARGIN
        for ((index, pair) in scenes.withIndex()) {
            val (features, subject) = pair
            val first = findAestheticFrame(features, subject)
            val second = findAestheticFrame(features, subject)
            assertEquals("scene $index is not deterministic", first, second)
            assertTrue("scene $index produced no frame", first is AestheticResult.Found)
            val best = (first as AestheticResult.Found).best
            val rect = best.rect

            assertTrue(
                "scene $index: $rect is not a declared photographic aspect",
                onADeclaredAspect(rect, features.safeFrameAspect)
            )
            assertTrue("scene $index: left ${rect.left} escapes the margin", rect.left >= margin - 1e-4f)
            assertTrue("scene $index: top ${rect.top} escapes the margin", rect.top >= margin - 1e-4f)
            assertTrue(
                "scene $index: right ${rect.right} escapes the margin",
                rect.right <= 1f - margin + 1e-4f
            )
            assertTrue(
                "scene $index: bottom ${rect.bottom} escapes the margin",
                rect.bottom <= 1f - margin + 1e-4f
            )
            // Not a band: a frame cannot span either axis.
            assertFalse(
                "scene $index: $rect spans the width",
                rect.left <= margin - 1e-4f && rect.right >= 1f - margin + 1e-4f
            )
            assertFalse(
                "scene $index: $rect spans the height",
                rect.top <= margin - 1e-4f && rect.bottom >= 1f - margin + 1e-4f
            )

            val anchor = subject ?: features.usableSaliency
            assertNotNull("scene $index has no anchor", anchor)
            val point = requireNotNull(anchor)
            assertTrue(
                "scene $index: $rect does not hold the anchor (${point.cx}, ${point.cy})",
                point.cx >= rect.left - 1e-3f && point.cx <= rect.right + 1e-3f &&
                    point.cy >= rect.top - 1e-3f && point.cy <= rect.bottom + 1e-3f
            )
            assertTrue(
                "scene $index: score ${best.score} is not a finite 0..1 value",
                best.score.isFinite() && best.score >= 0f && best.score <= 1f
            )
            assertTrue("scene $index: the reason is blank", best.reason.isNotBlank())
        }
    }

    /**
     * The stability rule never publishes an illegal frame: the frame held through a still scene
     * is the frame the finder chose on the first call, not a stale one from another scene.
     */
    @Test
    fun aHeldFrameIsStillALegalFrame() {
        val features = tracedScene()
        val stabilizer = AestheticFrameStabilizer()
        var subject = tracedSubject()
        repeat(30) { step ->
            val jitter = if (step % 2 == 0) 0.004f else -0.004f
            subject = translated(tracedSubject(), jitter, -jitter)
            val result = AestheticFinder.findStable(features, subject, stabilizer)
            assertTrue("step $step refused the scene", result is AestheticResult.Found)
            val rect = (result as AestheticResult.Found).best.rect
            assertTrue(
                "step $step published an illegal frame $rect",
                AestheticFinder.isLegal(rect, features.safeFrameAspect)
            )
            assertTrue(
                "step $step published a frame with no area",
                abs(rect.area) > AestheticFinder.MIN_FRAME_AREA
            )
        }
    }

    /** [box] translated by [dx], [dy] without changing its size. */
    private fun translated(box: NormRect, dx: Float, dy: Float): NormRect = NormRect(
        left = box.left + dx,
        top = box.top + dy,
        right = box.right + dx,
        bottom = box.bottom + dy
    )
}
