# Glossary

| term | meaning |
|---|---|
| **the frame** | the yellow rectangle the app recommends — a crop of the live view, not a box to fill |
| **target / targetFrame** | the frame in frame-space coordinates (0..1 over the analysis buffer) |
| **liveFrame** | the frame's position as the scene moves — `targetCentre + (subjectCentre - anchorCentre)` |
| **anchor** | the subject's centre on the first frame after a reset; the scene the frame was chosen on |
| **subject** | the person the MediaPipe segmenter found, as a `DetectRect` |
| **ARMED** | the frame has reached the centre; the shutter ring is lit |
| **ALIGNED** | the verb: the frame is within 0.07 of the centre on both axes |
| **verb** | the guidance instruction: `MOVE_LEFT/RIGHT/UP/DOWN`, `HOLD_STILL`, `ALIGNED`, `SUBJECT_LOST` |
| **dead band** | the tolerance around the centre inside which no pan is asked for |
| **hysteresis** | entering a pan at 0.07, releasing it at 0.05 — so the instruction does not chatter |
| **deadband (position)** | `POSITION_DEADBAND = 0.04` — the drawn box does not move at all below this |
| **anchorCentre** | see anchor |
| **frame space / screen space / preview space** | the three coordinate systems; `AnalysisBridge.projectToScreen` bridges frame→screen |
| **aspect** | 3:4, 4:5, 1:1, 9:16 — a candidate must match one within 1% |
| **EDGE_MARGIN** | 4% — no frame may touch the picture edge |
| **MIN_WORTH_SCORE** | 0.18 — below this the finder says "nothing worth framing" |
| **safe zoom ceiling** | `min(sensorW/outputW, sensorH/outputH)` — past it the phone is upscaling |
| **realising zoom** | the single `SetZoom` that makes the saved photo *be* the frame |
| **dwell** | `autoCaptureDwellFrames = 8` aligned frames before the capture fires |
| **near miss** | `autoCaptureNearMissFrames = 5` non-aligned frames allowed inside the dwell |
| **give up** | `autoCaptureGiveUpFrames = 90` — the app hands over to the user |
| **latch** | the capture-once latch: one `Capture` per aligned moment |
| **shot store** | `ShotStore` — the index of shots, the masters and the thumbnails |
| **orphan sweep** | `sweepOrphans` — reclaims masters whose row is gone |
| **trace** | the session recorder; a ring of 2000 events, exported as a text report |
| **self-test** | the on-device 14-check run producing a JSON report |
| **GAICD** | Grid Anchor based Image Cropping Dataset — 1,236 images, 111,240 rated crops |
| **SRCC** | Spearman rank correlation — how well a ranking matches the humans' |
| **FocalNet / NIMA** | the two off-the-shelf models that were measured and rejected |
| **MPS / LiteRT** | Apple's GPU backend for PyTorch; Google's on-device runtime (formerly TFLite) |
| **litert-torch** | the package that converts a PyTorch model to `.tflite` (formerly `ai-edge-torch`) |
