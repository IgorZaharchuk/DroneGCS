#!/usr/bin/env python3
"""Export YOLO11n and YOLO26n with detector-native P3 output for Test Lab.

These are isolated research assets. Production YOLO assets and profiles remain unchanged.
"""

from __future__ import annotations

import hashlib
from pathlib import Path

from ai_edge_litert.interpreter import Interpreter
from ultralytics import YOLO

ROOT = Path(__file__).resolve().parents[1]
ASSET_DIR = ROOT / "src" / "main" / "assets"
INPUT_SIZE = 960
EXPECTED_DETECTION_SHAPES = {
    "yolo11n": (1, 84, 18900),
    "yolo26n": (1, 84, 18900),
}


def sha256(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def export_and_verify(model_name: str) -> None:
    checkpoint = f"{model_name}.pt"
    destination = ASSET_DIR / f"{model_name}-960-ultralytics-tracker.tflite"
    if not destination.is_file() or destination.stat().st_size == 0:
        print(f"Exporting {checkpoint} to LiteRT FP32 with embed=1 (P3)...")
        model = YOLO(checkpoint)
        export_args = {
            "format": "litert",
            "imgsz": INPUT_SIZE,
            "batch": 1,
            "embed": 1,
            "device": "cpu",
        }
        if model_name == "yolo11n":
            export_args["nms"] = False
        else:
            # Keep YOLO26's one-to-many raw head; Android performs NMS.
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
    expected_input = (1, 3, INPUT_SIZE, INPUT_SIZE)
    if input_shape != expected_input:
        raise RuntimeError(f"{model_name}: unexpected input shape {input_shape}")
    if detection_shape != EXPECTED_DETECTION_SHAPES[model_name]:
        raise RuntimeError(
            f"{model_name}: unexpected detection output {detection_shape}; "
            f"expected {EXPECTED_DETECTION_SHAPES[model_name]}"
        )
    if len(p3_shape) != 4 or p3_shape[0] != 1 or p3_shape[1] <= 0 or p3_shape[2:] != (120, 120):
        raise RuntimeError(
            f"{model_name}: expected P3 [1,C,120,120] at stride 8, got {p3_shape}"
        )
    if any(str(detail["dtype"]) != "<class 'numpy.float32'>" for detail in inputs + outputs):
        raise RuntimeError(f"{model_name}: all LiteRT graph I/O tensors must be FP32")

    print(
        f"Verified {model_name}: {input_shape} -> detections={detection_shape}, "
        f"P3={p3_shape}; bytes={destination.stat().st_size}; sha256={sha256(destination)}"
    )


def main() -> None:
    ASSET_DIR.mkdir(parents=True, exist_ok=True)
    for name in ("yolo11n", "yolo26n"):
        export_and_verify(name)


if __name__ == "__main__":
    main()
