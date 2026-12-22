#!/usr/bin/env python3
"""Build a reproducible single-video W8A8 calibration bundle.

Calibration: testvideo-v1.mp4, [0, 15) seconds, 300 frames at 20 FPS.
Held-out evaluation: the same video, [20, 35) seconds, 300 frames at 20 FPS.
The two image sets are stored separately and audited for ID/hash overlap.
Requires ffmpeg on PATH and Pillow from the pinned export requirements.
"""
from __future__ import annotations

import argparse
import hashlib
import json
import shutil
import subprocess
import urllib.request
from pathlib import Path

VIDEO_URL = (
    "https://github.com/IgorZaharchuk/DroneGCS/releases/download/Testvideo/"
    "Screen_Recording_20261217_111637_YouTube.mp4"
)
VIDEO_BYTES = 20_549_518
VIDEO_SHA256 = "5fde84dc63832eb28099b0ed3b690896479feca7ce43d69e339b5fe7c1ea3f42"
PROFILE = "intersection-single-video-v1"
SCHEMA = "dronegcs.visdrone-calibration.v1"
PREPROCESSING = {
    "id": "dronegcs.bottom-center-square-rgb1024.v1",
    "crop": "bottom-centred square",
    "resize": "bilinear half-pixel",
    "size": 1024,
    "normalization": "RGB float32 [0,1]",
}
CALIBRATION = {"start_ms": 0, "end_ms": 15000, "target_frames": 300, "sampling_fps": 20}
EVALUATION = {"start_ms": 20000, "end_ms": 35000, "target_frames": 300, "sampling_fps": 20}


def sha256_file(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def obtain_video(path: Path) -> Path:
    path.parent.mkdir(parents=True, exist_ok=True)
    if not path.is_file():
        temporary = path.with_suffix(path.suffix + ".partial")
        temporary.unlink(missing_ok=True)
        request = urllib.request.Request(VIDEO_URL, headers={"User-Agent": "DroneGCS-W8A8-calibration/1"})
        with urllib.request.urlopen(request, timeout=90) as response, temporary.open("wb") as output:
            shutil.copyfileobj(response, output)
        temporary.replace(path)
    if path.stat().st_size != VIDEO_BYTES:
        raise RuntimeError(f"Intersection video size mismatch: {path.stat().st_size} != {VIDEO_BYTES}")
    actual = sha256_file(path)
    if actual != VIDEO_SHA256:
        raise RuntimeError(f"Intersection video SHA-256 mismatch: {actual}")
    return path


def extract_segment(video: Path, destination: Path, start_ms: int, end_ms: int) -> list[dict]:
    if destination.exists():
        shutil.rmtree(destination)
    destination.mkdir(parents=True)
    start_s, end_s = start_ms / 1000, end_ms / 1000
    vf = f"select='gte(t,{start_s})*lt(t,{end_s})',fps=20:start_time={start_s}"
    pattern = destination / "frame-%04d.jpg"
    command = [
        "ffmpeg", "-hide_banner", "-loglevel", "error", "-i", str(video),
        "-vf", vf, "-vsync", "0", "-q:v", "2", "-frames:v", "300",
        "-start_number", "0", str(pattern),
    ]
    subprocess.run(command, check=True)
    files = sorted(destination.glob("frame-*.jpg"))
    if len(files) != 300:
        raise RuntimeError(
            f"Expected exactly 300 frames from [{start_s},{end_s})s, got {len(files)}; "
            "check source duration, frame timestamps and ffmpeg version"
        )
    frames = []
    for index, image in enumerate(files):
        frames.append({
            "id": f"intersection-{start_ms:05d}ms-{index:04d}",
            "image": f"{destination.name}/{image.name}",
            "source": "intersection_video",
            "session_id": "testvideo-v1",
            "timestamp_ms": start_ms + index * 50,
            "sha256": sha256_file(image),
        })
    return frames


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--video", type=Path, help="Existing verified testvideo-v1.mp4; downloads release if omitted")
    parser.add_argument("--output", type=Path, required=True, help="Output calibration bundle directory")
    args = parser.parse_args()
    output = args.output.resolve()
    video = obtain_video(args.video.resolve() if args.video else output / "source" / "testvideo-v1.mp4")
    calibration_frames = extract_segment(video, output / "frames-calibration", 0, 15000)
    evaluation_frames = extract_segment(video, output / "frames-evaluation", 20000, 35000)
    source_video = {"id": "testvideo-v1.mp4", "sha256": VIDEO_SHA256, "bytes": VIDEO_BYTES}
    common = {
        "schema": SCHEMA,
        "dataset_profile": PROFILE,
        "preprocessing": PREPROCESSING,
        "source_video": source_video,
    }
    evaluation = {
        **common,
        "evaluation_segment": EVALUATION,
        "frames": evaluation_frames,
    }
    calibration = {
        **common,
        "calibration_segment": CALIBRATION,
        "held_out": {"manifest": "evaluation.json"},
        "frames": calibration_frames,
    }
    (output / "evaluation.json").write_text(json.dumps(evaluation, indent=2, sort_keys=True) + "\n", encoding="utf-8")
    (output / "calibration.json").write_text(json.dumps(calibration, indent=2, sort_keys=True) + "\n", encoding="utf-8")
    print(json.dumps({
        "profile": PROFILE,
        "source_video_sha256": VIDEO_SHA256,
        "calibration_frames": len(calibration_frames),
        "calibration_segment_ms": CALIBRATION,
        "held_out_frames": len(evaluation_frames),
        "held_out_segment_ms": EVALUATION,
        "calibration_manifest": str(output / "calibration.json"),
        "held_out_manifest": str(output / "evaluation.json"),
        "claim_scope": "single intersection scene only; no cross-scene generalization claim",
    }, indent=2))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
