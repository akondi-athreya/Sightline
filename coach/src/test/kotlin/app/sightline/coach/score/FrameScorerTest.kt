package app.sightline.coach.score

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Behavioural tests for the frame scorer.
 *
 * These are written as photographic claims, not as arithmetic checks: each one says "this crop
 * is worse than that crop, for this reason", and the assertion names the term responsible. The
 * point of the suite is that if someone retunes a weight and the product starts preferring the
 * amateur shot, a test fails and says which claim broke.
 */
class FrameScorerTest {

    // ---- fixtures -----------------------------------------------------------------------

    /** A person standing dead centre of a 4:3 landscape frame, head near the top of the body. */
    private fun deadCentreScene(): SceneFeatures = scene(
        subject = NormRect(0.40f, 0.34f, 0.60f, 0.66f),
        saliency = NormRect(0.38f, 0.32f, 0.62f, 0.68f),
        faces = listOf(NormRect(0.43f, 0.34f, 0.57f, 0.44f))
    )

    /** The same person, already sitting on the left thirds intersection. */
    private fun onThirdsScene(): SceneFeatures = scene(
        subject = NormRect(0.2333f, 0.1733f, 0.4333f, 0.4933f),
        saliency = NormRect(0.22f, 0.16f, 0.45f, 0.51f),
        faces = listOf(NormRect(0.2533f, 0.1733f, 0.4133f, 0.2733f))
    )

    /** The same person hugging the left edge of the frame - the classic bad starting frame. */
    private fun edgeScene(): SceneFeatures = scene(
        subject = NormRect(0.05f, 0.34f, 0.25f, 0.66f),
        saliency = NormRect(0.04f, 0.32f, 0.27f, 0.68f),
        faces = listOf(NormRect(0.08f, 0.34f, 0.22f, 0.44f))
    )

    private fun scene(
        subject: NormRect? = null,
        saliency: NormRect? = null,
        horizonDegrees: Float = 0f,
        clippedHighlights: Float = 0f,
        clippedShadows: Float = 0f,
        faces: List<NormRect> = emptyList(),
        frameAspect: Float = 4f / 3f
    ): SceneFeatures = SceneFeatures(
        subjectBounds = subject,
        saliencyCentroid = saliency,
        horizonDegrees = horizonDegrees,
        clippedHighlights = clippedHighlights,
        clippedShadows = clippedShadows,
        faceBounds = faces,
        frameAspect = frameAspect
    )

    private fun relativeCentre(crop: NormRect, subject: NormRect): Pair<Float, Float> =
        crop.relativeX(subject.cx) to crop.relativeY(subject.cy)

    /** Smallest of the four crop-relative gaps between the subject box and the crop edge. */
    private fun clearance(crop: NormRect, subject: NormRect): Float = min(
        min(crop.relativeX(subject.left), 1f - crop.relativeX(subject.right)),
        min(crop.relativeY(subject.top), 1f - crop.relativeY(subject.bottom))
    )

    private fun distanceToNearestThird(rx: Float, ry: Float): Float {
        val thirds = listOf(1f / 3f, 2f / 3f)
        var best = Float.MAX_VALUE
        for (gx in thirds) {
            for (gy in thirds) {
                val d = sqrt((rx - gx) * (rx - gx) + (ry - gy) * (ry - gy))
                if (d < best) best = d
            }
        }
        return best
    }

    private fun assertClose(expected: Float, actual: Float, tolerance: Float, message: String) {
        assertTrue(
            "$message - expected $expected +/- $tolerance but was $actual",
            abs(expected - actual) <= tolerance
        )
    }

    // ---- the claim the product exists to make -------------------------------------------

    @Test
    fun deadCentreSubjectIsMovedOntoAThirdsIntersection() {
        val frame = bestFrame(deadCentreScene())
        val winner = frame.winner
        val subject = subjectOf(deadCentreScene())
        val (rx, ry) = relativeCentre(winner.crop, subject)

        assertTrue(
            "winner should put the subject centre on a thirds intersection, was ($rx, $ry)",
            distanceToNearestThird(rx, ry) < 0.02f
        )
        val distanceFromCentre = sqrt((rx - 0.5f) * (rx - 0.5f) + (ry - 0.5f) * (ry - 0.5f))
        assertTrue(
            "winner must not leave the subject dead centre, was ($rx, $ry)",
            distanceFromCentre > 0.10f
        )
    }

    @Test
    fun deadCentreSubjectLosesToTheThirdsCropOfTheSameScene() {
        val frame = bestFrame(deadCentreScene())
        val subject = subjectOf(deadCentreScene())

        // Every candidate that keeps the subject centred must score below the winner: centring
        // is the amateur mistake this feature exists to correct.
        val centred = frame.candidates.filter { scored ->
            val (rx, ry) = relativeCentre(scored.crop, subject)
            abs(rx - 0.5f) < 0.02f && abs(ry - 0.5f) < 0.02f
        }
        assertTrue("the scene should offer a centred candidate to beat", centred.isNotEmpty())
        for (scored in centred) {
            assertTrue(
                "centred candidate ${scored.candidate.aspect.label}/" +
                    "${scored.candidate.strategy} scored ${scored.score}, " +
                    "not below the winner ${frame.winnerScore}",
                scored.score < frame.winnerScore
            )
        }
    }

    @Test
    fun subjectAlreadyOnAThirdsIntersectionKeepsANearIdentityCrop() {
        val scene = onThirdsScene()
        val frame = bestFrame(scene)
        val subject = subjectOf(scene)
        val (rx, ry) = relativeCentre(frame.winner.crop, subject)

        assertClose(1f / 3f, rx, 0.02f, "subject should stay on the left third")
        assertClose(1f / 3f, ry, 0.02f, "subject should stay on the upper third")

        val largestOffered = frame.candidates.maxOf { it.crop.area }
        assertTrue(
            "a subject already on a third should keep the widest crop: winner covers " +
                "${frame.winner.crop.area} of the frame, the widest candidate covers " +
                "$largestOffered",
            frame.winner.crop.area >= largestOffered * 0.99f
        )
    }

    @Test
    fun edgeHuggingSubjectIsNotLeftTouchingTheFrameEdge() {
        val scene = edgeScene()
        val frame = bestFrame(scene)
        val subject = subjectOf(scene)
        val winnerClearance = clearance(frame.winner.crop, subject)

        assertTrue(
            "winner leaves the subject $winnerClearance from the crop edge; anything at or " +
                "below ${CompositionTerms.TANGENCY_MARGIN} reads as touching",
            winnerClearance > CompositionTerms.CLEARANCE_FOR_FULL_SCORE
        )
        assertClose(1f, frame.winner.terms.edgeTangency, 1e-4f, "edge tangency term should be full")

        // The failure mode really is present in the field of candidates - the frame-centred
        // crop slices the subject straight out of the picture - and the scorer rejected it.
        assertTrue(
            "expected at least one candidate that cuts the subject, to prove the choice mattered",
            frame.candidates.any { clearance(it.crop, subject) <= 0f }
        )
        assertTrue(
            "the winner must contain the subject, not crop it away",
            frame.winner.crop.contains(subject)
        )
    }

    // ---- horizon: near-level is the worst place to be -----------------------------------

    @Test
    fun halfDegreeTiltIsPenalisedHarderThanFiveDegrees() {
        val nearLevel = CompositionTerms.horizon(0.5f)
        val obvious = CompositionTerms.horizon(5f)

        assertTrue(
            "the horizon term must punish 0.5 deg ($nearLevel) harder than 5 deg ($obvious)",
            nearLevel < obvious
        )
        assertTrue("0.5 deg should be close to the floor, was $nearLevel", nearLevel < 0.3f)
        assertTrue("5 deg should read as deliberate, was $obvious", obvious > 0.6f)
        assertTrue(
            "a dead level horizon must score best of all",
            CompositionTerms.horizon(0f) > obvious && CompositionTerms.horizon(0f) > nearLevel
        )
        assertTrue(
            "the penalty must ease monotonically as the tilt becomes obviously intentional",
            CompositionTerms.horizon(0.5f) < CompositionTerms.horizon(1f) &&
                CompositionTerms.horizon(1f) < CompositionTerms.horizon(2f) &&
                CompositionTerms.horizon(2f) < CompositionTerms.horizon(5f)
        )
    }

    @Test
    fun halfDegreeTiltLowersTheWholeFrameScoreMoreThanFiveDegrees() {
        val base = onThirdsScene()
        val nearLevel = bestFrame(base.copy(horizonDegrees = 0.5f))
        val obvious = bestFrame(base.copy(horizonDegrees = 5f))
        val level = bestFrame(base.copy(horizonDegrees = 0f))

        assertTrue(
            "scene score at 0.5 deg (${nearLevel.winnerScore}) must be below 5 deg " +
                "(${obvious.winnerScore})",
            nearLevel.winnerScore < obvious.winnerScore
        )
        assertTrue(
            "both tilts must score below level (${level.winnerScore})",
            obvious.winnerScore < level.winnerScore && nearLevel.winnerScore < level.winnerScore
        )
        // The term responsible is named, so a regression points straight at it.
        assertTrue(
            "the horizon term should carry the difference",
            nearLevel.winner.terms.horizon < obvious.winner.terms.horizon
        )
        assertEquals(
            "every candidate sees the same tilt, so the term must be crop independent",
            nearLevel.winner.terms.horizon,
            nearLevel.candidates.first().terms.horizon,
            1e-6f
        )
    }

    // ---- clipping -----------------------------------------------------------------------

    @Test
    fun blownHighlightsScoreLowerThanACleanFrameWithTheSamePlacement() {
        val clean = bestFrame(deadCentreScene())
        val blown = bestFrame(deadCentreScene().copy(clippedHighlights = 0.30f))

        assertEquals(
            "placement is unchanged, so the winner must be the same crop",
            clean.winner.crop,
            blown.winner.crop
        )
        assertTrue(
            "blown highlights must cost score: ${blown.winnerScore} vs ${clean.winnerScore}",
            blown.winnerScore < clean.winnerScore
        )
        assertTrue(
            "the clipping term should carry the difference",
            blown.winner.terms.clipping < clean.winner.terms.clipping
        )
    }

    @Test
    fun crushedShadowsScoreLowerThanACleanFrameButLessThanBlownHighlights() {
        val clean = bestFrame(deadCentreScene())
        val crushed = bestFrame(deadCentreScene().copy(clippedShadows = 0.30f))
        val blown = bestFrame(deadCentreScene().copy(clippedHighlights = 0.30f))

        assertTrue(
            "crushed shadows must cost score",
            crushed.winnerScore < clean.winnerScore
        )
        assertTrue(
            "the same amount of blown highlight should cost more than crushed shadow",
            blown.winnerScore < crushed.winnerScore
        )
    }

    // ---- determinism and refusal --------------------------------------------------------

    @Test
    fun hundredRunsProduceTheSameWinner() {
        val scene = edgeScene()
        val reference = bestFrame(scene)
        repeat(100) { run ->
            val again = bestFrame(scene)
            assertEquals("run $run picked a different candidate index",
                reference.winner.candidate.index, again.winner.candidate.index)
            assertEquals("run $run picked a different crop",
                reference.winner.crop, again.winner.crop)
            assertEquals("run $run produced a different score",
                reference.winnerScore, again.winnerScore, 0f)
            assertEquals("run $run produced a different candidate list",
                reference.candidates.map { it.candidate.index },
                again.candidates.map { it.candidate.index })
        }
    }

    @Test
    fun noSubjectAndNoSaliencyReturnsNull() {
        assertNull(
            "the scorer must never invent a frame",
            FrameScorer.best(scene())
        )
        assertNull(
            "an invalid subject box is not a subject",
            FrameScorer.best(
                scene(
                    subject = NormRect(0.5f, 0.5f, 0.5f, 0.6f),
                    saliency = NormRect(Float.NaN, 0f, 0.2f, 0.2f)
                )
            )
        )
    }

    @Test
    fun saliencyOnlySceneStillProducesAFrame() {
        val frame = bestFrame(scene(saliency = NormRect(0.30f, 0.45f, 0.55f, 0.75f)))
        assertTrue("the winner must keep the salient region",
            frame.winner.crop.intersects(NormRect(0.30f, 0.45f, 0.55f, 0.75f)))
    }

    // ---- structural guarantees ----------------------------------------------------------

    @Test
    fun everyReturnedCandidateIsInsideTheFrameAndAboveTheMinimumArea() {
        val scenes = listOf(
            deadCentreScene(),
            onThirdsScene(),
            edgeScene(),
            scene(saliency = NormRect(0.30f, 0.45f, 0.55f, 0.75f)),
            scene(subject = NormRect(0.30f, 0.30f, 0.55f, 0.70f), frameAspect = 16f / 9f),
            scene(subject = NormRect(0.30f, 0.30f, 0.55f, 0.70f), frameAspect = 3f / 4f),
            scene(subject = NormRect(0.70f, 0.60f, 0.95f, 0.95f))
        )
        for ((i, s) in scenes.withIndex()) {
            val frame = bestFrame(s)
            for (scored in frame.candidates) {
                val crop = scored.crop
                assertTrue("scene $i: crop $crop is not a valid rect", crop.isValid())
                assertTrue("scene $i: crop $crop leaves the frame", crop.left >= 0f &&
                    crop.top >= 0f && crop.right <= 1f && crop.bottom <= 1f)
                assertTrue(
                    "scene $i: crop area ${crop.area} is below the minimum " +
                        CandidateGenerator.MIN_AREA_FRACTION,
                    crop.area >= CandidateGenerator.MIN_AREA_FRACTION
                )
            }
        }
    }

    @Test
    fun allFourProductAspectRatiosAppearAmongTheCandidates() {
        val frame = bestFrame(onThirdsScene())
        val present = frame.candidates.map { it.candidate.aspect }.toSet()
        for (aspect in CropAspect.values()) {
            assertTrue("aspect ${aspect.label} is missing from the candidates", aspect in present)
        }
    }

    @Test
    fun everyTermStaysInsideTheUnitInterval() {
        val scenes = listOf(
            deadCentreScene(),
            onThirdsScene(),
            edgeScene(),
            scene(saliency = NormRect(0.1f, 0.1f, 0.2f, 0.2f)),
            scene(subject = NormRect(0.0f, 0.0f, 0.2f, 0.2f), clippedHighlights = 1f,
                clippedShadows = 1f, horizonDegrees = 0.4f)
        )
        for (s in scenes) {
            for (scored in FrameScorer.scoreAll(s)) {
                for ((i, term) in scored.terms.asList().withIndex()) {
                    assertTrue("term $i out of range: $term", term in 0f..1f)
                }
                assertTrue("total out of range: ${scored.score}", scored.score in 0f..1f)
            }
        }
    }

    @Test
    fun weightsSumToOne() {
        assertClose(1f, CompositionTerms.totalWeight(), 1e-6f, "weights must sum to 1")
        assertTrue(
            "subject placement must be the heaviest term",
            CompositionTerms.WEIGHT_SUBJECT_PLACEMENT > CompositionTerms.WEIGHT_EDGE_TANGENCY &&
                CompositionTerms.WEIGHT_SUBJECT_PLACEMENT > CompositionTerms.WEIGHT_HEADROOM &&
                CompositionTerms.WEIGHT_SUBJECT_PLACEMENT > CompositionTerms.WEIGHT_NEGATIVE_SPACE &&
                CompositionTerms.WEIGHT_SUBJECT_PLACEMENT > CompositionTerms.WEIGHT_HORIZON &&
                CompositionTerms.WEIGHT_SUBJECT_PLACEMENT > CompositionTerms.WEIGHT_CLIPPING &&
                CompositionTerms.WEIGHT_SUBJECT_PLACEMENT > CompositionTerms.WEIGHT_SALIENCY
        )
    }

    // ---- individual terms ---------------------------------------------------------------

    @Test
    fun deadCentrePlacementScoresFarBelowAThirdsPlacement() {
        val frame = NormRect(0f, 0f, 1f, 1f)
        val centred = NormRect(0.40f, 0.40f, 0.60f, 0.60f)
        val onThird = NormRect(0.2333f, 0.2333f, 0.4333f, 0.4333f)
        val phi = NormRect(0.282f, 0.282f, 0.482f, 0.482f)

        val centredScore = CompositionTerms.subjectPlacement(frame, centred)
        assertTrue("dead centre scored $centredScore, expected well under 0.35",
            centredScore < 0.35f)
        assertClose(1f, CompositionTerms.subjectPlacement(frame, onThird), 1e-3f,
            "a subject on a thirds intersection should score full marks")
        assertTrue(
            "the phi intersection must be rewarded too, was " +
                CompositionTerms.subjectPlacement(frame, phi),
            CompositionTerms.subjectPlacement(frame, phi) > 0.95f
        )
        assertTrue("dead centre must lose to a third", centredScore <
            CompositionTerms.subjectPlacement(frame, onThird))
    }

    @Test
    fun headroomPunishesBothCrampedAndSunkSubjects() {
        val frame = NormRect(0f, 0f, 1f, 1f)
        val cramped = CompositionTerms.headroom(frame, 0.02f)
        val ideal = CompositionTerms.headroom(frame, 0.12f)
        val sunk = CompositionTerms.headroom(frame, 0.55f)
        val cutOff = CompositionTerms.headroom(frame, -0.05f)

        assertClose(1f, ideal, 1e-6f, "12% headroom is the sweet spot")
        assertTrue("2% headroom scored $cramped", cramped < 0.4f)
        assertTrue("55% headroom scored $sunk", sunk < 0.2f)
        assertEquals("a head above the crop top is decapitated", 0f, cutOff, 0f)
        assertEquals("no head, no opinion",
            CompositionTerms.NEUTRAL, CompositionTerms.headroom(frame, null), 0f)
    }

    @Test
    fun negativeSpaceAcceptsThirdsAsymmetryButRejectsAVoid() {
        val frame = NormRect(0f, 0f, 1f, 1f)
        // Subject on the left third: one third of space on the left, two on the right. This is
        // leading space, not a defect, and must score full marks.
        val leading = NormRect(0.25f, 0.2f, 0.45f, 0.8f)
        // Small subject marooned in the middle of a wide empty frame.
        val marooned = NormRect(0.05f, 0.45f, 0.12f, 0.55f)
        // Subject jammed against the right edge with no air at all.
        val jammed = NormRect(0.96f, 0.3f, 1.0f, 0.7f)

        assertClose(1f, CompositionTerms.negativeSpaceBalance(frame, leading), 1e-6f,
            "a third-placed subject with leading space is balanced")
        assertTrue(
            "a subject with 88% dead space on one side scored " +
                CompositionTerms.negativeSpaceBalance(frame, marooned),
            CompositionTerms.negativeSpaceBalance(frame, marooned) < 0.4f
        )
        assertTrue(
            "a subject jammed against the edge scored " +
                CompositionTerms.negativeSpaceBalance(frame, jammed),
            CompositionTerms.negativeSpaceBalance(frame, jammed) < 0.6f
        )
    }

    @Test
    fun edgeTangencyIsZeroWhenTheCropCutsTheSubjectAway() {
        val crop = NormRect(0.5f, 0f, 1f, 1f)
        val subjectLeftOfCrop = NormRect(0.05f, 0.3f, 0.25f, 0.7f)
        assertEquals("a crop that does not contain the subject scores nothing",
            0f, CompositionTerms.edgeTangency(crop, subjectLeftOfCrop), 0f)

        val touching = NormRect(0.5f, 0.3f, 0.7f, 0.7f)
        assertEquals("a subject flush with the crop edge scores nothing",
            0f, CompositionTerms.edgeTangency(crop, touching), 0f)

        val clear = NormRect(0.6f, 0.3f, 0.8f, 0.7f)
        assertClose(1f, CompositionTerms.edgeTangency(crop, clear), 1e-6f,
            "20% clearance should be full marks")
    }

    // ---- tie-breaking -------------------------------------------------------------------

    @Test
    fun tieBreakPrefersTheCandidateCloserToTheSubject() {
        val scene = deadCentreScene()
        val subject = subjectOf(scene)
        val far = candidate(index = 0, cx = 0.15f, cy = 0.15f)
        val near = candidate(index = 1, cx = subject.cx, cy = subject.cy)
        val scored = listOf(
            ScoredCandidate(far, 0.80f, neutralTerms()),
            ScoredCandidate(near, 0.80f, neutralTerms())
        )
        val winner = requireNotNull(FrameScorer.pickWinner(scored, scene))
        assertEquals("equal scores: the crop nearer the subject must win", 1, winner.candidate.index)
    }

    @Test
    fun tieBreakFallsBackToTheLowerIndexWhenEquidistant() {
        val scene = deadCentreScene()
        val subject = subjectOf(scene)
        val left = candidate(index = 3, cx = subject.cx - 0.1f, cy = subject.cy)
        val right = candidate(index = 5, cx = subject.cx + 0.1f, cy = subject.cy)
        val scored = listOf(
            ScoredCandidate(right, 0.80f, neutralTerms()),
            ScoredCandidate(left, 0.80f, neutralTerms())
        )
        val winner = requireNotNull(FrameScorer.pickWinner(scored, scene))
        assertEquals("equidistant: the lower index must win", 3, winner.candidate.index)
    }

    @Test
    fun tieBreakIgnoresCandidatesOutsideTheEpsilon() {
        val scene = deadCentreScene()
        val subject = subjectOf(scene)
        val clearWinner = candidate(index = 0, cx = 0.9f, cy = 0.9f)
        val nearMiss = candidate(index = 1, cx = subject.cx, cy = subject.cy)
        val scored = listOf(
            ScoredCandidate(clearWinner, 0.80f, neutralTerms()),
            ScoredCandidate(nearMiss, 0.80f - FrameScorer.TIE_EPSILON * 10f, neutralTerms())
        )
        val winner = requireNotNull(FrameScorer.pickWinner(scored, scene))
        assertEquals("a lower score must not be rescued by being nearer the subject",
            0, winner.candidate.index)
    }

    @Test
    fun tieBreakAppliesInsideTheEpsilon() {
        val scene = deadCentreScene()
        val subject = subjectOf(scene)
        val far = candidate(index = 0, cx = 0.9f, cy = 0.9f)
        val near = candidate(index = 1, cx = subject.cx, cy = subject.cy)
        val scored = listOf(
            ScoredCandidate(far, 0.80f, neutralTerms()),
            ScoredCandidate(near, 0.80f - FrameScorer.TIE_EPSILON * 0.5f, neutralTerms())
        )
        val winner = requireNotNull(FrameScorer.pickWinner(scored, scene))
        assertEquals("a score inside the epsilon is a tie, and the nearer crop wins",
            1, winner.candidate.index)
    }

    @Test
    fun pickWinnerReturnsNullForAnEmptyField() {
        assertNull(FrameScorer.pickWinner(emptyList(), deadCentreScene()))
    }

    private fun candidate(index: Int, cx: Float, cy: Float): Candidate = Candidate(
        crop = NormRect(cx - 0.1f, cy - 0.1f, cx + 0.1f, cy + 0.1f),
        aspect = CropAspect.THREE_FOUR,
        strategy = CropStrategy.MAXIMAL,
        index = index
    )

    private fun neutralTerms(): TermScores = TermScores(
        subjectPlacement = 0f,
        headroom = 0f,
        negativeSpaceBalance = 0f,
        edgeTangency = 0f,
        horizon = 0f,
        clipping = 0f,
        saliencyCoverage = 0f
    )

    // ---- robustness ---------------------------------------------------------------------

    @Test
    fun aZeroFrameAspectFallsBackInsteadOfDividingByZero() {
        val scene = scene(subject = NormRect(0.3f, 0.3f, 0.55f, 0.7f), frameAspect = 0f)
        val frame = bestFrame(scene)
        assertTrue("candidates must still be valid",
            frame.candidates.all { it.crop.isValid() })
    }

    @Test
    fun aSubjectFillingTheWholeFrameStillProducesAFrame() {
        val frame = bestFrame(scene(subject = NormRect(0f, 0f, 1f, 1f)))
        assertTrue("the winner must be a valid crop", frame.winnerCrop.isValid())
        assertTrue("the winner must be inside the frame", frame.winnerCrop.left >= 0f &&
            frame.winnerCrop.top >= 0f &&
            frame.winnerCrop.right <= 1f + NormRect.EDGE_TOLERANCE &&
            frame.winnerCrop.bottom <= 1f + NormRect.EDGE_TOLERANCE)
    }

    @Test
    fun theWinnerKeepsTheSubjectInsideForEveryPortraitScene() {
        val scenes = listOf(deadCentreScene(), onThirdsScene(), edgeScene())
        for ((i, s) in scenes.withIndex()) {
            val frame = bestFrame(s)
            assertTrue(
                "scene $i: the winner ${frame.winnerCrop} cut the subject " +
                    "${s.subjectBounds} out of frame",
                frame.winnerCrop.contains(subjectOf(s))
            )
        }
    }

    @Test
    fun runnerUpAndMarginDescribeTheField() {
        val frame = bestFrame(deadCentreScene())
        val bestOther = frame.candidates.filter { it !== frame.winner }.maxOf { it.score }
        assertClose(bestOther, frame.runnerUpScore, 1e-6f, "runner up score")
        assertClose(frame.winnerScore - bestOther, frame.margin, 1e-6f, "margin")
        assertTrue("the winner must beat the field", frame.margin >= 0f)
        assertTrue(
            "the runner up must not exceed the winner",
            frame.runnerUpScore <= frame.winnerScore
        )
    }

    @Test
    fun maxOfAreaHelperIsSane() {
        // Guards the fixture maths the other tests rely on.
        val frame = bestFrame(onThirdsScene())
        val largest = frame.candidates.maxOf { it.crop.area }
        assertTrue("largest candidate area $largest should be at least a quarter of the frame",
            largest >= 0.25f)
        assertTrue("no candidate can exceed the frame", max(0f, largest) <= 1f)
    }

    /** Non-null frame for a fixture that is expected to produce one. */
    private fun bestFrame(scene: SceneFeatures): ScoredFrame =
        requireNotNull(FrameScorer.best(scene)) { "expected a frame for $scene" }

    /** Subject box for a fixture that is expected to have one. */
    private fun subjectOf(scene: SceneFeatures): NormRect =
        requireNotNull(scene.subjectBounds) { "fixture must declare a subject" }

}
