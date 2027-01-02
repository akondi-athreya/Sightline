# How frame_picker.tflite was made (2027-01-01)

The scripts as they were run, on a 4-core computer without a GPU; they expect their data in /tmp/a and
/tmp/t. Nothing from anyone's phone was used for training.

1. `gaicd.py`: reads GAICD, people's ratings of crops (boxes are y1 x1 y2 x2). Teaches *framing*.
2. `judge.py`, `teacher.py`: the teacher for *worth*. OpenAI CLIP ViT-B/32 (MIT) with three readings added
   up: a fit to the 4,070 rated photos of EVA, "a beautiful photograph" against "a boring snapshot", and
   LAION's aesthetic head.
3. `mk.py`: 9,600 upright and wide views cut from EVA and COCO photos, six boxes each, rated by the teacher.
4. `train.py`: one MobileNetV3-large (ImageNet weights from timm), two answers per box. Five rounds, then
   two more over all views at a third of the learning rate, starting from the result.
5. `export.py`: to LiteRT; the scores match to 2e-6.
6. `cache.py`, `grid.py`, `thing2.py`, `e2e.py`: the measurements in project_docs/04.

`handset.json` names 320 COCO photos without people and `labels.py` which of them were sorted by eye as
dull or good, before any score was seen. They were kept out of training. 0-159 chose the cut-off, 160-319
are the test.

Before a store release, check the terms of GAICD and of the photos in EVA (they come from AVA) and COCO.

## Trained further, 2027-01-02

The old teacher told good scenes from dull ones on only 84% of 569 practice photos, so the model could not
do better. Order of work:

1. `collect.py`, `extra.py`: photos per kind of scene from Open Images. Test photos come from its *test*
   part, all training and practice photos from its *validation* part. `lab_T.py` and `lab_D.py`: good or dull, by eye.
2. `teach2.py`, `teach3.py`: the teacher's linear layer is fitted again to the practice photos, 124 COCO ones and
   120 bare patches, starting from the old one: 93% right in cross-validation. On COCO photos kept apart its AUC rose
   from 0.92 to 0.95.
3. `mk_rated.py`: 8,400 pictures (5,100 from Open Images, 3,300 from EVA and COCO), five boxes each, rated by it.
   `lone.py`, `addv.py`: 292 cut-out things on walls and 120 bare walls.
4. `train_again.py`: five rounds from the 0.9.14 weights, then `export.py`.
5. `app.py`, `rules.py`: limits chosen on the practice photos. `prep.py`, `KindsOfScenesTest`, `kinds.py`: the test.

Open Images lists its photos as CC BY 2.0 (labels CC BY 4.0), but Google gives no warranty for each photo.
`test_photos.json` names the author and page of every test photo.

## The outline of the thing in the middle, 2027-01-02

1. `middle_get.py`: 3,600 more photos with outlined things, all from the *validation* part of Open Images.
2. `middle_make.py`, `middle_make_branches.py`, `middle_make_empty.py`: things near the middle of an upright view (as
   photographed, or cut out and put into another view), drawn leafy branches over foliage, and scenes with no one subject.
3. `middle_train.py`: a small head on the frozen features, five rounds; longer made it follow the made-up leaves and miss real ones.
4. `export_middle.py`: one file with both answers. `serve.py` lets the two photo tests ask it (`RATED_MODEL`).

`check_photos.py FOLDER` shows what the app would pick on your own photos, as numbers only.
