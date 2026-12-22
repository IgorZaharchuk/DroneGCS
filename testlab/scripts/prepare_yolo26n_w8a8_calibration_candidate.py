#!/usr/bin/env python3
"""Build a >300-image INT8 calibration candidate without replacing Production weights.
The set combines 128 COCO128 images with 320 evenly sampled frames from the
project virtual-video clip. Existing COCO labels are retained; missing labels and
all video labels are empty because this is calibration, not supervised training.
Candidate is research-only.
"""
from __future__ import annotations
import shutil
from pathlib import Path
import cv2
import numpy as np
import yaml
from PIL import Image
from ai_edge_litert.interpreter import Interpreter
from ultralytics import YOLO
from ultralytics.data.utils import check_det_dataset, img2label_paths
ROOT = Path(__file__).resolve().parents[2]
OUTPUT = ROOT / "build" / "yolo-calibration-candidate"
DATASET = OUTPUT / "dataset"
VIDEO = ROOT / "testlab" / "src" / "main" / "assets" / "virtual-video" / "testvideo-v1.mp4"
SIZES = (960, 1280)
IMAGE_EXTENSIONS = {".jpg", ".jpeg", ".png", ".bmp", ".webp"}
VIDEO_FRAME_COUNT = 320

def build_calibration_dataset() -> Path:
    source = check_det_dataset("coco128.yaml")
    train_value = source["train"]
    train_roots = train_value if isinstance(train_value, list) else [train_value]
    images = sorted({p for root in train_roots for p in Path(root).rglob("*") if p.is_file() and p.suffix.lower() in IMAGE_EXTENSIONS})
    if len(images) != 128:
        raise RuntimeError(f"Expected pinned COCO128 source set (128 images), found {len(images)}")
    labels = img2label_paths([str(path) for path in images])
    if not VIDEO.is_file():
        raise FileNotFoundError(f"Calibration video is missing: {VIDEO}")
    image_dir = DATASET / "images" / "train"
    label_dir = DATASET / "labels" / "train"
    if DATASET.exists():
        shutil.rmtree(DATASET)
    image_dir.mkdir(parents=True)
    label_dir.mkdir(parents=True)
    retained_labels = 0
    for index, (image_path, label_path) in enumerate(zip(images, labels, strict=True)):
        with Image.open(image_path) as source_image:
            source_image.convert("RGB").save(image_dir / f"coco_{index:03d}.jpg", "JPEG", quality=94)
        destination_label = label_dir / f"coco_{index:03d}.txt"
        if Path(label_path).is_file():
            shutil.copyfile(label_path, destination_label)
            retained_labels += 1
        else:
            destination_label.write_text("", encoding="utf-8")
    capture = cv2.VideoCapture(str(VIDEO))
    if not capture.isOpened():
        raise RuntimeError(f"OpenCV cannot open calibration video: {VIDEO}")
    frame_total = int(capture.get(cv2.CAP_PROP_FRAME_COUNT))
    if frame_total < VIDEO_FRAME_COUNT:
        capture.release()
        raise RuntimeError(f"Calibration video has only {frame_total} frames; need {VIDEO_FRAME_COUNT}")
    selected_frames = np.linspace(0, frame_total - 1, VIDEO_FRAME_COUNT, dtype=np.int64)
    try:
        for index, frame_number in enumerate(selected_frames):
            capture.set(cv2.CAP_PROP_POS_FRAMES, int(frame_number))
            ok, frame = capture.read()
            if not ok or frame is None:
                raise RuntimeError(f"Could not decode calibration video frame {int(frame_number)}")
            rgb = cv2.cvtColor(frame, cv2.COLOR_BGR2RGB)
            Image.fromarray(rgb).save(image_dir / f"video_{index:03d}.jpg", "JPEG", quality=94)
            (label_dir / f"video_{index:03d}.txt").write_text("", encoding="utf-8")
    finally:
        capture.release()
    count = len(list(image_dir.glob("*.jpg")))
    if count != 448 or count <= 300:
        raise RuntimeError(f"Expected 448 calibration images (128 COCO + 320 video), got {count}")
    data_yaml = DATASET / "calibration.yaml"
    payload = {"path": str(DATASET), "train": "images/train", "val": "images/train", "names": source["names"], "nc": source["nc"]}
    data_yaml.write_text(yaml.safe_dump(payload, sort_keys=False), encoding="utf-8")
    print(f"INT8 calibration candidate: {count} images (128 COCO images, {retained_labels} with labels + {VIDEO_FRAME_COUNT} video frames)")
    return data_yaml

def export_candidate(input_size: int, data_yaml: Path) -> None:
    print(f"Exporting research-only YOLO26n W8A8 candidate at {input_size} using 448 calibration images")
    model = YOLO("yolo26n.pt")
    exported = Path(model.export(format="litert", imgsz=input_size, batch=1, embed=1, nms=None, device="cpu", quantize=8, data=str(data_yaml), fraction=1.0))
    if not exported.is_file() or exported.stat().st_size == 0:
        raise FileNotFoundError(f"Ultralytics did not produce candidate: {exported}")
    destination = OUTPUT / f"yolo26n-{input_size}-w8a8-cal448-candidate.tflite"
    destination.parent.mkdir(parents=True, exist_ok=True)
    shutil.copyfile(exported, destination)
    interpreter = Interpreter(model_path=str(destination))
    interpreter.allocate_tensors()
    inputs, outputs = interpreter.get_input_details(), interpreter.get_output_details()
    expected_input = (1, 3, input_size, input_size)
    expected_detections = (1, 84, sum((input_size // stride) ** 2 for stride in (8, 16, 32)))
    expected_p3 = (1, 64, input_size // 8, input_size // 8)
    shapes = [tuple(int(v) for v in item["shape"]) for item in inputs + outputs]
    if len(inputs) != 1 or len(outputs) != 2 or shapes != [expected_input, expected_detections, expected_p3]:
        raise RuntimeError(f"Unexpected candidate tensor shapes at {input_size}: {shapes}")
    p3_dtype = outputs[1]["dtype"]
    if np.dtype(p3_dtype) != np.dtype(np.int8):
        raise RuntimeError(f"Candidate P3 must remain INT8, got {p3_dtype}")
    print(f"Verified research candidate {destination}: {shapes}; bytes={destination.stat().st_size}")

def main() -> None:
    calibration_yaml = build_calibration_dataset()
    for size in SIZES:
        export_candidate(size, calibration_yaml)

if __name__ == "__main__":
    main()
