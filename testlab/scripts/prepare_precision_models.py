#!/usr/bin/env python3
"""Build reproducible INT8 and W8A16 YOLO11n LiteRT assets for Test Lab.

Calibration uses the first 18 seconds of the pinned Testvideo release. The
benchmark reserves the final 10 seconds as a held-out evaluation segment.
"""

from __future__ import annotations

import hashlib
import shutil
import urllib.request
from pathlib import Path

import cv2
import yaml
from ai_edge_litert.interpreter import Interpreter
from ultralytics import YOLO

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
QUANTIZATIONS = (("int8", 8), ("w8a16", "w8a16"))
CALIBRATION_SECONDS = (0.5, 18.0)
CALIBRATION_SAMPLES = 300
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
    images.mkdir(parents=True, exist_ok=True)
    labels.mkdir(parents=True, exist_ok=True)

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
            raise RuntimeError(f"Could not decode calibration frame at {timestamp:.2f}s")
        image_path = images / f"calibration-{index:03d}.jpg"
        if not cv2.imwrite(str(image_path), frame, [cv2.IMWRITE_JPEG_QUALITY, 95]):
            capture.release()
            raise RuntimeError(f"Could not write {image_path}")
        # Empty labels are intentional: this is activation calibration, not scoring.
        (labels / f"calibration-{index:03d}.txt").write_text("", encoding="utf-8")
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


def verify_model(path: Path, size: int) -> None:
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
    print(
        f"Verified {path.name}: {input_shape} -> {output_shape}; "
        f"input/output FP32; {path.stat().st_size:,} bytes; sha256={sha256(path)}"
    )


def main() -> None:
    ASSET_DIR.mkdir(parents=True, exist_ok=True)
    obtain_video()
    calibration_yaml = prepare_calibration_data()
    model = YOLO("yolo11n.pt")

    for size in INPUT_SIZES:
        for suffix, quantize in QUANTIZATIONS:
            destination = ASSET_DIR / f"yolo11n-{size}-{suffix}.tflite"
            if destination.is_file() and destination.stat().st_size > 0:
                try:
                    verify_model(destination, size)
                    continue
                except Exception:
                    destination.unlink(missing_ok=True)

            print(f"Exporting YOLO11n LiteRT {suffix} at {size}x{size}...")
            exported = model.export(
                format="litert",
                imgsz=size,
                batch=1,
                nms=False,
                device="cpu",
                quantize=quantize,
                data=str(calibration_yaml),
                fraction=1.0,
            )
            exported_path = Path(exported)
            if not exported_path.is_file():
                raise FileNotFoundError(f"Ultralytics did not produce {exported_path}")
            shutil.copy2(exported_path, destination)
            verify_model(destination, size)


if __name__ == "__main__":
    main()
