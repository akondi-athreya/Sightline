package app.sightline.coach

import app.sightline.coach.score.Candidate
import app.sightline.coach.score.CompositionTerms
import app.sightline.coach.score.CandidateGenerator
import app.sightline.coach.score.CropAspect
import app.sightline.coach.score.CropStrategy
import app.sightline.coach.score.FrameScorer
import app.sightline.coach.score.NormRect
import app.sightline.coach.score.SceneFeatures
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * The shape contract on a recommended frame, and the regression it fixes.
 *
 * ## The defect these tests exist for
 *
 * A real 0.9.6 session on a vivo I2203 traced its own output:
 *
 * ```
 * scan.produced   rect=0.13,0.00,0.88,1.00
 * scan.produced   rect=0.24,0.00,0.66,1.00
 * ```
 *
 * Both recommended frames ran the FULL height of the picture (top 0.00, bottom 1.00) and the
 * first was also three quarters of its width. The user's verdict was "the yellow box is not
 * panning correctly", and they were right for a reason that has nothing to do with panning: a
 * band has no centre worth aiming at.
 *
 * The cause was in [CandidateGenerator]'s placement: the width was capped at the frame and the
 * height was derived from the requested aspect, so on a landscape preview (frameAspect 4/3)
 * every portrait aspect - 3:4, 4:5, 1:1, 9:16 all have a normalised aspect below 1 - came out
 * exactly 1.0 tall, at the top edge. Twelve of the sixteen candidates were full-height bands and
 * the scorer could only choose between them.
 *
 * ## What is asserted here
 *
 * Shape is a PRECONDITION on the field of candidates, not a term: no composition score can tell
 * a band from a frame, because every term is computed against the subject inside the crop. So
 * these tests assert invariants over the whole field, on several frames and several scenes, and
 * they assert the two rules the product owner stated:
 *
 *  1. a candidate is a rectangle that touches no two opposite edges in either axis; and
 *  2. it is one of the four declared aspects, within [CandidateGenerator.ASPECT_TOLERANCE].
 *
 * Reachability is asserted alongside them, because the fix must not have bought shape at the
 * cost of the subject: a frame is only offered if the subject's centre is inside it and it is
 * inside the preview. When neither rule can be satisfied the honest answer is null.
 */
class FrameShapeTest {

    // ---- fixtures ----------------------------------------------------------------------

    /**
     * The scene of the traced session.
     *
     * The geometry is chosen so that the two rects in the trace are exactly the candidates the
     * OLD generator produced for this scene: the subject centre at x = 0.505 puts the 0.75-wide
     * 1:1 band at 0.13..0.88, and the saliency centre at x = 0.451 puts the 0.421875-wide 9:16
     * band at 0.24..0.66. Both are full height. Reproducing the trace exactly is what makes the
     * "before" measurable rather than asserted.
     */
    private fun tracedScene(): SceneFeatures = SceneFeatures(
        subjectBounds = NormRect(0.255f, 0.300f, 0.755f, 1.000f),
        saliencyCentroid = NormRect(0.291f, 0.340f, 0.611f, 0.600f),
        horizonDegrees = 0.4f,
        clippedHighlights = 0.02f,
        clippedShadows = 0.06f,
        faceBounds = listOf(NormRect(0.445f, 0.300f, 0.565f, 0.440f)),
        frameAspect = LANDSCAPE
    )

    /** A subject hugging the left edge of the preview - the classic bad starting frame. */
    private fun edgeScene(frameAspect: Float): SceneFeatures = SceneFeatures(
        subjectBounds = NormRect(0.05f, 0.34f, 0.25f, 0.66f),
        saliencyCentroid = NormRect(0.04f, 0.32f, 0.27f, 0.68f),
        horizonDegrees = 0f,
        clippedHighlights = 0f,
        clippedShadows = 0f,
        faceBounds = listOf(NormRect(0.08f, 0.34f, 0.22f, 0.44f)),
        frameAspect = frameAspect
    )

    /** A subject dead centre, small enough that every aspect has room around it. */
    private fun centreScene(frameAspect: Float): SceneFeatures = SceneFeatures(
        subjectBounds = NormRect(0.40f, 0.34f, 0.60f, 0.66f),
        saliencyCentroid = NormRect(0.38f, 0.32f, 0.62f, 0.68f),
        horizonDegrees = 0f,
        clippedHighlights = 0f,
        clippedShadows = 0f,
        faceBounds = listOf(NormRect(0.43f, 0.34f, 0.57f, 0.44f)),
        frameAspect = frameAspect
    )

    /** A subject already sitting on the upper-left thirds intersection. */
    private fun thirdsScene(frameAspect: Float): SceneFeatures = SceneFeatures(
        subjectBounds = NormRect(0.2333f, 0.1733f, 0.4333f, 0.4933f),
        saliencyCentroid = NormRect(0.22f, 0.16f, 0.45f, 0.51f),
        horizonDegrees = 0f,
        clippedHighlights = 0f,
        clippedShadows = 0f,
        faceBounds = listOf(NormRect(0.2533f, 0.1733f, 0.4133f, 0.2733f)),
        frameAspect = frameAspect
    )

    /** A tall, narrow subject filling the middle of a landscape preview. */
    private fun tallScene(frameAspect: Float): SceneFeatures = SceneFeatures(
        subjectBounds = NormRect(0.42f, 0.05f, 0.58f, 0.98f),
        saliencyCentroid = NormRect(0.41f, 0.10f, 0.59f, 0.90f),
        horizonDegrees = -1.2f,
        clippedHighlights = 0.05f,
        clippedShadows = 0.02f,
        frameAspect = frameAspect
    )

    private fun scenes(): List<SceneFeatures> = FRAME_ASPECTS.flatMap { aspect ->
        listOf(
            edgeScene(aspect),
            centreScene(aspect),
            thirdsScene(aspect),
            tallScene(aspect),
            tracedScene().copy(frameAspect = aspect)
        )
    }

    // ---- 1. no candidate touches two opposite edges, in either axis ---------------------

    /**
     * The invariant the trace broke: no frame may reach both opposite edges of the picture.
     *
     * Checked as the literal rule ("touching the left edge AND the right edge", "touching the
     * top edge AND the bottom edge") and as the stronger span rule the generator enforces
     * ([CandidateGenerator.MAX_SPAN]), over every scene and every preview shape. A band is
     * caught by either.
     */
    @Test
    fun noCandidateTouchesTwoOppositeEdgesInAnyAxis() {
        var checked = 0
        for (scene in scenes()) {
            for (candidate in CandidateGenerator.generate(scene)) {
                val crop = candidate.crop
                val label = "${candidate.aspect.label}/${candidate.strategy} on frame ${scene.frameAspect}: $crop"
                assertFalse(
                    "$label touches the left AND right edges of the frame",
                    touchesLeftAndRight(crop)
                )
                assertFalse(
                    "$label touches the top AND bottom edges of the frame",
                    touchesTopAndBottom(crop)
                )
                assertTrue(
                    "$label spans ${crop.width} of the width; a frame may span at most " +
                        "${CandidateGenerator.MAX_SPAN}",
                    crop.width <= CandidateGenerator.MAX_SPAN + EDGE_SLACK
                )
                assertTrue(
                    "$label spans ${crop.height} of the height; a frame may span at most " +
                        "${CandidateGenerator.MAX_SPAN}",
                    crop.height <= CandidateGenerator.MAX_SPAN + EDGE_SLACK
                )
                checked++
            }
        }
        assertTrue("the sweep must actually have produced candidates, checked $checked", checked > 50)
    }

    // ---- 2. every frame is a declared aspect, within 1% ---------------------------------

    /**
     * A frame is one of the four aspects the product ships, measured from its own corners.
     *
     * The achieved aspect is `width * frameAspect / height` - a PIXEL ratio, which is the ratio
     * the product means and the only one a user can see - and it is compared against the aspect
     * the candidate declares, not against the aspect that was asked for. A rect that is not
     * within 1% of its own declared aspect is not a frame the product ships.
     */
    @Test
    fun everyChosenFrameMatchesItsDeclaredAspectWithinOnePercent() {
        var checked = 0
        for (scene in scenes()) {
            for (candidate in CandidateGenerator.generate(scene)) {
                val achieved = pixelAspect(candidate.crop, scene.frameAspect)
                val declared = candidate.aspect.ratio
                val drift = abs(achieved - declared) / declared
                assertTrue(
                    "${candidate.aspect.label}/${candidate.strategy} on frame " +
                        "${scene.frameAspect} achieved $achieved against a declared $declared " +
                        "(drift ${drift * 100}%)",
                    drift <= CandidateGenerator.ASPECT_TOLERANCE
                )
                assertTrue(
                    "an achieved aspect of $achieved is not one of the declared aspects",
                    CropAspect.values().any { declaredAspect ->
                        abs(achieved - declaredAspect.ratio) / declaredAspect.ratio <=
                            CandidateGenerator.ASPECT_TOLERANCE
                    }
                )
                assertTrue(
                    "${candidate.aspect.label}/${candidate.strategy} is not a proper frame: " +
                        "${candidate.crop}",
                    CandidateGenerator.isProperFrame(candidate.crop, candidate.aspect, scene.frameAspect)
                )
                checked++
            }
        }
        assertTrue("the sweep must actually have produced candidates, checked $checked", checked > 50)
    }

    // ---- 3. the traced scene now yields a proper rectangle -----------------------------

    /**
     * The traced scene, before and after.
     *
     * BEFORE (0.9.6): the generator emitted `0.13,0.00,0.88,1.00` and `0.24,0.00,0.66,1.00` -
     * the two rects in the trace, both 1.00 tall, and the scorer picked a full-height band.
     *
     * AFTER: neither band exists in the field, and the winner is a 3:4 rectangle of
     * 0.495 x 0.880 of the frame at (0.1750, 0.0633)-(0.6700, 0.9433): 660 x 1320 px on a
     * 1440 x 1080 landscape preview, i.e. a portrait 3:4 photograph standing in the picture with
     * clearance on all four sides. That is the frame the user is asked to aim at, and it has a
     * centre.
     */
    @Test
    fun tracedSceneNowYieldsAProperRectangleInsteadOfABand() {
        val scene = tracedScene()
        val candidates = CandidateGenerator.generate(scene)

        // The two rects the device trace printed are gone from the field of candidates.
        assertFalse(
            "the traced band 0.13,0.00,0.88,1.00 is still being generated",
            candidates.any { sameRect(it.crop, TRACED_BAND_SQUARE) }
        )
        assertFalse(
            "the traced band 0.24,0.00,0.66,1.00 is still being generated",
            candidates.any { sameRect(it.crop, TRACED_BAND_NINE_SIXTEEN) }
        )
        assertFalse(
            "a full-height candidate is still being generated: " +
                candidates.filter { touchesTopAndBottom(it.crop) },
            candidates.any { touchesTopAndBottom(it.crop) }
        )

        val winner = FrameScorer.best(scene)
        assertNotNull("the traced scene must still produce a frame", winner)
        val crop = requireNotNull(winner).winnerCrop

        assertEquals(
            "the traced scene's frame should be the 3:4 rectangle",
            CropAspect.THREE_FOUR,
            winner.winner.candidate.aspect
        )
        assertTrue(
            "the frame must be a proper 3:4 rectangle, was ${winner.winner.candidate.aspect} " +
                "at $crop",
            CandidateGenerator.isProperFrame(crop, winner.winner.candidate.aspect, scene.frameAspect)
        )
        assertEquals("frame width", 0.4950f, crop.width, 1e-3f)
        assertEquals("frame height", 0.8800f, crop.height, 1e-3f)
        assertEquals("frame left", 0.1750f, crop.left, 1e-3f)
        assertEquals("frame top", 0.0633f, crop.top, 1e-3f)
        assertFalse("the frame must not touch the top and bottom", touchesTopAndBottom(crop))
        assertFalse("the frame must not touch the left and right", touchesLeftAndRight(crop))
        assertTrue(
            "the frame must leave room on every side, was $crop",
            crop.left > 0f && crop.top > 0f && crop.right < 1f && crop.bottom < 1f
        )
    }

    // ---- 4. the traced bands are not frames at all --------------------------------------

    /**
     * The single line that fails without the fix.
     *
     * `0.13,0.00,0.88,1.00` is a 0.75 x 1.00 rect: area 0.75, well over the 18% floor, inside the
     * frame, upright - so the old [CandidateGenerator.accepts] accepted it, and the old
     * [FrameScorer.reachable] passed it through to the guidance solver. It is now rejected by
     * both, on shape alone, whatever it scores.
     */
    @Test
    fun theTracedBandsAreRejectedAsFrames() {
        assertFalse(
            "0.13,0.00,0.88,1.00 spans the full height and must not be accepted",
            CandidateGenerator.accepts(TRACED_BAND_SQUARE)
        )
        assertFalse(
            "0.24,0.00,0.66,1.00 spans the full height and must not be accepted",
            CandidateGenerator.accepts(TRACED_BAND_NINE_SIXTEEN)
        )
        assertFalse(
            "a 1:1 crop may not span the full height",
            CandidateGenerator.isProperFrame(
                TRACED_BAND_SQUARE,
                CropAspect.SQUARE,
                LANDSCAPE
            )
        )
        assertFalse(
            "a 9:16 crop may not span the full height",
            CandidateGenerator.isProperFrame(
                TRACED_BAND_NINE_SIXTEEN,
                CropAspect.NINE_SIXTEEN,
                LANDSCAPE
            )
        )
        // A frame that would span the full width is rejected on the same rule.
        assertFalse(
            "a frame spanning the full width must not be accepted",
            CandidateGenerator.accepts(NormRect(0f, 0.1f, 1f, 0.9f))
        )

        // And the scorer refuses to hand a band to the guidance solver even when one is
        // constructed by hand and slid into place over the subject.
        val scene = tracedScene()
        val band = Candidate(TRACED_BAND_SQUARE, CropAspect.SQUARE, CropStrategy.SUBJECT_CENTRED, 0)
        assertNull("the scorer must drop a band candidate", FrameScorer.reachable(scene, band))
    }

    // ---- 5. no proper frame fits -> null, never a band ---------------------------------

    /**
     * When the declared aspects cannot fit a frame that is also a proper rectangle, the answer
     * is null.
     *
     * A 12:1 preview is not a phone camera, but it is the shape of the failure the rule has to
     * survive: every portrait aspect is then a sliver of the width, and after the span cap the
     * largest one falls under [CandidateGenerator.MIN_AREA_FRACTION]. There is no frame the
     * product would ship, so "no scoreable scene" is the honest answer - a band is not.
     */
    @Test
    fun sceneWhereNoProperFrameFitsReturnsNull() {
        val impossible = SceneFeatures(
            subjectBounds = NormRect(0.40f, 0.30f, 0.60f, 0.90f),
            saliencyCentroid = null,
            horizonDegrees = 0f,
            clippedHighlights = 0f,
            clippedShadows = 0f,
            frameAspect = 12f
        )
        assertNull("no proper frame fits a 12:1 preview", FrameScorer.best(impossible))
        assertTrue(
            "the candidate field must be empty, not a band",
            CandidateGenerator.generate(impossible).isEmpty()
        )
        assertTrue(
            "no reachable candidate either",
            FrameScorer.reachableCandidates(impossible).isEmpty()
        )

        // A scene with nothing to frame is null for its own reason, and stays null.
        val empty = impossible.copy(subjectBounds = null, saliencyCentroid = null)
        assertNull("nothing to frame must stay null", FrameScorer.best(empty))
    }

    // ---- 6. shape did not cost reachability --------------------------------------------

    /**
     * Every frame offered is still one the subject can occupy: the subject's centre is inside it
     * and the frame is inside the preview.
     *
     * This is the rule the fix must not have traded away. It is asserted on the same sweep as the
     * shape rules, and separately for the edge-hugging scene, which is the case where a margin
     * naively applied would have cut the subject out of its own frame.
     */
    @Test
    fun everyOfferedFrameIsStillOneTheSubjectCanOccupy() {
        for (scene in scenes()) {
            val framed = FrameScorer.framedScene(scene)
            val subject = framed.usableSubject ?: continue
            val reachable = FrameScorer.reachableCandidates(framed)
            assertTrue(
                "a scene with a subject must offer at least one frame (frame ${scene.frameAspect})",
                reachable.isNotEmpty()
            )
            for (candidate in reachable) {
                val crop = candidate.crop
                val label = "${candidate.aspect.label}/${candidate.strategy}: $crop"
                assertTrue(
                    "$label does not contain the subject centre " +
                        "(${subject.cx}, ${subject.cy})",
                    FrameScorer.containsPoint(crop, subject.cx, subject.cy)
                )
                assertTrue("$label is not inside the preview", crop.isValid())
                assertTrue(
                    "$label is not a proper frame after sliding",
                    FrameScorer.isProperFrame(framed, candidate)
                )
            }
        }
    }

    /**
     * The edge-hugging case, spelled out: the frame follows the subject to the edge it is on,
     * and still does not reach the opposite one.
     *
     * A per-edge margin would have had to cut this subject to buy clearance; the span rule lets
     * the frame start at the left edge while keeping its width under the cap, so the subject
     * stays whole and the frame still has no second edge to touch.
     */
    @Test
    fun anEdgeHuggingSubjectGetsAFrameThatFollowsItWithoutSpanning() {
        val scene = edgeScene(LANDSCAPE)
        val winner = requireNotNull(FrameScorer.best(scene)) { "the edge scene must score" }
        val crop = winner.winnerCrop
        val subject = requireNotNull(scene.usableSubject)

        assertTrue(
            "the frame must contain the whole subject, was $crop against $subject",
            crop.contains(subject)
        )
        assertTrue(
            "the frame must leave the subject clear of its edges, was $crop",
            subject.left - crop.left > CompositionTerms.CLEARANCE_FOR_FULL_SCORE * crop.width
        )
        assertFalse("the frame must not touch two opposite edges", touchesLeftAndRight(crop))
        assertFalse("the frame must not touch two opposite edges", touchesTopAndBottom(crop))
    }

    /**
     * Sliding a crop to reach the subject never changes its size, so it can never turn a frame
     * into a band.
     *
     * The scorer moves crops and never resizes them ([FrameScorer.reachable]), which is what
     * makes the shape rule hold after reachability as well as before it: the span is an
     * invariant of the slide. Asserted directly, because "the slide preserves the span" is the
     * whole reason the rule survives the second stage.
     */
    @Test
    fun slidingACropNeverCreatesABand() {
        val scene = tracedScene()
        for (candidate in CandidateGenerator.generate(scene)) {
            val slid = FrameScorer.reachable(scene, candidate) ?: continue
            assertEquals(
                "${candidate.aspect.label}/${candidate.strategy} changed width while sliding",
                candidate.crop.width,
                slid.crop.width,
                1e-5f
            )
            assertEquals(
                "${candidate.aspect.label}/${candidate.strategy} changed height while sliding",
                candidate.crop.height,
                slid.crop.height,
                1e-5f
            )
            assertFalse(
                "${candidate.aspect.label}/${candidate.strategy} became a band after sliding",
                touchesTopAndBottom(slid.crop) || touchesLeftAndRight(slid.crop)
            )
        }
    }

    // ---- helpers -----------------------------------------------------------------------

    /** True when the rect reaches both the left and the right edge of the frame. */
    private fun touchesLeftAndRight(rect: NormRect): Boolean =
        rect.left <= EDGE_SLACK && rect.right >= 1f - EDGE_SLACK

    /** True when the rect reaches both the top and the bottom edge of the frame. */
    private fun touchesTopAndBottom(rect: NormRect): Boolean =
        rect.top <= EDGE_SLACK && rect.bottom >= 1f - EDGE_SLACK

    /** The rect's achieved PIXEL aspect, width / height, on a preview of [frameAspect]. */
    private fun pixelAspect(rect: NormRect, frameAspect: Float): Float =
        (rect.width * frameAspect) / rect.height

    private fun sameRect(a: NormRect, b: NormRect): Boolean =
        abs(a.left - b.left) <= 1e-3f &&
            abs(a.top - b.top) <= 1e-3f &&
            abs(a.right - b.right) <= 1e-3f &&
            abs(a.bottom - b.bottom) <= 1e-3f

    private companion object {
        /** A 4:3 landscape preview: the shape that produced the traced bands. */
        const val LANDSCAPE = 4f / 3f

        /** The preview shapes the sweep covers: landscape, portrait, square, wide. */
        val FRAME_ASPECTS: List<Float> = listOf(4f / 3f, 3f / 4f, 1f, 16f / 9f)

        /** Slack for "on the edge", in normalised units. */
        const val EDGE_SLACK = 1e-3f

        /** The first rect in the 0.9.6 trace: a 1:1 crop stretched to the full height. */
        val TRACED_BAND_SQUARE = NormRect(0.13f, 0.00f, 0.88f, 1.00f)

        /** The second rect in the 0.9.6 trace: a 9:16 crop stretched to the full height. */
        val TRACED_BAND_NINE_SIXTEEN = NormRect(0.24f, 0.00f, 0.66f, 1.00f)
    }
}
