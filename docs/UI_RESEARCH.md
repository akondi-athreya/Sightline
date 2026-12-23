# How the best camera apps present a viewfinder

Research notes written before a line of UI code was changed, for the Sightline viewfinder rewrite.

## How these notes were made, and their limits

Everything below is read off published reviews, design write-ups, teardowns and Apple/Google
documentation-adjacent material, plus the one measurement this project already owns:
`docs/FRAMED_UX_SPEC.md`, which was read off a 12.7 s screen recording of the iOS app the
interaction is modelled on. Where a figure (a type size, an alpha, a spacing) is not published,
this document says **not stated** rather than inventing one. No screen was measured directly for
this survey except Framed's, so the numbers that follow are of two kinds and are labelled as such:
*measured* (Framed, from the recording) and *reported* (everything else, from a written source).

The point of the survey is not to copy a layout. It is to find the handful of decisions that all
six apps make the same way, because those are the ones a user arrives already trained on.

---

## 1. Apple Camera — iOS 17 / 18

The reference every other camera app is judged against, and the layout most people's thumbs have
learned.

**Layout grid, top to bottom.** A narrow quick-tool row above the live image (flash, Live Photo, and
a caret that opens a hidden drawer); the live viewfinder taking the large majority of the screen;
the lens/zoom stops near the bottom of the frame; the mode strip between the image and the shutter
(`CINEMATIC · VIDEO · PHOTO · PORTRAIT · PANO`, the active one centred and in yellow); then the
capture row: recent-photo thumbnail at the left, the large white shutter in the centre, the
camera-flip at the right. The viewfinder occupies roughly 60% of the height on a modern iPhone,
which is the figure the project's own `docs/UI_SPEC.md` already targets.

**Control set.** Deliberately small at rest: flash, Live Photo, caret, zoom stops, mode strip,
shutter, thumbnail, flip. Everything rare — aspect ratio, timer, filters, exposure compensation,
Photographic Styles, night mode — is one tap behind the caret's drawer, not on the viewfinder.

**Visual hierarchy.** Three levels, and no fourth:
1. The shutter: a large white ring around a white disc. It is the only large filled white shape on
   the screen and the only element with real mass.
2. The capture row's two neighbours (thumbnail, flip): small, monochrome, ~44 pt targets.
3. Everything else: thin monochrome glyphs and small uppercase words, all at low visual weight.

Yellow is used for exactly two things: the active mode label, and the active zoom stop (the selected
stop is drawn inside a circle and in yellow). It is an identity colour, not a legibility colour, and
it never carries a sentence.

**Type scale.** Uppercase mode labels at a small size (reported as small caps-like, exact size **not
stated**), zoom numerals with fixed-width figures, no body text anywhere, and no label under any
icon. The rule that can be inferred from every screenshot in the sources: text appears only where a
glyph cannot express a discrete state (which mode, which ratio), never as a description of what a
button does.

**Motion.** The mode strip slides and the label crossfades; the thumbnail animates into its corner
after a capture; the shutter has a press state; the capture flash is a brief white overlay. Nothing
bounces, nothing overshoots, and no transition on this screen exceeds roughly 300 ms.

**What is *not* on the screen.** No settings labels, no numbers other than zoom, no permanent grid or
level unless the user enabled them, no histogram, no mode menu, no "Cancel". The screen at rest is
the picture, a ring, and a row of small words.

**Worth knowing.** Apple itself cut this screen down twice. iOS 26 moved most of the top bar's
controls behind a single "Camera Controls" button and reduced the modes to Photo and Video with the
rest a swipe away, and the widely reported reaction was relief: the older layout produced "too much
active clutter around the shutter button", with users discovering mid-composition that they were in
pano or looking at themselves. That is the strongest available evidence for the principle this
rewrite follows: *rare controls are not removed, they are moved one gesture away.*

---

## 2. Halide and Obscura — premium manual cameras

These two carry the densest control sets on iOS and are the best available study of how density is
kept from feeling cluttered. They solve it in opposite ways, and both answers are useful.

### Halide (Lux)

**The stated philosophy** is "stay out of the way", implemented as what Lux calls *Intelligent
Activation*: a control materialises only while the gesture that needs it is happening, and vanishes
on release. The focus loupe appears when you begin dragging the focus dial and disappears when you
let go; a one-line readout above the shutter briefly names whatever you just toggled, then goes.

**Layout grid.** The viewfinder is uncovered. Everything interactive is pushed into the bottom band
within thumb reach — the "Quick Bar" of controls sits immediately under the viewfinder, with the
remaining features revealed by a vertical swipe that expands it in place. Non-interactive readouts
(histogram, exposure value, location) are tucked into the "ears" beside the notch, i.e. into space
that costs the picture nothing. The shutter, the last shot and the feature controls are the three
things the design protects.

**Control set.** Two layers: a Quick Bar of the five or six controls a photographer touches per
session (histogram, grid, flip, flash, RAW, timer, white balance), and a second level that appears
only in the mode that needs it (manual ISO/shutter speed, focus peaking, zebra stripes). The user can
re-order the Quick Bar, which is the escape hatch for "your six are not my six".

**Visual hierarchy.** One filled, high-contrast shutter; every other control the same stroke weight
and the same size; state expressed by tint, not by size. Nothing on the screen is larger than the
shutter except the picture.

**Type.** Numeric readouts only, monospaced-feeling, small. Text is used as a readout (exposure
value) or as transient confirmation (the one-line name above the shutter), never as a permanent
label under an icon.

**Motion.** Haptics per detent are the primary feedback channel, and the visual motion is
*appearance and disappearance* rather than movement: the loupe pops in, the Quick Bar expands, a
confirmation line fades. Short, mechanical, no easing flourish.

### Obscura

**The problem Obscura set out to solve** was the opposite failure: Obscura 1 "crammed a lot of
functionality below the viewfinder" and hid filters behind an undiscoverable swipe. Obscura 2's
answer was a **Control Wheel** — a physical-dial metaphor in which eleven controls live inside one
element, with the selected one at the top of the arch and its two neighbours faded on either side.
Obscura 3 removed the wheel (it could not express per-mode options) and replaced it with *two rows of
options above the shutter*, keeping a consistent interaction model: pick a mode, drill into its
options, back out via the same `x` in the same place.

**The transferable lesson** is not the wheel. It is that a dense control set is not decluttered by
making each control smaller or dimmer — Obscura 2's controls are not visually quieter than its
predecessor's. It is decluttered by **putting the whole set in one place, showing one level at a
time, and making the current level unmistakable.** Both apps also keep the entire control set in the
bottom third, because that is the only area a thumb reaches while the phone is held steady.

---

## 3. Google Camera / Pixel Camera

The Android reference, and the one whose conventions Sightline inherits by being an Android app.

**Layout grid.** Nearly everything is along the bottom: the round shutter centred, the last photo on
one side and the flip on the other, Settings at the bottom-left and Controls at the bottom-right
(since the 2023 redesign, which moved the settings pill off the top of the screen precisely for
reachability), the zoom buttons *directly above the shutter*, and the mode carousel above those,
overlaid on the viewfinder. The 2023 redesign left the top of the screen empty.

**The mode carousel** is a horizontally swipeable row of mode names with the active one centred —
the pattern that has settled across Android. It shows neighbouring modes without a tap, so the range
of the product is learned by looking, and switching is a thumb swipe in the place the thumb already
is. It stops working past roughly five or six modes, at which point the honest answer is that the
extra entries are features, not modes.

**The shutter treatment.** Historically a white disc inside a white ring. In the Material 3
Expressive redesign (Pixel Camera 10.x) it became **a solid circle inside a transparent ring**, and
the two buttons flanking it became *rounded squares* while selected items elsewhere in the UI are
placed *in a circle*. That is a precise hierarchy statement worth stealing: **the circle is reserved
for the shutter and for selection; everything else is a rounded square or a bare glyph.**

**Type scale.** Small, tight, mostly numerals — zoom ratios above the shutter, mode names in the
carousel, no sentences. The 10.x redesign adjusted font sizes throughout "including the zoom
shortcuts", which is a reminder that the zoom row is read at a glance and its numerals must be
legible at a distance.

**Motion.** The mode carousel slides with momentum; the thumbnail gets a distinctive capture
animation; the shutter animates while a long-exposure or AI capture runs. Motion is used to say
"something is running" rather than to decorate transitions.

---

## 4. Nothing Camera and Leica Lux — restraint, monochrome plus one accent

Both are studies in *subtraction*, and both show the failure mode of over-subtraction.

**Nothing.** Nothing OS is monochrome — black, white, grey — built on its own dot-matrix typeface
(Ndot), with **red as the only accent**, "used sparingly, much like a recording light". Nothing OS 5's
camera keeps the same discipline: the viewfinder, mode switch and settings panel are monochrome with
a single red accent, the mode carousel was cleaned up, and reviewers describe the shutter as feeling
instant. The brand argument for the palette is explicitly about calm: it removes the noise of a
colourful interface so the screen shows the subject.

**Leica Lux.** The viewfinder takes roughly 60% of the screen with a black "forehead" above and a
black "chin" below — the same 60% figure Apple and the project's own spec converge on. The UI is
monochrome, essentially icon-free, with type rooted in Leica's engraved-dial faces (LG1056 in the
apps) and the red dot used sparingly. Above the white shutter sits **one** control that is always
ready: the exposure-compensation dial, plus a single focal-length readout. Everything else (manual
ISO, shutter speed, white balance) is behind a swipe; a mode button at the bottom-right opens a small
menu.

**The failure mode, and why it matters here.** Reviewers are consistent that Lux's restraint goes one
step too far: the lens switcher needs an extra tap because only one focal length is shown at a time;
ISO takes three taps; the format icon is technically tappable but so unresponsive that a reviewer
discovered its function two weeks in. Minimal is not the same as hidden-and-unresponsive. **Subtract
what is rare; never subtract what is used on every shot, and never leave a control that looks live
and does not respond.**

**Typography is the brand.** Both apps carry identity in the type and the palette rather than in
ornament. The corollary for Sightline, which cannot ship a custom typeface: identity has to come from
weight, tracking, tabular figures and restraint in what is written — not from a font file.

---

## 5. Framed — the interaction this app actually implements

Read off the recording in `docs/FRAMED_UX_SPEC.md`; this is the only *measured* source in the survey
and it constrains the rewrite, so it is restated here in the terms the other sections use.

**Layout grid (measured).** Top bar over the preview: `3:4` with a ratio glyph and a chevron, flash,
a lens control with a chevron, and `...`. Inside the preview, bottom-left: the lens stops as text —
`.5x 1x 2x 4.5x 9x` — with the active one in a dark pill and a camera-flip icon at the right end of
that row. Below the preview, centred: the yellow caption line. Then a control row: timer and a pose
(person) glyph. Then the bottom row: library thumbnail (square, dark), a large white shutter ring,
and a round `X`. **There is no mode strip.**

**The frame.** A rounded yellow rectangle — measured at ~54 x 100 px on one scene, i.e. about 8% of
the preview width — with a ~4 px stroke, ~12 px corner radius, no fill, no dimming of the surround, a
filled yellow dot on its bottom-right corner as a resize handle, and a yellow horizon line beside it
at the box's vertical centre running to ~35% of the frame width. The size is an **output of the
analysis**, not a constant: the spec is emphatic that any fixed size band is wrong.

**The copy.** Two yellow captions, verbatim: *"Size the frame. It locks when you let go."* and
*"Snap the frame. It locks when you're set."* After the frame is set, the yellow box is replaced by a
small green crosshair at the centre and the app aligns, zooms and fires.

**Compatibility requirement.** The rewrite keeps the order (top bar → picture → caption → control
row → shutter row), keeps the frame and its handle and horizon line, keeps both captions, keeps the
lens stops as text inside the picture with the active one pilled and the flip at that row's end, and
keeps the `X`. It may improve spacing, type, hierarchy and motion; it may not move the interaction.

---

## 6. What the survey converges on

| dimension | what the six do | the decision this implies for Sightline |
|---|---|---|
| grid | picture ~60% of height; chrome in black dead space; one bottom band for everything interactive | keep the 3:4 picture and the dead-space rule; make every vertical figure a token on the 4 dp grid |
| shutter | the largest, only filled-white, only circular element; centred; flanked by exactly two small controls | one white disc, 16 dp of guaranteed clearance either side, nothing else in its band |
| rare controls | behind one caret / one swipe / one mode, never on the viewfinder | the `...` overflow stays; the top bar holds only state toggles |
| density | one place, one level at a time, current level unmistakable (Halide Quick Bar, Obscura rows, Apple drawer) | the lens stops and the flip become one scrimmed cluster; the control row holds one live action |
| colour | monochrome; exactly one accent, used for active state and identity, never for body text | accent stays reserved for the frame, "aligned", and "in progress" |
| type | small uppercase labels, numerals only, no sentences at rest; five-ish steps, strictly ordered | a five-step ordered scale; the caption is the only sentence, in dead space, at the largest of the small sizes |
| selection | carried by fill and shape (Pixel: circle = selected; Apple: yellow label) | the active lens stop is a filled white pill with black text — value, not hue |
| motion | fast in, slow out, ≤300 ms; appearance/disappearance more than movement; haptics per detent | three animated things only: the frame arriving, a selection changing, the shutter pressing |

## 7. The five principles this rewrite is built to

Each one is a single sentence, and each is checkable against the delivered screen or the delivered
test rather than against a mood.

1. **The shutter is the only large filled white mass on the screen, and every other control is a
   24 dp, 1.75 dp-stroked glyph at 70% white or less.** *(Checkable: `DesignTokenTest` asserts the
   chrome tints' contrast and the icon geometry; the screen has exactly one filled disc.)*
2. **Chrome never covers the picture, and the one cluster that must sit over it — the lens stops and
   the flip — sits in a single 72% scrim pill in the picture's bottom-left.** *(Checkable: the
   overlay draws only grid, level and frame; the lens row is one `ScrimBar` pill.)*
3. **One row, one job: the top bar changes state, the control row summons the frame, the shutter band
   captures — and no row mixes a primary action with a secondary one.** *(Checkable: the shutter
   band contains only thumbnail, shutter and cancel, with 16 dp of clearance either side.)*
4. **Type is a scale, not a set of sizes: five steps, strictly increasing, tabular numerals
   throughout, and the caption line is the only sentence on the screen.** *(Checkable:
   `DesignTokenTest.typeScaleIsStrictlyOrdered`.)*
5. **Motion is fast in and slow out, never longer than 300 ms, and only three things move: the frame
   arriving, a selection changing, the shutter pressing.** *(Checkable: every duration the screen
   uses is a `SightlineTokens` motion token, and the test asserts the ceiling.)*

## 8. What was deliberately not copied

- **A mode carousel.** Framed has no mode strip, and Sightline has one capture behaviour. Adding a
  carousel to look like Pixel would be the "mode strip that imitates nothing" the framed spec warns
  against.
- **A control wheel or radial menu.** Obscura's wheel is a beautiful answer to a problem Sightline
  does not have (eleven controls); its own successor abandoned it.
- **A custom typeface.** Nothing's Ndot and Leica's LG1056 are brand assets; Roboto with a strict
  scale, tabular figures and disciplined weights is the honest equivalent.
- **Any second accent.** Nothing's red and Leica's red dot are one accent each. Sightline's one
  accent is the yellow of the frame, and it stays that.
- **A permanently dimmed control that cannot act.** Lux's unresponsive format icon is the cautionary
  case; the two unavailable controls in Sightline's control row stay drawn (they are part of the
  measured layout) but at disabled weight and with a description that says why.

## Sources

- Senior Tech Club, *A Tour of the Camera App* — https://seniortechclub.com/nuggets/tour-camera-app/
- *Take Control of iPhone Photography* (sample chapter) — https://www.takecontrolbooks.com/samples/TCoiPhonePhotography-1.0-sample.pdf
- iTechGuides, *iPhone Camera Icons Explained* — https://www.itechguides.com/iphone-camera-icons-explained-a-complete-guide-to-ios-26/
- Wrackline Blog, *Little Known Facts About iPhone Cameras* (iOS 18 vs iOS 26 layouts) — https://www.wracklineblog.com/misc/iphone_pictures.html
- Camera Times, *iPhone 18 Pro Camera App Guide* — https://cameratimes.org/iphone-18-pro-camera-app-guide-every-important-control-explained/
- TechPP, *iPhone Camera App Symbols Explained* — https://techpp.com/2025/03/18/iphone-camera-app-symbols-explained/
- Lux, *Pro. Camera. Action. Introducing Halide Mark II* — https://www.lux.camera/pro-camera-action-introducing-halide-mark-ii/
- Lux, *How to Design for iPhone X (without an iPhone X)* — https://www.lux.camera/how-to-design-for-iphone-x-without-an-iphone-x/
- MacStories, *Halide Mark II Review* — https://www.macstories.net/reviews/halide-mark-ii-review-the-convenience-of-computational-photography-and-flexibility-of-raw-in-an-elegant-camera-app/
- MacStories, *Obscura 2 Review* — https://www.macstories.net/reviews/obscura-2-review-an-approachable-manual-camera-app-with-tasteful-filters/
- MacStories, *Obscura 3 Takes the App's Design in a New Direction* — https://www.macstories.net/reviews/obscura-3-takes-the-apps-design-in-a-new-direction/
- 9to5Mac, *Obscura 2 launches with a one-hand friendly UI* — https://9to5mac.com/2018/05/24/pro-camera-app-obscura-2-iphone-x/
- 9to5Google, *Pixel Camera 10.1 rolls out Material 3 Expressive redesign* — https://9to5google.com/2025/10/16/pixel-camera-10-1-material-3-expressive/
- 9to5Google, *Google Camera getting big UI redesign with Pixel 8 Pro* — https://9to5google.com/2023/08/19/google-camera-redesign-pixel-8/
- 9to5Google, *Google Camera 9.0 rolling out big Android 14 redesign* — https://9to5google.com/2023/09/11/google-camera-9-pixel/
- Android Photography School, *Pixel Camera UI Explained* — https://www.androidphotographyschool.com/blog/pixel-camera-app-explained
- Vectree, *NothingOS, explained part by part* — https://vectree.io/c/nothingos
- gizdev, *Nothing OS Camera mod* (Nothing OS 5.0 camera description) — https://www.gizdev.com/nothing-os-camera-mod/
- Android Authority, *Monochrome themes aren't boring* — https://www.androidauthority.com/nothing-phone-2-monochrome-theme-3382235/
- PetaPixel, *Leica LUX Review* — https://petapixel.com/2024/06/25/leica-lux-review-ambitious-app-not-yet-worthy-of-the-leica-name/
- XDA, *Leica Lux app for iPhone hands-on* — https://www.xda-developers.com/leica-lux-app-for-iphone-15-pro-max-can-it-recreate/
- Frame & Focal, *Leica Lux Review* — https://frameandfocal.com/camera-reviews/leica-lux-review-ambitious-app-not-yet-worthy-of-the-leica-name
- arun.is, *Leica's engraved fonts* — https://arun.is/blog/leica-font/
- mobileappdesign.io, *Camera app UI: how shipping apps design the capture screen* — https://www.mobileappdesign.io/blog/camera-app-ui
- BoardSnap, *The Design System of a Camera App* — https://boardsnap.ai/blog/the-design-system-of-a-camera-app/
- This repository: `docs/FRAMED_UX_SPEC.md` (measured from a screen recording) and `docs/UI_SPEC.md`.
