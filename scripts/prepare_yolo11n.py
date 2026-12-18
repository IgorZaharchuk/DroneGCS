#!/usr/bin/env python3
"""Export and verify the supported YOLO11n COCO LiteRT input profiles."""

from pathlib import Path
import shutil

from ai_edge_litert.interpreter import Interpreter
from ultralytics import YOLO

ROOT = Path(__file__).resolve().parents[1]
ASSET_DIR = ROOT / "app" / "src" / "main" / "assets"
INPUT_SIZES = (640, 960, 1280)


def candidate_count(size: int) -> int:
    return sum((size // stride) ** 2 for stride in (8, 16, 32))


def export_and_verify(model: YOLO, size: int) -> None:
    print(f"Exporting pretrained YOLO11n COCO model to LiteRT (FP32, {size}x{size})...")
    exported = model.export(
        format="litert",
        imgsz=size,
        batch=1,
        nms=False,
        device="cpu",
    )
    exported_path = Path(exported)
    if not exported_path.is_file():
        raise FileNotFoundError(f"Ultralytics did not produce a model file: {exported_path}")

    interpreter = Interpreter(model_path=str(exported_path))
    interpreter.allocate_tensors()
    inputs = interpreter.get_input_details()
    outputs = interpreter.get_output_details()
    if len(inputs) != 1 or len(outputs) != 1:
        raise RuntimeError(
            f"Expected one input and one output tensor; got {len(inputs)} and {len(outputs)}"
        )

    input_shape = tuple(int(value) for value in inputs[0]["shape"])
    output_shape = tuple(int(value) for value in outputs[0]["shape"])
    expected_input = (1, 3, size, size)
    expected_output = (1, 84, candidate_count(size))
    if input_shape != expected_input:
        raise RuntimeError(f"Unexpected YOLO11n input shape for {size}: {input_shape}")
    if output_shape != expected_output:
        raise RuntimeError(f"Unexpected YOLO11n output shape for {size}: {output_shape}")
    if str(inputs[0]["dtype"]) != "<class 'numpy.float32'>":
        raise RuntimeError(f"YOLO11n input must be float32, got {inputs[0]['dtype']}")
    if str(outputs[0]["dtype"]) != "<class 'numpy.float32'>":
        raise RuntimeError(f"YOLO11n output must be float32, got {outputs[0]['dtype']}")

    destination = ASSET_DIR / f"yolo11n-{size}.tflite"
    shutil.copy2(exported_path, destination)
    print(
        f"Verified YOLO11n LiteRT model: {input_shape} -> {output_shape}; "
        f"{destination.stat().st_size:,} bytes copied to {destination}"
    )


def main() -> None:
    ASSET_DIR.mkdir(parents=True, exist_ok=True)
    model = YOLO("yolo11n.pt")
    for size in INPUT_SIZES:
        export_and_verify(model, size)


if __name__ == "__main__":
    main()
