#!/usr/bin/env python3
"""Read-only inventory and mask audit for semantic-segmentation datasets.

The source dataset is never modified. Reports are written to stdout (or an
optional JSON path); visual overlays are written only when explicitly asked.
Images and masks are paired by relative path after stripping configured suffixes.
"""
from __future__ import annotations

import argparse
import json
from collections import Counter
from pathlib import Path
from typing import Any

import numpy as np
from PIL import Image

IMAGE_EXTENSIONS = {".bmp", ".jpeg", ".jpg", ".png", ".tif", ".tiff", ".webp"}


def canonical_key(path: Path, root: Path, suffix: str) -> str:
    relative = path.relative_to(root)
    stem = relative.stem
    if suffix:
        if not stem.endswith(suffix):
            raise ValueError(f"{path} does not end with configured suffix {suffix!r}")
        stem = stem[: -len(suffix)]
    return (relative.parent / stem).as_posix()


def index_files(root: Path, suffix: str) -> tuple[dict[str, Path], list[str]]:
    if not root.is_dir():
        raise NotADirectoryError(root)
    indexed: dict[str, Path] = {}
    duplicates: list[str] = []
    for path in sorted(p for p in root.rglob("*") if p.is_file() and p.suffix.lower() in IMAGE_EXTENSIONS):
        key = canonical_key(path, root, suffix)
        if key in indexed:
            duplicates.append(key)
        else:
            indexed[key] = path
    return indexed, duplicates


def mask_counts(mask: Image.Image) -> tuple[str, Counter[str]]:
    array = np.asarray(mask)
    if array.ndim == 2:
        values, counts = np.unique(array, return_counts=True)
        return "indexed", Counter({str(int(value)): int(count) for value, count in zip(values, counts)})
    if array.ndim == 3 and array.shape[2] in (3, 4):
        rgb = array[:, :, :3].reshape(-1, 3)
        values, counts = np.unique(rgb, axis=0, return_counts=True)
        return "rgb", Counter({
            "#{:02x}{:02x}{:02x}".format(int(color[0]), int(color[1]), int(color[2])): int(count)
            for color, count in zip(values, counts)
        })
    raise ValueError(f"Unsupported mask shape: {array.shape}")


def overlay_image(image_path: Path, mask_path: Path, destination: Path, alpha: float) -> None:
    with Image.open(image_path) as source:
        base = source.convert("RGB")
    with Image.open(mask_path) as source_mask:
        mask = source_mask.copy()
    if mask.size != base.size:
        mask = mask.resize(base.size, Image.Resampling.NEAREST)
    array = np.asarray(mask)
    if array.ndim == 2:
        ids = array.astype(np.int64)
        colors = np.zeros((*ids.shape, 3), dtype=np.uint8)
        for value in np.unique(ids):
            if value == 0 or value == 255:
                continue
            # Stable, deterministic visualization only; not a class palette.
            seed = int(value) * 2654435761
            colors[ids == value] = ((seed >> 16) & 255, (seed >> 8) & 255, seed & 255)
        color_mask = Image.fromarray(colors, mode="RGB")
    else:
        color_mask = Image.fromarray(array[:, :, :3].astype(np.uint8), mode="RGB")
    result = Image.blend(base, color_mask, alpha)
    destination.parent.mkdir(parents=True, exist_ok=True)
    result.save(destination, format="PNG")


def audit(args: argparse.Namespace) -> dict[str, Any]:
    image_root = args.images.resolve()
    mask_root = args.masks.resolve()
    images, duplicate_images = index_files(image_root, args.image_suffix)
    masks, duplicate_masks = index_files(mask_root, args.mask_suffix)
    image_keys, mask_keys = set(images), set(masks)
    matched = sorted(image_keys & mask_keys)
    missing_masks = sorted(image_keys - mask_keys)
    orphan_masks = sorted(mask_keys - image_keys)
    class_pixels: Counter[str] = Counter()
    mask_modes: Counter[str] = Counter()
    image_sizes: Counter[str] = Counter()
    mask_sizes: Counter[str] = Counter()
    image_formats: Counter[str] = Counter()
    mask_formats: Counter[str] = Counter()
    image_bytes = 0
    mask_bytes = 0
    dimension_mismatches: list[str] = []
    corrupt_images: list[str] = []
    corrupt_masks: list[str] = []
    overlays_written: list[str] = []

    for key, path in images.items():
        try:
            with Image.open(path) as image:
                image.verify()
            with Image.open(path) as image:
                image_sizes[f"{image.width}x{image.height}"] += 1
                image_formats[str(image.format or path.suffix.lower().lstrip("."))] += 1
                image_bytes += path.stat().st_size
        except Exception as error:
            corrupt_images.append(f"{path}: {error}")

    valid_pairs = 0
    for key in matched:
        image_path, mask_path = images[key], masks[key]
        try:
            with Image.open(image_path) as image:
                image.verify()
            with Image.open(mask_path) as mask:
                mask.verify()
            with Image.open(mask_path) as mask:
                mode, counts = mask_counts(mask)
                mask_modes[mode] += 1
                mask_sizes[f"{mask.width}x{mask.height}"] += 1
                mask_formats[str(mask.format or mask_path.suffix.lower().lstrip("."))] += 1
                mask_bytes += mask_path.stat().st_size
                class_pixels.update(counts)
                with Image.open(image_path) as image:
                    if image.size != mask.size:
                        dimension_mismatches.append(
                            f"{key}: image={image.width}x{image.height}, mask={mask.width}x{mask.height}"
                        )
            valid_pairs += 1
            if args.overlay_dir and len(overlays_written) < args.overlays:
                destination = args.overlay_dir / (key.replace("/", "__") + ".png")
                overlay_image(image_path, mask_path, destination, args.overlay_alpha)
                overlays_written.append(str(destination))
        except Exception as error:
            corrupt_masks.append(f"{mask_path}: {error}")

    total_pixels = sum(class_pixels.values())
    classes = [
        {"raw_id_or_color": label, "pixels": count,
         "percent": round(100.0 * count / total_pixels, 6) if total_pixels else 0.0}
        for label, count in sorted(class_pixels.items(), key=lambda item: (-item[1], item[0]))
    ]
    return {
        "source_roots": {"images": str(image_root), "masks": str(mask_root)},
        "pairing": {
            "images": len(images), "masks": len(masks), "matched": len(matched),
            "valid_pairs": valid_pairs, "images_without_masks": missing_masks,
            "orphan_masks": orphan_masks, "duplicate_image_keys": duplicate_images,
            "duplicate_mask_keys": duplicate_masks,
        },
        "image_dimensions": dict(sorted(image_sizes.items())),
        "mask_dimensions": dict(sorted(mask_sizes.items())),
        "image_formats": dict(sorted(image_formats.items())),
        "mask_formats": dict(sorted(mask_formats.items())),
        "source_bytes": {"images": image_bytes, "masks": mask_bytes},
        "dimension_mismatches": dimension_mismatches,
        "mask_modes": dict(sorted(mask_modes.items())),
        "class_pixel_counts": classes,
        "corrupt_images": corrupt_images,
        "corrupt_masks_or_pairs": corrupt_masks,
        "overlays_written": overlays_written,
        "notes": [
            "Raw IDs/colors are reported as stored; no class-name mapping is inferred.",
            "Overlay colors for indexed masks are deterministic visualization colors, not a dataset palette.",
            "Source files are opened read-only; optional outputs are written outside the source roots.",
        ],
    }


def parse_args() -> argparse.Namespace:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--images", type=Path, required=True, help="Image directory")
    parser.add_argument("--masks", type=Path, required=True, help="Mask directory")
    parser.add_argument("--image-suffix", default="", help="Suffix removed from image stems before pairing")
    parser.add_argument("--mask-suffix", default="", help="Suffix removed from mask stems before pairing")
    parser.add_argument("--json", type=Path, help="Optional JSON report destination")
    parser.add_argument("--overlay-dir", type=Path, help="Optional directory for visual overlays")
    parser.add_argument("--overlays", type=int, default=24, help="Maximum overlays to write (default: 24)")
    parser.add_argument("--overlay-alpha", type=float, default=0.45, help="Overlay opacity, from 0 to 1")
    args = parser.parse_args()
    if args.overlays < 0:
        parser.error("--overlays must be non-negative")
    if not 0.0 <= args.overlay_alpha <= 1.0:
        parser.error("--overlay-alpha must be between 0 and 1")
    if args.json and args.json.resolve().is_relative_to(args.images.resolve()):
        parser.error("JSON report must be outside the source image directory")
    if args.json and args.json.resolve().is_relative_to(args.masks.resolve()):
        parser.error("JSON report must be outside the source mask directory")
    if args.overlay_dir:
        output = args.overlay_dir.resolve()
        if output.is_relative_to(args.images.resolve()) or output.is_relative_to(args.masks.resolve()):
            parser.error("Overlay output must be outside both source directories")
    return args


def main() -> None:
    args = parse_args()
    report = audit(args)
    rendered = json.dumps(report, ensure_ascii=False, indent=2)
    print(rendered)
    if args.json:
        args.json.parent.mkdir(parents=True, exist_ok=True)
        args.json.write_text(rendered + "\n", encoding="utf-8")
    if report["pairing"]["matched"] == 0:
        raise SystemExit("No image/mask pairs found; check directory roots and suffix options")


if __name__ == "__main__":
    main()
