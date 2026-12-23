# The aesthetic frame — the contract

Written from the product owner's specification, 2026-12-23. Every line here is a
requirement, not a description of what the code currently does.

## What the app must do, in order

1. **Look at the live frame and find the aesthetic part of it.** Not "the subject" — the
   region of this particular scene that would make a good photograph. Its size comes from
   the analysis. A frame is a rectangle of a real photographic aspect (3:4, 4:5, 1:1, 9:16),
   never a strip that touches two opposite edges.
2. **Draw a yellow box around that region.** The box is the frame the photo will be.
3. **Stick to that region as the phone moves.** The box is anchored to *the content it was
   chosen on*, not to the screen and not to the detector's box. Pan left and the box travels
   with the scene, to the right of the screen. This is the part that has been wrong: the box
   must hold its place on the thing it was drawn around.
4. **Guide the user until the box reaches the centre of the screen.** The instruction is
   about where the *box* must travel, and it must not flip back and forth — one instruction
   at a time, stable, until the user has acted on it.
5. **At the centre: zoom into the box and take exactly one photo.**
6. **If there is nothing aesthetic to frame, say so.** A plain, short message on the caption
   line — "nothing worth framing here" — rather than a box drawn around nothing, and rather
   than silence. Then the user can re-scan.

## The properties that make it feel right

- **The box is small enough to be a frame and large enough to contain something.** It never
  spans the full width or the full height.
- **The box is stable.** No jitter: the same scene held still must produce the same box
  within a pixel or two, not a box that crawls.
- **The box is anchored.** If the phone pans, the box moves by exactly the same amount as
  the scene underneath it. This is what "stick to that area" means, and it is measurable:
  the box's displacement between two frames must equal the subject's displacement.
- **The instruction follows the box, not the subject.** "Pan left" means *the box is to the
  left of centre, move the phone left so it comes to the centre*.
- **Nothing is said twice.** An instruction changes only when the required action changes,
  with hysteresis at the boundary and a floor on how often it can change.
- **Zoom only at the end, and only once.** The lens moves when the box is centred, to realise
  the frame, within the sensor's safe ceiling (see `ZOOM_LIMITS.md`).
- **One photo.** Exactly one capture per aligned moment.

## The state machine the user experiences

```
point the phone
      |
      v
[scan] -> found?  --no-->  "nothing worth framing here"  (user may re-scan)
      |
     yes
      v
box drawn on the region, anchored to the scene
      |
      v
user pans -> box travels with the scene -> instruction tells them which way
      |
      v
box reaches the centre  ->  one zoom  ->  one photo
```

## What is explicitly NOT wanted

- A box pinned to the screen while the picture slides underneath.
- A box pinned to the buffer while the picture slides (the current bug).
- A band: a box whose top is 0.00 and bottom 1.00.
- An instruction that alternates between "pan left" and "pan right" every second.
- Asking the user to change their distance from the subject ("step back").
- A silent failure: if there is nothing to frame, say so.
