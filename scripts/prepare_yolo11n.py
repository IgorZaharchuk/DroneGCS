#!/usr/bin/env python3
"""Export and verify the pinned YOLO11n COCO LiteRT model used by the Android app."""

from pathlib import Path
import shutil

from ai_edge_litert.interpreter import Interpreter
from ultralytics import YOLO

ROOT = Path(__file__).resolve().parents[1]
ASSET_DIR = ROOT / "app" / "src" / "main" / "assets"
MODEL_NAME = "yolo11n.tflite"


def main() -> None:
    print("Exporting pretrained YOLO11n COCO model to LiteRT (FP32, 640x640)...")
    exported = YOLO("yolo11n.pt").export(
        format="litert",
        imgsz=640,
        batch=1,
        nms=False,
        device="cpu",
    )
    exported_path = Path(exported)
    if not exported_path.is_file():
        raise FileNotFoundError(f"Ultralytics did not produce a model file: {exported_path}")

    # Ultralytics LiteRT export preserves the PyTorch BCHW/NCHW input layout.
    # Verify the exact tensor contract expected by Yolo11nLiteRtDetector.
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
    if input_shape != (1, 3, 640, 640):
        raise RuntimeError(f"Unexpected YOLO11n input shape: {input_shape}")
    if output_shape != (1, 84, 8400):
        raise RuntimeError(f"Unexpected YOLO11n output shape: {output_shape}")
    if str(inputs[0]["dtype"]) != "<class 'numpy.float32'>":
        raise RuntimeError(f"YOLO11n input must be float32, got {inputs[0]['dtype']}")
    if str(outputs[0]["dtype"]) != "<class 'numpy.float32'>":
        raise RuntimeError(f"YOLO11n output must be float32, got {outputs[0]['dtype']}")

    ASSET_DIR.mkdir(parents=True, exist_ok=True)
    destination = ASSET_DIR / MODEL_NAME
    shutil.copy2(exported_path, destination)
    print(
        f"Verified YOLO11n LiteRT model: {input_shape} -> {output_shape}; "
        f"{destination.stat().st_size:,} bytes copied to {destination}"
    )


if __name__ == "__main__":
    main()
