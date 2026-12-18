#!/usr/bin/env python3
"""Export the canonical YOLO11n COCO checkpoint to fixed-shape NCNN FP32 for Adreno Vulkan."""
from __future__ import annotations

import hashlib
import json
import shutil
from pathlib import Path

from ultralytics import YOLO

ROOT = Path(__file__).resolve().parents[1]
ASSETS = ROOT / "testlab" / "src" / "main" / "assets"
MODEL_DIR = ROOT / "build" / "yolo11n-ncnn-export"
ASSETS.mkdir(parents=True, exist_ok=True)

exported = YOLO("yolo11n.pt").export(
    format="ncnn",
    imgsz=960,
    device="cpu",
    quantize=32,
)
export_dir = Path(exported)
param = export_dir / "model.ncnn.param"
weights = export_dir / "model.ncnn.bin"
if not param.is_file() or not weights.is_file():
    raise SystemExit(f"NCNN exporter did not produce expected model pair in {export_dir}")

target_param = ASSETS / "yolo11n-960.ncnn.param"
target_weights = ASSETS / "yolo11n-960.ncnn.bin"
shutil.copy2(param, target_param)
shutil.copy2(weights, target_weights)

def sha256(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()

manifest = {
    "model": "YOLO11n COCO",
    "format": "NCNN",
    "precision": "FP32",
    "input": [3, 960, 960],
    "expectedOutput": [84, 18900],
    "param": {"file": target_param.name, "bytes": target_param.stat().st_size, "sha256": sha256(target_param)},
    "weights": {"file": target_weights.name, "bytes": target_weights.stat().st_size, "sha256": sha256(target_weights)},
}
(ASSETS / "yolo11n-960.ncnn.json").write_text(json.dumps(manifest, indent=2) + "\n", encoding="utf-8")
print(json.dumps(manifest, indent=2))
