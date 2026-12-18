# Sightline golden-image regression harness (`tools/goldenh/`)

Sightline's render pipeline is a chain of GL shader passes — exposure, contrast,
curves, 3D LUT, grain, halation, vignette, fade, HSL band shifts. None of them
has ever executed. When they finally do, the only way to know that a shader edit
did not silently break a film look is to render the same input through the old
and the new pipeline and compare the result against a committed reference image.

This directory is that harness. It has two halves:

| file | where it runs | what it does |
| --- | --- | --- |
| `capture_reference.py` | a machine with `adb` and a device attached | renders a case on the device, pulls the PNG, writes a provenance sidecar |
| `compare.py` | anywhere, plain images, no device | decides pass or fail by comparing two PNGs in CIELAB |

```
tools/goldenh/
  README.md              this file
  capture_reference.py   device driver (thin: adb push, broadcast, adb pull)
  compare.py             perceptual comparator (the part that matters)
  manifest.json          the 12 reference cases
  requirements.txt       pillow, numpy
  inputs/                the fixed test chart        (you provide; see below)
  references/            committed golden PNGs       (produced by capture)
  sidecars/              provenance JSON per golden  (produced by capture)
  diffs/                 difference maps             (produced by compare --diff)
```

`inputs/`, `references/`, `sidecars/` and `diffs/` are created by the tools, not
committed as code. Only the four scripts/manifests are source.

Requirements: Python 3.12, `pillow`, `numpy`. Nothing else — the colour
conversion is implemented in `compare.py` on purpose, so there is no
colour-science dependency to version-pin or distrust.

```
python3 -m pip install -r tools/goldenh/requirements.txt
```

---

## 1. Comparing (this works today, on plain images)

```bash
python3 tools/goldenh/compare.py --reference ref.png --actual out.png
```

```
Sightline golden-image comparison
  reference      : base.png (512x512, RGB)
  actual         : patch_bright.png (512x512, RGB)
  metric         : CIEDE2000
  pixels         : 262144

  tolerance      : dE <= 2.0000
  within tol     : 98.6816%   (need >= 99.5000%)   FAILED
  p99.5          : 4.7638
  max            : 4.8781   (need <= 5.0000)   ok
  worst pixel    : x=225, y=180   dE=4.8781
  mean / median  : 0.0599 / 0.0000

  FAIL: only 98.6816% of pixels are within dE 2.0000; 99.5000% required (3456 pixels over tolerance)

RESULT: FAIL
```

Options:

| flag | default | meaning |
| --- | --- | --- |
| `--reference`, `-r` | required | the committed golden image |
| `--actual`, `-a` | required | the freshly rendered image |
| `--metric` | `ciede2000` | `ciede2000` or `cie76` |
| `--tolerance` | `2.0` | delta E at or below which a pixel counts as unchanged |
| `--min-fraction` | `0.995` | fraction of pixels that must be within tolerance |
| `--max-delta` | `5.0` | largest single-pixel delta E allowed anywhere |
| `--alpha-tolerance` | `2` | largest alpha difference allowed, in 0-255 |
| `--diff PNG` | off | write a visual difference map |
| `--diff-scale` | `max(2*tolerance, 10)` | delta E that maps to full red in the map |
| `--json-out PATH` | off | deterministic machine-readable report |
| `--quiet` | off | print only `PASS` or `FAIL` |

Exit codes, so CI can branch on them:

* `0` — PASS
* `1` — FAIL: both images loaded and the criteria were not met. This is a real regression.
* `2` — ERROR: the comparison could not be made (missing file, unreadable PNG,
  size mismatch). Never silently treated as a pass.

### What is reported

* **fraction within tolerance** — how much of the frame is unchanged. Catches
  broad, subtle drift: the whole look sliding by half a delta E.
* **99.5th percentile** — the level of disagreement at the edge of the
  distribution. If this sits near the maximum, the damage is widespread; if the
  maximum is far above it, the damage is localised.
* **maximum** — the single worst pixel. Catches small but catastrophic defects.
* **location of the worst pixel** — `x`, `y` in image coordinates, origin
  top-left, so you can go and look at it.

### Why both a fraction test and a max test

They catch different failures, and neither alone is sufficient:

* A fraction-only rule **passes an 8x8 hole in a 4K frame**. Verified: an 8x8
  black square punched into a bright patch is 0.024% of a 512x512 frame, so
  99.9756% of pixels are still within tolerance and the fraction test passes —
  while that patch has gone from about `dE 5` to `dE 60.85`. The max rule
  catches it.
* A max-only rule **passes a global half-delta-E shift** across every pixel,
  which is invisible per pixel and obvious in a side-by-side.
* The percentile sits between them and is what you read when diagnosing.

### Size mismatch is a hard error

If the two images differ in dimensions, `compare.py` exits `2` and says so. It
does not crop, pad or rescale. A comparison that silently crops can pass while
the render is at the wrong resolution — the most common way a golden harness
lies to its operators.

```
ERROR: image size mismatch: reference is 512x512 but actual is 500x512.
Refusing to crop or rescale - a size difference means the render is not the
image under test. Re-capture the reference at the pipeline's real output size.
```

---

## 2. Why perceptual (CIELAB) and not RGB

A per-channel RGB delta treats every code value as equally important. It is not.

sRGB is an *encoding*: a transfer curve chosen for display, not a description of
light. A delta of 2/255 in the deep shadows (code 1 vs code 3) is invisible; the
same 2/255 on a highlight, or on a saturated red, is plainly visible. Comparing
raw RGB therefore over-reports shadow noise and under-reports visible banding at
the same time — it is wrong in both directions, which is why a single RGB
threshold can never be right for a whole image.

`compare.py` converts each pixel

```
sRGB (8 bit) -> [0,1] -> linear light -> CIEXYZ (D65) -> CIELAB
```

and compares in Lab, where one unit is roughly one just-noticeable difference.
Undoing the transfer function first is not optional: differencing gamma-encoded
values averages a display curve, which has no physical meaning.

**CIEDE2000 is the default.** CIE76 (plain Euclidean distance in Lab) is cheap
but distorts badly in the blues and over-weights chroma. CIEDE2000 adds
lightness, chroma and hue weighting plus a rotation term for blues, which is
what makes a *fixed* threshold defensible across shadows, midtones, highlights
and every hue family. `--metric cie76` is available for cross-checking: on the
same deliberately-altered pair CIE76 reports `max 8.0484` where CIEDE2000
reports `4.8781`, and the difference is entirely the chroma over-weighting.

Both formulas and the whole sRGB -> Lab chain are implemented in `compare.py`
and were validated against published CIE data: all 34 CIEDE2000 test pairs from
Sharma, Wu & Dalal (2005) match to within `1e-4` (worst error `4.95e-05`), and
sRGB -> Lab matches the standard values for white, black, mid grey and the three
primaries to 4 decimal places.

---

## 3. Thresholds, and why these numbers

Defaults: **99.5% of pixels at or below dE 2.0, and max dE 5.0 anywhere.**

* **dE 2.0** is the usual "just visible side by side, not visible across a cut"
  line for a trained observer. Below it, a colourist will not call the frame
  wrong. Above it, they will.
* **99.5%** leaves room for the places where 8-bit quantisation and GPU float
  rounding genuinely move a pixel: a single code value in the shadow toe, one
  edge pixel of a blurred pass, the corner of a vignette. It is a half of one
  percent — 1310 pixels in a 512x512 frame — which is enough to absorb rounding
  and far too little to absorb a real change.
* **max 5.0** is the hard ceiling. Two and a half times the per-pixel tolerance
  is roughly "one code value off in a highlight" worth of slack; anything
  beyond it is a defect, not rounding, wherever it is on the frame.

These are per-*look* defaults, not universal truths. `manifest.json` carries a
`default_criteria` block plus per-case overrides, and only two cases override it:

| case | tolerance | min fraction | max | why |
| --- | --- | --- | --- | --- |
| `identity` | 1.0 | 99.9% | 2.0 | a pass-through render must be near bit-identical; this is the canary |
| `grain_medium` | 2.5 | 99.0% | 6.0 | stochastic pass, highest-frequency content, most device-sensitive |
| `look_portra_combined` | 2.0 | 99.5% | 5.5 | six stages accumulate rounding, and grain is in the chain |

**Never loosen a threshold to make a case pass.** That is the harness lying.
If a case is genuinely too tight, the fix is a per-case override with a written
reason in `manifest.json`, reviewed like any other code change.

---

## 4. Capturing a reference (on a device)

`capture_reference.py` does not render anything. It cannot: the pipeline lives
behind the app's GL context. It is a thin, documented driver — it hashes the
inputs, pushes them, asks the app to render one case, pulls the result and
writes the sidecar.

```bash
# see the cases
python3 tools/goldenh/capture_reference.py --list
python3 tools/goldenh/capture_reference.py --list --json

# render one case on the attached reference device
python3 tools/goldenh/capture_reference.py \
    --input   tools/goldenh/inputs/sightline_chart_512.png \
    --recipe  /tmp/recipe.json \
    --output  tools/goldenh/references/identity.png \
    --case-id identity \
    --serial  R58M12345

# inspect the plan without touching hardware
python3 tools/goldenh/capture_reference.py --input ... --recipe ... \
    --output ... --dry-run
```

The `--dry-run` output is the whole contract in one screen:

```
  adb shell mkdir -p /data/local/tmp/sightline/golden
  adb push chart.png /data/local/tmp/sightline/golden/input.png
  adb push recipe.json /data/local/tmp/sightline/golden/recipe.json
  adb shell am broadcast -a com.sightline.goldenh.CAPTURE -n com.sightline/.goldenh.GoldenCaptureReceiver --es input ... --es recipe ... --es output ... --es sidecar ... --es case_id identity --ei width 512 --ei height 512 --ez wait true
  adb pull /data/local/tmp/sightline/golden/capture.png  references/identity.png
  adb pull /data/local/tmp/sightline/golden/capture.json references/identity.sidecar.json
```

`--runner instrument` swaps the broadcast for
`am instrument -w -e class com.sightline.goldenh.GoldenCaptureTest ...` when the
render needs a real Activity/GL surface lifecycle rather than a receiver.

### The sidecar, and why it exists

A golden image without provenance is a trap. Six months from now a test fails
and nobody can answer: was this reference rendered with the current recipe, or
with the recipe from before the LUT was re-baked? Was it captured on the Adreno
reference device, or on a Mali phone with different half-float rounding? Every
reference therefore ships with a JSON sidecar:

```json
{
  "schema": "sightline.goldenh.sidecar/v1",
  "case_id": "identity",
  "captured_utc": "2026-12-18T17:01:29Z",
  "image":   { "file": "identity.png", "sha256": "...", "width": 512, "height": 512 },
  "input":   { "file": "sightline_chart_512.png", "sha256": "308f8ca4..." },
  "recipe":  { "canonical_sha256": "63c7047a...", "file_sha256": "b070d1c6..." },
  "device":  { "model": "Pixel 8", "gl_renderer": "Qualcomm, Adreno (TM) 740, ...", "sdk": "35" },
  "capture": { "runner": "broadcast", "remote_output": "...", "device_sidecar_used": true }
}
```

* **recipe hash** — SHA-256 over the *canonical* JSON of the recipe (sorted
  keys, no insignificant whitespace), so reformatting the file does not change
  the hash but changing one value does. Verified both ways.
* **input hash** — SHA-256 of the exact bytes pushed, not of decoded pixels, so
  a chart edited and re-saved is detected.
* **device model and GL renderer** — GPU float behaviour is not portable. The
  renderer string identifies the actual implementation the reference is pinned
  to. Device-reported values from the app's own GL context win over values
  probed with `adb shell dumpsys SurfaceFlinger`; the probe is the fallback.
* **timestamp** — for the change log.

`compare.py` never reads the sidecar. It compares pixels. The sidecar is the
audit trail that makes a pass or fail mean something.

### Device contract (what the app must expose)

This is a contract, not code — the Kotlin belongs to the app module, not to
`tools/goldenh/`.

**Broadcast form**

* Action: `com.sightline.goldenh.CAPTURE`
* Component: `com.sightline/.goldenh.GoldenCaptureReceiver`
* Extras: `input`, `recipe`, `output`, `sidecar` (absolute paths on device),
  `case_id` (string), `width`, `height` (int), `wait` (boolean).

**Instrumentation form**

* `com.sightline.test/androidx.test.runner.AndroidJUnitRunner`, class
  `com.sightline.goldenh.GoldenCaptureTest`, same keys passed with `-e`.

**The entry point must:**

1. read the recipe JSON (schema in `manifest.json` under `recipe`),
2. decode `input` and upload it as an sRGB8/RGBA8 texture,
3. render the full pass chain into an offscreen framebuffer at exactly
   `width` x `height`, with the same internal formats the live pipeline uses,
4. read back and write `output` as a PNG — no premultiplied alpha, no display
   colour management, no screenshot of a SurfaceView,
5. write `sidecar` as JSON containing at least
   `{"gl_renderer": "<GL_RENDERER string>", "model": "<Build.MODEL>",
     "sdk": "<Build.VERSION.SDK_INT>", "pipeline_version": "...", "frame_ms": <float>}`,
6. when `wait` is true, **not return before the PNG is written** — use
   `goAsync()` with a latch in the receiver, or the instrumentation variant,
7. on failure write `{"error": "..."}` to `sidecar` and **not** write `output`,
   so the driver's `adb pull` fails and the script exits `1` rather than
   producing a reference from a broken run.

The reference device is whichever device `--serial` names; capture every case on
the same one, and record its model in the sidecar so a reference from another
GPU is identifiable.

---

## 5. Running the suite

`compare.py` deliberately knows nothing about `manifest.json` — it takes two
paths and a threshold. To run a case with the criteria the manifest declares,
read them out rather than hand-transcribing them:

```bash
python3 - <<'PY'
import json, subprocess, sys
m = json.load(open("tools/goldenh/manifest.json"))
rc = 0
for case in m["cases"]:
    crit = {**m["default_criteria"], **case.get("criteria", {})}
    r = subprocess.run([
        sys.executable, "tools/goldenh/compare.py",
        "--reference", f"tools/goldenh/{case['reference']}",
        "--actual",    f"tools/goldenh/diffs/{case['id']}.actual.png",
        "--metric",        crit["metric"],
        "--tolerance",     str(crit["tolerance_delta_e"]),
        "--min-fraction",  str(crit["min_fraction_within"]),
        "--max-delta",     str(crit["max_delta_e"]),
        "--diff",          f"tools/goldenh/diffs/{case['id']}.diff.png",
        "--json-out",      f"tools/goldenh/diffs/{case['id']}.json",
    ])
    print(f"{case['id']:<24} {'PASS' if r.returncode == 0 else 'FAIL'}")
    rc |= r.returncode
sys.exit(rc)
PY
```

### The difference map

`--diff out.png` writes a PNG built on a dimmed greyscale of the reference, with
every pixel above tolerance painted on a yellow -> orange -> red ramp
(`--diff-scale` sets the delta E that reaches full red, default
`max(2 * tolerance, 10)`). Anything coloured is a failure; grey is unchanged. A
percentage tells you *that* something broke, the map tells you *which pass*.

---

## 6. The regeneration rule

**A committed reference image may be regenerated only when the change is
intentional, and the reason must be recorded.**

A golden image is an assertion about the past. Overwriting it to make a test go
green deletes the assertion, and with it the entire value of the harness.

When a reference does need to change:

1. Confirm the change is intentional — a new film look, a deliberate grade, a
   re-baked LUT, a fixed bug. A diff caused by a refactor is a regression until
   proven otherwise.
2. Look at the difference map first. A change you cannot point at on the map is
   a change you do not understand.
3. Re-capture **every** case in one run, on the reference device, not just the
   failing one. Half-updated reference sets compare two different pipelines
   against each other.
4. Append an entry to that case's `history` in `manifest.json`:

   ```json
   "history": [
     { "utc": "2026-12-18T17:00:00Z", "by": "p2.7",
       "reason": "Re-baked kodak_2383 LUT to fix a green cast in the toe; verified against the print scans." }
   ]
   ```

5. Never copy `actual` over `reference` as a shortcut, and never edit
   `criteria` to make a case pass. Both are the same failure: the harness starts
   agreeing with whatever the code does.

---

## 7. Self-check

The comparator was verified against plain images, no device involved. To repeat
it, build a 512x512 chart and three variants:

```bash
python3 - <<'PY'
from PIL import Image, ImageDraw
import numpy as np
W = H = 512
arr = np.zeros((H, W, 3), np.uint8)
arr[0:H//2, 0:W//2] = np.repeat(np.linspace(0,255,W//2)[None,:,None], H//2, 0).repeat(3, 2)
arr[0:H//2, W//2:W] = np.repeat(np.linspace(0,255,H//2)[:,None,None], W-W//2, 1).repeat(3, 2)
gy, gx = np.mgrid[0:H//2, 0:W//2]
arr[H//2:H, 0:W//2, 0] = (gx/(W//2-1)*255).astype(np.uint8)
arr[H//2:H, 0:W//2, 1] = (gy/(H//2-1)*255).astype(np.uint8)
arr[H//2:H, 0:W//2, 2] = 128
img = Image.fromarray(arr, "RGB"); d = ImageDraw.Draw(img)
for i, c in enumerate([(214,160,130),(220,40,35),(235,140,40),(90,150,210),
                       (40,160,80),(200,40,160),(4,4,6),(250,250,250)]):
    x, y = 262 + (i%4)*60, 262 + (i//4)*60
    d.rectangle([x, y, x+55, y+55], fill=c)
img.save("base.png"); img.save("identical.png")
b = np.asarray(img).copy()
p = b.copy(); p[180:244, 200:264] = np.clip(np.rint(p[180:244,200:264]*1.10),0,255)
Image.fromarray(p, "RGB").save("patch_bright.png")
Image.fromarray(np.clip(np.asarray(img).astype(np.int16)+1,0,255).astype(np.uint8), "RGB").save("plus1.png")
PY

python3 compare.py -r base.png -a identical.png       # expect PASS, exit 0
python3 compare.py -r base.png -a patch_bright.png    # expect FAIL, exit 1
python3 compare.py -r base.png -a plus1.png           # expect PASS, exit 0
```

Expected and observed (Python 3.12, Pillow 13.0.0, numpy 2.5.5):

| run | within tol | p99.5 | max | verdict |
| --- | --- | --- | --- | --- |
| identical pair | 100.0000% | 0.0000 | 0.0000 | PASS, exit 0 |
| 64x64 patch brightened 10% | 98.6816% | 4.7638 | 4.8781 | FAIL, exit 1 — 3456 pixels over tolerance |
| global +1/255 | 100.0000% | 0.3974 | 0.3976 | PASS, exit 0 |

The third result is the interesting one and it is the right answer. A uniform
+1/255 shift is a one-code-value change everywhere, and because sRGB is
perceptually spaced, one code value is worth a *different* amount of light in
each region: about `dE 0.27` in the shadow toe, `dE 0.40` in the midtones, about
`dE 0.25` at the top end. All of it is well under one just-noticeable
difference, so no observer can see it and the frame has not regressed. A naive
"max channel delta <= 1/255" RGB rule would fail this pair, and a team would
then either widen the threshold (losing real sensitivity) or start ignoring the
harness. Measuring perception instead makes the answer fall out correctly: the
shift is invisible, so it passes.

Also verified:

* **max-delta rule catches a tiny defect** — an 8x8 black hole is 99.9756%
  within tolerance (the fraction test passes) but `max dE 60.8520` at
  `(262, 262)`, so the run fails. This is why the second criterion exists.
* **size mismatch** — a 500x512 actual against a 512x512 reference exits `2`
  with the message quoted in section 1, and writes no diff map.
* **determinism** — two consecutive runs produce byte-identical stdout and
  byte-identical `--json-out` files.
* **canonical recipe hash** — reordering keys and reindenting the recipe JSON
  leaves `canonical_sha256` unchanged; changing one parameter value changes it.

---

## 8. Known limits

* **A pass is not proof of correctness, only of no *change*.** The harness pins
  behaviour; it does not know what the right look is. A reference captured from
  a broken render locks the bug in.
* **Thresholds are per-look engineering judgement, not physics.** dE 2.0 is a
  defensible industry line for "not visibly different"; it is not a law. The
  per-case overrides in `manifest.json` exist because grain and a six-stage
  combined look cannot be held to the same numbers as a pass-through.
* **Grain is the weakest case.** Even with a fixed seed, noise generation can
  differ between GPU vendors' PRNG-free float paths. If `grain_medium` proves
  flaky across devices, the right fix is per-device references keyed by the
  sidecar's renderer string — not a wider threshold.
* **Colour management is assumed off** end to end. If the app ever applies a
  display colour space transform on read-back, every reference must be
  re-captured.
* **The device driver is unexercised here.** `capture_reference.py` has been
  run only in `--dry-run` and `--list` modes: no Android device or app-side
  receiver existed to talk to. The adb command sequence, the sidecar contents
  and the hashing are verified; the app-side contract in section 4 is a written
  specification that has not yet been implemented against.
* **No batch runner is shipped.** `compare.py` takes two files; the loop in
  section 5 is documentation, not a tool. If the suite grows past a dozen cases
  that loop should become a `run_suite.py`.
