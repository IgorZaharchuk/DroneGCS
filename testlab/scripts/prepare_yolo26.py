#!/usr/bin/env python3
"""Export and verify the YOLO26n COCO FP32 LiteRT HTP research model."""

from __future__ import annotations

import hashlib
import shutil
from pathlib import Path

from ai_edge_litert.interpreter import Interpreter
from ultralytics import YOLO

ROOT = Path(__file__).resolve().parents[1]
ASSET_DIR = ROOT / "testlab" / "src" / "main" / "assets"
INPUT_SIZE = 960
CLASS_COUNT = 80


def candidate_count(size: int) -> int:
    return sum((size // stride) ** 2 for stride in (8, 16, 32))


def sha256(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def main() -> None:
    ASSET_DIR.mkdir(parents=True, exist_ok=True)
    destination = ASSET_DIR / "yolo26n-960.tflite"
    if not destination.is_file() or destination.stat().st_size == 0:
        model = YOLO("yolo26n.pt")
        # Keep the one-to-many raw detection head; the Android decoder performs NMS.
        exported = model.export(
            format="litert",
            imgsz=INPUT_SIZE,
            batch=1,
            end2end=False,
            device="cpu",
        )
        exported_path = Path(exported)
        if not exported_path.is_file():
            raise FileNotFoundError(f"Ultralytics did not produce {exported_path}")
        shutil.copy2(exported_path, destination)

    interpreter = Interpreter(model_path=str(destination))
    interpreter.allocate_tensors()
    inputs = interpreter.get_input_details()
    outputs = interpreter.get_output_details()
    expected_input = (1, 3, INPUT_SIZE, INPUT_SIZE)
    expected_output = (1, CLASS_COUNT + 4, candidate_count(INPUT_SIZE))
    if len(inputs) != 1 or len(outputs) != 1:
        raise RuntimeError(f"Expected one YOLO26 input/output tensor, got {len(inputs)}/{len(outputs)}")
    input_shape = tuple(int(value) for value in inputs[0]["shape"])
    output_shape = tuple(int(value) for value in outputs[0]["shape"])
    if input_shape != expected_input or output_shape != expected_output:
        raise RuntimeError(
            f"YOLO26 tensor contract mismatch: {input_shape} -> {output_shape}; "
            f"expected {expected_input} -> {expected_output}"
        )
    if str(inputs[0]["dtype"]) != "<class 'numpy.float32'>" or str(outputs[0]["dtype"]) != "<class 'numpy.float32'>":
        raise RuntimeError("YOLO26 LiteRT input/output must both be FP32")
    print(
        f"Verified YOLO26n FP32 LiteRT: {input_shape} -> {output_shape}; "
        f"bytes={destination.stat().st_size}; sha256={sha256(destination)}"
    )


if __name__ == "__main__":
    main()
