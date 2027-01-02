# Zoom

A phone sensor has a fixed number of real pixels. Zooming by Z uses 1/Z of its width; past

```
maxSafeZoom = min(sensorWidth / 1440, sensorHeight / 1080)
```

the photo would be blown up from fewer real pixels (see `docs/ZOOM_LIMITS.md`). A 12 MP sensor stays
sharp to about 2.8x.

- When a box is locked, the loop asks once for the zoom that makes the box fill 94% of the screen's
  width or 80% of its height, never past the sharp limit or the lens's own.
- What the lens can't do, the cut does: the saved photo is always the box.
- The loop waits until the picture itself shows the new zoom; the camera reports it earlier.
- Each scan starts from the zoom the user had, and the lens goes back there after the photo.
- The half circle around the shutter (the owner's idea, "With numbers"): a slide to the right zooms in,
  to the left zooms out. 28 dp doubles it, and one slide always reaches either end; a tick at 1x, 2x, 5x
  and the ends, up to 10x. A tap on a number jumps there; a tap on the yellow value in the middle goes
  back to 1x, or from 1x to 2x. Touches within 52 dp of the shutter's centre never zoom. A pinch on the
  picture works too.
- Below 1x, in this order: the main camera's own zoom; another listed camera with the same view that zooms
  out by itself; a wide lens listed as a camera of its own, or as a part of the main one (`WideLens`).
- Some phones (the vivo I2217) keep the wide lens for their own camera app: Android answers "system only
  device" for it, so it can't be offered there. Only apps that come with the phone may hold that permission
  (https://source.android.com/docs/core/camera/system-cameras). `HiddenLensProbe` checks this on any phone.
- Never send a zoom below the range the camera reports: a raw request for 0.6 crashed the vivo's camera
  driver for about 10 s. Every request goes through `zoomTheLensHas` (`ZoomLimitTest`).
