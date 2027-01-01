# The editor

Looks (presets) plus eleven-odd sliders under Light, Colour and Film. Hold the photo to see it as
taken; Undo goes back one drag.

- `PhotoEngine` is plain arithmetic on rows of pixels. The preview and the saved photo run the same
  code, so what you see is what you get, on every phone. A 12 MP photo takes under a second on a
  computer.
- It replaced an OpenGL pipeline that had never been proven on a phone, stretched the preview and
  ignored which way up a photo was stored.
- **Saving** writes a full-size upright JPEG with the photo's date and camera facts, adds it to the
  gallery, and only then removes the previous edited copy. The edit is stored with the photo, so it
  opens with the sliders where they were. Saving "no changes" removes the edited copy.
- Curves, light leaks, dust, scratches, frames and the date stamp are not in v1.
