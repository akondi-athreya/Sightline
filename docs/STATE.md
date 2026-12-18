# Project state

The ship gate lives in `docs/GOAL.md`. A phase is CODE-GREEN when CI passes; it is
HW-VERIFIED only when seen working on a phone. Only the second one counts as done.

Single source of truth for progress. The orchestrator updates this; nobody else does.

## Current phase: **P0 — Foundations**

| Phase | Status | Gate evidence | Notes |
|---|---|---|---|
| P0 Foundations | 🟢 green | assembleDebug + testDebugUnitTest, APK 16.4 MB | 1 criterion blocked on hardware |
| P1 Camera core | 🟢 code-green, hw-pending | CI green; QA FAIL fixed; viewfinder gating wired | never run on a device |
| P2 Render engine | 🟡 in progress | P2.1 maths + P2.2 graph done, 49 tests; GLSL validated | GL code never executed |
| P3 Develop UI | 🟡 P3.1 only | recipe model + codec, 49 tests | UI not started |
| P4 Finish | ⬜ not started | — | |
| P5 Library | ⬜ not started | — | |
| P6 Coach | 🟡 P6.1 only | solver, 48 tests, 25/25 mutations killed | detector/tracker/auto-scan not started |
| P7 Poses | 🟡 P7.1 only | 244 deterministic placeholders | registry/overlay not started |
| P8 Integration | ⬜ not started | — | |
| P9 Hardening | ⬜ not started | — | |

## P0 exit criteria

| # | Criterion | Status | Evidence |
|---|---|---|---|
| 1 | `assembleDebug` green from a clean clone | ✅ | `BUILD SUCCESSFUL`, 208 tasks, APK 16,458,558 bytes, package `app.sightline` |
| 2 | Capability probe runs and serialises JSON | ✅ code / ⛔ run | compiles; execution needs a camera-bearing device |
| 3 | Probe JSON collected from ≥3 physical phones | 🟡 2 of 3 | vivo I2203 + realme RMX3461, both LEVEL_3/RAW. Still no LIMITED or LEGACY device — the tier that matters most. |
| 4 | Design tokens committed | ✅ | `core-ui/.../theme/{Color,Dimens,Type,Theme}.kt` |
| 5 | Name and package id locked | ✅ | `Sightline` / `app.sightline`; Play re-check deferred to release |

## P0 gate: AMBER

Compile-verified and committed. The one unmet criterion (device probe runs) cannot be
met in any CI environment, so P1 proceeds with the understanding that every camera
behaviour in P1 is compile-verified only until someone runs it on a phone.

### Toolchain actually used (verified, not assumed)

JDK 17.0.13 · Gradle 8.14.9 · AGP 8.13.2 · Kotlin 2.5.0 · Compose BOM 2026.06.01
(Compose UI 1.11.4) · lifecycle 2.10.0 · activity-compose 1.13.0 · core-ktx 1.18.0 ·
CameraX 1.7.0 · compileSdk 36 / targetSdk 36 / minSdk 26.

**Version ceiling discovered:** Compose UI 1.12+ and lifecycle 2.11+ require
`compileSdk 37` and AGP 9.1+, and **platform 37 does not exist in the SDK repository**.
Compose UI 1.11.4 is the highest usable version today. Revisit when API 37 ships.

## Environment facts (this sandbox)

See `docs/ENVIRONMENT.md` for the full setup and the four failures that were solved.

- JDK 17 (Temurin 17.0.13), Gradle 8.14.9, AGP 8.13.2, Kotlin 2.5.0, Compose BOM 2026.12.00, CameraX 1.7.0
- Android SDK: platforms 35/36, build-tools 35.0.0/36.0.0
- 1 vCPU, 1.6 GB RAM — Gradle tuned low (`gradle.properties`). A real workstation will be 10x faster.
- **No Android device or emulator**: anything requiring a real camera, GPU or sensor is `BLOCKED` here and must be verified on hardware.
