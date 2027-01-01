# Camera and models

- `CameraSession` binds preview, photo and analysis, all 4:3 so they show the same part of the scene.
  The analysis stream keeps only the newest picture.
- `PersonFinder`: MediaPipe with `selfie_segmenter.tflite`. Stray pixels at the edges are ignored. It
  runs only when the loop looks for a box, never to follow one.
- `CropModel`: see [04-aesthetic-finder.md](04-aesthetic-finder.md).
- `MotionSensor`: the gyroscope, as a first guess for the tracker. Phones without one work from the
  picture alone.

Everything runs on the phone. Nothing is sent anywhere.
