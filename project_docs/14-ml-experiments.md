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

> **Correction, 2027-01-01.** GAICD stores boxes as `y1 x1 y2 x2`. The notebooks read them as
> `x1 y1 x2 y2`, which fits only 24 of the 1,236 photos (the right order fits all of them). So
> attempts 1-3 trained on wrongly cut photos, and their numbers say nothing about the method.
> Attempts 4 and 5 should be re-measured too if they used the same box reader.

## 2027-01-01: the corrected run

Right box order, whole photo plus boxes in one pass, MobileNetV3-small, 10 epochs, about 6 minutes
on a 4-core CPU. Best epoch chosen on 100 held-out training photos; the numbers are the 200 test photos.

| picker | SRCC | pick in top 5 | mean rating of the pick (1-5) |
|---|---|---|---|
| **new model** | **0.745** | **0.57** | **3.99** |
| always the biggest crop | 0.320 | 0.245 | 3.70 |
| old `aesthetic_ranker.tflite` | 0.362 | 0.17 | 3.28 |
| old `aesthetic_ranker (1).tflite` | 0.026 | 0.075 | 2.81 |

The current rules found a frame in only 106 of the 200 photos (they need a person). Matched to the
nearest rated crop, those frames average 2.97, against 4.06 for the model on the same photos. That
comparison is rough: the rules draw tighter frames than GAICD ever rates.

Export: 7.1 MB tflite, 64 boxes per call, scores match the trained model to 4e-6. Not tested on a phone.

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

## Where it stands

**No model is wired in.** The rules-based finder is what runs. A model would have to beat
the centred-crop baseline before it is allowed to drive the frame.
