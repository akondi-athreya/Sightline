# Framed-style AI Camera App for Android — Complete Build Plan

**Working name:** `Sightline` (locked 2026-12-18 — package id `app.sightline`. Not "Framed": see §14.1)
**Target:** Feature parity with *Framed – Take Aesthetic Photos* v2.0.1 (iOS, id6761207600) on Android.
**Constraint set:** Zero budget. Zero cloud. Native Kotlin + Jetpack Compose.
**Status:** Pre-P0. Nothing built yet.

---

## 0. The three laws of this project

Every decision below descends from these. If a task breaks one, cut the task.

1. **Nothing leaves the phone.** No backend, no cloud inference, no paid API at runtime, no user account. All models on-device, all rendering local. This is what keeps cost at ₹0 permanently and what makes the app feel instant.
2. **Non-destructive or it doesn't count.** The original (DNG where available, JPEG otherwise) is never overwritten. Every edit is a recipe that can be replayed. This is the single architectural decision that is expensive to retrofit.
3. **The camera lies until proven on a real phone.** No camera feature is "done" until it runs on a physical device from each tier. Emulator results are treated as invalid for camera behaviour.

---

## 1. What we are building (one paragraph)

A camera app whose wedge is **pre-shutter guidance**, not filters. Point it at a scene, tap scan, and it boxes the part worth shooting and tells you where to move, how far to zoom, when the shutter is armed. Or draw your own frame and it guides you into that instead. After the shot, a film-development editor (Light / Color / Effects / Frames / Specs / date stamp) with looks that are starting points, not presets. Plus 200+ pose silhouettes overlaid live on the viewfinder. Plus a library that stores every edit as a replayable recipe.

The three-stage flow is the product: **Point → Shoot → Develop.**

---

## 2. Feature inventory (the parity checklist)

Everything the iOS app does, marked with how we do it and how hard it is.

### 2.1 Capture

| Feature | Spec | Android approach | Difficulty |
|---|---|---|---|
| Viewfinder | Full-bleed live preview, 30 fps | `PreviewView` + `Preview` use case | Low |
| Aspect ratios | 3:4, 4:5, 1:1, 9:16 | Preview crop + `ImageCapture` crop rect | Low |
| Auto frame (✦ scan) | One tap → best composition + guidance | Saliency/subject model → candidate crop scoring → guidance solver | **High** |
| Your frame | Tap-drag a rect → guided into it | Target-rect geometry solver | Medium |
| Adjust frame | Resize/move target before shooting | Drag handles on Compose canvas overlay | Low |
| Live tracking | Frame stays pinned to subject while moving | IoU tracker + EMA smoothing on target rect | Medium |
| Shutter armed state | Glow + haptic when aligned | Alignment predicate with N-frame hysteresis | Low |
| RAW capture | DNG, ProRAW equivalent | CameraX 1.5 `OUTPUT_FORMAT_RAW_JPEG` | Medium |
| Manual shutter | 1/8000 – 1s where supported | `SENSOR_EXPOSURE_TIME` + `CONTROL_AE_MODE_OFF` | Medium |
| Manual ISO | Device min–max | `SENSOR_SENSITIVITY` | Medium |
| Exposure compensation | −3 to +3 EV | `CONTROL_AE_EXPOSURE_COMPENSATION` | Low |
| Manual focus | Optional, dioptre slider | `LENS_FOCUS_DISTANCE` | Low |
| Flash control | Auto / on / off | `FLASH_MODE` | Low |
| Selfie camera | Front lens, mirrored preview, un-mirrored save | `CameraSelector` + `setReversedHorizontal` | Low |
| Zoom | Optical lens switch + digital pinch | `CameraControl.setZoomRatio` + lens picker | Medium |
| Tap to focus | True AF point + lock | `FocusMeteringAction` | Low |
| Poses | 200+ silhouettes overlaid live | Compose overlay, scaled to person bbox | Medium (content) |

### 2.2 Develop (editor)

| Group | Controls | Implementation |
|---|---|---|
| Film looks | N1600, P400, RELIC, MONO + ours | `.cube` LUT, tetrahedral interp, per-look parameter set |
| Light | exposure, contrast, highlights, shadows, whites, blacks, fade, temperature, tint | Shader uniforms, tone-mapped in linear space |
| Color | HSL mixer (8 bands), colour grading, curves, calibration | Per-band hue windows; Fritsch–Carlson monotone cubic → 256-entry LUT |
| Effects | grain, halation, glow, light leaks, scratches, dust, motion, vignette | Multi-pass shader chain + seeded overlay textures |
| Frames | Plain, White, Paper, Black, Negative, Specs | Canvas compositing around the image |
| Specs | Prints lens + settings | Read back from EXIF/DNG metadata |
| Date stamp | From capture date, typographic | EXIF `DateTimeOriginal` + font assets |
| History | Every edit replayable from RAW | Recipe JSON, versioned |

### 2.3 Library and I/O

- Room-backed library; each entry = `{originalUri, recipeJson, thumbUri, createdAt, cameraMeta}`.
- Reopen → replay recipe against original at full res.
- Import from gallery (any JPEG/HEIF/DNG), including photos not shot in-app.
- Save to `MediaStore` with `IS_PENDING`, correct orientation, EXIF preserved.
- Share sheet → Instagram / WhatsApp / anywhere.
- No account, no sync, no upload. Ever.

### 2.4 Deliberately out of scope for v1

- Video recording, ProRes, panoramas.
- Social feed, profiles, cloud backup.
- Billing, paywall, trials, any monetisation. (Parked by instruction.)
- Tablet/foldable-specific layouts (phone-first; graceful, not optimised).
- iOS build.

---

## 3. Tech stack (pinned)

Versions are indicative — pin exact numbers at P0 and record them in `gradle/libs.versions.toml`.

| Layer | Choice | Why this one |
|---|---|---|
| Language | Kotlin 2.x, JDK 17 | Coroutines, value classes for the recipe model |
| UI | Jetpack Compose + Material 3 | Overlay-heavy UI, gestures, no XML |
| Camera | **CameraX 1.5.x** (`camera-core`, `camera-camera2`, `camera-lifecycle`, `camera-view`) | DNG + `Camera2Interop` in one API surface |
| Camera2 escape hatch | `Camera2Interop.Extender` | Manual ISO/shutter/focus |
| Vision | **ML Kit Subject Segmentation** + Object Detection & Tracking; **MediaPipe Tasks** (Image Segmenter, Pose Landmarker) as alternates | On-device, free, unlimited, no API key |
| Classical CV | OpenCV4Android (optional, only if ML Kit underperforms) | Horizon, lines, optical flow |
| GPU | GLES 3.0 shaders; AGSL `RuntimeShader` on API 33+ | Every film effect |
| LUT generation | Python + NumPy → `.cube` | No paid LUT packs |
| Pose assets | Blender + Mixamo poses + MakeHuman/Blender base mesh → rendered silhouettes | 200 assets, ₹0 |
| Persistence | Room + DataStore | Library + preferences |
| Images | Coil (Compose) | Thumbnails, decode |
| DI | Hilt | Module boundaries |
| EXIF | `androidx.exifinterface` | Read and write, orientation-safe |
| Async | Coroutines + Flow | Session state, render jobs |
| Testing | JUnit, Robolectric, Compose UI test, Macrobenchmark, `adb` | Zero cost |
| CI | GitHub Actions (free minutes) | Build + unit tests on push |
| Crash reporting | Firebase Crashlytics (Spark) — **optional, added last** | Must not gate any feature |

**Banned:** any cloud inference SDK, any paid camera SDK, any analytics that phones home with photos, RenderScript (removed from the platform).

**SDK levels:** `minSdk 26` (Android 8 — covers the Indian install base without punishing us), `targetSdk` latest stable, `compileSdk` matching.

---

## 4. Module map and build order

Gradle modules, and the dependency direction (arrows = "depends on").

```
:app
 ├── :feature-camera      → :camera, :coach, :pose, :core-ui
 ├── :feature-develop     → :render, :edit, :core-ui
 ├── :feature-library     → :library, :edit, :core-ui
 ├── :feature-onboarding  → :core-ui
 ├── :camera              (CameraX session, manual, RAW, aspect, selfie)
 ├── :coach               (analysis pipeline, guidance solver, tracker)
 ├── :pose                (asset registry, live overlay scaling)
 ├── :render              (GLES graph, LUT engine, tiled export)
 ├── :edit                (recipe model, Develop UI, presets)
 ├── :library             (Room, MediaStore I/O, thumbnails)
 └── :core-ui             (design tokens, components, gestures, haptics)
```

**Order of construction is not the order of the screen.** We build bottom-up along the dependency graph, but we *prove* each layer with a throwaway screen before the real one exists.

### 4.1 Sequence at a glance

```
P0  Foundations        ── repo, CI, capability probe, design tokens
     │
P1  Camera core        ── preview, capture, aspects, manual, RAW   [the spine]
     │
P2  Render engine      ── GLES graph, LUT, tiled export            [the other spine]
     │
     ├── P3 Develop UI ── Light/Color/Effects over the engine
     │        │
     │        └── P4 Finish ── frames, Specs, date stamp
     │
P5  Library            ── recipe persistence, replay, MediaStore
     │
P6  Coach              ── solver → tracker → auto-scan             [the wedge]
     │
P7  Poses              ── asset pipeline → live overlay
     │
P8  Integration polish ── flow, empty states, motion, haptics
     │
P9  Hardening          ── device matrix, memory, thermal, crash sweep
```

Rationale for that order:

- **P1 before everything** — if RAW/manual don't work on the target devices, half the editor's premise changes. Cheapest possible time to find out.
- **P2 before P3** — the editor UI is a skin over the render graph. Building sliders before the graph exists means rebuilding them.
- **P5 before P6** — the coach needs somewhere to put a shot, and the recipe model must exist before we decide what metadata the coach records (it feeds the Specs frame).
- **P6 before P7** — poses reuse the person-bbox detection from the coach.
- **P9 last, but the device matrix is written at P0** — you can't harden against devices you never listed.

---

## 5. Phase detail

Each phase has: goal, what gets built, files, exit criteria, traps, and an effort estimate in both **sessions with me** (code generation, unbuilt) and **dev-weeks** (on-device work by a human).

---

### P0 — Foundations (2 sessions · 1 dev-week)

**Goal:** a repo that builds, a device truth table, and a design vocabulary.

**Build**
- Empty Compose app, Hilt, version catalog, three build types (`debug`, `benchmark`, `release`).
- GitHub Actions: assemble + unit tests on push. Cache Gradle.
- **Device capability probe** — a single screen that dumps, per camera: `REQUEST_AVAILABLE_CAPABILITIES` (RAW?), ISO range, exposure range, focal lengths, lens facing, max resolution, `INFO_SUPPORTED_HARDWARE_LEVEL`, sensor orientation. Export as JSON.
- Design tokens in `:core-ui`: spacing, radii, type scale, dark-only palette, motion durations, haptic map.

**Files:** `settings.gradle.kts`, `libs.versions.toml`, `:core-ui/theme/*`, `:camera/DeviceCapabilityProbe.kt`, `.github/workflows/build.yml`

**Exit criteria**
- `./gradlew assembleDebug` green on a clean clone.
- Probe JSON collected from **at least 3 physical phones** (budget / mid / flagship), committed to `docs/devices/`.
- Named app, package id chosen, trademark search done (§14.1).

**Traps**
- Don't trust the emulator's virtual camera for capability data.
- `INFO_SUPPORTED_HARDWARE_LEVEL == LEGACY` means manual controls are mostly theatre — the probe must flag it.

---

### P1 — Camera core (4 sessions · 3 dev-weeks)

**Goal:** a camera that shoots correctly, on every test device, with controls that hide themselves when the hardware can't do them.

**Build**
- `CameraSession` — lifecycle-bound bind/unbind, lens switching, orientation via `setTargetRotation`.
- `CaptureController` — still capture, DNG+JPEG path, error surface.
- Aspect ratio system: preview crop + `ImageCapture` crop rect; selfie mirroring (preview mirrored, saved file not).
- Manual deck: ISO, shutter, EV, focus — wired through `Camera2Interop.Extender`, with `CONTROL_AE_MODE_OFF` applied *before* manual values, and a hard "AUTO" reset that re-enables AE.
- Zoom: optical lens picker (0.5×/1×/2×/3× where present) + pinch digital zoom.
- Tap-to-focus with `FocusMeteringAction` and focus lock.
- Flash modes.
- Capability gating: a `CameraCapabilities` object drives which controls render at all.

**Files:** `:camera/CameraSession.kt`, `CaptureController.kt`, `ManualControls.kt`, `AspectRatio.kt`, `LensPicker.kt`, `CameraCapabilities.kt`, `:feature-camera/CameraScreen.kt`, `ViewfinderOverlay.kt`

**Exit criteria**
- Shoots a correct, correctly-oriented JPEG on all 3 test devices, front and back.
- Shoots DNG+JPEG on the flagship; UI honestly hides RAW on devices without it.
- Manual ISO visibly changes exposure; "AUTO" restores it.
- No `CameraDevice.StateCallback` errors in a 50-shot burst.
- Rotation, backgrounding, and permission-denial all handled without a crash.

**Traps**
- Set `CONTROL_AE_MODE_OFF` **before** `SENSOR_SENSITIVITY`/`SENSOR_EXPOSURE_TIME`, or the values are ignored.
- `LENS_FOCUS_DISTANCE` is in **dioptres** (1/metres), inverted from intuition.
- `ImageCapture` and `Preview` must share a resolution/aspect strategy or you get letterboxing that doesn't match the saved crop.
- Front camera: if you mirror the saved file, the date stamp and Specs text render backwards.
- Some OEMs silently drop the RAW stream when flash is on. Detect, don't assume.
- Unbind in `ON_STOP`, rebind in `ON_START`, or you leak the camera and the next app can't open it.

---

### P2 — Render engine (5 sessions · 4 dev-weeks)

**Goal:** one look, rendered at 30 fps in preview and at full resolution on export, without running out of memory.

**Build**
- `RenderGraph`: ordered pass list, each pass a GL program; offscreen FBO ping-pong.
- Colour management: sRGB → linear on input, linear throughout, encode on output. Non-negotiable for halation and blur.
- LUT engine: `.cube` parser, 3D texture upload, tetrahedral interpolation in the fragment shader.
- Pass library: exposure, contrast (pivot), highlights/shadows (luma-masked), whites/blacks, fade, temp/tint (Bradford-ish), HSL 8-band, curves (256-entry LUT built from monotone cubic control points), colour grading (lift/gamma/gain), grain, halation (threshold → separable blur → tint → screen), glow, light leak (texture screen blend), scratches, dust, motion (directional blur), vignette.
- Tiled full-res export: split into tiles under `GL_MAX_TEXTURE_SIZE`, render each, stitch, write.
- Deterministic seeding so grain/leaks look identical between preview and export at matched scale.

**Files:** `:render/RenderGraph.kt`, `ShaderPass.kt`, `LutEngine.kt`, `CubeParser.kt`, `ToneCurve.kt`, `TiledExporter.kt`, `shaders/*.glsl`, `tools/lutgen/*.py`

**Exit criteria**
- A 12 MP JPEG renders through the full chain at ≥30 fps preview on the mid-tier phone.
- Export of a 50 MP image completes without OOM on an 8 GB device.
- Preview and export are visually identical (golden-image diff under a small threshold).
- Halation has no visible banding (proves linear-space work).

**Traps**
- Doing halation or glow in sRGB looks like a cheap blur. Decode to linear first.
- Grain scaled in screen pixels disappears at export resolution. Scale grain by image pixels, not viewport.
- Curves implemented with Catmull-Rom overshoot into clipping. Use monotone cubic (Fritsch–Carlson).
- A 50 MP `Bitmap` is ~200 MB as ARGB_8888. Never allocate one. Tile.
- `GL_MAX_TEXTURE_SIZE` on mid-range chips can be 4096 — the tiler must read it, not assume.
- Texture uploads on the main thread cause the first-slider-drag jank everyone notices.

---

### P3 — Develop UI (4 sessions · 3 dev-weeks)

**Goal:** the editor screen, driven entirely by the recipe model.

**Build**
- `EditRecipe` data model (§6) with versioning from day one.
- Develop screen: image viewport with pinch-zoom/pan, horizontal tool strip, contextual slider panel, before/after long-press, reset-per-tool, undo/redo stack.
- Tools: Looks (LUT carousel with strength), Light, Color (HSL + curves + grading), Effects.
- Debounced re-render at preview resolution; full-res only on export.
- Preset save/apply (user's own recipes).

**Files:** `:edit/EditRecipe.kt`, `RecipeSerializer.kt`, `UndoStack.kt`, `:feature-develop/DevelopScreen.kt`, `ToolStrip.kt`, `SliderPanel.kt`, `CurveEditor.kt`, `HslEditor.kt`, `LookCarousel.kt`

**Exit criteria**
- Every control moves the image within one frame of dragging.
- Recipe round-trips through JSON byte-identically.
- Undo/redo survives process death (persist the stack).
- Kill the app mid-edit, reopen, the edit is intact.

**Traps**
- Compose recomposition on every slider tick will tank fps. Hoist slider state, drive the shader from a `MutableState` read outside composition.
- Don't put the recipe in `SavedStateHandle` as one blob if it can grow — persist it, keep a pointer in state.
- The curve editor is the highest-fiddly UI in the app. Budget for it.

---

### P4 — Finish: frames, Specs, date stamp (2 sessions · 1.5 dev-weeks)

**Goal:** the output looks finished before it's shared.

**Build**
- Frame compositor: Plain, White, Paper, Black, Negative (inverted border), Specs. Margin ratios scale with image size, not screen size.
- Specs text: read `FNumber`, `ExposureTime`, `ISO`, `FocalLength`, `Model`, `LensModel` from EXIF/DNG; format as a typographic block; fall back gracefully when metadata is missing.
- Date stamp: `DateTimeOriginal`, font choice, placement presets.
- Optional text/logo slot (user's own).

**Files:** `:edit/FrameCompositor.kt`, `SpecsFormatter.kt`, `:feature-develop/FramePicker.kt`

**Exit criteria**
- Frames render correctly at 1:1 and 9:16, at 12 MP and 50 MP.
- Specs block never prints "null" — degrades to a shorter line.
- Front-camera shots don't show mirrored text.

**Traps**
- Many Android JPEGs lack `LensModel`. Read DNG `EXIF` too, then fall back to device model.
- Frame margins computed in screen dp break at export. Compute in image percentage.

---

### P5 — Library and persistence (3 sessions · 2 dev-weeks)

**Goal:** the loop closes. Shoot → edit → save → reopen → re-edit from the original.

**Build**
- Room schema: `Shot(id, originalUri, jpegUri, recipeJson, thumbUri, createdAt, width, height, source)`. Migrations from v1.
- Thumbnail generation off the main thread, Coil cache.
- Replay: open entry → decode original → apply recipe → editor at last state.
- Import from gallery (JPEG/HEIF/DNG) with orientation normalisation.
- Save to `MediaStore` with `IS_PENDING`, correct `RELATIVE_PATH`, EXIF copied, orientation applied.
- Share intent.
- Delete (with confirmation), storage-usage display.

**Files:** `:library/ShotEntity.kt`, `ShotDao.kt`, `LibraryRepository.kt`, `MediaStoreWriter.kt`, `Thumbnailer.kt`, `:feature-library/LibraryScreen.kt`

**Exit criteria**
- 100 shots imported and re-edited without memory growth.
- Saved file opens correctly in Google Photos, Instagram, and a desktop viewer.
- Deleting a shot removes the original, the export, and the thumbnail — no orphans.
- `READ_MEDIA_IMAGES` (33+) and legacy path both work.

**Traps**
- Copy EXIF orientation into the exported file, or half your gallery imports appear sideways.
- `MediaStore` writes need `IS_PENDING = 1` then `0`, or other apps see half-written files.
- If the user deletes the original from the gallery, the recipe is dead. Keep a private copy of the original in app storage, and say so in the UI.

---

### P6 — The coach (6 sessions · 5 dev-weeks)

**Goal:** the wedge. It must feel decisive, never jittery, and never lie.

**Build, in this order — do not reorder:**

1. **Geometry solver (no model).** Input: subject bbox `S`, target rect `T` (both normalised). Output: one instruction from a closed verb set — `MOVE_LEFT`, `MOVE_RIGHT`, `MOVE_UP`, `MOVE_DOWN`, `ZOOM_IN`, `ZOOM_OUT`, `TILT_UP`, `TILT_DOWN`, `STEP_CLOSER`, `STEP_BACK`, `LEVEL_HORIZON`, `HOLD_STILL`, `ALIGNED`. Rules: priority order, per-verb thresholds, EMA smoothing, 5-frame hysteresis before state change, cooldown so a prompt doesn't flicker, "aligned" only after N stable frames.
2. **Draw-your-own-frame.** User drags a rect on the viewfinder → that's `T`. Everything else is already built. **This is the demo that proves the product.**
3. **Live tracking.** IoU tracker over detection output; when detection drops a frame, coast on optical flow / previous bbox; re-acquire. Prevents the box from jumping.
4. **Auto-scan.** On ✦ tap: run subject/saliency detection once, generate candidate crops (grid at the 4 aspect ratios), score each on — subject on thirds/phi intersections, headroom, negative-space balance, edge tangency penalty, horizon alignment, highlight/shadow clipping, saliency coverage. Pick the best, hand it to the solver as `T`.
5. **Armed shutter.** Glow + haptic when `ALIGNED` holds; optional auto-capture after a dwell.

**Files:** `:coach/GuidanceSolver.kt`, `GuidanceState.kt`, `FrameScorer.kt`, `TargetTracker.kt`, `SubjectDetector.kt`, `SceneAnalyzer.kt`, `HorizonEstimator.kt`, `:feature-camera/GuidanceOverlay.kt`, `PromptBar.kt`

**Exit criteria**
- Draw-frame mode converges in **under 4 seconds** on 20 varied scenes.
- Zero prompt flicker in a 30-second pan (measured: no verb changes faster than 250 ms).
- Auto-scan's chosen frame is never obviously wrong (eyeball test, 50 scenes, ≥80% "would shoot that").
- Pipeline runs at ≥10 fps analysis on the mid-tier phone without heating the body past warm.
- Battery: 5-minute session < 8% drain.

**Traps**
- **Do not build auto-scan first.** Without the solver, auto-scan is unmeasurable.
- Guidance in *camera* coordinates vs *screen* coordinates is the #1 source of "it tells me to go the wrong way". Write the transform once, test it, never inline it.
- Portrait vs landscape sensor orientation flips your dx/dy. Test both.
- Analysis at full resolution will melt the phone. 640×480, `STRATEGY_KEEP_ONLY_LATEST`, close images promptly or the pipeline stalls.
- "Aligned" without hysteresis makes the shutter strobe.

---

### P7 — Poses (3 sessions · 3 dev-weeks)

**Goal:** 200+ silhouettes, live on the viewfinder, aligned to a real person.

**Build**
- Asset pipeline (Blender script): rig one base human mesh, apply Mixamo poses, render flat silhouettes at 1024 px, export PNG + metadata `{id, category, facing, anchors: head/hands/feet}`.
- Pose registry + category browser (solo, couple, group, travel, selfie, seated).
- Live overlay: detect person bbox → scale/position silhouette to match height and foot line → opacity slider → lock/unlock → snapshot into the frame as a guide, not part of the photo.
- Favourites.

**Files:** `:pose/PoseRegistry.kt`, `PoseOverlay.kt`, `PoseMatcher.kt`, `assets/poses/*`, `tools/poses/render_poses.py`

**Exit criteria**
- 200 assets load without jank (lazy, memory-capped).
- Overlay aligns to a standing adult within a head-width of error at 2 m.
- Silhouette never appears in the saved photo.
- Every asset has a documented licence/provenance (see §14.2).

**Traps**
- Couple/group poses need *two* bboxes. Detect first, decide layout second.
- Silhouettes scaled by screen height look wrong on tall phones. Scale to the subject bbox.
- 200 PNGs at 1024 px is ~40 MB if careless. WebP or downscale.

---

### P8 — Integration and polish (2 sessions · 1.5 dev-weeks)

**Goal:** it feels like one app, not six modules.

**Build**
- Navigation graph: camera → develop → library, with the shot as the pivot.
- Post-capture transition (thumbnail flies into the corner), haptics map, sound-free by default.
- Empty states, permission-denial flows, first-run walkthrough of ✦.
- Accessibility: content descriptions on every control, min 48 dp targets, no colour-only state.
- Dark-only theme, edge-to-edge, cutout handling.

**Exit criteria**
- Full loop in under 15 seconds: open → scan → shoot → apply look → frame → save → share.
- Every interactive element reachable by TalkBack with a sensible label.
- No dead ends: every screen has a way back.

---

### P9 — Hardening (3 sessions · 2 dev-weeks)

**Goal:** it doesn't crash, doesn't heat, doesn't leak.

**Build**
- Device matrix run (all probe devices × the flows that device supports).
- Memory profiling on import of a 50 MP image and a 100-shot library.
- Thermal check: 10-minute session, log battery temperature.
- Crash sweep: rotate, background, deny permission, revoke mid-session, low storage, kill during export.
- Macrobenchmark: cold start, first frame, capture-to-save.
- Optional: Crashlytics wired behind a build flag.

**Exit criteria**
- Zero crashes across the matrix.
- Cold start < 1.5 s on mid-tier; first preview frame < 700 ms.
- No ANR.
- Export of 50 MP completes in < 6 s with no OOM.

---

## 6. The edit recipe — the spine of the app

Get this wrong and every phase after P3 pays for it. Define it before writing editor code.

```jsonc
{
  "version": 1,
  "source": { "uri": "content://...", "width": 4032, "height": 3024, "format": "dng" },
  "crop": { "x": 0.05, "y": 0.0, "w": 0.9, "h": 1.0, "aspect": "4:5", "rotation": 0 },
  "look": { "id": "p400", "strength": 0.8 },
  "light": { "exposure": 0.15, "contrast": 0.10, "highlights": -0.20, "shadows": 0.25,
             "whites": 0.05, "blacks": -0.10, "fade": 0.12,
             "temperature": 0.05, "tint": -0.02 },
  "color": {
    "hsl": { "red": {"h":0,"s":0,"l":0}, "orange": {...}, "yellow": {...}, "green": {...},
             "aqua": {...}, "blue": {...}, "purple": {...}, "magenta": {...} },
    "curves": { "rgb": [[0,0],[0.25,0.22],[0.75,0.80],[1,1]],
                "r": [...], "g": [...], "b": [...] },
    "grading": { "shadows": {"h":200,"s":0.1,"l":0}, "midtones": {...}, "highlights": {...} },
    "calibration": { "redPrimary": 0, "greenPrimary": 0, "bluePrimary": 0 }
  },
  "effects": { "grain": {"amount":0.3,"size":1.0,"roughness":0.5},
               "halation": {"amount":0.25,"threshold":0.75,"radius":0.6},
               "glow": {"amount":0.1,"radius":0.4},
               "leak": {"id":"leak_03","amount":0.2,"seed":42},
               "scratches": {"amount":0.05,"seed":7},
               "dust": {"amount":0.04,"seed":11},
               "motion": {"amount":0.0,"angle":0},
               "vignette": {"amount":0.2,"midpoint":0.5,"roundness":0.5} },
  "frame": { "id": "specs", "margin": 0.06, "dateStamp": {"enabled":true,"font":"mono","format":"dd.MM.yyyy"} },
  "meta": { "capturedAt": "2026-12-18T11:20:00+05:30", "iso": 100, "shutter": "1/250",
            "fNumber": 1.8, "focalLength": 6.86, "lens": "wide", "device": "Pixel 8" }
}
```

**Rules**
- Every field optional; missing = default. Never fail to render because a key is absent.
- `version` bumps on breaking change, with a migration function per hop.
- The recipe is **the** source of truth. Bitmaps are cache.
- Deterministic: same recipe + same source = same pixels, every time. Seeds are stored, not random.

---

## 7. The guidance solver, precisely

This is the part that decides whether the product works. Specify it before coding it.

**Inputs (normalised 0–1, origin top-left):**
- `S` — subject bbox from detection
- `T` — target rect (from draw mode, or from auto-scan)
- `roll` — device roll in degrees from `TYPE_GRAVITY`
- `clippedHi`, `clippedLo` — histogram fractions

**Derived:**
```
dx    = T.cx - S.cx
dy    = T.cy - S.cy
scale = T.h  / S.h          // >1 means target is bigger than subject
```

**Verb selection (first match wins):**
1. `clippedHi > 0.05` → `REDUCE_EXPOSURE` (with EV nudge)
2. `|roll| > 1.5°` → `LEVEL_HORIZON`
3. `scale > 1.25` → `ZOOM_IN` / `STEP_CLOSER` (choose by which lens is active)
4. `scale < 0.80` → `ZOOM_OUT` / `STEP_BACK`
5. `|dx| > 0.07` → `MOVE_LEFT` / `MOVE_RIGHT`
6. `|dy| > 0.07` → `MOVE_UP` / `MOVE_DOWN`
7. else → `HOLD_STILL`, and if held for ≥5 frames → `ALIGNED`

**Stability rules**
- EMA on `S` (α ≈ 0.35) before anything else.
- A verb must persist 250 ms before it's shown.
- `ALIGNED` requires 5 consecutive aligned frames; losing it requires 3 bad frames.
- Never show two verbs at once. One instruction, one direction.

**Why this works as a product:** the user never has to understand composition. They get one instruction at a time and the shutter rewards them.

---

## 8. Repository layout

```
aperture/
├── app/
├── core-ui/
├── camera/
├── coach/
├── pose/
├── render/
├── edit/
├── library/
├── feature-camera/
├── feature-develop/
├── feature-library/
├── feature-onboarding/
├── tools/
│   ├── lutgen/            # Python → .cube
│   ├── poses/             # Blender render pipeline
│   └── devicetest/        # adb scripts, matrix runner
├── docs/
│   ├── devices/           # capability probe JSON per phone
│   ├── recipe.md          # §6, canonical
│   ├── guidance.md        # §7, canonical
│   └── decisions/         # one ADR per hard call
└── gradle/libs.versions.toml
```

---

## 9. Testing with zero budget

| Layer | Method | Cost |
|---|---|---|
| Solver | Pure-function unit tests, table-driven, no Android | ₹0 |
| Recipe | Round-trip JSON, migration tests, fuzz missing keys | ₹0 |
| Shaders | Golden-image regression: fixed input PNG → expected output PNG, compare with tolerance | ₹0 |
| Camera | Manual on 3+ physical devices; probe JSON as ground truth | ₹0 (borrowed phones) |
| UI | Compose UI tests for the Develop screen and library | ₹0 |
| Perf | Macrobenchmark on device; `adb shell dumpsys gfxinfo` | ₹0 |
| Device coverage | Firebase Test Lab free daily quota (Robo only — not for camera) | ₹0 |
| CI | GitHub Actions on push: assemble + unit tests | ₹0 |

**The golden-image harness is the highest-value test you will write.** It's the only way to know a shader change didn't break a look, and it costs nothing but disk.

---

## 10. Things to remember (the gotcha list)

**Camera**
- `CONTROL_AE_MODE_OFF` before manual values, always.
- Focus distance is dioptres.
- Unbind on `ON_STOP`, rebind on `ON_START`.
- `LEGACY` hardware level = pretend-manual controls; gate them.
- Front camera mirroring: preview mirrored, file not, text never.
- OEMs drop RAW+flash combinations silently.
- `setTargetRotation` on `ImageCapture` *and* `Preview`, or the shot is sideways.

**Rendering**
- Linear light for anything involving blur.
- Grain sized in image pixels, not viewport pixels.
- Monotone cubic curves, not Catmull-Rom.
- Never allocate a full-res `Bitmap` for a 50 MP source.
- Read `GL_MAX_TEXTURE_SIZE`; tile against it.
- Upload textures off the main thread.

**Storage**
- `IS_PENDING` protocol for `MediaStore`.
- EXIF orientation must be baked in or copied correctly on export.
- Keep a private copy of the original; the gallery copy can vanish.
- No orphans on delete.

**Compose**
- Hoist slider state; never recompose the image on every tick.
- Don't hold bitmaps in `remember` across config changes — leak city.
- Gestures: use `pointerInput` with explicit `awaitPointerEventScope`, not nested detectors.

**Product**
- The ✦ button is the brand. It must feel instant and never hesitate.
- One instruction at a time.
- A shot must be saveable without any edit. Always.

---

## 11. Things you must not miss (the "if this is missing, it failed" list)

1. **The capability probe at P0.** Without it every later phase is guesswork.
2. **The recipe model before the editor UI.** Retrofitting non-destructive edits is a rewrite.
3. **The solver before auto-scan.** Otherwise the wedge is untestable.
4. **Draw-your-own-frame as a shippable feature,** not a fallback. It may end up the most-used path.
5. **Golden-image tests before you ship a second look.**
6. **A private copy of the original file** — recipes are worthless without their source.
7. **EXIF preservation on export.** Photographers notice immediately.
8. **Honest capability gating.** A greyed-out "RAW" that does nothing is worse than no RAW button.
9. **Hysteresis on every guidance state.** Flicker reads as broken, not clever.
10. **One-handed reach.** Shutter and ✦ within thumb range on a 6.7" phone.
11. **Zero network calls.** Verify with a proxy; the app must work in airplane mode forever.
12. **Asset provenance file** for poses and LUTs — where each came from, under what licence.

---

## 12. Risk register

| Risk | Likelihood | Impact | Mitigation |
|---|---|---|---|
| Target device lacks RAW / manual | High | High | Probe at P0; gate UI; design the editor to work from JPEG identically |
| Shader perf on mid-tier | Medium | High | Preview at reduced res; profile weekly; a "fast mode" that disables halation/leaks |
| 50 MP export OOM | High | High | Tiled renderer, hard cap with a warning above a size threshold |
| Guidance feels wrong | Medium | Critical | Draw-frame first; 50-scene eyeball test; one verb at a time |
| Compose recomposition jank in Develop | High | Medium | Hoisted state, shader-driven, benchmark in CI |
| 200 pose assets are slow to produce | Medium | Medium | Blender script from day one; ship 60 in v1 if needed |
| Camera2 quirks per OEM | High | Medium | Device matrix, per-OEM flags, graceful degrade |
| Scope creep (video, social, cloud) | High | High | §2.4 is a contract |

---

## 13. Effort summary

| Phase | Sessions with me (unbuilt code) | Dev-weeks (on-device, 1 dev) | Cumulative |
|---|---|---|---|
| P0 Foundations | 2 | 1 | 1 |
| P1 Camera core | 4 | 3 | 4 |
| P2 Render engine | 5 | 4 | 8 |
| P3 Develop UI | 4 | 3 | 11 |
| P4 Finish | 2 | 1.5 | 12.5 |
| P5 Library | 3 | 2 | 14.5 |
| P6 Coach | 6 | 5 | 19.5 |
| P7 Poses | 3 | 3 | 22.5 |
| P8 Integration | 2 | 1.5 | 24 |
| P9 Hardening | 3 | 2 | 26 |

**Solo, sequential: ~26 dev-weeks.** Two devs splitting P2∥P3 and P6∥P7 after P1: **~15–16 weeks.** My code generation adds ~34 sessions total, spread across the build; it compresses the typing, not the on-device verification.

---

## 14. Legal and naming (do this at P0, not later)

**14.1 Name — RESOLVED.** The name is **Sightline**, package id `app.sightline`. This was chosen over the original app's name deliberately: two apps called "Framed" already exist on the App Store, and one of them — a pose-overlay camera — holds `com.framed.app` on Google Play. Do not use that name or that package id. Before publishing, re-check the Play Store and the trademark registry for "Sightline" in the Photo & Video class.

**14.2 Assets.** Silhouettes, LUTs, fonts, and overlay textures all need provenance. Keep `docs/ASSETS.md` with source + licence per file. Fonts: only OFL/Apache-licensed (Inter, JetBrains Mono, IBM Plex). Do not lift the original app's silhouettes, LUTs, or copy.

**14.3 Features vs expression.** Feature ideas aren't protected; assets, copy, and the distinctive UI are. Write our own strings, draw our own icons.

---

## 15. What I need from you to start P0

1. **Device list** — models you own or can borrow, and which is your daily driver.
2. **Machine** — do you have Android Studio + JDK 17 installed and working?
3. **Name decision** — pick a codename now; the package id can't be changed later.
4. **Pose content** — is a weekend of Blender acceptable, or do you want me to plan a smaller v1 set (60 poses)?

Answer those four and I'll generate P0 in one pass: repo skeleton, version catalog, CI, design tokens, and the capability probe.

---

*Plan version 1.0 — 2026-12-18. Scope frozen at §2.4; changes to §6 and §7 need an ADR.*
