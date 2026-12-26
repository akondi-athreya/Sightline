# Aesthetic frame model — the plan and the tools

Two steps, in this order. Step 1 is free and answers whether step 2 is worth your time.

## Step 1 — the cheap check (no training)

Score our own candidate crops with an off-the-shelf aesthetic model and compare its
ranking with the rule-based finder's. If the off-the-shelf model does not beat the
rules on the same crops, training on GAICD is not worth the Colab hours.

```
python3 tools/aesthetic/eval_crops.py --images <folder> [--limit 20]
```

It prints, per image: the crop our finder would choose, the crop the model would
choose, and whether they agree. It also prints the Spearman correlation between the
two rankings over all candidates.

## Step 2 — the training run

`mac_aesthetic_ranker.ipynb` is the one to run on a laptop: the backbone is frozen and its
features are computed once, so the slow part happens a single time and the head trains in
seconds. It uses the `mps` backend on Apple Silicon and the CPU anywhere else.
`colab_aesthetic_ranker.ipynb` trains the backbone end to end and needs a GPU.

Both download GAICD themselves: 1,236 images, 111,240 annotated crops, mean opinion
scores 1-5, with 4,387 rows carrying a -2.00 sentinel that must be filtered out.

Order of work:
1. Open colab.research.google.com, New notebook, Runtime -> T4 GPU.
2. Paste the notebook, press Run.
3. Download `aesthetic_ranker.tflite` and send it back.

## Why a ranker and not a beauty score

The app does not ask "how good is this photo". It asks "which of these 300 crops of
THIS photo is the best one". That is a ranking problem inside a single image, which is
what GAICD's mean-opinion scores are built for, and why the metrics are Spearman
correlation and top-N accuracy rather than IoU.

## What the model is NOT allowed to do

It re-ranks only. The legality rules stay in `AestheticFinder`: a real photographic
aspect, the 4% edge margin, the anchor inside the frame, and the subject anchor itself.
A model that prefers a sunset over the person you are photographing cannot override
those, because the candidate set it chooses from is already legal and already anchored.
