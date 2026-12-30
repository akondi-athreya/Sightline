# Version history

Every APK handed over, newest first. Full text in `CHANGELOG.md`.

| version | date | the headline |
|---|---|---|
| **0.9.8** | 2026-12-26 | the UI rebuild, the box follows the hand, tighter frames, editor honest |
| **0.9.7** | 2026-12-23 | the frame is finally a rectangle; the instruction stops flipping |
| **0.9.6** | 2026-12-22 | the loop works the way the iPhone app does (crop of the live view, centred) |
| **0.9.5** | 2026-12-22 | the loop becomes reachable — targets contain their subject; step back removed |
| **0.9.4** | 2026-12-21 | the session recorder; the self-test; the FrameDispatcher fix |
| **0.9.3** | 2026-12-21 | APK delivered — **no CHANGELOG entry exists for it** (a gap in this file's source) |
| **0.9.2** | 2026-12-21 | the on-device self-test; the NaN geometry fix |
| **0.9.0** | 2026-12-19 | first build with the coach wired |
| 0.5.0 → 0.1.0 | 2026-12-18/19 | early viewfinder / gallery / develop builds |

## The short story of 0.9.x

- **0.9.0–0.9.4** built the parts: camera, analysis, detector, coach, self-test, trace.
  Everything passed its own tests; the loop had never fired on a device.
- **0.9.5** found why: the target could never contain the subject, so ARMED was
  geometrically unreachable.
- **0.9.6** changed the rule — the frame is a crop of the live view, aligned when it
  reaches the centre; step-back removed; zoom capped by the sensor.
- **0.9.7** found the band bug (one expression always 1.0) and the flip-flop; the new
  `AestheticFinder` replaced `FrameScorer`.
- **0.9.8** the UI rebuild, the frame shrinks to 33% of the picture, the box tracks the
  hand, the editor's dead sliders removed.

## After 0.9.8 (in the repository, not in an APK yet)

- the flicker fix (deadband 4%, the detector jitters ±3.3%)
- the debug chips moved off the top bar
- the lens stop is a 48 dp circle
- `coach.subject.measured` trace event wired through `:trace`

These are what 0.9.9 would contain.
