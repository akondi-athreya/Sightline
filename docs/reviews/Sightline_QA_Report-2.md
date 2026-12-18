# Sightline — Independent QA Report
### Shot library · Target tracker · Frame mapper

**Reviewer:** independent QA (did not write any of this code)
**Date:** 2026-12-18
**Method:** all three modules compiled and executed on a plain JVM (Temurin 17.0.13, kotlinc 2.0.21). Every claim below is backed by a program that was run; the harnesses and their output are in `/scratch/work/qa/` and `/scratch/work/fm/`.

---

## 0. Scope, and two things that were not delivered

1. **The shipped tests were not in the hand-off.** Only the nine main sources arrived. The brief cites 39 / 19 / 22 shipped tests (80 total); **0 test files were delivered, so 0 were run.** Every number below comes from a suite I wrote. I have flagged this as an open question rather than guessing at what the shipped tests cover.
2. **`PreviewScaleType.kt` was named as under test but was not delivered.** `FrameMapper.kt` references only `FILL_CENTER` and `FIT_CENTER`, so I compiled against a two-constant stub. Anything else in the real enum is untested.

Because there were no shipped tests to mutate, I ran the mutation study against **my** suites instead (§4). It shows which of my checks bite, and — more usefully — which of them a *reasonable* test suite would not catch.

---

## 1. VERDICT: THE SHOT LIBRARY — **FAIL**

Suite: 85 checks, **78 passed / 7 failed**.

The core design is sound and it does what its KDoc claims for the failures it anticipated. But it has a path-traversal hole in `deleteShot`, and the "never load empty then save over the user's library" guarantee **does** break on two realistic inputs.

### L-1 — HIGH — `deleteShot` can delete a file outside `originalsDir`
`ShotStore.kt:323-329` (`isInside`), reached from `ShotStore.kt:270-273` (`deleteOwnedFile`).

`isInside` is a **string prefix test**. It never resolves `..`:

```kotlin
return path.length > parent.length &&
    path.startsWith(parent) &&
    path[parent.length] == '/'
```

A row whose `originalPath` is `<originalsDir>/../index/other.jpg` satisfies every clause. The `FileGateway` then resolves `..` the way a real filesystem does and deletes the target.

**Reproduce** (done, with a gateway that normalises paths):
```
originalsDir = /data/lib/originals
row.originalPath = /data/lib/originals/../index/other.jpg
deleteShot(id)  ->  /data/lib/index/other.jpg is GONE
```
The same hole is reachable through `thumbnailPath` — I reproduced it separately.

**Correct:** canonicalise before comparing (`java.io.File.canonicalPath` / `Path.normalize`) and require the canonical result to be a strict descendant, or reject any path containing `..` outright. The KDoc promises "the store additionally refuses any path that is not inside `originalsDir`" — that promise is currently false for any row that is corrupted or hand-edited, which is exactly the threat the guard was written for.

### L-2 — MEDIUM — the guard passes the directory itself
`ShotStore.kt:323-329`. For `path == originalsDir + "/"`, `path.length > parent.length` is true and `path[parent.length] == '/'` is true, so `isInside` returns **true** and `gateway.delete()` is handed the directory. `File.delete()` on an empty directory succeeds.

**Correct:** require at least one non-empty segment after the separator, and reject a path that is the directory.

### L-3 — HIGH (data loss) — a corrupt index can escape `load()` and then be overwritten
`ShotStore.kt:149-153` catches `ShotFormatException` **only**. `JsonText`'s parser is recursive (`ShotStoreCodec.kt`, `readValue` → `readArray` → `readValue`), so a deeply nested corrupt document raises `StackOverflowError` — an `Error`, not an `Exception`. It propagates straight out of `load()`.

Crucially, the store is then left with `loaded` = the *previous* index and `blockedReason == null`. It is fully writable.

**Reproduce** (done):
```
store loads normally, holds 2 shots
index file replaced with: {"version":1,"entries":[[[[ ... 200000 '[' ...
load()  ->  throws StackOverflowError, isBlocked() == false
addShot(3rd) -> SUCCEEDS, file now: {"version":1,"entries":[{"id":"d3",...
```
No quarantine copy was written. The user's bytes are gone. This is precisely the failure mode the class KDoc says the design prevents ("the store never presents itself as an empty library... an empty library plus one save is precisely how a corrupt index becomes a deleted index"). The empty library is avoided; the *stale* library plus one save is not.

**Correct:** wrap `decode` in `catch (Throwable)`, quarantine and block on anything that is not a clean decode; or bound parser nesting depth and raise `ShotFormatException`.

### L-4 — HIGH (data loss) — same escape via an I/O error on read
`ShotStore.kt:140`: `val raw = gateway.read(indexPath)` is outside any `try`.

An `IOException` (EIO, storage unmounted mid-session, a race with a cleaner) escapes `load()`. The store keeps the stale in-memory index, `blockedReason` stays null, and the next `addShot` rewrites the file from that stale snapshot — silently discarding everything the file held that memory did not.

**Reproduce** (done): load 2 shots → make `read` throw → `load()` throws `IOException` → `isBlocked() == false` → `addShot` succeeds over the on-disk file.

**Correct:** treat "the index exists but I could not read it" as `Corrupt`, exactly like a parse failure.

### L-5 — MEDIUM — quarantine copies overwrite each other
`ShotStore.kt:289`: `val destination = indexPath + CORRUPT_SUFFIX + clock()`.

Two failed loads within the same millisecond write to the same path; the second destroys the first record of the user's edits. Reproduced with a frozen clock: after two distinct corruptions the quarantine set still contains **one** file, holding only the second payload.

**Correct:** add a monotonic counter or a random suffix, and never overwrite an existing quarantine file.

### L-6 — LOW — over-cap documents are truncated silently on load+save
`ShotIndex.kt:39`. A 3000-row index loads as 2000 rows, and `save()` then writes 2000. 1000 index rows disappear (their files are orphaned, not deleted). The cap is documented as intentional, but there is no signal to the caller that data was dropped. Verified: 3000-row document → `size == 2000`.

### L-7 — LOW — duplicate ids are not rejected on add
`ShotIndex.kt:53`. `add` does not check for an existing id. `find` returns the first, `remove` deletes **both** rows but `deleteShot` only deletes the payload of the first. Verified: two `addShot("dup")` calls → 2 rows; `remove("dup")` drops 2.

### What the library gets right (verified, not assumed)

| Claim | Result |
|---|---|
| Crash between `.tmp` write and rename leaves the old index intact | **Yes** — live bytes byte-identical, stray `.tmp` left, cleaned on next `load()` |
| In-memory state does not advance when the rename fails | **Yes** — for rename returning `false`, throwing, and for a failed `.tmp` write; `addShot` throws and the store stays consistent |
| Truncated JSON → `Corrupt`, not an empty index | **Yes** — all 122 truncated prefixes of a 3-entry document failed to decode; none produced a partial index |
| `addShot` after `Corrupt` throws instead of overwriting | **Yes** — `CorruptIndexException` from `addShot`, `save`, `deleteShot`, `index()` |
| Quarantine leaves the original untouched | **Yes** |
| Gallery `content://` URI never deleted | **Yes** — never reaches `delete()` |
| Cap drops the **oldest**, keeps the newest | **Yes** — 2001 inserts → `e1` gone, `e2001` kept; a late-arriving *old* capture is the one dropped |
| Round-trip 200 fully-populated entries | **Yes** — decode re-encodes byte-identical; 14 adversarial strings (quotes, backslashes, newlines, NUL, form feed, emoji) survive on every field |
| Version gate | **Yes, all 14 cases** — `{"version":2}`, `"2"`, `1.5`, `1.0`, `null`, `0`, `-1`, `true`, `2147483648`, `1e3` all throw; only an absent version defaults to 1 |

---

## 2. VERDICT: THE TARGET TRACKER — **FAIL**

Suite: 38 checks, **31 passed / 7 failed**; root-cause addendum 12 checks, **5 passed / 7 failed**.

The coasting, smoothing and degenerate-input behaviour are all correct and in some places exact. **Association is broken**: the tracker changes subject on an ordinary crossing, and its identity token resets every few frames under ordinary motion.

### T-1 — HIGH — identity swap between crossing subjects
`TargetTracker.kt:107-132` (`associate`), `:123` (`config.alpha * BAND_ALPHA_SCALE`).

Two subjects, each a 0.10 × 0.30 box, vertically identical, 0.10 apart, crossing over 10 frames at **2 % of frame width per frame** (0.6 frame-widths/second — a normal pan). Each frame the pipeline feeds the detection that best overlaps the tracker's own output (standard argmax-IoU association). Frame by frame:

```
 t | A.cx  B.cx  | fed | out.cx | age | src
 0 | 0.350 0.450 | A   | 0.350  | 0   | DETECTED
 1 | 0.370 0.430 | A   | 0.359  | 1   | DETECTED
 2 | 0.390 0.410 | A   | 0.373  | 2   | DETECTED
 3 | 0.410 0.390 | B   | 0.381  | 3   | DETECTED   <-- switched subject
 4 | 0.430 0.370 | B   | 0.376  | 4   | DETECTED
 5 | 0.450 0.350 | B   | 0.364  | 5   | DETECTED
 6 | 0.470 0.330 | B   | 0.357  | 6   | PREDICTED
 7 | 0.490 0.310 | B   | 0.346  | 7   | PREDICTED
 8 | 0.510 0.290 | B   | 0.333  | 8   | PREDICTED
 9 | 0.530 0.270 | B   | 0.319  | 9   | PREDICTED
10 | 0.550 0.250 | B   | 0.250  | 0   | DETECTED   <-- identity reset
```

At frame 3 the box is nearer the *other* subject than the one it started on, and from there it follows B leftward while A continues right. At frame 10 the identity token (`ageFrames`) returns to 0 — the tracker's own identity signal says the subject was replaced.

**Why:** the EMA lag at 2 %/frame is `v(1-α)/α = 0.0244`, which is **half the 0.05 half-width of the box** and about half the 0.10 separation. Once the boxes close, a lagging estimate is a coin flip. The hysteresis band was supposed to prevent this; it makes it worse (T-2).

**Correct:** associate against the last *raw measurement*, not the smoothed estimate, so smoothing error never enters the association decision; and/or gate association on centre distance in addition to IoU, as `reacquire` already does.

### T-2 — HIGH — the hysteresis band is a positive-feedback trap, not a stabiliser
`TargetTracker.kt:118-128`, constant at `:235` (`BAND_ALPHA_SCALE = 0.5f`).

Inside the band the blend weight drops to `α·0.5 = 0.225`. A smaller weight means a **larger** steady-state lag (`v(1-α)/α`), which means a **lower** IoU, which keeps the estimate **in the band**. The loop only ends when IoU falls below `lowIou` and the tracker restarts.

Measured lag against prediction:

| v (frame widths/frame) | measured lag | EMA predicts `v(1-α)/α` |
|---|---|---|
| 0.010 | 0.0122 | 0.0122 |
| 0.020 | 0.0378 | 0.0244 ← band entered, lag exceeds prediction |
| 0.030 | 0 (restarting) | 0.0367 |

Consequence, single subject, no second subject, constant velocity, 40 frames:

| v | frames to first identity reset |
|---|---|
| 0.005 | never |
| 0.010 | never |
| 0.015 | never |
| **0.020** | **7** |
| 0.025 | 4 |
| 0.030 | 4 |
| 0.040 | 2 |
| 0.050 | 2 |

At 3 %/frame the track restarts **7 times in 30 frames**; `ageFrames` never exceeds 3. Each restart sets `rect = measured` with no smoothing, so the box visibly snaps — the flicker this class exists to remove.

This directly contradicts `TrackerConfig.kt:12-16`: *"0.5 … tolerates roughly half a box of motion between frames — i.e. it survives a fast pan without restarting."* Measured: it restarts every 4 frames at less than a third of that motion.

**Correct:** the band must *reduce trust* without *reducing responsiveness* — e.g. keep `α` and widen the acceptance window, or apply a smaller alpha only for one frame before recovering, or (simplest) re-derive the band weight so the lag stays below the IoU the band requires.

### T-3 — LOW — `iou` can return NaN, contradicting its own contract
`TrackedTarget.kt:71-80`. `area` is `width * height` in `Float`; at coordinates around 1e19 the area overflows to `Infinity`, so `union = Inf + Inf − Inf = NaN`, and `coerceIn(0,1)` passes NaN through.

`TrackedTarget.kt:66-69` states: *"Returns 0 when either rect is invalid rather than NaN… a NaN leaking into a threshold comparison silently evaluates every `>=` as false, which would restart the tracker on every frame."* Measured: `a.iou(b) = NaN`, and feeding the two rects to a tracker produces `source=DETECTED age=0` — a silent restart, exactly the documented hazard. Requires absurd coordinates, so low severity, but the guarantee as written is false.

### T-4 — INFO — rects outside the unit square are accepted
`TrackedTarget.kt:59-61` (`isValid` checks well-formedness, not containment — deliberate and documented). Consequence: the tracker will happily emit `TrackRect(-0.5,-0.5,1.5,1.5)` or `(-1e30,…,1e30)`. Whoever draws the box must clamp. Not a defect against the stated design, but the contract is worth making explicit at the guidance boundary.

### What the tracker gets right (verified)

| Claim | Result |
|---|---|
| Coast bound is exactly `maxCoastFrames + 1` | **Yes** — drops 1-5 return `COASTED` with `missingFrames` 1-5; the 6th returns `null`; `maxCoastFrames=0` → first miss returns null |
| Confidence decay per coasted frame | **Exact** — 0.7, 0.49, 0.343, 0.2401, 0.16807 |
| Jitter attenuation matches `α/(2−α)` | **Exact** — measured gain 0.2903223 vs predicted 0.29032257 (0.0001 % error) on ±0.02 alternating noise |
| Degenerate input never crashes | **Yes** — zero area, inverted, NaN, all-NaN, ±Infinity, hairline all treated as a miss and coasted |
| No NaN in the output for degenerate input | **Yes** |
| Determinism | **Yes** — same sequence twice is identical; instances are independent |
| Band confidence 1.0 → 0.5 across the band | **Yes** — IoU 0.4286 → confidence 0.881 |
| Re-acquisition gating | **Yes** — near detection keeps identity, distant one restarts at age 0 |

---

## 3. VERDICT: THE FRAME MAPPER — **FAIL** (and not for the reason the brief expects)

Suite: **6400 comparisons** (64 rotation/facing/scale combinations × 100 rects, over 5 aspect pairings = 320 distinct aspect-aware combos) against an independent Python reference written from the stated convention with exact `Fraction` arithmetic.

**Result: 0 mismatches. Worst absolute deviation 1.4 × 10⁻⁷** (float rounding).

So the 64-combination matrix is internally correct — and it still fails, because **the stated convention is wrong for back-facing cameras.**

### M-1 — CRITICAL — back-facing cameras add the display rotation instead of subtracting it
`FrameMapper.kt:89`:
```kotlin
val totalTurns = (sensorTurns + displayTurns) % DetectRect.QUARTER_TURNS
```

This is applied identically for front and back cameras. Android's documented formula is:

```
rotation = (sensorOrientationDegrees − deviceOrientationDegrees × sign + 360) % 360
sign = +1 front-facing, −1 back-facing
```

The sign is **+1 for front, −1 for back**. The code adds in both cases, so it is right for the front camera and wrong for the back camera.

Measured, all 16 rotation pairs:

- **front-facing: 0 of 16 disagree** ✔
- **back-facing: 8 of 16 disagree — every one by exactly 180°** ✘

```
sensor display | FrameMapper | platform | 
  90     90    |    180      |    0     | MISMATCH
  90    270    |      0      |  180     | MISMATCH
 270     90    |      0      |  180     | MISMATCH
   0     90    |     90      |  270     | MISMATCH
  ... (4 more, all ±180°)
```

**Reproduce — the exact "guidance points the wrong way" failure.** Back camera (sensor orientation 90 — the typical phone), held in landscape (`Display.getRotation()` = 90), subject in the **top-left** of the sensor:

```
sensor-space rect  = (0.05, 0.05) - (0.20, 0.20)
FrameMapper output = (0.80, 0.80) - (0.95, 0.95)   <-- bottom-right
platform-correct   = (0.05, 0.05) - (0.20, 0.20)   <-- top-left
```

The guidance box is drawn diagonally opposite the subject, so every directional instruction is inverted. In portrait the display rotation is 0 and the bug is invisible; it appears the moment the user turns the phone — which is most of the time in a camera app.

**Correct:** `totalTurns = if (isFrontFacing) (sensor + display) % 4 else (sensor - display + 4) % 4`. The aspect-swap parity must use the same `totalTurns`, so it fixes itself.

### M-2 — the matrix cannot see M-1, and that is the lesson
Proof, not assertion: I mutated `FrameMapper.kt:89` to the platform-correct subtraction and re-ran all 6400 comparisons. **Result: 0 mismatches.** A reference implementation derived from the same stated convention agrees with the buggy sign and disagrees with the correct one.

Any test that checks this module against its own docstring — including the shipped 22, including my 6400 cases — is structurally incapable of finding M-1. The convention has to be checked against the platform, not against itself.

### What the mapper gets right (verified)

| Claim | Result |
|---|---|
| 64-combination matrix vs independent reference | **0 mismatches / 6400**, worst 1.4e-7 |
| Mirror: back camera, zero rotation, left 0.05 → front right | **Exactly 0.95** ✔ |
| Flip is its own inverse | **3.0 × 10⁻⁸** max error — within float error |
| Centred rect stays centred under all 64 combinations | **Worst deviation 6.0 × 10⁻⁸**, over 3 aspect pairings — effectively exact |
| Clamping: rect half outside | Correctly intersected (`0.8..1.4` → `0.8..1.0`) |
| Clamping: rect entirely outside | `DetectRect.INVALID` (NaN sentinel), both directions |
| Degenerate input never throws | NaN, all-NaN, zero area, negative width, coords > 1, negative coords, ±Infinity → all `INVALID` |
| Bad aspects and rotations | `sensorAspect` 0/NaN, `viewAspect` 0/−1, 45°, 30° → `INVALID`; −90° and 450° normalise correctly |
| Rotation direction of `rotatedQuarterTurns(1)` | Correct: `(x,y) → (1−y, x)`, top-left → top-right = clockwise |
| Scale fractions (`visibleFractionX/Y`, FILL vs FIT, wider vs narrower) | Correct — derived independently from uniform-scale geometry, agrees in all 320 aspect-aware combos |

---

## 4. Mutation study — which checks actually bite

There were no shipped tests to mutate, so I mutated the **source** (one change at a time, recompiled, ran my suites) to show which of my checks are real and which defects are invisible to testing. Baseline: library 78/7, tracker 31/7, mapper 0 mismatches.

| # | Mutation | Result | Killed? |
|---|---|---|---|
| L1 | `isInside` drops the `'/'` boundary check | 77 passed / 8 failed | **Killed** |
| L2 | `commit` advances memory *before* the atomic write | 73 / 12 | **Killed** |
| L3 | Cap keeps the *oldest* instead of the newest | 73 / 12 | **Killed** |
| L4 | Corrupt index loads as an empty index | 67 / 18 | **Killed** |
| T1 | Coast bound `>` → `>=` (off by one) | 29 / 9 | **Killed** |
| T2 | Band blend uses full `alpha` (hysteresis removed entirely) | 31 / 7 — unchanged | **SURVIVED** |
| T3 | `iou >= highIou` → `iou > highIou` (boundary) | 31 / 7 — unchanged | **SURVIVED** |
| M1 | Rotation direction reversed to counter-clockwise | 2280 mismatches | **Killed** |
| M2 | Aspect swap on the wrong parity | 4880 mismatches | **Killed** |
| M3 | Display rotation **subtracted** (the platform-correct formula) | **0 mismatches** | **SURVIVED — and this is the real bug** |

Two honest admissions about my own suite:

- **T2 survived.** Nothing I wrote detects that `BAND_ALPHA_SCALE` could be deleted outright. My tests exercise the band's *outputs* (source, confidence) but never assert the *magnitude* of the step it takes. A test that fed one band-IoU detection and asserted the rect moved exactly `α/2` of the way would kill it. I did not have one; a shipped test for the hysteresis band almost certainly would not either.
- **T3 survived.** No test hits the exact `iou == highIou` boundary. A detection at exactly IoU 0.5 is classified `PREDICTED` rather than `DETECTED` today; a test asserting that exact value would pin it.

---

## 5. Overall

**Library FAIL · Tracker FAIL · Mapper FAIL — 3 of 3.**

The library is the strongest of the three: its atomic-write and corrupt-index machinery works exactly as documented against every failure it anticipated, and it is let down by a string-comparison path guard and by two unanticipated exception classes (`Error` and `IOException`) escaping the one `catch` that was meant to protect the user's edits. The tracker's smoothing, coasting and jitter numbers are exact, but its association changes subject at a routine crossing and its identity resets every few frames under normal motion — the two things a tracker exists to prevent. The mapper is the most internally consistent code in the set and still fails: it implements its own convention perfectly, and its convention is 180° wrong for back-facing cameras in landscape, where it inverts every guidance instruction.

---

## Open questions

1. **The shipped tests (39 / 19 / 22) were not in the bundle.** I could not run them or assess their coverage, so the "is this test decoration?" question in the brief is answered only for my own suite (§4). Please send the three test files if the shipped suites are to be assessed.
2. **`PreviewScaleType.kt` was not delivered.** I compiled against a two-constant stub. If the real enum has more members or different semantics, the mapper results stand only for `FILL_CENTER`/`FIT_CENTER`.
3. **Intended meaning of `displayRotationDegrees`.** I took the KDoc at its word — "exactly as Android's `Display.getRotation()` reports it" — and therefore applied the platform formula. If the caller actually passes a pre-negated value, M-1 is a documentation defect rather than a code defect. The code and the KDoc cannot both be right.
4. **Whether the pipeline associates by argmax-IoU with the tracker's own output** (my T-1 model). If the real caller instead feeds a detection chosen upstream, T-1 changes shape — but T-2, the band instability, is independent of the association model and stands either way.
