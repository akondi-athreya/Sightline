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
