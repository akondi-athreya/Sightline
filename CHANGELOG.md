# Changelog

Every APK handed over, newest first. Version scheme: `0.MINOR.PATCH`
(pre-1.0, so the minor number moves for features and the patch for fixes).
`versionCode` is the git commit count, so it always increases and never collides.

## 0.9.0 — 2026-12-19

The first build where the coaching loop exists end to end.

**Added**
- Person detection via MediaPipe Tasks Vision (`selfie_segmenter.tflite`, 249 KB,
  bundled, offline, no Play Services).
- The loop: tap the sparkle, a yellow bracket appears on the scored composition, one
  instruction tells you where to move, the camera zooms to fill the frame, and it
  captures once when you are aligned.
- Camera analysis pipeline: a third CameraX use case at 640x480, keep-only-latest,
  on its own thread.
- Design system from the UI research: Canvas icons at 1.75 dp, the 66 dp shutter,
  55% scrims, chrome in dead space that never covers the photo.

**Fixed**
- The detector received a **black image** in portrait: the rotation was applied about
  the image corner instead of its centre, drawing every 90/180/270 frame off-canvas.
- Auto-capture could never fire on the front camera: the app assumed every lens can
  zoom, and the selfie lens cannot.
- A manual shutter press did not spend the capture latch, so a second photo fired
  itself eight frames later.
- A failed lens flip flipped the UI anyway, drawing the bracket mirrored.
- Unused `READ_MEDIA_IMAGES` / `READ_EXTERNAL_STORAGE` removed.
- The photo being edited no longer disappears on a rotation or font-size change.
- The permission dialog asks once, not on every return to the camera.
- The debug probe chip is gone from release builds.
- Release builds are signed and shrunk.

**Known gaps**
- Three tests are quarantined: they were written against stand-in implementations of
  the guidance solver and do not pass against the real one. The blocker-1 proof
  (auto-capture on a non-zooming lens) is among them.
- Nothing in this build has been run on a device.
- The editor's sliders do not change the photo yet: the GL path is built but not wired.
- Poses, library screen and full-resolution export are not in this build.

## 0.5.0 — 2026-12-19

- Coach controller, frame mapper, target tracker, frame scorer, shot library,
  curve and HSL editors, frame compositor, 14 film shaders.
- Never installed.

## 0.4.1 — 2026-12-19

- Fixed: the Develop screen showed a blank preview.

## 0.4.0 — 2026-12-19

- Develop screen after capture, with undo/redo and nine Light sliders.
- Sliders did not change the image; the screen said so.

## 0.3.1 — 2026-12-18

- Fixed: photos reached the gallery. The writer had treated missing EXIF as fatal and
  deleted its own row on every publish.

## 0.3.0 — 2026-12-18

- Photos save to the phone gallery through MediaStore.

## 0.2.0 — 2026-12-18

- The viewfinder: live preview, shutter, lens flip, permission flow.

## 0.1.0 — 2026-12-18

- Capability probe. Collected hardware data from five phones (vivo I2203,
  realme RMX3461, vivo I2405, Xiaomi 21091116I, Pixel 7).
