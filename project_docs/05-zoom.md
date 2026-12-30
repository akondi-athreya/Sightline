# Zoom

## The lens ladder

`ZOOM_STOP_LADDER` in `feature-camera/.../zoom/ZoomGesture.kt`:
`0.5x, 1x, 2x, 5x` — the stops the row shows. Stops above the device's safe ceiling are
hidden (`visibleStops(range, maxSafeZoom)`).

A pinch that stops between stops gets its own readout pill, so the row always says what
the lens is actually doing.

## The safe ceiling — why we may not zoom like an iPhone

The owner's point, 2026-12-22: *"If we zoom in on Android phones we won't get a good
clarity image like on iPhones. Up to 1x or 2x on a medium-range phone."*

The arithmetic (see `docs/ZOOM_LIMITS.md`):

```
maxSafeZoom = min(sensorWidth / outputWidth, sensorHeight / outputHeight)
```

A sensor delivers W x H pixels. Zooming by Z reads a `W/Z x H/Z` region. While
`W/Z >= outputWidth` the image is oversampled and quality holds; past that the camera is
inventing pixels.

| sensor | output | ceiling |
|---|---|---|
| 4000 x 3000 (mid-range) | 1080 x 1440 | **2.08x** |
| 8160 x 6120 (flagship) | 1080 x 1440 | **4.25x** |
| 4000 x 3000 | 1440 x 1080 | 2.78x |
| 1080 x 1440 | 1080 x 1440 | 1.0x (no headroom) |

Zero or negative dimensions return 1.0 and log — never NaN, never a fraction.

## The rules

1. Never zoom past `maxSafeZoom` to realise a frame.
2. **Prefer cropping to zooming** — a crop of the captured image costs nothing, those
   pixels were captured anyway.
3. When the frame cannot be realised within the ceiling: do not zoom, do not refuse —
   deliver the crop at the highest real resolution and say so once:
   *"This phone stays sharp up to 2.0x - framing is a little wider"*.
4. The lens stops row never offers a stop past the ceiling.

## Where it lives

- `camera/.../capabilities/CameraCapabilities.kt` — `maxSafeZoom(...)`, `safeZoomFor(...)`,
  `isZoomStopSafe(...)`.
- `coach/.../CoachConfig.kt` — `maxSafeZoom` property; `forBoundLens(...)` sets
  `maxZoom = min(lensMax, ceiling)`.
- `coach/.../guidance/GuidanceSolver.kt` — `realisingCropRatio(frame, maxSafeZoom)`.
- `feature-camera/.../zoom/ZoomGesture.kt` — `visibleStops(range, maxSafeZoom)`.

## The realising zoom

On the edge into ARMED the solver issues exactly one `SetZoom`:

```
ratio = 1 / max(frame.width, frame.height)
```

clamped to the ceiling, issued once per target (`frameZoomIssued` latch), counted against
`MAX_ZOOM_COMMANDS_PER_TARGET = 5`.

The zoom exists to make the saved photo *be* the recommended frame — it is the crop being
realised optically, not a composition device.
