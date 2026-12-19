# The goal

## One sentence

**Sightline ships as a free-standing Android camera that helps an ordinary person take a
better photo before they press the shutter, and finish it like film afterwards — offline,
on-device, with no account.**

## What "v1 done" means — the ship gate

Not "all phases complete". These twelve, and nothing else:

| # | Criterion | How it is proven |
|---|---|---|
| 1 | Install, open, grant camera, see a live preview | On a real phone |
| 2 | Take a photo; it appears in the gallery **upright**, decoded by a different app (Google Photos), with EXIF orientation consistent with the pixel dimensions | On a real phone |
| 3 | Tap ✦; the app boxes a subject and gives one instruction | On a real phone |
| 4 | Follow the instruction; the shutter arms and fires **and the instruction was right** | Tripod test: panning one step in the direction the arrow points moves the subject the *opposite* way on screen. A cue that sends the user the wrong way passes a naive test and fails this one. |
| 5 | Open Develop; a slider changes the photo live | On a real phone |
| 6 | Apply a film look and a frame; export at full resolution | On a real phone |
| 7 | Reopen a saved shot; change an edit; re-export from the original | On a real phone |
| 8 | Switch to the front camera and repeat 2–6 with correct mirroring | On a real phone |
| 9 | No crash across a 20-minute session on two different devices | On a real phone |
| 10 | Airplane mode: criteria 1-7 pass. Separately, a 20-minute session behind a logging proxy records **zero** outbound requests | Proxy trace + airplane test |
| 11 | **Either** the pose picker ships with 60+ assets across 6 categories and no overlay pixel appears in 30 saved photos, **or** it is recorded as **CUT** and a test asserts no pose destination is reachable. Absence is a CUT, never a PASS. | Build + tap-through |
| 12 | A stranger can use it without instructions | One unguided user |

Criteria 1–2 are met. Criterion 10 is met by construction and needs confirming.
Everything else is open.

## Platform floor

**minSdk 28 (Android 9).** Raised from 26 because MediaPipe Tasks Vision — the person
detector the coaching feature depends on — declares 28. Android 8.0/8.1 is under 2% of
devices in 2026, and the app's whole value depends on that detector, so the trade is worth
stating rather than hiding behind an override that would risk runtime crashes.

## Explicitly out of v1

Video, cloud sync, accounts, social feed, iOS, tablets, monetisation. Adding any of these
to v1 is a scope failure, not a feature.

## Two kinds of green

Every task ends in one of two states, and the difference is not cosmetic:

- **CODE-GREEN** — compiles in CI, unit tests pass, behaviour reasoned about. An agent
  can reach this alone.
- **HW-VERIFIED** — seen working on a physical phone. **Only a human can reach this.**

A phase is not done at CODE-GREEN. It is done when its criteria are HW-VERIFIED, or when
the open ones are listed in `STATE.md` as PENDING-HW with a named device.

## The loop that runs until the gate closes

1. **Orchestrator** (me) picks the next task from `TASKS.md`, writes a brief with an
   exclusive write scope, and dispatches one builder.
2. **Builder** writes code. It may compile and test pure logic; it may not grade itself.
3. **Orchestrator** integrates, compiles in CI, fixes integration breaks.
4. **Tester** — an agent that did not write the code — attacks it: compiles it, runs it,
   mutation-tests it, and returns PASS / FAIL / BLOCKED. **BLOCKED is never PASS.**
5. **Supervisor** — a third agent — re-runs the checks and audits the phase against the
   ship gate. It can return PHASE RED and stop advancement.
6. On FAIL: one fix round, then escalate. On PASS: update `STATE.md`, advance.

Rules that make it work, learned the hard way in this project:

- One task, one agent, one write scope. Two agents never share a file.
- Every brief carries the real source files. Four of the six integration failures in
  this project came from an agent working against a description instead of a file.
- The tester writes tests that must FAIL against the old code. A test that passes on
  broken code is decoration.
- Hardware-dependent criteria are marked BLOCKED, never quietly passed.

## The honest constraint

This loop advances one turn at a time. I cannot run unattended overnight, and I cannot
touch a phone. So progress needs two things from the human side: the next message, and
occasionally a phone.

## Current position

See `STATE.md` for the live table. As of the last update: 481 unit tests, CI green,
criteria 1–2 HW-VERIFIED, the editor and the coach existing as tested code but never
executed on a GPU or a camera frame.
