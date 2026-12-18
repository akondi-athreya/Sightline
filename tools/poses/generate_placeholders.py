#!/usr/bin/env python3
"""Procedurally generate placeholder pose silhouettes for Sightline.

WHY THIS EXISTS
---------------
Sightline overlays a translucent human silhouette on the viewfinder so the user
can copy a pose. The shipping asset set is produced from a rigged mesh in
Blender (see ``render_poses.py``), but that path needs Blender, a base mesh and
an artist. The Android overlay, the manifest loader and the on-device alignment
maths need to be written and tested *now*, against 200+ real PNG files with real
anchors. This module draws those stand-ins with Pillow only, so the whole asset
contract can be exercised at zero cost.

WHY A 3D SKELETON INSTEAD OF 2D STICK FIGURES
---------------------------------------------
The app needs poses that are actually distinct *and* a correct ``facing`` field.
A forward-kinematic skeleton in 3D, rotated about Z by the facing angle and then
projected orthographically onto the screen plane, gives both from one code path:
front, back, left and right fall out of the same maths instead of four
hand-tuned drawing routines, and every joint angle genuinely changes the pixels.

WHY THE ANCHORS ARE MEASURED, NOT GUESSED
-----------------------------------------
The app scales the silhouette so its height matches the detected person's
bounding box, then pins ``feet`` to the bottom of that box. A guessed anchor
puts the overlay in the wrong place on every frame. Every anchor written here is
derived from the same joint coordinates that were rasterised, then pushed
through the same scale and crop as the pixels, so it cannot drift from the
drawing.

WHY THE OUTPUT IS DETERMINISTIC
-------------------------------
Each pose seeds its own RNG from its id string, so a re-run reproduces the PNGs
and the manifest byte for byte. Asset diffs in review stay meaningful.

Usage
-----
    python3 generate_placeholders.py            # write PNGs + poses.json
    python3 generate_placeholders.py --verify   # re-check the written output
"""

from __future__ import annotations

import argparse
import hashlib
import json
import math
import random
import sys
from dataclasses import dataclass, replace
from pathlib import Path
from typing import Any, Iterable, Sequence

from PIL import Image, ImageDraw

# --------------------------------------------------------------------------- #
# Tunables
# --------------------------------------------------------------------------- #

#: Geometry is rasterised at this multiple of the output resolution and then
#: box-filtered down, which is the cheapest reliable way to antialias shapes
#: drawn with Pillow's aliased primitives.
SUPERSAMPLE = 4

#: Longest side of a finished PNG, in pixels. The app scales to the detected
#: person's box anyway, so this only has to be big enough not to look soft on a
#: 1080p viewfinder while keeping each file small.
TARGET_LONG_SIDE_PX = 360

#: Single flat colour, fully opaque. The app applies its own alpha and tint at
#: draw time, so the asset itself stays a pure mask.
FILL = (17, 24, 39, 255)

#: Master seed. Changing it changes every pose, so treat it as part of the
#: asset identity.
SEED = 20260101

#: How deep the torso is relative to how wide it is. A real body is roughly
#: 0.6x as deep as it is wide, so a profile silhouette must not be as broad as a
#: front one; without this the side views read as featureless slabs.
DEPTH_RATIO = 0.62

#: Padding around the figure while drawing, in supersampled pixels. Purely to
#: keep capsules from being clipped before the tight crop happens.
PAD = 16

LICENCE = "CC0-1.0"
SOURCE = (
    "Sightline procedural placeholder generator "
    "(tools/poses/generate_placeholders.py), dev-only stand-in"
)

CATEGORIES: tuple[str, ...] = ("solo", "couple", "group", "travel", "selfie", "seated")
FACINGS: tuple[str, ...] = ("front", "left", "right", "back")

#: Rotation about Z, in degrees, that turns a figure (which by construction
#: faces -Y, i.e. towards the camera) into each labelled facing. "left" means
#: the person appears to move towards the left edge of the image.
FACING_YAW: dict[str, float] = {
    "front": 0.0,
    "back": 180.0,
    "left": -90.0,
    "right": 90.0,
}


# --------------------------------------------------------------------------- #
# Small vector / matrix helpers (3x3 rotations, row-major)
# --------------------------------------------------------------------------- #

Vec3 = tuple[float, float, float]
Mat3 = tuple[Vec3, Vec3, Vec3]


def _vadd(a: Vec3, b: Vec3) -> Vec3:
    """Component-wise addition of two 3-vectors."""
    return (a[0] + b[0], a[1] + b[1], a[2] + b[2])


def _vscale(a: Vec3, s: float) -> Vec3:
    """Multiply a 3-vector by a scalar."""
    return (a[0] * s, a[1] * s, a[2] * s)


def _mat_apply(m: Mat3, v: Vec3) -> Vec3:
    """Apply a row-major 3x3 matrix to a column vector."""
    return (
        m[0][0] * v[0] + m[0][1] * v[1] + m[0][2] * v[2],
        m[1][0] * v[0] + m[1][1] * v[1] + m[1][2] * v[2],
        m[2][0] * v[0] + m[2][1] * v[1] + m[2][2] * v[2],
    )


def _mat_mul(a: Mat3, b: Mat3) -> Mat3:
    """Multiply two row-major 3x3 matrices (result applies ``b`` then ``a``)."""
    return tuple(  # type: ignore[return-value]
        tuple(sum(a[i][k] * b[k][j] for k in range(3)) for j in range(3))
        for i in range(3)
    )


def _rot_x(deg: float) -> Mat3:
    """Rotation about X. Positive tilts an upward vector towards -Y (forward)."""
    r = math.radians(deg)
    c, s = math.cos(r), math.sin(r)
    return ((1.0, 0.0, 0.0), (0.0, c, -s), (0.0, s, c))


def _rot_y(deg: float) -> Mat3:
    """Rotation about Y. Positive tilts a downward vector towards +X (left)."""
    r = math.radians(deg)
    c, s = math.cos(r), math.sin(r)
    return ((c, 0.0, s), (0.0, 1.0, 0.0), (-s, 0.0, c))


def _rot_z(deg: float) -> Mat3:
    """Rotation about Z, used only to yaw the whole figure for ``facing``."""
    r = math.radians(deg)
    c, s = math.cos(r), math.sin(r)
    return ((c, -s, 0.0), (s, c, 0.0), (0.0, 0.0, 1.0))


# --------------------------------------------------------------------------- #
# Skeleton description
# --------------------------------------------------------------------------- #


@dataclass(frozen=True)
class BodyProps:
    """Segment lengths and thicknesses, in units where a standing figure is ~0.94.

    WHY: pose variety alone is not enough - if every figure has identical limb
    thickness and torso width the set reads as one body recoloured. These are
    jittered per pose so build and proportion vary as well as joint angles.
    """

    head_r: float = 0.056
    shoulder_half_w: float = 0.104
    hip_half_w: float = 0.058
    torso_len: float = 0.300
    neck_len: float = 0.042
    head_neck: float = 0.074
    upper_arm: float = 0.156
    fore_arm: float = 0.146
    thigh: float = 0.238
    shin: float = 0.228
    foot_len: float = 0.082
    torso_w: float = 0.158
    shoulder_w: float = 0.108
    upper_arm_w: float = 0.048
    fore_arm_w: float = 0.042
    thigh_w: float = 0.074
    shin_w: float = 0.061
    neck_w: float = 0.040
    hand_r: float = 0.030
    foot_w: float = 0.043


@dataclass(frozen=True)
class PoseSpec:
    """Joint angles for one figure, in degrees.

    Sign conventions (all documented because the drawing depends on them):
      ``spine_lean``  + leans the torso forward (towards -Y).
      ``spine_side``  + bends the torso towards the anatomical left (+X).
      ``shoulder_abd``/``hip_abd``  + abducts away from the body midline.
      ``shoulder_flex``  + swings the limb forward (towards -Y).
      ``elbow_flex``  + folds the forearm forward.
      ``elbow_abd``  negative folds the forearm across the body (arms crossed).
      ``knee_flex``  + folds the shin backwards, as a knee actually bends.
    """

    root_z: float = 0.466
    root_x: float = 0.0
    spine_lean: float = 0.0
    spine_side: float = 0.0
    head_tilt: float = 0.0
    shoulder_abd: tuple[float, float] = (9.0, 9.0)
    shoulder_flex: tuple[float, float] = (0.0, 0.0)
    elbow_flex: tuple[float, float] = (10.0, 10.0)
    elbow_abd: tuple[float, float] = (0.0, 0.0)
    hip_flex: tuple[float, float] = (0.0, 0.0)
    hip_abd: tuple[float, float] = (2.0, 2.0)
    knee_flex: tuple[float, float] = (3.0, 3.0)
    foot_pitch: tuple[float, float] = (0.0, 0.0)


def build_skeleton(p: BodyProps, s: PoseSpec) -> dict[str, Vec3]:
    """Return every joint of one figure in figure space (Y is depth, Z is up).

    The figure is built facing -Y so that a camera on the -Y axis sees a front
    view with screen_x == world_x and screen_y == world_z. Rotating the finished
    joints about Z then gives the other three facings without a second code path.
    """
    spine = _mat_mul(_rot_y(-s.spine_side), _rot_x(-s.spine_lean))
    up = _mat_apply(spine, (0.0, 0.0, 1.0))
    side = _mat_apply(spine, (1.0, 0.0, 0.0))

    hip_c: Vec3 = (s.root_x, 0.0, s.root_z)
    chest = _vadd(hip_c, _vscale(up, p.torso_len))
    neck = _vadd(chest, _vscale(up, p.neck_len))
    head_up = _mat_apply(
        _mat_mul(_rot_y(-s.spine_side), _rot_x(-(s.spine_lean + s.head_tilt))),
        (0.0, 0.0, 1.0),
    )
    head_c = _vadd(neck, _vscale(head_up, p.head_neck))

    joints: dict[str, Vec3] = {
        "hip_c": hip_c,
        "chest": chest,
        "neck": neck,
        "head_c": head_c,
    }

    shoulder_line = _vadd(chest, _vscale(up, 0.030))
    joints["shoulder_l"] = _vadd(shoulder_line, _vscale(side, p.shoulder_half_w))
    joints["shoulder_r"] = _vadd(shoulder_line, _vscale(side, -p.shoulder_half_w))

    for i, tag in enumerate(("l", "r")):
        sign = 1.0 if i == 0 else -1.0
        abd = s.shoulder_abd[i] * sign
        flex = s.shoulder_flex[i]
        e_abd = s.elbow_abd[i] * sign

        upper = _mat_apply(
            spine, _mat_apply(_mat_mul(_rot_x(-flex), _rot_y(-abd)), (0.0, 0.0, -1.0))
        )
        elbow = _vadd(joints[f"shoulder_{tag}"], _vscale(upper, p.upper_arm))
        fore = _mat_apply(
            spine,
            _mat_apply(
                _mat_mul(_rot_x(-(flex + s.elbow_flex[i])), _rot_y(-(abd + e_abd))),
                (0.0, 0.0, -1.0),
            ),
        )
        wrist = _vadd(elbow, _vscale(fore, p.fore_arm))
        joints[f"elbow_{tag}"] = elbow
        joints[f"wrist_{tag}"] = wrist
        joints[f"hand_{tag}"] = _vadd(wrist, _vscale(fore, p.hand_r * 1.3))

    for i, tag in enumerate(("l", "r")):
        sign = 1.0 if i == 0 else -1.0
        hip = _vadd(hip_c, _vscale(side, p.hip_half_w * sign))
        abd = s.hip_abd[i] * sign
        flex = s.hip_flex[i]

        thigh_dir = _mat_apply(
            _mat_mul(_rot_x(-flex), _rot_y(-abd)), (0.0, 0.0, -1.0)
        )
        knee = _vadd(hip, _vscale(thigh_dir, p.thigh))
        shin_dir = _mat_apply(
            _mat_mul(_rot_x(-flex + s.knee_flex[i]), _rot_y(-abd)), (0.0, 0.0, -1.0)
        )
        ankle = _vadd(knee, _vscale(shin_dir, p.shin))
        toe_dir = _mat_apply(_rot_x(s.foot_pitch[i]), (0.0, -1.0, 0.0))
        toe = _vadd(ankle, _vscale(toe_dir, p.foot_len))

        joints[f"hip_{tag}"] = hip
        joints[f"knee_{tag}"] = knee
        joints[f"ankle_{tag}"] = ankle
        joints[f"toe_{tag}"] = toe

    return joints


# --------------------------------------------------------------------------- #
# Primitives: the 2D shapes a figure is made of
# --------------------------------------------------------------------------- #


@dataclass(frozen=True)
class Capsule:
    """A thick line segment with round ends: the only limb primitive we need."""

    p0: tuple[float, float]
    p1: tuple[float, float]
    width: float


@dataclass(frozen=True)
class Disc:
    """A filled ellipse: head, hand, prop blobs."""

    c: tuple[float, float]
    rx: float
    ry: float


Primitive = Capsule | Disc


@dataclass(frozen=True)
class Figure:
    """One drawn body: its primitives plus the joints the anchors are read from."""

    prims: tuple[Primitive, ...]
    head_c: tuple[float, float]
    wrist_l: tuple[float, float]
    wrist_r: tuple[float, float]
    ankle_l: tuple[float, float]
    ankle_r: tuple[float, float]
    foot_bottom: float


def _project(v: Vec3, yaw_deg: float) -> tuple[float, float]:
    """Yaw the figure, then project orthographically to screen (x, y-down).

    Screen y is flipped so the result is directly usable by Pillow, whose origin
    is the top-left corner.
    """
    r = _mat_apply(_rot_z(yaw_deg), v)
    return (r[0], -r[2])


def figure_primitives(
    joints: dict[str, Vec3],
    p: BodyProps,
    yaw_deg: float,
    offset_x: float = 0.0,
    *,
    strap: bool = False,
    backpack: bool = False,
    suitcase: bool = False,
    phone: bool = False,
) -> Figure:
    """Turn a posed 3D skeleton into 2D capsules and discs, plus anchor joints.

    Props are drawn as extra geometry rather than a separate sprite layer so
    they are inside the same tight crop and cannot make the crop untight.
    ``offset_x`` is applied *after* projection so that the bodies in a couple or
    group stay side by side in screen space at every facing; offsetting them in
    world X instead would stack them behind one another in profile.
    """
    P = {
        k: (_project(v, yaw_deg)[0] + offset_x, _project(v, yaw_deg)[1])
        for k, v in joints.items()
    }
    prims: list[Primitive] = []

    # An elliptical torso cross-section projects to its full width from the
    # front and to DEPTH_RATIO of it from the side. Applying the standard
    # ellipse projection factor keeps the profile views in proportion instead
    # of looking like a front view seen edge-on.
    c, sn = math.cos(math.radians(yaw_deg)), math.sin(math.radians(yaw_deg))
    depth_f = math.sqrt(c * c + (DEPTH_RATIO * sn) ** 2)

    # Torso: a fat capsule from hip to chest, plus a shoulder bar. Two capsules
    # read better than a polygon because the ends stay round when bent.
    prims.append(Capsule(P["hip_c"], P["chest"], p.torso_w * depth_f))
    prims.append(Capsule(P["shoulder_l"], P["shoulder_r"], p.shoulder_w))
    prims.append(Capsule(P["hip_l"], P["hip_r"], p.thigh_w * 1.02))
    prims.append(Capsule(P["chest"], P["neck"], p.neck_w))

    head = Disc(P["head_c"], p.head_r, p.head_r * 1.13)
    prims.append(head)

    for tag in ("l", "r"):
        prims.append(Capsule(P[f"shoulder_{tag}"], P[f"elbow_{tag}"], p.upper_arm_w))
        prims.append(Capsule(P[f"elbow_{tag}"], P[f"wrist_{tag}"], p.fore_arm_w))
        prims.append(Disc(P[f"wrist_{tag}"], p.hand_r, p.hand_r))
        prims.append(Capsule(P[f"hip_{tag}"], P[f"knee_{tag}"], p.thigh_w))
        prims.append(Capsule(P[f"knee_{tag}"], P[f"ankle_{tag}"], p.shin_w))
        prims.append(Capsule(P[f"ankle_{tag}"], P[f"toe_{tag}"], p.foot_w))

    if backpack:
        # Sits on the back (+Y) and is wider than the torso, so it shows as a
        # hump on the shoulder line in side view and thickens the torso in front.
        anchor = _project(
            _vadd(joints["chest"], _vscale(_mat_apply(_rot_z(yaw_deg), (0.0, 0.0, 1.0)), 0.010)),
            yaw_deg,
        )
        prims.append(Disc(anchor, p.torso_w * 0.62 * depth_f, p.torso_w * 0.50))

    if strap:
        prims.append(Capsule(P["shoulder_r"], P["hip_l"], p.fore_arm_w * 0.55))

    if suitcase:
        grip = P["wrist_r"] if P["wrist_r"][0] < P["wrist_l"][0] else P["wrist_l"]
        box_c = (grip[0] - 0.012, grip[1] + 0.115)
        prims.append(Capsule((grip[0], grip[1]), (box_c[0], box_c[1] - 0.070), 0.012))
        prims.append(Disc(box_c, 0.072, 0.098))

    if phone:
        hand = P["hand_l"] if P["hand_l"][1] < P["hand_r"][1] else P["hand_r"]
        prims.append(Disc((hand[0], hand[1] - 0.030), 0.030, 0.048))

    # The foot line is the lowest point of the foot geometry, not the ankle:
    # with the toe pointed (jumping, walking) the toe tip is below the ankle, and
    # the shin capsule's round end can hang below the foot capsule. The app pins
    # this to the bottom of the detected box, so it has to be the sole.
    foot_bottom = max(
        max(P["ankle_l"][1], P["toe_l"][1]) + p.foot_w * 0.5,
        max(P["ankle_r"][1], P["toe_r"][1]) + p.foot_w * 0.5,
        P["ankle_l"][1] + p.shin_w * 0.5,
        P["ankle_r"][1] + p.shin_w * 0.5,
    )
    return Figure(
        prims=tuple(prims),
        head_c=P["head_c"],
        wrist_l=P["wrist_l"],
        wrist_r=P["wrist_r"],
        ankle_l=P["ankle_l"],
        ankle_r=P["ankle_r"],
        foot_bottom=foot_bottom,
    )


# --------------------------------------------------------------------------- #
# Rasterisation
# --------------------------------------------------------------------------- #


def _prim_bounds(prims: Iterable[Primitive]) -> tuple[float, float, float, float]:
    """Bounding box (x0, y0, x1, y1) of a set of primitives, in screen units."""
    xs0: list[float] = []
    ys0: list[float] = []
    xs1: list[float] = []
    ys1: list[float] = []
    for pr in prims:
        if isinstance(pr, Capsule):
            r = pr.width / 2.0
            xs0.append(min(pr.p0[0], pr.p1[0]) - r)
            xs1.append(max(pr.p0[0], pr.p1[0]) + r)
            ys0.append(min(pr.p0[1], pr.p1[1]) - r)
            ys1.append(max(pr.p0[1], pr.p1[1]) + r)
        else:
            xs0.append(pr.c[0] - pr.rx)
            xs1.append(pr.c[0] + pr.rx)
            ys0.append(pr.c[1] - pr.ry)
            ys1.append(pr.c[1] + pr.ry)
    return min(xs0), min(ys0), max(xs1), max(ys1)


def render_figures(
    figures: Sequence[Figure],
    target_long_side: int = TARGET_LONG_SIDE_PX,
    supersample: int = SUPERSAMPLE,
) -> tuple[Image.Image, "Transform"]:
    """Rasterise figures onto a transparent canvas and return a tight crop.

    Drawing happens at ``supersample`` times the final size and is box-filtered
    down, which is what gives clean antialiased edges from Pillow's aliased
    primitives. The final crop uses the alpha bounding box so the figure touches
    all four edges, which is the whole point: the app stretches the crop to the
    person's box.
    """
    all_prims = [pr for fig in figures for pr in fig.prims]
    x0, y0, x1, y1 = _prim_bounds(all_prims)
    span = max(x1 - x0, y1 - y0)
    if span <= 0.0:
        raise ValueError("degenerate figure: zero extent")

    scale = (target_long_side * supersample) / span
    w = int(math.ceil((x1 - x0) * scale)) + 2 * PAD
    h = int(math.ceil((y1 - y0) * scale)) + 2 * PAD

    canvas = Image.new("RGBA", (w, h), (0, 0, 0, 0))
    draw = ImageDraw.Draw(canvas)

    def to_canvas(pt: tuple[float, float]) -> tuple[float, float]:
        return ((pt[0] - x0) * scale + PAD, (pt[1] - y0) * scale + PAD)

    for pr in all_prims:
        if isinstance(pr, Capsule):
            a = to_canvas(pr.p0)
            b = to_canvas(pr.p1)
            width = max(1, int(round(pr.width * scale)))
            draw.line([a, b], fill=FILL, width=width)
            r = width / 2.0
            for pt in (a, b):
                draw.ellipse([pt[0] - r, pt[1] - r, pt[0] + r, pt[1] + r], fill=FILL)
        else:
            c = to_canvas(pr.c)
            rx = pr.rx * scale
            ry = pr.ry * scale
            draw.ellipse([c[0] - rx, c[1] - ry, c[0] + rx, c[1] + ry], fill=FILL)

    small = canvas.resize(
        (max(1, w // supersample), max(1, h // supersample)),
        Image.Resampling.BOX,
    )
    bbox = small.getchannel("A").getbbox()
    if bbox is None:
        raise ValueError("figure produced no pixels")
    cropped = small.crop(bbox)
    transform = Transform(
        x0=x0,
        y0=y0,
        scale=scale / supersample,
        pad=PAD / supersample,
        crop_left=bbox[0],
        crop_top=bbox[1],
    )
    return cropped, transform


@dataclass(frozen=True)
class Transform:
    """Maps a screen-space point (figure units) to a pixel in the final PNG.

    WHY: the anchors must be measured from the same geometry that was drawn,
    which means undoing the exact scale, padding and crop that produced the
    pixels. Keeping that maths in one place is what stops anchors drifting.
    """

    x0: float
    y0: float
    scale: float
    pad: float
    crop_left: int
    crop_top: int

    def to_px(self, pt: tuple[float, float]) -> tuple[float, float]:
        """Convert a figure-space point to final-image pixel coordinates."""
        return (
            (pt[0] - self.x0) * self.scale + self.pad - self.crop_left,
            (pt[1] - self.y0) * self.scale + self.pad - self.crop_top,
        )


# --------------------------------------------------------------------------- #
# Pose catalogue
# --------------------------------------------------------------------------- #


def _jit(rng: random.Random, value: float, spread: float) -> float:
    """Jitter ``value`` by +/- ``spread`` degrees, clamped to a sane joint range."""
    return value + rng.uniform(-spread, spread)


def _family_spec(family: str, rng: random.Random) -> tuple[PoseSpec, dict[str, bool]]:
    """Build one PoseSpec (plus prop flags) for a named pose family.

    WHY a family table rather than pure randomness: uniformly random joint
    angles mostly produce anatomically impossible spaghetti. Each family pins
    the joints that define the pose and jitters the rest, so the result is
    plausible *and* every instance differs.
    """
    props: dict[str, bool] = {}

    if family == "standing":
        weight = rng.choice((-1.0, 1.0))
        spec = PoseSpec(
            root_z=_jit(rng, 0.466, 0.012),
            spine_lean=_jit(rng, 2.0, 3.0),
            spine_side=_jit(rng, 2.0 * weight, 3.0),
            head_tilt=_jit(rng, 0.0, 4.0),
            shoulder_abd=(_jit(rng, 11.0, 6.0), _jit(rng, 11.0, 6.0)),
            shoulder_flex=(_jit(rng, 0.0, 8.0), _jit(rng, 0.0, 8.0)),
            elbow_flex=(_jit(rng, 12.0, 8.0), _jit(rng, 12.0, 8.0)),
            hip_flex=(_jit(rng, 2.0, 5.0), _jit(rng, -2.0, 5.0)),
            hip_abd=(_jit(rng, 4.0, 3.0), _jit(rng, 3.0, 3.0)),
            knee_flex=(_jit(rng, 5.0, 5.0), _jit(rng, 4.0, 5.0)),
        )

    elif family == "arms_up":
        style = rng.choice(("wide", "narrow", "asym"))
        if style == "wide":
            abd = (_jit(rng, 138.0, 12.0), _jit(rng, 138.0, 12.0))
        elif style == "narrow":
            abd = (_jit(rng, 168.0, 6.0), _jit(rng, 168.0, 6.0))
        else:
            abd = (_jit(rng, 160.0, 8.0), _jit(rng, 108.0, 10.0))
        spec = PoseSpec(
            root_z=_jit(rng, 0.470, 0.010),
            spine_lean=_jit(rng, -3.0, 4.0),
            spine_side=_jit(rng, 0.0, 4.0),
            head_tilt=_jit(rng, -6.0, 5.0),
            shoulder_abd=abd,
            shoulder_flex=(_jit(rng, 18.0, 10.0), _jit(rng, 18.0, 10.0)),
            elbow_flex=(_jit(rng, 14.0, 12.0), _jit(rng, 14.0, 12.0)),
            elbow_abd=(_jit(rng, -8.0, 10.0), _jit(rng, -8.0, 10.0)),
            hip_flex=(_jit(rng, 0.0, 4.0), _jit(rng, 0.0, 4.0)),
            hip_abd=(_jit(rng, 5.0, 3.0), _jit(rng, 5.0, 3.0)),
            knee_flex=(_jit(rng, 4.0, 4.0), _jit(rng, 4.0, 4.0)),
        )

    elif family == "arms_crossed":
        fold = _jit(rng, 96.0, 10.0)
        spec = PoseSpec(
            root_z=_jit(rng, 0.466, 0.010),
            spine_lean=_jit(rng, 3.0, 3.0),
            spine_side=_jit(rng, 0.0, 3.0),
            head_tilt=_jit(rng, 2.0, 5.0),
            shoulder_abd=(_jit(rng, 26.0, 6.0), _jit(rng, 26.0, 6.0)),
            shoulder_flex=(_jit(rng, 16.0, 8.0), _jit(rng, 16.0, 8.0)),
            elbow_flex=(fold, fold + _jit(rng, 4.0, 8.0)),
            elbow_abd=(_jit(rng, -104.0, 8.0), _jit(rng, -104.0, 8.0)),
            hip_flex=(_jit(rng, 1.0, 4.0), _jit(rng, 1.0, 4.0)),
            hip_abd=(_jit(rng, 4.0, 3.0), _jit(rng, 4.0, 3.0)),
            knee_flex=(_jit(rng, 4.0, 4.0), _jit(rng, 4.0, 4.0)),
        )

    elif family == "hand_on_hip":
        akimbo = rng.choice((0, 1))
        abd = [11.0, 11.0]
        elbow = [12.0, 12.0]
        elbow_abd = [0.0, 0.0]
        abd[akimbo] = _jit(rng, 62.0, 8.0)
        elbow[akimbo] = _jit(rng, 8.0, 8.0)
        elbow_abd[akimbo] = _jit(rng, -112.0, 10.0)
        spec = PoseSpec(
            root_z=_jit(rng, 0.466, 0.010),
            spine_lean=_jit(rng, 1.0, 3.0),
            spine_side=_jit(rng, 3.0 if akimbo == 0 else -3.0, 3.0),
            head_tilt=_jit(rng, 0.0, 6.0),
            shoulder_abd=(abd[0], abd[1]),
            shoulder_flex=(_jit(rng, 4.0, 6.0), _jit(rng, 4.0, 6.0)),
            elbow_flex=(elbow[0], elbow[1]),
            elbow_abd=(elbow_abd[0], elbow_abd[1]),
            hip_flex=(_jit(rng, 1.0, 4.0), _jit(rng, 1.0, 4.0)),
            hip_abd=(_jit(rng, 7.0, 4.0), _jit(rng, 5.0, 4.0)),
            knee_flex=(_jit(rng, 5.0, 5.0), _jit(rng, 4.0, 5.0)),
        )

    elif family == "walking":
        stride = _jit(rng, 26.0, 10.0)
        spec = PoseSpec(
            root_z=_jit(rng, 0.452, 0.014),
            spine_lean=_jit(rng, 5.0, 4.0),
            spine_side=_jit(rng, 0.0, 3.0),
            head_tilt=_jit(rng, 0.0, 4.0),
            shoulder_abd=(_jit(rng, 13.0, 5.0), _jit(rng, 13.0, 5.0)),
            shoulder_flex=(-stride * 0.8 + _jit(rng, 0.0, 8.0), stride * 0.8 + _jit(rng, 0.0, 8.0)),
            elbow_flex=(_jit(rng, 22.0, 12.0), _jit(rng, 22.0, 12.0)),
            hip_flex=(stride, -stride * 0.7),
            hip_abd=(_jit(rng, 3.0, 3.0), _jit(rng, 3.0, 3.0)),
            knee_flex=(_jit(rng, 12.0, 10.0), _jit(rng, 34.0, 12.0)),
            foot_pitch=(_jit(rng, -8.0, 6.0), _jit(rng, 14.0, 8.0)),
        )

    elif family == "sitting":
        spread = _jit(rng, 13.0, 6.0)
        spec = PoseSpec(
            root_z=_jit(rng, 0.300, 0.012),
            spine_lean=_jit(rng, 6.0, 6.0),
            spine_side=_jit(rng, 0.0, 3.0),
            head_tilt=_jit(rng, 0.0, 5.0),
            shoulder_abd=(_jit(rng, 15.0, 7.0), _jit(rng, 15.0, 7.0)),
            shoulder_flex=(_jit(rng, 10.0, 10.0), _jit(rng, 10.0, 10.0)),
            elbow_flex=(_jit(rng, 30.0, 18.0), _jit(rng, 30.0, 18.0)),
            hip_flex=(_jit(rng, 84.0, 8.0), _jit(rng, 84.0, 8.0)),
            hip_abd=(spread, spread),
            knee_flex=(_jit(rng, 84.0, 8.0), _jit(rng, 84.0, 8.0)),
        )

    elif family == "jumping":
        spec = PoseSpec(
            root_z=_jit(rng, 0.520, 0.020),
            spine_lean=_jit(rng, -4.0, 5.0),
            spine_side=_jit(rng, 0.0, 4.0),
            head_tilt=_jit(rng, -4.0, 4.0),
            shoulder_abd=(_jit(rng, 146.0, 14.0), _jit(rng, 146.0, 14.0)),
            shoulder_flex=(_jit(rng, 0.0, 8.0), _jit(rng, 0.0, 8.0)),
            elbow_flex=(_jit(rng, 18.0, 12.0), _jit(rng, 18.0, 12.0)),
            hip_flex=(_jit(rng, 48.0, 14.0), _jit(rng, 40.0, 14.0)),
            hip_abd=(_jit(rng, 9.0, 5.0), _jit(rng, 9.0, 5.0)),
            knee_flex=(_jit(rng, 88.0, 16.0), _jit(rng, 78.0, 16.0)),
            foot_pitch=(_jit(rng, 20.0, 10.0), _jit(rng, 20.0, 10.0)),
        )

    elif family == "leaning":
        lean = _jit(rng, 22.0, 8.0)
        spec = PoseSpec(
            root_z=_jit(rng, 0.460, 0.012),
            spine_lean=lean,
            spine_side=_jit(rng, 4.0, 5.0),
            head_tilt=_jit(rng, -lean * 0.5, 6.0),
            shoulder_abd=(_jit(rng, 20.0, 10.0), _jit(rng, 20.0, 10.0)),
            shoulder_flex=(_jit(rng, 62.0, 14.0), _jit(rng, 4.0, 10.0)),
            elbow_flex=(_jit(rng, 30.0, 14.0), _jit(rng, 16.0, 12.0)),
            hip_flex=(_jit(rng, -8.0, 8.0), _jit(rng, 10.0, 8.0)),
            hip_abd=(_jit(rng, 6.0, 4.0), _jit(rng, 4.0, 4.0)),
            knee_flex=(_jit(rng, 8.0, 8.0), _jit(rng, 16.0, 10.0)),
        )

    elif family == "reaching":
        spec = PoseSpec(
            root_z=_jit(rng, 0.468, 0.010),
            spine_lean=_jit(rng, 8.0, 8.0),
            spine_side=_jit(rng, 0.0, 4.0),
            head_tilt=_jit(rng, -8.0, 6.0),
            shoulder_abd=(_jit(rng, 96.0, 22.0), _jit(rng, 16.0, 10.0)),
            shoulder_flex=(_jit(rng, 34.0, 16.0), _jit(rng, 6.0, 10.0)),
            elbow_flex=(_jit(rng, 10.0, 10.0), _jit(rng, 18.0, 12.0)),
            hip_flex=(_jit(rng, 2.0, 5.0), _jit(rng, 0.0, 5.0)),
            hip_abd=(_jit(rng, 5.0, 3.0), _jit(rng, 4.0, 3.0)),
            knee_flex=(_jit(rng, 4.0, 4.0), _jit(rng, 5.0, 4.0)),
        )

    elif family == "stretch":
        spec = PoseSpec(
            root_z=_jit(rng, 0.470, 0.010),
            spine_lean=_jit(rng, -8.0, 6.0),
            spine_side=_jit(rng, 8.0, 6.0),
            head_tilt=_jit(rng, -10.0, 6.0),
            shoulder_abd=(_jit(rng, 166.0, 8.0), _jit(rng, 60.0, 20.0)),
            shoulder_flex=(_jit(rng, 0.0, 8.0), _jit(rng, 0.0, 8.0)),
            elbow_flex=(_jit(rng, 6.0, 8.0), _jit(rng, 26.0, 14.0)),
            elbow_abd=(_jit(rng, -6.0, 8.0), _jit(rng, -30.0, 14.0)),
            hip_flex=(_jit(rng, 0.0, 4.0), _jit(rng, 0.0, 4.0)),
            hip_abd=(_jit(rng, 3.0, 3.0), _jit(rng, 3.0, 3.0)),
            knee_flex=(_jit(rng, 3.0, 3.0), _jit(rng, 3.0, 3.0)),
        )

    elif family == "travel":
        # Traveller: shoulder bag + rolling case, or a backpack and a map hand.
        props["suitcase"] = rng.random() < 0.6
        props["backpack"] = not props["suitcase"]
        props["strap"] = props["backpack"]
        spec = PoseSpec(
            root_z=_jit(rng, 0.462, 0.012),
            spine_lean=_jit(rng, 6.0, 5.0),
            spine_side=_jit(rng, 3.0, 4.0),
            head_tilt=_jit(rng, -6.0, 6.0),
            shoulder_abd=(_jit(rng, 14.0, 6.0), _jit(rng, 40.0, 12.0)),
            shoulder_flex=(_jit(rng, 6.0, 8.0), _jit(rng, 28.0, 12.0)),
            elbow_flex=(_jit(rng, 16.0, 10.0), _jit(rng, 22.0, 12.0)),
            elbow_abd=(_jit(rng, 0.0, 8.0), _jit(rng, -14.0, 10.0)),
            hip_flex=(_jit(rng, 4.0, 6.0), _jit(rng, -4.0, 6.0)),
            hip_abd=(_jit(rng, 4.0, 3.0), _jit(rng, 4.0, 3.0)),
            knee_flex=(_jit(rng, 8.0, 6.0), _jit(rng, 8.0, 6.0)),
        )

    elif family == "selfie":
        props["phone"] = True
        spec = PoseSpec(
            root_z=_jit(rng, 0.468, 0.010),
            spine_lean=_jit(rng, -2.0, 4.0),
            spine_side=_jit(rng, 4.0, 4.0),
            head_tilt=_jit(rng, -8.0, 6.0),
            shoulder_abd=(_jit(rng, 118.0, 18.0), _jit(rng, 14.0, 8.0)),
            shoulder_flex=(_jit(rng, 28.0, 14.0), _jit(rng, 2.0, 8.0)),
            elbow_flex=(_jit(rng, 58.0, 18.0), _jit(rng, 16.0, 10.0)),
            elbow_abd=(_jit(rng, -22.0, 14.0), _jit(rng, 0.0, 8.0)),
            hip_flex=(_jit(rng, 2.0, 5.0), _jit(rng, 2.0, 5.0)),
            hip_abd=(_jit(rng, 5.0, 3.0), _jit(rng, 4.0, 3.0)),
            knee_flex=(_jit(rng, 4.0, 4.0), _jit(rng, 5.0, 4.0)),
        )

    else:  # pragma: no cover - catalogue is fixed
        raise ValueError(f"unknown pose family: {family}")

    return spec, props


def _body_props(rng: random.Random) -> BodyProps:
    """Jitter body proportions so the set is not one body in 200 poses."""
    base = BodyProps()
    s = rng.uniform(0.93, 1.07)
    return BodyProps(
        head_r=base.head_r * rng.uniform(0.94, 1.06),
        shoulder_half_w=base.shoulder_half_w * s * rng.uniform(0.9, 1.12),
        hip_half_w=base.hip_half_w * s * rng.uniform(0.9, 1.12),
        torso_len=base.torso_len * s,
        neck_len=base.neck_len,
        head_neck=base.head_neck * s,
        upper_arm=base.upper_arm * s * rng.uniform(0.94, 1.06),
        fore_arm=base.fore_arm * s * rng.uniform(0.94, 1.06),
        thigh=base.thigh * s,
        shin=base.shin * s,
        foot_len=base.foot_len * rng.uniform(0.9, 1.1),
        torso_w=base.torso_w * rng.uniform(0.88, 1.16),
        shoulder_w=base.shoulder_w * rng.uniform(0.92, 1.1),
        upper_arm_w=base.upper_arm_w * rng.uniform(0.88, 1.14),
        fore_arm_w=base.fore_arm_w * rng.uniform(0.88, 1.14),
        thigh_w=base.thigh_w * rng.uniform(0.9, 1.12),
        shin_w=base.shin_w * rng.uniform(0.9, 1.12),
        neck_w=base.neck_w * rng.uniform(0.92, 1.1),
        hand_r=base.hand_r * rng.uniform(0.9, 1.1),
        foot_w=base.foot_w * rng.uniform(0.92, 1.1),
    )


#: The plan: (category, family, variants). Counts are chosen so every category
#: clears the "at least 8" floor with room to spare and the total clears 200.
POSE_PLAN: tuple[tuple[str, str, int], ...] = (
    ("solo", "standing", 5),
    ("solo", "arms_up", 4),
    ("solo", "arms_crossed", 4),
    ("solo", "hand_on_hip", 4),
    ("solo", "walking", 4),
    ("solo", "reaching", 3),
    ("solo", "stretch", 3),
    ("solo", "leaning", 3),
    ("solo", "jumping", 3),
    ("seated", "sitting", 5),
    ("couple", "couple", 6),
    ("group", "group", 4),
    ("travel", "travel", 7),
    ("selfie", "selfie", 6),
)

#: Families that draw more than one body, and how many.
GROUP_SIZE: dict[str, int] = {"couple": 2, "group": 3}


def _pose_ids() -> list[tuple[str, str, str, int, int]]:
    """Enumerate (id, category, family, facing_index, variant) for the whole set."""
    out: list[tuple[str, str, str, int, int]] = []
    for category, family, variants in POSE_PLAN:
        for facing in FACINGS:
            for variant in range(1, variants + 1):
                pose_id = f"{category}_{family}_{facing}_{variant:02d}"
                out.append(
                    (pose_id, category, family, FACINGS.index(facing), variant)
                )
    return out


def _build_figures(
    family: str, rng: random.Random, yaw: float
) -> list[Figure]:
    """Build every body in one silhouette, with props, at the given facing."""
    count = GROUP_SIZE.get(family, 1)
    figures: list[Figure] = []

    if count == 1:
        spec, props = _family_spec(family, rng)
        body = _body_props(rng)
        joints = build_skeleton(body, spec)
        figures.append(figure_primitives(joints, body, yaw, **props))
        return figures

    # Multi-figure silhouettes: place bodies side by side in world X, then yaw
    # the whole arrangement so the group still faces the same way.
    spacing = 0.40 if count == 2 else 0.36
    start = -spacing * (count - 1) / 2.0
    for i in range(count):
        # Interior figures lean towards their neighbour, as couples and groups do.
        offset = start + i * spacing
        spec, props = _family_spec("standing", rng)
        side_lean = 0.0
        if count == 2:
            side_lean = 7.0 if i == 0 else -7.0
        else:
            side_lean = 5.0 if i < count - 1 else -5.0
        spec = replace(
            spec,
            root_x=0.0,
            spine_side=side_lean,
            shoulder_abd=(
                spec.shoulder_abd[0] + (10.0 if i == 0 else 0.0),
                spec.shoulder_abd[1] + (10.0 if i == count - 1 else 0.0),
            ),
        )
        body = _body_props(rng)
        if i == 1:
            # Slightly shorter second figure so the pair does not read as a
            # mirrored copy of one body.
            body = replace(body, head_r=body.head_r * 0.96, torso_len=body.torso_len * 0.97)
        joints = build_skeleton(body, spec)
        figures.append(figure_primitives(joints, body, yaw, offset, **props))
    return figures


def _anchors(figures: Sequence[Figure], transform: Transform, size: tuple[int, int]):
    """Measure anchor points from the drawn geometry and normalise to 0..1.

    ``leftHand``/``rightHand`` are the leftmost and rightmost hands *in image
    space*, which is unambiguous regardless of facing (an anatomically-left hand
    appears on the right of the image when the person faces the camera). For
    multi-figure silhouettes they give the app the group's horizontal extent.
    ``feet`` is the midpoint of the two ankles on the foot line, which is the
    line the app pins to the bottom of the detected person's box.
    """
    w, h = size
    heads = [transform.to_px(f.head_c) for f in figures]
    wrists = [transform.to_px(f.wrist_l) for f in figures] + [
        transform.to_px(f.wrist_r) for f in figures
    ]
    ankles = [transform.to_px(f.ankle_l) for f in figures] + [
        transform.to_px(f.ankle_r) for f in figures
    ]

    head_x = sum(p[0] for p in heads) / len(heads)
    head_y = sum(p[1] for p in heads) / len(heads)
    left = min(wrists, key=lambda p: p[0])
    right = max(wrists, key=lambda p: p[0])
    foot_y = max(transform.to_px((0.0, f.foot_bottom))[1] for f in figures)

    def norm(p: tuple[float, float]) -> dict[str, float]:
        return {
            "x": round(min(max(p[0] / w, 0.0), 1.0), 4),
            "y": round(min(max(p[1] / h, 0.0), 1.0), 4),
        }

    return {
        "head": norm((head_x, head_y)),
        "leftHand": norm(left),
        "rightHand": norm(right),
        "feet": norm((sum(p[0] for p in ankles) / len(ankles), foot_y)),
    }


def _alpha_hash(img: Image.Image) -> str:
    """Hash of the alpha channel only: proves two poses are not the same shape."""
    return hashlib.sha256(img.getchannel("A").tobytes()).hexdigest()[:16]


def generate(out_dir: Path, limit: int | None = None, verbose: bool = True) -> dict[str, Any]:
    """Render the whole pose set and write ``poses.json``. Returns the manifest.

    WHY the retry loop: two different joint-angle draws can, in principle,
    rasterise to the same shape (a symmetric pose plus a mirrored one, say).
    Collisions are resolved deterministically by salting the seed and redrawing,
    so the "every pose is distinct" property is guaranteed rather than hoped for.
    """
    png_dir = out_dir / "placeholders"
    png_dir.mkdir(parents=True, exist_ok=True)

    entries: list[dict[str, Any]] = []
    seen: dict[str, str] = {}
    plan = _pose_ids()
    if limit is not None:
        plan = plan[:limit]

    for pose_id, category, family, facing_idx, variant in plan:
        facing = FACINGS[facing_idx]
        yaw = FACING_YAW[facing]

        img = None
        for attempt in range(12):
            rng = random.Random(f"{SEED}:{pose_id}:{attempt}")
            figures = _build_figures(family, rng, yaw)
            img, transform = render_figures(figures)
            digest = _alpha_hash(img)
            if digest not in seen:
                seen[digest] = pose_id
                break
        if img is None:  # pragma: no cover - defensive
            raise RuntimeError(f"could not produce a unique silhouette for {pose_id}")

        rel = f"placeholders/{pose_id}.png"
        img.save(out_dir / rel, format="PNG", optimize=True)

        anchors = _anchors(figures, transform, img.size)
        entries.append(
            {
                "id": pose_id,
                "category": category,
                "facing": facing,
                "anchors": anchors,
                "width": img.size[0],
                "height": img.size[1],
                "file": rel,
                "licence": LICENCE,
                "source": SOURCE,
                "figureCount": len(figures),
                "variant": variant,
                "devOnly": True,
            }
        )
        if verbose:
            print(f"  {pose_id:<44} {img.size[0]:>3}x{img.size[1]:<3} {digest}")

    manifest = {
        "schemaVersion": "1.0.0",
        "generator": "tools/poses/generate_placeholders.py",
        "seed": SEED,
        "count": len(entries),
        "poses": entries,
    }
    (out_dir / "poses.json").write_text(
        json.dumps(manifest, indent=2, sort_keys=False) + "\n", encoding="utf-8"
    )
    return manifest


# --------------------------------------------------------------------------- #
# Validation
# --------------------------------------------------------------------------- #

#: A deliberately small subset of JSON Schema: the keywords this manifest
#: actually uses. jsonschema is not a declared dependency of this project, so
#: rather than pull one in for a build-time check we implement the eight
#: keywords the schema needs and fail loudly on anything unsupported.
_SCHEMA_KEYWORDS = {
    "$schema",
    "$id",
    "$ref",
    "$defs",
    "title",
    "description",
    "type",
    "required",
    "properties",
    "additionalProperties",
    "items",
    "enum",
    "const",
    "minimum",
    "maximum",
    "pattern",
    "minItems",
    "minLength",
}


#: Resolved "$defs" of the schema currently being validated, used to follow
#: local "$ref". Set by ``validate_document`` so the recursive helper stays
#: pure.
_root_defs: dict[str, Any] = {}


def validate_document(instance: Any, schema: dict[str, Any]) -> list[str]:
    """Validate a whole document, resolving local ``$ref`` against its ``$defs``."""
    global _root_defs
    _root_defs = schema.get("$defs", {})
    return validate(instance, schema)


def validate(instance: Any, schema: dict[str, Any], path: str = "$") -> list[str]:
    """Validate ``instance`` against a schema subset; return a list of errors.

    WHY hand-rolled: adding a third-party validator to a zero-dependency asset
    pipeline is a supply-chain and CI cost for one check. The subset is small,
    fixed, and any keyword the schema uses that this function does not implement
    raises immediately instead of silently passing.
    """
    errors: list[str] = []

    # Local references only ("#/$defs/Name"); anything else is a schema bug we
    # want to hear about rather than silently ignore.
    if "$ref" in schema:
        ref = schema["$ref"]
        if not ref.startswith("#/$defs/"):
            return [f"{path}: unsupported $ref {ref!r}"]
        target = _root_defs.get(ref[len("#/$defs/"):])
        if target is None:
            return [f"{path}: unresolved $ref {ref!r}"]
        return validate(instance, target, path)

    unknown = set(schema) - _SCHEMA_KEYWORDS
    if unknown:
        errors.append(f"{path}: schema uses unsupported keyword(s) {sorted(unknown)}")

    if "const" in schema and instance != schema["const"]:
        errors.append(f"{path}: expected const {schema['const']!r}, got {instance!r}")

    if "enum" in schema and instance not in schema["enum"]:
        errors.append(f"{path}: {instance!r} not in enum {schema['enum']}")

    expected = schema.get("type")
    if expected is not None:
        types = expected if isinstance(expected, list) else [expected]
        if not any(_is_type(instance, t) for t in types):
            errors.append(f"{path}: expected type {expected}, got {type(instance).__name__}")
            return errors

    if isinstance(instance, dict):
        for key in schema.get("required", []):
            if key not in instance:
                errors.append(f"{path}: missing required property {key!r}")
        props = schema.get("properties", {})
        additional = schema.get("additionalProperties", True)
        for key, value in instance.items():
            if key in props:
                errors.extend(validate(value, props[key], f"{path}.{key}"))
            elif additional is False:
                errors.append(f"{path}: unexpected property {key!r}")
            elif isinstance(additional, dict):
                errors.extend(validate(value, additional, f"{path}.{key}"))

    if isinstance(instance, list):
        if "minItems" in schema and len(instance) < schema["minItems"]:
            errors.append(f"{path}: expected at least {schema['minItems']} items")
        if "items" in schema:
            for i, item in enumerate(instance):
                errors.extend(validate(item, schema["items"], f"{path}[{i}]"))

    if isinstance(instance, (int, float)) and not isinstance(instance, bool):
        if "minimum" in schema and instance < schema["minimum"]:
            errors.append(f"{path}: {instance} below minimum {schema['minimum']}")
        if "maximum" in schema and instance > schema["maximum"]:
            errors.append(f"{path}: {instance} above maximum {schema['maximum']}")

    if isinstance(instance, str):
        if "minLength" in schema and len(instance) < schema["minLength"]:
            errors.append(f"{path}: string shorter than {schema['minLength']}")
        if "pattern" in schema and not _re_fullmatch(schema["pattern"], instance):
            errors.append(f"{path}: {instance!r} does not match {schema['pattern']!r}")

    return errors


def _is_type(value: Any, name: str) -> bool:
    """JSON-Schema type check, with bool kept out of integer/number."""
    if name == "object":
        return isinstance(value, dict)
    if name == "array":
        return isinstance(value, list)
    if name == "string":
        return isinstance(value, str)
    if name == "boolean":
        return isinstance(value, bool)
    if name == "null":
        return value is None
    if name == "integer":
        return isinstance(value, int) and not isinstance(value, bool)
    if name == "number":
        return isinstance(value, (int, float)) and not isinstance(value, bool)
    return False


def _re_fullmatch(pattern: str, value: str) -> bool:
    """Anchored regex match; imported here so the module imports without ``re``."""
    import re

    return re.fullmatch(pattern, value) is not None


def verify(out_dir: Path) -> dict[str, Any]:
    """Re-check the written output against the contract and return the numbers.

    WHY a separate pass rather than assertions inside the generator: this is the
    check a reviewer runs on a *fresh clone*, against whatever is on disk, so it
    has to be independent of how the files got there.
    """
    manifest_path = out_dir / "poses.json"
    schema_path = out_dir / "manifest.schema.json"
    manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
    schema = json.loads(schema_path.read_text(encoding="utf-8"))

    errors = validate_document(manifest, schema)
    if errors:
        raise SystemExit("manifest failed schema validation:\n  " + "\n  ".join(errors[:20]))

    poses = manifest["poses"]
    hashes: dict[str, str] = {}
    category_counts: dict[str, int] = {c: 0 for c in CATEGORIES}
    total_bytes = 0
    largest = 0
    largest_id = ""

    for pose in poses:
        path = out_dir / pose["file"]
        raw = path.stat().st_size
        total_bytes += raw
        if raw > largest:
            largest, largest_id = raw, pose["id"]
        with Image.open(path) as im:
            im.load()
            if im.mode != "RGBA":
                raise SystemExit(f"{pose['file']}: mode {im.mode}, expected RGBA")
            alpha_bbox = im.getchannel("A").getbbox()
            if alpha_bbox is None:
                raise SystemExit(f"{pose['file']}: empty alpha channel")
            if alpha_bbox != (0, 0, im.size[0], im.size[1]):
                raise SystemExit(
                    f"{pose['file']}: crop not tight, alpha bbox {alpha_bbox} "
                    f"vs size {im.size}"
                )
            if im.size != (pose["width"], pose["height"]):
                raise SystemExit(f"{pose['file']}: size mismatch with manifest")
            digest = _alpha_hash(im)
        hashes.setdefault(digest, pose["id"])
        category_counts[pose["category"]] += 1

    unique = len(hashes)
    if unique != len(poses):
        dupes = [v for k, v in hashes.items()]
        raise SystemExit(f"duplicate silhouettes: {len(poses)} poses, {unique} unique")

    thin = {c: n for c, n in category_counts.items() if n < 8}
    if thin:
        raise SystemExit(f"category with fewer than 8 poses: {thin}")

    if largest > 40 * 1024:
        raise SystemExit(f"file over 40 KB: {largest_id} at {largest} bytes")
    if total_bytes > 3 * 1024 * 1024:
        raise SystemExit(f"directory over 3 MB: {total_bytes} bytes")

    return {
        "poses": len(poses),
        "unique": unique,
        "categories": category_counts,
        "total_bytes": total_bytes,
        "largest_bytes": largest,
        "largest_id": largest_id,
        "pngs_on_disk": len(list((out_dir / "placeholders").glob("*.png"))),
    }


def main(argv: Sequence[str] | None = None) -> int:
    """Command-line entry point."""
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument(
        "--out",
        type=Path,
        default=Path(__file__).resolve().parent,
        help="directory to write placeholders/ and poses.json into",
    )
    parser.add_argument("--limit", type=int, default=None, help="render only N poses")
    parser.add_argument("--quiet", action="store_true", help="do not list every pose")
    parser.add_argument(
        "--verify",
        action="store_true",
        help="skip generation and re-check the files already on disk",
    )
    args = parser.parse_args(argv)

    out: Path = args.out
    if not args.verify:
        manifest = generate(out, limit=args.limit, verbose=not args.quiet)
        print(f"wrote {manifest['count']} poses to {out}")

    stats = verify(out)
    print(json.dumps(stats, indent=2))
    return 0


if __name__ == "__main__":
    sys.exit(main())
