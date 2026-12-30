# Architecture

## Modules (13)

Declared in `settings.gradle.kts`. Package root is `app.sightline`.

| module | what lives in it |
|---|---|
| `:app` | the shell: `MainActivity`, `SightlineApp`, `ShellNavigation`, `LibraryWiring`, the self-test, the trace entry point |
| `:core-ui` | design tokens (`Dimens.kt`), colours, typography (`Type.kt`), icons (`icons/SightlineIcons.kt`) |
| `:trace` | the session recorder: `Trace`, `TraceEvent`, `TraceRecorder`, `TraceReport` |
| `:camera` | CameraX binding, the analysis stream, capture, capabilities, aspect cropping |
| `:coach` | the state machine, the guidance solver, the aesthetic finder, the subject detector |
| `:pose` | the pose silhouettes (244 placeholders, no UI) |
| `:render` | shaders, the render graph, `TiledExporter` |
| `:edit` | the edit recipe model, change factory, HSL |
| `:library` | `ShotStore`, `ShotIndex`, `ShotEntry`, the file gateway |
| `:feature-camera` | the viewfinder screen, the overlay, the zoom gesture |
| `:feature-develop` | the develop screen, the GL preview, the export |
| `:feature-library` | the library grid screen |
| `:feature-onboarding` | onboarding |

## The flow of one frame

```
CameraX analysis stream (640x480 or 1080x1080)
        |
        v
 AnalysisController  -- keeps only the newest frame, drops the rest
        |
        v
 MediaPipeSubjectDetector  -- selfie_segmenter.tflite, person mask -> DetectRect
        |
        v
 CoachController.onFrame(frame, subject)   (:coach)
        |
        +-- scan(): AestheticFinder -> the recommended frame (a crop)
        +-- guidance: GuidanceSolver -> verb + deltas + liveFrame
        +-- commands: SetZoom, Capture, haptic, clear guidance
        |
        v
 CoachViewModel  (:feature-camera) -- projects the frame to screen coordinates
        |
        v
 ViewfinderOverlay -- draws the yellow frame at the projected rect
```

## The three coordinate spaces

- **frame space** — normalised 0..1 over the analysis buffer.
- **screen space** — normalised 0..1 over the preview view.
- **preview space** — the on-screen rectangle the preview occupies.

`AnalysisBridge.projectToScreen` converts frame → screen using the view aspect and the
sensor rotation. A `NaN` aspect once made every projection return an empty rect and was
silently dropped; `setPreviewGeometry` now rejects non-finite values.

## The coach's public surface

`CoachController` is the only thing the UI talks to:

- `onFrame(CoachFrame, DetectRect)` — one analysis frame and the subject box.
- `scan()` — choose a new target; returns null when nothing is worth framing.
- `snapshot()` — `CoachSnapshot` (mode, targetFrame, targetScreen, liveFrame, subjectFrame,
  verb, alignedFrames, zoomRatio, captureEmitted, canCapture).
- `onCaptureFinished()` / `onCaptureFailed()` — close the capture latch.
- `exitGuidance()` — the user cancelled.

## What is pure and testable

`coach` is almost entirely pure Kotlin: the solver, the finder, the composition terms and
the state machine take plain data and return plain data. That is why it carries 297 @Test methods
while the Compose screens carry almost none.
