# The aesthetic-model attempts

Between 2026-12-24 and 2026-12-26 four attempts were made to replace or re-rank the
rule-based finder with a learned model. All four are recorded here because the numbers
matter more than the hope.

## What was being measured

**SRCC** — Spearman rank correlation between the model's scores and the human mean-opinion
scores of the same crops, averaged per image. **Acc1/5** — the fraction of images where the
model's top crop is in the humans' top 5. Chance Acc1/5 ≈ 0.056 (5 of ~90 crops).

The data: **GAICD** — 1,236 images (1,036 train, 200 test), 111,240 annotated crops, MOS
1–5. 4,387 rows carry a **-2.00 sentinel** (nobody rated that crop) and must be filtered.

## The four attempts

| # | what | result |
|---|---|---|
| 1 | train MobileNetV3-small end to end on GAICD, 6 epochs, all 90 crops/image, simple linear head | **SRCC 0.204**, Acc1/5 0.10 — weak but real |
| 2 | 30 epochs, 30 crops/image subsampled, 2-layer head with dropout, cosine LR | **SRCC ~0** — the model collapsed to a constant output (train loss stuck at ln 2 = 0.693) |
| 3 | frozen backbone features (89,506 x 1024 cached), train a head on them | **SRCC 0.064** — random. The backbone must be fine-tuned. |
| 4 | off-the-shelf **NIMA** (litert-community/NIMA-LiteRT, 6.4 MB, Apache-2.0) | **SRCC 0.021** — chance. It judges a whole photo, not which crop is better. |
| 5 | off-the-shelf **FocalNet** (appwrite/focalnet, 20 MB ONNX, trained on GAICD) | **SRCC 0.27** ranking; but its own top crop scored **IoU 0.32 vs 0.40 for a plain centred crop** — worse than centring. |

Published GAIC models reach SRCC ~0.7 on this dataset.

## What was learned

- Whole-image aesthetic models (NIMA, AVA) do **not** transfer to crop ranking — different
  question, different data.
- The backbone must be fine-tuned; frozen features carry nothing for composition.
- The training harness cost more than the model: the Colab notebook had a cell that called
  `evaluate()` before it was defined, `ai-edge-torch` was deprecated and renamed
  `litert-torch`, `num_features` reported 576 while the pooled output was 1024, and the
  GAICD layout was not the JSON one assumed. Each of those cost the owner a GPU run.

## The artefacts

- `tools/aesthetic/eval_crops.py` — the cheap check harness (generates the same legal
  candidates the app does, scores them with an off-the-shelf model).
- `tools/aesthetic/colab_aesthetic_ranker.ipynb` — the training notebook (30 epochs,
  subsampling, litert-torch export).
- `tools/aesthetic/mac_aesthetic_ranker.ipynb` — frozen-feature variant for a laptop.
- `tools/aesthetic/README.md` — the plan and the order of work.

## The attempt that worked (2027-01-01)

Both notebooks had read the data set's boxes as x1 y1 x2 y2; it stores y1 x1 y2 x2, so every crop had
been cut in the wrong place. With that fixed, and each box compared with the whole photo, a short
training reached SRCC 0.745 on the 200 test photos; its first choice averages 3.99 of 5 against 3.70
for the biggest rated crop.

## One model for framing and worth (2027-01-01)

Ranking crops inside one photo says nothing about whether the scene deserves a photo. The new model
answers both, see [04-aesthetic-finder.md](04-aesthetic-finder.md) for the numbers.

## Where it stands

`frame_picker.tflite` ships in the app; it replaced `crop_ranker.tflite` and `scene_rater.tflite`.
