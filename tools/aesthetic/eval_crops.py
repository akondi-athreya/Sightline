#!/usr/bin/env python3
"""Score our candidate crops with an off-the-shelf aesthetic model.

WHY this exists: before spending Colab hours training on GAICD, find out whether a
model trained on human ratings even agrees with the problem we have. If a general
aesthetic scorer cannot separate a good crop from a bad one on our own candidates,
a trained one is not obviously going to either.

The candidate set is generated with the SAME rules the app uses, so the comparison is
like for like: real photographic aspects (3:4, 4:5, 1:1, 9:16), a 4% edge margin, and
the crop always containing the subject's centre when a subject box is supplied.

Usage:
    python3 tools/aesthetic/eval_crops.py --images path/to/folder [--limit 20]
    python3 tools/aesthetic/eval_crops.py --images path/to/folder --subject 0.30,0.20,0.70,0.90

It prints per image the crop the rules would pick and the crop the model would pick,
then the Spearman correlation between the two rankings over every candidate.
"""

from __future__ import annotations

import argparse
import math
import os
import sys

ASPECTS = {"3:4": 0.75, "4:5": 0.8, "1:1": 1.0, "9:16": 0.5625}
EDGE_MARGIN = 0.04


def candidate_crops(subject_centre=None):
    """Every legal crop: four aspects, a size ladder, nine placements.

    Mirrors AestheticFinder: translation only, never larger than the margin band
    allows, never touching two opposite edges.
    """
    crops = []
    lo, hi = EDGE_MARGIN, 1.0 - EDGE_MARGIN
    for name, aspect in ASPECTS.items():
        # size ladder as a fraction of the usable band
        for frac in (1.0, 0.85, 0.7, 0.55, 0.42, 0.32, 0.24):
            max_w = hi - lo
            max_h = hi - lo
            w = max_w * frac
            h = w / aspect
            if h > max_h:
                h = max_h
                w = h * aspect
            if w < 0.1 or h < 0.1:
                continue
            # nine placements: thirds, phi, centre
            xs = (lo, lo + (max_w - w) * 0.382, lo + (max_w - w) * 0.5,
                  lo + (max_w - w) * 0.618, hi - w)
            ys = (lo, lo + (max_h - h) * 0.382, lo + (max_h - h) * 0.5,
                  lo + (max_h - h) * 0.618, hi - h)
            for x in xs:
                for y in ys:
                    rect = (x, y, x + w, y + h)
                    if subject_centre is not None:
                        cx, cy = subject_centre
                        if not (rect[0] <= cx <= rect[2] and rect[1] <= cy <= rect[3]):
                            continue
                    if rect not in crops:
                        crops.append(rect)
    return crops


def rule_score(rect, subject_centre=None):
    """A cheap stand-in for the Kotlin finder's score, so the two rankings can be compared.

    Not a port: it uses only the two terms that matter most for agreement — how close
    the anchor is to a thirds intersection, and how much of the picture the crop takes.
    """
    x, y, r, b = rect
    w, h = r - x, b - y
    area_term = 1.0 - abs((w * h) - 0.33) / 0.33
    if subject_centre is None:
        return max(0.0, area_term)
    cx, cy = subject_centre
    # distance to the nearest thirds intersection, in frame-normalised units
    best = min(
        math.hypot(cx - (x + w * fx), cy - (y + h * fy))
        for fx in (1 / 3, 2 / 3)
        for fy in (1 / 3, 2 / 3)
    )
    place_term = max(0.0, 1.0 - best / 0.35)
    return 0.5 * place_term + 0.5 * max(0.0, area_term)


def load_model(metric_name="musiq"):
    """An off-the-shelf aesthetic scorer.

    pyiqa bundles NIMA-style and CLIP-IQA models and fetches its own weights. If it is
    not installed the script says so and stops rather than inventing a score.
    """
    try:
        import pyiqa  # noqa: F401
        import torch
    except ImportError:
        print("pyiqa is not installed. Run: pip install pyiqa torch torchvision", file=sys.stderr)
        raise SystemExit(2)
    device = "cuda" if torch.cuda.is_available() else "cpu"
    # musiq is a technical-QUALITY metric, not an aesthetic one. It is the default here
    # because it is the only one that loads in a 1.6 GB sandbox; on Colab use
    # --metric nima (trained on AVA human aesthetic ratings), which is the one that
    # actually answers the question.
    metric = pyiqa.create_metric(metric_name, device=device)
    return metric, device


def score_crops(model, device, image_path, crops):
    import torch
    from PIL import Image

    image = Image.open(image_path).convert("RGB")
    width, height = image.size
    values = []
    for x, y, r, b in crops:
        box = (int(x * width), int(y * height), int(r * width), int(b * height))
        if box[2] - box[0] < 8 or box[3] - box[1] < 8:
            values.append(float("nan"))
            continue
        tile = image.crop(box).resize((224, 224))
        tensor = torch.tensor(list(tile.getdata()), dtype=torch.float32)
        tensor = tensor.reshape(224, 224, 3).permute(2, 0, 1).unsqueeze(0) / 255.0
        tensor = tensor.to(device)
        with torch.no_grad():
            values.append(float(model(tensor).item()))
    return values


def spearman(a, b):
    pairs = [(x, y) for x, y in zip(a, b) if not math.isnan(x) and not math.isnan(y)]
    if len(pairs) < 3:
        return float("nan")
    n = len(pairs)

    def ranks(values):
        order = sorted(range(n), key=lambda i: values[i])
        result = [0.0] * n
        for position, index in enumerate(order):
            result[index] = position + 1.0
        return result

    ra = ranks([p[0] for p in pairs])
    rb = ranks([p[1] for p in pairs])
    mean_a = sum(ra) / n
    mean_b = sum(rb) / n
    cov = sum((ra[i] - mean_a) * (rb[i] - mean_b) for i in range(n))
    dev = math.sqrt(sum((ra[i] - mean_a) ** 2 for i in range(n)) *
                    sum((rb[i] - mean_b) ** 2 for i in range(n)))
    return cov / dev if dev else float("nan")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--images", required=True, help="folder of test photographs")
    parser.add_argument("--limit", type=int, default=20)
    parser.add_argument("--subject", default="",
                        help="subject box left,top,right,bottom in 0..1; omit for none")
    parser.add_argument("--top-n", type=int, default=12,
                        help="the model only re-ranks this many: that is how it would run on a phone")
    parser.add_argument("--metric", default="musiq",
                        help="pyiqa metric; use 'nima' for human aesthetic ratings (needs ~4 GB RAM)")
    args = parser.parse_args()

    centre = None
    if args.subject:
        l, t, r, b = (float(v) for v in args.subject.split(","))
        centre = ((l + r) / 2.0, (t + b) / 2.0)

    names = sorted(f for f in os.listdir(args.images)
                   if f.lower().endswith((".jpg", ".jpeg", ".png", ".webp")))[: args.limit]
    if not names:
        print("no images found in", args.images)
        return 1

    crops = candidate_crops(centre)
    model, device = load_model(args.metric)
    agreements = 0
    correlations = []
    for name in names:
        path = os.path.join(args.images, name)
        rules = [rule_score(c, centre) for c in crops]
        shortlist = sorted(range(len(crops)), key=lambda i: rules[i], reverse=True)[: args.top_n]
        shortlist_scores = score_crops(model, device, path, [crops[i] for i in shortlist])
        scores = [float("nan")] * len(crops)
        for position, index in enumerate(shortlist):
            scores[index] = shortlist_scores[position]
        model_best = max(range(len(crops)), key=lambda i: (scores[i] if not math.isnan(scores[i]) else -9))
        rule_best = max(range(len(crops)), key=lambda i: rules[i])
        agreements += int(model_best == rule_best)
        correlations.append(spearman(rules, scores))
        print(f"{name}: rules pick {tuple(round(v, 3) for v in crops[rule_best])}  "
              f"model picks {tuple(round(v, 3) for v in crops[model_best])}")

    valid = [c for c in correlations if not math.isnan(c)]
    print(f"\nagreement on the top crop: {agreements}/{len(names)}")
    if valid:
        print(f"mean Spearman between the two rankings: {sum(valid) / len(valid):.3f}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
