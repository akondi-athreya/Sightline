# How the frame is chosen

`coach/.../find/`. Rules say what is allowed, a trained model says what looks good and whether it is
worth a photo at all.

1. `FrameCandidates`: about 400 boxes of real photo shapes (3:4, 4:5, 1:1, 9:16, or only the one the user
   chose), at least 40% of the picture wide, at most 30% outside the screen. When the user asks again,
   boxes like the ones already shown are left out (`FindRequest.avoid`).
2. `CropModel` (`frame_picker.tflite`, 17.9 MB, LiteRT) looks at the picture once and gives each box two
   numbers: *framing*, compared with other boxes of this picture, and *worth*, comparable between
   pictures. The picture is rated as it is and mirrored, and the two are averaged.
3. `PersonFinder` (`person_detector.tflite`, 4.6 MB, Google's EfficientDet-Lite0) finds people and the
   main other thing.
4. `SceneFrameFinder` adds it up: framing, half of worth, a small bonus for size, and `PersonRules` (whole,
   air above the head, near a third line) or, without people, a bonus for showing the main thing whole.
5. If the worth of the winner is under -0.1 (-0.7 around a clear subject like a bottle or a cat, -1 with a
   person), the answer is "Try another spot". Someone
   who taps twice gets the best box anyway.

If the model can't run, the rules alone still frame people.

## Measured on a computer, 2027-01-01

| | 0.9.13 and before | now |
|---|---|---|
| says no to dull pictures (45 by eye, COCO) | 36% | 84% |
| says no to an ordinary lounge (45 frames of one room) | 40% | 100% |
| says no to plain patches of wall, sky and sofa (48 real, 48 made up) | not measured | 47 and 48 |
| says yes to good pictures (59 by eye, COCO) | 93% | 83% |
| sees a person where there is none (150 pictures) | 59% | 1% |
| sees a person who fills 2-10% of the picture (100) | 90% | 96% |
| people's rating of the chosen box, 1 to 5 (200 photos, GAICD) | 3.38 | 3.42 |
| agreement with people on which crop is better (SRCC) | 0.75 | 0.79 |

For scale: the best box the app may draw averages 3.81, the biggest 3.07, a random one 2.68. 22 made-up
pictures of a bare wall with one small thing at the bottom: all turned down.

"Dull" and "good" were sorted by eye by Claude, not by photographers. None of this was measured on a
phone; speed there is unknown.

**Still weak.** A single object on a plain wall gets a box by itself in about half of made-up pictures
(17 of 30 when it is half the picture's height, 13 of 30 when a third). Snapshots with a bottle
pass in 28%, with a laptop in 20%; most of those are cluttered, but real subjects are among them. Two
taps always bring a box.

**Why the old one drew boxes everywhere.** The selfie segmenter "saw" somebody in more than half of all
pictures without people. That skipped the check for dull scenes and pulled the box towards nobody. The
old check (NIMA) was also weak.

Tried and not kept: a stronger pull towards worth, no bonus for size (both within noise).

How the model was trained: [tools/aesthetic/picker](../tools/aesthetic/picker/README.md).
