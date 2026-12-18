# Sightline — Plan Executability Audit

**Auditor role:** observer. I did not write this plan and have not edited it.
**Documents audited:** BUILD_PLAN.md (v1.0, 2026-12-18, 668 lines), AGENTS.md (120 lines), STATE.md (53 lines), ENVIRONMENT.md (56 lines).
**Question:** can this plan actually be executed and verified by the agents described, in the environment described?

**Headline:** the plan's *technical* content is unusually good — the trap lists in P1/P2/P6 are the work of someone who has shipped camera code. The defects are almost entirely in the **gate system**, not the engineering. The plan defines 39 exit criteria across 10 phases; **at most 8 of the 39 can be judged in the declared agent environment**, and **four phases (P1, P2, P6, P9) have zero criteria provable there**. The playbook then supplies no legal state for "unprovable", and STATE.md shows the process already working around this by inventing a gate state (AMBER) that AGENTS.md forbids.

---

## A. Gate integrity

### 1. No phase from P1 onward can be closed in the declared environment — `blocker`
**Affects:** AGENTS.md Invariant 1 + Gate rule; BUILD_PLAN P1–P9; ENVIRONMENT.md §2.
**What is wrong:** AGENTS.md: "A phase opens only when the previous one's gate is green" and "a phase closes only when **every** exit criterion … has a passing check attached". ENVIRONMENT.md's own table says camera session, RAW, manual ISO, preview frame rate, thermal, memory, gesture feel and golden-image shader output are all **❌ or ⚠️ in the sandbox**. Counting the 39 criteria against that table, the sandbox can judge roughly 8 (P0 ×2, P3 ×2, P4 ×1, P5 ×1, P7 ×1, P8 ×1). P1 (5), P2 (4), P6 (5), P9 (4) have **no** sandbox-provable criterion at all. So the gate rule is unsatisfiable from P1 on: either the pipeline stops dead, or agents start calling BLOCKED a pass — which the tester brief forbids and the supervisor is supposed to catch.
**Repair:** split every gate into two lanes with different owners and different states:
`GATE-C` (code: compiles, lint, unit tests, JSON round-trip, solver table tests, golden images on a hosted GL runner) — closable by agents; and `GATE-H` (hardware: every camera/GPU/sensor criterion) — closable **only** by a named human with a named device, recorded in STATE.md with date + device serial + probe JSON hash. A phase may advance on GATE-C green **only if** its open GATE-H items are listed in STATE.md as `PENDING-HW` with a scheduled device session; and add a hard release rule: no build ships with any PENDING-HW open. That is the honest version of what STATE.md already did informally, and it makes the debt visible and finite instead of invisible and permanent.

### 2. STATE.md has already broken Invariant 1, and contradicts itself about it — `blocker`
**Affects:** STATE.md lines 9, 10, 30–34; AGENTS.md Invariant 1 and Gate rule.
**What is wrong:** STATE.md's table marks P0 "🟢 green", the section below it is titled "**P0 gate: AMBER**", and P1 is recorded as "blocked on P0 gate" while the document simultaneously says "P1 proceeds". Criterion 3 (probe JSON from ≥3 phones) is marked ⛔ BLOCKED and the phase still advanced. Under AGENTS.md that is illegal. Two things follow: (a) the gate rule has no enforcement, so it will be reinterpreted again at P2 and P6, which is exactly where the expensive unverifiable claims live; (b) the ledger now records a phase as both green and amber, so it can no longer be used as evidence by anyone downstream.
**Repair:** pick one state vocabulary and put it in AGENTS.md — `OPEN / CODE-GREEN-HW-PENDING / GREEN / RED` — and make AMBER mean exactly "CODE-GREEN-HW-PENDING with a dated device session". Delete the 🟢/AMBER contradiction in STATE.md and record P0 as `CODE-GREEN-HW-PENDING` with the hardware session date. Add to the supervisor brief: a phase may not be recorded as GREEN while any criterion is BLOCKED.

### 3. The playbook points at documents that are not at those paths — `blocker`
**Affects:** AGENTS.md lines 33, 41, 43, 53, 80, 97, 109; BUILD_PLAN §8 repository layout.
**What is wrong:** AGENTS.md refers to `docs/BUILD_PLAN.md` (4×) and `docs/STATE.md` (3×). §8's layout lists `docs/` as containing only `devices/`, `recipe.md`, `guidance.md`, `decisions/` — **BUILD_PLAN.md is not in the repo layout at all**, and STATE.md is not in the layout either. The attachments are `BUILD_PLAN.md` and `STATE.md` at the repo root. So the single artefact the entire gate procedure is defined against (the list of exit criteria) has no agreed location, and an agent told to read `docs/BUILD_PLAN.md` will find nothing and — per the builder brief's "stop and say so" instruction — will stop. STATE.md itself also points at `docs/ENVIRONMENT.md` while the file supplied is `ENVIRONMENT.md`.
**Repair:** one path, one copy, stated once. Move the plan and the ledger to `docs/BUILD_PLAN.md` and `docs/STATE.md` (they are project documents, and the repo layout should own them), add both to §8's layout diagram, and make AGENTS.md reference nothing else. Add a P0 criterion: "every path referenced by AGENTS.md resolves in a clean clone" — checkable by a script, and it is the cheapest criterion in the plan.

### 4. STATE.md's P0 criteria are not the plan's P0 criteria — `major`
**Affects:** STATE.md lines 20–28 vs BUILD_PLAN §5 P0 Exit criteria.
**What is wrong:** the plan lists **3** P0 criteria (assembleDebug green; probe JSON from ≥3 phones; name/package/trademark). STATE.md grades **5**, adding "Capability probe runs and serialises JSON" and "Design tokens committed" — neither is a P0 exit criterion in the plan (both are *Build* items) — and it splits the name criterion into two. Meanwhile the plan's "trademark search done" criterion has disappeared from the ledger entirely. The result: the ledger and the plan can never be reconciled automatically, and the added criteria were used to make an unsatisfiable gate look 3/5 met.
**Repair:** give every criterion a stable ID in the plan (`P0.1`, `P0.2`, …) and make STATE.md a mechanical transcription of those IDs, nothing more. Add a supervisor check: "the set of criterion IDs in STATE.md equals the set in the plan; additions and deletions are both findings."

---

## B. Unmeasurable exit criteria

I have gone through all 39. Below are the ones that cannot be judged true or false by someone who did not write the code, with a measurable replacement.

### 5. P0 — "trademark search done" has no artefact — `minor`
**What is wrong:** no output is defined, so it cannot be checked and will be self-certified.
**Repair:** "`docs/decisions/ADR-0001-naming.md` exists and contains: Play Store search for 'Sightline' with date and screenshots, one national TM registry search per target market with query strings and date, and the chosen package id." Criterion passes when the file exists and contains those five fields.

### 6. P1 — "Manual ISO **visibly** changes exposure" — `major`
**What is wrong:** "visibly" is a judgement. It also does not distinguish "ISO changed" from "the app changed a gain value that the HAL then overrode", which is the actual failure mode on LIMITED hardware.
**Repair:** two-part, both machine-checkable on a phone: (a) capture a locked-off static scene at ISO 100 and ISO 800 with AE off; assert mean luma of the 800 shot ≥ 2× the 100 shot (tolerance ±20%); (b) assert the written EXIF `PhotographicSensitivity` equals the requested ISO exactly, and that `ExposureTime` equals the requested value within 1%. A HAL that ignores the request fails (b) even when (a) passes by accident.

### 7. P2 — "golden-image diff under a **small threshold**" and "**no visible banding**" — `major`
**Affects:** P2 criteria 3 and 4; §9 Testing table.
**What is wrong:** "small threshold" is the entire criterion and it is undefined. "No visible banding" is stated as a proxy for "you did the work in linear space", but banding is a rendering outcome that depends on dithering, not on colour space, so the test does not prove what the plan claims it proves.
**Repair:** specify the metric, not the adjective:
- Preview/export parity: per-pixel ΔE2000 on the CIELAB-converted outputs — **99.5% of pixels ≤ 2.0, max ≤ 5.0**, with grain/leak seeds identical and the export downsampled to preview size by a stated filter (Lanczos-3). Report the histogram, not the mean.
- Linear-space proof: render a synthetic 16-bit linear ramp (0→1, 4096 steps) through halation at amount 1.0 and assert **max absolute second difference ≤ 1/1023** in the output; sRGB-space halation on the same ramp fails this by construction. That is a property test, not an eyeball.

### 8. P2 — "12 MP JPEG renders through the full chain at ≥30 fps **preview**" is a category error — `major`
**What is wrong:** preview is not rendered at 12 MP; it is rendered at viewport resolution. As written the criterion is either impossible or meaningless, and "the mid-tier phone" is undefined (see finding 22), so the number has no referent.
**Repair:** split it: "preview renders the full chain at **≥30 fps sustained over 30 s** at viewport resolution on device `M1` (matrix row), measured by `adb shell dumpsys gfxinfo <pkg> framestats` — p95 frame time ≤ 33 ms, no more than 3 frames > 50 ms"; and separately "a 12 MP source is exported through the full chain in ≤ 2.5 s on `M1`".

### 9. P3 — three of four criteria are not what they say — `major`
**Affects:** P3 criteria 1, 2, 4.
**What is wrong:**
- "Every control moves the image **within one frame** of dragging" — one frame at 60 Hz (16.7 ms) or at 30 Hz (33 ms)? At which preview resolution? Includes the debounce the same phase specifies? Undefined, so unpassable and unfailable.
- "Recipe round-trips through JSON **byte-identically**" — this **contradicts §6's own rule** "every field optional; missing = default". If absent keys are defaulted on load, the re-serialised JSON contains keys the input did not, so byte-identity is impossible for any sparse recipe. The criterion, taken literally, forbids the behaviour the spec requires.
- "Kill the app mid-edit, reopen, the edit is intact" — requires durable persistence, which is **P5's** deliverable, not P3's (see finding 13).
**Repair:** (1) "input-to-first-updated-frame p95 ≤ 33 ms and no more than 2 dropped frames during a continuous 3-second drag of each control, measured by Macrobenchmark + `FrameMetrics` on matrix device `M1`"; (2) replace byte-identity with "`deserialize(serialize(r)) == r` semantically for 500 randomly generated sparse recipes (fuzz: 0–100% of keys absent), and a golden test asserting absent keys resolve to the documented defaults" — which is the property that actually matters; (3) move the process-death criterion to P5's gate and replace P3's version with "the recipe is persisted before the first render of each debounce window, verified by a Robolectric test that kills the host activity mid-drag".

### 10. P4 — "Frames render **correctly**" — `major`
**What is wrong:** "correctly" is undefined for the only thing that matters here, which is geometry: margin ratios scaling with image size rather than screen size (the P4 trap). A frame can look right on a 12 MP preview and be wrong on a 50 MP export, which is the exact bug the phase exists to prevent.
**Repair:** "for each of 6 frame styles × {1:1, 4:5, 3:4, 9:16} × {12 MP, 50 MP}, the border thickness measured in pixels equals `round(margin × min(w,h))` within ±1 px, asserted by a unit test on `FrameCompositor`'s layout function with no GL context required" — i.e. make it a pure-geometry test the sandbox *can* run. Keep the visual check as a separate GATE-H item with named golden images.

### 11. P6 — the phase whose entire value is a feeling — `blocker`
**Affects:** P6 goal ("must **feel decisive**, never jittery, and never lie"), criteria 1, 3, 4.
**What is wrong:**
- "It must feel decisive" is not a criterion, it is a brand note, and it sits in the goal line of the phase the plan calls "the wedge".
- "converges in **under 4 seconds** on **20 varied scenes**" — no scene set exists, no definition of "converges" (first `ALIGNED`? last verb change?), no defined starting state (how far off-axis is the phone at t=0?), no operator procedure. Not reproducible by anyone, including its author a month later.
- "never **obviously** wrong (eyeball test, 50 scenes, ≥80% 'would shoot that')" — 80% is a number, which is good, but the rater is undefined (the plan's author? the builder?), the corpus is undefined, and the rating is unblinded, so the builder's own crops are graded by someone who knows which are theirs.
- "without heating the body past **warm**" — "warm" is a feeling about a feeling.
**Repair:**
- Commit a **frozen scene corpus** at P0: 60 still images + 20 video clips (720p, 30 s) covering backlit, low-light, group, single-subject, horizon-tilted, cluttered; each with a SHA-256 in `docs/scenes/MANIFEST.sha256`. Criterion refers to the manifest, not to "varied scenes".
- Define convergence: "from a start state where `|dx| ≥ 0.25` and `|scale−1| ≥ 0.5`, the solver emits `ALIGNED` within 4.0 s of simulated input at 30 fps, on ≥ 18 of 20 corpus clips, replayed through the pure solver (no device needed)". This makes P6's core testable **in the sandbox** — a large win, since the solver is a pure function (§9 already says so).
- Auto-scan quality: blind protocol — 3 raters who did not write the code, crops presented in randomised order against 2 baselines (centre crop, thirds crop), rate "would shoot this: yes/no"; pass = ≥80% yes **and** Fleiss' κ ≥ 0.4 between raters (κ guards against a rater who says yes to everything). Corpus = the 60 frozen images.
- Thermal: "`dumpsys thermalservice` status ≤ `THERMAL_STATUS_LIGHT` for the whole 5-minute run and battery temperature rise ≤ 6 °C" on matrix device `M1`.

### 12. P7, P8, P9 — remaining adjectives — `major`
**What is wrong, per criterion:**
- P7 "200 assets load **without jank** (lazy, memory-capped)": jank undefined; "memory-capped" names no cap.
- P7 "aligns to a standing adult within **a head-width** of error at 2 m": a head-width is ~22–24 cm depending on the adult, and the *test* has no procedure (which adult, which pose, measured how — by eye? by overlay screenshot?).
- P7 "Silhouette never appears in the saved photo": checkable but only on hardware, and "never" needs a sample size.
- P8 "Every interactive element reachable by TalkBack with **a sensible label**": "sensible" is a judgement; the reachability half is automatable.
- P8 "**No dead ends**: every screen has a way back": automatable but unspecified.
- P8 "Full loop in under 15 seconds": whose stopwatch, and does it include app launch, first-run onboarding, and the share-sheet round trip through a third-party app?
- P9 "**Zero crashes** across the matrix" and "**No ANR**": both fine in principle but meaningless until the matrix is defined (finding 22) and a run duration/flows-per-device count is fixed.
**Repair:**
- P7: "cold-scroll the full 200-asset browser; p95 frame time ≤ 33 ms, peak Java heap ≤ 64 MB and peak native graphics memory ≤ 96 MB measured by `dumpsys meminfo`, on `M1`" (the cap is now a number).
- P7 alignment: "with the subject standing 2.0 m from the lens, front-facing, full body in frame, the silhouette's foot line is within **±3% of image height** of the detected foot line and its head line within **±3%** of the detected head line, over 10 trials with 2 different adults; measured by logging both bboxes to a CSV" — a log file, not an opinion.
- P7 saved photo: "30 captures with the overlay visible; automated check that the saved JPEG contains no pixel of the overlay colour key within 1/255" (i.e. a compositing assertion, not a look).
- P8: "a Compose UI test iterates every node with a click action and asserts non-empty `contentDescription`; `AccessibilityScanner` reports zero 'missing label' findings on the 5 main screens" (replaces "sensible"); "a navigation test asserts every destination has a pop-back path to camera" (replaces "no dead ends"); "cold-start-to-share-complete p95 ≤ 15 s over 10 runs on `M1`, timed by a Macrobenchmark trace with the share sheet auto-dismissed by an `adb` tap, third-party app pre-installed and named".
- P9: "the matrix runner executes N=12 named flows × every matrix device × 3 repetitions, zero `FATAL EXCEPTION` in logcat, zero ANR traces in `/data/anr`, total 36 device-runs" — a count.

---

## C. Ordering errors

### 13. P3's gate depends on P5 — the clearest ordering error in the plan — `major`
**Affects:** P3 criteria 3 and 4 vs P5; §4.1 sequence diagram.
**What is wrong:** P3 exit criteria are "Undo/redo survives process death (**persist the stack**)" and "Kill the app mid-edit, reopen, the edit is intact". Durable persistence is P5's deliverable — P5 is where Room, `LibraryRepository` and `recipeJson` storage appear, and §4.1 draws P5 as a *sibling branch* below P3, not a prerequisite. So P3 cannot go green until P5 exists, but P5 is sequenced after P3 and after P4. The plan also warns in P3's own traps "Don't put the recipe in `SavedStateHandle` as one blob if it can grow — persist it", i.e. it tells the builder to use a facility the plan has not yet scheduled.
**Repair:** either (a) move a minimal durable recipe store into P3 — a `RecipeStore` interface in `:edit` with a file/DataStore implementation, 0.5 dev-week — and let P5 swap in Room; or (b) move both criteria to P5's gate and give P3 the weaker, sandbox-provable version in finding 9. (a) is better: it also protects the "non-destructive or it doesn't count" law from being retrofitted.

### 14. P4's Specs frame is specified before the metadata that feeds it exists — `major`
**Affects:** §4.1 rationale ("P5 before P6 — … the recipe model must exist before we decide what metadata the coach records (it feeds the Specs frame)") vs P4, P5, §6.
**What is wrong:** the rationale says the coach's metadata decision depends on the recipe, and that this metadata "feeds the Specs frame". But the Specs frame is **P4**, which runs before P5 and P6. So the phase that consumes coach metadata is scheduled two phases before the phase that defines it. Worse, §6's recipe has **no coach or cue block at all** — there is nothing in the canonical recipe for the coach to record — so the rationale is not merely misordered, it refers to a field that does not exist anywhere in the plan.
**Repair:** either drop the parenthetical (the real P5-before-P6 reason — "the coach needs somewhere to put a shot" — stands on its own), or add a `cues` block to §6 with a stated shape and move the Specs-rendering of it to a P8 polish item. Do not leave a dependency pointing at a nonexistent field.

### 15. The 50 MP export bar is set twice, in different phases, at different strengths — `minor`
**Affects:** P2 criterion 2 ("completes without OOM on an 8 GB device") vs P9 criterion 4 ("completes in < 6 s with no OOM").
**What is wrong:** P2 can go green with an export that takes 40 seconds, and P9 then fails it — the failure is discovered 7 phases and ~18 dev-weeks after the code was written, in the phase that has 2 weeks to fix anything. §12 additionally says "hard cap with a warning above a size threshold", which may make the criterion inapplicable to the very files it names.
**Repair:** state the number once, in P2, where the tiler is written: "50 MP export ≤ 6 s and peak PSS ≤ 1.5 GB on matrix device `M2` (8 GB)"; P9 then only re-measures on the full matrix rather than introducing a new bar.

---

## D. Hidden cross-phase dependencies

### 16. P6's primary input has no producer in the first three of its five build steps — `blocker`
**Affects:** P6 "Build, in this order — do not reorder", items 1–4; `:coach/SubjectDetector.kt`.
**What is wrong:** the solver's declared input is `S`, a subject bbox from detection. Item 1 is "Geometry solver (**no model**)". Item 2 is draw-your-own-frame, described as "**This is the demo that proves the product**", with the note "Everything else is already built." Item 3 introduces "IoU tracker **over detection output**". Item 4 is the first time detection is ever *run* ("run subject/saliency detection once"). So steps 1–2 depend on an `S` that nothing in the plan produces until step 3/4, and the "demo that proves the product" is scheduled before the component that feeds it. The file list includes `SubjectDetector.kt` but no build step creates it before item 3.
**Repair:** insert "step 0 — `SubjectDetector`: ML Kit Subject Segmentation on a static image, returning a bbox + confidence, with a pure-Kotlin `SubjectDetector` interface so the solver can be tested against fixture bboxes". This is also the step that de-risks the whole wedge, because it is the one part whose quality is unknown before it is tried. Re-order to: 0 detector → 1 solver (against recorded fixtures) → 2 draw-frame → 3 tracker → 4 auto-scan → 5 armed.

### 17. P1 never proves the camera binding P6 depends on — `blocker`
**Affects:** P1 exit criteria vs P6 criterion 4 ("≥10 fps analysis on the mid-tier phone") and §7's coordinate transform.
**What is wrong:** P1 builds `CameraSession` with **Preview + ImageCapture** only. Nothing in P1 binds `ImageAnalysis`, and nothing in P1's criteria exercises a three-use-case bind (Preview + ImageAnalysis + ImageCapture), which is the configuration the coach needs and the one that most often fails on LIMITED/LEGACY hardware. P6's traps admit the risk — "Guidance in *camera* coordinates vs *screen* coordinates is the #1 source of 'it tells me to go the wrong way'. Write the transform once, test it, never inline it" — but that transform is a product of `PreviewView` scale type, sensor orientation, display rotation and front-camera mirroring, i.e. exactly the matrix P1 establishes. P6 inherits it as a guess.
**Repair:** add two P1 criteria: (a) "Preview + ImageAnalysis (640×480, YUV_420_888, `KEEP_ONLY_LATEST`) + ImageCapture bind together and deliver ≥15 fps analysis for 60 s without a `CameraDevice.StateCallback` error, on all 3 matrix devices, front and back"; and (b) "`CameraToScreenTransform` is a pure function with a table-driven test over {sensor orientation 0/90/180/270} × {display rotation 0/90/180/270} × {front, back} × {FILL_CENTER, FIT_CENTER} asserting a known image point maps to a known view point within 1 px" — 32 test cases, runnable in the sandbox, and it permanently kills the "wrong way" class of bug.

### 18. The recipe and the render graph are mutually dependent, and the spec that breaks the cycle does not exist — `major`
**Affects:** P2 ↔ P3 ↔ §6; `docs/recipe.md`.
**What is wrong:** P3's goal is "the editor screen, driven entirely by the recipe model" and P3 *defines* `EditRecipe`. P2, which runs first, must already know the parameter surface — every shader uniform name, range and unit that the recipe will carry — because P2's golden-image baselines encode those parameters. So P2 needs P3's model, and P3 needs P2's engine. This is not fatal — a written spec resolves it — but the plan's resolution ("§6") is a JSON sketch in a markdown file that the plan itself says must be replaced by `docs/recipe.md`, and that file is **not provided** (finding 38). §11.2 says "the recipe model before the editor UI" and §6 says "Define it before writing editor code", which reads as "before P3" — leaving P2 free to invent uniform names that P3 then has to rename across every shader.
**Repair:** make `docs/recipe.md` a **P0 deliverable** (not a P3 one), with: every field, its type, unit, valid range, default, and the corresponding shader uniform name; plus a JSON Schema and a versioned migration table. Then require in P2: "every shader uniform in `RenderParams` has a field in `docs/recipe.md` with matching name and unit, asserted by a test that reflects over both". That test is what stops the rename.

### 19. Camera metadata has three sources of truth and no stated precedence — `major`
**Affects:** P1 (EXIF orientation), P4 (`SpecsFormatter` reads EXIF/DNG), P3/§6 (`recipe.meta` with `iso`, `shutter`, `fNumber`, `focalLength`, `lens`, `device`), P5 (`Shot.cameraMeta` in Room).
**What is wrong:** the same six fields are produced or consumed in four places with no rule for which wins. §6 puts `meta` in the recipe and calls the recipe "**the** source of truth". P4 says Specs reads "from EXIF/DNG". P5 stores `cameraMeta` separately in the Room row. For an *imported* gallery photo (P5) there is no in-app capture, so `recipe.meta` is empty and P4's formatter must fall back to the file's EXIF; for a DNG+JPEG pair there are two files with possibly different EXIF. Nobody decides, and P4's own criterion ("Specs block never prints null") will be met by whichever source happens to be non-empty on the day.
**Repair:** add to `docs/recipe.md`: "`meta` is a **cache of the source file's EXIF, written once at import/capture, never edited by the user; on any disagreement the source file's EXIF wins; the Specs formatter reads `recipe.meta` only and never opens the image." Add a P4 unit test: given a `meta` with N of 6 fields present, the formatted block is non-empty, contains no "null", and has exactly the expected line count for each N from 0 to 6.

### 20. EXIF read/write has no owner in the module map — `major`
**Affects:** §3 (`androidx.exifinterface`), §4 module map, P1/P4/P5; §11.7 ("EXIF preservation on export. Photographers notice immediately.").
**What is wrong:** EXIF work is required in three phases — P1 (orientation on capture, front-camera mirroring), P4 (Specs formatting, DNG tag fallback), P5 ("EXIF copied", "Copy EXIF orientation into the exported file") — but §4's module map has no EXIF module and no phase's file list contains a shared EXIF utility. `androidx.exifinterface` appears in §3's stack table only. Three independent EXIF implementations is the likely outcome, and the one criterion that matters most (`IS_PENDING` write with correct orientation preserved through a 50 MP tiled export) is owned by nobody.
**Repair:** add `:core-exif` (or `:core-media`) to §4 with a stated API — `readOrientation(uri)`, `normaliseOrientation(bitmap)`, `copyExif(src, dst, overrides)` — and assign it to **P1**, with a P1 criterion "a 10-image fixture set covering orientations 1–8 round-trips through `copyExif` with orientation applied and all tags preserved, asserted in a JVM test" (fixtures are static files, so this is sandbox-provable).

### 21. P5's "private copy of the original" contradicts P5's own delete criterion — `major`
**Affects:** P5 Build (Delete), P5 Traps ("Keep a private copy of the original in app storage"), P5 criterion 3 ("Deleting a shot removes the original, the export, and the thumbnail — no orphans"), §11.6.
**What is wrong:** §11.6 makes the private copy a "must not miss" item because "recipes are worthless without their source". Criterion 3 then requires delete to remove "the original". If "the original" means the MediaStore file the user can also delete from Google Photos, then after any gallery-side deletion the private copy is the only source and the criterion's "remove the original" is ambiguous — does it remove both? If it removes only the gallery copy, "no orphans" is violated by design. The plan does not say, and this is a user-data-loss path in a "non-destructive or it doesn't count" app.
**Repair:** define the ownership model explicitly in P5: two artefacts (`MediaStore` export, private `filesDir/originals/<uuid>.<ext>`), with delete = "remove export + thumbnail + DB row; **retain** private original until the user empties a separate 'Originals' bin or a stated retention policy fires". Then restate criterion 3 as "deleting a shot removes the export and the thumbnail and leaves exactly one orphan type — the private original — whose existence is asserted by test and surfaced in the storage-usage display", and add a test that a gallery-side deletion of the user's copy does not break replay.

---

## E. The device-matrix hole

### 22. "Budget / mid / flagship" are never defined, so a third of the plan's gates have no referent — `blocker`
**Affects:** P0 criterion 2; P1 criterion 2 ("the flagship"); P2 criteria 1–2 ("the mid-tier phone", "an 8 GB device"); P6 criteria 4–5 ("the mid-tier phone"); P9 (whole phase); §12 risk row "Camera2 quirks per OEM"; AGENTS.md builder brief ("Every hardware capability must be feature-gated on `CameraProbe` output").
**What is wrong:** the three tier names appear in **six** exit criteria and one build item, and are defined nowhere. No price band, no chipset, no RAM floor, no API level, no GLES version, no required capability set, no OEM. "The mid-tier phone" is the reference device for the plan's two hardest performance numbers (30 fps render, 10 fps analysis) and for P9's cold-start budget. Consequence: P0's criterion 2 ("probe JSON from ≥3 phones, budget/mid/flagship") cannot be judged — three phones of any kind satisfy it as written, and the probe JSON of three flagships would pass while the app is untested on the hardware the target market actually owns.
**What is missing, specifically for India** (the plan names India twice — §3 minSdk rationale, §1 market framing — but never converts it into hardware):
1. **Price bands in ₹**, because "budget" in India means ₹8,000–15,000, not "an older flagship": ≤ ₹15,000 / ₹15,000–30,000 / ≥ ₹45,000.
2. **Chipset families, not brands.** The installed base is Snapdragon 4/6-series and Dimensity 6xx/7xx (Mali-G52/G57/G68) at the bottom, Snapdragon 7-series/Dimensity 8xxx mid, Snapdragon 8-series/Dimensity 9xxx flagship. Mali vs Adreno is the split that decides whether the shader chain hits 30 fps — the plan's own risk register says shader perf on mid-tier is "Medium likelihood, High impact" and then never names a GPU.
3. **RAM floor**: 3–4 GB is the budget reality; the plan's only memory number is "an 8 GB device" (P2) — a device that is *not* in the budget tier and is not required to be in the matrix at all.
4. **API level spread against `minSdk 26`**: nothing in the plan requires testing a single API 26–28 device, yet minSdk 26 is a shipped promise. Two of the plan's own dependencies behave differently there — `READ_MEDIA_IMAGES` is 33+ (P5 handles this) and HEIF decode is not present on all API 26–27 devices, which P5's "import any JPEG/HEIF/DNG" silently assumes.
5. **Capability floors per tier** — the thing the probe exists to produce: `INFO_SUPPORTED_HARDWARE_LEVEL`, GLES version and `GL_MAX_TEXTURE_SIZE`, `REQUEST_AVAILABLE_CAPABILITIES` (RAW), ISO/exposure ranges, max JPEG resolution, sensor count. A budget device with `GL_MAX_TEXTURE_SIZE = 4096` and LEGACY hardware is the case the tiler and the capability gating exist for, and it is not required to be in the matrix.
6. **Thermal and battery class** — P6's battery criterion ("5-minute session < 8% drain") is meaningless without a stated battery capacity; 8% of a 5000 mAh phone and 8% of a 3000 mAh phone are different tests.
7. **Screen aspect** (20:9 is now the Indian mid-market norm) — P7's trap "Silhouettes scaled by screen height look wrong on tall phones" presumes a tall phone that is never named.
**Repair:** replace the three words with a table of **capability rows**, each with named models and probe JSON committed before P1 starts:

| Row | Price | RAM | API range | GPU / GLES | HW level | RAW | Role |
|---|---|---|---|---|---|---|---|
| `B1` | ≤ ₹15k | 3–4 GB | 26–29 | Mali-G52 / GLES 3.0 / max tex 4096 | LEGACY–LIMITED | no | the floor; must not crash, must degrade honestly |
| `B2` | ≤ ₹15k | 4 GB | 30–32 | Adreno 6xx | LIMITED | no | second budget OEM family |
| `M1` | ₹18–30k | 6–8 GB | 31–33 | Mali-G68 or Adreno 6xx | LIMITED | no | **the reference device for every perf number** |
| `M2` | ₹18–30k | 8 GB | 33–35 | Adreno 7xx | FULL | maybe | the 50 MP export device |
| `F1` | ≥ ₹45k | 8–12 GB | 34–36 | Adreno 7xx/8xx | FULL | yes | RAW + manual + Specs fidelity |

Then rewrite every "mid-tier phone" in the plan as `M1`, every "flagship" as `F1`, "an 8 GB device" as `M2`, and make P0 criterion 2 read: "probe JSON committed for ≥1 device in each of rows B1, B2, M1, M2, F1, with the model name, price paid and date". Note that this raises P0's hardware requirement from 3 phones to 5 — that cost is real and is currently hidden (finding 36).

---

## F. The agent playbook

**A correction to the brief I was given, first.** The premise "a builder is forbidden to compile (no SDK in its sandbox)" does not match the attachments. ENVIRONMENT.md's "What can be proven where" table marks *compiles, lint, unit tests* as ✅ in the sandbox, and STATE.md's P0 evidence is a sandbox build log (`BUILD SUCCESSFUL`, 208 tasks, APK 16,458,558 bytes). So compilation **is** verifiable by agents — it is in fact the only thing that is. That makes the real hole narrower and worse: the one check the process relies on is a check the builder performs on its own work, and the process has no mechanism for the checks that *cannot* be automated.

### 23. `BLOCKED` is a legal verdict with no legal destination — `blocker`
**Affects:** AGENTS.md tester verdict list, orchestrator responsibilities (lines 38–41), supervisor options.
**What is wrong:** the tester may return `BLOCKED` ("you could not test it, and here is exactly why") and is *encouraged* to, since ENVIRONMENT.md says most of this app cannot be tested in the sandbox. The orchestrator's routing table has three branches: FAIL → builder, PASS → supervisor, and nothing else. There is no BLOCKED branch. So the first hardware-dependent task in P1 produces a verdict the process cannot consume: the orchestrator either (a) loops, (b) re-dispatches to a builder who cannot help, or (c) quietly treats BLOCKED as PASS. Option (c) is what STATE.md shows happening at P0. Every camera criterion in the plan will hit this.
**Repair:** add the branch, in writing: `BLOCKED → orchestrator classifies as (i) ENV-BLOCKED (needs hardware) → move the criterion to the PENDING-HW lane with an owner and a device session date; or (ii) TEST-BLOCKED (test itself can't be written) → escalate to human immediately, because that means the criterion is unmeasurable, which is a plan defect, not a code defect`. The second branch is the valuable one: it turns every unmeasurable criterion into a filed plan defect on first contact instead of a silent pass.

### 24. The builder writes the tests that grade it, and the tester may not write tests into the repo — `major`
**Affects:** AGENTS.md builder "Done means" vs tester "What you must not do" / "What you may do".
**What is wrong:** the builder must satisfy "Unit tests exist for any pure logic you added, and they pass". The tester "must not modify project source" and may write files "under `/tmp` only". So every durable test in the repository is authored by the party being graded, while the independent party's tests are deleted at the end of the round. The §9 testing strategy (solver table tests, recipe fuzz, golden images, Compose UI tests) therefore has no author other than the builder. This is the mechanism by which "no agent marks its own work as passing" becomes true in letter and false in effect: the builder's own tests are the acceptance evidence, and the tester's independent tests leave no trace for the next phase to regress against.
**Repair:** split the write scope, not the principle: give the tester a **test-only** write scope — `**/src/test/**`, `**/src/androidTest/**`, `docs/findings/` — and keep it out of `src/main/**` entirely. The invariant becomes "a tester never modifies production code", which is the rule that actually matters, and it stops the regression suite from being disposable. Add to the supervisor audit: "does the diff under `src/test` contain at least one test that fails against the previous commit?" (that is a real mutation check).

### 25. Tester step 2 as written is not executable — `major`
**Affects:** AGENTS.md tester brief, item 2.
**What is wrong:** the tester is told to "check that by deliberately breaking the code in a scratch copy and confirming your test goes red" while also being restricted to `/tmp`. A Gradle test in `/tmp` cannot see `:coach`'s source set without editing `build.gradle.kts` (which is project source, which the tester may not modify). So the one instruction that would make the tester's test trustworthy requires the one action the tester is forbidden.
**Repair:** make the mechanism explicit: "`cp -a <repo> /tmp/mut-<id>` then `git apply` a one-line mutation inside the copy, run `tools/verify.sh :<module>` there, confirm red, discard the copy." State that the copy is outside the project and does not count as modifying source. Without that sentence the tester will either skip the check or fudge it.

### 26. The supervisor is dispatched per task but briefed per phase — `major`
**Affects:** AGENTS.md orchestrator ("On tester PASS: dispatch the supervisor") vs supervisor brief ("**Phase under audit:** <P0..P9>", returns `PHASE GREEN/AMBER/RED`).
**What is wrong:** the orchestrator dispatches a supervisor after **every** task's tester PASS, but the supervisor's brief, inputs and return values are all phase-scoped. Either the supervisor re-audits a whole phase after each task (in which case "walk the phase's exit criteria one by one" is mostly GAP for most of the phase, and PHASE RED is the correct answer almost always, so the orchestrator will learn to ignore it), or it audits one task while emitting a phase verdict (in which case `PHASE GREEN` can be emitted by a supervisor that has seen one task). Both corrupt the meaning of the only verdict that gates advancement.
**Repair:** two distinct instruments with distinct names: `TASK VERDICT` (per task: accept / reject / escalate) dispatched after each tester PASS; and `PHASE AUDIT` (per phase: the criteria table + GREEN/AMBER/RED) dispatched **once**, when the orchestrator believes the phase is complete. The phase audit's input must include the complete list of criterion IDs from the plan, and its output must be unable to say GREEN while any ID is unaccounted for.

### 27. "Max 2 rounds, then escalate" is undefined at both ends — `major`
**Affects:** AGENTS.md line 39.
**What is wrong:** (a) "round" is undefined — one builder→tester cycle per task, or per finding? A task with 9 findings can consume its 2 rounds on findings 1–2. (b) There is no cap at phase level, so 20 tasks × 2 rounds can still be 40 cycles of thrash. (c) Escalation "to the human" has no SLA, no queue, and no stated fallback, in a process whose whole point is to run without the human. (d) Critically: escalation is the *only* path out of a FAIL loop, and the human is also the only actor who can clear any `BLOCKED` item — so the human is a single point of failure that the process treats as an exception handler.
**Repair:** define the round as "one builder attempt at the full finding list". Cap at 2 per task and **6 per phase**, with the phase cap triggering a plan review rather than a retry (six failures in a phase means the criterion or the brief is wrong, not the code). Give escalation a written shape: a `docs/escalations/<id>.md` with the blocking question, the options, the cost of each, and a default that the orchestrator will take after 48 h. Make the human's hardware role explicit (see 1) rather than an emergency exit.

### 28. Nobody builds the app — only the modules — `major`
**Affects:** AGENTS.md builder "Done means: `./gradlew :<module>:assembleDebug`"; P0 criterion 1; §3 CI.
**What is wrong:** the per-task done-definition is a **single-module** build. Ten modules can each assemble green while `:app` does not assemble — mismatched Hilt components, duplicate resources, manifest merges, a dependency arrow that violates §4's map. Nothing in AGENTS.md requires `:app:assembleDebug`, and nothing requires the full `test` task rather than the module's own tests. Also, the brief's command is known-broken in the agent environment: ENVIRONMENT.md records that `./gradlew` fails in the sandbox (wrapper URL probe blocked by proxy, PKIX failure on `services.gradle.org`), that `$SIGHTLINE_GRADLE` must be used with `--no-daemon` and an out-of-repo `GRADLE_USER_HOME`, and that `tools/verify.sh` exists precisely to abstract this. A builder following the brief verbatim runs a command documented as failing.
**Repair:** (a) change the done-definition to `tools/verify.sh :app` — assemble **plus** `testDebugUnitTest` plus lint, whole app, and paste the tail; (b) add "`./gradlew :app:assembleDebug` and the full `testDebugUnitTest` green" as a **supervisor** per-phase check, so module-level greenness can never masquerade as app-level greenness; (c) make the CI workflow on push the arbiter of record — it is the one check no agent can fake and it is already in P0's scope.

---

## G. Scope

### 29. `calibration` is in scope, in the schema, and assigned to no phase — `major`
**Affects:** §2.2 Color row ("HSL mixer (8 bands), colour grading, curves, **calibration**"), §6 (`"calibration": {"redPrimary":0,...}`), P2 pass library, P3 tool list.
**What is wrong:** calibration appears in the parity table and in the recipe schema, but P2's pass library enumerates 15 passes and calibration is not among them, and P3's tools are "Looks, Light, Color (HSL + curves + grading), Effects" — no calibration UI. So a schema field exists that no renderer reads and no UI writes. It is a dead field in the document that §6 calls "**the** source of truth", and a parity row that will be claimed as done because it is in the table.
**Repair:** decide and record: either (a) drop calibration from §2.2 and §6 for v1 and note it in §2.4; or (b) add a `CalibrationPass` to P2's pass list, three sliders to P3, and one exit criterion ("moving redPrimary by +20 shifts the mean a\* of a saturated-red test patch by ≥3 units"). Silence is the one option that produces a false parity claim.

### 30. The film looks themselves have no author — `major`
**Affects:** §2.2 Film looks ("N1600, P400, RELIC, MONO + ours"), P2 (`tools/lutgen`, `.cube`), §9 golden images, §11.5.
**What is wrong:** the plan costs the LUT *engine* (P2: parser, 3D texture, tetrahedral interpolation) and the LUT *generator* (`tools/lutgen`), but nothing in any phase produces the four named looks. A `.cube` file is a colour decision, not a code artefact: it needs reference images, a target response curve, per-look parameter sets ("per-look parameter set" is all §2.2 says), and someone to judge whether P400 looks like P400. This is the app's visible product surface and it is unowned, unbudgeted, and it is the input to the golden-image baselines that P2's exit criteria depend on.
**Repair:** add an explicit sub-task to P2 (or a small P2.5): "author 4 looks: for each, a `.cube` from `tools/lutgen`, a parameter-set JSON, a reference 'before' image and an approved 'after' image committed as the golden baseline, plus one paragraph on intent". Give it 1.5–2 dev-weeks of its own (see finding 37) and make "4 golden baselines approved" a P2 criterion — which also makes the shader regression suite exist.

### 31. The overlay texture assets (leaks, scratches, dust) are named but never produced or licensed — `major`
**Affects:** §2.2 Effects ("Multi-pass shader chain + **seeded overlay textures**"), §6 (`"leak": {"id":"leak_03"}`), §14.2 ("overlay textures all need provenance"), P2 build list.
**What is wrong:** P2 lists "light leak (texture screen blend), scratches, dust" as passes and the recipe references `leak_03` by id, so a texture set must exist — but no phase creates it, no source is named, and §14.2 requires provenance in `docs/ASSETS.md` for a file set that has no producer. §11.12 makes the provenance file a "if this is missing, it failed" item. This is real, unbudgeted content work (acquiring or generating 10+ leak plates, scratches, dust maps at export resolution) sitting behind a schema id.
**Repair:** assign to P2 with an explicit line: "generate N=12 overlay textures procedurally (numpy/ImageMagick, committed with generator scripts) or source them under CC0, record each in `docs/ASSETS.md`, and pin each by id + SHA-256 so a recipe's `leak_03` is reproducible." Add a criterion: "every texture id referenced by any recipe resolves to a file whose SHA-256 matches `docs/ASSETS.md`."

### 32. The golden-image harness is the plan's highest-value test and no phase builds it — `major`
**Affects:** §9 ("**The golden-image harness is the highest-value test you will write**"), P2 criterion 3, §11.5, ENVIRONMENT.md (GL context ⚠️ not available in sandbox).
**What is wrong:** P2's parity criterion and §11.5's "golden-image tests before you ship a second look" both depend on a harness that appears in no phase's Build list and no file list. It is also the one test in §9 that the declared environment cannot run (no GL context in the sandbox). So the plan's stated highest-value verification has neither an author nor a place to run.
**Repair:** (a) add `tools/goldenh/` to P2's files with a criterion "harness renders a fixed input through a fixed recipe and compares to a committed baseline; deliberately perturbing one uniform by 1/255 fails the test"; (b) resolve the environment by running the harness on a software GL path (`swiftshader`/`libgl1-mesa` with EGL surfaceless) or on GitHub Actions with an `xvfb` + Mesa job — either makes it agent-verifiable and is worth a day of P0 work, because it converts P2 from a zero-verifiable phase into a mostly-verifiable one.

### 33. `:feature-onboarding` is declared as a module and built by nobody — `minor`
**Affects:** §4 module map, §8 layout, P8 ("first-run walkthrough of ✦").
**What is wrong:** the module exists in two structural diagrams but no phase's Build list or Files list contains it; P8 has a single bullet. An agent sequencing from the plan will create the Gradle module in P0 (it is in the layout) and then never fill it, and P8's 15-second full-loop criterion implicitly excludes onboarding.
**Repair:** either delete the module from §4/§8 and put the walkthrough inside `:feature-camera` as a P8 item, or add it to P8's Build and Files with one criterion ("first launch shows the ✦ explanation once; second launch does not; dismissible by hardware back").

### 34. The 200-pose commitment is quietly reduced to 60 in the risk register — `major`
**Affects:** §2.1 ("Poses | **200+** silhouettes"), P7 goal and criteria ("200 assets load", "200 PNGs"), §12 risk row ("ship 60 in v1 if needed").
**What is wrong:** the parity checklist promises 200+, P7's gate requires 200, and the mitigation in the risk register pre-authorises shipping 60 — a 70% scope cut recorded as a *mitigation*, not as a scope decision, and not reflected in §2.4 (the "contract"). Whichever way it lands, either P7's gate is unreachable or the parity claim is false, and the ledger will record one while the product does the other.
**Repair:** move the decision into §2.4 explicitly: "v1 ships ≥60 poses across 6 categories; 200 is a v1.x target." Then change P7's criterion to "60 assets, ≥8 per category" and delete the "200" from §2.1 with a footnote. If 200 stays, then P7's estimate must change (finding 37) — 200 rigged, rendered and hand-checked silhouettes is not a 3-week phase.

### 35. There is no release phase, and the release is not free — `major`
**Affects:** §13 (ends at P9), §14.1 ("Before publishing, re-check the Play Store"), §0/§5 ("Zero budget").
**What is wrong:** the plan ends at "Hardening". Everything between a green P9 and an app a stranger can install is unassigned: signing key + keystore custody, `release` build type config and minification rules (R8 will break reflection-based Hilt/Room/Compose paths if untested), a Play listing with screenshots, a privacy policy and Data Safety declaration for a camera+photos app, content rating, and the closed-testing tail. That tail is calendar time, not dev time: a personal Play Console account created after 13 November 2023 must run a closed test with **at least 12 testers opted in continuously for 14 days** before it can apply for production access, and review after applying typically takes up to 7 days. So the real path to "available on Play" carries a **~3-week calendar floor that no phase accounts for**, and "Zero budget" is contradicted by the one-off developer registration fee (not stated in any attachment — the plan never mentions it, which is itself the defect).
**Repair:** add **P10 — Release** (1.5 dev-weeks + 3 calendar weeks): signed release build, R8 rules verified with a full manual smoke on `F1`, store listing, privacy policy + Data Safety, closed test opened at the *start* of P9 (not after it) so the 14-day clock runs in parallel with hardening, and production application filed. Add to §2.4: "developer registration fee and closed-test calendar tail are accepted costs." If the account is an organisation account the 12-tester requirement does not apply — that is a decision the plan should record rather than inherit.

---

## H. The estimate

### 36. The two-dev figure is arithmetically unsupported and contradicts the plan's own ordering rationale — `major`
**Affects:** §13.
**What is wrong:** three separate problems.
1. **Arithmetic.** 26 weeks total. The two parallelisations offered are P2∥P3 (4 and 3 weeks) and P6∥P7 (5 and 3). Each pair saves at most the shorter member: 3 + 3 = **6 weeks**, giving **20**, not 15–16. Reaching 15.5 requires ~10.5 weeks of overlap that the plan never describes (P4∥P5? P8∥P9? P1∥P2, which is impossible since P2's renderer needs P1's captures as test input).
2. **Both parallelisations are forbidden by the plan's own rationale.** §4.1: "**P2 before P3** — the editor UI is a skin over the render graph. Building sliders before the graph exists means rebuilding them." Running P2 and P3 concurrently is exactly the thing that sentence exists to prevent. And "**P6 before P7** — poses reuse the person-bbox detection from the coach": P7's overlay needs P6's detector, so P7 cannot start in parallel with the phase that produces its input — only the *asset production* half of P7 can, which is a different claim from "P6∥P7".
3. **Units.** "Dev-weeks (on-device work by a human)" and "sessions with me (code generation, unbuilt)" are not convertible and no conversion is offered. STATE.md shows P0 was actually executed by agents, and records no session count, so the session unit has no calibration data at all.
**Repair:** restate honestly: solo 26 (as an unvalidated lower bound); two devs **20–22**, with the only defensible overlaps being "P7 asset rendering ∥ P6 code" and "P9 device matrix ∥ P8 polish". Delete the 15–16 figure or attach the phase-by-phase overlap table that produces it.

### 37. Per-phase optimism, and whole categories of work missing from the table — `major`
**What is wrong.** The estimate is plausible for the parts that are pure engineering and optimistic wherever the plan itself flags an unknown-unknown. Point by point:
- **P2 Render engine, 4 weeks.** Fifteen shader passes with correct linear-light behaviour, tetrahedral LUT interpolation, monotone-cubic curve LUTs, a tiled exporter that respects `GL_MAX_TEXTURE_SIZE`, deterministic seeding, *plus* the golden-image harness (finding 32), *plus* four authored looks (finding 30) and twelve overlay textures (finding 31). Realistic: **7–9 weeks**. The plan's own §9 calls the harness "the highest-value test you will write" — it is not in the 4 weeks.
- **P6 Coach, 5 weeks.** Solver + detector + tracker + auto-scan scoring on 8 criteria + armed state + 60-scene evaluation + 3-rater blind study + thermal and battery validation, at the quality bar the plan sets ("the wedge", "never lie"). This is the novel part of the product and the part with no reference implementation to copy. Realistic: **8–10 weeks**. The 3-rater blind study alone, done properly, is 3–4 days of calendar.
- **P1 Camera core, 3 weeks.** RAW across OEMs, manual controls behind `Camera2Interop`, the AE-mode ordering trap, lens switching, selfie mirroring, capability gating, *plus* the new ImageAnalysis triple-bind and coordinate-transform work (finding 17), across 5 matrix devices not 3. Realistic: **4–5 weeks**.
- **P7 Poses, 3 weeks.** Rigging a base mesh, a Mixamo→Blender→PNG pipeline, 200 (or 60) silhouettes with anchors and licences, plus the live overlay, plus alignment validation. Realistic: **4–5 weeks** at 60 assets, more at 200.
- **P0 Foundations, 1 week.** Already falsified by STATE.md: four toolchain failures had to be solved (JVM malloc, Gradle proxy, PKIX, wrapper URL probe) before a build existed, and the plan's version pins were wrong (CameraX 1.5.x in the plan vs 1.7.0 recorded; a `compileSdk 37` ceiling discovered). That is a week of work nobody costed, and the probe now needs 5 phones not 3.
- **Missing entirely from the table:** hardware verification for the ~31 of 39 criteria that need a phone (a 2-week pass at P9 assumes the phones are in hand and the flows are scripted); the 60-image/20-clip scene corpus; the look and texture authoring; `docs/recipe.md` + `docs/guidance.md` as real specs; and P10 Release (finding 35).
- **The unknown-unknowns get no multiplier.** Shaders, RAW and guidance are each flagged in §12 as Medium/High or High/High, and each is costed at its median outcome. A plan with three High-impact unknowns and no contingency is an estimate of the best case.
**Repair:** publish a range, not a point, and add the missing lines:

| | Plan | Audited low | Audited high |
|---|---|---|---|
| P0 | 1 | 1.5 | 2 |
| P1 | 3 | 4 | 5 |
| P2 | 4 | 7 | 9 |
| P3 | 3 | 3 | 4 |
| P4 | 1.5 | 1.5 | 2 |
| P5 | 2 | 2.5 | 3 |
| P6 | 5 | 8 | 10 |
| P7 | 3 | 4 | 5 |
| P8 | 1.5 | 2 | 2.5 |
| P9 | 2 | 2.5 | 3 |
| **P10 Release (new)** | — | 1.5 | 2 |
| **Subtotal** | **26** | **38** | **47** |
| Contingency for 3 High unknowns (15–20%) | — | 6 | 9 |
| **Total solo** | 26 | **44** | **56** |
| **Two devs** (6–8 weeks of legal overlap) | 15–16 | **33** | **42** |

Plus **3 calendar weeks** for the Play closed-test tail. The single largest driver is P6 (8–10 vs 5) and the second is P2 (7–9 vs 4) — i.e. the estimate is most wrong exactly on the two phases the plan calls the wedge and the other spine.

---

## I. Missing canonical specs

### 38. `docs/recipe.md` and `docs/guidance.md` are not provided, and §7 is not implementable as written — `blocker`
**Affects:** §8 (both files declared canonical), §6, §7, P2, P3, P6, AGENTS.md (builder brief pastes plan sections as context).
**What is wrong:** neither file is in the attached set. What exists is §6 (a 30-line `jsonc` sketch) and §7 (a 30-line rule list). §7 is the more dangerous of the two, because §7 is the thing the product is judged on, and it does not close. Concrete gaps and contradictions, all verifiable against the text:
1. **The verb set and the rules disagree.** P6 item 1 declares a closed verb set of 13 verbs that includes `TILT_UP` and `TILT_DOWN`. §7's selection rules (1–7) emit `REDUCE_EXPOSURE`, `LEVEL_HORIZON`, `ZOOM_IN/OUT`, `STEP_CLOSER/BACK`, `MOVE_LEFT/RIGHT`, `MOVE_UP/DOWN`, `HOLD_STILL`, `ALIGNED`. So **`TILT_UP`/`TILT_DOWN` are never emitted by any rule** (two of thirteen verbs are dead), and **`REDUCE_EXPOSURE` is emitted but is not in the closed set** (one verb is unlisted). A closed verb set that the rules violate is not closed.
2. **`REDUCE_EXPOSURE` is a fourth kind of instruction** — it changes camera parameters, not the user's position — and it has no hysteresis, no cooldown and no defined exit. Rule 1 also has no counterpart for `clippedLo > 0.05` (the inputs declare `clippedLo` and nothing consumes it).
3. **No rule for `S` absent.** Detection will drop frames on real devices (P6 item 3 exists precisely because of that). §7 defines behaviour only when `S` exists. The most common real state — no subject detected — has undefined output.
4. **`ALIGNED` is double-gated and the gates disagree.** Rule 7: "if held for ≥5 frames → ALIGNED". Stability rules: "`ALIGNED` requires 5 consecutive aligned frames; losing it requires 3 bad frames." What "held" means in rule 7 versus "consecutive aligned frames" in the stability rules is ambiguous — and hysteresis with an asymmetric enter/exit (5/3) must be specified as a state machine, not as two prose sentences.
5. **`HOLD_STILL` is emitted while not aligned.** Rule 7's `else` branch covers `|dx| ≤ 0.07` **and** `|dy| ≤ 0.07` — a 0.069 offset is "hold still", which is a false instruction at the exact moment the user is a hair off. And it is the same verb used for "you are aligned, don't move", so one string carries two meanings.
6. **`scale` uses heights only.** `scale = T.h / S.h` ignores aspect: a 1:1 target and a 9:16 target with the same height require different zoom. The four aspect ratios are a §2.1 feature and the solver does not see them.
7. **The coordinate transform — which the plan itself calls "the #1 source of 'it tells me to go the wrong way'" — is nowhere written.** §7 declares its inputs "normalised 0–1, origin top-left" and never says how a camera-space bbox becomes a normalised, screen-oriented, un-mirrored rect. P6's trap says "Write the transform once, test it, never inline it" — but the transform is not in §7, so there is nothing to write once.
8. **Per-verb thresholds are promised and mostly absent.** P6 item 1 says "per-verb thresholds"; §7 gives exactly three numbers (0.05 clipping, 1.5°, 1.25/0.80 scale, 0.07 offset). Nothing for `TILT_*`, `STEP_CLOSER` vs `ZOOM_IN` selection, `LEVEL_HORIZON` exit, or the EMA's effect on the thresholds (does the threshold apply before or after EMA? unspecified, and it changes the result).
9. **`docs/recipe.md` gaps**: no units or ranges for any control (is `exposure: 0.15` EV? a −1..1 normalised value? the renderer needs to know), no definition of the 8 HSL bands (named red/orange/yellow/green/aqua/blue/purple/magenta with no hue windows — "Per-band hue windows" in §2.2 is the only hint), no `cues`/coach block despite §4 claiming the coach records metadata into it (finding 14), `calibration` with no renderer (finding 29), and no migration example despite "a migration function per hop".
**What breaks, concretely:** P6 is the phase with the least code and the most specification, and it is being handed a spec that (i) has two dead verbs and one unlisted verb, (ii) has no defined behaviour when detection fails, (iii) omits the transform the plan names as the top bug source, and (iv) has no per-verb thresholds. Its builder will invent all four, and the tester cannot write a failing test against a spec that does not say what correct is — so the tester will return BLOCKED, and the orchestrator has no BLOCKED branch (finding 23). The wedge phase therefore cannot be verified even in principle, which is the worst property a phase can have. P2/P3 have the milder version of the same problem: uniform names and units will be invented twice and reconciled by renaming.
**Repair:** make both documents **P0 deliverables with their own criteria**, written before any code that consumes them:
- `docs/guidance.md`: the verb set as a **closed enum** (delete `TILT_*` or add the rules that emit them; add `REDUCE_EXPOSURE` to the enum with its own cooldown and exit condition); the **state machine** as a transition table (state × condition → state, with enter/exit counts); thresholds **after** EMA, with the EMA constant and its warm-up; behaviour for `S == null` (a named `SEARCHING` state that is neither `HOLD_STILL` nor `ALIGNED`); `scale` recomputed on the target aspect; and the camera→screen transform as pseudocode plus the 32-case truth table from finding 17(b).
- `docs/recipe.md`: every field with type, unit, range, default, and the shader uniform it maps to; the 8 HSL band hue windows in degrees; a worked v1→v2 migration.
- Criterion for both: "a JVM test suite exists that executes every row of the transition table and asserts the emitted verb, and a JSON-Schema validation test rejects a recipe with an out-of-range value" — both runnable in the sandbox, which is the point.

---

## Phase gate measurability

| Phase | Gate measurable today? | Why |
|---|---|---|
| **P0** Foundations | **partly** | `assembleDebug` and tokens are measurable; the ≥3-phone criterion is undefined (which phones?) and unsatisfiable in the sandbox, and "trademark search done" has no artefact. |
| **P1** Camera core | **partly** | 4 of 5 are countable on hardware (50-shot burst, orientation, RAW on `F1`, rotation/backgrounding), but "the flagship" is undefined and "visibly changes exposure" is a judgement. 0 of 5 provable in the sandbox. |
| **P2** Render engine | **no** | "small threshold" undefined; "no visible banding" is a proxy that does not prove linear space; "30 fps preview" is a category error at 12 MP on an undefined device; the harness that would measure it exists in no phase and cannot run in the sandbox. 0 of 4 provable there. |
| **P3** Develop UI | **no** | "within one frame" undefined; "byte-identically" contradicts §6's defaults rule; two criteria need P5's persistence, which is two phases later. |
| **P4** Finish | **no** | "correctly" is the whole of criterion 1, and it is the geometry that must be checked; "degrades to a shorter line" is measurable but has no stated input cases. |
| **P5** Library | **partly** | delete-no-orphans and the permission paths are testable; "without memory growth" has no baseline or threshold; "opens in Google Photos / Instagram / a desktop viewer" is manual, third-party, and not reproducible. |
| **P6** Coach | **no** | "feel decisive", "never jittery", "never obviously wrong", "past warm" — four adjectives carrying the phase; no scene corpus, no rater protocol, no convergence definition. The solver itself *could* be 100% measurable (pure function, §9) but the criteria as written do not ask for that. |
| **P7** Poses | **partly** | "200 assets" and "documented licence" are countable; "without jank" and "within a head-width at 2 m" are not; the 200-vs-60 conflict is unresolved. |
| **P8** Integration | **partly** | "no dead ends" is automatable; "sensible label" is not; the 15-second loop has no stated measurement or start/end points. |
| **P9** Hardening | **partly** | "zero crashes" and "no ANR" become measurable the moment the matrix is defined — which it is not — and every number needs a device. |
| **P10** Release | **absent** | No phase exists for signing, R8, listing, Data Safety, or the 14-day closed-test tail. |

**Totals:** 39 exit criteria. Roughly **8** can be judged without a camera/GPU/sensor (P0 ×2, P3 ×2, P4 ×1, P5 ×1, P7 ×1, P8 ×1). **31** require hardware. **4 phases** (P1, P2, P6, P9) have zero criteria provable in the declared agent environment.

---

## The single most dangerous defect

**The gate system is unsatisfiable in the environment the project actually runs in, and the ledger shows it has already been talked around rather than fixed.**

Everything else on this list is repairable with a sentence or a number. This one is structural, and it compounds. AGENTS.md's Gate rule requires *every* exit criterion to carry a passing check; ENVIRONMENT.md states that camera, GPU, sensor, thermal and gesture behaviour cannot be checked at all; 31 of 39 criteria fall in that category. So the plan defines a process that can never legally advance past P0 — and STATE.md shows what happens next: P0 is recorded as **🟢 green and AMBER at the same time**, P1 is opened in violation of Invariant 1, and the note reads "P1 proceeds with the understanding that every camera behaviour in P1 is compile-verified only." That sentence is the defect in one line: the plan's own standard has been replaced by an understanding.

Why this is worse than any individual bad criterion: it is the mechanism that makes all the others invisible. An unmeasurable criterion in a working gate system gets caught the first time a tester tries to grade it. In *this* system it cannot be caught, because the honest answer (`BLOCKED`) has no route through the orchestrator, the phase verdict has an AMBER escape hatch that the supervisor can award unilaterally, and the ledger is written by the one agent that "does not run tests itself". The result is a project that will produce a green board, a large codebase, and no evidence — and the first real evidence will arrive when a human runs it on a phone, at which point P1 through P7 have all been "closed" and the cost of discovery is the whole build.

The repair is small and it is the one thing to do before any more money or time goes in: **split every gate into a code lane and a hardware lane (finding 1), give `BLOCKED` a legal destination (finding 23), define the device matrix so the hardware lane has a referent (finding 22), and stop letting a phase be recorded as green while any criterion is BLOCKED (finding 2).** Do those four and the rest of this audit becomes a normal list of specifications to tighten. Skip them and none of the rest will be noticed.
