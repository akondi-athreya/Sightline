# Known issues and gaps

Honest list, as of 2026-12-30 (after 0.9.8).

## Never verified on a device

- **No GL has drawn a pixel.** The editor's EGL context, the 17 shader programs, the
  RGBA16F targets and the readback are compiled and never executed.
- **The emulator CI job has never gone green** — its script bug was found and fixed, but no
  green run has been observed.
- **0.9.8's editor fixes are unproven**: the preview now constructs a real pass factory,
  but whether a slider visibly changes the picture on the vivo has not been checked.

## Open defects from the 0.9.8 report

Fixed in the repository, not yet in an APK:

- the yellow box flickered (the filter assumed ±1% jitter; the detector's is ±3.3%)
- the debug self-test / report buttons sat on the top bar
- the active lens stop was an oval, not a circle

Still open:

- **Poses** — 244 placeholder silhouettes, no UI, `devOnly`.
- **Timer** — the button is drawn disabled; `CameraSession` has no timer.
- **`MIN_WORTH_SCORE = 0.18`** is uncalibrated.
- **The tangency term is inert** on a subject that runs to the picture edge.
- **Scan fails often** — 0.9.8's report shows 2 of 3 scans ending in
  "no scoreable scene after 3 attempts".
- **Lens row overflow** at ≤ 320 dp width with the off-ladder readout pill.
- **`ShotStore` is constructed only in `:app`'s `LibraryWiring`** — the orphan sweep runs,
  but nothing else in the app touches the store.

## Known limits by design

- No model is wired in; the finder is rules-based.
- The crop is applied in place to the private master — the full sensor frame is not kept.
- Edited exports are PNG, in the app's private folder, not the gallery.

## The state against the 12-criterion gate

`docs/GOAL.md` holds the gate. The last scored state (`docs/STATE.md`) was **1 of 12 met**
before the loop worked; most of the criteria are now reachable in code but only some are
HW-verified on the owner's phone (install/preview, gallery appearance, the loop itself).
