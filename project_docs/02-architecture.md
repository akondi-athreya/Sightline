# Architecture

## Modules

| module | what lives in it |
|---|---|
| `:app` | the shell (`SightlineApp`), the one shot library (`LibraryWiring`, `AppLibrary`), self-test, test clips |
| `:core-ui` | `hand/`: the handwriting font, marker box, buttons and notices every screen is made of |
| `:trace` | the session recorder behind "Send a report" |
| `:camera` | CameraX binding, analysis pictures, capture, gallery publishing, reading and cutting photo files |
| `:coach` | the loop, the scene tracker, the frame finder, the two models. No Compose |
| `:edit` | the photo editor's arithmetic (`PhotoEngine`) and what an edit is (`PhotoEdit`). No Android |
| `:library` | `ShotStore`: which photos exist and which files belong to them |
| `:feature-camera` | the viewfinder and `LoopDriver`, which joins camera, motion sensor and loop |
| `:feature-develop` | the edit screen |
| `:feature-library` | the photo grid and the single photo |
| `:pose` | pose silhouettes; in the repository, not in the app |

## One camera picture

```
CameraX analysis stream (4:3, newest picture only)
   -> LoopDriver (analysis thread)
        Pacing: needed now, skip, or pause (idle, warm, hot)
        GrayImage: 96 x 128, upright
        motion sensor: how far the phone turned since the last picture
   -> FramingLoop: hold still, find, guide, lock, take one photo, rest
        SceneFrameFinder (only when looking): PersonFinder + CropModel
   -> LoopState (box, word) to the screen; SetZoom and Capture to the camera
```

## One photo

`CaptureController` writes the whole photo to `filesDir/originals/IMG_x.jpg` and never changes it.
`BoxCut` lines the box up with that photo (`PhotoAligner`) and the framed part becomes
`IMG_x.photo.jpg`, which is what goes to the gallery. An edit becomes `IMG_x-edited-*.jpg`.

Leaving the camera screen waits until the picture has arrived, because closing the camera loses it.

## Coordinates

Every box is in the **upright, unmirrored picture**, 0..1 from the top left. Only `ViewMapping`
knows the screen: cropping to its shape, and mirroring for the selfie camera.
