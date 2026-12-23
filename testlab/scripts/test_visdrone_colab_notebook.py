#!/usr/bin/env python3
"""Regression tests for the Colab W8A8 notebook's VisDrone-VID contract."""

import json
import unittest
from pathlib import Path


NOTEBOOK = (
    Path(__file__).resolve().parents[1]
    / "notebooks"
    / "export_visdrone_yolo26_litert_colab.ipynb"
)


class VisDroneColabNotebookContractTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.notebook = json.loads(NOTEBOOK.read_text(encoding="utf-8"))
        cls.cells = "".join(
            "".join(cell.get("source", []))
            for cell in cls.notebook["cells"]
        )

    def test_notebook_has_valid_cell_structure(self):
        cells = self.notebook["cells"]
        self.assertGreaterEqual(len(cells), 16)
        self.assertTrue(all(
            cell.get("cell_type") in {"code", "markdown"}
            for cell in cells
        ))
        self.assertTrue(all(
            isinstance(cell.get("source", []), list)
            for cell in cells
        ))

    def test_notebook_accepts_colab_python_313(self):
        self.assertIn("sys.version_info < (3, 11)", self.cells)
        self.assertIn("sys.version_info >= (3, 14)", self.cells)
        self.assertIn("Use CPython 3.11, 3.12 or 3.13", self.cells)
        self.assertIn("litert-quantizer==0.13.0", self.cells)
        self.assertNotIn("ai-edge-quantizer", self.cells)
        self.assertIn('REPO_COMMIT = "3168effebffa2076f483597a2d2a2e441f0f938a"', self.cells)

    def test_dataset_download_has_colab_and_drive_fallback(self):
        self.assertIn("прямо в Colab runtime", self.cells)
        self.assertIn('DRIVE_ARCHIVE_DIR = Path("/content/drive/MyDrive/DroneGCS/visdrone")', self.cells)
        self.assertIn('drive.mount("/content/drive")', self.cells)
        self.assertIn("def is_readable_zip(path):", self.cells)
        self.assertIn("def obtain_archive(file_id, filename):", self.cells)
        self.assertIn("local_archive.unlink()", self.cells)
        self.assertIn("Создай в Google Drive копии двух официальных архивов", self.cells)
        dataset_cell = "".join(self.notebook["cells"][7]["source"])
        self.assertNotIn("files.upload()", dataset_cell)

    def test_manifest_assertions_match_official_vid_profile(self):
        self.assertIn('"visdrone-vid-train-val-v1"', self.cells)
        self.assertIn('quant["calibration_frame_count"] == 400', self.cells)
        self.assertIn('quant["held_out_frame_count"] == 400', self.cells)
        self.assertIn("train_sequences.isdisjoint(val_sequences)", self.cells)
        self.assertIn('quant["calibration_source_counts"] == {"visdrone_vid": 400}', self.cells)
        self.assertIn('quant["calibration_manifest_sha256"]', self.cells)
        self.assertIn('quant["held_out_manifest_sha256"]', self.cells)

    def test_notebook_contains_no_superseded_intersection_calibration_contract(self):
        self.assertNotIn("intersection-single-video-v1", self.cells)
        self.assertNotIn('quant["held_out_frame_count"] == 300', self.cells)


if __name__ == "__main__":
    unittest.main()
