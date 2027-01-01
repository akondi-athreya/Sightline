# Sightline

An Android camera that finds the shot before you take it.

Hold it still at a scene and it puts a yellow box around the part worth shooting, tells you where to
move, zooms in and takes one photo of exactly that box. Afterwards: a few honest looks and sliders,
and a library that keeps every original.

**Point. Shoot. Develop.**

---

## Status

Finishing v1. How everything works: [`project_docs/`](project_docs/README.md).

## The three laws

1. **Nothing leaves the phone.** No backend, no cloud inference, no account. All
   models on-device, all rendering local.
2. **Non-destructive or it doesn't count.** The original is never overwritten.
   Every edit is a recipe that can be replayed.
3. **The camera lies until proven on a real phone.** No camera feature is done
   until it runs on hardware from each tier.

## Stack

Kotlin · Jetpack Compose · CameraX · MediaPipe and LiteRT for the two on-device models.
`minSdk 28`, `compileSdk 36`.

## Build

```bash
./gradlew assembleDebug      # debug APK
./gradlew test               # unit tests
./gradlew installDebug       # to a connected device
```

Requires JDK 17 and an Android SDK with platform 36.

## Licence

Private work in progress. Pose silhouettes, LUTs and fonts each carry their own
licence, recorded in `docs/ASSETS.md` as they are added.
