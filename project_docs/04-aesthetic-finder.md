# How the frame is chosen

`coach/.../find/`. Rules say what is allowed, a trained model says what looks good.

1. `FrameCandidates`: about a hundred boxes of real photo shapes (3:4, 4:5, 1:1, 9:16, or only the
   one the user chose), at least 40% of the picture wide, at most 30% outside the screen.
2. `CropModel` (`crop_ranker.tflite`, 7.1 MB, LiteRT): one rating per box. The picture is rated as
   it is and mirrored, and the two are averaged.
3. `SceneFrameFinder` adds a mild preference for bigger boxes and, when `PersonFinder` sees a person,
   `PersonRules`: keep them whole, air above the head, near a third line.
4. Without a person, a best rating under -0.35 means "Try another spot".

If the model can't run, the rules alone still frame people.

## Measured

200 test photos with crops rated by people (GAICD, 1 to 5), using the app's own code
(`RatedPhotosTest`; the rating of a box is taken from the most similar rated crops):

| choice | average rating |
|---|---|
| best box the app may draw | 3.81 |
| **the app's choice** | **3.38** |
| the biggest box | 3.07 |
| a random box | 2.68 |

Tried and not kept: finer places for the boxes (+0.01 for 2.5 times the work). Kept: rating both ways
round and the size preference (+0.03, on both halves of the photos).

GAICD's terms of use are not known; check them before a store release. How the model was trained:
[14-ml-experiments.md](14-ml-experiments.md).

## Is the scene worth a photo?

The crop model only compares parts of one picture; it gave a plain doorway the same rating as a good
landscape. `SceneModel` (idealo's NIMA, MobileNet trained on AVA, Apache 2.0) rates the whole scene first
and scenes under 4.1 get "Try another spot". Measured on a computer, 2027-01-01: the doorway from the first
real phone 4.03, a flat wall 3.88, photographers' photos (GAICD) median 4.66 with about a quarter under 4.1,
ordinary snapshots (COCO) median 4.34. It is a rough judge, so a person in view or a tap skips it.
