# Why we may not zoom as far as the iPhone

Raised by the product owner, 2026-12-22:

> "If we zoom in on Android phones we won't get a good clarity image like on iPhones. Up to
> 1x or 2x we can go on a medium-range Android phone, and based on the camera specs we can go
> up to some zooming level. Not zooming in entirely and clicking pictures."

This is correct, and it is a hardware fact, not a preference.

## The arithmetic

A phone sensor delivers W x H pixels. Zooming by Z makes the camera read a region of
`W/Z x H/Z` sensor pixels. The photograph is still delivered at W x H, so:

- while `W/Z >= outputWidth` and `H/Z >= outputHeight`, every output pixel comes from a
  sensor pixel that exists — the image is **oversampled**, and quality holds;
- past that point the camera is **inventing pixels**. On an iPhone the pipeline hides this
  well; on a mid-range Android the crop goes soft, noisy and blocky quickly.

So the safe ceiling is:

```
maxSafeZoom = min(sensorWidth / outputWidth, sensorHeight / outputHeight)
```

Worked example on a common mid-range sensor — 4000 x 3000 delivering a 1080 x 1440 portrait
crop: `min(4000/1080, 3000/1440) = min(3.70, 2.08) = 2.08x`. Past 2.08x the phone is
upscaling. That is exactly the "1x or 2x" the owner described.

A flagship 50 MP sensor (8160 x 6120) to the same crop gives `min(7.55, 4.25) = 4.25x` — so
the ceiling is per-device and must be **computed from the probe**, never assumed.

## What the app must do

1. **Never zoom past `maxSafeZoom`** to realise a frame. The device already reports its JPEG
   dimensions in `CameraCapabilities.sensorJpegWidth/Height`; the probe has this data.
2. **Prefer cropping to zooming.** If the frame can be delivered by cropping the sensor
   output at capture time, do that — it costs nothing, because those pixels were captured
   anyway. Zooming is only needed to make the *preview* show what the saved photo will be.
3. **When the frame cannot be realised within the safe ceiling**, do not zoom and do not
   refuse: deliver the crop at the highest real resolution available and accept the frame as
   it is. A sharp photo that is framed slightly wide beats a soft one that is framed exactly.
4. **Say it, once.** If the app declines to zoom further, that is a fact about the device, not
   a failure. It must not look like a bug.
5. The zoom ceiling shown to the user (the lens stops row) should never offer a stop past
   `maxSafeZoom` for the current capture size.

## Where this lives

`CoachConfig.forBoundLens` must take the safe ceiling and pass it as the zoom limit, so the
solver cannot issue a ratio the sensor cannot deliver. The constant is derived, never typed.
