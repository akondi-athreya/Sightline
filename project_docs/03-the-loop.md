# The loop

`coach/.../loop/FramingLoop.kt`. Plain Kotlin, one thread, no Android, so tests play whole sessions
through it with shaky hands, walking people and slow lenses (`FakeHands`). Thresholds are in the
class's companion object; distances are in picture widths.

| phase | what happens | leaves when |
|---|---|---|
| SEARCHING | waits until the phone is held still for 0.45 s, then looks, up to 3 times 0.4 s apart | a box is found, or "Try another spot" / "Too dark here" |
| GUIDING | the box sticks to the scene; one word says where to go | the box is in the middle and calm for 0.18 s |
| LOCKED | the lens zooms until the box fills the screen; waits until the *picture* shows the zoom and is steady | photo, or back to GUIDING if it drifted |
| CAPTURING | exactly one photo; a failed one is retried, 3 tries at most | saved or failed |
| RESTING | "Got it!", lens back, waits for a new scene | the view has moved by about a third |

- **Following the scene.** `SceneTracker` matches each picture with the one the box was chosen on,
  starting from what the motion sensor says. It follows the background, not a person walking by.
- **Walking.** When steps help (`Walk`), the tracker holds on to the subject and not the wall behind, which
  grows more slowly. The words are "Step closer", "Good to shoot" (sharp enough) and "Perfect" (there). Someone
  who stands still for 2.5 s gets the photo from where they are.
- **Words** keep their axis until the other is clearly worse, so they don't flicker.
- **The user is in charge.** The shutter takes a normal photo, or the box while walking to it. A tap on the box's cross
  dismisses it, its corners resize it, a pinch sets the zoom the loop comes back to.
- **Battery and heat** (`Pacing`): after 45 s without use, or when warm or saving battery, it looks
  about ten times a second. When the phone reports severe heat it stops looking ("Cooling down").
  After 2.5 minutes the screen may turn off.

Measured in simulation: 20 of 20 runs give exactly one photo, in bright, dark, failed-photo and
two-in-a-row sessions.
