#!/usr/bin/env python3
"""Build a >300-view INT8 calibration candidate without replacing Production weights.

The source scenes are COCO128; two deterministic photometric variants per scene
produce 384 calibration views. This improves illumination/color coverage but does
not claim 384 independent scenes. The candidate is research-only until evaluated.
"""
from __future__ import annotations
import shutil
from pathlib import Path
import numpy as np
import yaml
from PIL import Image, ImageEnhance
from ai_edge_litert.interpreter import Interpreter
from ultralytics import YOLO
from ultralytics.data.utils import check_det_dataset, img2label_paths

ROOT = Path(__file__).resolve().parents[2]
OUTPUT = ROOT / "build" / "yolo-calibration-candidate"
DATASET = OUTPUT / "dataset"
SIZES = (960, 1280)
IMAGE_EXTENSIONS = {".jpg", ".jpeg", ".png", ".bmp", ".webp"}

def photometric_variant(image: Image.Image, index: int, variant: int) -> Image.Image:
    """Deterministic camera-like exposure and color variation; geometry is unchanged."""
    if variant == 0:
        return image.copy()
    if variant == 1:
        result = ImageEnhance.Brightness(image).enhance(0.72 + (index % 7) * 0.075)
        result = ImageEnhance.Contrast(result).enhance(0.82 + (index % 5) * 0.085)
        return ImageEnhance.Color(result).enhance(0.70 + (index % 6) * 0.10)
    result = ImageEnhance.Brightness(image).enhance(1.18 - (index % 6) * 0.065)
    result = ImageEnhance.Contrast(result).enhance(1.16 - (index % 5) * 0.065)
    hsv = np.asarray(result.convert("HSV")).copy()
    hsv[..., 0] = (hsv[..., 0].astype(np.uint16) + (index * 7 + 9) % 24).astype(np.uint8)
    return Image.fromarray(hsv, mode="HSV").convert("RGB")

def build_calibration_dataset() -> Path:
    source = check_det_dataset("coco128.yaml")
    train_value = source["train"]
    train_roots = train_value if isinstance(train_value, list) else [train_value]
    images = sorted({p for root in train_roots for p in Path(root).rglob("*")
                     if p.is_file() and p.suffix.lower() in IMAGE_EXTENSIONS})
    if len(images) != 128:
        raise RuntimeError(f"Expected pinned COCO128 source set (128 images), found {len(images)}")
    labels = img2label_paths([str(path) for path in images])
    missing = [label for label in labels if not Path(label).is_file()]
    if missing:
        raise FileNotFoundError(f"COCO128 labels missing, first: {missing[0]}")
    image_dir = DATASET / "images" / "train"
    label_dir = DATASET / "labels" / "train"
    if DATASET.exists():
        shutil.rmtree(DATASET)
    image_dir.mkdir(parents=True)
    label_dir.mkdir(parents=True)
    count = 0
    for index, (image_path, label_path) in enumerate(zip(images, labels, strict=True)):
        with Image.open(image_path) as source_image:
            rgb = source_image.convert("RGB")
            for variant in range(3):
                stem = f"scene{index:03d}_view{variant}"
                photometric_variant(rgb, index, variant).save(image_dir / f"{stem}.jpg", "JPEG", quality=94, optimize=True)
                shutil.copyfile(label_path, label_dir / f"{stem}.txt")
                count += 1
    if count <= 300:
        raise RuntimeError(f"Calibration dataset must exceed 300 views, got {count}")
    data_yaml = DATASET / "calibration.yaml"
    payload = {"path": str(DATASET), "train": "images/train", "val": "images/train",
               "names": source["names"], "nc": source["nc"]}
    data_yaml.write_text(yaml.safe_dump(payload, sort_keys=False), encoding="utf-8")
    print(f"INT8 calibration candidate: {count} deterministic views from {len(images)} COCO128 scenes")
    return data_yaml

def export_candidate(input_size: int, data_yaml: Path) -> None:
    print(f"Exporting research-only YOLO26n W8A8 candidate at {input_size} using >300 calibration views")
    model = YOLO("yolo26n.pt")
    exported = Path(model.export(format="litert", imgsz=input_size, batch=1, embed=1, nms=None,
                                 device="cpu", quantize=8, data=str(data_yaml), fraction=1.0))
    if not exported.is_file() or exported.stat().st_size == 0:
        raise FileNotFoundError(f"Ultralytics did not produce candidate: {exported}")
    destination = OUTPUT / f"yolo26n-{input_size}-w8a8-cal384-candidate.tflite"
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
    if np.dtype(outputs[1]["dtype"]) != np.dtype(np.int8):
        raise RuntimeError(f"Candidate P3 must remain INT8, got {outputs[1][chr(100)+chr(116)+chr(121)+chr(112)+chr(101)]}")
    print(f"Verified research candidate {destination}: {shapes}; bytes={destination.stat().st_size}")

def main() -> None:
    calibration_yaml = build_calibration_dataset()
    for size in SIZES:
        export_candidate(size, calibration_yaml)

if __name__ == "__main__":
    main()
