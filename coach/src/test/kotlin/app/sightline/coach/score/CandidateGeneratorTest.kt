package app.sightline.coach.score

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * Tests for candidate generation, plus the geometry contract the generator rests on.
 *
 * The generator is where a bad crop can be introduced silently - a candidate that leaves the
 * frame, or a duplicate that wins a tie by accident, is invisible in the final score. So these
 * tests are mostly invariants over every candidate rather than assertions about one winner.
 *
 * The [NormRect] tests live here because the generator is the component that constructs rects
 * and the only component allowed to reject one; if `isValid` or `area` were wrong, every
 * candidate would be wrong in a way the scoring tests could not see.
 */
class CandidateGeneratorTest {

    private fun scene(
        subject: NormRect? = null,
        saliency: NormRect? = null,
        frameAspect: Float = 4f / 3f
    ): SceneFeatures = SceneFeatures(
        subjectBounds = subject,
        saliencyCentroid = saliency,
        horizonDegrees = 0f,
        clippedHighlights = 0f,
        clippedShadows = 0f,
        faceBounds = emptyList(),
        frameAspect = frameAspect
    )

    /** Subject off-centre enough that every strategy produces a different crop. */
    private fun offCentreScene(): SceneFeatures = scene(
        subject = NormRect(0.55f, 0.30f, 0.75f, 0.70f),
        saliency = NormRect(0.60f, 0.36f, 0.92f, 0.80f)
    )

    // ---- what the generator must offer ---------------------------------------------------

    @Test
    fun allFourProductAspectsAreOffered() {
        val candidates = CandidateGenerator.generate(offCentreScene())
        val present = candidates.map { it.aspect }.toSet()
        assertEquals(
            "every shipped aspect ratio must appear",
            CropAspect.values().toSet(),
            present
        )
        assertTrue("expected candidates at 3:4", CropAspect.THREE_FOUR in present)
        assertTrue("expected candidates at 4:5", CropAspect.FOUR_FIVE in present)
        assertTrue("expected candidates at 1:1", CropAspect.SQUARE in present)
        assertTrue("expected candidates at 9:16", CropAspect.NINE_SIXTEEN in present)
    }

    @Test
    fun offersSubjectCentredSaliencyCentredAndThirdsCandidates() {
        val candidates = CandidateGenerator.generate(offCentreScene())
        val strategies = candidates.map { it.strategy }.toSet()
        assertTrue("no subject-centred candidate", CropStrategy.SUBJECT_CENTRED in strategies)
        assertTrue("no saliency-centred candidate", CropStrategy.SALIENCY_CENTRED in strategies)
        assertTrue("no thirds candidate", CropStrategy.THIRDS in strategies)
    }

    @Test
    fun aThirdsCandidatePutsTheSubjectOnAThirdsIntersection() {
        val scene = offCentreScene()
        val subject = subjectOf(scene)
        val thirdsCandidates = CandidateGenerator.generate(scene)
            .filter { it.strategy == CropStrategy.THIRDS }
        assertTrue("expected thirds candidates", thirdsCandidates.isNotEmpty())
        for (candidate in thirdsCandidates) {
            val rx = candidate.crop.relativeX(subject.cx)
            val ry = candidate.crop.relativeY(subject.cy)
            val onX = abs(rx - 1f / 3f) < 1e-3f || abs(rx - 2f / 3f) < 1e-3f
            val onY = abs(ry - 1f / 3f) < 1e-3f || abs(ry - 2f / 3f) < 1e-3f
            assertTrue(
                "thirds candidate ${candidate.aspect.label} put the subject at ($rx, $ry)",
                onX && onY
            )
        }
    }

    @Test
    fun everyCandidateFitsInsideTheFrame() {
        val scenes = listOf(
            offCentreScene(),
            scene(subject = NormRect(0f, 0f, 0.2f, 0.2f)),
            scene(subject = NormRect(0.8f, 0.8f, 1f, 1f)),
            scene(subject = NormRect(0f, 0f, 1f, 1f)),
            scene(saliency = NormRect(0.45f, 0.45f, 0.55f, 0.55f)),
            scene(subject = NormRect(0.3f, 0.3f, 0.6f, 0.7f), frameAspect = 16f / 9f),
            scene(subject = NormRect(0.3f, 0.3f, 0.6f, 0.7f), frameAspect = 9f / 16f)
        )
        for ((i, s) in scenes.withIndex()) {
            for (candidate in CandidateGenerator.generate(s)) {
                val crop = candidate.crop
                assertTrue("scene $i: ${crop} is not valid", crop.isValid())
                assertTrue(
                    "scene $i: ${crop} escapes the unit square",
                    crop.left >= -NormRect.EDGE_TOLERANCE &&
                        crop.top >= -NormRect.EDGE_TOLERANCE &&
                        crop.right <= 1f + NormRect.EDGE_TOLERANCE &&
                        crop.bottom <= 1f + NormRect.EDGE_TOLERANCE
                )
            }
        }
    }

    @Test
    fun everyCandidateMeetsTheMinimumAreaFraction() {
        val scenes = listOf(
            offCentreScene(),
            scene(subject = NormRect(0.02f, 0.02f, 0.22f, 0.22f)),
            scene(subject = NormRect(0.3f, 0.3f, 0.6f, 0.7f), frameAspect = 16f / 9f),
            scene(saliency = NormRect(0.6f, 0.6f, 0.9f, 0.9f))
        )
        for ((i, s) in scenes.withIndex()) {
            val candidates = CandidateGenerator.generate(s)
            assertTrue("scene $i produced no candidates", candidates.isNotEmpty())
            for (candidate in candidates) {
                assertTrue(
                    "scene $i: ${candidate.crop} has area ${candidate.crop.area}, below " +
                        CandidateGenerator.MIN_AREA_FRACTION,
                    candidate.crop.area >= CandidateGenerator.MIN_AREA_FRACTION
                )
            }
        }
    }

    @Test
    fun candidatePixelAspectMatchesItsLabel() {
        val frameAspect = 4f / 3f
        for (candidate in CandidateGenerator.generate(offCentreScene())) {
            // A normalised rect's pixel aspect is (w / h) * frameAspect.
            val pixelAspect = (candidate.crop.width / candidate.crop.height) * frameAspect
            assertTrue(
                "candidate ${candidate.aspect.label} has pixel aspect $pixelAspect",
                abs(pixelAspect - candidate.aspect.ratio) < 1e-3f
            )
        }
    }

    @Test
    fun candidateIndexesAreDenseAndOrdered() {
        val candidates = CandidateGenerator.generate(offCentreScene())
        assertEquals(
            "indexes must be 0..n-1 in order, they are the last tie-breaker",
            candidates.indices.toList(),
            candidates.map { it.index }
        )
    }

    @Test
    fun generationIsDeterministicAndFreeOfDuplicates() {
        val scene = offCentreScene()
        val first = CandidateGenerator.generate(scene)
        val second = CandidateGenerator.generate(scene)
        assertEquals("two calls produced different candidates", first, second)

        val seen = ArrayList<NormRect>()
        for (candidate in first) {
            val duplicate = seen.any {
                abs(it.left - candidate.crop.left) < 1e-6f &&
                    abs(it.top - candidate.crop.top) < 1e-6f &&
                    abs(it.right - candidate.crop.right) < 1e-6f &&
                    abs(it.bottom - candidate.crop.bottom) < 1e-6f
            }
            assertFalse("duplicate crop offered: ${candidate.crop}", duplicate)
            seen.add(candidate.crop)
        }
    }

    @Test
    fun noSubjectAndNoSaliencyYieldsNoCandidates() {
        assertTrue(
            "nothing to anchor to must produce nothing",
            CandidateGenerator.generate(scene()).isEmpty()
        )
    }

    @Test
    fun aSaliencyOnlySceneIsEnoughToGenerateCandidates() {
        val candidates = CandidateGenerator.generate(
            scene(saliency = NormRect(0.4f, 0.4f, 0.6f, 0.6f))
        )
        assertTrue("saliency alone must be frameable", candidates.isNotEmpty())
        assertTrue(
            "with no subject there can be no subject-anchored candidate",
            candidates.none {
                it.strategy == CropStrategy.SUBJECT_CENTRED || it.strategy == CropStrategy.THIRDS
            }
        )
    }

    @Test
    fun aSubjectTooCloseToTheCornerStillGetsCandidates() {
        val candidates = CandidateGenerator.generate(scene(subject = NormRect(0f, 0f, 0.15f, 0.15f)))
        assertTrue("a corner subject must still be frameable", candidates.isNotEmpty())
        assertTrue("every candidate must be valid", candidates.all { it.crop.isValid() })
    }

    @Test
    fun acceptsRejectsCropsBelowTheMinimumArea() {
        val tiny = NormRect(0.4f, 0.4f, 0.5f, 0.5f)
        assertFalse("a 1% crop must be rejected", CandidateGenerator.accepts(tiny))
        assertTrue(
            "a 40% crop must be accepted",
            CandidateGenerator.accepts(NormRect(0.3f, 0.1f, 0.7f, 0.9f))
        )
        assertFalse(
            "a rect outside the frame must be rejected",
            CandidateGenerator.accepts(NormRect(-0.1f, 0f, 0.5f, 0.5f))
        )
        assertFalse(
            "a degenerate rect must be rejected",
            CandidateGenerator.accepts(NormRect(0.4f, 0.4f, 0.4f, 0.9f))
        )
    }

    @Test
    fun normalisedAspectConvertsPixelAspectIntoFrameUnits() {
        // A 3:4 crop of a 4:3 frame is 0.5625 wide for the full height, not 0.75.
        assertEquals(
            0.5625f,
            CandidateGenerator.normalisedAspectFor(CropAspect.THREE_FOUR, 4f / 3f),
            1e-6f
        )
        assertEquals(
            0.75f,
            CandidateGenerator.normalisedAspectFor(CropAspect.NINE_SIXTEEN, 3f / 4f),
            1e-6f
        )
        assertEquals(
            "an unusable frame aspect must not divide by zero",
            0f,
            CandidateGenerator.normalisedAspectFor(CropAspect.SQUARE, 0f),
            0f
        )
    }

    // ---- the geometry contract underneath ----------------------------------------------

    @Test
    fun normRectDerivesItsCentreAndExtent() {
        val rect = NormRect(0.2f, 0.1f, 0.6f, 0.5f)
        assertEquals(0.4f, rect.cx, 1e-6f)
        assertEquals(0.3f, rect.cy, 1e-6f)
        assertEquals(0.4f, rect.width, 1e-6f)
        assertEquals(0.4f, rect.height, 1e-6f)
        assertEquals(0.16f, rect.area, 1e-6f)
        assertTrue(rect.isValid())
        assertTrue(rect.contains(NormRect(0.25f, 0.15f, 0.55f, 0.45f)))
        assertFalse(rect.contains(NormRect(0.1f, 0.15f, 0.55f, 0.45f)))
    }

    @Test
    fun normRectValidityRejectsNonFiniteDegenerateAndOutOfFrameRects() {
        assertFalse("NaN", NormRect(Float.NaN, 0f, 0.5f, 0.5f).isValid())
        assertFalse("infinite", NormRect(0f, 0f, Float.POSITIVE_INFINITY, 0.5f).isValid())
        assertFalse("zero width", NormRect(0.5f, 0f, 0.5f, 0.5f).isValid())
        assertFalse("inverted", NormRect(0.6f, 0f, 0.5f, 0.5f).isValid())
        assertFalse("left of frame", NormRect(-0.2f, 0f, 0.5f, 0.5f).isValid())
        assertFalse("below frame", NormRect(0f, 0.5f, 0.5f, 1.2f).isValid())
        assertTrue("exactly the frame", NormRect(0f, 0f, 1f, 1f).isValid())
        assertTrue("float rounding at the border",
            NormRect(0f, 0f, 1.000001f, 1f).isValid())
    }

    @Test
    fun normRectIntersectionNeedsPositiveOverlap() {
        val a = NormRect(0f, 0f, 0.5f, 0.5f)
        assertTrue(a.intersects(NormRect(0.25f, 0.25f, 0.75f, 0.75f)))
        assertFalse("sharing an edge is not intersecting",
            a.intersects(NormRect(0.5f, 0f, 1f, 0.5f)))
        assertFalse("disjoint", a.intersects(NormRect(0.6f, 0.6f, 0.9f, 0.9f)))
        assertEquals(0.0625f, a.intersectionArea(NormRect(0.25f, 0.25f, 0.75f, 0.75f)), 1e-6f)
        assertEquals(0f, a.intersectionArea(NormRect(0.6f, 0.6f, 0.9f, 0.9f)), 0f)
    }

    @Test
    fun normRectScalesAboutItsCentreAndStaysInsideTheFrame() {
        val rect = NormRect(0.2f, 0.2f, 0.6f, 0.6f)
        val grown = rect.scaledAboutCenter(1.5f, 1.5f)
        assertEquals("centre must not move", rect.cx, grown.cx, 1e-6f)
        assertEquals(0.6f, grown.width, 1e-6f)
        assertTrue("grown rect must stay in the frame", grown.isValid())

        val shrunk = rect.scaledAboutCenter(0.5f, 0.5f)
        assertEquals(0.2f, shrunk.width, 1e-6f)
        assertEquals(rect.cx, shrunk.cx, 1e-6f)
        assertTrue(shrunk.isValid())

        val huge = NormRect(0.1f, 0.1f, 0.9f, 0.9f).scaledAboutCenter(4f, 4f)
        assertTrue("over-scaling must clamp, not escape the frame", huge.isValid())
    }

    @Test
    fun normRectRelativeCoordinatesFlagACutSubject() {
        val crop = NormRect(0.4f, 0.4f, 0.8f, 0.8f)
        assertEquals(0.5f, crop.relativeX(0.6f), 1e-6f)
        assertEquals(0f, crop.relativeX(0.4f), 1e-6f)
        assertTrue("a point left of the crop must read as negative", crop.relativeX(0.2f) < 0f)
    }

    @Test
    fun centredFactoryBuildsTheExpectedRect() {
        val rect = NormRect.centred(0.5f, 0.5f, 0.4f, 0.2f)
        assertEquals(0.3f, rect.left, 1e-6f)
        assertEquals(0.4f, rect.top, 1e-6f)
        assertEquals(0.7f, rect.right, 1e-6f)
        assertEquals(0.6f, rect.bottom, 1e-6f)
    }

    @Test
    fun sceneFeaturesReportsWhatItHas() {
        val empty = scene()
        assertFalse(empty.hasSubject)
        assertFalse(empty.hasSaliency)
        assertFalse(empty.hasAnythingToFrame)
        assertNull(empty.topOfHead)

        val withSubject = scene(subject = NormRect(0.3f, 0.3f, 0.5f, 0.7f))
        assertTrue(withSubject.hasSubject)
        assertTrue(withSubject.hasAnythingToFrame)
        assertNotNull("no face, so the subject top is the head", withSubject.topOfHead)
        assertEquals(0.3f, requireNotNull(withSubject.topOfHead), 1e-6f)

        val withFace = SceneFeatures(
            subjectBounds = NormRect(0.3f, 0.3f, 0.5f, 0.7f),
            saliencyCentroid = null,
            horizonDegrees = 0f,
            clippedHighlights = 0f,
            clippedShadows = 0f,
            faceBounds = listOf(NormRect(0.35f, 0.32f, 0.45f, 0.42f)),
            frameAspect = 4f / 3f
        )
        assertEquals("the face top wins over the body top", 0.32f, requireNotNull(withFace.topOfHead), 1e-6f)
    }

    /** Subject box for a fixture that is expected to have one. */
    private fun subjectOf(scene: SceneFeatures): NormRect =
        requireNotNull(scene.subjectBounds) { "fixture must declare a subject" }

}
