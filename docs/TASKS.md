# Task board

The orchestrator's ledger. Every task is small enough for one agent in one session,
has an exclusive write scope, and a check that can fail.

**Rules**
- One task = one agent = one write scope. Two agents never share a file.
- A task is `done` only when its check has actually run and passed.
- `blocked` means blocked on hardware or on a human, not on effort.
- Anything not on this board is not being built.

Legend: ⬜ pending · 🟡 running · ✅ done · ⛔ blocked (hardware) · ❌ failed

---

## P0 — Foundations

| ID | Task | Write scope | Check | Status |
|---|---|---|---|---|
| P0.1 | Toolchain + Gradle skeleton, 12 modules | `*.gradle.kts`, `settings.gradle.kts`, `gradle/` | `assembleDebug` green | ✅ |
| P0.2 | Design tokens | `core-ui/**` | compiles, tokens referenced | ✅ |
| P0.3 | Camera capability probe (data) | `camera/**/probe/CameraProbe.kt` | compiles | ✅ |
| P0.4 | Probe screen (temp P0 UI) | `camera/**/probe/ProbeScreen.kt` | compiles | ✅ |
| P0.5 | CI + verify script | `.github/**`, `tools/verify.sh` | workflow valid | ✅ |
| P0.6 | Docs: plan, agents, state, environment | `docs/**` | reviewed | ✅ |
| P0.7 | Probe run on 3 physical phones | — | JSON collected per device | ⛔ hardware |

## P1 — Camera core

| ID | Task | Write scope | Check | Status |
|---|---|---|---|---|
| P1.1 | CameraSession + CaptureController + capability gating | `camera/**/session/`, `camera/**/capabilities/` | compiles + unit tests | 🟡 |
| P1.2 | Aspect ratio + crop maths (pure) | `camera/**/aspect/` | unit tests on 4 ratios | 🟡 |
| P1.3 | Manual controls bridge (ISO/shutter/EV/focus via Camera2Interop) | `camera/**/manual/` | compiles; ISO changes exposure on device | ⬜ |
| P1.4 | Lens/zoom controller | `camera/**/lens/` | compiles; zoom clamps to device range | ⬜ |
| P1.5 | Viewfinder screen (PreviewView in Compose) | `feature-camera/**` | compiles; preview fills frame | ⬜ |
| P1.6 | Permission flow | `feature-camera/**/permission/` | deny → explain → retry | ⬜ |
| P1.7 | Shoot a correct, upright JPEG on 3 devices | — | photo not sideways | ⛔ hardware |

## P2 — Render engine

| ID | Task | Write scope | Check | Status |
|---|---|---|---|---|
| P2.1 | `.cube` parser + tetrahedral interp + monotone curves | `render/**/lut/`, `render/**/tone/` | unit tests | 🟡 |
| P2.2 | GLES render graph + pass pipeline | `render/**/graph/` | compiles | ⬜ |
| P2.3 | Light pass shaders (exposure/contrast/HL/SH/whites/blacks/fade/temp/tint) | `render/**/shaders/light/` | golden-image diff | ⬜ |
| P2.4 | Colour passes (HSL 8-band, grading, calibration) | `render/**/shaders/color/` | golden-image diff | ⬜ |
| P2.5 | Effects passes (grain, halation, glow, leaks, scratches, dust, motion, vignette) | `render/**/shaders/effects/` | golden-image diff | ⬜ |
| P2.6 | Tiled full-res exporter | `render/**/export/` | 50 MP export without OOM | ⛔ hardware |
| P2.7 | Golden-image test harness | `render/src/test/**` | fails when a shader changes | ⬜ |

## P3 — Develop UI

| ID | Task | Write scope | Check | Status |
|---|---|---|---|---|
| P3.1 | EditRecipe model + versioned JSON serialiser | `edit/**/recipe/` | round-trip test, missing keys tolerated | 🟡 |
| P3.2 | Undo/redo stack | `edit/**/history/` | survives process death | ⬜ |
| P3.3 | Develop screen shell + tool strip | `feature-develop/**` | compiles | ⬜ |
| P3.4 | Slider panel driven by recipe | `feature-develop/**/panel/` | no recomposition of image | ⬜ |
| P3.5 | Curve editor | `feature-develop/**/curve/` | monotone, no overshoot | ⬜ |
| P3.6 | HSL editor | `feature-develop/**/hsl/` | 8 bands | ⬜ |

## P4 — Finish

| ID | Task | Write scope | Check | Status |
|---|---|---|---|---|
| P4.1 | Frame compositor (6 frames) | `edit/**/frame/` | correct at 1:1 and 9:16 | ⬜ |
| P4.2 | Specs formatter from EXIF | `edit/**/specs/` | never prints "null" | ⬜ |
| P4.3 | Date stamp | `edit/**/stamp/` | uses DateTimeOriginal | ⬜ |

## P5 — Library

| ID | Task | Write scope | Check | Status |
|---|---|---|---|---|
| P5.1 | Room schema + DAO + migrations | `library/**` | migration test | ⬜ |
| P5.2 | Thumbnailer | `library/**/thumb/` | no main-thread decode | ⬜ |
| P5.3 | MediaStore writer | `library/**/media/` | IS_PENDING protocol, EXIF kept | ⬜ |
| P5.4 | Library screen | `feature-library/**` | 100 shots, no leak | ⬜ |

## P6 — Coach

| ID | Task | Write scope | Check | Status |
|---|---|---|---|---|
| P6.1 | Guidance solver (pure) | `coach/**/guidance/` | unit tests incl. hysteresis | 🟡 |
| P6.2 | Target tracker (IoU + EMA) | `coach/**/track/` | no flicker on 30 s pan | ⬜ |
| P6.3 | Subject detector wrapper | `coach/**/detect/` | ≥10 fps analysis | ⬜ |
| P6.4 | Frame scorer (auto-scan) | `coach/**/score/` | 50-scene eyeball ≥80% | ⬜ |
| P6.5 | Guidance overlay UI | `feature-camera/**/guidance/` | one verb on screen | ⬜ |

## P7 — Poses

| ID | Task | Write scope | Check | Status |
|---|---|---|---|---|
| P7.1 | Blender silhouette pipeline | `tools/poses/` | 200 PNGs + manifest | 🟡 |
| P7.2 | Pose registry + categories | `pose/**` | loads 200 without jank | ⬜ |
| P7.3 | Live overlay scaled to person bbox | `pose/**/overlay/` | within a head-width at 2 m | ⬜ |

## P8 — Integration · P9 — Hardening

| ID | Task | Write scope | Check | Status |
|---|---|---|---|---|
| P8.1 | Navigation + post-capture transition | `app/**` | full loop <15 s | ⬜ |
| P8.2 | Accessibility pass | all screens | TalkBack labels everywhere | ⬜ |
| P9.1 | Device matrix run | — | zero crashes | ⛔ hardware |
| P9.2 | Perf + thermal | — | cold start <1.5 s | ⛔ hardware |

---

## Running now

| Task | Agent | Scope | Started |
|---|---|---|---|
| P1.1 | builder | `camera/**/session`, `camera/**/capabilities` | 12:05 |
| P6.1 | builder | `coach/**/guidance` | 12:06 |
| P2.1 | builder | `render/**/lut`, `render/**/tone` | 12:06 |
| OBS-1 | observer | read-only: P0 code audit | 12:07 |
| OBS-2 | observer | read-only: plan audit | 12:07 |
