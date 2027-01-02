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
   Without people, a box also loses points the further it is from the middle of the screen, where the phone points.
5. If the worth of the winner is under 0.5 (0.2 around a clear subject like a bottle or a cat, 0 with a
   person), the best box tight around such a subject gets a second chance. If there is none, the answer is
   "Try another spot". Someone who taps twice gets the best box anyway.

If the model can't run, the rules alone still frame people.

## Closer around what the phone points at (2027-01-02, after the walk)

On the clip the box still took 53% of the picture, nearly the biggest allowed, because the framing ratings like big
boxes and nothing said where the branch ends. Changing the size weight only traded size against cut leaves.

- **The outline.** `frame_picker.tflite` has a second answer: 32 x 32 chances that a spot belongs to the thing in the
  middle. It is a small head on the features the model already computes, so the ratings are exactly as before; the
  file grew by 1 MB and a look takes about 10% longer (computer, not yet timed on a phone). Trained on cut-out things and made-up
  leafy branches over foliage, plus 1,800 views of scenes without one subject (answer: nothing). Without those it
  also "found" things in 23 of 36 views; with them in 5.
- **The fit** (`SubjectFit`). First everything is decided as before, including whether a box appears at all. Then, without a person
  and with a clear outline near the middle, the box becomes the smallest allowed one that holds the outline with
  some air, as near to the chosen box as possible. A box the user just dismissed is not offered again.

Through the app's code, on pictures not used for training (the clip was used for tuning):

| | before the fit | now |
|---|---|---|
| box size, natural birds, insects, flowers (65) | 0.51 | 0.43 |
| box size, things put into outdoor views (80) | 0.49 | 0.41 |
| the thing more than 90% inside, natural / put in | 89% / 98% | 83% / 94% |
| the thing more than 80% inside, natural / put in | 97% / 98% | 92% / 99% |
| box size on the clip (13 looks) | 0.53 | 0.44 |
| good scenes with a box, dull refused, bare walls quiet | 93%, 83%, 28 of 28 | the same |
| people's rating of the chosen box (200, GAICD) | 3.39 | 3.32 |

The last line is the price. Few crops people rated in GAICD are as small as these boxes, so a tight box gets the
mark of the nearest bigger one; part of the drop may be that, part is real. `CLEAR` in `SubjectFit` is the knob: higher fits less often.

To check the picks on photos that must stay on a computer: `tools/aesthetic/picker/check_photos.py FOLDER` prints
numbers only. On 50 test photos it made the app's decision every time and the same box 48 times.

## First walk outdoors with 0.9.17, and what changed after it (2027-01-02)

62 looks gave 2 boxes, and boxes asked for by double tap mostly sat in the open sky next to the plant the
phone pointed at. A recorded clip played back on a computer shows two causes:

- **Place.** The detector knows birds and bottles, not branches, so nothing said what the subject was, and the
  model likes open background. Now the middle of the screen counts (`AIM_WEIGHT`). Two saliency models
  (u2netp, ISNet) did not see the branch either; a colour-based guess did no better than the plain middle.
- **Limit.** Live pictures rate lower than finished photos. The same 36 photos pass 0.7 in 100% as they are, 94% cut to
  the phone's shape, 89% also paler, 78% also softer. The limit went from 0.7 to 0.5. On the walk, corridors and
  rooms stayed under 0.23.

| through the app's own code | 0.9.17 | now |
|---|---|---|
| looks in the clip that bring a box by itself (13) | 0 | 11 |
| looks in the clip with most of the branch in the best box (13) | 7 | 10 |
| made-up: a thing in the middle of a busy outdoor view, whole in the box (80) | 92% | 98% |
| birds, insects, flowers near the middle, whole in the box (65 photos) | 85% | 89% |
| box on good internet photos (446) | 89% | 93% |
| quiet on dull internet photos (171) | 87% | 83% |
| quiet on bare walls (28) | 100% | 100% |
| people's rating of the chosen box (200, GAICD) | 3.42 | 3.39 |

The weight and the limit were chosen on practice photos and this clip, so the clip's numbers are not a fresh test.
The box around the branch is still big, most of the screen. Scripts: `aim.py`, `paste.py`, `aimr.py`, `live.py`.

## Measured on internet photos, 2027-01-02

694 photos from the test part of Open Images (`test_photos.json`) and 50 made-up views of one cut-out thing
in front of a plain wall, through the app's own Kotlin code (`KindsOfScenesTest`). None was used for training
or for choosing a limit. Upright 3:4 pictures are judged with the part a tall phone screen shows.

| box shown on good scenes | 0.9.16 | 0.9.17 |
|---|---|---|
| people (28) | 89% | 100% |
| pets (38) | 63% | 100% |
| things: cups, guitars, shoes (29) | 69% | 97% |
| night lights (28) | 54% | 96% |
| small things in a wider view (40) | 80% | 95% |
| flowers (22) | 82% | 95% |
| views (33) | 91% | 94% |
| temples (34) | 76% | 94% |
| food (30) | 70% | 93% |
| buildings (17) | 71% | 100% |
| vehicles (28) | 71% | 86% |
| one thing on a plain wall, made up (50) | 66% | 84% |
| streets (30) | 70% | 83% |
| rooms, chairs and shelves, walls and floors, clutter (39) | 31% | 41% |
| **all good scenes (446)** | **69%** | **89%** |
| **quiet on dull scenes (171)** | **93%** | **87%** |
| quiet on bare walls and plain patches (28) | 100% | 100% |
| quiet on boxes, cables and other clutter (27) | 100% | 78% |
| a person seen among empty chairs and shelves (40) | 0 | 0 |

Around a lone thing on a wall the box is tighter: a median 32% of the picture, was 43%. People's rating of
the chosen box did not move: 3.42 on the 200 GAICD photos. So it now speaks up in the right places more
often; the frames themselves are about as good as before.

Good and dull were sorted by eye by Claude before any score was seen (`lab_T.py`); unclear ones are left out.
The colour and light of internet photos are better than a live camera view, so expect less on a phone.

## Measured on a computer, 2027-01-01 (the model in 0.9.14 to 0.9.16)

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

**Still weak then.** A single object on a plain wall gets a box by itself in about half of made-up pictures
(17 of 30 when it is half the picture's height, 13 of 30 when a third). Snapshots with a bottle
pass in 28%, with a laptop in 20%; most of those are cluttered, but real subjects are among them. Two
taps always bring a box.

**Why the old one drew boxes everywhere.** The selfie segmenter "saw" somebody in more than half of all
pictures without people. That skipped the check for dull scenes and pulled the box towards nobody. The
old check (NIMA) was also weak.

Tried and not kept: a stronger pull towards worth, no bonus for size (both within noise).

How the model was trained: [tools/aesthetic/picker](../tools/aesthetic/picker/README.md).

## Several frames in one photo

`SeveralFrames` rates about 450 boxes within the whole photo, then looks at the best dozen as photos of their
own. A frame has to reach `GOOD` = 0.8, which is stricter than the yellow box: most parts of a photo are not
photos themselves. Measured on a computer with the picker's 105 good and 82 dull COCO photos:

| model, limit | good photos with a frame | frames per good photo | dull photos with a frame |
| --- | --- | --- | --- |
| before, 0 | 59% | 0.88 | 10% |
| now, 0.8 | 74% | 1.55 | 30% |
| now, 1.0 | 68% | 1.22 | 16% |
| now, 1.2 | 65% | 0.95 | 7% |

The same for 278 photos of things at home (186 good, 92 dull: rooms, chairs, clutter, food, pets, flowers and
small things from the picker's own test photos), because 1.2 found nothing in the owner's first three photos:

| limit | good photos with a frame | frames per good photo | dull photos with a frame |
| --- | --- | --- | --- |
| 0.6 | 68% | 1.69 | 19% |
| 0.8 | 64% | 1.44 | 15% |
| 1.0 | 55% | 1.15 | 8% |
| 1.2 (0.9.17) | 47% | 0.88 | 6% |

And 160 outdoor photos from Open Images (not sorted into good and dull):

| limit | photos with a frame | frames per photo |
| --- | --- | --- |
| 0.6 | 69% | 1.48 |
| 0.8 | 65% | 1.26 |
| 1.0 | 55% | 0.96 |
| 1.2 (0.9.17) | 48% | 0.76 |

0.8 is where looser stops helping. On the owner's walk, holding found frames once in seven times; two of the
misses (a house with a creeper, a street) had 0.83 at best. A dull photo gets a frame more often than at 1.0,
which costs little here: the user asked for frames, picks them by hand, and the whole photo is always kept.
A phone gives the same values as the computer (2.24 against 2.29 for the best frame of the same photo).

Measure again whenever the model changes: the scale of worth moves with it.
