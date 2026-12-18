#!/usr/bin/env python3
"""Capture Sightline reference (golden) images from a device.

WHAT THIS IS
------------
The driver half of the golden-image harness. It does not render anything
itself: the render happens inside the app, on a real GL context, because a
golden image is only meaningful if it came out of the pipeline under test.

So this script is deliberately thin. It:

  1. hashes the input image and the recipe (provenance, see below),
  2. pushes both to the device,
  3. asks the app to render one case (an `am broadcast` to a receiver, or an
     instrumentation run - `--runner` selects which),
  4. pulls the resulting PNG and any JSON the app wrote alongside it,
  5. writes a sidecar JSON recording what produced that PNG.

WHY A SIDECAR AT ALL
--------------------
A golden image without provenance is a trap. Six months from now a test will
fail and nobody will be able to answer: was this reference rendered with the
current recipe, or with the recipe from before the LUT was re-baked? Was it
captured on the Adreno reference device or on someone's Mali phone with a
different half-float rounding? The sidecar answers all of that:

  * recipe hash   - so a reference captured from an edited recipe is detectable
  * input hash    - so a reference captured from a different test chart is detectable
  * device model  - because GPU float behaviour is not portable
  * GL renderer   - the driver string identifies the actual GPU implementation
  * timestamp     - for the change log

`compare.py` does not read the sidecar; it compares pixels. The sidecar is the
audit trail that makes a pass/fail meaningful, and the README states the rule
that a reference may only be regenerated when the change is intentional.

THE APP-SIDE CONTRACT (see README.md, "Device contract")
-------------------------------------------------------
This script expects the app to expose one entry point, described in the README
as a contract rather than shipped as Kotlin here, because the Kotlin side
belongs to the app module, not to `tools/goldenh/`.

USAGE
-----
    python capture_reference.py --list
    python capture_reference.py --list --json
    python capture_reference.py --input chart.png --recipe recipe.json \\
        --output refs/identity.png --serial R58M12345
    python capture_reference.py --input chart.png --recipe recipe.json \\
        --output refs/identity.png --dry-run      # prints the adb plan only

Exit codes: 0 success, 1 the device run failed, 2 bad input or configuration.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import shutil
import subprocess
import sys
from dataclasses import dataclass
from datetime import datetime, timezone
from pathlib import Path
from typing import Any, Sequence

TOOL_VERSION = "1.0.0"
MANIFEST_SCHEMA = "sightline.goldenh.manifest/v1"
SIDECAR_SCHEMA = "sightline.goldenh.sidecar/v1"

DEFAULT_MANIFEST = Path(__file__).resolve().parent / "manifest.json"
DEFAULT_REMOTE_DIR = "/data/local/tmp/sightline/golden"
DEFAULT_PACKAGE = "com.sightline"
DEFAULT_BROADCAST_ACTION = "com.sightline.goldenh.CAPTURE"
DEFAULT_INSTRUMENTATION = "com.sightline.test/androidx.test.runner.AndroidJUnitRunner"
DEFAULT_INSTRUMENTATION_CLASS = "com.sightline.goldenh.GoldenCaptureTest"


# ---------------------------------------------------------------------------
# Hashing
# ---------------------------------------------------------------------------


def sha256_file(path: str | Path) -> str:
    """Return the SHA-256 of a file's bytes, read in chunks.

    WHY: the input hash must be over the exact bytes the device rendered, not
    over a decoded and re-encoded image, so that a chart edited and re-saved
    (even to visually identical pixels) is still detected.

    Args:
        path: file to hash.

    Returns:
        Lowercase hex digest.
    """
    digest = hashlib.sha256()
    with open(path, "rb") as handle:
        for chunk in iter(lambda: handle.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def canonical_json(data: Any) -> str:
    """Serialise a value to canonical JSON: sorted keys, no insignificant space.

    WHY: a recipe hash is only useful if two people editing the same recipe get
    the same hash. Key order and whitespace must therefore be normalised away
    before hashing.
    """
    return json.dumps(
        data, sort_keys=True, separators=(",", ":"), ensure_ascii=False
    )


def recipe_hash(recipe: Any) -> str:
    """SHA-256 of a recipe's canonical JSON form.

    Args:
        recipe: the parsed recipe object.

    Returns:
        Lowercase hex digest; identical for any formatting of the same object.
    """
    return hashlib.sha256(canonical_json(recipe).encode("utf-8")).hexdigest()


def utc_now_iso() -> str:
    """Current UTC time as an ISO-8601 string with a `Z` suffix, second precision.

    WHY second precision: the sidecar is meant to be diffable in review, and
    sub-second noise adds nothing to provenance.
    """
    return (
        datetime.now(timezone.utc)
        .isoformat(timespec="seconds")
        .replace("+00:00", "Z")
    )


# ---------------------------------------------------------------------------
# adb plumbing
# ---------------------------------------------------------------------------


@dataclass
class AdbPlan:
    """The exact command sequence the driver will run.

    WHY a data structure: `--dry-run` prints it, and a reviewer can read the
    whole interaction without running anything on hardware.
    """

    commands: list[list[str]]
    remote_input: str
    remote_recipe: str
    remote_output: str
    remote_sidecar: str
    local_output: Path
    local_sidecar: Path


class AdbError(RuntimeError):
    """Raised when an adb command exits non-zero."""


def run_command(command: Sequence[str], timeout: float) -> str:
    """Run a command and return its stdout, raising on failure.

    WHY a timeout on every call: `adb shell am broadcast` can hang forever if
    the receiver never answers, and a hung CI job is worse than a failed one.

    Args:
        command: argv list.
        timeout: seconds before the process is killed.

    Returns:
        Captured stdout, decoded with replacement for stray bytes.
    """
    try:
        completed = subprocess.run(
            list(command),
            capture_output=True,
            timeout=timeout,
            check=False,
            text=True,
            errors="replace",
        )
    except subprocess.TimeoutExpired as exc:
        raise AdbError(
            f"timed out after {timeout:.0f}s: {' '.join(command)}"
        ) from exc
    except FileNotFoundError as exc:
        raise AdbError(
            f"executable not found: {command[0]}. Is the Android SDK platform-tools "
            "on PATH?"
        ) from exc
    if completed.returncode != 0:
        stderr = (completed.stderr or "").strip()
        stdout = (completed.stdout or "").strip()
        raise AdbError(
            f"command failed ({completed.returncode}): {' '.join(command)}\n"
            f"  stdout: {stdout[:800]}\n  stderr: {stderr[:800]}"
        )
    return completed.stdout


def adb_base(serial: str | None) -> list[str]:
    """Return the adb argv prefix, targeting `serial` when one is given.

    WHY: a harness machine often has an emulator and a reference device
    attached; picking the wrong one silently produces a valid-looking reference
    from the wrong GPU.
    """
    base = ["adb"]
    if serial:
        base += ["-s", serial]
    return base


def query_device_properties(
    serial: str | None, timeout: float
) -> dict[str, str]:
    """Read the device model, API level and GL renderer string over adb.

    WHY these three: the model names the hardware, the API level narrows the
    driver stack, and the GL renderer string is the identity of the GPU
    implementation whose float behaviour the reference is pinned to. The GL
    renderer is scraped from SurfaceFlinger because that is the one place the
    platform reports the live EGL driver string without launching an app.

    Args:
        serial: device serial, or None for adb's default device.
        timeout: per-command timeout in seconds.

    Returns:
        Dict with "model", "sdk" and "gl_renderer"; values are "unknown" when
        a probe returns nothing. Probing never raises: a reference captured
        with an unknown renderer is still better than no reference, and the
        sidecar records the gap honestly.
    """
    base = adb_base(serial)
    props = {
        "model": "unknown",
        "sdk": "unknown",
        "gl_renderer": "unknown",
    }
    try:
        model = run_command(
            base + ["shell", "getprop", "ro.product.model"], timeout
        ).strip()
        if model:
            props["model"] = model
        sdk = run_command(
            base + ["shell", "getprop", "ro.build.version.sdk"], timeout
        ).strip()
        if sdk:
            props["sdk"] = sdk
    except AdbError:
        pass

    # SurfaceFlinger prints the live GLES driver string, e.g.
    # "GLES: Qualcomm, Adreno (TM) 740, OpenGL ES 3.2 ...".
    for probe in (
        ["shell", "dumpsys", "SurfaceFlinger"],
        ["shell", "dumpsys", "SurfaceFlinger", "--display-id", "internal"],
    ):
        try:
            text = run_command(base + probe, timeout)
        except AdbError:
            continue
        for line in text.splitlines():
            stripped = line.strip()
            if "GLES:" in stripped:
                props["gl_renderer"] = stripped.split("GLES:", 1)[1].strip()
                return props
    return props


def build_plan(
    *,
    serial: str | None,
    input_path: Path,
    recipe_path: Path,
    output_path: Path,
    sidecar_path: Path,
    runner: str,
    remote_dir: str,
    case_id: str,
    width: int,
    height: int,
    package: str,
    broadcast_action: str,
    instrumentation: str,
    instrumentation_class: str,
    timeout: float,
) -> AdbPlan:
    """Assemble the full adb command sequence for one capture.

    WHY separate from execution: `--dry-run` prints exactly this plan, so the
    contract with the app can be reviewed and debugged without hardware.

    Returns:
        AdbPlan holding every command, in order.
    """
    base = adb_base(serial)
    remote_input = f"{remote_dir}/input.png"
    remote_recipe = f"{remote_dir}/recipe.json"
    remote_output = f"{remote_dir}/capture.png"
    remote_sidecar = f"{remote_dir}/capture.json"

    commands: list[list[str]] = [
        base + ["shell", "mkdir", "-p", remote_dir],
        base + ["push", str(input_path), remote_input],
        base + ["push", str(recipe_path), remote_recipe],
    ]

    if runner == "broadcast":
        commands.append(
            base
            + [
                "shell",
                "am",
                "broadcast",
                "-a",
                broadcast_action,
                "-n",
                f"{package}/.goldenh.GoldenCaptureReceiver",
                "--es",
                "input",
                remote_input,
                "--es",
                "recipe",
                remote_recipe,
                "--es",
                "output",
                remote_output,
                "--es",
                "sidecar",
                remote_sidecar,
                "--es",
                "case_id",
                case_id,
                "--ei",
                "width",
                str(width),
                "--ei",
                "height",
                str(height),
                "--ez",
                "wait",
                "true",
            ]
        )
    elif runner == "instrument":
        commands.append(
            base
            + [
                "shell",
                "am",
                "instrument",
                "-w",
                "-e",
                "class",
                instrumentation_class,
                "-e",
                "input",
                remote_input,
                "-e",
                "recipe",
                remote_recipe,
                "-e",
                "output",
                remote_output,
                "-e",
                "sidecar",
                remote_sidecar,
                "-e",
                "case_id",
                case_id,
                "-e",
                "width",
                str(width),
                "-e",
                "height",
                str(height),
                instrumentation,
            ]
        )
    else:
        raise ValueError(f"unknown runner: {runner!r}")

    commands += [
        base + ["pull", remote_output, str(output_path)],
        # The device-side JSON is optional; a failure here is tolerated by the
        # caller, which falls back to values probed over adb.
        base + ["pull", remote_sidecar, str(sidecar_path)],
    ]

    return AdbPlan(
        commands=commands,
        remote_input=remote_input,
        remote_recipe=remote_recipe,
        remote_output=remote_output,
        remote_sidecar=remote_sidecar,
        local_output=output_path,
        local_sidecar=sidecar_path,
    )


def format_plan(plan: AdbPlan) -> str:
    """Render an AdbPlan as shell lines for `--dry-run` output."""
    return "\n".join("  " + " ".join(cmd) for cmd in plan.commands)


# ---------------------------------------------------------------------------
# Manifest
# ---------------------------------------------------------------------------


def load_manifest(path: str | Path) -> dict[str, Any]:
    """Load and minimally validate the case manifest.

    Args:
        path: path to manifest.json.

    Returns:
        The parsed manifest.

    Raises:
        ValueError: the file is not JSON, has the wrong schema, or a case lacks
            the fields the harness needs.
    """
    p = Path(path)
    if not p.is_file():
        raise ValueError(f"manifest not found: {p}")
    try:
        manifest = json.loads(p.read_text("utf-8"))
    except json.JSONDecodeError as exc:
        raise ValueError(f"manifest is not valid JSON: {exc}") from exc

    if manifest.get("schema") != MANIFEST_SCHEMA:
        raise ValueError(
            f"manifest schema is {manifest.get('schema')!r}, expected "
            f"{MANIFEST_SCHEMA!r}"
        )
    cases = manifest.get("cases")
    if not isinstance(cases, list) or not cases:
        raise ValueError("manifest has no 'cases' array")
    seen: set[str] = set()
    for case in cases:
        for field in ("id", "input", "recipe", "reference"):
            if field not in case:
                raise ValueError(f"case {case.get('id')!r} is missing {field!r}")
        if case["id"] in seen:
            raise ValueError(f"duplicate case id: {case['id']!r}")
        seen.add(case["id"])
    return manifest


def case_criteria(manifest: dict[str, Any], case: dict[str, Any]) -> dict[str, Any]:
    """Merge a case's criteria over the manifest defaults.

    WHY per-case overrides: a stochastic pass (grain) is inherently more
    device-sensitive than a deterministic one (exposure), and pretending
    otherwise produces a flaky suite that people learn to ignore.
    """
    merged = dict(manifest.get("default_criteria", {}))
    merged.update(case.get("criteria", {}))
    return merged


def list_cases(manifest: dict[str, Any], as_json: bool) -> str:
    """Format the manifest's cases for `--list`.

    Args:
        manifest: parsed manifest.
        as_json: when True emit JSON instead of a table.

    Returns:
        A deterministic string (no timestamps, no dict-order dependence).
    """
    cases = manifest["cases"]
    if as_json:
        payload = {
            "schema": manifest.get("schema"),
            "version": manifest.get("version"),
            "case_count": len(cases),
            "cases": [
                {
                    "id": case["id"],
                    "description": case.get("description", ""),
                    "input": case["input"],
                    "recipe": case["recipe"],
                    "reference": case["reference"],
                    "sidecar": case.get("sidecar"),
                    "criteria": case_criteria(manifest, case),
                }
                for case in cases
            ],
        }
        return json.dumps(payload, indent=2, sort_keys=True)

    id_width = max(len(c["id"]) for c in cases)
    lines = [
        f"Sightline golden reference cases ({len(cases)})",
        f"  manifest schema : {manifest.get('schema')} v{manifest.get('version')}",
        "",
    ]
    for index, case in enumerate(cases, start=1):
        crit = case_criteria(manifest, case)
        lines.append(f"  {index:2d}. {case['id'].ljust(id_width)}  {case.get('description','')}")
        lines.append(
            f"      input     : {case['input']}"
        )
        lines.append(f"      reference : {case['reference']}")
        lines.append(
            "      criteria  : dE<={:.4f} for >={:.4f}% of pixels, max dE<={:.4f} ({})".format(
                float(crit.get("tolerance_delta_e", 2.0)),
                float(crit.get("min_fraction_within", 0.995)) * 100.0,
                float(crit.get("max_delta_e", 5.0)),
                crit.get("metric", "ciede2000"),
            )
        )
    return "\n".join(lines)


# ---------------------------------------------------------------------------
# Sidecar
# ---------------------------------------------------------------------------


def build_sidecar(
    *,
    input_path: Path,
    recipe_path: Path,
    recipe: Any,
    output_path: Path,
    output_size: tuple[int, int] | None,
    device: dict[str, str],
    plan: AdbPlan,
    runner: str,
    case_id: str | None,
    device_sidecar: dict[str, Any] | None,
    dry_run: bool,
) -> dict[str, Any]:
    """Assemble the provenance record that ships beside a reference image.

    WHY device-reported values win: if the app's own GL context reported the
    renderer string, that is the context the image actually came from. Values
    probed over adb are the fallback for when the app wrote no JSON.

    Args:
        input_path: local input image that was pushed.
        recipe_path: local recipe file that was pushed.
        recipe: parsed recipe object.
        output_path: local path the PNG was pulled to.
        output_size: (width, height) of the pulled PNG, or None if unknown.
        device: dict from `query_device_properties` or CLI overrides.
        plan: the executed plan.
        runner: "broadcast" or "instrument".
        case_id: manifest case id, when the caller supplied one.
        device_sidecar: JSON the app wrote on device, if any.
        dry_run: True when nothing was executed.

    Returns:
        A JSON-serialisable dict, sorted by key on write.
    """
    reported = device_sidecar or {}
    gl_renderer = str(
        reported.get("gl_renderer") or device.get("gl_renderer") or "unknown"
    )
    model = str(reported.get("model") or device.get("model") or "unknown")

    image: dict[str, Any] = {
        "file": output_path.name,
        "present": output_path.is_file(),
    }
    if output_path.is_file():
        image["sha256"] = sha256_file(output_path)
        image["bytes"] = output_path.stat().st_size
    if output_size is not None:
        image["width"], image["height"] = output_size

    return {
        "schema": SIDECAR_SCHEMA,
        "tool": {"name": "capture_reference.py", "version": TOOL_VERSION},
        "case_id": case_id,
        "captured_utc": utc_now_iso(),
        "dry_run": dry_run,
        "image": image,
        "input": {
            "file": input_path.name,
            "sha256": sha256_file(input_path),
            "bytes": input_path.stat().st_size,
        },
        "recipe": {
            "file": recipe_path.name,
            "canonical_sha256": recipe_hash(recipe),
            "file_sha256": sha256_file(recipe_path),
        },
        "device": {
            "serial": device.get("serial", "default"),
            "model": model,
            "sdk": str(reported.get("sdk") or device.get("sdk") or "unknown"),
            "gl_renderer": gl_renderer,
        },
        "capture": {
            "runner": runner,
            "remote_output": plan.remote_output,
            "remote_sidecar": plan.remote_sidecar,
            "device_sidecar_used": bool(reported),
            "command": plan.commands[3] if len(plan.commands) > 3 else [],
        },
    }


# ---------------------------------------------------------------------------
# CLI
# ---------------------------------------------------------------------------


def build_parser() -> argparse.ArgumentParser:
    """Build the CLI parser."""
    parser = argparse.ArgumentParser(
        prog="capture_reference.py",
        description=(
            "Render one Sightline reference image on a device through the app's "
            "GL pipeline, pull the PNG, and write a provenance sidecar. This "
            "script never renders pixels itself."
        ),
        formatter_class=argparse.ArgumentDefaultsHelpFormatter,
    )
    parser.add_argument(
        "--list",
        action="store_true",
        help="list the reference cases in the manifest and exit",
    )
    parser.add_argument(
        "--manifest", default=str(DEFAULT_MANIFEST), help="path to manifest.json"
    )
    parser.add_argument(
        "--json", action="store_true", help="with --list, emit JSON instead of a table"
    )
    parser.add_argument("--input", help="input image to push to the device")
    parser.add_argument("--recipe", help="recipe JSON to push to the device")
    parser.add_argument("--output", help="local path for the pulled reference PNG")
    parser.add_argument(
        "--case-id", help="manifest case id, recorded in the sidecar"
    )
    parser.add_argument(
        "--sidecar",
        help="local path for the provenance JSON (default: <output>.sidecar.json)",
    )
    parser.add_argument(
        "--runner",
        choices=("broadcast", "instrument"),
        default="broadcast",
        help="how the app is asked to render",
    )
    parser.add_argument("--serial", help="adb device serial (default: adb's only device)")
    parser.add_argument(
        "--device-model",
        help="override the probed device model (e.g. when capturing on a desktop "
        "GL context)",
    )
    parser.add_argument(
        "--gl-renderer",
        help="override the probed GL renderer string",
    )
    parser.add_argument(
        "--remote-dir", default=DEFAULT_REMOTE_DIR, help="scratch directory on device"
    )
    parser.add_argument("--package", default=DEFAULT_PACKAGE, help="app package id")
    parser.add_argument(
        "--broadcast-action", default=DEFAULT_BROADCAST_ACTION, help="capture action"
    )
    parser.add_argument(
        "--instrumentation",
        default=DEFAULT_INSTRUMENTATION,
        help="test package/runner for --runner instrument",
    )
    parser.add_argument(
        "--instrumentation-class",
        default=DEFAULT_INSTRUMENTATION_CLASS,
        help="instrumentation entry point class",
    )
    parser.add_argument(
        "--timeout",
        type=float,
        default=120.0,
        help="per-command adb timeout in seconds",
    )
    parser.add_argument(
        "--dry-run",
        action="store_true",
        help="print the adb commands and the sidecar that would be written, "
        "without touching a device",
    )
    parser.add_argument(
        "--version", action="version", version=f"capture_reference.py {TOOL_VERSION}"
    )
    return parser


def main(argv: list[str] | None = None) -> int:
    """CLI entry point. Returns 0 on success, 1 on a device failure, 2 on misuse."""
    args = build_parser().parse_args(argv)

    try:
        manifest = load_manifest(args.manifest)
    except ValueError as exc:
        print(f"ERROR: {exc}", file=sys.stderr)
        return 2

    if args.list:
        print(list_cases(manifest, args.json))
        return 0

    missing = [
        flag
        for flag, value in (
            ("--input", args.input),
            ("--recipe", args.recipe),
            ("--output", args.output),
        )
        if not value
    ]
    if missing:
        print(
            f"ERROR: missing required {', '.join(missing)}. "
            "Run with --list to see the cases, or --help for usage.",
            file=sys.stderr,
        )
        return 2

    input_path = Path(args.input)
    recipe_path = Path(args.recipe)
    output_path = Path(args.output)
    sidecar_path = (
        Path(args.sidecar) if args.sidecar else output_path.with_suffix(".sidecar.json")
    )

    if not input_path.is_file():
        print(f"ERROR: input image not found: {input_path}", file=sys.stderr)
        return 2
    if not recipe_path.is_file():
        print(f"ERROR: recipe not found: {recipe_path}", file=sys.stderr)
        return 2
    try:
        recipe = json.loads(recipe_path.read_text("utf-8"))
    except json.JSONDecodeError as exc:
        print(f"ERROR: recipe is not valid JSON: {exc}", file=sys.stderr)
        return 2

    # The render size comes from the recipe, because the reference must be
    # captured at the pipeline's real output size, not at whatever the input
    # image happens to be.
    size = recipe.get("size", {}) if isinstance(recipe, dict) else {}
    width = int(size.get("width", 0) or 0)
    height = int(size.get("height", 0) or 0)

    try:
        plan = build_plan(
            serial=args.serial,
            input_path=input_path,
            recipe_path=recipe_path,
            output_path=output_path,
            sidecar_path=sidecar_path,
            runner=args.runner,
            remote_dir=args.remote_dir,
            case_id=args.case_id or output_path.stem,
            width=width,
            height=height,
            package=args.package,
            broadcast_action=args.broadcast_action,
            instrumentation=args.instrumentation,
            instrumentation_class=args.instrumentation_class,
            timeout=args.timeout,
        )
    except ValueError as exc:
        print(f"ERROR: {exc}", file=sys.stderr)
        return 2

    if args.dry_run:
        device = {
            "serial": args.serial or "default",
            "model": args.device_model or "unknown",
            "sdk": "unknown",
            "gl_renderer": args.gl_renderer or "unknown",
        }
        sidecar = build_sidecar(
            input_path=input_path,
            recipe_path=recipe_path,
            recipe=recipe,
            output_path=output_path,
            output_size=(width, height) if width and height else None,
            device=device,
            plan=plan,
            runner=args.runner,
            case_id=args.case_id or output_path.stem,
            device_sidecar=None,
            dry_run=True,
        )
        print("DRY RUN - no device contact. Commands that would run:")
        print(format_plan(plan))
        print("\nSidecar that would be written:")
        print(json.dumps(sidecar, indent=2, sort_keys=True))
        return 0

    if shutil.which("adb") is None:
        print(
            "ERROR: adb not found on PATH. Install Android platform-tools, or use "
            "--dry-run to inspect the plan without a device.",
            file=sys.stderr,
        )
        return 2

    output_path.parent.mkdir(parents=True, exist_ok=True)
    sidecar_path.parent.mkdir(parents=True, exist_ok=True)

    device = query_device_properties(args.serial, args.timeout)
    device["serial"] = args.serial or "default"
    if args.device_model:
        device["model"] = args.device_model
    if args.gl_renderer:
        device["gl_renderer"] = args.gl_renderer

    device_sidecar: dict[str, Any] | None = None
    try:
        # Everything except the two pulls must succeed; a missing device-side
        # JSON is expected when the app does not write one, so it is tolerated.
        for command in plan.commands[:-2]:
            run_command(command, args.timeout)
        run_command(plan.commands[-2], args.timeout)  # pull the PNG
    except AdbError as exc:
        print(f"ERROR: capture failed: {exc}", file=sys.stderr)
        return 1

    try:
        run_command(plan.commands[-1], args.timeout)
        device_sidecar = json.loads(plan.local_sidecar.read_text("utf-8"))
    except (AdbError, json.JSONDecodeError, OSError):
        device_sidecar = None

    if not output_path.is_file():
        print(f"ERROR: adb pull reported success but {output_path} is missing", file=sys.stderr)
        return 1

    output_size: tuple[int, int] | None = None
    try:
        from PIL import Image  # local import: only needed for the size check

        with Image.open(output_path) as im:
            output_size = (int(im.width), int(im.height))
    except Exception:  # noqa: BLE001 - a size probe must never fail the capture
        output_size = None

    if output_size and (width, height) != output_size:
        print(
            f"WARNING: recipe asked for {width}x{height} but the pulled image is "
            f"{output_size[0]}x{output_size[1]}. compare.py will refuse to compare "
            "a reference against a differently sized render.",
            file=sys.stderr,
        )

    sidecar = build_sidecar(
        input_path=input_path,
        recipe_path=recipe_path,
        recipe=recipe,
        output_path=output_path,
        output_size=output_size,
        device=device,
        plan=plan,
        runner=args.runner,
        case_id=args.case_id or output_path.stem,
        device_sidecar=device_sidecar,
        dry_run=False,
    )
    sidecar_path.write_text(
        json.dumps(sidecar, indent=2, sort_keys=True) + "\n", "utf-8"
    )

    print(f"captured {output_path}")
    print(f"  recipe hash : {sidecar['recipe']['canonical_sha256']}")
    print(f"  input hash  : {sidecar['input']['sha256']}")
    print(f"  device      : {sidecar['device']['model']}")
    print(f"  gl renderer : {sidecar['device']['gl_renderer']}")
    print(f"  sidecar     : {sidecar_path}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
