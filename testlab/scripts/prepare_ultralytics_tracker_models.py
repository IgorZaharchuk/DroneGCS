#!/usr/bin/env python3
"""Export YOLO11n/YOLO26n FP32 detector-native P3 assets for Test Lab.

YOLO11n is exported at 960; YOLO26n is exported at 960 and 1280.
These isolated research assets do not change production models.
"""
from __future__ import annotations

import hashlib
from pathlib import Path

from ai_edge_litert.interpreter import Interpreter
from ultralytics import YOLO

ROOT = Path(__file__).resolve().parents[1]
ASSET_DIR = ROOT / "src" / "main" / "assets"
YOLO26_SIZES = (960, 1280)


def sha256(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def export_and_verify(model_name: str, input_size: int) -> None:
    checkpoint = f"{model_name}.pt"
    destination = ASSET_DIR / f"{model_name}-{input_size}-ultralytics-tracker.tflite"
    candidates = sum((input_size // stride) ** 2 for stride in (8, 16, 32))
    if not destination.is_file() or destination.stat().st_size == 0:
        print(f"Exporting {checkpoint} to LiteRT FP32 at {input_size} with embed=1 (P3)...")
        model = YOLO(checkpoint)
        export_args = {
            "format": "litert",
            "imgsz": input_size,
            "batch": 1,
            "embed": 1,
            "device": "cpu",
        }
        if model_name == "yolo11n":
            export_args["nms"] = False
        else:
            export_args["end2end"] = False
        exported = Path(model.export(**export_args))
        if not exported.is_file():
            raise FileNotFoundError(f"Ultralytics did not produce {exported}")
        destination.write_bytes(exported.read_bytes())

    interpreter = Interpreter(model_path=str(destination))
    interpreter.allocate_tensors()
    inputs = interpreter.get_input_details()
    outputs = interpreter.get_output_details()
    if len(inputs) != 1 or len(outputs) != 2:
        raise RuntimeError(
            f"{model_name}: expected one input and two outputs (detections, P3), "
            f"got {len(inputs)} and {len(outputs)}"
        )

    input_shape = tuple(int(v) for v in inputs[0]["shape"])
    detection_shape = tuple(int(v) for v in outputs[0]["shape"])
    p3_shape = tuple(int(v) for v in outputs[1]["shape"])
    expected_input = (1, 3, input_size, input_size)
    expected_detection = (1, 84, candidates)
    expected_p3_grid = (input_size // 8, input_size // 8)
    if input_shape != expected_input:
        raise RuntimeError(f"{model_name}: unexpected input shape {input_shape}; expected {expected_input}")
    if detection_shape != expected_detection:
        raise RuntimeError(
            f"{model_name}: unexpected detection output {detection_shape}; expected {expected_detection}"
        )
    if len(p3_shape) != 4 or p3_shape[0] != 1 or p3_shape[1] != 64 or p3_shape[2:] != expected_p3_grid:
        raise RuntimeError(
            f"{model_name}: expected P3 [1,64,{expected_p3_grid[0]},{expected_p3_grid[1]}], got {p3_shape}"
        )
    if any(str(detail["dtype"]) != "<class 'numpy.float32'>" for detail in inputs + outputs):
        raise RuntimeError(f"{model_name}: all LiteRT graph I/O tensors must be FP32")

    print(
        f"Verified {model_name}-{input_size}: {input_shape} -> detections={detection_shape}, "
        f"P3={p3_shape} FP32; bytes={destination.stat().st_size}; sha256={sha256(destination)}"
    )


def main() -> None:
    ASSET_DIR.mkdir(parents=True, exist_ok=True)
    export_and_verify("yolo11n", 960)
    for input_size in YOLO26_SIZES:
        export_and_verify("yolo26n", input_size)


if __name__ == "__main__":
    main()
