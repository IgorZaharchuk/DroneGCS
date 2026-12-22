#!/usr/bin/env python3
"""Prepare sequence-disjoint VisDrone-VID W8A8 calibration and held-out manifests.

Point --dataset-root at an extracted VisDrone2019-VID tree containing train/
and val/ (or separate roots via the two flags). Archives are not downloaded
automatically: their official distribution is large and access/URLs may change.
The script samples frames deterministically across sequences and retains source
annotations and original VisDrone category IDs for auditability.
"""
from __future__ import annotations

import argparse
import hashlib
import json
import random
import shutil
from collections import Counter
from pathlib import Path

SCHEMA = "dronegcs.visdrone-calibration.v1"
PROFILE = "visdrone-vid-train-val-v1"
PREPROCESSING = {
    "id": "dronegcs.bottom-center-square-rgb1024.v1",
    "crop": "bottom-centred square",
    "resize": "bilinear half-pixel",
    "size": 1024,
    "normalization": "RGB float32 [0,1]",
}
CLASS_NAMES = {
    1: "pedestrian", 2: "people", 3: "bicycle", 4: "car", 5: "van",
    6: "truck", 7: "tricycle", 8: "awning-tricycle", 9: "bus", 10: "motor",
}
IMAGE_EXTENSIONS = {".jpg", ".jpeg", ".png"}


def sha256_file(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def find_layout(root: Path):
    root = root.resolve(strict=True)
    sequence_root = next((p for p in (root / "sequences", root / "Sequences", root)
                          if p.is_dir() and any(x.is_dir() for x in p.iterdir())), None)
    annotation_root = next((p for p in (root / "annotations", root / "Annotations")
                            if p.is_dir()), None)
    if sequence_root is None or annotation_root is None:
        raise ValueError(f"Cannot identify VisDrone-VID sequences/annotations under {root}")
    result = []
    for seq_dir in sorted(p for p in sequence_root.iterdir() if p.is_dir()):
        annotation = annotation_root / f"{seq_dir.name}.txt"
        if not annotation.is_file():
            matches = list(annotation_root.glob(f"{seq_dir.name}.*"))
            if len(matches) != 1 or not matches[0].is_file():
                raise ValueError(f"Missing/ambiguous annotation for sequence {seq_dir.name}")
            annotation = matches[0]
        images = sorted(p for p in seq_dir.iterdir()
                        if p.is_file() and p.suffix.lower() in IMAGE_EXTENSIONS)
        if not images:
            raise ValueError(f"No images in sequence {seq_dir}")
        by_index = {}
        for image in images:
            stem = image.stem
            if not stem.isdigit():
                raise ValueError(f"Non-numeric frame filename {image.name} in {seq_dir.name}")
            index = int(stem)
            if index in by_index:
                raise ValueError(f"Duplicate frame index {index} in {seq_dir.name}")
            by_index[index] = image
        annotations = {}
        for line_no, line in enumerate(annotation.read_text(encoding="utf-8-sig").splitlines(), 1):
            if not line.strip():
                continue
            fields = [x.strip() for x in line.split(",")]
            if len(fields) < 10:
                raise ValueError(f"{annotation}:{line_no}: expected 10 VisDrone fields")
            frame_index, category = int(fields[0]), int(fields[7])
            if frame_index not in by_index:
                raise ValueError(f"{annotation}:{line_no}: annotation frame {frame_index} has no image")
            annotations.setdefault(frame_index, []).append({
                "target_id": int(fields[1]), "bbox": [float(x) for x in fields[2:6]],
                "score": float(fields[6]), "category_id": category,
                "category_name": CLASS_NAMES.get(category, "ignored"),
                "truncation": int(fields[8]), "occlusion": int(fields[9]),
            })
        result.append({
            "sequence_id": seq_dir.name, "annotation": annotation,
            "annotation_sha256": sha256_file(annotation),
            "images": by_index, "annotations": annotations,
        })
    if not result:
        raise ValueError(f"No sequences found under {root}")
    return result


def choose_frames(sequences, count: int, seed: int):
    rng = random.Random(seed)
    candidates = []
    # Round-robin across sequences first, then temporal quantiles within each.
    per_sequence = []
    for sequence in sequences:
        indices = sorted(sequence["images"])
        per_sequence.append((sequence, indices))
    selected = []
    for sequence, indices in per_sequence:
        selected.append((sequence, indices))
    total = sum(len(indices) for _, indices in selected)
    if count > total:
        raise ValueError(f"Requested {count} frames, only {total} available")
    # Deterministic global quantile sampling, then enforce sequence coverage.
    chosen = set()
    for rank in range(count):
        global_pos = int((rank + 0.5) * total / count)
        offset = 0
        for sequence, indices in selected:
            if global_pos < offset + len(indices):
                chosen.add((sequence["sequence_id"], indices[global_pos - offset]))
                break
            offset += len(indices)
    # Ensure every sequence is represented when budget permits.
    if count >= len(sequences):
        for sequence, indices in selected:
            if not any(seq == sequence["sequence_id"] for seq, _ in chosen):
                chosen.add((sequence["sequence_id"], indices[len(indices) // 2]))
        if len(chosen) > count:
            chosen = set(sorted(chosen)[:count])
        if len(chosen) < count:
            for sequence, indices in selected:
                for idx in indices:
                    if (sequence["sequence_id"], idx) not in chosen:
                        chosen.add((sequence["sequence_id"], idx))
                        if len(chosen) == count:
                            break
                if len(chosen) == count:
                    break
    lookup = {s["sequence_id"]: s for s in sequences}
    return [(lookup[sid], index) for sid, index in sorted(chosen)]


def build_split(sequences, count: int, seed: int, split: str, output: Path):
    from PIL import Image
    output.mkdir(parents=True, exist_ok=True)
    selected = choose_frames(sequences, count, seed)
    frames, class_counts = [], Counter()
    for sequence, frame_index in selected:
        source_image = sequence["images"][frame_index]
        image_dir = output / "images" / split / sequence["sequence_id"]
        image_dir.mkdir(parents=True, exist_ok=True)
        image = image_dir / source_image.name
        if not image.exists():
            shutil.copy2(source_image, image)
        annotation_dir = output / "annotations" / split
        annotation_dir.mkdir(parents=True, exist_ok=True)
        annotation_copy = annotation_dir / (sequence["sequence_id"] + ".txt")
        if not annotation_copy.exists():
            shutil.copy2(sequence["annotation"], annotation_copy)
        with Image.open(image) as im:
            im.verify()
        annotations = sequence["annotations"].get(frame_index, [])
        for item in annotations:
            if item["category_id"] in CLASS_NAMES:
                class_counts[item["category_id"]] += 1
        frames.append({
            "id": f"visdrone-vid-{split}-{sequence['sequence_id']}-{frame_index:07d}",
            "image": str(image.relative_to(output.parent)),
            "source": "visdrone_vid",
            "session_id": sequence["sequence_id"],
            "sequence_id": sequence["sequence_id"],
            "frame_index": frame_index,
            "timestamp_ms": None,
            "sha256": sha256_file(image),
            "annotation": str(annotation_copy.relative_to(output.parent)),
            "annotation_sha256": sequence["annotation_sha256"],
            "objects": annotations,
        })
    return frames, dict(sorted(class_counts.items()))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--train-root", type=Path, required=True)
    parser.add_argument("--val-root", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--calibration-frames", type=int, default=400)
    parser.add_argument("--held-out-frames", type=int, default=400)
    args = parser.parse_args()
    if args.calibration_frames < 300 or args.held_out_frames < 300:
        parser.error("Both splits must contain at least 300 frames")
    output = args.output.resolve()
    output.mkdir(parents=True, exist_ok=True)
    train, val = find_layout(args.train_root), find_layout(args.val_root)
    train_ids, val_ids = {s["sequence_id"] for s in train}, {s["sequence_id"] for s in val}
    if train_ids & val_ids:
        raise RuntimeError(f"Sequence leakage across train/val: {sorted(train_ids & val_ids)}")
    cal_frames, cal_classes = build_split(train, args.calibration_frames, 2601, "train", output)
    val_frames, val_classes = build_split(val, args.held_out_frames, 2602, "val", output)
    common = {"schema": SCHEMA, "dataset_profile": PROFILE, "preprocessing": PREPROCESSING}
    val_manifest = {**common, "split": "val", "sequence_ids": sorted(val_ids),
                    "sequence_count": len(val_ids), "class_object_counts": val_classes,
                    "frames": val_frames}
    cal_manifest = {**common, "split": "train", "sequence_ids": sorted(train_ids),
                    "sequence_count": len(train_ids), "class_object_counts": cal_classes,
                    "held_out": {"manifest": "held-out-val.json"},
                    "frames": cal_frames}
    (output / "held-out-val.json").write_text(json.dumps(val_manifest, indent=2, sort_keys=True) + "\n")
    (output / "calibration-train.json").write_text(json.dumps(cal_manifest, indent=2, sort_keys=True) + "\n")
    print(json.dumps({
        "dataset_profile": PROFILE, "calibration_frames": len(cal_frames),
        "held_out_frames": len(val_frames), "train_sequences": len(train_ids),
        "val_sequences": len(val_ids), "train_sequence_ids": sorted(train_ids),
        "val_sequence_ids": sorted(val_ids), "calibration_class_object_counts": cal_classes,
        "held_out_class_object_counts": val_classes,
        "sequence_disjoint": not bool(train_ids & val_ids),
        "calibration_manifest": str(output / "calibration-train.json"),
        "held_out_manifest": str(output / "held-out-val.json"),
    }, indent=2))


if __name__ == "__main__":
    main()
