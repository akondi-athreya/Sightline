# Changelog

Every APK handed over, newest first. Version scheme: `0.MINOR.PATCH`
(pre-1.0, so the minor number moves for features and the patch for fixes).
`versionCode` is the git commit count, so it always increases and never collides.

## Next

- The big button is alive: it opens like paper petals, shuts for the photo, turns while it looks for frames, and fills with yellow as you get closer to the box.
- "Customize shutter" under More: four looks, each shown clicking, finding several and taking its own photo. Your choice is kept.
- New button "Best spot": tap where a tree, a pot or a person meets the ground, and an orange circle shows where to stand. If there is none, it says why.
- Hold the big button: it finds frames in more photos, outdoors too.
- The "Wide" button is gone. Wide is in the rainbow, left of 1x, on phones that share their wide lens with apps.
- More phones get that: also those that offer the wide lens through a second camera that zooms out by itself.
- The speed in a report no longer counts the time you were away from the camera, and it says what lay over the camera and for how long.
- A touch that was cut off by leaving the app can no longer hold back the next photo.
- The yellow box stays on what you point at, like a branch or leaves, and no longer slides off to the sky behind.
- It comes closer around one clear thing, even a green branch among green leaves. Views and streets keep their wide frame.
- It shows up by itself more often outdoors.

## 0.9.17 — 2027-01-02

- Hold the big button: it takes the photo and finds more good photos inside it. "Find more" does the same after a normal photo.
- Better yellow boxes for pets, food, night lights and small things.
- Where to stand: an orange circle on the floor shows by itself when a few steps make a better photo. Switch it off under More.
- "Wide" opens your phone's own camera, for phones that keep their wide lens to themselves.
- Each photo inside a photo can be kept from here, or taken again with "Go closer". The whole photo always stays.
- The tick at the zoom stops is one that every phone can play.
- On the way to a photo the shutter takes what is in the yellow box.
- A small thing on a plain wall gets a tighter box. Bare walls stay quiet.

## 0.9.16 — 2027-01-02

- New zoom: a half circle around the shutter. Slide right to zoom in, left to zoom out.
- Tap 2, 5 or 10 to jump there. Tap the yellow number to go back to 1x.
- When a photo is taken, colour runs out of the box over the whole screen.
- A photo from the shutter no longer shows an old yellow box with "Got it!".
- Where to stand (trial): it asks you to tip the phone down when the circle is too low to see.

(0.9.15 was never handed over.)

## 0.9.14 — 2027-01-01

- Better picks: it says "Try another spot" on blank walls and dull places much more often.
- It no longer thinks it sees a person where there is nobody.
- Tap twice again and you get a different suggestion.
- No white border around your last photo.

On Android 9 the app could never ask to save to the gallery, so photos stayed inside the app; now it asks.
"Next spot?" shows when you stay at a photo you just took. One new model (`frame_picker.tflite`) replaces two,
and EfficientDet-Lite0 finds people and things. Measured on a computer only so far: project_docs/04.

## 0.9.13 — 2027-01-01

- Zoom does more with a small swipe: 10x to 1x in one short move.
- "Flip" is in the right corner, and 1x sits above the shutter.
- Rounder corners on your photos.
- Pinch a saved photo, or tap it twice, to look closer.

Test builds also have a trial under More: "Where to stand".

## 0.9.12 — 2027-01-01

- "Flip" is at the bottom, next to the shutter.
- Zoom with your thumb: hold 1x and go up or down. A tap goes back to 1x.
- Tap a spot for its light, then move your finger up or down for brighter or darker.
- Tap twice to get a photo suggested. No photo is taken by itself while you change something.

A single tap used to look for a photo or dismiss the box; that is the double tap now. The light is kept
while you aim, and goes back to automatic when you point somewhere else.

## 0.9.11 — 2027-01-01

- New versions come to you: a pop-up offers them, downloads and installs.
- No photo is taken by itself behind the pop-up or a share sheet.

Test builds only. The release app has no internet permission.

## 0.9.10 — 2027-01-01

What the first try on a real phone asked for.
- "Flip" is on the camera screen, next to "More".
- The wide lens works, also on phones that offer it as a camera of its own: tap the zoom.
- Flash, shape and grid are remembered when the app is closed.
- Swipe from photo to photo.
- "Cooling down" only when the phone is close to shutting things off; before that it just looks less often.
- A second model (idealo's NIMA, Apache 2.0) turns down scenes that aren't worth a photo. Tapping still
  gives a box anywhere.

## 0.9.9 — 2027-01-01

The first test app of v1: almost everything inside is new.

**The loop**
- The box sits on the right thing and sticks to the scene. It used to be drawn turned by 90 degrees.
- Hold still and it looks by itself; bring the box to the middle and it takes exactly one photo.
- Light never blocks a photo, a failed photo is tried again, and zoom stays where the sensor is sharp.
- The saved photo is the box, lined up again after the shot. The whole photo is kept next to it.

**Choosing the photo**
- A model trained on photos that people rated picks the frame, in any scene. A person stays whole.
- On 200 rated photos the app's choice scores 3.38 of 5, the biggest frame 3.07.

**The look**
- Everything turns grey except the photo, in a hand-drawn yellow box, with one handwritten word.
  Slow phones darken the outside instead.
- Three buttons; flash, selfie camera, shape and grid are behind "More".
- New library and editor in the same hand. Edits go to the gallery and can be changed later.

**All phones**
- Hold the phone sideways for a wide photo: the words turn with you, the box is chosen for the wide
  view and the photo opens upright.
- CI walks through the app on a basic (Android 9), a mid (Android 12) and a flagship (Android 16)
  virtual phone.
- Leaving right after the shutter keeps the photo; a camera that stops answering is opened again;
  cameras with a broken clock work; a hot phone rests.

## 0.9.8 — 2026-12-26

The build with the new UI and the fixed frame logic.

**UI — rebuilt from research**
- The shutter is the only large white mass; everything else is a 24 dp glyph at 70% white.
- One scrim pill for the lens stops (the old loose text measured ~1.3:1 on a bright sky).
- Five ordered type steps; three motions, none over 300 ms; every spacing value on the 4 dp grid.

**Frame logic**
- **The box follows the hand.** Its position had its own filter: alpha 1.0 when the user is
  moving (settles in one frame instead of seven), 0.08 when still (absorbs the detector's
  jitter). Measured: a 10% step went 7 frames → 1; panning lag 9.3% → 0%.
- **The frame is smaller and better composed** — 39.9% of the picture → 32.9% on the traced
  scene. Three new terms score the photograph: scene share, subject containment (on the
  subject's core, so a face crop beats a waist-up slice), content fill.
- A successful capture no longer logs "gave up": the guard counted ARMED → CAPTURING as the
  give-up edge, so every automatic photo was followed 1 ms later by a warning.

**Editor**
- The recipe is mapped against the image that exists (grain, halation and glow were computed
  for a 1x1 image at scale 1.0).
- Five sliders that moved a uniform and no pixel — curve, look, leak, scratches, dust — are
  off the screen rather than pretending.
- The preview's source hand-over was one-shot (a dropped post froze the bitmap forever) and
  nothing forwarded the surface lifecycle (a resume killed the GL context).

**Not included**
- The trained aesthetic ranker. Two training runs scored SRCC 0.20 and -0.02 against human
  ratings — chance level. It is not wired in; the rules-based finder is what runs.

## 0.9.7 — 2026-12-23

The build where the yellow frame is finally a frame.

**Fixed — the frame itself**
- **Every recommended frame was a full-height band.** One expression,
  `maxHeight = if (na <= 1f) 1f else 1f / na`, was always `1.0` on a landscape sensor, so
  every candidate spanned the whole picture and the placement clamp pinned it to the top.
  No scoring change could have fixed it. A 6% edge margin now turns the strip into a
  rectangle: the traced scene yields a 3:4 frame, 0.495 x 0.880 of the picture, with a
  centre to aim at.
- **The box now sticks to the scene.** It was drawn at the crop chosen at scan time,
  pinned to the buffer while the picture slid underneath — which is what "the box does not
  pan" meant. The coach publishes the frame's live position and the overlay draws that.
- **The instruction stops flip-flopping.** Hysteresis (enter at 0.07, release at 0.05,
  reverse only after 0.12 of travel) and at most one reversal every 24 frames. The traced
  wobble produced four instruction changes a second; it now produces one.
- **"Nothing worth framing here"** is a real state, with a busy ring on the sparkle while a
  scan runs. No path ends in silence any more.

**Added**
- **`AestheticFinder`** — the frame-finding algorithm rewritten from the owner's spec: real
  photographic aspects, an edge margin so a frame is never a band, anchored on the subject
  or the most salient region, deterministic, and it says *why* it chose a frame. It refuses
  a featureless scene rather than framing a blank wall.
- The chosen aspect now actually crops the saved photo; the editor's export renders the look
  at full resolution; the library screen is reachable.

**Known gaps**
- Poses are not built.
- Nothing in this build has run on a phone.

## 0.9.6 — 2026-12-22

The first build that works the way the iPhone app does.

**The interaction, rebuilt**
- The yellow frame is now a **crop of what is already on screen**, sized by the analysis —
  a detail on one scene, a third of the picture on another. No fixed size anywhere.
- **Aligned means the frame has reached the centre of the viewfinder.** On that edge the app
  issues **one** zoom to realise the frame, then takes **exactly one** photo.
- **"Step back" and "Step closer" are gone.** You may be against a wall or on a cliff edge.
  When the subject is larger than any good frame, the app frames a part of it instead.
- The frame is drawn the way the recording shows it: rounded, 4 dp yellow, a corner handle,
  a horizon line, and the two captions. The mode strip is gone; `X` cancels.

**Zoom limited by the sensor, not the lens**
- Ceiling = `min(sensorWidth / outputWidth, sensorHeight / outputHeight)`. On a 4000x3000
  mid-range sensor saving 1080x1440 that is **2.08x**; on a flagship, 4.25x. Past it the app
  crops instead of zooming and says once why. The 5x chip disappears when the sensor cannot
  back it up.

**Tests**
- 43 tests rewritten from the old rule to the new one; 29 mutations prove each can fail.
- The 7 ignored coach tests are re-enabled — they pass against the redesigned controller.
- 229 coach tests, 0 failures.

**Not yet proven**
- None of this has run on a phone.

## 0.9.5 — 2026-12-22

The first build where the core loop is reachable at all.

**Fixed — the reason the yellow box never worked**
- A target could be chosen that the detected subject could never occupy: the traced
  target was `0.31,0.00–0.66,0.84` against a subject at `0.00,0.38–0.48,1.00`. No phone
  movement can put a subject inside a box that does not contain it, so "aligned" was
  unreachable and the auto-click could never fire. Candidates are now grown to contain
  the subject, or dropped and reported as "no scoreable scene".
- A subject clipped by the frame edge was told to zoom in — which moves it further from
  the target and can never make it smaller. It is now told to step back.
- Size was judged on height alone, so a subject 1.38x wider than its target still read as
  "too small". Both axes are judged; when they disagree the app stops asking for zoom.
- A zoom that moved the lens without changing the picture is now detected and abandoned
  instead of climbing to the lens maximum and going silent.
- Zoom is bounded at five commands per target, then "The lens cannot fix this — press the
  shutter".
- Scan scored only the newest frame while the detector is throttled to 10/s, so retries
  inside one dead window could never succeed. It now scores the newest frame that has a
  subject, within 1.5 s.
- A camera frame released on a shut-down thread pool threw `RejectedExecutionException`
  300 ms after every capture. The teardown now unbinds before closing the pool.
- The bracket now logs whether it was drawn (`coach.target.drawn` / `coach.target.dropped`).

**Fixed — updates**
- A shared debug keystore, so an update installs over the last build. **The first install
  of this build needs one uninstall**, because the signing key changes once.

**Not yet proven**
- None of this has run on a phone. The loop reaches ARMED and fires exactly one capture in
  the replay of the real session, but the yellow bracket has still never been seen on
  screen.
- The editor still saves the original photo; the GL preview is not wired yet.
- Poses, the library screen and full-resolution export are not built.

## Unreleased — next build

**Fixed**
- **Updates now install over the previous build.** The CI runner generated a fresh debug signing
  key on every run, so each APK was signed differently and Android refused the update with
  "app was not installed". A shared debug keystore is now committed and every build uses it.
  **One-time cost:** the first build with this fix must still be installed after uninstalling,
  because the key changes once. Every build after that updates in place.

## 0.9.4 — 2026-12-21

The build that tells me what happened.

**Added**
- **Session recorder.** Every camera event, every coach decision, every tap — including taps
  on disabled controls, which are a bug signal — plus every error, with timestamps.
  136 call sites across the camera, coach and UI.
- **"Save session report"** on the self-test screen: one file with the device header, the
  self-test results and the trace, opened straight into the share sheet. No more describing.
- 2000-line ring buffer, oldest dropped first: a session's last minutes explain a bug, not
  its first minutes.
- The camera, its bind, lens switches, zoom applied vs requested, captures with file size and
  gallery outcome, and every failure with its exception class.

**Fixed**
- The self-test bound the camera off the main thread and failed with
  `IllegalStateException: Not in application's main thread`, taking nine checks with it.
- `CaptureController` returned a value where it had to return early, widening the use case's
  inferred type and breaking the capture call.
- `CameraPermissionState` set both refusal flags at once, contradicting its own contract.

**Known gaps**
- The editor's preview still shows the bitmap with a notice; the GL surface is not wired to
  the new pass factory yet.
- The saved photo is still the original.

## 0.9.2 — 2026-12-21

The build you can test yourself, and the first one where the editor can actually render.

**Added**
- **On-device self-test.** A debug chip on the camera screen runs 14 automated checks —
  camera bind, analysis frames, the person detector, bracket projection, coaching, capture,
  gallery write, storage permission, GL — and writes a JSON report you can send back.
  No more "install it and tell me what you see".
- Manual zoom: pinch, plus `0.5x / 1x / 2x` chips. Touching zoom stops the coach zooming
  until your next ✦ scan.
- `StandardPassFactory` — the GL renderer's missing keystone. Nothing in the project ever
  implemented it, so the editor has never drawn a pixel. 17 passes, sampler-only contract.

**Fixed**
- **The yellow bracket.** `setPreviewGeometry` accepted `NaN` (a 0×0 layout reports `0f/0f`),
  and `NaN <= 0` is false, so the bad value installed itself permanently and every
  projection returned an empty rect that was then dropped in silence.
- The aspect chip now shows the chosen ratio and is honest that the photo is not cropped yet.
- A capture no longer ejects you into the editor; the thumbnail fills in and opens it.
- `Photo` exits guidance from every mode, including the one it used to ignore.
- The mode strip no longer claims `Photo` while a bracket is up, and `Scan` is disabled
  when the camera cannot analyse frames.
- The zoom readout shows the applied ratio, never the lens maximum.
- A failed capability probe no longer hides the flip button.
- On Android 9 the gallery save now asks for the storage permission instead of failing.
- Orphaned masters in app-private storage can finally be swept (they leaked ~1 GB per 300 shots).
- Four tests that could never fail were repaired; four `@Ignore` entries that were not even
  tests are now real tests. Two surviving mutants (the zoom guard, the position dead-band)
  are now killed.

**Known gaps**
- The editor preview renders through GL only once `DevelopPreview` is wired to the factory;
  until then it shows the bitmap with a visible notice.
- The saved photo is still the original — the editor says so on screen rather than pretending.
- Poses, the library screen and full-resolution export are not in this build.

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
