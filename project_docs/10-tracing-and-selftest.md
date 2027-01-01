# Reports, self-test and test clips

All three are under "More" in test builds.

- **Send a report** shares a text file with the last 2000 events. Useful ones: `loop.phase`,
  `loop.found`, `loop.locked`, `loop.capture`, `loop.drifted`, `loop.lost`, `look.took` (ms per scan),
  `loop.pace` (pictures a second), `loop.paused` (heat), `grey.*`, `photo.saved`, `capture.failed`.
- **Self-test** checks the camera, the picture stream and its shape, both models (the crop model
  against known ratings), a full look, zoom, a photo cut to a square, the gallery and storage.
- **Record a test clip** keeps about 20 s of what the loop sees: small grey pictures, zoom and motion.
  A computer can replay it through the same loop.
