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

## CI: `.github/workflows/android.yml`

1. **Assemble and test**: debug build and all unit tests.
2. **Walk through on a basic / mid / flagship phone** (main, nightly, or started by hand): Android 9
   with 2 cores and 2 GB, Android 12, Android 16. `.github/emulator.sh` installs the app, runs
   `WalkTest` (a first visit: intro, photos, editing, deleting, a hot phone) and the self-test, and
   prints results, app log and frame times in the job log.
3. **Save the screenshots** (started by hand only): one commit on the branch `ci-results`.

Virtual phones prove that it works on those Android versions and screen sizes, not how fast a real
phone is.

## APK size

The debug APK is ~109 MB: unminified, with three ABIs including x86_64 for the emulator.
A release build (R8 + resource shrinking + arm only) is roughly a third of that. CI now
also builds and publishes the release APK.

## Tests without a phone

Robolectric draws the real screens and decodes real JPEGs; the loop runs in simulation. Set
`LOOKS_PHOTO=<jpg>` to see the camera and editor screens with a real photo behind them.
`RatedPhotosTest` needs the GAICD photos and says how in its comment.

## Test builds update themselves

- When a test build is opened it reads `update.json` from the GitHub release `test-app`, and offers a newer
  version in a pop-up. "Update" downloads it, checks it and hands it to Android, which closes the app.
- To ship one: raise `sightline.versionName`, write its points in `CHANGELOG.md` (the pop-up shows the
  first four), push, and start the workflow by hand. After all virtual phones pass, `.github/share.sh`
  builds a small APK (`-Psightline.forPhones`, arm only) and uploads it. The files are public.
- The owner's rule (2027-01-02): no version for every small change. Changes collect under "Next" in
  `CHANGELOG.md`, and the name is raised only after the owner has checked the version they have. Until then,
  runs started by hand only test: `share.sh` skips a version name that is already out.
- The debug key is public, so the signature proves nothing. The app takes files only over https from that
  one release, and only when size, SHA-256, app name and version match `update.json`.
- `versionCode` is the commit count: merge with a merge commit. A squash would lower it, and phones
  refuse an older version.
- All of it lives in `app/src/debug`. The release app has no internet permission, and "no network calls"
  still holds for it. Google Play forbids apps that update themselves.
- `UpdateTest` and `.github/emulator.sh` do a real update on every virtual phone, and a damaged one.
