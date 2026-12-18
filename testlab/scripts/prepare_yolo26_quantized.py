#!/usr/bin/env python3
"""Build YOLO26n LiteRT quantization candidates calibrated only on the intersection video."""

from __future__ import annotations

import argparse
import hashlib
import shutil
import tempfile
from pathlib import Path

import cv2
import yaml
from ai_edge_litert.interpreter import Interpreter
from ultralytics import YOLO
from litert_quantizer import algorithm_manager, quantizer

INPUT_SIZE = 960
CLASS_COUNT = 80
CALIBRATION_IMAGES = 300
CALIBRATION_SECONDS = 15.0
EVALUATION_START_SECONDS = 20.0
PROFILES = {
    "w8a32": "w8a32",
    "w8a16": "w8a16",
    "int8": 8,
}


def candidate_count(size: int) -> int:
    return sum((size // stride) ** 2 for stride in (8, 16, 32))


def sha256(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def extract_calibration_frames(video: Path, destination: Path) -> None:
    capture = cv2.VideoCapture(str(video))
    if not capture.isOpened():
        raise RuntimeError(f"Cannot open calibration video: {video}")
    try:
        fps = capture.get(cv2.CAP_PROP_FPS)
        frame_count = int(capture.get(cv2.CAP_PROP_FRAME_COUNT))
        if fps <= 0 or frame_count <= 0:
            raise RuntimeError("Video has invalid FPS/frame count")
        duration = frame_count / fps
        if duration <= EVALUATION_START_SECONDS + 2:
            raise RuntimeError(
                f"Video is too short ({duration:.2f}s); evaluation starts at "
                f"{EVALUATION_START_SECONDS:.1f}s after calibration"
            )
        calibration_end = CALIBRATION_SECONDS
        if calibration_end >= EVALUATION_START_SECONDS:
            raise RuntimeError("Calibration and evaluation intervals overlap")
        indices = [round(i * (calibration_end * fps - 1) / (CALIBRATION_IMAGES - 1))
                   for i in range(CALIBRATION_IMAGES)]
        selected = {frame_index: number for number, frame_index in enumerate(indices)}
        image_dir = destination / "images"
        label_dir = destination / "labels"
        image_dir.mkdir(parents=True)
        label_dir.mkdir(parents=True)
        frame_index = 0
        while frame_index <= indices[-1]:
            ok, frame = capture.read()
            if not ok or frame is None:
                raise RuntimeError(f"Cannot decode calibration frame {frame_index}")
            number = selected.get(frame_index)
            if number is not None:
                image_path = image_dir / f"intersection_{number:04d}.jpg"
                if not cv2.imwrite(str(image_path), frame, [cv2.IMWRITE_JPEG_QUALITY, 95]):
                    raise RuntimeError(f"Cannot write {image_path}")
                # Empty labels are intentional: LiteRT calibration observes activations only.
                (label_dir / f"intersection_{number:04d}.txt").write_text("", encoding="utf-8")
            frame_index += 1
        print(
            f"Calibration frames={CALIBRATION_IMAGES}; fps={fps:.3f}; duration={duration:.2f}s; "
            f"calibration=0..{calibration_end:.2f}s; evaluation starts={EVALUATION_START_SECONDS:.2f}s"
        )
    finally:
        capture.release()


def verify_model(path: Path, profile: str) -> None:
    interpreter = Interpreter(model_path=str(path))
    interpreter.allocate_tensors()
    inputs = interpreter.get_input_details()
    outputs = interpreter.get_output_details()
    expected_input = (1, 3, INPUT_SIZE, INPUT_SIZE)
    expected_output = (1, CLASS_COUNT + 4, candidate_count(INPUT_SIZE))
    if len(inputs) != 1 or len(outputs) != 1:
        raise RuntimeError(f"{profile}: expected one input/output, got {len(inputs)}/{len(outputs)}")
    input_shape = tuple(int(value) for value in inputs[0]["shape"])
    output_shape = tuple(int(value) for value in outputs[0]["shape"])
    if input_shape != expected_input or output_shape != expected_output:
        raise RuntimeError(f"{profile}: tensor contract {input_shape}->{output_shape}, expected {expected_input}->{expected_output}")
    if str(inputs[0]["dtype"]) != "<class 'numpy.float32'>" or str(outputs[0]["dtype"]) != "<class 'numpy.float32'>":
        raise RuntimeError(f"{profile}: public input/output must remain FP32")
    print(f"Verified {profile}: {input_shape}->{output_shape}; bytes={path.stat().st_size}; sha256={sha256(path)}")


def export_w16a32(source: Path, destination: Path) -> None:
    if destination.is_file() and destination.stat().st_size > 0:
        verify_model(destination, "W16A32")
        return
    if not source.is_file():
        raise FileNotFoundError(f"FP32 source model is missing: {source}")
    qt = quantizer.Quantizer(str(source))
    qt.add_weight_only_config(
        regex=".*",
        operation_name="*",
        num_bits=16,
        algorithm_key=algorithm_manager.AlgorithmName.FLOAT_CASTING,
    )
    qt.quantize().export_model(str(destination))
    verify_model(destination, "W16A32")
    interpreter = Interpreter(model_path=str(destination))
    interpreter.allocate_tensors()
    fp16_tensors = [
        item for item in interpreter.get_tensor_details()
        if str(item["dtype"]) == "<class 'numpy.float16'>"
    ]
    if not fp16_tensors:
        raise RuntimeError("W16A32: exported model contains no internal FP16 tensors")
    print(f"Verified W16A32 internal FP16 tensors={len(fp16_tensors)}")


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--video", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    video = args.video.resolve()
    output = args.output.resolve()
    if not video.is_file():
        raise FileNotFoundError(video)
    output.mkdir(parents=True, exist_ok=True)

    model = YOLO("yolo26n.pt")
    export_w16a32(output / "yolo26n-960.tflite", output / "yolo26n-960-w16a32.tflite")

    with tempfile.TemporaryDirectory(prefix="yolo26-calibration-") as temp:
        calibration_root = Path(temp)
        extract_calibration_frames(video, calibration_root)
        data_yaml = calibration_root / "intersection-calibration.yaml"
        data_yaml.write_text(
            yaml.safe_dump({
                "path": str(calibration_root),
                "train": "images",
                "val": "images",
                "nc": CLASS_COUNT,
                "names": model.names,
            }, sort_keys=False),
            encoding="utf-8",
        )
        for profile, quantize in PROFILES.items():
            destination = output / f"yolo26n-960-{profile}.tflite"
            if destination.is_file() and destination.stat().st_size > 0:
                verify_model(destination, profile)
                continue
            model = YOLO("yolo26n.pt")
            exported = Path(model.export(
                format="litert",
                imgsz=INPUT_SIZE,
                batch=1,
                end2end=False,
                quantize=quantize,
                data=str(data_yaml) if profile != "w8a32" else None,
                fraction=1.0,
                device="cpu",
            ))
            if not exported.is_file():
                raise FileNotFoundError(f"Ultralytics did not produce {exported}")
            shutil.copy2(exported, destination)
            verify_model(destination, profile)


if __name__ == "__main__":
    main()
