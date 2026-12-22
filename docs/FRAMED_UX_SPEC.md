# The Framed interaction, measured from the video

Source: a 12.7 s screen recording of the iOS app, 720x1280, 30 fps. Measurements are in
video pixels; the preview area is 648 x 1060 within it. Everything here is read off the
frames, not remembered.

## THE RULE: the frame's size comes from the analysis, never from a constant

**Corrected by the product owner, 2026-12-22.** An earlier version of this document treated
the ~8% figure below as a design rule. It is not. It is a measurement of *one frame on one
scene*, recorded because it happened to be what the app chose there.

The app analyses the live feed, decides which region would make an aesthetic photograph, and
draws the frame around **that region, at that region's size**. A scene whose best frame is a
third of the picture gets a frame a third of the picture wide; a scene whose best frame is a
detail gets a small one. Any hardcoded size band, minimum area or fixed aspect is wrong.

**The frame is always a crop of what is already on screen.** The app never asks the user to
change their distance from the subject. "Step back" is not advice this app may give: the user
is often against a wall, on a cliff edge, in a small room or on a busy street, and an
instruction that cannot be followed is worse than silence. When the subject is larger than any
aesthetic frame, the app frames a detail of the subject — a face, a pair of hands, an
architectural edge — inside the current view.

The user then moves the phone until the frame comes to **the centre of the viewfinder**. At
that moment the app zooms into the frame and takes the photo. Alignment means *centred* —
not "the subject fills the frame" and not "the subject is inside the frame".

## What the frame looks like (measured on one scene)

At 6.2 s the screen shows a **rounded yellow rectangle roughly 54 x 100 px** — about
**8% of the preview width and 9% of its height**. It sits over a specific detail in the
scene (a branch), not over a large crop of the picture.

It has:
- **~4 px yellow stroke**, corner radius ~12 px, no fill, no dimming of the surround.
- **A filled yellow dot on its bottom-right corner** — a resize handle, radius ~10 px.
- **A yellow horizontal line** beside it at the box's vertical centre, extending to about
  35% of the frame width — a horizon/level reference for the composition.

The caption below the preview, in yellow, is:

> **"Size the frame. It locks when you let go."**

So the first gesture is **drag the corner handle to size the frame**, and releasing locks
it. A second caption appears while positioning:

> **"Snap the frame. It locks when you're set."**

At 9.4 s, after the frame is set, the yellow box is gone and a **small green crosshair**
marks the centre. The zoom chip `.5x` is highlighted. The user then moves the phone so the
scene lands inside the locked frame, and the shutter fires.

## Why our implementation is wrong

Our bracket is drawn from the coach's target crop, which on the last device session was
`0.00,0.00 → 1.00,0.42` — **the top 42% of the screen, full width**. That is not a frame the
user can aim at; it is a band. The iOS app's frame is ~8% of the width: a small window onto
a detail. The two ideas produce different interactions — ours asks the user to fill a crop,
theirs asks the user to place a small window over something worth shooting.

## Layout, from the same frames

Top bar, over the preview: `3:4` with a ratio glyph and a chevron, a flash icon, a lens
icon with a chevron, and a `...` menu.

Inside the preview, bottom-left: the lens stops as text — `.5x 1x 2x 4.5x 9x` — with the
active one in a dark pill, and a camera-flip icon at the right end of that row.

Below the preview, centred: the yellow caption line.

Then a control row: a timer icon and a pose (person) icon.

Then the bottom row: library thumbnail (square, dark), a large white shutter ring, and a
round `X` to cancel.

There is no mode strip. `Photo`/`Scan` do not exist in the iOS app; the frame is summoned
by the sparkle and dismissed by the `X`.

## What to replicate, and what to adapt

Replicate: the small resizable frame, the corner handle, the horizon line, both captions,
the layout order above, and the "locks when you let go / when you're set" behaviour.

Adapt for Android where the platform differs (haptics, the shutter ring, system insets).
Do not add a mode strip to imitate nothing; if our sparkle stays, it belongs where the iOS
app puts its sparkle.
