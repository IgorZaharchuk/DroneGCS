#!/usr/bin/env python3
"""Export and qualify YOLO26n W8A8 1280 with detector-native P3 for Test Lab.

This is a research-only asset. It is not a production model profile.
Calibration uses the 128-image COCO128 validation set; this is sufficient for
an initial compatibility/performance qualification, not deployment calibration.
"""

from __future__ import annotations

import hashlib
from pathlib import Path

import numpy as np
from ai_edge_litert.interpreter import Interpreter
from ultralytics import YOLO

ROOT = Path(__file__).resolve().parents[1]
ASSET_DIR = ROOT / "src" / "main" / "assets"
INPUT_SIZE = 1280
CANDIDATES = sum((INPUT_SIZE // stride) ** 2 for stride in (8, 16, 32))
DESTINATION = ASSET_DIR / "yolo26n-1280-w8a8-ultralytics-tracker.tflite"


def sha256(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def export_model() -> None:
    print("Exporting YOLO26n LiteRT W8A8 at 1280 with P3 embed=1...")
    model = YOLO("yolo26n.pt")
    exported = Path(
        model.export(
            format="litert",
            imgsz=INPUT_SIZE,
            batch=1,
            embed=1,
            end2end=False,
            device="cpu",
            quantize=8,
            data="coco128.yaml",
            fraction=1.0,
        )
    )
    if not exported.is_file() or exported.stat().st_size == 0:
        raise FileNotFoundError(f"Ultralytics did not produce a model file: {exported}")
    DESTINATION.write_bytes(exported.read_bytes())


def verify_model() -> None:
    if not DESTINATION.is_file() or DESTINATION.stat().st_size == 0:
        export_model()

    interpreter = Interpreter(model_path=str(DESTINATION))
    interpreter.allocate_tensors()
    inputs = interpreter.get_input_details()
    outputs = interpreter.get_output_details()
    if len(inputs) != 1 or len(outputs) != 2:
        raise RuntimeError(
            f"Expected one input and two outputs (detections, P3), got {len(inputs)} and {len(outputs)}"
        )

    input_shape = tuple(int(v) for v in inputs[0]["shape"])
    detection_shape = tuple(int(v) for v in outputs[0]["shape"])
    p3_shape = tuple(int(v) for v in outputs[1]["shape"])
    expected_input = (1, 3, INPUT_SIZE, INPUT_SIZE)
    expected_detection = (1, 84, CANDIDATES)
    expected_p3 = (1, 64, INPUT_SIZE // 8, INPUT_SIZE // 8)
    if input_shape != expected_input:
        raise RuntimeError(f"Unexpected input shape {input_shape}; expected {expected_input}")
    if detection_shape != expected_detection:
        raise RuntimeError(f"Unexpected detection output {detection_shape}; expected {expected_detection}")
    if p3_shape != expected_p3:
        raise RuntimeError(f"Unexpected P3 output {p3_shape}; expected {expected_p3}")

    for label, detail in [("input", inputs[0]), ("detections", outputs[0])]:
        if np.dtype(detail["dtype"]) != np.dtype(np.float32):
            raise RuntimeError(f"{label} graph tensor must remain FP32, got {detail['dtype']}")

    p3_dtype = np.dtype(outputs[1]["dtype"])
    if p3_dtype == np.dtype(np.float32):
        p3_quantization = "FP32"
    elif p3_dtype == np.dtype(np.int8):
        quant = outputs[1].get("quantization_parameters", {})
        scales = np.asarray(quant.get("scales", []), dtype=np.float64)
        zero_points = np.asarray(quant.get("zero_points", []), dtype=np.int64)
        if scales.size != 1 or zero_points.size != 1:
            raise RuntimeError("INT8 P3 must use per-tensor quantization")
        if not np.isfinite(scales[0]) or scales[0] <= 0:
            raise RuntimeError(f"INT8 P3 has invalid scale: {scales}")
        if zero_points[0] < -128 or zero_points[0] > 127:
            raise RuntimeError(f"INT8 P3 zero point is outside int8 range: {zero_points[0]}")
        p3_quantization = f"INT8(scale={scales[0]:.9g},zeroPoint={int(zero_points[0])})"
    else:
        raise RuntimeError(f"P3 graph tensor must be FP32 or INT8, got {outputs[1]['dtype']}")

    int8_tensors = []
    int8_without_scales = []
    tensor_details = interpreter.get_tensor_details()
    for detail in tensor_details:
        if np.dtype(detail["dtype"]) == np.dtype(np.int8):
            quant = detail.get("quantization_parameters", {})
            scales = np.asarray(quant.get("scales", []), dtype=np.float64)
            zero_points = np.asarray(quant.get("zero_points", []), dtype=np.int64)
            if scales.size == 0 or not np.all(np.isfinite(scales)) or np.any(scales <= 0):
                int8_without_scales.append(detail)
                continue
            if zero_points.size not in (1, scales.size):
                raise RuntimeError(
                    f"INT8 tensor has inconsistent quantization metadata: "
                    f"index={detail['index']} name={detail['name']} "
                    f"scales={scales.size} zeroPoints={zero_points.size}"
                )
            int8_tensors.append(detail)

    if not int8_tensors:
        raise RuntimeError("No quantized INT8 tensors found; export is not proven W8A8")
    if len(int8_tensors) < 100:
        raise RuntimeError(
            f"Too few quantized INT8 tensors to qualify W8A8: {len(int8_tensors)}"
        )

    if int8_without_scales:
        ops = interpreter._get_ops_details()
        consumers = {}
        for op in ops:
            for tensor_index in op["inputs"]:
                consumers.setdefault(int(tensor_index), []).append(op["op_name"])
        diagnostics = []
        for detail in int8_without_scales[:10]:
            index = int(detail["index"])
            diagnostics.append(
                f"index={index} name={detail['name']!r} shape={detail['shape'].tolist()} "
                f"consumers={consumers.get(index, [])}"
            )
        print(
            "INT8 tensors without quantization metadata (diagnostic): "
            + "; ".join(diagnostics)
        )

    print(
        "Verified YOLO26n W8A8/P3: "
        f"input={input_shape} FP32; detections={detection_shape} FP32; "
        f"P3={p3_shape} {p3_quantization}; internalInt8Tensors={len(int8_tensors)}; "
        f"bytes={DESTINATION.stat().st_size}; sha256={sha256(DESTINATION)}"
    )


if __name__ == "__main__":
    ASSET_DIR.mkdir(parents=True, exist_ok=True)
    verify_model()
