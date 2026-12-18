# Sightline P0 — Adversarial Code Review

Reviewer: independent observer, no authorship, no modifications made.
Scope: `CameraProbe.kt`, `ProbeScreen.kt`, `Color.kt`, `Dimens.kt`, `Theme.kt`, `Type.kt`,
`app/build.gradle.kts`, `camera/build.gradle.kts`, `libs.versions.toml`, `AndroidManifest.xml`.
Build state as given: `assembleDebug` green, 16.4 MB, `app.sightline`, minSdk 26, target/compileSdk 36,
Kotlin 2.5.0, AGP 8.13.2, CameraX 1.7.0, Compose BOM 2026.06.01.

Constants and platform behaviour in this report were checked against the Android reference and AOSP
sources, not recalled from memory. Sources are named inline.

---

## Findings

### 1. `CameraManager.cameraIdList` is the one call that can throw, and it is not guarded
- **severity: blocker**
- **file:line** `CameraProbe.kt:28`
- **what** `for (id in manager.cameraIdList)` sits outside any `runCatching`. `getCameraIdList()` is
  declared `throws CameraAccessException` in the platform API — a checked exception the compiler will
  not warn you about from Kotlin. `getCameraCharacteristics` two lines later *is* wrapped; the call
  that actually throws is not.
- **why it matters** A `CameraAccessException` here (camera service wedged, HAL enumerating, a
  vendor bug, a virtual-camera policy state) propagates out of `probe()`, out of the `remember` block,
  and out of composition — the app dies on launch with no UI, on exactly the flaky budget hardware the
  probe exists to measure.
- **fix**
  ```kotlin
  val ids = runCatching { manager.cameraIdList }.getOrElse {
      return ProbeReport(DeviceInfo(...), emptyList(), error = it.javaClass.simpleName)
  }
  ```
  Carry the failure into `ProbeReport` so the screen can *show* it. A probe that cannot report its own
  failure is not a probe.

### 2. Camera enumeration runs synchronously on the composition thread, with no loading or error state
- **severity: major**
- **file:line** `ProbeScreen.kt:44`
- **what** `remember { CameraProbe.probe(context) }` executes during composition, on the main thread,
  before the first frame. `probe()` performs 1 + N binder round-trips to `cameraserver` (the ID list,
  then characteristics per camera), each of which may itself trigger
  `connectCameraServiceLocked()`. On a 4–5 camera budget device with a cold, busy HAL this is tens to
  low hundreds of milliseconds of blocked main thread. There is also no `try`/`catch` and no state to
  render on failure, so a throw is a crash (finding 1) and a slow HAL is a janky or ANR-adjacent start.
- **why it matters** First-frame latency is the thing users judge a camera app by; and P1's viewfinder
  will be built around whatever this screen establishes as the pattern.
- **fix** Hoist to a `ViewModel` (or `produceState`) with an explicit three-state model:
  ```kotlin
  sealed interface ProbeUiState {
      data object Loading : ProbeUiState
      data class Ready(val report: ProbeReport) : ProbeUiState
      data class Failed(val message: String) : ProbeUiState
  }
  // in the VM:
  val state = MutableStateFlow<ProbeUiState>(Loading)
  init { viewModelScope.launch(Dispatchers.IO) {
      state.value = runCatching { CameraProbe.probe(ctx) }
          .fold({ Ready(it) }, { Failed(it.message ?: "probe failed") })
  } }
  ```
  Make `probe()` a `suspend fun` or keep it blocking but only ever call it off the main thread.
  Consequence today: the screen cannot be `@Preview`ed at all, because a preview would try to
  enumerate real cameras.

### 3. The manual-control gate is stringly typed, fails open, and proves less than it claims
- **severity: blocker**
- **file:line** `CameraProbe.kt:115`, with `51–58`
- **what** `manualControlsHonest = supportsManualSensor && hardwareLevel != "LEGACY"`.
  Three separate problems:
  a) **String comparison on an enum-shaped value.** `hardwareLevel` is a `String` produced by a `when`
     at line 51. It happens to work today because the only producer is that `when`, but the field is
     public API on a `data class` — a test fixture, a deserialiser, a copy, or a refactor that writes
     `"Legacy"` silently changes the gate. `"LEGACY"` also has no compiler protection against typos.
  b) **The `else -> "UNKNOWN"` branch fails open.** Any hardware level the `when` does not map (a future
     value, or a vendor reporting something odd) yields `"UNKNOWN"`, and `"UNKNOWN" != "LEGACY"` is
     true — so an unrecognised device is declared to have honest manual controls. A gate on hardware
     capability must fail closed.
  c) **The framework's own ordering says `EXTERNAL` is *below* `LIMITED`.** The reference's
     `isHardwareLevelSupported` helper orders the levels `LEGACY < EXTERNAL < LIMITED < FULL < LEVEL_3`,
     and notes that "starting from `LEVEL_3`, the level enumerations are guaranteed to be in increasing
     numerical value" — i.e. `EXTERNAL` deliberately sits outside the numeric order. `EXTERNAL` devices
     are documented as "similar to `LIMITED` devices with exceptions like some sensor or lens
     information not reported or less stable framerates". The `!= "LEGACY"` test passes `EXTERNAL` as
     fully honest, which is the opposite of what the platform says about it.
  d) **Semantically, `MANUAL_SENSOR` is not a promise that the controls will do anything.** It is
     guaranteed only on `FULL`; on `LIMITED` and `EXTERNAL` it is optional and vendor-implemented. A
     capability bit says the keys exist, not that the HAL honours the values. On budget MediaTek and
     Unisoc hardware it is common for `SENSOR_INFO_SENSITIVITY_RANGE` to report a wide range while
     `CONTROL_AE_MODE_OFF` clamps or ignores the request.
- **why it matters** Every manual control in P1 is gated on this one boolean, per the file's own KDoc.
  A predicate that returns `true` for devices it does not understand will ship a manual UI that
  silently does nothing — the worst possible failure mode, because the user blames their photo.
- **fix**
  ```kotlin
  enum class HardwareLevel { LEGACY, EXTERNAL, LIMITED, FULL, LEVEL_3, UNKNOWN }

  private fun mapLevel(v: Int?): HardwareLevel = when (v) {
      CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY   -> HardwareLevel.LEGACY
      CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_EXTERNAL -> HardwareLevel.EXTERNAL
      CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED  -> HardwareLevel.LIMITED
      CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_FULL     -> HardwareLevel.FULL
      CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_3        -> HardwareLevel.LEVEL_3
      else -> HardwareLevel.UNKNOWN                       // fail closed
  }

  /** Advertised only. Not a guarantee the HAL honours the values. */
  val manualControlsAdvertised: Boolean
      get() = supportsManualSensor && hardwareLevel in setOf(FULL, LEVEL_3, LIMITED)
  ```
  and treat "honest" as something only a real capture session can establish — see finding 13.

### 4. The Material colour scheme is 10 of ~30 roles, so everything P1 adds renders in M3 baseline purple
- **severity: major**
- **file:line** `Theme.kt:8–19`
- **what** `darkColorScheme(...)` is given `primary, onPrimary, background, onBackground, surface,
  onSurface, surfaceVariant, onSurfaceVariant, outline, error`. Every other role keeps the Material3
  default value: `secondary` (#CCC2DC lavender), `tertiary` (#EFB8C8 pink), `secondaryContainer`
  (#4A4458 purple-grey), `primaryContainer`, `errorContainer`, `onErrorContainer`, `inverseSurface`,
  `inversePrimary`, `inverseOnSurface`, `scrim`, `outlineVariant`, and the whole `surfaceContainer*`
  family. `surfaceTint` also defaults to `primary`, so every `Surface(tonalElevation > 0)` gets an
  amber wash that nobody chose.
- **why it matters** The first `Snackbar` (inverseSurface), `Slider` (primaryContainer), `Switch`,
  `TextField` (secondary), `Card`/`BottomSheet` (surfaceContainerLow), or `AlertDialog` in P1 will be
  visibly off-brand against a black camera UI — and the bug will be diagnosed as "Compose is weird"
  rather than "the scheme is half-filled". `secondaryContainer` on `Surface` measures 1.98:1, so
  `onSecondaryContainer` content will look broken. This is cheap now and expensive in six weeks.
- **fix** Fill the scheme explicitly, or map the whole thing from the palette:
  ```kotlin
  private val SightlineScheme = darkColorScheme(
      primary = SightlineColors.Amber,        onPrimary = SightlineColors.Ink,
      primaryContainer = SightlineColors.AmberDim, onPrimaryContainer = SightlineColors.TextPrimary,
      secondary = SightlineColors.TextSecondary,   onSecondary = SightlineColors.Ink,
      secondaryContainer = SightlineColors.SurfaceHigh, onSecondaryContainer = SightlineColors.TextPrimary,
      tertiary = SightlineColors.Armed,       onTertiary = SightlineColors.Ink,
      background = SightlineColors.Ink,       onBackground = SightlineColors.TextPrimary,
      surface = SightlineColors.Surface,      onSurface = SightlineColors.TextPrimary,
      surfaceVariant = SightlineColors.SurfaceHigh, onSurfaceVariant = SightlineColors.TextSecondary,
      surfaceTint = SightlineColors.Amber,    outline = SightlineColors.Hairline,
      outlineVariant = SightlineColors.Hairline,
      error = SightlineColors.Danger,         onError = SightlineColors.Ink,
      inverseSurface = SightlineColors.Paper, inverseOnSurface = SightlineColors.Ink,
      scrim = SightlineColors.Ink,
  )
  ```
  Add a unit test that asserts no role in the scheme still equals the Material3 baseline default.

### 5. Max JPEG resolution is under-reported, and RAW has no resolution at all
- **severity: major**
- **file:line** `CameraProbe.kt:39–41`
- **what** `getOutputSizes(ImageFormat.JPEG)` returns `null` when the format is unsupported — the
  `?.maxByOrNull` chain handles that correctly, so there is no crash. But the reference is explicit
  that "as of API level 23, the `getHighResolutionOutputSizes(int)` method can be used on devices that
  support the `BURST_CAPTURE` capability to get a list of high-resolution output sizes that cannot
  operate at the preferred 20fps rate. This means that for some supported formats, this method will
  return an empty list" — i.e. the 48 MP and 50 MP sensors that dominate the Indian budget segment
  report only their ~12 MP binned sizes through `getOutputSizes`. `maxJpegWidth/Height` is therefore
  wrong for exactly the phones this app targets.
- **why it matters** This number is documented as "the ground truth for the whole app". P1 will size
  its capture pipeline, its crop maths, and its quality presets from it, and it will under-shoot the
  sensor by 4x. There is also no `SENSOR_INFO_PIXEL_ARRAY_SIZE` and no RAW output size anywhere, so
  the `supportsRaw` flag has no resolution attached to it.
- **fix**
  ```kotlin
  val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)   // or getStreamConfigurationMap()
  fun maxSize(format: Int): Size? {
      val std  = map?.getOutputSizes(format)?.maxByOrNull { it.width.toLong() * it.height }
      val high = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M)
          map?.getHighResolutionOutputSizes(format)?.maxByOrNull { it.width.toLong() * it.height } else null
      return listOfNotNull(std, high).maxByOrNull { it.width.toLong() * it.height }
  }
  ```
  Add `rawMaxWidth/rawMaxHeight` via `ImageFormat.RAW_SENSOR` and `pixelArrayWidth/Height` via
  `SENSOR_INFO_PIXEL_ARRAY_SIZE`.

### 6. Physical cameras are never enumerated, so the lens count and per-lens capabilities are wrong on multi-camera phones
- **severity: major**
- **file:line** `CameraProbe.kt:28`
- **what** The reference states plainly that `getCameraIdList()` "doesn't contain physical cameras that
  can only be used as part of a logical multi-camera device", and that from API 29
  `getCameraCharacteristics(id)` "can also be used to query the capabilities of physical cameras that
  can only be used as part of logical multi-camera". The probe reports only logical IDs and calls the
  result "N lens(es)".
- **why it matters** The "quad camera" budget phone is the target device, and on those the ultrawide
  and macro/tele are frequently physical sub-cameras of one logical ID. The screen will show 2 lenses
  where the phone has 4, and the `supportsRaw` / `manualControlsHonest` values it reports belong to the
  logical camera, which may not hold for the physical ones. P1's lens switcher will be built on a list
  that is missing the lenses users most want.
- **fix** For each ID, also read `chars.physicalCameraIds` (API 28+) and emit a `parentId` on
  `LensCapabilities`, recursing into each physical ID for its own characteristics. Label the UI
  "logical / physical" rather than "lens(es)".

### 7. Max zoom is `null` on API 26–29, which is most of the addressable install base
- **severity: major**
- **file:line** `CameraProbe.kt:35–37`
- **what** `CONTROL_ZOOM_RATIO_RANGE` is API 30 (the gate at `R` is correct, and necessary: it is a
  `Key<Range<Float>>`, a reference field, so it is not inlined and would `NoSuchFieldError` if reached
  unguarded). But the consequence is that on API 26–29 `maxZoomRatio` is always `null`, the screen
  prints "not reported", and the exported JSON has `"maxZoomRatio": null`. `minSdk` is 26.
- **why it matters** A large share of the budget Android phones this app is aimed at still run Android
  8–10. P1's zoom control would have no maximum to clamp to on those devices and would either be
  disabled or guess.
- **fix** Fall back to the key that is present on every device from API 21:
  ```kotlin
  val zoomMax = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R)
      chars.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)?.upper
  else
      chars.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM)   // available on all devices
  ```
  Note the units differ in meaning (crop-region ratio vs zoom ratio) but both are >= 1.0 scale factors
  and are the right thing to clamp against for the respective API level.

### 8. Two characteristics are cached as immutable truth when the platform says they are not
- **severity: major**
- **file:line** `CameraProbe.kt:68` (`SENSOR_ORIENTATION`), `CameraProbe.kt:36` (zoom range)
- **what**
  a) The `CameraCharacteristics` class documentation warns that "beginning with API level 32, some
     properties such as `SENSOR_ORIENTATION` may change dynamically based on the state of the device."
     The probe reads it once at startup, stores it as a non-null `Int`, and the JSON presents it as
     fixed.
  b) From API 35, `CONTROL_ZOOM_RATIO_RANGE` and `SCALER_AVAILABLE_MAX_DIGITAL_ZOOM` are listed by
     `getAvailableSessionCharacteristicsKeys()` as *session* characteristics — "the session specific
     characteristics can be acquired by calling `CameraDevice.getSessionCharacteristics()`". The value
     read from `CameraCharacteristics` may not be the range that applies to the configured session.
- **why it matters** `SENSOR_ORIENTATION` is the single number that decides whether a captured photo is
  upright or sideways. Caching it at P0 and treating it as a constant is how you ship rotated photos on
  foldables and on devices that change camera state. This is precisely the class of bug that is
  invisible in P0 and catastrophic in P1.
- **fix** Keep the value as a probe-time observation (fine for the report), but document it as
  *advisory*, and in P1 read `SENSOR_ORIENTATION` from the opened device's characteristics and the zoom
  range from `getSessionCharacteristics()` on API 35+, every time a session is configured. Add a comment
  at `CameraProbe.kt:68` saying so, because the next reader will otherwise trust it.

### 9. `screenOrientation="portrait"` does not hold at targetSdk 36, so P1 must not assume portrait
- **severity: major**
- **file:line** `AndroidManifest.xml:20`
- **what** For apps targeting API 36, "orientation, resizability, and aspect ratio restrictions no
  longer apply on displays with smallest width >= 600dp" — tablets, the inner display of large
  foldables, and desktop windowing on *all* form factors, phones included. `screenOrientation`,
  `resizeableActivity`, `minAspectRatio`, `maxAspectRatio` and `setRequestedOrientation()` are all
  ignored, and `portrait` is explicitly in the ignored-values list. The documented opt-out is
  `android.window.PROPERTY_COMPAT_ALLOW_RESTRICTED_RESIZABILITY`, and it is removed at API 37.
- **why it matters** The lock reads as a decision but is a comment on phones and a no-op on large
  screens. `ProbeScreen` is written as a portrait-only column and will be resized into landscape or a
  freeform window with no adaptation. Worse for P1: if the viewfinder assumes portrait because the
  manifest says so, it will produce stretched previews and wrong-aspect captures in split screen.
- **fix** Keep the portrait lock as an intent for phones (it is defensible — see the note below), but:
  add `<property android:name="android.window.PROPERTY_COMPAT_ALLOW_RESTRICTED_RESIZABILITY"
  android:value="true"/>` inside `<activity>` if you want it to hold on large screens for now; design
  `ProbeScreen`/P1 to survive a landscape window (the `LazyColumn` already does; the header block does
  not); and in P1 derive display rotation from `DisplayManager`/`Configuration`, never from the manifest.

### 10. The "no" state fails contrast at 2.77:1, in 11sp monospace
- **severity: major**
- **file:line** `Color.kt:16` (`TextDisabled` #5C5C63), used at `ProbeScreen.kt:142`; size from `Type.kt:27–32`
- **what** Measured WCAG 2.1 ratios against `Surface` #141416: `TextDisabled` **2.77:1**, against
  `Ink` #000000 **3.17:1**. AA requires 4.5:1 for normal text and 3.0:1 for large text (>= 18pt, or
  14pt bold); 11sp monospace qualifies as neither. For comparison, `TextSecondary` #9A9AA2 on `Surface`
  is **6.59:1** (passes AA, just short of AAA's 7.0:1), `TextPrimary` is **15.74:1**, `Amber` on
  `Surface` is **9.41:1`, `Armed` **11.50:1**, `Danger` **4.94:1**.
- **why it matters** "no" is half the information on a screen whose entire purpose is to communicate
  capability, it is the smallest type in the app, and the stated use case is outdoors on a budget panel
  in bright Indian sun where low-contrast grey disappears entirely. A field engineer will misread a
  "no" as "not loaded".
- **fix** Raise `TextDisabled` to at least #7A7A82 (measures ~3.9:1 on `Surface`) for the state label,
  or better: keep the muted colour for genuinely disabled controls only and render an explicit
  negative state with `TextSecondary` plus a distinct glyph ("—" or "✕") so the state is not carried by
  colour alone. Also raise `labelSmall` from 11sp to 12sp. `AmberDim` #7A5C24 measures **2.96:1** on
  `Surface` — do not use it for text either.

### 11. `:app` depends on nine modules P0 does not use, and `:camera` declares CameraX that nothing calls
- **severity: major**
- **file:line** `build.gradle.kts:32–42`; `build.gradle-2.kts:21–24`
- **what** `:app` declares `:core-ui, :camera, :coach, :pose, :render, :edit, :library,
  :feature-camera, :feature-develop, :feature-library, :feature-onboarding`. P0 contains a probe and a
  design system; `:coach`, `:pose`, `:render`, `:edit`, `:library` and four `:feature-*` modules are
  stubs. Separately, `:camera` declares all four CameraX artifacts (`camera-core`, `camera-camera2`,
  `camera-lifecycle`, `camera-view`) and `CameraProbe.kt` imports only `android.hardware.camera2.*` —
  not one CameraX symbol is used anywhere in P0.
- **why it matters** Every declared module is compiled and dexed into the APK and invalidates `:app`'s
  incremental build on any change; `implementation project(...)` in `:app` also gives the app module a
  compile-time door into every module's internals, which is how a modular codebase quietly stops being
  modular. Unused CameraX is dead weight in the 16.4 MB APK and a false statement of what `:camera`
  does. The 16.4 MB figure for a screen that draws eleven text rows is the receipt.
- **fix** Reduce `:app` to `:core-ui` + `:camera` until a feature module actually has a screen to
  route to. Remove all four CameraX lines from `:camera` and add them to the module that first opens a
  session in P1. Verify with `./gradlew :app:dependencies --configuration debugRuntimeClasspath` before
  merging.

### 12. Zero tests, and the one piece worth testing is written so it cannot be tested
- **severity: major**
- **file:line** `CameraProbe.kt:24–73` (whole `probe` body); `ProbeScreen.kt:164–168` (`formatShutter`)
- **what** `testImplementation(libs.junit)` is declared in both modules and not one test exists. The
  capability mapping, the hardware-level mapping, the JSON shape and the shutter formatting are all
  embedded inside a function that takes a `Context` and a live `CameraManager`, so none of it is
  reachable from a JVM unit test. `formatShutter` is a private top-level function in a UI file.
- **why it matters** This is the layer P1 is supposed to trust as ground truth. Untestable ground truth
  is a rumour. The mapping bugs in findings 3, 5 and 7 would all have been caught by a table-driven test
  over synthetic `CameraCharacteristics`.
- **fix** Split the pure part out and test it:
  ```kotlin
  // pure, no Context, no framework call
  internal fun lensFrom(id: String, caps: IntArray, level: Int?,
                        iso: Range<Int>?, exp: Range<Long>?, ...): LensCapabilities
  ```
  Then `probe(context)` becomes a thin loop over framework reads plus `lensFrom(...)`. Move
  `formatShutter` into an internal `internal fun formatShutter(nanos: Long): String` in a
  `util` file and test `0, 1_000_000, 999_999_999, 1_000_000_000, 30_000_000_000`. Add
  `androidTestImplementation(libs.compose.ui.test.junit4)` and one smoke test that the probe screen
  renders a known `ProbeReport`.

### 13. The probe does not collect the characteristics P1 will actually need
- **severity: major**
- **file:line** `CameraProbe.kt:24–73`
- **what** Missing, and each one is load-bearing for a manual camera app:
  `SENSOR_INFO_PHYSICAL_SIZE` (without it `focalLengthsMm` cannot be converted to the 35 mm-equivalent
  that a "0.5× / 1× / 3×" lens UI needs — the current `Focal 4.25 / 4.25` row is a number with no
  meaning to a photographer); `SENSOR_INFO_PIXEL_ARRAY_SIZE`; `LENS_INFO_MINIMUM_FOCUS_DISTANCE` and
  `CONTROL_AF_AVAILABLE_MODES` (manual focus); `CONTROL_AE_AVAILABLE_MODES` and
  `CONTROL_AE_LOCK_AVAILABLE` / `CONTROL_AWB_LOCK_AVAILABLE` (whether manual exposure is reachable at
  all); `TONEMAP_MAX_CURVE_POINTS` and `REQUEST_AVAILABLE_CAPABILITIES_MANUAL_POST_PROCESSING`
  (tonemap control for RAW development); `SENSOR_INFO_MAX_FRAME_DURATION` (long exposure);
  `REQUEST_AVAILABLE_CAPABILITIES_PRIVATE_REPROCESSING` / `YUV_REPROCESSING` (ZSL pipelines);
  `SENSOR_INFO_TIMESTAMP_SOURCE`; `CONTROL_AVAILABLE_SCENE_MODES`.
- **why it matters** The probe's stated purpose is that P1 is gated on device truth rather than spec
  sheets. P1 will discover it needs these on day three, and the field data already collected from real
  devices will not contain them — meaning another round of device data collection.
- **fix** Add them now, in one pass, while the schema is still version 1. Bump to `schema: 2` if you
  extend it after any report has been shared.

### 14. `darkTheme` is accepted, read, and discarded behind a `@Suppress`
- **severity: minor**
- **file:line** `Theme.kt:26–30`
- **what** `@Suppress("UNUSED_PARAMETER") darkTheme: Boolean = isSystemInDarkTheme()` — the parameter
  exists, the default evaluates `isSystemInDarkTheme()`, and the value is never used. The KDoc explains
  the intent honestly, which is to its credit, but the signature still lies.
- **why it matters** A caller writing `SightlineTheme(darkTheme = false)` gets dark. A test asserting
  light colours will fail with no explanation. `@Suppress` on an unused parameter is the compiler
  telling you the API is wrong. It also makes the composable's default non-deterministic inside
  previews and screenshot tests.
- **fix** Delete the parameter. If a light scheme is ever wanted, add it deliberately as
  `SightlineTheme(scheme: SightlineScheme = SightlineScheme.Dark)` with a real second scheme — the
  signature then cannot lie. If the intent is only to keep a hook, a comment is cheaper than a
  parameter that does nothing.

### 15. Locale-dependent `String.format` in a UI with a `×` and a decimal point
- **severity: minor**
- **file:line** `ProbeScreen.kt:123` (`"%.1f×"`), `:124` (`"%.2f"`), `:167` (`"%.1fs"`)
- **what** All three use `Locale.getDefault()`. In any comma-decimal locale (de, fr, ru, pt-BR, es-IT,
  and many device configurations) the output is `8,0×` and `4,25`; in locales with native digit
  shaping the numerals are substituted too.
- **why it matters** The exported JSON is the artifact that gets shared off the device, but the on-screen
  values are what the field engineer reads back — mixed separators between screen and JSON invite
  transcription errors. `en-IN` uses a dot so the primary market is unaffected, but `hi-IN`/`ta-IN` etc.
  are not guaranteed to, and the app declares 22 languages worth of users.
- **fix** `String.format(Locale.ROOT, "%.1f×", it)` in all three places, or a single
  `private val oneDecimal = DecimalFormat("0.0", DecimalFormatSymbols(Locale.ROOT))` reused. Note that
  `summaryLine()` at `CameraProbe.kt:118` already gets this right with `uppercase()` (locale-invariant)
  rather than `toUpperCase()` — apply the same discipline to the numbers.

### 16. `MinTouchTarget` is defined and never used, and the buttons are 40dp
- **severity: minor**
- **file:line** `Dimens.kt:22–23`; `ProbeScreen.kt:77`, `:86`
- **what** `val MinTouchTarget = 48.dp` carries the comment "Never go below: one-handed use, outdoors,
  in a hurry." It is referenced nowhere in P0. The two action buttons use Material3 defaults, whose
  minimum height is 40dp. `grep -rn MinTouchTarget` returns only the declaration.
- **why it matters** A design token nobody consumes is documentation of a rule nobody follows, and the
  first two interactive elements in the app already violate it — outdoors, one-handed, in a hurry is
  exactly the stated context.
- **fix** `modifier = Modifier.weight(1f).heightIn(min = MinTouchTarget)` on both buttons, and add a
  lint-style check (or at minimum a `@Preview` at 48dp) so future components inherit it. Then decide
  whether `MinTouchTarget` belongs on a `Modifier` extension rather than a bare constant, so it cannot
  be forgotten.

### 17. The screen and the JSON disagree about what "manual sensor" means
- **severity: minor**
- **file:line** `ProbeScreen.kt:114` vs `CameraProbe.kt:130`
- **what** `CapabilityRow("Manual sensor", lens.manualControlsHonest)` displays the *gated* value under
  the label "Manual sensor", while `toJson()` exports `supportsManualSensor` (ungated) *and*
  `manualControlsHonest` (gated) as separate fields. A LEGACY device advertising `MANUAL_SENSOR` shows
  "Manual sensor: no" on screen and `"supportsManualSensor": true` in the JSON.
- **why it matters** The two artifacts are compared by whoever collects the field data. When they
  disagree, the data is worthless — and this is the exact device class (LEGACY, budget) the probe is
  meant to characterise.
- **fix** Show both, clearly: `CapabilityRow("Manual sensor (advertised)", lens.supportsManualSensor)`
  and `CapabilityRow("Manual sensor (honest)", lens.manualControlsHonest)`. Or drop the derived boolean
  from the UI and derive it in the consumer.

### 18. `InfoRow("ISO", ...)` can print the string "null"
- **severity: minor**
- **file:line** `ProbeScreen.kt:116`
- **what** `if (lens.isoMin != null) "${lens.isoMin} – ${lens.isoMax}"` — the guard checks `isoMin` but
  interpolates `isoMax`. `toJson()` at `CameraProbe.kt:133` correctly requires both to be non-null, so
  the two paths disagree about the invariant. Same shape at `:119–121` for shutter, though that one has
  a `?:` fallback.
- **why it matters** Kotlin renders a null `Int?` as the literal text "null", so a partially-populated
  range shows `100 – null` in a card the user is reading as ground truth.
- **fix** `if (lens.isoMin != null && lens.isoMax != null) "${lens.isoMin} – ${lens.isoMax}" else
  "not reported"` — or better, model the range as a single nullable pair type
  (`data class IsoRange(val min: Int, val max: Int)`) so the invariant is unrepresentable.

### 19. "Copy JSON" gives no feedback on the devices that need it most
- **severity: minor**
- **file:line** `ProbeScreen.kt:77–84`
- **what** `clipboard.setPrimaryClip(...)` with no confirmation. Android 13+ shows a system clipboard
  overlay; API 26–32 shows nothing.
- **why it matters** On the minSdk devices this tool exists to survey, the user cannot tell whether the
  tap registered, and will tap again or assume the app is broken. The whole value of the screen is that
  the data leaves the device.
- **fix** Show a `Snackbar`/`Toast` ("Probe JSON copied") after `setPrimaryClip`. Also wrap
  `startActivity(createChooser(...))` at `:92` in `runCatching` and fall back to a toast — a device with
  no share target throws `ActivityNotFoundException`, and `createChooser` does not guarantee one.

### 20. Accessibility: state rows are not merged and colour carries meaning
- **severity: minor**
- **file:line** `ProbeScreen.kt:132–144`, `:60`
- **what** `CapabilityRow` and `InfoRow` are `Row`s of two independent `Text`s with no
  `semantics(mergeDescendants = true)`, so TalkBack focuses the label and the value separately: "Manual
  sensor", then "no", with no relationship between them. The summary line at `:60` is a single string
  joined with `"  ·  "`, which TalkBack reads as "middle dot". `CapabilityRow` distinguishes yes/no by
  colour (`Armed` vs `TextDisabled`) as well as the word, which is only just acceptable — the word
  saves it, the 2.77:1 contrast (finding 10) does not.
- **why it matters** A capability report is a table, and an unmerged table is unnavigable by ear. The
  app is for general consumers in India, where accessibility settings use is real and font scaling is
  routinely cranked to maximum.
- **fix** `Modifier.semantics(mergeDescendants = true) { stateDescription = if (supported) "yes" else "no" }`
  on each row, `clearAndSetSemantics` on the separator run, and a `contentDescription` on the summary
  line built as prose ("Back camera, hardware level FULL, 4080 by 3060").

### 21. The layout breaks at large font scale
- **severity: minor**
- **file:line** `ProbeScreen.kt:47–71`
- **what** A non-scrollable `Column` with a 26sp headline, a body line, a `weight(1f)` `LazyColumn`, and
  a pinned button row. At 2x font scale (a common accessibility setting on budget phones) the header and
  the two buttons alone can consume the viewport and squeeze the `LazyColumn` toward zero height; the
  `Row` of two weighted buttons will clip "Copy JSON" rather than wrap.
- **why it matters** The content the user came for disappears first. This is a one-line-of-code problem
  now and a redesign later.
- **fix** Make the whole screen one `LazyColumn` with the header and the action row as `item {}`s so
  everything scrolls together, or keep the pinned row but wrap the button labels in
  `Text(maxLines = 2, overflow = TextOverflow.Ellipsis)` and test at `fontScale = 2.0`.

### 22. `BuildConfig` is off, so the report cannot say which build produced it
- **severity: minor**
- **file:line** `build.gradle.kts:28` (`buildFeatures { compose = true }` only); the stated
  `android.defaults.buildfeatures.buildconfig=false` lives in `gradle.properties`, which was not provided
- **what** With BuildConfig generation disabled, `BuildConfig.DEBUG`, `BuildConfig.VERSION_NAME`,
  `BuildConfig.VERSION_CODE` and `BuildConfig.APPLICATION_ID` do not exist. Nothing breaks today because
  nothing references them — but `ProbeReport` also does not record the app version, so a JSON collected
  from a field device cannot be attributed to a build. The `versionName = "0.1.0-p0"` is unreachable
  from code.
- **why it matters** Device-truth data collected across many builds is only useful if each report says
  which build collected it — especially once the probe schema changes in P1. The first developer who
  reaches for `BuildConfig.DEBUG` will get "Unresolved reference" and a confusing five minutes.
- **fix** `buildFeatures { compose = true; buildConfig = true }` in `:app` only, and add
  `appVersion = BuildConfig.VERSION_NAME`, `versionCode`, `isDebug = BuildConfig.DEBUG` to `DeviceInfo`.
  Keep it off in the library modules.

### 23. The release build is unminified, unsigned, unshrunk, and unsplit
- **severity: minor**
- **file:line** `build.gradle.kts:19–23`
- **what** `release { isMinifyEnabled = false }` and nothing else: no `proguardFiles`, no
  `isShrinkResources`, no `signingConfig`, no `bundle {}`, no `splits`, no `resConfigs`. For a
  Compose + CameraX app the unshrunk release will be materially larger than the 16.4 MB debug APK.
- **why it matters** APK size is a real adoption constraint on the target market (storage, and download
  over metered data), and R8 must be enabled early — turning it on after P1 lands a camera pipeline and
  a DNG writer is how you discover reflection-dependent code the hard way. Note also that this is
  expected to be incomplete at P0; the finding is about the *timing* of the decision, not the omission.
- **fix** Turn on `isMinifyEnabled = true` + `isShrinkResources = true` with a `proguard-rules.pro`
  before P1 grows, and ship an AAB (`bundle { }` with density/language splits). Add
  `release { isDebuggable = false }` explicitly so it can never be flipped by accident.

### 24. No lint gate, no convention plugin, and the build logic is copy-pasted across twelve modules
- **severity: minor**
- **file:line** `build.gradle.kts:24–29, 58–62`; `build.gradle-2.kts:11–16, 34–38`
- **what** Both modules repeat the identical `compileOptions`, `kotlin { compilerOptions { jvmTarget } }`
  and `buildFeatures { compose = true }` blocks. There is no `lint { }` block anywhere, so
  `NewApi`/`InlinedApi`/`UnusedResources` warnings never fail a build — and a camera app with
  API-gated framework calls is exactly the kind of project where `NewApi` matters. There is no
  `testOptions`, no `namespace` convention, no `packaging { resources.excludes }`.
- **why it matters** With twelve modules already declared, the copy-paste has twelve chances to drift,
  and a `jvmTarget` mismatch between modules is a genuinely annoying class of failure. `lint` with
  `abortOnError` is the cheapest guard against the API-level bugs in findings 7 and 8 recurring.
- **fix** Add `build-logic/` with an `android-library` and an `android-application` convention plugin
  that owns SDK levels, Java/Kotlin targets, Compose, and `lint { abortOnError = true;
  warningsAsErrors = true; disable += "GradleDependency" }`. Do it now, while it is two files.

### 25. The manifest requests permissions P0 does not use and omits the ones that describe the product
- **severity: minor**
- **file:line** `AndroidManifest.xml:4–10`
- **what**
  a) `READ_MEDIA_IMAGES` (line 5) and `READ_EXTERNAL_STORAGE` with `maxSdkVersion="32"` (lines 6–7) are
     declared. Nothing in P0 reads media. A camera app writing its own captures to its own directory
     needs neither.
  b) `<uses-feature android:name="android.hardware.camera" required="true"/>` and
     `android.hardware.camera.any required="true"/>` are both present; `camera.any` is implied by
     `camera`, so the pair is redundant.
  c) The features that actually describe this product are absent:
     `android.hardware.camera.capability.raw`, `android.hardware.camera.level.full`,
     `android.hardware.camera.autofocus`, `android.hardware.camera.flash` — all of which should be
     declared `required="false"` so Play can filter and report, and so the store listing tells the truth
     about which devices benefit.
  d) There is no `android:icon` or `android:roundIcon` on `<application>`. The app ships with the
     platform default icon.
- **why it matters** Broad media permissions on a camera app invite Play policy scrutiny and user
  distrust for zero functional gain; missing optional capability features mean Play cannot segment the
  install base by the exact hardware the app cares about; and a default icon in a consumer app reads as
  unfinished.
- **fix** Delete both media permissions. Keep `camera.any` required=true and drop `camera`. Add the four
  optional capability features. Add `android:icon="@mipmap/ic_launcher"` and a round icon.

### 26. `allowBackup="false"` is right; photos in `filesDir` is not
- **severity: minor**
- **file:line** `AndroidManifest.xml:13`
- **what** `allowBackup="false"` is defensible and I would keep it: Auto Backup's per-app cap is far
  below a single RAW/DNG, so a backup would either fail or silently capture only the JPEGs; and
  `allowBackup=false` also disables device-to-device transfer on Android 12+, which is the honest
  behaviour for a private photo store. The real problem is the stated storage location. Files in
  `context.filesDir` are deleted on uninstall, invisible to the gallery, invisible to any other app, and
  unrecoverable if the app is reinstalled.
- **why it matters** Users of a camera app expect their photos to be in their gallery and to survive a
  reinstall. Silent deletion of a user's photographs is the worst bug this app can have.
- **fix** Write captures through `MediaStore` into `Pictures/Sightline` (or, if you need app-private
  staging for DNGs, `getExternalFilesDir(Environment.DIRECTORY_PICTURES)` plus an explicit "export to
  gallery" step). Keep `allowBackup="false"`, and add
  `android:dataExtractionRules="@xml/data_extraction_rules"` +
  `android:fullBackupContent="@xml/backup_rules"` now, excluding the capture directory — so that if
  anyone ever flips `allowBackup` to true, the RAWs are not uploaded by default.

### 27. Three version-catalog entries are declared and never used — and `exifinterface` is the suspicious one
- **severity: nit**
- **file:line** `libs.versions.toml:17` (`androidx-lifecycle-viewmodel-compose`), `:19`
  (`androidx-exifinterface`), `:27` (`compose-material-icons`)
- **what** None of the three is referenced by either module. `exifinterface` in particular is the
  library a camera app needs to write orientation and exposure metadata — its presence in the catalog
  and absence from the build suggests it was planned and forgotten.
- **why it matters** An unused catalog entry is harmless; an unused catalog entry that the app genuinely
  needs is a missing requirement wearing a costume. `material-icons-extended` is ~10 MB of vector
  resources — if someone reaches for it in P1 without noticing, the APK doubles.
- **fix** Delete the two you do not need. For `exifinterface`, either wire it into the capture path in
  P1 or delete it — but decide, because correct EXIF orientation on output is a P1 requirement, not an
  optional extra.

### 28. Unchecked `getSystemService` cast
- **severity: nit**
- **file:line** `CameraProbe.kt:25`
- **what** `context.getSystemService(Context.CAMERA_SERVICE) as CameraManager` — on a device or image
  where the camera service is not present the platform returns `null` and the `as` cast throws
  `NullPointerException`/`ClassCastException`, which is a crash with a stack trace that reads like a
  framework bug.
- **why it matters** Low probability, but it converts "no camera" into "crash", and "no camera" is a
  state the probe should be able to *report* (which is itself a finding — see 29).
- **fix** `val manager = context.getSystemService(CameraManager::class.java)
  ?: return ProbeReport(DeviceInfo(...), emptyList(), error = "no camera service")`.

### 29. An empty camera list renders a blank screen with no explanation
- **severity: nit**
- **file:line** `ProbeScreen.kt:60–71`
- **what** If `report.lenses` is empty (no cameras, or every `getCameraCharacteristics` failed and hit
  the `?: continue` at `CameraProbe.kt:29`), the header reads "0 lens(es)" and the `LazyColumn` renders
  nothing. There is no empty state.
- **why it matters** "Zero lenses" and "we failed to read three lenses" look identical, and the second
  is the interesting case for a probe.
- **fix** Add an empty-state item to the `LazyColumn` ("No cameras reported — see Share JSON") and
  count skipped IDs in `ProbeReport` so a partial read is distinguishable from an absent camera.

### 30. Nits worth a single pass
- **severity: nit**
- `CameraProbe.kt:20–22` — the capability values are hardcoded `1/2/3`. **Verified correct** against
  the AOSP source (`REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR = 1`,
  `MANUAL_POST_PROCESSING = 2`, `RAW = 3`), so this is not a bug — but these are public constants since
  API 21 and there is no reason to retype them. Use
  `CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR` etc. and let the compiler be the
  source of truth.
- `CameraProbe.kt:132` — `manualControlsHonest` is exported alongside the three inputs it is derived
  from. Redundant derived state in a serialised schema drifts. Either export it or export the inputs.
- `CameraProbe.kt:117–123` — `summaryLine()` builds a display string with `"  ·  "` separators inside
  the domain model. That is a UI concern; it belongs in the screen or a formatter, and it is the reason
  `ProbeScreen` and the JSON can disagree.
- `CameraProbe.kt:122` — `"${maxJpegWidth}x${maxJpegHeight}"` uses ASCII `x`, while `ProbeScreen.kt:123`
  uses `×`. Pick one.
- `ProbeScreen.kt:45` — `remember(report) { report.toJsonString() }` serialises the whole report eagerly
  during composition although it is only needed on a button tap, and `report` is a stable value that
  never changes, so the key is decorative. Compute it in the `onClick`.
- `ProbeScreen.kt:166` — `nanos < 1s -> "1/${Math.round(1e9 / nanos)}"` yields `1/1` for 0.99 s. Guard
  with `nanos <= 1_000_000_000` → "1s", and clamp the reciprocal to a minimum of 1 s.
- `Type.kt:9–33` — only `headlineMedium`, `titleMedium`, `bodyMedium`, `labelSmall` are defined. Every
  other slot falls back to the Material3 baseline (Roboto at M3 sizes), so a P1 `TopAppBar` (`titleLarge`),
  `Button` (`labelLarge`) and `AlertDialog` (`headlineSmall`) will not match the app's scale. Also
  `headlineMedium` sets `letterSpacing = (-0.4).sp` with no explicit `lineHeight`, which is tight for
  Devanagari/Tamil/Bengali ascenders and matras — set a `lineHeight` before shipping multi-script UI.
- `Color.kt:13,19` — `Paper` (#F4F1EA, a light colour in a "dark-only" palette) and `InkElevated` are
  unused; `AmberDim` is unused and measures 2.96:1 on `Surface`, so it must never be used for text.
- `Dimens.kt:5,16,19` — the KDoc says "Everything in the app is a multiple of 4", but `Radius.sm = 6.dp`
  and `Radius.pill = 999.dp` are not, and `Radius` is not used at all: `ProbeScreen.kt:103` hardcodes
  `RoundedCornerShape(12.dp)` instead of `Radius.md`. A design system that its own first screen bypasses
  is a suggestion, not a system.
- `ProbeScreen.kt` — no `@Preview` anywhere, in either module, despite `ui-tooling` and
  `ui-tooling-preview` being declared in both. (`debugImplementation(libs.compose.ui.tooling)` in a
  *library* module is correct, by the way — AGP supports it and it is the standard placement; the
  problem is that there is nothing to preview, and finding 2 makes previews impossible.)
- `AndroidManifest.xml:15` — `supportsRtl="true"` with LTR-only content strings ("1/8000", "ISO", the
  `×` separator) means the numbers and labels will bidi-reorder in Arabic/Urdu/Hebrew locales. Wrap
  numeric values in `Text(textDirection = TextDirection.Ltr)`.
- Both gradle files — no `ndkVersion`, no `packaging { jniLibs }` rules. Not needed today; will matter
  the moment P1 adds native demosaic or a Rust/Skia pipeline. Worth a comment so it is a decision, not
  an oversight.
- Versions: `composeBom = "2026.06.01"` is roughly six months behind today. Not a defect, but re-check
  CameraX 1.7.0 and the BOM against current stable before P1 pins them — this was not verified here.

---

## What is actually good here

Fair, not flattering:

- **The capability constants are right.** `1/2/3` for `MANUAL_SENSOR`/`MANUAL_POST_PROCESSING`/`RAW`
  matches AOSP exactly. The mapping is correct; only the hardcoding is unnecessary.
- **The nullable handling is genuinely careful.** Every `chars.get(...)` that can return null has a
  `?:` fallback, and the `caps` fallback to `intArrayOf()` fails *closed* — an unreadable capability
  list produces "no capabilities" rather than "all capabilities". That is the right instinct, and it is
  the opposite of what finding 3 does with `"UNKNOWN"`.
- **`getOutputSizes` cannot crash the `maxByOrNull` chain.** The reference confirms it returns `null`
  for an unsupported format, and `maxByOrNull` returns `null` for an empty array, so the whole chain at
  lines 39–41 is null-safe. The bug there is under-reporting (finding 5), not a crash.
- **The `JSONObject.NULL` usage is correct, and it is correct for a non-obvious reason.** `put(name, null)`
  *removes* the key; `put(name, JSONObject.NULL)` stores an explicit JSON `null`. Every one of the five
  null sites (lines 133, 136, 137, 138, 141) uses the sentinel, so the emitted JSON has explicit `null`s
  and round-trips cleanly. A lot of code gets this wrong.
- **`focalLengthsMm` is built as an explicit `JSONArray`.** `put(key, floatArray)` would have emitted
  `"[F@1a2b3c"`. The author avoided the trap.
- **The `CONTROL_ZOOM_RATIO_RANGE` API gate is correct and load-bearing.** It is a `Key<Range<Float>>` —
  a reference field, not an inlined constant — so reaching it on API 26 would throw `NoSuchFieldError`.
  The `SDK_INT >= R` guard is exactly right.
- **`uppercase()` rather than `toUpperCase()`** at `CameraProbe.kt:118` — locale-invariant, correct.
  Someone on this team knows the Turkish-locale trap; the `String.format` calls just did not get the
  same treatment.
- **`runCatching` on `getCameraCharacteristics`** — that is the per-device call most likely to fail on
  odd hardware, and wrapping it (with `?: continue`) means one broken lens does not kill the report.
- **`schema: 1` in the export from day one.** Versioned wire format before there is a consumer. Good.
- **The Compose modifier order is right.** `.background(Ink)` *before* `.safeDrawingPadding()` means the
  background paints behind the system bars (what you want for a camera UI), and `.padding()` after it
  keeps content clear of the cutout. `Modifier.weight(1f)` on the `LazyColumn` is the correct way to pin
  the action row.
- **The palette's primary text and accent contrast is good.** `TextPrimary` 15.7:1, `Amber` 9.4:1,
  `Armed` 11.5:1 on `Surface`. Only the disabled/muted tier is wrong (finding 10).
- **The dark-only rationale is correct, not a preference.** "A camera UI that flips to light mode blows
  out the user's night vision and misrepresents exposure" is a real and correct argument, and it is
  documented in the code. The *implementation* of that decision is the problem (finding 14), not the
  decision.
- **The probe's KDoc states that characteristics need no permission and no session** — accurate, and a
  non-obvious point that will save the next reader a wrong assumption.
- **The screen says it is temporary and says why the probe exists** — "collected by running the app, not
  by guessing from a spec sheet" is the right epistemology for a camera app, and it is the reason the
  findings above matter.
- **Version catalog, `minSdk 26`, `compileSdk`/`targetSdk 36`, Java 17 throughout, Compose BOM** — the
  foundation choices are current and sane. Nothing here is fighting the platform.

---

## Verdict

**No — P0 is not yet sound enough to build P1 on.** The foundation is well-intentioned and partly
careful (the null handling and the JSON idiom are better than most), but three defects sit directly
under P1's load-bearing assumptions and must be fixed first:

1. **Finding 1** — guard `cameraIdList`, and give the probe a failure state instead of a crash path.
2. **Finding 3** — replace the stringly-typed, fail-open `manualControlsHonest` with an enum and a
   fail-closed predicate, and stop treating `MANUAL_SENSOR` as proof the HAL honours anything.
3. **Findings 5–8** — the probe is incomplete or wrong on the exact devices it targets: high-resolution
   sizes, physical sub-cameras, zoom below API 30, and two characteristics the platform says are not
   constant. Fix the schema to `2` before any field data is collected, because that data is otherwise
   thrown away.

Findings 4 (half-filled colour scheme) and 11 (nine unused modules) should be fixed in the same pass —
both are cheap now and expensive after P1 adds components and modules. Findings 9–13 are P1 design
constraints that must be written down now, not bugs to fix in P0.

Everything else is a cleanup pass, not a blocker.
