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

1. **Assemble and test**: debug build and all unit tests. Every push to the pull request.
2. **Walk through on a virtual phone** (by hand, or nightly on main): the phones are in `.github/phones.json`.
   `.github/emulator.sh` installs the very APKs of step 1, runs `WalkTest` and the self-test, random taps and
   a real update, and prints results, app log and frame times in the job log.
3. **Save the screenshots** (by hand only): one commit on the branch `ci-results`.

### How much to test (the owner's rule, 2027-01-02: runs cost time and tokens)

- While building: only the computer tests that touch the change. No virtual phone for a small fix.
- A risky change (camera, saving photos, speed): one phone, only the tests for it:
  `gh api -X POST .../dispatches -f ref=<branch> -f 'inputs[phones]=basic' -f 'inputs[tests]=WalkTest#bestSpotAlwaysAnswers'`
- All four, once, when the owner says build: `-f 'inputs[version]=0.9.18'`. It is shared if all pass.
- One fails: fix it, run only that phone and test again, then share without another run:
  `-f 'inputs[passed]=<first run> <second run>' -f 'inputs[version]=0.9.18'`. Every phone must have passed in
  one of them; the code of the last run is built, so its commit count is the `versionCode`.
  All four again only when the fix touches something they all depend on.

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
- To ship one: start the workflow with a `version` (above). `.github/share.sh` builds a small APK
  (`-Psightline.forPhones`, arm only) and uploads it. The files are public. Then give "## Next" in
  `CHANGELOG.md` that name and raise `sightline.versionName`; the pop-up shows the first four points.
- The owner's rule (2027-01-02): a version only when the owner asks for one. Until then changes collect
  under "Next".
- The debug key is public, so the signature proves nothing. The app takes files only over https from that
  one release, and only when size, SHA-256, app name and version match `update.json`.
- `versionCode` is the commit count: merge with a merge commit. A squash would lower it, and phones
  refuse an older version.
- All of it lives in `app/src/debug`. The release app has no internet permission, and "no network calls"
  still holds for it. Google Play forbids apps that update themselves.
- `UpdateTest` and `.github/emulator.sh` do a real update on every virtual phone, and a damaged one.
