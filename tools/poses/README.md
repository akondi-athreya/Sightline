# Sightline pose-asset pipeline (P7.1)

Sightline overlays a translucent human silhouette on the camera viewfinder so the
user can copy a pose. This directory produces those silhouettes and the manifest
that describes them, on a budget of zero.

Two paths, one contract:

| Path | File | Status | Produces |
| --- | --- | --- | --- |
| Placeholders (now) | `generate_placeholders.py` | **Working, verified** | 244 distinct PNGs + validated `poses.json` |
| Production (Blender) | `render_poses.py` | **Written, UNVERIFIED** — Blender is not available in the environment it was authored in | same contract, rendered from a real rigged mesh |

`manifest.schema.json` is the contract both paths must satisfy. `poses.json` is
the generated manifest currently in this directory.

---

## The asset contract

The app scales a silhouette so its height matches the detected person's bounding
box, then pins the `feet` anchor to the bottom of that box. Everything below
exists to make that alignment land correctly.

* **PNG, transparent background, one flat colour.** The app tints and fades it at
  draw time, so the asset is a pure mask.
* **Tightly cropped.** The alpha bounding box touches all four edges. A loose
  crop would leave padding inside the box and float the overlay.
* **Manifest entry per PNG:**

  | field | meaning |
  | --- | --- |
  | `id` | stable string, also the filename stem, e.g. `solo_standing_hand_on_hip`-style `solo_hand_on_hip_front_01`. Never reused for a different pose. |
  | `category` | `solo`, `couple`, `group`, `travel`, `selfie`, `seated` |
  | `facing` | `front`, `left`, `right`, `back` — the direction the figure faces on the viewfinder |
  | `anchors` | `head`, `leftHand`, `rightHand`, `feet`, each `{x, y}` normalised 0..1 from the top-left of the cropped PNG |
  | `width` / `height` | px of the cropped PNG |
  | `file` | path relative to the manifest |
  | `licence` | SPDX id or short name — never empty |
  | `source` | provenance specific enough to check the licence claim |

Two anchors need their semantics stated explicitly, because "left" is ambiguous:

* `leftHand` / `rightHand` are **image space**: the leftmost and rightmost hand in
  the picture, not the figure's anatomical left and right. For a person facing the
  camera the anatomical left hand appears on the right of the image, so image
  space is the only reading that is never mirrored. For `couple` and `group`
  silhouettes they give the group's horizontal extent.
* `feet` is the midpoint of the ankles **on the foot line** — the lowest drawn
  point of the feet, which after a tight crop is the bottom row of pixels
  (`y = 1.0`). That is exactly what the app pins to the bottom of the box.

Optional fields: `figureCount` (1–3, so the app can pick the right detector),
`variant`, and `devOnly` (true for generated placeholders — see the licence rule).

---

## Path 1 — placeholders (works today)

Requires Python 3.12 and Pillow. Nothing else.

```bash
pip install pillow                       # if not already present
python3 tools/poses/generate_placeholders.py            # writes placeholders/ + poses.json
python3 tools/poses/generate_placeholders.py --verify   # re-checks what is on disk
python3 tools/poses/generate_placeholders.py --limit 12 --out /tmp/poses-preview
```

How it works, briefly: each pose is a 3D forward-kinematic skeleton (spine, two
arms, two legs, head) built from a table of joint angles, rotated about Z by the
facing angle, projected orthographically, and drawn as capsules and discs on a
transparent canvas at 4x, then box-filtered down for antialiasing. The anchors
are measured from the same joint coordinates that were rasterised, pushed through
the same scale and crop as the pixels.

That design is deliberate: a 3D skeleton rotated then projected is what makes a
front view and a side view of the same joint angles genuinely different shapes,
instead of four hand-tuned 2D drawing routines.

Determinism: every pose seeds its own RNG from its id and the master `SEED`, so a
re-run reproduces all 244 PNGs and `poses.json` byte for byte (verified: the
md5 of all 245 files is unchanged across two runs). If two poses ever rasterise
to the same alpha channel the generator salts the seed and redraws, so
distinctness is guaranteed rather than hoped for.

### The 200-asset plan

244 assets, from 9 solo pose families, 3 multi-figure families and 2 prop
families, each in 4 facings:

| category | family | variants | × facings | assets |
| --- | --- | --- | --- | --- |
| solo | standing | 5 | 4 | 20 |
| solo | arms_up | 4 | 4 | 16 |
| solo | arms_crossed | 4 | 4 | 16 |
| solo | hand_on_hip | 4 | 4 | 16 |
| solo | walking | 4 | 4 | 16 |
| solo | reaching | 3 | 4 | 12 |
| solo | stretch | 3 | 4 | 12 |
| solo | leaning | 3 | 4 | 12 |
| solo | jumping | 3 | 4 | 12 |
| seated | sitting | 5 | 4 | 20 |
| couple | two figures, leaning together | 6 | 4 | 24 |
| group | three figures | 4 | 4 | 16 |
| travel | figure + suitcase or backpack and strap | 7 | 4 | 28 |
| selfie | figure + raised arm and phone | 6 | 4 | 24 |
| **total** | | | | **244** |

Body proportions, limb thickness and torso width are jittered per pose as well,
so the set is not one body in 244 poses. Every category clears the "at least 8"
floor (smallest is `group` at 16).

---

## Path 2 — production renders (Blender, unverified)

`render_poses.py` is a Blender Python script. It has **never been executed**:
Blender cannot be installed in the environment it was written in. The Blender API
calls are written against the documented 4.2 LTS API and each one carries the
assumption it makes. Expect to fix something on the first real run. The
`--dry-run` path *is* exercised — it imports no `bpy`, validates every argument
and the pose list, and exits non-zero on any problem, so CI can keep the file
honest:

```bash
python3 tools/poses/render_poses.py --dry-run \
    --rig base_mesh.blend --poses poses_src.json \
    --licence CC0-1.0 --source "Blender Studio Human Base Meshes v1.4.1 (CC0) + Rigify"
```

### Exact version

**Blender 4.2 LTS or newer.** 4.2 renamed the EEVEE engine to
`BLENDER_EEVEE_NEXT`, which is why the script sets the engine by name with a
fallback chain instead of assuming a constant.

### Which base mesh, and where to get it

**"Human Base Meshes" v1.4.1 by Blender Studio and community contributors — CC0,
~49 MB**, from <https://www.blender.org/download/demo-files/> (the bundle is
published under CC0; it is also mirrored at
`download.blender.org/demo/asset-bundles/human-base-meshes/`). It contains
photorealistic and stylised male and female full-body meshes plus body parts, all
clean quad topology and closed volumes — a good sculpt/rig base, and CC0 means no
attribution and no commercial restriction. The bundle requires Blender 4.2 LTS or
newer.

### Steps a human takes

1. Open the bundle `.blend`, drag one full-body mesh into an empty scene, save as
   `base_mesh.blend`.
2. Rig it: with the body selected, `Add > Armature > Human (Rigify)`, then parent
   the mesh to the armature with automatic weights. Save. (Alternatively upload
   the body to Mixamo's auto-rigger and download the rigged FBX — read the
   licence note first.)
3. Confirm the rig's rest pose is a T- or A-pose, the rig sits at the world
   origin, and the feet are on `Z = 0`. The camera and the crop both assume it.
4. Poses. On Mixamo (free with an Adobe ID) download one animation per pose as
   FBX for your rigged character, then `File > Import > FBX` into the `.blend`,
   one action per pose, and rename each action to the pose id
   (`solo_walking_left_01` …). Without Mixamo, pose the rig by hand in Pose Mode
   and insert a keyframe, again one action per pose.
5. Write `poses_src.json`, a flat list of
   `{"id", "category", "facing", "action": "<action name>", "figureCount"}`, or
   `{"id", "category", "facing", "bones": {"<bone>": [rx, ry, rz]}}` for explicit
   rotations. `--dry-run` validates it before you spend a render session on it.
6. Render:
   ```bash
   blender --background --python tools/poses/render_poses.py -- \
       --rig base_mesh.blend --rig-object Armature --poses poses_src.json \
       --out tools/poses --licence "Adobe-Mixamo-terms" \
       --source "Blender Studio Human Base Meshes v1.4.1 (CC0), Rigify human rig, Mixamo action"
   ```
   Add `--force` to re-render poses whose PNG already exists.
7. Eyeball a sample of PNGs and a few manifest entries, then copy the folder into
   the app's assets.

### Camera, render settings, anchors

* **Camera:** orthographic (`type = ORTHO`), `ortho_scale = 2.2` m (the height of
  the visible frame), at `(0, -6, 1.0)`, `rotation_euler = (90°, 0, 0)` so it
  looks along `+Y`. It never moves.
* **Facing:** the rig is rotated about Z by `front 0°`, `left -90°`,
  `right +90°`, `back 180°`. One camera, four facings, and the anchors stay
  comparable across them.
* **Render:** `film_transparent = True`, `resolution 512x640` then a tight crop to
  the alpha bounding box, PNG / RGBA / 8-bit, `BLENDER_EEVEE_NEXT` at 16 samples.
  Every mesh gets one emission-shader material so the RGB is constant and the
  asset is a flat mask regardless of lighting.
* **Anchors from bones, not pixels:** bone positions are projected into camera
  space with `bpy_extras.object_utils.world_to_camera_view`, then pushed through
  the same crop offset as the pixels and normalised. Bones are used because the
  outermost *pixel* of a pose with a hand behind the back is the elbow, while the
  app needs the hand. Bone names are resolved through a candidate table
  (`head` / `DEF-head` / `Head` / `mixamorig:Head`, and so on); if none match,
  the script fails loudly rather than emitting wrong anchors.

### What is unverified

Everything that requires `bpy`: scene setup, the engine fallback, action
application, the render call, the numpy crop-and-resave of the PNG, and the bone
projection. The manifest *shape* it writes is the same one the placeholder
generator writes and which `--verify` already validates, so the risk is confined
to the Blender calls, not to the contract.

---

## Licensing and provenance rule

1. **Every asset records `licence` and `source` in the manifest.** No exceptions,
   no empty strings — `manifest.schema.json` enforces `minLength: 1` on both and
   `render_poses.py --dry-run` refuses to start without `--licence` and
   `--source`.
2. **No asset may be taken from the original iOS app we are cloning.** Not its
   PNGs, not its SVGs, not its silhouettes traced, re-exported, resampled or
   "recreated by eye" from its screens. Those assets are someone else's work and
   shipping them is a copyright problem with no technical fix. Everything here is
   either procedurally generated by us or rendered from a CC0 mesh.
3. **Placeholders are for development only and must not ship.** They exist so the
   overlay, the manifest loader and the alignment maths can be built and tested
   now. They are marked `"devOnly": true`, and the app's release build must filter
   on that flag — a release APK containing `devOnly` assets is a bug. The
   production path writes `"devOnly": false`.
4. **Third-party licences are recorded per asset, not assumed.**
   * Blender Studio Human Base Meshes: **CC0** — no attribution, commercial use
     allowed.
   * Mixamo characters and animations: free for commercial use with an Adobe ID,
     **but the raw character and animation files may not be redistributed**, and
     Adobe's additional terms forbid using the content to train machine-learning
     models. Rendering them to 2D silhouette PNGs and shipping the PNGs is the
     permitted use; committing the `.fbx` or a `.blend` containing it is not. Keep
     the `.blend` and the FBX out of the repository — only `placeholders/*.png`
     and `poses.json` are committed.
   * Rigify and Blender itself: GPL for the software, which does not reach the
     rendered output.
   Because these terms are the vendor's and can change, the per-asset `licence`
   and `source` strings are the record of what applied when the asset was made.

---

## Verification

`generate_placeholders.py --verify` is the gate; it runs automatically after
every generation and checks, from what is on disk:

* `poses.json` validates against `manifest.schema.json` (a small JSON-Schema
  subset validator lives in the script, because jsonschema is not a declared
  dependency and a build-time check should not add one);
* every PNG opens, is `RGBA`, has a non-empty alpha channel, and its alpha
  bounding box is exactly the full image — i.e. the crop is tight;
* width/height in the manifest match the files;
* the SHA-256 of every alpha channel is unique — the poses are genuinely
  distinct shapes, not one shape recoloured;
* every category has at least 8 poses;
* no file exceeds 40 KB and the directory stays under 3 MB.

Last run: **244 poses, 244 unique alpha hashes, 1,310,589 bytes total, largest
file 12,434 bytes (`group_group_front_04.png`), all six categories at 16+.**

## Known limitations

* Placeholders are capsules and discs, not anatomy: no hands, no clothing, no
  hair. They are good enough to align an overlay against and not good enough to
  ship.
* A front-facing seated figure is heavily foreshortened — the thighs point at the
  camera — so `seated_*_front_*` reads as a compact blob. That is what a front
  view of a seated person actually looks like, but the side views are the more
  useful reference for that category.
* `couple` and `group` silhouettes are scaled as one unit to a single detected
  person's box, which is approximate by construction. The app should use
  `figureCount` to pick its alignment strategy before trusting those anchors.
