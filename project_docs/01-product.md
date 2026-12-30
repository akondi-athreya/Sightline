# The product

## What it does

Point the camera at a scene. Tap the sparkle. The app looks at what is on screen, picks
the region of it that would make an aesthetically good photograph, and draws a **yellow
frame** around that region. The user pans the phone; the frame travels with the scene.
When the frame reaches the **centre of the screen** the app zooms into it and takes
exactly one photo.

That is the whole product. Everything else — the editor, the library, the self-test — is
support around it.

## The reference app

The iPhone app **Framed – Take Aesthetic Photos** (App Store id6761207600). A 12.7 s
screen recording of it was analysed frame by frame; the findings are in
`docs/FRAMED_UX_SPEC.md`. What the recording shows:

- A small yellow rounded rectangle over a detail of the scene, a dot on its bottom-right
  corner, and a yellow horizon line beside it.
- The captions **"Size the frame. It locks when you let go."** and
  **"Snap the frame. It locks when you're set."**
- Top bar: `3:4` + chevron, flash, lens + chevron, `...`.
- Lens stops as text inside the preview bottom-left (`.5x 1x 2x 4.5x 9x`), flip at the
  end of that row.
- Bottom row: library thumbnail, shutter, `X`.
- **No mode strip** — the iPhone app has no Photo/Scan switch.

## The rules the owner set, in his words

These are requirements, not preferences. They came from testing the app on his phone.

1. **The frame's size is the analysis's output, never a constant.** "Whichever frames will
   be good and aesthetic, that much frame needs to appear." A frame covering a third of
   the picture and a frame covering a twelfth are both correct, on different scenes.
2. **Alignment means the frame has reached the centre of the viewfinder.** Not "the
   subject fills the frame" and not "the subject is inside the frame".
3. **Never tell the user to step back.** "It is saying step back, correct only, but I
   can't go back." The frame is always a crop of what is already on screen.
4. **If there is nothing worth framing, say so** — a visible message, not silence.
5. **Zoom must respect the sensor.** "If we zoom in on Android phones we won't get a good
   clarity image like on iPhones. Up to 1x or 2x on a medium-range phone."
6. **A control that does nothing must not be on screen.** "If it is not working, remove it,
   or else make it work."

## The full interaction contract

`docs/AESTHETIC_FRAME_SPEC.md` is the authoritative statement. In order:

1. Look at the live frame and find the aesthetic part of it.
2. Draw a yellow box around that region — a real rectangle, never a strip.
3. Stick to that region as the phone moves — the box is anchored to the content it was
   chosen on.
4. Guide the user until the box reaches the centre of the screen.
5. At the centre: zoom into the box and take exactly one photo.
6. If there is nothing aesthetic to frame, say "nothing worth framing here".

Explicitly **not** wanted: a box pinned to the screen, a box pinned to the buffer, a
full-height band, an instruction that flips left-right every second, "step back", or a
silent failure.

## The state machine the user experiences

```
point the phone
      |
      v
[scan] -> found?  --no-->  "Nothing worth framing here"
      |
     yes
      v
box drawn on the region, anchored to the scene
      |
      v
user pans -> box travels with the scene -> instruction says which way
      |
      v
box reaches the centre  ->  one zoom  ->  one photo
```

## Non-goals for now

Deployment, Play Store, clients, free trials, paid plans. The owner asked for these to be
out of scope until the app works.
