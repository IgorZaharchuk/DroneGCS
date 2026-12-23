#!/usr/bin/env python3
"""Read-only audit for VisDrone YOLO26 W8A8 calibration manifests.

The temporary intersection-only protocol uses exactly one source video:
300 calibration frames from 0..15 s and 300 held-out frames from 20..35 s.
The held-out manifest is required and checked for frame-ID and image-hash
overlap. This is a single-scene calibration, not a generalization claim.
"""
from __future__ import annotations

import argparse
import hashlib
import json
from collections import Counter
from pathlib import Path
from typing import Any

SCHEMA = "dronegcs.visdrone-calibration.v1"
MIXED_SOURCES = {"visdrone", "walksnail_uvc"}
INTERSECTION_SOURCE = "intersection_video"
INTERSECTION_PROFILE = "intersection-single-video-v1"
INTERSECTION_VIDEO_SHA256 = "5fde84dc63832eb28099b0ed3b690896479feca7ce43d69e339b5fe7c1ea3f42"
INTERSECTION_VIDEO_BYTES = 20549518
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


def _read_manifest(path: Path) -> tuple[dict[str, Any], bytes]:
    resolved = path.resolve(strict=True)
    raw = resolved.read_bytes()
    try:
        data = json.loads(raw)
    except (UnicodeDecodeError, json.JSONDecodeError) as error:
        raise ValueError(f"Invalid calibration manifest JSON: {error}") from error
    if not isinstance(data, dict) or data.get("schema") != SCHEMA:
        raise ValueError(f"Manifest schema must be {SCHEMA!r}")
    if data.get("preprocessing") != PREPROCESSING_PROFILE:
        raise ValueError("Manifest preprocessing does not exactly match runtime profile")
    if not isinstance(data.get("frames"), list):
        raise ValueError("Manifest frames must be a JSON array")
    return data, raw


def _audit_frames(manifest_path: Path, data: dict[str, Any], *, minimum_frames: int):
    from PIL import Image

    root = manifest_path.resolve(strict=True).parent
    frames = data["frames"]
    if len(frames) < minimum_frames:
        raise ValueError(f"Need at least {minimum_frames} frames; found {len(frames)}")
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
        fields = ("id", "image", "source", "session_id", "sha256")
        for field in fields:
            value = frame.get(field)
            if not isinstance(value, str) or not value.strip():
                raise ValueError(f"{prefix}.{field} must be a non-empty string")
        frame_id, relative = frame["id"], frame["image"]
        if frame_id in ids:
            raise ValueError(f"Duplicate frame id: {frame_id}")
        ids.add(frame_id)
        if Path(relative).is_absolute():
            raise ValueError(f"{prefix}.image must be relative to manifest")
        image_path = (root / relative).resolve(strict=True)
        if root not in image_path.parents:
            raise ValueError(f"{prefix}.image escapes manifest directory")
        if not image_path.is_file() or image_path.suffix.lower() not in IMAGE_EXTENSIONS:
            raise ValueError(f"{prefix}.image is not a supported image: {relative}")
        actual = sha256_file(image_path)
        if actual.lower() != frame["sha256"].lower():
            raise ValueError(f"{prefix}.sha256 mismatch for {relative}")
        if actual in digests:
            raise ValueError(f"Duplicate image bytes detected at {relative}")
        digests.add(actual)
        try:
            with Image.open(image_path) as image:
                image.verify()
            with Image.open(image_path) as image:
                width, height = image.size
                image.convert("RGB")
        except Exception as error:
            raise ValueError(f"{prefix}.image is corrupt: {relative}: {error}") from error
        if width < 32 or height < 32:
            raise ValueError(f"{prefix}.image is too small: {width}x{height}")
        sessions.add(f"{frame['source']}:{frame['session_id']}")
        source_counts[frame["source"]] += 1
        dimensions[f"{width}x{height}"] += 1
        audited.append({
            "id": frame_id, "image": relative, "source": frame["source"],
            "session_id": frame["session_id"], "sha256": actual,
            "width": width, "height": height,
            "timestamp_ms": frame.get("timestamp_ms"),
        })
    return audited, ids, digests, sessions, source_counts, dimensions


def load_and_audit_manifest(path: Path, *, minimum_frames: int = MINIMUM_FRAMES) -> dict[str, Any]:
    manifest_path = path.resolve(strict=True)
    manifest, raw = _read_manifest(manifest_path)
    audited, ids, digests, sessions, source_counts, dimensions = _audit_frames(
        manifest_path, manifest, minimum_frames=minimum_frames
    )
    profile = manifest.get("dataset_profile", "mixed-visdrone-camera-v1")
    if profile == INTERSECTION_PROFILE:
        if set(source_counts) != {INTERSECTION_SOURCE}:
            raise ValueError("Intersection calibration must contain only intersection_video frames")
        if len(sessions) != 1:
            raise ValueError("Intersection calibration must come from exactly one source video/session")
        video = manifest.get("source_video")
        segment = manifest.get("calibration_segment")
        heldout = manifest.get("held_out")
        if not isinstance(video, dict) or not isinstance(segment, dict) or not isinstance(heldout, dict):
            raise ValueError("Intersection manifest requires source_video, calibration_segment and held_out")
        if (video.get("id") != "testvideo-v1.mp4" or
            video.get("sha256") != INTERSECTION_VIDEO_SHA256 or
            video.get("bytes") != INTERSECTION_VIDEO_BYTES):
            raise ValueError("Unexpected intersection source video identity or checksum")
        if segment != {"start_ms": 0, "end_ms": 15000, "target_frames": 300, "sampling_fps": 20}:
            raise ValueError("Calibration segment must be exactly 0..15 seconds at 20 FPS")
        if len(audited) != 300:
            raise ValueError("Intersection calibration must contain exactly 300 frames")
        if [frame["timestamp_ms"] for frame in audited] != list(range(0, 15000, 50)):
            raise ValueError("Calibration frames must be sampled at 20 FPS across [0,15)s")
        heldout_path = (manifest_path.parent / str(heldout.get("manifest", ""))).resolve(strict=True)
        if manifest_path.parent not in heldout_path.parents:
            raise ValueError("Held-out manifest must remain inside the calibration bundle")
        heldout_data, heldout_raw = _read_manifest(heldout_path)
        heldout_frames, heldout_ids, heldout_digests, heldout_sessions, heldout_sources, _ = _audit_frames(
            heldout_path, heldout_data, minimum_frames=minimum_frames
        )
        if heldout_data.get("dataset_profile") != INTERSECTION_PROFILE:
            raise ValueError("Held-out manifest must use intersection-single-video-v1")
        if set(heldout_sources) != {INTERSECTION_SOURCE} or len(heldout_sessions) != 1:
            raise ValueError("Held-out set must come from the same single intersection video")
        if len(heldout_frames) != 300:
            raise ValueError("Held-out set must contain exactly 300 frames")
        if [frame["timestamp_ms"] for frame in heldout_frames] != list(range(20000, 35000, 50)):
            raise ValueError("Held-out frames must be sampled at 20 FPS across [20,35)s")
        if ids & heldout_ids or digests & heldout_digests:
            raise ValueError("Calibration and held-out frames overlap")
        heldout_segment = heldout_data.get("evaluation_segment")
        if heldout_segment != {"start_ms": 20000, "end_ms": 35000, "target_frames": 300, "sampling_fps": 20}:
            raise ValueError("Held-out segment must be exactly 20..35 seconds at 20 FPS")
        if heldout_data.get("source_video") != video:
            raise ValueError("Calibration and held-out manifests refer to different source videos")
        heldout_info = {
            "manifest": heldout.get("manifest"),
            "manifest_sha256": hashlib.sha256(heldout_raw).hexdigest(),
            "frame_count": len(heldout_frames),
            "segment": heldout_segment,
        }
    elif profile == "visdrone-vid-train-val-v1":
        if manifest.get("split") != "train":
            raise ValueError("Calibration manifest must use the official VisDrone-VID train split")
        sequence_ids = manifest.get("sequence_ids")
        if not isinstance(sequence_ids, list) or not sequence_ids:
            raise ValueError("VisDrone-VID manifest must list its source sequence IDs")
        if set(sequence_ids) != {frame["session_id"] for frame in audited}:
            raise ValueError("Manifest sequence list does not match sampled calibration sequences")
        if len(set(sequence_ids)) != len(sequence_ids):
            raise ValueError("Duplicate sequence ID in calibration manifest")
        heldout = manifest.get("held_out")
        if not isinstance(heldout, dict) or not heldout.get("manifest"):
            raise ValueError("VisDrone-VID calibration requires a held-out validation manifest")
        heldout_path = (manifest_path.parent / str(heldout["manifest"])).resolve(strict=True)
        if manifest_path.parent not in heldout_path.parents:
            raise ValueError("Held-out manifest must remain inside the calibration bundle")
        heldout_data, heldout_raw = _read_manifest(heldout_path)
        if heldout_data.get("dataset_profile") != profile or heldout_data.get("split") != "val":
            raise ValueError("Held-out manifest must use official VisDrone-VID val split")
        heldout_frames, heldout_ids, heldout_digests, heldout_sessions, _, _ = _audit_frames(
            heldout_path, heldout_data, minimum_frames=minimum_frames
        )
        heldout_sequence_ids = heldout_data.get("sequence_ids")
        if not isinstance(heldout_sequence_ids, list) or not heldout_sequence_ids:
            raise ValueError("Held-out manifest must list validation sequence IDs")
        if set(heldout_sequence_ids) != {frame["session_id"] for frame in heldout_frames}:
            raise ValueError("Held-out sequence list does not match sampled validation sequences")
        if set(sequence_ids) & set(heldout_sequence_ids):
            raise ValueError("Train/validation sequence leakage detected")
        if ids & heldout_ids or digests & heldout_digests:
            raise ValueError("Calibration and held-out image IDs/bytes overlap")
        for frame in manifest["frames"] + heldout_data["frames"]:
            annotation = frame.get("annotation")
            annotation_sha = frame.get("annotation_sha256")
            if not isinstance(annotation, str) or not isinstance(annotation_sha, str):
                raise ValueError("Every VisDrone-VID frame must reference its annotation file and SHA-256")
            annotation_path = (manifest_path.parent / annotation).resolve(strict=True)
            if manifest_path.parent not in annotation_path.parents or not annotation_path.is_file():
                raise ValueError("Annotation path escapes bundle or is not a file")
            if sha256_file(annotation_path) != annotation_sha:
                raise ValueError(f"Annotation SHA-256 mismatch: {annotation}")
            if not isinstance(frame.get("frame_index"), int):
                raise ValueError("Every VisDrone-VID frame must record its source frame index")
            if not isinstance(frame.get("objects"), list):
                raise ValueError("Every VisDrone-VID frame must retain source object annotations")
        heldout_info = {
            "manifest": heldout.get("manifest"),
            "manifest_sha256": hashlib.sha256(heldout_raw).hexdigest(),
            "frame_count": len(heldout_frames),
            "sequence_ids": sorted(heldout_sequence_ids),
            "sequence_count": len(heldout_sequence_ids),
            "class_object_counts": heldout_data.get("class_object_counts", {}),
            "segment": None,
        }
    elif profile == "mixed-visdrone-camera-v1":
        if set(source_counts) != MIXED_SOURCES:
            raise ValueError("Mixed calibration must include both VisDrone and real UVC/Walksnail frames")
        if len(sessions) < 2:
            raise ValueError("Mixed calibration must cover at least two distinct source sessions")
        heldout_info = None
    else:
        raise ValueError(f"Unsupported calibration dataset_profile: {profile!r}")

    return {
        "schema": SCHEMA, "dataset_profile": profile,
        "preprocessing": PREPROCESSING_PROFILE,
        "manifest_path": str(manifest_path),
        "manifest_sha256": hashlib.sha256(raw).hexdigest(),
        "frame_count": len(audited), "unique_image_count": len(digests),
        "session_count": len(sessions),
        "source_counts": dict(sorted(source_counts.items())),
        "dimensions": dict(sorted(dimensions.items())),
        "held_out": heldout_info,
        "source_video_sha256": (manifest.get("source_video") or {}).get("sha256"),
        "calibration_segment": manifest.get("calibration_segment"),
        "sequence_ids": manifest.get("sequence_ids", []),
        "sequence_count": manifest.get("sequence_count", len(manifest.get("sequence_ids", []))),
        "class_object_counts": manifest.get("class_object_counts", {}),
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
            parser.error("--json must not overwrite manifest or be written inside image tree")
        destination.parent.mkdir(parents=True, exist_ok=True)
        destination.write_text(rendered + "\n", encoding="utf-8")


if __name__ == "__main__":
    main()
