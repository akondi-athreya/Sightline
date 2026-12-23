package app.sightline.coach.score

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * The rules the aesthetic finder must satisfy, each one asserted on its own.
 *
 * The centrepiece is the traced scene: a real 0.9.6 session on a vivo I2203 where the old
 * pipeline produced `rect=0.13,0.00,0.88,1.00` and `rect=0.24,0.00,0.66,1.00` - both
 * aspect-correct, both spanning the full height, both unusable because a band has no centre to
 * aim at. [tracedSceneYieldsARectangleNotABand] is the proof that the new finder does not
 * reproduce them, and [theRecordedBandsAreNotLegalFrames] is the proof that it cannot: the rule
 * that rejects them is stated, not emergent.
 *
 * Every test is pure - no Android, no clock, no bitmaps - because the finder is a function of
 * [SceneFeatures] alone.
 */
class AestheticFinderTest {

    // ---- the scene that produced the bands -------------------------------------------------

    /**
     * The traced scene, as recorded.
     *
     * The subject box `(0.000, 0.380)-(0.560, 1.000)` is the one from the 92-second session
     * replayed in `RealSessionReplayTest`: a person filling most of the picture, clipped by two
     * of its edges. The frame aspect is 4:3, the analysis buffer the session was measured on
     * being 960x720. No saliency box is supplied because the trace did not record one; the
     * subject alone is what the old pipeline was given too, which is what makes this a like-for
     * like comparison.
     */
    private fun tracedScene(): SceneFeatures = SceneFeatures(
        subjectBounds = NormRect(0.000f, 0.380f, 0.560f, 1.000f),
        saliencyCentroid = null,
        horizonDegrees = 0f,
        clippedHighlights = 0.02f,
        clippedShadows = 0.03f,
        faceBounds = emptyList(),
        frameAspect = 4f / 3f
    )

    private fun tracedSubject(): NormRect = NormRect(0.000f, 0.380f, 0.560f, 1.000f)

    private fun scene(
        subject: NormRect? = null,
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

    /** A small, clearly off-centre subject on an otherwise empty 4:3 picture. */
    private fun offCentreScene(): SceneFeatures =
        scene(subject = NormRect(0.30f, 0.26f, 0.42f, 0.40f))

    /** Every frame the answer carries, best first. */
    private fun frames(result: AestheticResult): List<AestheticCandidate> = when (result) {
        is AestheticResult.Found -> listOf(result.best) + result.alternatives
        AestheticResult.NothingWorthFraming -> emptyList()
    }

    /** The pixel aspect of a normalised rect on a picture of [frameAspect]. */
    private fun pixelAspect(rect: NormRect, frameAspect: Float): Float =
        (rect.width / rect.height) * frameAspect

    /** How far [rect]'s pixel aspect is from the nearest shipped ratio, as a fraction of it. */
    private fun aspectError(rect: NormRect, frameAspect: Float): Float {
        val actual = pixelAspect(rect, frameAspect)
        val nearest = CropAspect.values().minByOrNull { abs(it.ratio - actual) }
        assertNotNull("CropAspect must declare at least one ratio", nearest)
        val ratio = nearest?.ratio ?: 0f
        if (ratio <= 0f) return Float.MAX_VALUE
        return abs(actual - ratio) / ratio
    }

    private fun distanceToNearestGridPoint(rect: NormRect, subject: NormRect): Float {
        val px = rect.relativeX(subject.cx)
        val py = rect.relativeY(subject.cy)
        val points = listOf(
            1f / 3f to 1f / 3f, 2f / 3f to 1f / 3f, 1f / 3f to 2f / 3f, 2f / 3f to 2f / 3f,
            0.382f to 0.382f, 0.618f to 0.382f, 0.382f to 0.618f, 0.618f to 0.618f
        )
        var nearest = Float.MAX_VALUE
        for (point in points) {
            val dx = px - point.first
            val dy = py - point.second
            val d = dx * dx + dy * dy
            if (d < nearest) nearest = d
        }
        return if (nearest == Float.MAX_VALUE) Float.MAX_VALUE else sqrt(nearest)
    }

    // ---- rule 1 and 2: a real aspect, and never a band -------------------------------------

    @Test
    fun tracedSceneYieldsARectangleNotABand() {
        val result = findAestheticFrame(tracedScene(), tracedSubject())
        assertTrue(
            "the traced scene must produce a frame, not a refusal: $result",
            result is AestheticResult.Found
        )
        val rect = (result as AestheticResult.Found).best.rect

        // Both axes strictly inside the picture - the exact property the recorded bands broke.
        assertTrue("left edge ${rect.left} is flush to the picture", rect.left > 0f)
        assertTrue("right edge ${rect.right} is flush to the picture", rect.right < 1f)
        assertTrue("top edge ${rect.top} is flush to the picture", rect.top > 0f)
        assertTrue("bottom edge ${rect.bottom} is flush to the picture", rect.bottom < 1f)

        // The margin, stated as a number rather than as "inside": 4% on every side.
        val margin = AestheticFinder.EDGE_MARGIN
        assertTrue("left ${rect.left} inside the ${margin} margin", rect.left >= margin - 1e-4f)
        assertTrue("top ${rect.top} inside the ${margin} margin", rect.top >= margin - 1e-4f)
        assertTrue(
            "right ${rect.right} inside the ${margin} margin",
            rect.right <= 1f - margin + 1e-4f
        )
        assertTrue(
            "bottom ${rect.bottom} inside the ${margin} margin",
            rect.bottom <= 1f - margin + 1e-4f
        )

        // And it is a real photographic aspect, not a sliver.
        assertTrue(
            "aspect error ${aspectError(rect, 4f / 3f)} exceeds 1%",
            aspectError(rect, 4f / 3f) <= 0.01f
        )
    }

    @Test
    fun theRecordedBandsAreNotLegalFrames() {
        // The two rects the shipped build produced on this scene. They are aspect-correct and
        // they contain the subject's centre - which is exactly why the old scorer accepted them.
        val firstBand = NormRect(0.13f, 0.00f, 0.88f, 1.00f)
        val secondBand = NormRect(0.24f, 0.00f, 0.66f, 1.00f)
        assertFalse(
            "the 0.13,0,0.88,1.00 band spans the full height and must be rejected",
            AestheticFinder.isLegal(firstBand, 4f / 3f)
        )
        assertFalse(
            "the 0.24,0,0.66,1.00 band spans the full height and must be rejected",
            AestheticFinder.isLegal(secondBand, 4f / 3f)
        )
        // Sanity: they are the aspect the old code claimed, so the rejection is the margin rule
        // and not an aspect accident.
        assertTrue(
            "the first band is a 1:1 crop",
            abs(pixelAspect(firstBand, 4f / 3f) - 1f) < 0.01f
        )
        assertTrue(
            "the second band is a 9:16 crop",
            abs(pixelAspect(secondBand, 4f / 3f) - 9f / 16f) < 0.01f
        )
    }

    @Test
    fun everyReturnedRectMatchesADeclaredAspectWithinOnePercent() {
        val scenes = listOf(
            tracedScene() to tracedSubject(),
            offCentreScene() to NormRect(0.30f, 0.26f, 0.42f, 0.40f),
            scene(subject = NormRect(0.20f, 0.30f, 0.80f, 0.90f), frameAspect = 0.75f) to
                NormRect(0.20f, 0.30f, 0.80f, 0.90f),
            scene(subject = NormRect(0.30f, 0.30f, 0.60f, 0.70f), frameAspect = 16f / 9f) to
                NormRect(0.30f, 0.30f, 0.60f, 0.70f),
            scene(saliency = NormRect(0.55f, 0.20f, 0.80f, 0.45f)) to null
        )
        for ((index, pair) in scenes.withIndex()) {
            val (features, subject) = pair
            val result = findAestheticFrame(features, subject)
            assertTrue("scene $index produced no frame", result is AestheticResult.Found)
            for (candidate in frames(result)) {
                val error = aspectError(candidate.rect, features.safeFrameAspect)
                assertTrue(
                    "scene $index: ${candidate.rect} is ${error * 100f}% off the nearest " +
                        "declared aspect",
                    error <= 0.01f
                )
            }
        }
    }

    @Test
    fun noRectTouchesTwoOppositeEdges() {
        val scenes = listOf(
            tracedScene() to tracedSubject(),
            offCentreScene() to NormRect(0.30f, 0.26f, 0.42f, 0.40f),
            scene(subject = NormRect(0.00f, 0.00f, 1.00f, 1.00f)) to
                NormRect(0.00f, 0.00f, 1.00f, 1.00f),
            scene(subject = NormRect(0.00f, 0.30f, 0.05f, 0.50f)) to
                NormRect(0.00f, 0.30f, 0.05f, 0.50f)
        )
        val margin = AestheticFinder.EDGE_MARGIN
        for ((index, pair) in scenes.withIndex()) {
            val (features, subject) = pair
            for (candidate in frames(findAestheticFrame(features, subject))) {
                val rect = candidate.rect
                val spansWidth = rect.left <= margin - 1e-4f && rect.right >= 1f - margin + 1e-4f
                val spansHeight = rect.top <= margin - 1e-4f && rect.bottom >= 1f - margin + 1e-4f
                assertFalse("scene $index: ${rect} spans the width", spansWidth)
                assertFalse("scene $index: ${rect} spans the height", spansHeight)
                assertTrue(
                    "scene $index: ${rect} is narrower than the margin allows",
                    rect.width <= 1f - 2f * margin + 1e-3f
                )
                assertTrue(
                    "scene $index: ${rect} is shorter than the margin allows",
                    rect.height <= 1f - 2f * margin + 1e-3f
                )
            }
        }
    }

    // ---- rule 3: anchored, or honest -------------------------------------------------------

    @Test
    fun everyFrameContainsItsAnchor() {
        val scenes = listOf(
            tracedScene() to tracedSubject(),
            offCentreScene() to NormRect(0.30f, 0.26f, 0.42f, 0.40f),
            scene(saliency = NormRect(0.55f, 0.20f, 0.80f, 0.45f)) to null,
            scene(subject = NormRect(0.10f, 0.10f, 0.30f, 0.40f)) to
                NormRect(0.10f, 0.10f, 0.30f, 0.40f)
        )
        for ((index, pair) in scenes.withIndex()) {
            val (features, subject) = pair
            val box = subject ?: features.usableSaliency
            assertNotNull("scene $index has no anchor to test", box)
            val anchor = box ?: continue
            for (candidate in frames(findAestheticFrame(features, subject))) {
                val rect = candidate.rect
                val containsX = anchor.cx >= rect.left - 1e-3f && anchor.cx <= rect.right + 1e-3f
                val containsY = anchor.cy >= rect.top - 1e-3f && anchor.cy <= rect.bottom + 1e-3f
                assertTrue(
                    "scene $index: ${rect} does not hold the anchor " +
                        "(${anchor.cx}, ${anchor.cy})",
                    containsX && containsY
                )
            }
        }
    }

    @Test
    fun featurelessSceneReturnsNothingWorthFraming() {
        // No subject, no saliency: the analyser saw nothing it could call a region.
        val empty = scene()
        assertEquals(
            "a scene with nothing in it must refuse, not invent a frame",
            AestheticResult.NothingWorthFraming,
            findAestheticFrame(empty, null)
        )
        // A degenerate subject box - zero area, nothing visible - is not a subject either.
        assertEquals(
            AestheticResult.NothingWorthFraming,
            findAestheticFrame(empty, NormRect(0.5f, 0.5f, 0.5f, 0.5f))
        )
        // A blown-out frame with only a salient smear in it: 99% of the picture is at pure
        // white, so there is no photograph in it - the caption, not a box.
        val blown = scene(saliency = NormRect(0.4f, 0.4f, 0.6f, 0.6f), highlights = 0.99f)
        assertEquals(
            "a 99% blown scene has nothing worth framing",
            AestheticResult.NothingWorthFraming,
            findAestheticFrame(blown, null)
        )
        // The same blown scene WITH a subject is still a photograph: a person against a white
        // wall. The veto must not apply.
        val blownWithSubject = scene(subject = NormRect(0.3f, 0.2f, 0.6f, 0.8f), highlights = 0.99f)
        assertTrue(
            "a subject against a blown background is still frameable",
            findAestheticFrame(blownWithSubject, NormRect(0.3f, 0.2f, 0.6f, 0.8f))
                is AestheticResult.Found
        )
    }

    @Test
    fun saliencyOnlySceneIsAnchoredOnTheSalientRegion() {
        val salient = NormRect(0.55f, 0.20f, 0.80f, 0.45f)
        val result = findAestheticFrame(scene(saliency = salient), null)
        assertTrue("a salient region alone must be enough", result is AestheticResult.Found)
        val rect = (result as AestheticResult.Found).best.rect
        assertTrue(
            "the frame ${rect} does not hold the salient centre (${salient.cx}, ${salient.cy})",
            salient.cx >= rect.left && salient.cx <= rect.right &&
                salient.cy >= rect.top && salient.cy <= rect.bottom
        )
    }

    // ---- rule 4: deterministic -------------------------------------------------------------

    @Test
    fun sameInputTwiceGivesIdenticalRectAndScore() {
        val scenes = listOf(
            tracedScene() to tracedSubject(),
            offCentreScene() to NormRect(0.30f, 0.26f, 0.42f, 0.40f),
            scene(saliency = NormRect(0.55f, 0.20f, 0.80f, 0.45f)) to null
        )
        for ((index, pair) in scenes.withIndex()) {
            val (features, subject) = pair
            val first = findAestheticFrame(features, subject)
            val second = findAestheticFrame(features, subject)
            assertEquals("scene $index gave a different answer on the second call", first, second)
            val a = (first as AestheticResult.Found).best
            val b = (second as AestheticResult.Found).best
            assertEquals("scene $index: rect differs between calls", a.rect, b.rect)
            assertEquals(
                "scene $index: score differs between calls",
                a.score,
                b.score,
                0f
            )
            assertEquals("scene $index: reason differs between calls", a.reason, b.reason)
        }
    }

    // ---- rule 6: composition, thirds over centre -------------------------------------------

    @Test
    fun offCentreSubjectPrefersAThirdsPlacementOverCentred() {
        val features = offCentreScene()
        val subject = NormRect(0.30f, 0.26f, 0.42f, 0.40f)
        val result = findAestheticFrame(features, subject)
        assertTrue("the off-centre scene must produce a frame", result is AestheticResult.Found)
        val best = (result as AestheticResult.Found).best

        // The same frame, same size, dead-centred on the subject: the shot everyone already
        // takes, and the one the product exists to improve on.
        val centred = NormRect.centred(subject.cx, subject.cy, best.rect.width, best.rect.height)
        val centredScore = AestheticFinder.evaluate(features, subject, centred)
        assertNotNull(
            "the centred frame must be scoreable, or the comparison is meaningless",
            centredScore
        )
        val rival = centredScore ?: return

        assertTrue(
            "the finder must prefer a thirds frame (${best.score}) over the centred frame " +
                "of the same size (${rival.score})",
            best.score > rival.score
        )
        val bestDistance = distanceToNearestGridPoint(best.rect, subject)
        val rivalDistance = distanceToNearestGridPoint(rival.rect, subject)
        assertTrue(
            "the winning frame puts the subject $bestDistance from a grid point, the centred " +
                "one $rivalDistance - the winner must be the closer of the two",
            bestDistance < rivalDistance
        )
        assertTrue(
            "the winning placement ($bestDistance) must be a real grid placement",
            bestDistance < 0.08f
        )
    }

    // ---- rule 3, at the edge ---------------------------------------------------------------

    @Test
    fun subjectAtTheVeryEdgeDoesNotProduceAFrameOutsideThePicture() {
        // A face half out of the left edge: its centre is inside the 4% margin band, where no
        // legal frame can reach it.
        val subject = NormRect(0.000f, 0.300f, 0.050f, 0.500f)
        val result = findAestheticFrame(scene(subject = subject), subject)
        assertTrue("a subject cut by the edge is still frameable", result is AestheticResult.Found)
        val best = (result as AestheticResult.Found).best
        val rect = best.rect
        val margin = AestheticFinder.EDGE_MARGIN
        assertTrue("left ${rect.left} escapes the picture", rect.left >= margin - 1e-4f)
        assertTrue("top ${rect.top} escapes the picture", rect.top >= margin - 1e-4f)
        assertTrue("right ${rect.right} escapes the picture", rect.right <= 1f - margin + 1e-4f)
        assertTrue("bottom ${rect.bottom} escapes the picture", rect.bottom <= 1f - margin + 1e-4f)
        // It is anchored as close to the subject as a legal frame can be: flush to the margin.
        assertTrue(
            "the frame ${rect} should sit against the margin nearest the subject",
            abs(rect.left - margin) <= 0.01f
        )
        // And it says so, rather than pretending the subject's centre was honoured.
        assertTrue(
            "the reason must record that the anchor was projected: ${best.reason}",
            best.reason.contains("visible edge")
        )
    }

    // ---- rule 5: it explains itself --------------------------------------------------------

    @Test
    fun reasonIsNonBlankForEveryCandidate() {
        val scenes = listOf(
            tracedScene() to tracedSubject(),
            offCentreScene() to NormRect(0.30f, 0.26f, 0.42f, 0.40f),
            scene(saliency = NormRect(0.55f, 0.20f, 0.80f, 0.45f)) to null,
            scene(subject = NormRect(0.00f, 0.30f, 0.05f, 0.50f)) to
                NormRect(0.00f, 0.30f, 0.05f, 0.50f)
        )
        for ((index, pair) in scenes.withIndex()) {
            val (features, subject) = pair
            val all = frames(findAestheticFrame(features, subject))
            assertTrue("scene $index produced no candidates", all.isNotEmpty())
            for (candidate in all) {
                assertTrue(
                    "scene $index: a candidate has a blank reason",
                    candidate.reason.isNotBlank()
                )
                assertTrue(
                    "scene $index: the reason does not name a rule: ${candidate.reason}",
                    candidate.reason.contains(":")
                )
                assertTrue(
                    "scene $index: the score is not a finite 0..1 value: ${candidate.score}",
                    candidate.score.isFinite() && candidate.score >= 0f && candidate.score <= 1f
                )
            }
        }
    }

    @Test
    fun alternativesAreDistinctFrames() {
        val result = findAestheticFrame(tracedScene(), tracedSubject())
        val all = frames(result)
        assertTrue("expected alternatives to be carried", all.size > 1)
        for (i in all.indices) {
            for (j in all.indices) {
                if (i >= j) continue
                val a = all[i].rect
                val b = all[j].rect
                val same = abs(a.left - b.left) < 1e-3f && abs(a.top - b.top) < 1e-3f &&
                    abs(a.right - b.right) < 1e-3f && abs(a.bottom - b.bottom) < 1e-3f
                assertFalse("alternatives $i and $j are the same frame: $a", same)
            }
        }
        for (i in 1 until all.size) {
            assertTrue(
                "alternatives must be ordered by score",
                all[i - 1].score >= all[i].score
            )
        }
    }
}
