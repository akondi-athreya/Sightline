# The aesthetic finder

The code is `coach/src/main/kotlin/app/sightline/coach/score/AestheticFinder.kt` and
`CompositionTerms.kt`. It is a **rule-based, deterministic** algorithm — no machine
learning (see [14-ml-experiments.md](14-ml-experiments.md) for what was tried).

## What it does

1. **Pick an anchor.** The subject's centre (clipped to the picture), else the most salient
   region's centre, else `NothingWorthFraming`. A scene whose highlights plus discounted
   shadows reach 98% is refused — a frame of a blown white wall has no photograph in it.
2. **Project the anchor** into the usable region `[0.04, 0.96]²`.
3. **Generate candidates** from three ladders: four aspects (3:4, 4:5, 1:1, 9:16), about
   ten anchor-fill sizes, nine placements (thirds, phi, centre). All by translation only.
4. **Reject the illegal**: aspect within 1% of a declared ratio, all four edges at least
   `EDGE_MARGIN` = 4% from the picture edge, non-degenerate, anchor inside.
5. **Score** each with the terms below.
6. **Take the best**; below `MIN_WORTH_SCORE = 0.18` return `NothingWorthFraming`.

Every candidate carries a `reason` string naming the rule that scored it highest, e.g.
`"rule of thirds: anchor sits 0.0 from the nearest grid intersection inside the frame"`.

## The nine terms and their weights

| term | weight | measures |
|---|---|---|
| subject placement | 0.26 | distance from the anchor to the nearest thirds / phi intersection |
| edge tangency | 0.20 | a subject edge touching the frame edge scores badly |
| headroom | 0.12 | space above the subject's head |
| negative space | 0.12 | balance of space around the subject |
| horizon | 0.10 | level-ness (excluded from the sum: it is scene-constant) |
| clipping | 0.10 | blown highlights / crushed shadows |
| saliency | 0.10 | is the interesting part inside the frame |
| scene share | 0.16 | frame area against `subject area x 2.5` — rejects both a whole-view shot and a detail |
| subject containment | 0.15 | how much of the subject's **core** (box inset 15%) survives |
| content fill | 0.11 | how much of the crop the subject actually covers |

Weights are renormalised over 0.90 (horizon excluded).

## Constants

- `EDGE_MARGIN = 0.04` (aliased to `CompositionTerms.TANGENCY_MARGIN`) — the 4% border a
  frame may not touch.
- `MIN_WORTH_SCORE = 0.18` — below this the answer is "nothing worth framing".
- `SETTLE_THRESHOLD = 0.015` — the stabilizer holds the published frame until the anchor
  moves 1.5% of the picture.

## The history of this algorithm

| version | what changed | measured |
|---|---|---|
| before 0.9.5 | candidates expanded to *contain* the subject; alignment meant "the subject fills the frame" | the traced target `0.31,0.00–0.66,0.84` could never contain the subject at `0.00,0.38–0.48,1.00` — ARMED unreachable |
| 0.9.6 | frame is a crop of the live view; aligned when centred | still produced bands |
| 0.9.7 | `maxHeight` bug fixed (a span cap of 6% per side) | traced scene: a 3:4 rectangle `0.175,0.063–0.670,0.943` |
| 0.9.7 | new `AestheticFinder` replaced `FrameScorer` as the live path | — |
| 0.9.8 | scene share, subject containment, content fill added | traced frame 39.9% of the picture → **32.9%** |

`FrameScorer` and `CandidateGenerator` still exist and still have their tests; they are no
longer the live path. The controller uses only `FrameScorer.framedScene` (a subject-presence
predicate) from that class.

## Known weaknesses

- It is a checklist, not a learned sense of beauty. That is why the frame was 40% of the
  picture until a term was added to say "that is too much".
- `MIN_WORTH_SCORE = 0.18` has never been calibrated against real sessions.
- The tangency term is inert on a subject that runs to the picture edge.
- The placement term saturates at 1.0 for most candidates, so on flat scenes many tie.
