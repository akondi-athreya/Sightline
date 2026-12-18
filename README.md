# Sightline

An Android camera that finds the shot before you take it.

Point it at a scene, tap scan, and it boxes the part worth shooting and tells you
where to move, how far to zoom, when the shutter is armed. Or draw your own frame
and it guides you into that instead. After the shot, a film-development editor
with looks that are starting points rather than presets, and a library that keeps
every edit replayable from the original.

**Point. Shoot. Develop.**

---

## Status

Pre-alpha. Phase **P0 (Foundations)**. Nothing here takes a photo yet — the
viewfinder arrives in P1.

Progress lives in [`docs/STATE.md`](docs/STATE.md). The full build plan, phase by
phase with exit criteria, is [`docs/BUILD_PLAN.md`](docs/BUILD_PLAN.md).

## The three laws

1. **Nothing leaves the phone.** No backend, no cloud inference, no account. All
   models on-device, all rendering local.
2. **Non-destructive or it doesn't count.** The original is never overwritten.
   Every edit is a recipe that can be replayed.
3. **The camera lies until proven on a real phone.** No camera feature is done
   until it runs on hardware from each tier.

## Stack

Kotlin · Jetpack Compose · CameraX (Camera2Interop for manual and RAW) · GLES for
the film engine · on-device ML Kit / MediaPipe for vision. `minSdk 26`,
`compileSdk 36`.

## Build

```bash
./gradlew assembleDebug      # debug APK
./gradlew test               # unit tests
./gradlew installDebug       # to a connected device
```

Requires JDK 17 and an Android SDK with platform 36.

## Module map

| Module | Responsibility |
|---|---|
| `:app` | Navigation, wiring, app shell |
| `:core-ui` | Design tokens, components, gestures, haptics |
| `:camera` | CameraX session, manual controls, RAW, aspect handling, capability probe |
| `:coach` | Subject analysis, guidance solver, live tracking |
| `:pose` | Pose assets and live overlay |
| `:render` | GLES render graph, LUT engine, tiled export |
| `:edit` | Edit recipe model, Develop tooling |
| `:library` | Room, MediaStore I/O, thumbnails |
| `:feature-*` | Screens |

## Working on it

Work is split between four agent roles — orchestrator, builder, tester,
supervisor — with strict rules about who may write code and who may grade it.
See [`docs/AGENTS.md`](docs/AGENTS.md).

## Licence

Private work in progress. Pose silhouettes, LUTs and fonts each carry their own
licence, recorded in `docs/ASSETS.md` as they are added.
