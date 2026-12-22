from __future__ import annotations

import sys
import tempfile
import unittest
from pathlib import Path

import numpy as np
from PIL import Image

sys.path.insert(0, str(Path(__file__).resolve().parent))
from audit_segmentation_dataset import index_files, mask_counts, overlay_image


class SegmentationDatasetAuditTests(unittest.TestCase):
    def test_pairs_by_relative_stem_and_suffix(self) -> None:
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            (root / "images" / "train").mkdir(parents=True)
            (root / "masks" / "train").mkdir(parents=True)
            image_path = root / "images" / "train" / "scene_001.png"
            mask_path = root / "masks" / "train" / "scene_001_labelIds.png"
            Image.new("RGB", (4, 3)).save(image_path)
            Image.new("L", (4, 3)).save(mask_path)
            images, _ = index_files(root / "images", "")
            masks, _ = index_files(root / "masks", "_labelIds")
            self.assertEqual(set(images), {"train/scene_001"})
            self.assertEqual(set(images), set(masks))

    def test_indexed_mask_pixel_counts(self) -> None:
        mask = Image.fromarray(np.array([[0, 1, 1], [2, 2, 2]], dtype=np.uint8))
        mode, counts = mask_counts(mask)
        self.assertEqual(mode, "indexed")
        self.assertEqual(counts, {"0": 1, "1": 2, "2": 3})

    def test_rgb_mask_pixel_counts(self) -> None:
        mask = Image.fromarray(np.array(
            [[[0, 0, 0], [255, 0, 0]], [[255, 0, 0], [0, 255, 0]]],
            dtype=np.uint8,
        ))
        mode, counts = mask_counts(mask)
        self.assertEqual(mode, "rgb")
        self.assertEqual(counts, {"#000000": 1, "#ff0000": 2, "#00ff00": 1})

    def test_overlay_is_written_separately_from_source(self) -> None:
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            image_path = root / "image.png"
            mask_path = root / "mask.png"
            output_path = root / "output" / "overlay.png"
            Image.new("RGB", (4, 4), (10, 20, 30)).save(image_path)
            Image.fromarray(np.ones((4, 4), dtype=np.uint8)).save(mask_path)
            before = image_path.read_bytes()
            overlay_image(image_path, mask_path, output_path, 0.5)
            self.assertTrue(output_path.is_file())
            self.assertEqual(image_path.read_bytes(), before)


if __name__ == "__main__":
    unittest.main()
