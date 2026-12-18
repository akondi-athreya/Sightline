# Independent QA — Sightline `:camera` module (session, capture, geometry)

Date: 2026-12-18 · Reviewer: independent QA (did not write this code)
Verdict: **FAIL**

Toolchain actually used (all installed under /tmp, no root, no Android SDK):
- Temurin JDK 17.0.21.1+2 (adoptium/temurin17-binaries, jdk-17.0.21.1+2)
- kotlinc-jvm **2.5.0** (JetBrains/kotlin v2.5.0 release, `kotlin-compiler-2.5.0.zip`)
- JUnit 4.13.2 + hamcrest-core 1.3 (repo1.maven.org)
- kotlinx-coroutines-core-jvm 1.10.2 (for the capture-controller model)
- Python 3.12 with `fractions` for the independent geometry reference

---

## 1. Split by compilability

| File | Pure Kotlin? | Compiled | Ran |
|---|---|---|---|
| CropGeometry.kt | yes (no android.*) | yes | yes |
| ShotAspect.kt | yes | yes | yes |
| CameraCapabilities.kt | yes, but `import app.sightline.camera.probe.LensCapabilities` | **no — source not supplied** | only with a reconstructed stub |
| CropGeometryTest.kt | yes | yes | yes — 17/17 pass |
| CameraCapabilitiesTest.kt | yes | with stub | yes — 9/9 pass |
| CameraSession.kt | no (12 android/androidx imports) | **no** | no |
| CaptureController.kt | no (android.content/graphics/net, androidx.camera.core) | **no** | no |
| CaptureResult.kt | no (android.net.Uri) | **no** | no |

Compile evidence:

    src/CameraCapabilities.kt:3:29: error: unresolved reference 'probe'.
    import app.sightline.camera.probe.LensCapabilities
    ... (10 errors, all from the missing LensCapabilities)

    kotlinc CameraSession.kt CaptureController.kt CaptureResult.kt -> 184 errors,
    all "unresolved reference 'android'/'androidx'". No Android SDK in the sandbox.

CameraSession, CaptureController and CaptureResult were **not compiled and not executed**.
Everything said about them below is read-only analysis of the source, plus a runnable
behavioural model of CaptureController's coroutine shape (`model/CaptureModel.kt`).

Test counts, real:
- CropGeometryTest as shipped: `OK (17 tests)`
- CameraCapabilitiesTest as shipped (with stub): `OK (9 tests)`
- QA geometry attack suite: `OK (10 tests)`
- QA capabilities attack suite: `Tests run: 16, Failures: 7` — each failure is a defect
- Capture-controller model: 5 scenarios executed (T1..T5)

---

## 2. Geometry — independently recomputed

Method: a Python reference (`ref.py`) written from the doc comments using exact
`fractions.Fraction` and an explicit half-away-from-zero rounding step, then diffed
against values printed by the real Kotlin code for 141 cases.

    rows checked: {'CROP': 72, 'ROT': 52, 'PREVIEW': 12, 'PREVIEWDEG': 5}
    mismatches: 0

Required spot checks (actual output of the real code):

| case | rect (l,t,w,h) | independent check |
|---|---|---|
| 4080x3060 3:4 | 892,0,2295,3060 | 3060*3/4 = 2295 exact; floor(1785/2)=892 |
| 4080x3060 4:5 | 816,0,2448,3060 | 3060*4/5 = 2448 exact |
| 4080x3060 1:1 | 510,0,3060,3060 | exact |
| 4080x3060 9:16 | 1179,0,1721,3060 | 1721.25 -> 1721, err 0.25 px |
| 3060x4080 3:4 (already at ratio) | 0,0,3060,4080 | whole source, no shave |
| 2448x3060 4:5 | 0,0,2448,3060 | whole source |
| 8000x1000 9:16 | 3718,0,563,1000 | inside bounds; 563 vs 562.5 ideal = 0.5 px |
| 1x1 9:16 | 0,0,1,1 | ratio 1.0 vs 0.5625 — see finding 23 |

Rotation:
- `cropForRotation(4080,3060,a,1)` == `centerCrop(3060,4080,a)` for all four aspects
  (printed for each: 0,0,3060,4080 / 0,127,3060,3825 / 0,510,3060,3060 / 382,0,2295,4080).
- turns 0 vs 2 identical for all four aspects; turns 5 == 1, -1 == 3, 9 == 1, -4 == 0.
- turns 13, 8, 7, 6 all land on the expected class.

Degenerate: 5x5 sizes including `Int.MIN_VALUE`/`Int.MAX_VALUE` x 4 aspects x 4 turns
= 400 cases, no exception, every degenerate rect empty with `area == 0`.
`centerCrop(Int.MAX_VALUE, Int.MAX_VALUE, 9:16)` = 469762048,0,1207959551,2147483647 — no overflow.

Preview round-trip, 4080x3060, all four ratios — the normalised rect multiplied back out by
the source dimensions reproduces the capture crop to 0.01 px:

    RATIO_3_4   crop 892,0,2295,3060  -> px 892.0, 0.0, 2295.0, 3060.0
    RATIO_4_5   crop 816,0,2448,3060  -> px 816.0, 0.0, 2448.0, 3060.0
    RATIO_1_1   crop 510,0,3060,3060  -> px 510.0, 0.0, 3060.0, 3060.0
    RATIO_9_16  crop 1179,0,1721,3060 -> px 1179.0, 0.0, 1721.0, 3060.0

Randomised invariant sweep: 39,039 positive sources up to 40,000 px, all four aspects —
inside bounds, no upscale, margins differ by <= 1 px, derived extent within **0.5 px** of
ideal (worst observed 0.5). The maths in `centerCrop` is correct.

---

## 3. Capability gating — 7 confirmed fail-opens

Attack suite result: `Tests run: 16, Failures: 7`. Passing gates (good):
LEGACY + supportsManualSensor=true -> false; null ISO -> false, no throw; reversed ranges
via `from()` -> null; `maxZoomRatio` null/1.0/0.99/0/-3/NaN -> canZoom=false;
supportsRaw=false on LEVEL_3/LEVEL3/FULL -> canShootRaw=false.

Failing gates: see findings 11, 12, 13, 21.

---

## 4. Session lifecycle — static conclusions

- bindToLifecycle matched by an unbind on **every** path? **No** — two paths miss it
  (findings 1 and 3).
- Camera released if the screen is destroyed while `start()` is suspended? **No** (finding 1).
- `setTargetRotation` applied to both Preview and ImageCapture? **Yes** — lines 430-431.
  The classic "only one use case" bug is *not* present.
- Display listener unregistered / lifecycle observer removed? **Yes** in `stop()`
  (lines 197-198), but the guard flag is a non-volatile boolean (finding 5).
- `start()` twice concurrently / `stop()` racing `start()`? Broken (findings 1, 5, 6).
- Camera calls on the wrong thread? Binding/unbinding/zoom hop to main correctly; but
  `previewView.display` is read off the main thread (line 443) and the use-case fields are
  published without any memory barrier (finding 4).

---

## 5. Honesty check against the two probed devices

vivo I2203 (ISO 50-3200, 78 µs-10.5 s, maxJpeg 3840x2160) and realme RMX3461
(ISO 100-1600, 10 µs-32 s, maxJpeg 4000x3000) expressed as probe records:

    vivo   iso=50..3200 shutter=78000..10500000000 iso=true sh=true ratios=[4:3, 16:9, 1:1]
    realme iso=100..1600 shutter=10000..32000000000 iso=false sh=false ratios=[4:3, 16:9, 1:1]

No hardcoded ISO, shutter, zoom, lens-count, resolution or sensor-orientation assumption
exists in the gating code — there is no default ISO value, no assumed aspect, no assumed
max resolution, no assumed lens count, and `sensorOrientation` is carried in the probe
record but never consumed, so nothing assumes 90. The only hardcoded numbers are
`MIN_SUPPORTED_EDGE_PX = 480` and `MIN_SENSOR_RATIO_FOR_4_3 = 1.30f` (finding 22).

The real device-level defect is the opposite of a hardcoded assumption: the realme reports
LIMITED and is therefore refused every manual control even though its hardware advertises
ISO 100-1600 and 10 µs-32 s. Fail-closed, but a functional loss worth stating.

---

## 6. Code quality

`!!`: none. Wildcard imports: none. Empty catch: none. `println`: none. `GlobalScope`: none.
Unbounded collections: none (the only list is a 3-element local). Swallowed exceptions: all
caught throwables are logged or turned into a `Failure` — no silent swallow found.
Hot-path allocation: `applyTargetRotation` allocates a lambda + Runnable per rotation event
only; `currentZoomState()` allocates nothing. No issue.

---

## 7. Numbered findings

### Blocker

**1. `start()` has no post-suspension re-check — a destroyed screen leaves the camera bound forever.**
`CameraSession.kt:156-187` (suspension points at 164 and 175; state written at 172, 184-186), `stop()` at `195-216`.
`start()` tests `if (running) return` (157) *before* it suspends in `obtainCameraProvider()` and
`bindUseCases()`. If ON_DESTROY runs while `start()` is suspended, `stop()` sets `running=false`,
removes the observer and nulls the fields — and then `start()` resumes and unconditionally
re-sets `cameraProvider` (172), binds (349), re-adds the lifecycle observer (184) and sets
`running = true` (186). `LifecycleRegistry.addObserver` on an already-DESTROYED registry
initialises the observer in the DESTROYED state and dispatches nothing, so `onDestroy` is never
delivered to the newly added observer and `stop()` is never called again: `bindToLifecycle` has
no matching `unbindAll` and the sensor is held until process death. Certain from the source —
there is no generation counter, no `isActive` check, and no cancellation of an in-flight
`start()` in `stop()`. Correct: capture a start generation before each suspension and abort if it
changed; `stop()` must invalidate it.

**2. `stop()` is documented "safe to call from any thread" but crashes when called off the main thread.**
`CameraSession.kt:189-198` (doc 192-193, call at 198), also `184`.
`stop()` calls `lifecycleOwner.lifecycle.removeObserver(lifecycleObserver)` directly. For the
`LifecycleRegistry` behind every `ComponentActivity`/`Fragment` owner, `removeObserver` enforces
the main thread and throws `IllegalStateException("Method removeObserver must be called on the
main thread")`. The class doc explicitly invites the crashing use — "safe to call from any thread
… even when the caller is a background coroutine cleaning up" (192-193) — and the class doc's
threading promise at 51-53 says "callers may call these methods from any dispatcher". Same defect
in `start()` at line 184 for `addObserver`. Correct: hop to the main executor for both, as the
file already does for every other CameraX call.

### Major

**3. A failed lens switch silently kills the working binding while claiming the previous lens stays.**
`CameraSession.kt:247-261` (claim at 220-222), `346-359` (unbind at 348, catches at 353-358).
`bindUseCases` runs `provider.unbindAll()` and then `bindToLifecycle` in the same block. If
`bindToLifecycle` throws `IllegalArgumentException`/`IllegalStateException`, the catch returns
false with **no** compensating unbind and without clearing `previewUseCase`,
`imageCaptureUseCase`, `boundCamera` or `capabilities`. `setLensFacing` then restores `lensFacing`
and returns false, so the caller believes the old lens is still live. It is not: the old use cases
are unbound, the fields still point at the released objects, `isRunning` is still true, and every
subsequent capture fails with `IllegalArgumentException` from `takePicture`. Reproduce: on a
device with one camera, call `switchLens()` — the front-facing selector fails `hasCamera` at 329-338
*after* nothing was unbound, so use a bind-time failure instead (e.g. lens in use by another app).
Correct: clear the fields and set `capabilities = null` on the failure path, and re-bind the
previous selector.

**4. Use-case fields are written and read across threads with no memory barrier.**
`CameraSession.kt:80-91` (only `lensFacing`/`running` are `@Volatile`), written at `361-366` and
`200-205`, read at `107-108`, `116-121`, `274-276`, `447`.
`cameraProvider`, `boundCamera`, `previewUseCase`, `imageCaptureUseCase` and
`displayListenerRegistered` are plain `var`s. `bindUseCases` assigns them on whatever thread the
caller's coroutine resumes on, `stop()` assigns them from any thread, and the UI thread reads
`imageCapture` through the public getter (107) to hand to `CaptureController`. No `@Volatile`, no
`AtomicReference`, no lock. A capture can therefore observe a stale or null use case after a
successful bind, or a non-null one after `stop()` — the classic "camera is not ready yet" failure
at `CaptureController.kt:68` with no explanation. Correct: confine all five fields to the main
thread, or make them `@Volatile`/`AtomicReference` and publish on one thread only.

**5. Concurrent `start()` calls double-bind; the display-listener guard is not atomic.**
`CameraSession.kt:157`, `184-186`, `449-464`.
`if (running) return` is a check-then-act on a `@Volatile` boolean with no mutex, and `running`
only becomes true at the very end (186) — after two suspension points. Two concurrent `start()`
calls both pass the guard and both run `unbindAll` + `bindToLifecycle`; the first `Preview`'s
surface provider is left attached to a released use case, and `registerDisplayListener` can
register the same listener twice because `displayListenerRegistered` (91) is a plain boolean
checked and set at 450/457 with no synchronisation, so a single `unregisterDisplayListener`
(460-464) cannot unregister both. The doc's claim "Calling it twice is a no-op" (154) is false
under concurrency. Correct: a `Mutex`, or an atomic compare-and-set on a starting flag.

**6. `stop()` racing `start()` leaves `isRunning == true` with the camera unbound.**
`CameraSession.kt:195-216` vs `156-187`.
`stop()` nulls the fields and *posts* `unbindAll` asynchronously (207-215). An in-flight
`bindUseCases` then re-assigns `previewUseCase`/`imageCaptureUseCase`/`boundCamera` (361-363) and
`capabilities` (366) after `stop()` already cleared them, and `start()` sets `running = true`
(186). The queued `unbindAll` then runs and closes the camera. End state: `isRunning` is true,
`imageCapture` is non-null, and nothing is bound — the UI offers a shutter that always fails.
Certain by interleaving; no lock orders `stop()`'s state writes against `bindUseCases`' writes.
Correct: make `stop()` synchronous with respect to binding (same lock as `start()`), and have it
cancel the start that is in flight.

**7. The camera2 probe runs on the caller's dispatcher, i.e. on the main thread in the normal case.**
`CameraSession.kt:366` → `379-387` (`CameraProbe.probe(context)` at 381).
`bindUseCases` is called from `start()`; only the `onMainThread { … }` block at 347-350 hops
threads. Everything after it — including `resolveCapabilities` and the probe, which enumerates
`CameraCharacteristics` for every lens — runs on whatever dispatcher the caller's coroutine is on.
The documented usage (`lifecycleScope.launch { session.start() }`) puts a full multi-lens camera2
metadata walk on the main thread on every bind and every lens switch. This contradicts the class
doc at 51-53 ("every CameraX call … is executed on the main executor, because CameraX requires it"
implies the rest is not). Correct: run the probe on `Dispatchers.IO` / a background executor.

**8. Target rotation is applied asynchronously after the bind, so the first frames use ROTATION_0; the display is read off the main thread.**
`CameraSession.kt:365`, `427-433`, `442-445`.
`applyTargetRotation()` posts a runnable (429) instead of assigning `targetRotation` inline, so
`bindUseCases` returns (and `start()` completes) before either use case has its rotation. A capture
taken in that window uses the use case default `Surface.ROTATION_0` — on a landscape-natural back
camera in a landscape-held device the JPEG is 90° off the preview, which is the very bug the file
claims to prevent (422-425). Additionally `currentDisplayRotation()` reads `previewView.display`
(443) on the caller's thread; `View.getDisplay()` is a main-thread API. Correct: set
`targetRotation` inline (the caller of `applyTargetRotation` is already on main), and read the
display inside the main-thread block.

**9. `CaptureController` is not cancellation-safe: a cancelled capture leaks a written JPEG and drops the result.**
`CaptureController.kt:109-133` (`suspendCancellableCoroutine` with no `invokeOnCancellation`),
`70-76`, `78-97`.
If the calling coroutine is cancelled while suspended in `takePicture`, nothing cancels the
CameraX request, the callback still fires, and `continuation.resume` on the cancelled continuation
is silently ignored — so the JPEG that CameraX writes to `filesDir/originals` is never deleted and
the `CaptureResult` never reaches the caller. Executed proof in `model/CaptureModel.kt` (T2), which
transcribes lines 51-147 with fakes:

    T2 after cancel, pending callback still registered = true
    T2 files left on disk after cancellation: [IMG_1797597363023_1.jpg]
    T2 RESULT: LEAKED FILE (never deleted, result dropped)

Correct: `invokeOnCancellation { imageCapture.… ; outputFile.delete() }` plus deleting the file
before rethrowing `CancellationException` in `capture()`.

**10. `canSetEv` is unconditionally true and the documented "session refines it" refinement does not exist.**
`CameraCapabilities.kt:102-111`.
The doc says the flag means "not gated here" and that "the session refines it from CameraX's
`ExposureState` at bind time". `CameraSession.kt` contains no reference to `ExposureState`,
`canSetEv` or exposure compensation at all (grep across the bundle: only the declaration and one
test). So on a LEGACY device where every other control is correctly disabled, `canSetEv` still
returns true and any caller reading that flag alone renders a working-looking EV slider that does
nothing. Correct: either implement the refinement, or gate EV on the same
`canUseManualControls`/`ExposureState` check.

**11. RAW gating is fail-open for an unknown hardware level.**
`CameraCapabilities.kt:86-88` (`canShootRaw = supportsRawCapture && !isLegacyHardware`), `57-59`.
Manual control correctly fails closed on an unrecognised level, but RAW only checks *not LEGACY*,
so every unknown level is treated as honest. Executed:

    B3 level=''      raw=true -> canShootRaw=true
    B3 level='UNKNOWN' -> canShootRaw=true
    B3 level='LIMITED' -> canShootRaw=true
    B3 level='EXTERNAL'-> canShootRaw=true

`EXTERNAL` (a plugged-in HDMI/USB camera) cannot emit DNG; `LIMITED` and the empty string have no
promise either. Correct: require a positive whitelist (`FULL`/`LEVEL_3`) for RAW, as
`hardwareSupportsManualControl` already does for manual controls.

**12. Hardware-level markers are substring matches, so a level string can be read as honest while saying the opposite.**
`CameraCapabilities.kt:69-75` (`level.contains(FULL_LEVEL_MARKER)` …), `57-59`.
Executed:

    B1 'LEVEL_3_LEGACY': isLegacy=true canUseManualControls=true canSetIso=true canShootRaw=false
    B2 level='NOT_FULL'  -> canUseManualControls=true
    B2 level='FULLY_UNSUPPORTED' -> canUseManualControls=true
    B2 level='LEVEL3_NOT_REALLY' -> canUseManualControls=true

`canUseManualControls` never consults `isLegacyHardware`, so a level string containing both
markers un-gates ISO and shutter on a device that declares itself LEGACY — the exact case the
class doc calls out at 40-42. Correct: check `!isLegacyHardware` explicitly in
`canUseManualControls`, and match whole tokens (split on `_`, compare each part) rather than
substrings.

**13. Range validation accepts non-physical and degenerate ranges.**
`CameraCapabilities.kt:91-96`, `171-199`.
`from()` only rejects `min > max`; `canSetIso`/`canSetShutter` only reject `isEmpty()`. Executed:

    B4 isoRange=-100..-50 -> canSetIso=true
    B4 isoRange=0..0      -> canSetIso=true
    B4 isoRange=0..6400   -> canSetIso=true
    B5 shutterRangeNs=0..0 -> canSetShutter=true
    B5 shutterRangeNs=-1000..1000 -> canSetShutter=true
    B6 iso 800..800 -> canSetIso=true ; shutter 1000..1000 -> canSetShutter=true

ISO 0 and a 0 ns exposure are rejected by every HAL; a single-value range gives a slider with one
position. Correct: require `min > 0`, `max > min` (or `>=` with a documented minimum span).

**14. The two aspect-ratio enums cannot express each other — 4:5 and 9:16 can never be offered.**
`CameraCapabilities.kt:12-20` (`RATIO_4_3, RATIO_16_9, RATIO_1_1`, width:height) vs
`ShotAspect.kt:17-29` (`RATIO_3_4, RATIO_4_5, RATIO_1_1, RATIO_9_16`, portrait width:height).
`aspectRatios` is the list the UI is told to gate on (doc at 22-30: "every screen gates on the
same decision"), but it has no member for 4:5 or 9:16 and there is no mapping function anywhere in
the bundle (grep: no reference to `CaptureAspectRatio` outside `CameraCapabilities.kt`). A screen
that offers only what `aspectRatios` returns can never present the 4:5 shot the product UI
(`ShotAspect`) defines, and the two enums even disagree on orientation for the same numbers
(4:3 vs 3:4). Correct: one enum, or an explicit `CaptureAspectRatio -> ShotAspect` mapping plus
the missing members.

**15. `previewViewport` is rotation-blind, so for an odd number of turns the preview region and the capture crop are different regions.**
`CropGeometry.kt:205-227` (no `quarterTurns` parameter) vs `164-174`.
`cropForRotation` expresses the crop in the *rotated* frame; `previewViewport` can only express a
crop of the *unrotated* source. Fed the same source dimensions, they disagree. Executed:

    G7 turns=1 capture crop = 0,0,3060,4080  (the whole rotated frame, 12,484,800 px)
    G7 turns=1 preview shows 56.25% of the width = 2295 px wide

So a portrait-held phone (odd turn) photographs the full sensor while the viewfinder shows only
the middle 56% — the "photo does not match what I framed" bug the file's own header says it
exists to prevent (CropGeometry.kt:5-11). This is certain for any caller that passes the same
`sourceWidth`/`sourceHeight` to both functions, and nothing in the API says not to; no call site
was supplied in the bundle, so I cannot rule out that a caller pre-swaps the dimensions — but then
the returned normalised rect is in the rotated frame while the preview texture is not, and the
mismatch simply moves. Correct: add `quarterTurns` to `previewViewport` and return the region in
the same frame the crop is expressed in.

### Minor

**16. A second CameraX callback throws on the main thread; the comment says it cannot.**
`CaptureController.kt:111-117` with the claim at 102-105. Executed (model T1):

    T1 second onSaved -> THREW IllegalStateException: Already resumed, but proposed with update (null, null)

`continuation.resume` on an already-completed `CancellableContinuation` is **not** ignored — it
throws. Since the callback is delivered on `mainExecutor` (121), that is a main-looper crash.
Rare trigger (misbehaving HAL), but the documented guarantee is false. Correct: guard with
`continuation.isActive`.

**17. The failure-path file cleanup is itself cancellable, so it can be skipped.**
`CaptureController.kt:85` — `withContext(Dispatchers.IO) { outputFile.delete() }` throws
`CancellationException` at entry if the job is already cancelled. Executed (model T5):

    T5 files left after error+cancel: [IMG_1797597363103_1.jpg]

Correct: `outputFile.delete()` outside the cancellable context, or in a `NonCancellable` block.

**18. Output filename can collide across a process restart.**
`CaptureController.kt:145-146`. The name is `IMG_<currentTimeMillis>_<sequence>`; `sequence` is a
per-instance counter starting at 1, so after a restart (or with a second `CaptureController`
instance) the first capture in the same millisecond produces an existing name and CameraX
overwrites the earlier file. In-process uniqueness is fine — 4000 concurrent names, 4000 distinct
(model T4). Correct: include a UUID or use `File.createTempFile`.

**19. A capture whose JPEG header cannot be parsed reports Success with 0x0.**
`CaptureController.kt:89`, `156-159`. `readDimensions` coerces to 0 and the result is returned as
`Success(width = 0, height = 0)`. Downstream layout that divides by height will fail on a file that
is actually corrupt. Documented as intentional at `CaptureResult.kt:22-24`; the risk is real
though — a 0x0 success is indistinguishable from a good shot.

**20. `Uri.fromFile` fallback will throw if the URI ever leaves the app.**
`CaptureController.kt:90`. Documented as app-private (`CaptureResult.kt:13-15`), but the
`file://` scheme is a latent `FileUriExposedException` the moment a share intent is added.

**21. Int overflow in the 16:9 support test.**
`CameraCapabilities.kt:143` — `longEdge * 9 / 16` multiplies as `Int`. Executed with a 3e8-wide
sensor: `aspectRatios=[RATIO_4_3, RATIO_1_1]` — 16:9 is dropped although the crop is 1.7e8 px tall.
Theoretical only (no real sensor is 3e8 px wide), but it is a one-token fix: `longEdge * 9L / 16`.

**22. Arbitrary support thresholds silently remove modes.**
`CameraCapabilities.kt:155-157`. `MIN_SUPPORTED_EDGE_PX = 480` drops 16:9 on a 640x480 sensor
(360 px tall) — verified by the shipped test — and `MIN_SENSOR_RATIO_FOR_4_3 = 1.30f` refuses 4:3
on a 5:4 sensor (1.25). Neither is device-derived. Also a `Float` compare where the rest of the
file argues for integer exactness.

**23. No minimum-size guard in the geometry.**
`CropGeometry.kt:101-136`. A 1x1 source with a 9:16 target returns 1x1 — a square "9:16" crop
(executed: `G10 1x1 source, 9:16 target -> IntRect(0,0,1,1), actual ratio 1.0 vs 0.5625`). Callers
that hit this with an unlaid-out view get a silently wrong shape rather than the documented
"zero-area rect".

**24. The provider is retained when the first bind fails.**
`CameraSession.kt:172` then `174-182`. `cameraProvider` is assigned before `bindUseCases`; on
failure the function returns with the field set and no observer registered, so a session that is
never `stop()`ped pins the singleton provider.

**25. `onMainThread` is not cancellable.**
`CameraSession.kt:473-482`. If the caller is cancelled while the action is queued, the action still
runs (e.g. `bindToLifecycle`) and its result is dropped. This is how finding 1 can also produce a
bind nobody knows about.

**26. `obtainCameraProvider` has no `invokeOnCancellation`.**
`CameraSession.kt:294-312`. The `future` listener still fires after cancellation and resumes a
cancelled continuation (harmless, proven in model T2, but the future is not cancelled either).

**27. The display listener ignores `displayId`.**
`CameraSession.kt:140-145`. Any display change — including an external display being plugged in —
recomputes rotation from `previewView.display` and re-posts to both use cases. Harmless but
unnecessary churn on every display event.

---

## 8. What was verified as correct (with evidence, not opinion)

- `CropGeometry.centerCrop` / `cropForRotation` / `previewViewport`: 141 rows identical to an
  independent exact-rational reference; 39,039 randomised sources; worst ratio error 0.5 px;
  no overflow at `Int.MAX_VALUE`; 400 degenerate cases throw nothing and return empty rects.
- `cropForRotation` normalisation: 5 == 1, -1 == 3, 9 == 1, -4 == 0, 0 == 2, for all four aspects.
- `setTargetRotation` is applied to **both** Preview and ImageCapture (`CameraSession.kt:430-431`).
- The display listener is unregistered and the lifecycle observer removed in `stop()` (197-198).
- Capability gates that do hold: LEGACY + manual sensor -> false; null ISO -> false without
  throwing; reversed ranges rejected by `from()` and by direct construction; `maxZoomRatio`
  null/1.0/0.99/0/-3/NaN -> false; `supportsRaw=false` on LEVEL_3/LEVEL3/FULL -> false.
- `CaptureController.capture()` rethrows `CancellationException` and converts every other throwable
  into `Failure` — it cannot take the viewfinder down.
- No `!!`, no wildcard imports, no empty catch, no `println`, no `GlobalScope`, no unbounded
  collections in any of the eight files.

## 9. BLOCKED — not run, and why

- `CameraSession.kt`, `CaptureController.kt`, `CaptureResult.kt`: no Android SDK and no device, so
  they could not be compiled (184 `unresolved reference` errors) or executed. All session and
  capture conclusions are read-only analysis, plus a runnable model of the capture coroutine shape.
- `CameraCapabilities.kt`: its only dependency, `app.sightline.camera.probe.LensCapabilities`, was
  not supplied, so `from()` was exercised against a reconstructed `data class` with the 17 fields
  the file and its test reference. Field *semantics* are assumed from their names; if the real type
  declares e.g. `isoMax` as a `Float` or `manualControlsHonest` as nullable, the compile result
  would differ (the gate logic itself would not).
- Real-device behaviour of `bindToLifecycle` on a destroyed owner, and of a driver double-callback,
  could not be observed — findings 1 and 16 are stated as certain from the source / from an
  executed model of the same construct, not from a device.
- No call site of `CropGeometry` was supplied, so finding 15 is stated as an API-contract defect
  with the numeric consequence, not as a confirmed end-to-end user-visible bug.
