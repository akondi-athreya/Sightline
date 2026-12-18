#!/usr/bin/env python3
"""Sightline golden-image comparison: perceptual (CIELAB) diff of two PNGs.

WHY THIS TOOL EXISTS
--------------------
Sightline's GPU pipeline is a chain of shader passes (exposure, contrast,
curves, LUT, grain, halation, vignette, fade, HSL). None of them has ever run.
The only way to know that a shader edit did not silently change a film look is
to render the same input through the old and the new pipeline and compare the
two images. This tool is that comparison.

WHY PERCEPTUAL AND NOT RAW RGB
------------------------------
A per-channel RGB delta treats every code value as equally important. It is
not. sRGB is roughly perceptually uniform only *after* the transfer function
is undone and the result is mapped to CIELAB. A delta of 2/255 in the deep
shadows (code 1 vs 3) is invisible; the same 2/255 delta on a highlight or on
a saturated red is plainly visible to a colourist. Comparing raw RGB therefore
both over-reports shadow noise and under-reports visible banding. We convert
sRGB -> linear light -> CIEXYZ (D65) -> CIELAB and compare in Lab, where a
delta of 1 unit is roughly one just-noticeable difference.

WHY CIEDE2000 BY DEFAULT
------------------------
CIE76 (plain Euclidean distance in Lab) is cheap but distorts badly in the
blue region and over-weights chroma differences. CIEDE2000 adds lightness,
chroma and hue weighting plus a rotation term for blues; it is what colour
pipelines and QC tools use. CIE76 is kept as `--metric cie76` for debugging
and for cross-checking a surprising result.

EXIT CODES
----------
0  PASS   - the two images satisfy the pass criteria
1  FAIL   - both images loaded, criteria not met (a real regression)
2  ERROR  - the comparison could not be made (missing file, size mismatch,
            unsupported mode). Never silently treated as a pass.

USAGE
-----
    python compare.py --reference ref.png --actual out.png
    python compare.py --reference ref.png --actual out.png --diff diff.png
    python compare.py --reference ref.png --actual out.png \
        --metric cie76 --tolerance 1.0 --min-fraction 0.999 --max-delta 3.0

Only Pillow and numpy are required.
"""

from __future__ import annotations

import argparse
import json
import sys
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any, Literal

import numpy as np
from PIL import Image

TOOL_VERSION = "1.0.0"
REPORT_SCHEMA = "sightline.goldenh.compare-report/v1"

Metric = Literal["ciede2000", "cie76"]

# ---------------------------------------------------------------------------
# Colour science. Implemented here on purpose: the task forbids pulling in a
# colour-science dependency, and the conversion is ~30 lines of well-defined
# matrix algebra that we can test directly.
# ---------------------------------------------------------------------------

# D65 reference white (2 degree observer), normalised to Y = 1.
WHITE_D65 = np.array([0.95047, 1.00000, 1.08883], dtype=np.float64)

# IEC 61966-2-1 sRGB primaries -> CIEXYZ, D65.
SRGB_TO_XYZ = np.array(
    [
        [0.4124564, 0.3575761, 0.1804375],
        [0.2126729, 0.7151522, 0.0721750],
        [0.0193339, 0.1191920, 0.9503041],
    ],
    dtype=np.float64,
)

# CIELAB constants (CIE 15:2004).
_LAB_EPSILON = 216.0 / 24389.0  # 0.008856...
_LAB_KAPPA = 24389.0 / 27.0  # 903.296...

# CIEDE2000 uses 25^7 repeatedly; precompute it.
_POW25_7 = 25.0**7


def srgb_to_linear(rgb: np.ndarray) -> np.ndarray:
    """Undo the sRGB transfer function, returning linear light in [0, 1].

    WHY: perceptual and physical differences must be measured on linear light.
    Averaging or differencing gamma-encoded values is meaningless - the encode
    is a display-side curve, not a description of the scene.

    Args:
        rgb: float array of any shape with sRGB values already scaled to [0, 1].

    Returns:
        Array of the same shape holding linear-light values in [0, 1].
    """
    rgb = np.asarray(rgb, dtype=np.float64)
    return np.where(rgb <= 0.04045, rgb / 12.92, ((rgb + 0.055) / 1.055) ** 2.4)


def srgb_to_xyz(rgb: np.ndarray) -> np.ndarray:
    """Convert sRGB in [0, 1] to CIEXYZ (D65).

    Args:
        rgb: array of shape (..., 3) with gamma-encoded sRGB values in [0, 1].

    Returns:
        array of shape (..., 3) with XYZ values, Y normalised to 1 for white.
    """
    linear = srgb_to_linear(rgb)
    return linear @ SRGB_TO_XYZ.T


def xyz_to_lab(xyz: np.ndarray) -> np.ndarray:
    """Convert CIEXYZ (D65) to CIELAB.

    Args:
        xyz: array of shape (..., 3) with XYZ values, white at Y = 1.

    Returns:
        array of shape (..., 3) with L* in [0, 100], a*, b* roughly [-128, 127].
    """
    xyz = np.asarray(xyz, dtype=np.float64)
    scaled = xyz / WHITE_D65
    f = np.where(
        scaled > _LAB_EPSILON,
        np.cbrt(scaled),
        (_LAB_KAPPA * scaled + 16.0) / 116.0,
    )
    lightness = 116.0 * f[..., 1] - 16.0
    a_star = 500.0 * (f[..., 0] - f[..., 1])
    b_star = 200.0 * (f[..., 1] - f[..., 2])
    return np.stack([lightness, a_star, b_star], axis=-1)


def srgb_to_lab(rgb_u8: np.ndarray) -> np.ndarray:
    """Convert an 8-bit sRGB array to CIELAB in one call.

    Args:
        rgb_u8: uint8 array of shape (H, W, 3).

    Returns:
        float64 array of shape (H, W, 3) holding L*, a*, b*.
    """
    rgb_u8 = np.asarray(rgb_u8)
    if rgb_u8.dtype != np.uint8:
        raise TypeError(f"srgb_to_lab expects uint8 input, got {rgb_u8.dtype}")
    if rgb_u8.ndim != 3 or rgb_u8.shape[2] != 3:
        raise ValueError(f"srgb_to_lab expects (H, W, 3), got {rgb_u8.shape}")
    return xyz_to_lab(srgb_to_xyz(rgb_u8.astype(np.float64) / 255.0))


def delta_e_cie76(lab_ref: np.ndarray, lab_act: np.ndarray) -> np.ndarray:
    """Per-pixel CIE76 colour difference (Euclidean distance in CIELAB).

    WHY kept: it is the simplest possible check and useful as a cross-check
    when CIEDE2000 reports something surprising. It is not the default because
    it over-weights chroma and is notably wrong in the blues.

    Args:
        lab_ref: (H, W, 3) reference Lab values.
        lab_act: (H, W, 3) actual Lab values.

    Returns:
        (H, W) float64 array of delta E values.
    """
    diff = np.asarray(lab_ref, dtype=np.float64) - np.asarray(lab_act, dtype=np.float64)
    return np.sqrt(np.sum(diff * diff, axis=-1))


def delta_e_ciede2000(lab_ref: np.ndarray, lab_act: np.ndarray) -> np.ndarray:
    """Per-pixel CIEDE2000 colour difference (kL = kC = kH = 1).

    WHY: CIEDE2000 is the current CIE recommendation for small colour
    differences. It compensates for the known non-uniformity of CIELAB, so a
    threshold expressed in its units means roughly the same thing across
    shadows, midtones, highlights and hue families - which is exactly what a
    fixed pass/fail threshold needs.

    Args:
        lab_ref: (H, W, 3) reference Lab values.
        lab_act: (H, W, 3) actual Lab values.

    Returns:
        (H, W) float64 array of CIEDE2000 delta E values.
    """
    lab_ref = np.asarray(lab_ref, dtype=np.float64)
    lab_act = np.asarray(lab_act, dtype=np.float64)

    l1, a1, b1 = lab_ref[..., 0], lab_ref[..., 1], lab_ref[..., 2]
    l2, a2, b2 = lab_act[..., 0], lab_act[..., 1], lab_act[..., 2]

    c1 = np.hypot(a1, b1)
    c2 = np.hypot(a2, b2)
    c_bar = 0.5 * (c1 + c2)
    c_bar7 = c_bar**7
    g = 0.5 * (1.0 - np.sqrt(c_bar7 / (c_bar7 + _POW25_7)))

    a1p = (1.0 + g) * a1
    a2p = (1.0 + g) * a2
    c1p = np.hypot(a1p, b1)
    c2p = np.hypot(a2p, b2)

    # Hue angles in degrees, [0, 360). Undefined (0) for neutral colours.
    h1p = np.degrees(np.arctan2(b1, a1p)) % 360.0
    h2p = np.degrees(np.arctan2(b2, a2p)) % 360.0
    h1p = np.where(c1p == 0.0, 0.0, h1p)
    h2p = np.where(c2p == 0.0, 0.0, h2p)

    dl_p = l2 - l1
    dc_p = c2p - c1p

    hue_delta = h2p - h1p
    dh_p = np.where(
        hue_delta > 180.0,
        hue_delta - 360.0,
        np.where(hue_delta < -180.0, hue_delta + 360.0, hue_delta),
    )
    # If either colour is neutral the hue difference is meaningless.
    dh_p = np.where(c1p * c2p == 0.0, 0.0, dh_p)
    dh_big = 2.0 * np.sqrt(c1p * c2p) * np.sin(np.radians(dh_p) / 2.0)

    l_bar_p = 0.5 * (l1 + l2)
    c_bar_p = 0.5 * (c1p + c2p)

    hue_sum = h1p + h2p
    h_bar_p = np.where(
        np.abs(h1p - h2p) <= 180.0,
        0.5 * hue_sum,
        np.where(hue_sum < 360.0, 0.5 * (hue_sum + 360.0), 0.5 * (hue_sum - 360.0)),
    )
    h_bar_p = np.where(c1p * c2p == 0.0, hue_sum, h_bar_p)

    t = (
        1.0
        - 0.17 * np.cos(np.radians(h_bar_p - 30.0))
        + 0.24 * np.cos(np.radians(2.0 * h_bar_p))
        + 0.32 * np.cos(np.radians(3.0 * h_bar_p + 6.0))
        - 0.20 * np.cos(np.radians(4.0 * h_bar_p - 63.0))
    )

    d_theta = 30.0 * np.exp(-(((h_bar_p - 275.0) / 25.0) ** 2))
    c_bar_p7 = c_bar_p**7
    r_c = 2.0 * np.sqrt(c_bar_p7 / (c_bar_p7 + _POW25_7))
    r_t = -np.sin(np.radians(2.0 * d_theta)) * r_c

    l_minus_50_sq = (l_bar_p - 50.0) ** 2
    s_l = 1.0 + (0.015 * l_minus_50_sq) / np.sqrt(20.0 + l_minus_50_sq)
    s_c = 1.0 + 0.045 * c_bar_p
    s_h = 1.0 + 0.015 * c_bar_p * t

    term_l = dl_p / s_l
    term_c = dc_p / s_c
    term_h = dh_big / s_h

    return np.sqrt(
        np.maximum(
            term_l * term_l
            + term_c * term_c
            + term_h * term_h
            + r_t * term_c * term_h,
            0.0,
        )
    )


# ---------------------------------------------------------------------------
# Image loading
# ---------------------------------------------------------------------------


@dataclass(frozen=True)
class LoadedImage:
    """A PNG decoded to 8-bit RGB, plus the facts we must not lose.

    WHY a dataclass: the alpha channel and the original mode are provenance.
    Silently dropping alpha would let a shader that writes a transparent frame
    pass against an opaque reference, so we keep it and check it separately.
    """

    path: Path
    rgb: np.ndarray  # (H, W, 3) uint8
    alpha: np.ndarray | None  # (H, W) uint8 or None
    mode: str
    width: int
    height: int


def load_image(path: str | Path) -> LoadedImage:
    """Load a PNG as 8-bit RGB, retaining alpha for a separate check.

    Args:
        path: filesystem path to the image.

    Returns:
        LoadedImage with the decoded RGB array and, if the source had one, alpha.

    Raises:
        FileNotFoundError: the path does not exist.
        ValueError: the file is not a readable image.
    """
    p = Path(path)
    if not p.is_file():
        raise FileNotFoundError(f"image not found: {p}")
    try:
        with Image.open(p) as im:
            im.load()
            mode = im.mode
            has_alpha = mode in ("RGBA", "LA", "PA") or (
                mode == "P" and "transparency" in im.info
            )
            rgba = im.convert("RGBA")
    except OSError as exc:  # Pillow raises OSError for unreadable data
        raise ValueError(f"cannot decode image {p}: {exc}") from exc

    arr = np.asarray(rgba, dtype=np.uint8)
    alpha = arr[..., 3].copy() if has_alpha else None
    return LoadedImage(
        path=p,
        rgb=np.ascontiguousarray(arr[..., :3]),
        alpha=alpha,
        mode=mode,
        width=int(arr.shape[1]),
        height=int(arr.shape[0]),
    )


# ---------------------------------------------------------------------------
# Comparison
# ---------------------------------------------------------------------------


@dataclass(frozen=True)
class Criteria:
    """The pass/fail rule.

    WHY two conditions and not one: the fraction test catches broad, subtle
    drift (a whole-look shift of half a delta E); the max test catches a small
    but catastrophic defect (one black square where the halation pass blew up).
    A fraction-only rule passes a single 20x20 hole in a 4K frame.
    """

    tolerance: float = 2.0
    min_fraction_within: float = 0.995
    max_delta_e: float = 5.0
    alpha_tolerance: int = 2

    def describe(self) -> str:
        return (
            f"dE <= {self.tolerance:.4f} for >= "
            f"{self.min_fraction_within * 100.0:.4f}% of pixels AND "
            f"max dE <= {self.max_delta_e:.4f}"
        )


@dataclass
class ComparisonResult:
    """Everything the harness needs to explain a pass or a fail."""

    metric: Metric
    tolerance: float
    min_fraction_within: float
    max_allowed: float
    pixels: int
    fraction_within: float
    percentile_99_5: float
    max_delta_e: float
    mean_delta_e: float
    median_delta_e: float
    worst_x: int
    worst_y: int
    criteria: Criteria
    alpha_max_delta: int | None = None
    failures: list[str] = field(default_factory=list)
    passed: bool = False
    delta_map: np.ndarray | None = None

    def to_json_dict(self) -> dict[str, Any]:
        """Return a deterministic, JSON-serialisable view of the result.

        WHY: CI needs a machine-readable record; dict ordering is fixed and
        floats are rounded so that two runs on the same inputs produce
        byte-identical files.
        """
        return {
            "schema": REPORT_SCHEMA,
            "tool_version": TOOL_VERSION,
            "metric": self.metric,
            "pixels": self.pixels,
            "tolerance_delta_e": round(self.tolerance, 6),
            "fraction_within_tolerance": round(self.fraction_within, 8),
            "min_fraction_within": round(self.min_fraction_within, 8),
            "percentile_99_5_delta_e": round(self.percentile_99_5, 6),
            "max_delta_e": round(self.max_delta_e, 6),
            "max_allowed_delta_e": round(self.max_allowed, 6),
            "mean_delta_e": round(self.mean_delta_e, 6),
            "median_delta_e": round(self.median_delta_e, 6),
            "worst_pixel": {"x": self.worst_x, "y": self.worst_y},
            "alpha_max_delta": self.alpha_max_delta,
            "failures": list(self.failures),
            "passed": self.passed,
        }


def compare_images(
    reference: LoadedImage,
    actual: LoadedImage,
    criteria: Criteria | None = None,
    metric: Metric = "ciede2000",
    keep_delta_map: bool = False,
) -> ComparisonResult:
    """Compare two loaded images in CIELAB and evaluate the pass criteria.

    WHY: this is the single place a pass/fail decision is made. Keeping it as a
    plain function over arrays (rather than only inside main()) is what lets the
    harness itself be tested - see the self-check in README.md.

    Args:
        reference: the committed golden image.
        actual: the freshly rendered image.
        criteria: the pass rule; defaults to Criteria().
        metric: "ciede2000" (default) or "cie76".
        keep_delta_map: when True the per-pixel delta array is kept on the result
            (used for the diff map). Off by default to avoid holding a large
            float array for callers that only want numbers.

    Returns:
        ComparisonResult. Its `passed` flag and `failures` list carry the verdict.

    Raises:
        ValueError: the images differ in size. We refuse rather than crop,
            because a silently cropped comparison can pass while the render is
            the wrong resolution - the most common way a golden harness lies.
    """
    crit = criteria or Criteria()

    if (reference.width, reference.height) != (actual.width, actual.height):
        raise ValueError(
            "image size mismatch: reference is "
            f"{reference.width}x{reference.height} but actual is "
            f"{actual.width}x{actual.height}. Refusing to crop or rescale - a "
            "size difference means the render is not the image under test. "
            "Re-capture the reference at the pipeline's real output size."
        )

    lab_ref = srgb_to_lab(reference.rgb)
    lab_act = srgb_to_lab(actual.rgb)

    if metric == "cie76":
        delta = delta_e_cie76(lab_ref, lab_act)
    elif metric == "ciede2000":
        delta = delta_e_ciede2000(lab_ref, lab_act)
    else:
        raise ValueError(f"unknown metric: {metric!r}")

    pixels = int(delta.size)
    within = delta <= crit.tolerance
    fraction_within = float(np.count_nonzero(within)) / float(pixels)

    # argmax returns the first maximum in row-major order: deterministic, so the
    # reported "worst pixel" is stable across runs and platforms.
    worst_flat = int(np.argmax(delta))
    worst_y, worst_x = divmod(worst_flat, delta.shape[1])

    result = ComparisonResult(
        metric=metric,
        tolerance=crit.tolerance,
        min_fraction_within=crit.min_fraction_within,
        max_allowed=crit.max_delta_e,
        pixels=pixels,
        fraction_within=fraction_within,
        percentile_99_5=float(np.percentile(delta, 99.5)),
        max_delta_e=float(delta.max()),
        mean_delta_e=float(delta.mean()),
        median_delta_e=float(np.median(delta)),
        worst_x=int(worst_x),
        worst_y=int(worst_y),
        criteria=crit,
        delta_map=delta if keep_delta_map else None,
    )

    if fraction_within < crit.min_fraction_within:
        failing_pixels = pixels - int(np.count_nonzero(within))
        result.failures.append(
            f"only {fraction_within * 100.0:.4f}% of pixels are within dE "
            f"{crit.tolerance:.4f}; {crit.min_fraction_within * 100.0:.4f}% "
            f"required ({failing_pixels} pixels over tolerance)"
        )
    if result.max_delta_e > crit.max_delta_e:
        result.failures.append(
            f"max dE {result.max_delta_e:.4f} exceeds the allowed "
            f"{crit.max_delta_e:.4f} at ({worst_x}, {worst_y})"
        )

    # Alpha is checked separately from colour: a frame that is correct in RGB
    # but wrong in coverage (a shader writing zero alpha) must not pass.
    if reference.alpha is not None and actual.alpha is not None:
        alpha_delta = int(
            np.abs(
                reference.alpha.astype(np.int16) - actual.alpha.astype(np.int16)
            ).max()
        )
        result.alpha_max_delta = alpha_delta
        if alpha_delta > crit.alpha_tolerance:
            result.failures.append(
                f"alpha channel differs by up to {alpha_delta}/255, tolerance is "
                f"{crit.alpha_tolerance}/255"
            )
    elif (reference.alpha is None) != (actual.alpha is None):
        result.failures.append(
            "one image has an alpha channel and the other does not; "
            "capture both through the same path"
        )

    result.passed = not result.failures
    return result


# ---------------------------------------------------------------------------
# Difference map
# ---------------------------------------------------------------------------


def write_diff_map(
    delta: np.ndarray,
    reference_rgb: np.ndarray,
    out_path: str | Path,
    tolerance: float = 2.0,
    scale: float | None = None,
) -> Path:
    """Write a PNG that shows WHERE the two images differ and by how much.

    WHY: a percentage and a maximum tell you that something broke; a map tells
    you which pass broke. The map is built on a dimmed greyscale of the
    reference so the viewer keeps spatial context, with failing pixels painted
    on a yellow -> orange -> red ramp. Pixels at or below tolerance stay grey,
    so anything coloured is a failure.

    Args:
        delta: (H, W) per-pixel delta E.
        reference_rgb: (H, W, 3) uint8 reference, used as the grey backdrop.
        out_path: destination PNG path.
        tolerance: delta E below or equal to this is left grey.
        scale: delta E that maps to full red. Defaults to max(2 * tolerance, 10)
            so the ramp is meaningful even when tolerance is small.

    Returns:
        The path written.
    """
    delta = np.asarray(delta, dtype=np.float64)
    height, width = delta.shape
    ramp_top = float(scale) if scale is not None else max(2.0 * tolerance, 10.0)
    if ramp_top <= tolerance:
        ramp_top = tolerance + 1e-6

    rgb = np.asarray(reference_rgb, dtype=np.float64)
    # Rec. 709 luma weights, applied to the gamma-encoded values: this is a
    # visualisation, not a measurement, so display-space luma is what we want.
    luma = 0.2126 * rgb[..., 0] + 0.7152 * rgb[..., 1] + 0.0722 * rgb[..., 2]
    backdrop = np.repeat((luma * 0.30)[..., None], 3, axis=-1)

    t = np.clip((delta - tolerance) / (ramp_top - tolerance), 0.0, 1.0)
    # Two-segment ramp: yellow (255,255,0) -> orange (255,128,0) -> red (255,0,0).
    hot = np.zeros((height, width, 3), dtype=np.float64)
    first = t <= 0.5
    second = ~first
    t1 = (t * 2.0)[..., None]
    t2 = ((t - 0.5) * 2.0)[..., None]
    hot[first] = np.array([255.0, 255.0, 0.0]) * (1.0 - t1[first]) + np.array(
        [255.0, 128.0, 0.0]
    ) * t1[first]
    hot[second] = np.array([255.0, 128.0, 0.0]) * (1.0 - t2[second]) + np.array(
        [255.0, 0.0, 0.0]
    ) * t2[second]

    mask = (delta > tolerance)[..., None]
    out = np.where(mask, hot, backdrop)
    out = np.clip(np.rint(out), 0, 255).astype(np.uint8)

    path = Path(out_path)
    path.parent.mkdir(parents=True, exist_ok=True)
    Image.fromarray(out, mode="RGB").save(path, format="PNG", optimize=True)
    return path


# ---------------------------------------------------------------------------
# CLI
# ---------------------------------------------------------------------------


def format_report(
    result: ComparisonResult, reference: LoadedImage, actual: LoadedImage
) -> str:
    """Render a deterministic, human-readable report.

    WHY fixed-width columns and 4 decimal places: the output is pasted into PRs
    and diffed between runs, so it must not wobble with float formatting.
    """
    within_ok = result.fraction_within >= result.min_fraction_within
    max_ok = result.max_delta_e <= result.max_allowed
    verdict = "PASS" if result.passed else "FAIL"

    lines = [
        "Sightline golden-image comparison",
        f"  reference      : {reference.path.name} "
        f"({reference.width}x{reference.height}, {reference.mode})",
        f"  actual         : {actual.path.name} "
        f"({actual.width}x{actual.height}, {actual.mode})",
        f"  metric         : {result.metric.upper()}",
        f"  pixels         : {result.pixels}",
        "",
        f"  tolerance      : dE <= {result.tolerance:.4f}",
        f"  within tol     : {result.fraction_within * 100.0:.4f}%"
        f"   (need >= {result.min_fraction_within * 100.0:.4f}%)"
        f"   {'ok' if within_ok else 'FAILED'}",
        f"  p99.5          : {result.percentile_99_5:.4f}",
        f"  max            : {result.max_delta_e:.4f}"
        f"   (need <= {result.max_allowed:.4f})"
        f"   {'ok' if max_ok else 'FAILED'}",
        f"  worst pixel    : x={result.worst_x}, y={result.worst_y}"
        f"   dE={result.max_delta_e:.4f}",
        f"  mean / median  : {result.mean_delta_e:.4f} / "
        f"{result.median_delta_e:.4f}",
    ]
    if result.alpha_max_delta is not None:
        lines.append(f"  alpha max dE   : {result.alpha_max_delta}/255")
    if result.failures:
        lines.append("")
        for failure in result.failures:
            lines.append(f"  FAIL: {failure}")
    lines.append("")
    lines.append(f"RESULT: {verdict}")
    return "\n".join(lines)


def build_parser() -> argparse.ArgumentParser:
    """Build the CLI parser (kept separate so it can be imported by tests)."""
    parser = argparse.ArgumentParser(
        prog="compare.py",
        description=(
            "Perceptual (CIELAB) comparison of two PNGs for Sightline's "
            "golden-image regression harness. Exits 0 on pass, 1 on fail, "
            "2 when the comparison could not be performed."
        ),
        formatter_class=argparse.ArgumentDefaultsHelpFormatter,
    )
    parser.add_argument("--reference", "-r", required=True, help="golden PNG")
    parser.add_argument("--actual", "-a", required=True, help="rendered PNG")
    parser.add_argument(
        "--metric",
        choices=("ciede2000", "cie76"),
        default="ciede2000",
        help="colour difference formula",
    )
    parser.add_argument(
        "--tolerance",
        type=float,
        default=2.0,
        help="delta E at or below which a pixel counts as unchanged",
    )
    parser.add_argument(
        "--min-fraction",
        type=float,
        default=0.995,
        help="required fraction of pixels within tolerance",
    )
    parser.add_argument(
        "--max-delta",
        type=float,
        default=5.0,
        help="largest single-pixel delta E allowed anywhere",
    )
    parser.add_argument(
        "--alpha-tolerance",
        type=int,
        default=2,
        help="largest alpha difference (in 0-255) allowed per pixel",
    )
    parser.add_argument("--diff", metavar="PNG", help="write a difference map here")
    parser.add_argument(
        "--diff-scale",
        type=float,
        default=None,
        help="delta E that maps to full red in the diff map",
    )
    parser.add_argument(
        "--json-out",
        metavar="PATH",
        help="write a machine-readable report (deterministic key order)",
    )
    parser.add_argument(
        "--quiet", action="store_true", help="print nothing but the verdict line"
    )
    parser.add_argument(
        "--version", action="version", version=f"compare.py {TOOL_VERSION}"
    )
    return parser


def main(argv: list[str] | None = None) -> int:
    """CLI entry point. Returns the process exit code (0 pass, 1 fail, 2 error)."""
    args = build_parser().parse_args(argv)
    criteria = Criteria(
        tolerance=args.tolerance,
        min_fraction_within=args.min_fraction,
        max_delta_e=args.max_delta,
        alpha_tolerance=args.alpha_tolerance,
    )

    try:
        reference = load_image(args.reference)
        actual = load_image(args.actual)
    except (FileNotFoundError, ValueError) as exc:
        print(f"ERROR: {exc}", file=sys.stderr)
        return 2

    if not 0.0 <= criteria.min_fraction_within <= 1.0:
        print("ERROR: --min-fraction must be within [0, 1]", file=sys.stderr)
        return 2

    need_map = bool(args.diff) or args.json_out is not None
    try:
        result = compare_images(
            reference, actual, criteria, args.metric, keep_delta_map=need_map
        )
    except ValueError as exc:
        print(f"ERROR: {exc}", file=sys.stderr)
        return 2

    if args.diff:
        assert result.delta_map is not None
        diff_path = write_diff_map(
            result.delta_map,
            reference.rgb,
            args.diff,
            tolerance=criteria.tolerance,
            scale=args.diff_scale,
        )
        if not args.quiet:
            print(f"diff map written to {diff_path}")

    if args.json_out:
        payload = result.to_json_dict()
        payload["reference"] = {
            "file": reference.path.name,
            "width": reference.width,
            "height": reference.height,
            "mode": reference.mode,
        }
        payload["actual"] = {
            "file": actual.path.name,
            "width": actual.width,
            "height": actual.height,
            "mode": actual.mode,
        }
        out = Path(args.json_out)
        out.parent.mkdir(parents=True, exist_ok=True)
        out.write_text(json.dumps(payload, indent=2, sort_keys=True) + "\n", "utf-8")

    if args.quiet:
        print("PASS" if result.passed else "FAIL")
    else:
        print(format_report(result, reference, actual))

    return 0 if result.passed else 1


if __name__ == "__main__":
    sys.exit(main())
