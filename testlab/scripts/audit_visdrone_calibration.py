#!/usr/bin/env python3
"""Read-only audit for representative VisDrone YOLO26 W8A8 calibration frames.

Manifest schema:
{
  "schema": "dronegcs.visdrone-calibration.v1",
  "frames": [{
    "id": "stable-frame-id",
    "image": "frames/frame-0001.jpg",
    "source": "visdrone" | "walksnail_uvc",
    "session_id": "source-video-or-capture-session",
    "sha256": "<sha256 of image bytes>"
  }]
}

Paths are relative to the manifest. The audit never modifies images or manifest.
"""
from __future__ import annotations

import argparse
import hashlib
import json
from collections import Counter
from pathlib import Path
from typing import Any

SCHEMA = "dronegcs.visdrone-calibration.v1"
ALLOWED_SOURCES = {"visdrone", "walksnail_uvc"}
MINIMUM_FRAMES = 300
IMAGE_EXTENSIONS = {".jpg", ".jpeg", ".png", ".webp"}
PREPROCESSING_PROFILE = {
    "id": "dronegcs.bottom-center-square-rgb1024.v1",
    "crop": "bottom-centred square",
    "resize": "bilinear half-pixel",
    "size": 1024,
    "normalization": "RGB float32 [0,1]",
}


def sha256_file(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def load_and_audit_manifest(path: Path, *, minimum_frames: int = MINIMUM_FRAMES) -> dict[str, Any]:
    manifest_path = path.resolve(strict=True)
    raw = manifest_path.read_bytes()
    try:
        manifest = json.loads(raw)
    except (UnicodeDecodeError, json.JSONDecodeError) as error:
        raise ValueError(f"Invalid calibration manifest JSON: {error}") from error
    if not isinstance(manifest, dict) or manifest.get("schema") != SCHEMA:
        raise ValueError(f"Manifest schema must be {SCHEMA!r}")
    if manifest.get("preprocessing") != PREPROCESSING_PROFILE:
        raise ValueError(
            "Manifest preprocessing must exactly match the runtime profile: "
            + json.dumps(PREPROCESSING_PROFILE, sort_keys=True)
        )
    frames = manifest.get("frames")
    if not isinstance(frames, list):
        raise ValueError("Manifest frames must be a JSON array")
    if len(frames) < minimum_frames:
        raise ValueError(f"Need at least {minimum_frames} calibration frames; found {len(frames)}")

    try:
        from PIL import Image
    except ImportError as error:
        raise RuntimeError("Pillow is required to audit calibration images") from error

    root = manifest_path.parent
    ids: set[str] = set()
    digests: set[str] = set()
    sessions: set[str] = set()
    source_counts: Counter[str] = Counter()
    dimensions: Counter[str] = Counter()
    audited: list[dict[str, Any]] = []

    for index, frame in enumerate(frames):
        prefix = f"frames[{index}]"
        if not isinstance(frame, dict):
            raise ValueError(f"{prefix} must be an object")
        frame_id = frame.get("id")
        source = frame.get("source")
        session_id = frame.get("session_id")
        relative = frame.get("image")
        expected_digest = frame.get("sha256")
        for field, value in (("id", frame_id), ("source", source), ("session_id", session_id),
                             ("image", relative), ("sha256", expected_digest)):
            if not isinstance(value, str) or not value.strip():
                raise ValueError(f"{prefix}.{field} must be a non-empty string")
        if frame_id in ids:
            raise ValueError(f"Duplicate frame id: {frame_id}")
        ids.add(frame_id)
        if source not in ALLOWED_SOURCES:
            raise ValueError(f"{prefix}.source must be one of {sorted(ALLOWED_SOURCES)}")
        if Path(relative).is_absolute():
            raise ValueError(f"{prefix}.image must be relative to the manifest")
        image_path = (root / relative).resolve(strict=True)
        if root not in image_path.parents:
            raise ValueError(f"{prefix}.image escapes the manifest directory")
        if not image_path.is_file() or image_path.suffix.lower() not in IMAGE_EXTENSIONS:
            raise ValueError(f"{prefix}.image is not a supported image file: {relative}")
        actual_digest = sha256_file(image_path)
        if actual_digest.lower() != expected_digest.lower():
            raise ValueError(f"{prefix}.sha256 mismatch for {relative}")
        if actual_digest in digests:
            raise ValueError(f"Duplicate image bytes detected at {relative}")
        digests.add(actual_digest)
        try:
            with Image.open(image_path) as image:
                image.verify()
            with Image.open(image_path) as image:
                width, height = image.size
                image.convert("RGB")
        except Exception as error:
            raise ValueError(f"{prefix}.image is corrupt or unreadable: {relative}: {error}") from error
        if width < 32 or height < 32:
            raise ValueError(f"{prefix}.image is too small: {width}x{height}")
        sessions.add(f"{source}:{session_id}")
        source_counts[source] += 1
        dimensions[f"{width}x{height}"] += 1
        audited.append({
            "id": frame_id,
            "image": relative,
            "source": source,
            "session_id": session_id,
            "sha256": actual_digest,
            "width": width,
            "height": height,
        })

    missing_sources = ALLOWED_SOURCES - set(source_counts)
    if missing_sources:
        raise ValueError(f"Calibration set must include both VisDrone and real UVC/Walksnail frames; missing {sorted(missing_sources)}")
    if len(sessions) < 2:
        raise ValueError("Calibration set must cover at least two distinct source sessions")
    return {
        "schema": SCHEMA,
        "preprocessing": PREPROCESSING_PROFILE,
        "manifest_path": str(manifest_path),
        "manifest_sha256": hashlib.sha256(raw).hexdigest(),
        "frame_count": len(audited),
        "unique_image_count": len(digests),
        "session_count": len(sessions),
        "source_counts": dict(sorted(source_counts.items())),
        "dimensions": dict(sorted(dimensions.items())),
        "frames": audited,
    }


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--manifest", type=Path, required=True)
    parser.add_argument("--minimum-frames", type=int, default=MINIMUM_FRAMES)
    parser.add_argument("--json", type=Path)
    args = parser.parse_args()
    if args.minimum_frames < MINIMUM_FRAMES:
        parser.error(f"--minimum-frames cannot be lower than {MINIMUM_FRAMES}")
    report = load_and_audit_manifest(args.manifest, minimum_frames=args.minimum_frames)
    rendered = json.dumps(report, ensure_ascii=False, indent=2)
    print(rendered)
    if args.json:
        destination = args.json.resolve()
        if destination == args.manifest.resolve() or args.manifest.resolve().parent in destination.parents:
            parser.error("--json must not overwrite the manifest or be written inside its image tree")
        destination.parent.mkdir(parents=True, exist_ok=True)
        destination.write_text(rendered + "\\n", encoding="utf-8")


if __name__ == "__main__":
    main()
