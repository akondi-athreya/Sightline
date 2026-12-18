# Project state

**The gate is `docs/GOAL.md`. This file is scored against the gate's twelve criteria, not
against phases.** Phases are how work is organised; criteria are how it is judged.

## The two lanes

Every criterion is in exactly one lane, and the lanes are not interchangeable:

- **CODE-GREEN** — compiles in CI, unit tests pass, behaviour reasoned about. An agent can
  reach this alone.
- **HW-VERIFIED** — seen working on a physical phone, with the device model and date
  recorded here. **Only a human can reach this.**

A criterion is met only in the HW lane. `BLOCKED` is a legitimate state with a destination:
it goes to PENDING-HW with an owner and a device, and it **never** counts as a pass.

## The twelve

| # | Criterion | Lane | Evidence |
|---|---|---|---|
| 1 | Install, open, grant camera, live preview | **HW-VERIFIED** | vivo I2203, 2026-12-18: permission popup, camera opened, front/back switching works |
| 2 | Photo appears in gallery, upright, readable by another app | **PARTIAL** | Gallery appearance HW-VERIFIED on vivo after the MediaStore fix. **Uprightness never checked**, and no third-party decode test. |
| 3 | Tap scan, get a box and one instruction | CODE-GREEN at best | Solver + scorer + mapper exist and are tested. **No detector, no overlay UI, never executed.** |
| 4 | Follow the instruction; it arms and fires — and the cue was right | NOT MET | No overlay. The tripod test that proves direction has never been run. |
| 5 | Develop opens; a slider changes the photo live | NOT MET | No GL surface, no render thread, no wiring. The single biggest gap. |
| 6 | Apply a look and a frame; export at full res | NOT MET | Shaders written and syntax-validated, never executed. Exporter written, GL side unrun. |
| 7 | Reopen a shot, change an edit, re-export from the original | NOT MET | Library store in flight. |
| 8 | Front camera repeats 2-6 with correct mirroring | NOT MET | Mapper in flight; nothing else wired. |
| 9 | No crash in a 20-minute session on two devices | NOT MET | Never run for more than a few minutes. |
| 10 | Airplane mode passes 1-7; zero network calls | **BY CONSTRUCTION** | No network code exists. **Unmeasured** — no proxy trace yet. |
| 11 | Poses ship, or are recorded as CUT | NOT MET | 244 placeholder assets; registry in. Placeholders are not poses. |
| 12 | A stranger uses it unaided | NOT MET | — |

**Score: 1 of 12 met, 1 partial, 1 by construction, 9 open.**

## What is genuinely proven versus merely claimed

This distinction was the supervisor's main finding, and it was right: the previous version
of this file inflated test counts and contradicted itself. Recorded properly:

**Proven** (independent party, reproducible evidence):
- Crop geometry — 141 exact-rational rows, 39,039 randomised sources, worst error 0.5 px.
- Guidance solver — 48 tests, 25/25 mutations killed after the QA fix.
- Recipe codec — 49 tests, 16 of which fail against the pre-fix code.
- Tile planner — coverage proven per-pixel over a 50 MP grid, mutants caught.
- Shader pipeline — 14 shaders parsed by glslang 16.7.0; negative controls confirm it enforces ESSL 3.00.
- Golden harness — CIEDE2000 matches the published 34-pair dataset to 1e-4.

**Claimed, not proven** (compiles, or reasoned about, but never executed):
- The entire GL path: no shader has produced a pixel on any device.
- `CameraSession`, `CaptureController`: compiled, never exercised by an independent party.
- The viewfinder, the editor UI, the curve/HSL panels: never rendered.

**Blocked on hardware:** every GL and camera-frame criterion (3-9).

## Known defects, still open

| Defect | Where | Why it matters |
|---|---|---|
| Preview viewport is rotation-blind | `CropGeometry` | In portrait the preview shows a different region than the crop — "what I framed is not what I got" |
| Two aspect enums cannot express each other | `CameraCapabilities` | 4:5 and 9:16 can never be offered |
| Target rotation applied after the bind | `CameraSession` | First frames can be 90 degrees off |
| No camera-to-screen transform exists | nowhere | The whole "tells you to go the wrong way" class |
| GL context loss unhandled | nowhere | Press Home in Develop and the image dies |

## Environment

JDK 17, Gradle 8.14.9, AGP 8.13.2, Kotlin 2.5.0, Compose BOM 2026.06.01, CameraX 1.7.0,
compileSdk 36. CI is the build authority: the sandbox has 1.6 GB RAM and cannot run Gradle.
See `docs/ENVIRONMENT.md`.
