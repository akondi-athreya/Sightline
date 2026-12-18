# Sightline `:coach` Guidance Solver — Independent QA Report

**Verdict: FAIL** (5 major / 1 blocker). The code compiles and the 21-test suite is genuinely green on both
Kotlin 2.1.0 and 2.5.0, and all seven requested mutations are killed. The suite is not toothless — it is
*narrow*. Independent probing found a blocker in the single most common real-world event (the detector losing
the subject) plus four majors, none of which the suite can see.

Toolchain actually used: **Temurin JDK 17.0.13+11**, **kotlinc-jvm 2.1.0** and **kotlinc-jvm 2.5.0**
(the project's declared target), junit 4.13.2 + hamcrest-core 1.3 from repo.maven.apache.org.
Nothing under `/scratch/input` was modified; all work was done in `/tmp/qa`.

---

## 1. Compile

```
kotlinc -jvm-target 17 -d out/main Geometry.kt GuidanceVerb.kt GuidanceState.kt GuidanceSolver.kt
```
- kotlinc-jvm 2.1.0 → **clean, zero errors, zero warnings**
- kotlinc-jvm 2.5.0 → **clean, zero errors, zero warnings**

The builder's claim ("compiled clean against Kotlin 2.1.0") is **confirmed**, and it also compiles clean
against 2.5.0, which is what the project actually targets. No `-language-version` / `-api-version` flags were
needed.

## 2. Existing suite

```
TESTS_RUN=21 FAILURES=0 IGNORED=0        (kotlinc 2.1.0)
TESTS_RUN=21 FAILURES=0 IGNORED=0        (kotlinc 2.5.0)
```
21 `@Test` methods in the file, 21 executed, 0 ignored, 0 failures. The "21 tests green" claim is **confirmed**
on both compilers.

## 3. Mutation testing — the seven required mutations

All seven killed, on **both** compilers (identical results).

| # | Mutation | Result | Tests that failed |
|---|---|---|---|
| M1 | invert horizontal sign (MOVE_RIGHT↔MOVE_LEFT) | **KILLED** 8 failures | subjectLeftOfTargetEmitsMoveRight, subjectRightOfTargetEmitsMoveLeft, rollWinsOverAPositionError, aSingleJitteryFrameDoesNotChangeTheEmittedVerb, aPersistentChangeDoesEventuallyReplaceTheVerb, alignedExitsOnlyAfterThreeBadFrames, changedThisFrameIsTrueOnlyOnARealTransition, resetRestoresTheInitialState |
| M2 | invert vertical sign (MOVE_UP↔MOVE_DOWN) | **KILLED** 1 | subjectAboveTargetEmitsMoveDownAndBelowEmitsMoveUp |
| M3 | EMA disabled (`EMA_ALPHA = 1.0f`) | **KILLED** 1 | smoothingHoldsAConstantRectExactlyAndOnlyPartWayOnAStep |
| M4 | persistence window → 0 ms | **KILLED** 1 | aPersistentChangeDoesEventuallyReplaceTheVerb |
| M5 | ALIGNED enters at 4 frames | **KILLED** 3 | alignedArrivesOnTheFifthFrameAndNotBefore, alignedStreakRestartsWhenASingleBadFrameInterruptsIt, resetRestoresTheInitialState |
| M6 | ALIGNED exits after 5 bad frames | **KILLED** 1 | alignedExitsOnlyAfterThreeBadFrames |
| M7 | divide-by-zero guard disabled | **KILLED** 1 | zeroAreaSubjectHoldsStillAndNeverDividesByZero |

Vertical-sign (M2), EMA (M3) and persistence (M4) are each pinned by **exactly one** test — thin, but real.

## 3b. Extra mutations — where the suite is blind

| # | Mutation | Result |
|---|---|---|
| S1 | `POSITION_TOLERANCE 0.07 → 0.05` | **SURVIVED** |
| S2 | `ROLL_LIMIT_DEGREES 1.5 → 2.0` | **SURVIVED** |
| S3 | `CLIP_SHADOW_LIMIT 0.20 → 0.15` | **SURVIVED** |
| S4 | `SCALE_IN_LIMIT 1.25 → 1.30` | **SURVIVED** |
| S5 | `SCALE_OUT_LIMIT 0.80 → 0.55` | KILLED |
| S6 | remove `badStreak = 0` on a good frame | **SURVIVED** |
| S7 | guard no longer clears smoothing history | **SURVIVED** |
| S8 | `changed = lastEmitted != null && verb != lastEmitted` | KILLED |
| S9 | `>= VERB_PERSIST_MS` → `> VERB_PERSIST_MS` | KILLED |
| S10 | shadows rule checked before highlights | KILLED |
| S11 | **guard checks the RAW rect instead of the smoothed rect (= the fix for F1)** | **SURVIVED** |

S11 is the important one: the suite cannot distinguish the shipped (broken) guard from the correct one.
Every threshold except the highlight one can be moved without a single test noticing.

## 4. The sign-convention contradiction — adjudicated

**The code implements subject-travel semantics. `MOVE_RIGHT` means "the subject must travel right inside the
frame", which physically means "pan the phone LEFT".** Proven by closed-loop simulation (`Probe3/Probe4`),
subject fixed in the world at cx = 0.2, target cx = 0.5, one verb applied per frame:

| pan step/frame | Naive UI (phone moves *toward* the verb) | Subject-travel UI (phone pans opposite) |
|---|---|---|
| 0.005 | cx → **-0.400**, final MOVE_RIGHT | cx → 0.460, final **ALIGNED** |
| 0.010 | cx → **-1.000**, final MOVE_RIGHT | cx → 0.490, final **ALIGNED** |
| 0.020 | cx → **-2.200**, final MOVE_RIGHT | cx → 0.560, final **ALIGNED** |
| 0.050 | cx → -5.800, final MOVE_RIGHT | cx → 0.800 (overshoots, then corrects) |
| 0.100 | cx → -11.800, final MOVE_RIGHT | limit-cycles |

The naive interpretation diverges monotonically at every speed (initial error 0.300 → 4.300 after 40 frames
at step 0.1). The subject-travel interpretation converges to ALIGNED. So:

- `deltaCx = target.cx - subject.cx` (GuidanceSolver.kt:145) is implemented as documented; positive deltaCx =
  subject left of target = `MOVE_RIGHT` (GuidanceSolver.kt:284-289).
- **The emitted verb names the direction the SUBJECT must travel, not the direction the user must move the
  phone.** Behind `MOVE_RIGHT` the physical action is "pan left"; behind `MOVE_DOWN` (subject above target,
  because y grows downwards) it is "tilt up".
- **A naive UI would render it wrong.** Both obvious implementations — an arrow drawn from `deltaCx`
  (positive → arrow points right) and a label "Move right" — agree with each other and with the verb, and
  both are *wrong as a phone-motion cue*. That is the failure mode this distinction was meant to prevent: the
  user pans right, the subject slides further left, the error grows, and the arrow keeps saying right.
- Only correct if the UI renders it as a **subject-slide** cue ("slide the subject right" / an arrow over the
  subject box), or translates it into phone motion before display ("pan left"). The enum's own KDoc
  (GuidanceVerb.kt:12-16, 20-30) says the verb is "the same direction the framing has to shift", which is
  the opposite of what the code's class KDoc (GuidanceSolver.kt:57-63) says and the opposite of physics —
  see F10.

## 5. Edge cases

| Case | Observed | Correct? |
|---|---|---|
| Subject entirely outside target (cx 2.5) | MOVE_LEFT, dCx -2.0, no clamping | OK |
| Subject == target | HOLD_STILL frame 1, ALIGNED on frame 5 | matches spec |
| Target zero **width** | HOLD_STILL, dCx 0.0 — no target validation | F4 |
| Target zero **height** | **ZOOM_OUT**, scaleRatio 0.0 | F4 (bad) |
| Target fully degenerate (0,0,0,0) | **ZOOM_OUT**, dCx -0.5 | F4 (bad) |
| Negative coordinates | works, ZOOM_IN + dCx 0.8 | OK |
| Coordinates > 1.0 | works, ZOOM_IN, scale 8.0 | OK |
| NaN in subject | guard fires, HOLD_STILL, scale 1.0 | OK |
| NaN in **target.cx** | HOLD_STILL but **dCx = NaN** leaked into state | F3 (bad) |
| NaN in **target.height** | HOLD_STILL but **scaleRatio = NaN** | F3 (bad) |
| NaN roll / highlights / shadows | all silently pass; verb MOVE_RIGHT | F3 (bad) |
| Subject width = +Inf | **isValid() true**; dCx = -Infinity emitted, MOVE_LEFT | F3 (bad) |
| Subject larger than frame | ZOOM_OUT / STEP_BACK, scale 0.2 | OK |
| 20 identical frames | converges, one verb, no oscillation | OK |
| ±0.001 jitter around tolerance | converges; latches ALIGNED while dCx oscillates across 0.07 | by design (hysteresis) |
| Clock frozen (same value every call) | **verb frozen forever**, no correction ever emitted | F5 (bad) |
| Clock goes backwards | pending candidate **never** promoted until the wall clock catches up | F5 (bad) |
| Clock jumps forward 400 ms | one candidate sighting + one repeat = promoted | acceptable |
| **Detector loses subject mid-stream (zero-area box)** | guard **never fires in 400 frames**; ghost box; verb stuck at **ZOOM_IN**, scaleRatio **4,473,924** | **F1 (blocker)** |
| Lost subject whose zero box sits at a different centre | guard fires at frame **38** (1.27 s), then HOLD_STILL ("nothing to correct") | F1 |

## 6. Hysteresis truth table (built from the code, not the comments)

State: `smoothed, lastEmitted, pendingVerb, pendingSinceMs, alignedStreak, badStreak, aligned`.
Per frame: blend (GuidanceSolver.kt:118-122) → guard (:128) → deltas (:145-147) → candidate (:149) →
streak update (:154-160) → aligned branch (:162-175) → enter branch (:180-184) → gated emit (:186, :214-251).

| Current emitted | New raw candidate | Emitted this frame | Latency |
|---|---|---|---|
| none (`lastEmitted == null`) | anything | the candidate itself | 0 ms, frame 1 |
| HOLD_STILL | MOVE_RIGHT | HOLD_STILL | 250 ms from first sighting, then MOVE_RIGHT |
| MOVE_RIGHT | MOVE_LEFT | MOVE_RIGHT | 250 ms (measured: 249 → old, 250 → new) |
| MOVE_RIGHT | HOLD_STILL | MOVE_RIGHT | 250 ms **unless** 5 good frames arrive first, then ALIGNED jumps straight in and **HOLD_STILL is never shown** (observed: MOVE_RIGHT ×8 → ALIGNED) |
| any non-aligned | HOLD_STILL for 5 consecutive | ALIGNED | immediate on frame 5, **bypasses the 250 ms gate** |
| ALIGNED | HOLD_STILL (good) | ALIGNED | 0 |
| ALIGNED | correction (bad) | ALIGNED on bad frames 1–2, correction on bad frame 3 | 2 frames, **no 250 ms gate** |
| ALIGNED | degenerate smoothed rect | HOLD_STILL, latch cleared | 1 frame, **no 3-frame hysteresis** |
| any | degenerate smoothed rect (guard) | HOLD_STILL, all history cleared | 0 ms |

Against the spec's claims:

- *"a verb must persist 250 ms"* — **false in four paths**: first frame, ALIGNED entry, ALIGNED exit, guard
  path. Three of the four are acknowledged in code comments; the class KDoc (GuidanceSolver.kt:12-15) states
  the rule unconditionally, so comment and code disagree at that line.
- *"ALIGNED requires 5 consecutive"* — **true** (verified: HOLD_STILL frames 1-4, ALIGNED frame 5).
- *"losing it requires 3 bad"* — **true on the normal path** (ALIGNED, ALIGNED, then correction on bad frame 3),
  **false on the guard path** (one degenerate frame clears the latch).
- *"Nothing is emitted that the geometry does not support"* (GuidanceSolver.kt:16) — **false**: NaN/Inf deltas
  and a 4.47-million scale ratio are emitted (F1, F3).
- *"nothing on screen contradicts the instruction"* (GuidanceState.kt:40-43) — **false** (F6).

## 7. Code quality

Clean, and better than average for this kind of file:

- no `!!`, no wildcard imports (only `import kotlin.math.abs`), no `catch`, no `println`, no `android.*`
- **no unbounded growth**: there is no history list at all — the state is one rect plus scalars, so memory is O(1)
- deterministic apart from the injected clock; not thread safe, and documented as such
- the only `System.currentTimeMillis()` is the default clock value (F5)

---

# Findings

### F1 — BLOCKER — the zero-area guard is applied to the *smoothed* rect, so a lost subject is never detected
`GuidanceSolver.kt:117-141` (blend at :118-122, guard at :128).

`blended` is the EMA of the previous good box and the new zero-area box, so it is still a valid rectangle with
a positive width and height. The guard therefore does not fire, and the solver keeps emitting corrections
computed from a box that no longer exists.

Reproduce (evidence Q1/Q9b): seed three frames with `NormRect(0.1,0.3,0.3,0.7)` (cx 0.2), then feed
`NormRect(0.5,0.5,0.5,0.5)` forever. Result after 400 frames (13.3 s at 30 fps):

```
smoothed = NormRect(left=0.19999999, top=0.49999997, right=0.20000002, bottom=0.50000006)
FINAL verb = ZOOM_IN   scaleRatio = 4473924.0
```

The EMA converges to a floating-point fixed point, so the guard **never** fires; the user is told to zoom in
forever. If the lost box sits at a different centre (0.5 vs 0.2) the guard fires at frame 38 after showing
MOVE_RIGHT then ZOOM_IN (scaleRatio up to 5518), and then emits `HOLD_STILL` — "nothing to correct" — for a
subject that is not in frame at all. The guard's own comment (:124-127) says it drops the smoothing history
"instead of averaging a later good frame against a zero-area ghost"; the code does exactly the averaging it
says it avoids.

Correct: validate `frame.subject.isValid()` (the raw box) **before** blending, keep the smoothing history
untouched, and emit a distinct "subject lost" state — or at minimum HOLD_STILL immediately, not 1.3 s later.

### F2 — MAJOR — the suite cannot detect F1
`GuidanceSolverTest.kt:384-410` feeds the zero-area box as the **first** frame of a fresh solver, where
`previous == null` so `blended == frame.subject` and the guard is reached by accident. Mutation S11 (guard on
the raw rect — the fix) **survives**, and S7 (guard keeping the stale average) survives. Every real-world lost
subject happens mid-stream, which is exactly the untested path.

### F3 — MAJOR — non-finite inputs are silently accepted and emitted
`GuidanceSolver.kt:145-147` (deltas and ratio), `:266-297` (rules), `Geometry.kt:48` (`isValid` is
`width > 0f && height > 0f`, which is **true** for `+Infinity`).

- `target.cx = NaN` → emitted `HOLD_STILL` with `deltaCx = NaN` in `GuidanceState`
- `target.height = NaN` → emitted `HOLD_STILL` with `scaleRatio = NaN`
- `rollDegrees / clippedHighlights / clippedShadows = NaN` → every rule's `>` comparison is false, so the frame
  is treated as perfectly fine
- subject `width = +Infinity` → `isValid()` true → `deltaCx = -Infinity` emitted, verb MOVE_LEFT

Correct: reject non-finite or out-of-range input explicitly and emit nothing (or a neutral state), never a
`GuidanceState` carrying NaN/Inf.

### F4 — MAJOR — the target rect is never validated
`GuidanceSolver.kt:145-147` reads `target.cx` / `target.cy` / `target.height` unconditionally.
A target with zero height gives `scaleRatio = 0.0` → `ZOOM_OUT`; a fully degenerate target `(0,0,0,0)` gives
`ZOOM_OUT` with `deltaCx = -0.5`. A zero-width target is accepted silently (HOLD_STILL). Correct: reject an
invalid target (the class already has `NormRect.isValid()`).

### F5 — MAJOR — the default clock is a wall clock, and the persistence gate assumes monotonicity
`GuidanceSolver.kt:72` (`System.currentTimeMillis()`) and `:245` (`nowMs - pendingSinceMs >= VERB_PERSIST_MS`).

- Clock frozen (returns the same value every call): the pending verb is never promoted — ten frames of
  maximum-clipped highlights still emit `MOVE_RIGHT`; nothing changes until the clock moves.
- Clock goes backwards (NTP correction, timezone/date change, user editing the clock — all normal on Android
  with a wall clock): `nowMs - pendingSinceMs` is negative and `pendingSinceMs` is never re-anchored, so the
  stale verb is frozen for the whole duration of the jump. Measured: candidate first seen at t=5000, clock
  drops to 10 → six consecutive frames still emit MOVE_RIGHT; only when the clock reaches 5250 does it change.

Correct: default to a monotonic source (`SystemClock.elapsedRealtime()` / `System.nanoTime()`), and/or clamp
`nowMs = maxOf(nowMs, lastNowMs)` so a backwards step can never stall the gate.

### F6 — MAJOR — the verb and the measurements shipped with it contradict each other for 250 ms
`GuidanceSolver.kt:232-250` emits `last` while `deltaCx`/`deltaCy`/`scaleRatio` are computed from the *current*
frame (:145-147); `GuidanceState.kt:40-43` claims "nothing on screen contradicts the instruction".

Measured (Q2), subject established left of target, then it jumps far right:

```
t=+100  verb=MOVE_RIGHT  deltaCx= 0.055
t=+200  verb=MOVE_RIGHT  deltaCx=-0.104
t=+249  verb=MOVE_RIGHT  deltaCx=-0.208
t=+260  verb=MOVE_RIGHT  deltaCx=-0.275
```

The verb says right while the published delta says left, for the whole persistence window. Any UI that draws
an arrow from `deltaCx` and a caption from `verb` shows two opposite instructions. This is also why the closed
loop overshoots at step 0.05 (subject travels to cx 0.80 past a target of 0.50 before the verb flips).
Correct: either report the measurements of the frame the verb came from, or re-anchor the pending window when
the sign of the error reverses.

### F7 — MINOR — `HOLD_STILL` can be skipped entirely
`GuidanceSolver.kt:180-184` checks the aligned streak before the gated emit, so with an established
`MOVE_RIGHT` and then 8 correct frames the stream is `MOVE_RIGHT ×8 → ALIGNED` (Q3); the "steady..." state
never renders, and the stale arrow is shown for ~264 ms after the user has already fixed the shot.

### F8 — MINOR — four of the six thresholds are not pinned by any test
S1 (`POSITION_TOLERANCE 0.07 → 0.05`), S2 (`ROLL_LIMIT_DEGREES 1.5 → 2.0`), S3 (`CLIP_SHADOW_LIMIT 0.20 →
0.15`), S4 (`SCALE_IN_LIMIT 1.25 → 1.30`) all leave the suite green. Only `CLIP_HIGHLIGHT_LIMIT` has a
boundary test (`exposureAtTheThresholdIsNotACorrection`). Correct: add a just-inside / just-outside case per
threshold.

### F9 — MINOR — `badStreak` reset is untested, and EMA lag can drop ALIGNED after the user has fixed the shot
S6 (delete `badStreak = 0` on a good frame) survives. Worse, because the streak is counted on the *smoothed*
box, a good frame arriving after a bad one can still be classified bad: latched ALIGNED, then
bad → good → bad → good → bad gave `ALIGNED, ALIGNED, MOVE_LEFT, MOVE_LEFT, MOVE_LEFT` (Q17), i.e. the latch
dropped while every other raw frame was correct.

### F10 — MINOR — `GuidanceVerb`'s KDoc states the sign convention backwards
`GuidanceVerb.kt:13-16` ("which is the same direction the framing has to shift") and `:20-30`
("MOVE_LEFT: Shift the framing left so the subject moves left in frame"). Panning the framing left makes the
subject move **right** in frame. The class KDoc (`GuidanceSolver.kt:57-63`) has it right ("the physical action
behind MOVE_RIGHT is therefore 'pan the phone LEFT'"). The wrong one is the file a UI developer opens to decide
what to draw.

### F11 — MINOR — spec/code disagreement on the persistence rule
`GuidanceSolver.kt:12-15` states "a new verb has to hold for 250 ms before it is shown" unconditionally; four
paths bypass the gate (first frame, ALIGNED entry, ALIGNED exit, guard path). Three are documented as
deliberate in local comments, so the top-level claim should be qualified.

---

## What was verified as correct

- compiles clean on Kotlin 2.1.0 **and** 2.5.0, JVM target 17, no warnings
- 21/21 tests green on both compilers, deterministic, no ignored tests
- all seven requested mutations killed; vertical sign, EMA and the persistence window are each pinned by a test
- horizontal sign convention is internally consistent (`deltaCx > 0` ⇔ subject left of target ⇔ `MOVE_RIGHT`)
  and, read as subject-travel, is the physically correct choice — the closed loop converges
- EMA holds a constant rect bit-for-bit (no drift-induced jitter); 20 identical frames produce one verb
- ALIGNED enters on exactly the 5th consecutive good frame and exits on exactly the 3rd consecutive bad frame
  on the normal path; ALIGNED is not double-gated behind the millisecond window
- no `!!`, no wildcard imports, no empty catch, no `println`, no `android.*`, no unbounded collection,
  O(1) state
