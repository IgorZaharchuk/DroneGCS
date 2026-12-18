#!/usr/bin/env python3
"""Build reproducible W8A16 and W8A32 YOLO11n LiteRT assets for Test Lab.

Calibration uses the first 18 seconds of the pinned Testvideo release. The
benchmark reserves the final 10 seconds as a held-out evaluation segment.
"""

from __future__ import annotations

import hashlib
import json
import shutil
import urllib.request
from pathlib import Path

MODEL_MANIFEST: dict[str, dict] = {}
MODEL_EXPERIMENTS: dict[str, dict] = {}

import cv2
import yaml
from ai_edge_litert.interpreter import Interpreter

ROOT = Path(__file__).resolve().parents[2]
ASSET_DIR = ROOT / "testlab" / "src" / "main" / "assets"
WORK_DIR = ROOT / "build" / "testlab-precision-calibration"
VIDEO = WORK_DIR / "testvideo.mp4"
VIDEO_URL = (
    "https://github.com/IgorZaharchuk/DroneGCS/releases/download/Testvideo/"
    "Screen_Recording_20261217_111637_YouTube.mp4"
)
EXPECTED_SHA256 = "5fde84dc63832eb28099b0ed3b690896479feca7ce43d69e339b5fe7c1ea3f42"
EXPECTED_BYTES = 20_549_518
INPUT_SIZES = (960, 1280)
QUANTIZATIONS = (("w8a16", "w8a16"), ("w8a32", "w8a32"))
CALIBRATION_SECONDS = (0.5, 18.0)
CALIBRATION_SAMPLES = 64
COCO_NAMES = [
    "person", "bicycle", "car", "motorcycle", "airplane", "bus", "train", "truck",
    "boat", "traffic light", "fire hydrant", "stop sign", "parking meter", "bench",
    "bird", "cat", "dog", "horse", "sheep", "cow", "elephant", "bear", "zebra",
    "giraffe", "backpack", "umbrella", "handbag", "tie", "suitcase", "frisbee",
    "skis", "snowboard", "sports ball", "kite", "baseball bat", "baseball glove",
    "skateboard", "surfboard", "tennis racket", "bottle", "wine glass", "cup",
    "fork", "knife", "spoon", "bowl", "banana", "apple", "sandwich", "orange",
    "broccoli", "carrot", "hot dog", "pizza", "donut", "cake", "chair", "couch",
    "potted plant", "bed", "dining table", "toilet", "tv", "laptop", "mouse",
    "remote", "keyboard", "cell phone", "microwave", "oven", "toaster", "sink",
    "refrigerator", "book", "clock", "vase", "scissors", "teddy bear", "hair drier",
    "toothbrush",
]


def sha256(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def obtain_video() -> None:
    WORK_DIR.mkdir(parents=True, exist_ok=True)
    if VIDEO.is_file() and VIDEO.stat().st_size == EXPECTED_BYTES and sha256(VIDEO) == EXPECTED_SHA256:
        return
    VIDEO.unlink(missing_ok=True)
    request = urllib.request.Request(VIDEO_URL, headers={"User-Agent": "DroneGCS-TestLab/1"})
    with urllib.request.urlopen(request, timeout=60) as response, VIDEO.open("wb") as output:
        shutil.copyfileobj(response, output)
    if VIDEO.stat().st_size != EXPECTED_BYTES or sha256(VIDEO) != EXPECTED_SHA256:
        VIDEO.unlink(missing_ok=True)
        raise RuntimeError("Pinned Testvideo size/SHA-256 verification failed")


def prepare_calibration_data() -> Path:
    images = WORK_DIR / "images"
    labels = WORK_DIR / "labels"
    for directory in (images, labels):
        if directory.exists():
            shutil.rmtree(directory)
        directory.mkdir(parents=True)

    capture = cv2.VideoCapture(str(VIDEO))
    if not capture.isOpened():
        raise RuntimeError("OpenCV could not open the pinned Testvideo")
    fps = capture.get(cv2.CAP_PROP_FPS)
    frame_count = capture.get(cv2.CAP_PROP_FRAME_COUNT)
    duration = frame_count / fps if fps > 0 else 0
    if duration < 29.0:
        capture.release()
        raise RuntimeError(f"Testvideo is unexpectedly short: {duration:.2f}s")

    timestamps = [
        CALIBRATION_SECONDS[0]
        + i * (CALIBRATION_SECONDS[1] - CALIBRATION_SECONDS[0]) / (CALIBRATION_SAMPLES - 1)
        for i in range(CALIBRATION_SAMPLES)
    ]
    target_index = 0
    frame_index = 0
    while target_index < len(timestamps):
        ok, frame = capture.read()
        if not ok or frame is None:
            capture.release()
            raise RuntimeError(
                f"Testvideo ended after {frame_index} decoded frames; "
                f"only {target_index}/{CALIBRATION_SAMPLES} calibration frames collected"
            )
        frame_time = frame_index / fps
        while target_index < len(timestamps) and frame_time >= timestamps[target_index]:
            image_path = images / f"calibration-{target_index:03d}.jpg"
            if not cv2.imwrite(str(image_path), frame, [cv2.IMWRITE_JPEG_QUALITY, 95]):
                capture.release()
                raise RuntimeError(f"Could not write {image_path}")
            # Empty labels are intentional: this is activation calibration, not scoring.
            (labels / f"calibration-{target_index:03d}.txt").write_text("", encoding="utf-8")
            target_index += 1
        frame_index += 1
    capture.release()
    dataset_yaml = WORK_DIR / "calibration.yaml"
    dataset_yaml.write_text(
        yaml.safe_dump(
            {
                "path": str(WORK_DIR),
                "train": "images",
                "val": "images",
                "nc": len(COCO_NAMES),
                "names": COCO_NAMES,
            },
            sort_keys=False,
        ),
        encoding="utf-8",
    )
    print(
        f"Calibration set: {CALIBRATION_SAMPLES} frames from "
        f"{CALIBRATION_SECONDS[0]:.1f}-{CALIBRATION_SECONDS[1]:.1f}s; "
        f"held-out benchmark segment: 20.0-30.0s"
    )
    return dataset_yaml


def candidate_count(size: int) -> int:
    return sum((size // stride) ** 2 for stride in (8, 16, 32))


def verify_model(path: Path, size: int) -> dict:
    interpreter = Interpreter(model_path=str(path))
    interpreter.allocate_tensors()
    inputs = interpreter.get_input_details()
    outputs = interpreter.get_output_details()
    expected_input = (1, 3, size, size)
    expected_output = (1, 84, candidate_count(size))
    if len(inputs) != 1 or len(outputs) != 1:
        raise RuntimeError(f"{path.name}: expected one input/output tensor")
    input_shape = tuple(int(v) for v in inputs[0]["shape"])
    output_shape = tuple(int(v) for v in outputs[0]["shape"])
    if input_shape != expected_input or output_shape != expected_output:
        raise RuntimeError(
            f"{path.name}: unexpected tensor shapes {input_shape} -> {output_shape}"
        )
    if str(inputs[0]["dtype"]) != "<class 'numpy.float32'>" or str(outputs[0]["dtype"]) != "<class 'numpy.float32'>":
        raise RuntimeError(
            f"{path.name}: LiteRT external IO must stay FP32, got "
            f"{inputs[0]['dtype']} -> {outputs[0]['dtype']}"
        )
    tensor_details = interpreter.get_tensor_details()
    dtype_counts: dict[str, int] = {}
    quantized_tensors = 0
    for detail in tensor_details:
        dtype_name = str(detail["dtype"]).replace("<class 'numpy.", "").replace("'>", "")
        dtype_counts[dtype_name] = dtype_counts.get(dtype_name, 0) + 1
        quantization = detail.get("quantization_parameters", {})
        if len(quantization.get("scales", [])) > 0:
            quantized_tensors += 1
    metadata = {
        "asset": path.name,
        "sha256": sha256(path),
        "bytes": path.stat().st_size,
        "inputShape": list(input_shape),
        "inputDtype": str(inputs[0]["dtype"]),
        "outputShape": list(output_shape),
        "outputDtype": str(outputs[0]["dtype"]),
        "tensorCount": len(tensor_details),
        "tensorDtypes": dict(sorted(dtype_counts.items())),
        "quantizedTensorCount": quantized_tensors,
    }
    print(
        f"Verified {path.name}: {input_shape} -> {output_shape}; "
        f"input/output FP32; tensors={len(tensor_details)}; "
        f"dtypes={metadata['tensorDtypes']}; quantizedTensors={quantized_tensors}; "
        f"{path.stat().st_size:,} bytes; sha256={metadata['sha256']}"
    )
    return metadata


def main() -> None:
    ASSET_DIR.mkdir(parents=True, exist_ok=True)
    obtain_video()
    calibration_yaml = prepare_calibration_data()
    model = None

    for size in INPUT_SIZES:
        for suffix, quantize in QUANTIZATIONS:
            destination = ASSET_DIR / f"yolo11n-{size}-{suffix}.tflite"
            if destination.is_file() and destination.stat().st_size > 0:
                try:
                    MODEL_MANIFEST[destination.name] = verify_model(destination, size)
                    continue
                except Exception:
                    destination.unlink(missing_ok=True)

            if model is None:
                from ultralytics import YOLO

                model = YOLO("yolo11n.pt")
            print(f"Exporting YOLO11n LiteRT {suffix} at {size}x{size}...")
            export_args = {
                "format": "litert",
                "imgsz": size,
                "batch": 1,
                "nms": False,
                "device": "cpu",
                "quantize": quantize,
            }
            if quantize == "w8a16":
                export_args["data"] = str(calibration_yaml)
                export_args["fraction"] = 1.0
            exported = model.export(**export_args)
            exported_path = Path(exported)
            if not exported_path.is_file():
                raise FileNotFoundError(f"Ultralytics did not produce {exported_path}")
            shutil.copy2(exported_path, destination)
            MODEL_MANIFEST[destination.name] = verify_model(destination, size)

    # W16A32: FP16 weight constants with FP32 activations/computation.
    # FLOAT_CASTING is LiteRT Quantizer's supported FP16 weight-only path.
    from litert_quantizer import algorithm_manager, quantizer

    for size in INPUT_SIZES:
        source = ROOT / "app" / "src" / "main" / "assets" / f"yolo11n-{size}.tflite"
        destination = ASSET_DIR / f"yolo11n-{size}-w16a32.tflite"
        if not source.is_file():
            raise FileNotFoundError(f"FP32 source model missing for W16A32: {source}")
        if not destination.is_file() or destination.stat().st_size == 0:
            print(f"Creating W16A32 FP16-weight-only model at {size}x{size}...")
            qt = quantizer.Quantizer(str(source))
            qt.add_weight_only_config(
                regex=".*",
                operation_name="*",
                num_bits=16,
                algorithm_key=algorithm_manager.AlgorithmName.FLOAT_CASTING,
            )
            qt.quantize().export_model(str(destination))
        metadata = verify_model(destination, size)
        if metadata["tensorDtypes"].get("float16", 0) <= 0:
            raise RuntimeError(f"{destination.name}: expected FP16 weight tensors were not produced")
        metadata["scheme"] = "FP16-weight-only/FP32-activations"
        MODEL_MANIFEST[destination.name] = metadata

    MODEL_EXPERIMENTS["W16A16"] = {
        "status": "NOT_EXPORTED",
        "reason": "Pinned Ultralytics LiteRT exporter does not emit a separate FP16-activation model; quantize=16 is not a supported LiteRT export precision.",
        "nextStep": "A dedicated FP16-operator graph conversion is required before an HTP W16A16 benchmark can be valid.",
    }
    manifest_path = ASSET_DIR / "model_precision_manifest.json"
    manifest_path.write_text(
        json.dumps({"schema": 2, "models": MODEL_MANIFEST, "experiments": MODEL_EXPERIMENTS}, indent=2, sort_keys=True) + "\n",
        encoding="utf-8",
    )
    print(f"Precision tensor manifest: {manifest_path}")


if __name__ == "__main__":
    main()
