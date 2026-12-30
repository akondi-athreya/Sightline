# Perception — camera, analysis, subject

## Camera binding

`:camera` binds CameraX with three use cases: preview, capture, and the analysis stream.
The analysis stream is a third use case (640x480 target) that keeps only the newest frame
and drops the rest — a dedicated thread, a `FrameDispatcher` with a single release point.

A two-use-case fallback exists for devices that cannot bind three.

`bind.bound` logs the facing, the hardware level (`LEVEL_3` on the owner's phones), the zoom
range (1.00..10.00) and the sensor orientation (90 deg).

## The analysis frame

`AnalysisController` delivers `CoachFrame` objects: a luma buffer (960x720 or 1080x1080
depending on the device), the rotation, the sensor orientation, a timestamp.

Frames were once released on a shut-down thread pool 300 ms after every capture
(`RejectedExecutionException`); the teardown now unbinds before closing the pool.

## The subject detector

`MediaPipeSubjectDetector` — MediaPipe Tasks Vision with **`selfie_segmenter.tflite`**
(249,537 bytes, committed). It produces a person mask, which becomes a `DetectRect`.

- It is a small on-device neural network. No cloud, no API key, no network.
- ML Kit was removed: it has no person class and cost 44 MB.
- `minSdk` was raised 26 → 28 because MediaPipe requires it.
- The detector is throttled to about 10/s and caches a null between runs.

**The detector's box jitters about ±3.3% of the frame on a still phone** — measured from
the 0.9.8 trace. That number is what the guidance filter's deadband (4%) is built around.

## Saliency

`SceneFeatures` carries a saliency box when the analyser supplies one. On the traced
sessions it did not, so the finder anchored on the subject alone.

## What has been verified on the owner's phone

From the session reports (vivo I2203 / I2217, Android 14 / 16):

- camera binds at LEVEL_3, zoom range 1.00..10.00, sensor 90 deg
- analysis frames arrive (960x720 or 1080x1080, rotation 90)
- the detector finds a subject and returns a box
- the coach scans, guides, arms and captures
