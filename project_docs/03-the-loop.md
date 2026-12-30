# The loop — state machine and guidance

## Modes

`CoachMode`: `OFF` → `WATCHING` → `GUIDING` → `ARMED` → `CAPTURING`, then back.

- **OFF** — nothing scanned.
- **WATCHING** — a target exists; no instruction yet.
- **GUIDING** — an instruction is on screen.
- **ARMED** — the frame is centred; the shutter ring is lit.
- **CAPTURING** — a capture has been emitted; the latch is held until it finishes.

A scan that finds nothing stays `OFF` and reports `scan.nothing`.

## The solver

`GuidanceSolver` turns (frame, subject, target) into a verb and a frame position.

### Where the frame is

```
frameCentre = targetCentre + (subjectCentre - anchorCentre)
```

`anchorCentre` is the subject's centre on the **first frame after a reset** — the scene
the frame was chosen on. That is what makes the box "ride the scene".

The drawn position uses its own filter, separate from the instruction's smoothing:

| constant | value | what it does |
|---|---|---|
| `POSITION_DEADBAND` | **0.04** | below 4% of movement the drawn box does not move at all |
| `POSITION_MOTION_BASELINE_FRAMES` | 8 | frames over which "is this a real move" is judged |
| `POSITION_SUSTAINED_MOTION` | 0.07 | net travel over that baseline that counts as a real move |

Two states: **HOLD** (within the deadband — box frozen) and **FOLLOW** (above it — the box
is *set* to the measurement, not blended, so there is no lag).

Why a deadband and not a smoothing factor: the detector jitters **±3.3% of the frame** on
a still phone (measured from the 0.9.8 trace). A slow pan moves the subject *less* than
that, so no alpha can separate the two — only consistency over time can.

### The instruction

| constant | value | meaning |
|---|---|---|
| `CENTRE` | 0.5 | the viewfinder centre |
| `POSITION_TOLERANCE` | **0.07** | enter a pan when the frame is more than 7% off centre; also the ALIGNED tolerance |
| `POSITION_RELEASE_TOLERANCE` | **0.05** | release a pan only when the frame is back inside 5% — the hysteresis |
| `OPPOSITE_SWING_TOLERANCE` | 0.12 | to reverse a pan the frame must cross the centre and get 7% out the far side |
| `MIN_FRAMES_BETWEEN_REVERSALS` | **24** | at most one direction reversal per 24 frames (~800 ms at 30 fps) |
| `VERB_PERSIST_MS` | 250 | a new verb must hold this long before it is shown |
| `ALIGNED_ENTER_FRAMES` | 5 | consecutive aligned frames to enter the aligned latch |
| `ALIGNED_EXIT_FRAMES` | 3 | consecutive bad frames to leave it |
| `ROLL_LIMIT_DEGREES` | 1.5 | roll beyond this wins over a position error |

Verbs: `MOVE_LEFT`, `MOVE_RIGHT`, `MOVE_UP`, `MOVE_DOWN`, `HOLD_STILL`, `ALIGNED`,
`SUBJECT_LOST`. **`STEP_BACK` and `STEP_CLOSER` are not reachable** — they exist in the
enum only so an exhaustive `when` still compiles.

The copy for a verb is the verb's meaning for the *scene*: a frame to the left of centre
gives `MOVE_RIGHT`, meaning the scene must travel right.

### Capture

- On the edge into ARMED the solver issues **one** `SetZoom` to realise the frame:
  `ratio = 1 / max(frame.width, frame.height)`, clamped to the safe ceiling.
- `autoCaptureDwellFrames = 8` aligned frames, with up to `autoCaptureNearMissFrames = 5`
  non-aligned frames inside that window.
- `autoCaptureGiveUpFrames = 90` — after that the app hands over ("press the shutter").
- Exactly one `Capture` per aligned moment; the latch is held until `onCaptureFinished`.

### Other config defaults (`CoachConfig`)

`zoomRateLimitFrames = 6`, `zoomStepLimit = 2.0`, `minSubjectAreaFraction = 0.002`,
`minZoom = 1.0`, `maxZoom = 8.0`, `sensorOrientationDegrees = 90`, `sensorAspect = 4:3`,
`viewAspect = 3:4`, `maxSafeZoom = +Infinity` (overridden by the device ceiling).

## What went wrong before, and when it was fixed

| symptom | cause | version |
|---|---|---|
| frame never armed, 0 auto-captures | the target did not contain the subject — alignment was geometrically impossible | 0.9.5 |
| "step back" forever | the solver tried to make the subject *fill* the crop | 0.9.6 |
| zoom ran to 10x | size was judged on one axis; the subject's bottom edge was the frame edge | 0.9.5 |
| instruction flipped every second | one threshold doing two jobs, no hysteresis | 0.9.7 |
| frame was a full-height band | `maxHeight = if (na <= 1f) 1f else 1f / na` was always 1.0 on a landscape sensor | 0.9.7 |
| box did not follow the scene | the overlay drew the crop chosen at scan time, not its live position | 0.9.7 |
| box flickered 3x/second | the filter assumed ±1% jitter; the detector's is ±3.3% | 0.9.9 (unreleased) |
| "gave up" logged 1 ms after every capture | the guard counted ARMED→CAPTURING as the give-up edge | 0.9.8 |
