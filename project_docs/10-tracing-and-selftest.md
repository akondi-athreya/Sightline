# Tracing, self-test and the session report

## The trace recorder (`:trace`)

`TraceRecorder` is a ring buffer of 2000 `TraceEvent` lines. `Trace.info` / `Trace.warn`
write to it from anywhere. `TraceReport` formats it; `TraceExport.share` hands it to the
system share sheet (FileProvider).

Areas: `camera`, `coach`, `ui`, `selftest` (and `develop` in the editor).

### The events that matter most

| event | means |
|---|---|
| `coach.scan.requested` / `scan.produced rect=…` / `scan.failed` / `scan.nothing reason=…` | the scan |
| `coach.target.drawn rect=… from target=…` | the frame the overlay drew, and the frame-space target it came from |
| `coach.target.dropped reason=…` | a target exists but nothing drawable |
| `coach.instruction.changed text=… verb=…` | the guidance line changed |
| `coach.mode.changed A->B target=yes` | the state machine |
| `coach.command.set-zoom ratio=…` / `command.capture` / `command.haptic` | the commands |
| `coach.subject.measured subject=… centre=…` | the detector box (added after 0.9.8, 3 decimals, ≤ 1 per 200 ms) |
| `coach.autocapture.gaveup` | left ARMED without capturing |
| `camera.bind.bound`, `analysis.frames`, `analysis.first-frame` | the camera |
| `gl.*`, `recipe.submitted`, `gl.stalled` | the editor |

`coach.subject.measured` was added because the 0.9.8 report could not answer "how much does
the detector jitter?" — the frame's motion had to be inferred from `target.drawn`.

## The self-test

`app/.../selftest/` — `SelfTest`, `SelfTestRunner`, `SelfTestReport`, `SelfTestScreen`.
It runs on the device and produces a JSON report; `SelfTestSession.text()` feeds the report
button.

Checks include: `camera_bind`, `analysis_frames`, `detector_model`, `detector_finds_subject`,
`geometry_projection`, `coach_scan`, `coach_aligns`, `zoom_range`, `capture_writes`,
`gallery_publish`, `storage_permission`, `gl_surface`.

A 0.9.4 run on the vivo I2203 scored **13 of 14 pass, 0 fail** (bind 258 ms, frames 960x720
rot 90, detector found a subject at (0.000,0.380)-(0.483,1.000), coach_scan PASS,
coach_aligns PASS, zoom 1x–10x, capture 2448x3264 1.5 MB, gallery row queryable, GLES 3.0 OK).

`CoachSelfTestDrive.alignedSequence()` builds a scan frame plus 40 driven frames and walks
the subject so the frame reaches the centre — an "aligned sequence" that must produce
exactly one capture.

## How the report is used

Every report is a text file the owner attaches. The loop is: he installs a build, runs the
app, sends the report; the numbers in it (rects, verbs, modes, timings) are the evidence for
the next fix. Several bugs were found only this way — the band frames, the ±3.3% jitter,
the "gave up" warning 1 ms after a capture.
