# Camera and models

- `CameraSession` binds preview, photo and analysis, all 4:3 so they show the same part of the scene.
  The analysis stream keeps only the newest picture.
- `PersonFinder`: MediaPipe with `person_detector.tflite` (EfficientDet-Lite0, Apache 2.0). Finds people
  and the main other thing. It runs only when the loop looks for a box, never to follow one.
- `CropModel`: see [04-aesthetic-finder.md](04-aesthetic-finder.md).
- `MotionSensor`: the gyroscope, as a first guess for the tracker. Phones without one work from the
  picture alone.

Everything runs on the phone. Nothing is sent anywhere.
