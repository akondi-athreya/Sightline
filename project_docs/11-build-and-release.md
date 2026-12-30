# Build, CI and release

## Toolchain

- JDK 17, Android SDK 36 (compileSdk 36), minSdk 28, Gradle 8.14.x, Kotlin 2.5.0.
- `gradle.properties` carries `sightline.versionName`; `versionCode` is the git commit count.
- The local toolchain used during development lives at `/scratch/work/toolchain`
  (jdk17, android-sdk, gradle) with env in `/scratch/work/env.sh`.

## Versioning

`0.MINOR.PATCH` pre-1.0: minor moves for features, patch for fixes. `versionCode` = git
commit count, so it always increases and never collides. Every release has a `CHANGELOG.md`
entry and a git tag (`v0.9.6` etc.) where one was cut.

## Signing

`keystore/sightline-debug.jks`, alias `sightline-debug`, password `sightlinedebug` — a
**stable** debug key committed to the repo. Before it, CI generated a fresh key per run,
which is why every update failed with "app was not installed". One uninstall was needed the
first time the stable key shipped (0.9.5); after that updates install normally.

## CI — `.github/workflows/android.yml`

Two jobs:

1. **build** — `./gradlew` assemble + unit tests. This is the gate and it is green.
2. **emulator** — boots an API 34 x86_64 pixel_5 emulator, installs both APKs, runs
   `LaunchTest` and `SelfTestInstrumentedTest` through `am instrument`.

### Why the emulator job never ran a test (fixed 2026-12-23)

`reactivecircus/android-emulator-runner@v2` does **not** run `script:` as a script: it
splits it on newlines and runs **each line as a separate `sh -c`**. The old block became
nine throwaway shells — `set -e` protected nothing, the APK path variable died with its
shell, and the `am instrument` line lost its class filter.

The fix: `script:` is now a folded scalar (`>-`) that becomes **one** logical line; every
exit code is captured; all diagnostics are collected *inside* the script while the device
is alive (the action kills the emulator before the next step, so a post-action logcat step
could never work); the pass/fail is decided by explicit markers (`FAILURES!!!`,
`INSTRUMENTATION_FAILED`, `Process crashed`, or no `OK (` line) rather than the exit code.
A nightly `schedule` was added.

## APK size

The debug APK is ~109 MB: unminified, with three ABIs including x86_64 for the emulator.
A release build (R8 + resource shrinking + arm only) is roughly a third of that. CI now
also builds and publishes the release APK.

## Test suite

87 test files across the modules. The coach module alone has 297 @Test methods. Pure JVM tests are
the bulk; a few are Robolectric (`MediaStoreWriter`, `CameraPermissionState`,
`LibraryWiringTest`).

Instrumented tests: `LaunchTest`, `CaptureFlowTest` (device-only), `SelfTestInstrumentedTest`.

## Running things without a device

The sandbox has no Android SDK for Gradle in most sessions; the common workaround is
compiling a module's pure Kotlin with `kotlinc` and running JUnit 4 directly. The Compose
files cannot be compiled that way.
