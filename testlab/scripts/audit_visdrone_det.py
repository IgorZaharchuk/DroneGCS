#!/usr/bin/env python3
"""Read-only VisDrone2019-DET audit and deterministic YOLO-label conversion.

Expected split layout:
  SPLIT_ROOT/images/<image-name>.jpg
  SPLIT_ROOT/annotations/<image-name>.txt

Original archives and annotations are never modified. Conversion output is
optional and must be placed outside the source split.
"""
from __future__ import annotations

import argparse
import hashlib
import json
import math
from collections import Counter
from pathlib import Path
from typing import Any

SOURCE_CLASSES = {
    1: "pedestrian",
    2: "people",
    3: "bicycle",
    4: "car",
    5: "van",
    6: "truck",
    7: "tricycle",
    8: "awning-tricycle",
    9: "bus",
    10: "motor",
}
IGNORED_REGION_ID = 0
OTHERS_ID = 11
IMAGE_EXTENSIONS = {".jpg", ".jpeg", ".png"}


def sha256_file(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def parse_annotation(text: str, *, source: str = "<annotation>") -> list[dict[str, int]]:
    """Parse eight-column VisDrone DET GT rows without mutating source text."""
    rows: list[dict[str, int]] = []
    for line_number, raw in enumerate(text.splitlines(), 1):
        if not raw.strip():
            continue
        fields = [part.strip() for part in raw.split(",")]
        if len(fields) != 8:
            raise ValueError(f"{source}:{line_number}: expected 8 comma-separated fields, got {len(fields)}")
        try:
            left, top, width, height, score, category, truncation, occlusion = map(int, fields)
        except ValueError as error:
            raise ValueError(f"{source}:{line_number}: all eight VisDrone GT fields must be integers") from error
        if width < 0 or height < 0:
            raise ValueError(f"{source}:{line_number}: bbox width and height cannot be negative")
        if score not in (0, 1):
            raise ValueError(f"{source}:{line_number}: GT score must be 0 (ignored) or 1 (evaluated)")
        if category not in (IGNORED_REGION_ID, *SOURCE_CLASSES, OTHERS_ID):
            raise ValueError(f"{source}:{line_number}: unknown VisDrone category ID {category}")
        if truncation not in (0, 1):
            raise ValueError(f"{source}:{line_number}: GT truncation must be 0 or 1")
        if occlusion not in (0, 1, 2):
            raise ValueError(f"{source}:{line_number}: GT occlusion must be 0, 1 or 2")
        rows.append({
            "left": left, "top": top, "width": width, "height": height,
            "score": score, "category_id": category,
            "truncation": truncation, "occlusion": occlusion,
        })
    return rows


def convert_to_yolo(text: str, image_width: int, image_height: int, *, source: str = "<annotation>") -> str:
    """Convert eligible source classes to deterministic YOLO rows (0..9).

    Category 0 (ignored regions), category 11 (others), and GT score 0 rows
    are omitted. Source class ID is translated by exactly -1; no canonical
    class merging occurs in this training-label conversion.
    """
    if image_width <= 0 or image_height <= 0:
        raise ValueError("image dimensions must be positive")
    output: list[str] = []
    for row in parse_annotation(text, source=source):
        category = row["category_id"]
        if row["score"] == 0 or category in (IGNORED_REGION_ID, OTHERS_ID):
            continue
        if row["width"] == 0 or row["height"] == 0:
            continue
        cx = (row["left"] + row["width"] / 2.0) / image_width
        cy = (row["top"] + row["height"] / 2.0) / image_height
        width = row["width"] / image_width
        height = row["height"] / image_height
        values = (cx, cy, width, height)
        if not all(math.isfinite(value) and 0.0 <= value <= 1.0 for value in values):
            raise ValueError(f"{source}: bbox normalization is outside [0,1]: {values}")
        output.append(
            f"{category - 1} {cx:.6f} {cy:.6f} {width:.6f} {height:.6f}"
        )
    return "\n".join(output) + ("\n" if output else "")


def image_dimensions(path: Path) -> tuple[int, int]:
    try:
        from PIL import Image
    except ImportError as error:
        raise RuntimeError("Pillow is required for VisDrone image dimension checks") from error
    with Image.open(path) as image:
        image.verify()
    with Image.open(path) as image:
        return image.size


def audit_split(split_root: Path, archives: list[Path], labels_out: Path | None, *, split_name: str) -> dict[str, Any]:
    if split_name not in {"train", "val", "test-dev"}:
        raise ValueError("split_name must be one of: train, val, test-dev")
    if split_name == "test-dev" and labels_out is not None:
        raise ValueError("test-dev is evaluation-only and cannot be converted into training labels")
    root = split_root.resolve()
    image_root, annotation_root = root / "images", root / "annotations"
    if not image_root.is_dir() or not annotation_root.is_dir():
        raise NotADirectoryError(f"Expected images/ and annotations/ under {root}")

    images = {
        path.stem: path for path in sorted(image_root.rglob("*"))
        if path.is_file() and path.suffix.lower() in IMAGE_EXTENSIONS
    }
    annotations = {
        path.stem: path for path in sorted(annotation_root.rglob("*.txt")) if path.is_file()
    }
    image_keys, annotation_keys = set(images), set(annotations)
    matched = sorted(image_keys & annotation_keys)
    class_rows: Counter[str] = Counter()
    category_rows: Counter[str] = Counter()
    ignored_score_rows = ignored_region_rows = others_rows = 0
    degenerate_box_rows = 0
    valid_rows = 0
    corrupt_images: list[str] = []
    annotation_errors: list[str] = []
    dimensions: Counter[str] = Counter()
    labels_written: list[str] = []

    for key, image_path in images.items():
        try:
            width, height = image_dimensions(image_path)
            dimensions[f"{width}x{height}"] += 1
        except Exception as error:
            corrupt_images.append(f"{image_path.relative_to(root).as_posix()}: {error}")

    if labels_out is not None:
        destination = labels_out.resolve()
        if destination == root or root in destination.parents:
            raise ValueError("YOLO labels output must be outside the source split")
        destination.mkdir(parents=True, exist_ok=True)

    for key in matched:
        annotation_path = annotations[key]
        try:
            rows = parse_annotation(annotation_path.read_text(encoding="utf-8-sig"), source=str(annotation_path))
            width, height = image_dimensions(images[key])
            for row in rows:
                category = row["category_id"]
                category_rows[str(category)] += 1
                if row["width"] == 0 or row["height"] == 0:
                    degenerate_box_rows += 1
                if row["score"] == 0:
                    ignored_score_rows += 1
                elif category == IGNORED_REGION_ID:
                    ignored_region_rows += 1
                elif category == OTHERS_ID:
                    others_rows += 1
                elif row["width"] > 0 and row["height"] > 0:
                    class_rows[SOURCE_CLASSES[category]] += 1
                    valid_rows += 1
            if labels_out is not None:
                relative = annotations[key].relative_to(annotation_root)
                output_path = labels_out.resolve() / relative.with_suffix(".txt")
                output_path.parent.mkdir(parents=True, exist_ok=True)
                output_path.write_text(
                    convert_to_yolo(annotation_path.read_text(encoding="utf-8-sig"), width, height, source=str(annotation_path)),
                    encoding="utf-8",
                )
                labels_written.append(output_path.as_posix())
        except Exception as error:
            annotation_errors.append(f"{annotation_path.relative_to(root).as_posix()}: {error}")

    archive_records = []
    for archive in sorted(path.resolve() for path in archives):
        if not archive.is_file():
            raise FileNotFoundError(archive)
        archive_records.append({
            "path": str(archive),
            "size_bytes": archive.stat().st_size,
            "sha256": sha256_file(archive),
        })

    return {
        "dataset": "VisDrone2019-DET",
        "split_name": split_name,
        "split_root": str(root),
        "archives": archive_records,
        "inventory": {
            "images": len(images),
            "annotations": len(annotations),
            "matched_pairs": len(matched),
            "images_without_annotations": sorted(image_keys - annotation_keys),
            "annotations_without_images": sorted(annotation_keys - image_keys),
            "image_dimensions": dict(sorted(dimensions.items())),
        },
        "annotations": {
            "valid_source_class_rows": valid_rows,
            "source_class_rows": dict(sorted(class_rows.items())),
            "all_category_rows": dict(sorted(category_rows.items(), key=lambda item: int(item[0]))),
            "score_zero_rows": ignored_score_rows,
            "ignored_region_rows": ignored_region_rows,
            "others_rows": others_rows,
            "zero_area_box_rows": degenerate_box_rows,
            "corrupt_images": corrupt_images,
            "annotation_errors": annotation_errors,
        },
        "conversion": {
            "performed": labels_out is not None,
            "labels_written": labels_written,
            "class_id_rule": "VisDrone source category ID 1..10 -> YOLO training class ID 0..9 (source ID - 1)",
            "excluded": ["score=0", "category=0 ignored regions", "category=11 others"],
            "canonical_group_mapping_applied": False,
            "zero_area_boxes_excluded": True,
        },
        "source_classes": {str(key): value for key, value in SOURCE_CLASSES.items()},
        "notes": [
            "The source split is read-only; optional YOLO labels are written to a separate destination.",
            "No canonical 3-class merge is applied to training labels.",
            "test-dev must never be passed as a training or calibration split.",
            "Archive checksums identify the exact local archive bytes; obtain and record owner access/license terms separately.",
        ],
    }


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--split-root", type=Path, required=True)
    parser.add_argument("--split-name", choices=("train", "val", "test-dev"), required=True)
    parser.add_argument("--archive", type=Path, action="append", default=[])
    parser.add_argument("--labels-out", type=Path)
    parser.add_argument("--json", type=Path)
    args = parser.parse_args()
    report = audit_split(args.split_root, args.archive, args.labels_out, split_name=args.split_name)
    rendered = json.dumps(report, ensure_ascii=False, indent=2)
    print(rendered)
    if args.json:
        destination = args.json.resolve()
        source = args.split_root.resolve()
        if destination == source or source in destination.parents:
            parser.error("--json must be outside the source split")
        destination.parent.mkdir(parents=True, exist_ok=True)
        destination.write_text(rendered + "\n", encoding="utf-8")
    if report["inventory"]["matched_pairs"] == 0:
        raise SystemExit("No image/annotation pairs found")


if __name__ == "__main__":
    main()
