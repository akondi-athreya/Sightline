# Sightline UI specification v1.0

Derived from a survey of Apple Camera, Halide, Obscura, VSCO, Google Camera, Leica LUX and
the iOS app this project is modelled on. Every value is a decision, not a suggestion.

## The six rules every camera app in the survey follows

1. The viewfinder is the hero; chrome floats on it or sits in dead space.
2. Shutter / last shot / flip sit in fixed relative positions at the bottom — a convention,
   because that is where a thumb lands and users arrive trained by the system camera.
3. Anything rare is hidden until needed.
4. One accent colour, used only for active state.
5. Text appears only for transient confirmation, never as permanent labels.
6. The palette is monochrome so the image is the only coloured thing on screen.

## Layout — 411 x 914 dp reference (1080x2400 @ 420 dpi)

```
status bar inset            24 dp
TOP BAR                     56 dp     aspect · flash · grid · timer
dead space                  35 dp     pure #000000
PHOTO FRAME            411 x 548 dp   live preview, 3:4, full width, centred
dead space                  35 dp
padding                     12 dp
HINT ROW                    32 dp     lens chips  <->  guidance caption
gap                          8 dp
SHUTTER ROW                 88 dp     thumb 40 | SHUTTER 66 | flip 48
gap                          8 dp
MODE STRIP                  32 dp     Photo · Scan
padding                     12 dp
nav bar inset               24 dp
```

Chrome is **29.8%** of screen height and **never covers the photo frame** at rest.
The photo occupies **60%** of the screen — the same figure Apple and Leica LUX converge on.

## The shutter, exactly

66 dp outer, 6 dp white ring, 54 dp white disc, 3 dp transparent gap, 88 dp touch target,
3 dp edge rejection so a grip on the ring does not fire. Disabled = 40% opacity.
When aligned: a 2 dp accent ring at r=30 dp between disc and ring.
A circle with a concentric disc is the universal shutter affordance. No label, no icon.

## Icons — one rule

**1.75 dp stroke at 24 dp, round caps and joins, no corner sharper than 2 dp, a 20 dp live
area inside a 24 dp box, flat — no gradients, no shadows.** Filled shapes only for the
active state of a toggle and the flash-on bolt. Draw every icon as a Compose `Canvas` +
`Path`; no icon library.

| icon | draw |
|---|---|
| flip | circle r=6.5 at (12,12); two arcs with arrowheads |
| flash on | filled bolt polygon |
| flash auto | same bolt, stroked |
| flash off | bolt + slash with a black halo under it |
| grid | four lines at x=9,15 and y=9,15 |
| aspect | rounded rect (3,6)-(21,18) r=2 + double-headed arrow on y=12 |
| scan | four-point sparkle, filled, cubic curves |
| timer | circle r=7.5 at (12,13.5), stem, cap, hand |
| develop | three rails with filled knobs |
| library | rounded rect + two stacked lines above |
| back / close / check / share | standard stroked glyphs |

Never scale a 24 dp path up to 48 dp; redraw at the target size so the stroke stays 1.75 dp.

## Colour

| token | hex | alpha | role |
|---|---|---|---|
| Void | #000000 | 100 | stage surround, letterbox |
| Surface | #0E0E10 | 100 | Develop / Library background |
| SurfaceRaised | #1C1C1E | 100 | chips, tracks |
| OnChrome | #FFFFFF | 100 | icons and text over the preview |
| OnChromeMuted | #FFFFFF | 70 | inactive labels |
| OnSurfaceMuted | #B3B3B3 | 100 | secondary text |
| Accent | #FFD60A | 100 | active state, brackets, aligned ring |
| ScrimChrome | #000000 | **55** | base under any icon over the preview |
| ScrimBar | #000000 | **72** | top and bottom bars |
| GuideHalo | #000000 | 55 | halo under every guide stroke |

Three rules fall out of the measured contrast:

1. **55% is the minimum scrim.** White on a 55% black scrim over a blown white sky measures
   4.74:1 — just past the 4.5:1 text threshold. Anything lighter fails.
2. **Yellow is an identity colour, not a legibility colour.** At 1.41:1 against a white sky
   it is invisible. It may only appear with a black halo underneath, and it must never
   carry text over the preview — captions are white.
3. **Every guide line is drawn twice:** a 55% black halo, then the core on top at a smaller
   width. Core-against-halo never drops below 4.7:1 on any background, so the shape is
   always perceivable — on a white sky the halo does the work, in a dark room the core does.

## Typography

Roboto, tabular figures on every numeral. Text appears in exactly five places:
guidance captions 14sp/500, mode labels 13sp/600, HUD readouts 12sp/500 tnum,
Develop section headers 12sp/600 uppercase, screen titles 22sp/500.
Never below 11 sp. Never a sentence in the viewfinder at rest. Never text as a button label.

## Motion — fast in, slow out, no bounce

| event | property | duration | easing |
|---|---|---|---|
| shutter press | disc scale 1.00 -> 0.88 | 90 ms | emphasized.accelerate |
| shutter release | 0.88 -> 1.00 | 180 ms | emphasized.decelerate |
| capture flash | white alpha 0 -> 0.12 -> 0 | 180 ms | linear |
| thumbnail flight | frame -> 40 dp thumb | 420 ms, 60 ms delay | emphasized.decelerate |
| brackets appear | scale 1.06 -> 1.00, alpha 0 -> 1 | 240 ms | emphasized.decelerate |
| aligned | bracket inset 0 -> 4 dp | 160 ms | emphasized.decelerate |
| aspect change | frame rect | 250 ms | standard.decelerate |

Camera motion is fast in, slow out, no bounce, no overshoot. Anything above 300 ms on a
press feels like software; anything elastic feels like a toy. Do not use Material springs here.

## Haptics — one per gesture

Shutter fires `Confirm`. Capture failure fires `Reject`. Mode strip and lens chips fire
`SegmentTick`. Grid/flash toggles fire `ToggleOn`/`ToggleOff`. Guidance crossing into
alignment fires `GestureThresholdActivate`. Develop slider drag fires `SegmentFrequentTick`.
No haptic on navigation, scroll or transitions. Never fire on press-down *and* capture.

## The five anti-patterns to avoid

1. **Chrome that shifts when the preview loads** — fix by reserving the frame rect before
   the first frame arrives.
2. **A shutter that looks like a form button** — fix: circle + concentric disc, no label.
3. **Text where an icon belongs** — fix: icons at rest, text only for transient confirmation.
4. **A coloured UI** — fix: monochrome chrome, one accent for active state only.
5. **A flash that blinds** — fix: 12% peak over 180 ms, 6% when reduced motion is on.

## If you only change three things

1. Give the shutter the 66 dp circle-with-disc treatment and the 90/180 ms press.
2. Replace every text button in the viewfinder with a 1.75 dp stroked Canvas icon at 48 dp.
3. Put the chrome in black dead space so nothing ever covers the photo frame.
