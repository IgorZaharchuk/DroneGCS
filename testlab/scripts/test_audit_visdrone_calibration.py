from __future__ import annotations

import hashlib
import json
import sys
import tempfile
import unittest
from pathlib import Path

from PIL import Image

sys.path.insert(0, str(Path(__file__).resolve().parent))
from audit_visdrone_calibration import PREPROCESSING_PROFILE, SCHEMA, load_and_audit_manifest


class VisDroneCalibrationAuditTests(unittest.TestCase):
    def _dataset(self, root: Path, count: int = 4) -> Path:
        frames = []
        image_root = root / "frames"
        image_root.mkdir()
        for index in range(count):
            image_path = image_root / f"frame-{index}.png"
            Image.new("RGB", (64, 48), (index * 30, index * 20, index * 10)).save(image_path)
            frames.append({
                "id": f"frame-{index}",
                "image": f"frames/{image_path.name}",
                "source": "visdrone" if index % 2 == 0 else "walksnail_uvc",
                "session_id": f"session-{index % 2}",
                "sha256": hashlib.sha256(image_path.read_bytes()).hexdigest(),
            })
        manifest = root / "calibration.json"
        manifest.write_text(json.dumps({"schema": SCHEMA, "preprocessing": PREPROCESSING_PROFILE, "frames": frames}), encoding="utf-8")
        return manifest

    def test_valid_dataset_reports_hashes_sources_and_sessions(self) -> None:
        with tempfile.TemporaryDirectory() as temporary:
            manifest = self._dataset(Path(temporary))
            report = load_and_audit_manifest(manifest, minimum_frames=4)
            self.assertEqual(report["frame_count"], 4)
            self.assertEqual(report["unique_image_count"], 4)
            self.assertEqual(report["session_count"], 2)
            self.assertEqual(report["source_counts"], {"visdrone": 2, "walksnail_uvc": 2})
            self.assertEqual(len(report["manifest_sha256"]), 64)

    def test_rejects_duplicate_frame_ids(self) -> None:
        with tempfile.TemporaryDirectory() as temporary:
            manifest = self._dataset(Path(temporary))
            data = json.loads(manifest.read_text())
            data["frames"][1]["id"] = data["frames"][0]["id"]
            manifest.write_text(json.dumps(data))
            with self.assertRaisesRegex(ValueError, "Duplicate frame id"):
                load_and_audit_manifest(manifest, minimum_frames=4)

    def test_rejects_checksum_mismatch(self) -> None:
        with tempfile.TemporaryDirectory() as temporary:
            manifest = self._dataset(Path(temporary))
            data = json.loads(manifest.read_text())
            data["frames"][0]["sha256"] = "0" * 64
            manifest.write_text(json.dumps(data))
            with self.assertRaisesRegex(ValueError, "sha256 mismatch"):
                load_and_audit_manifest(manifest, minimum_frames=4)

    def test_requires_both_visdrone_and_real_camera_sources(self) -> None:
        with tempfile.TemporaryDirectory() as temporary:
            manifest = self._dataset(Path(temporary))
            data = json.loads(manifest.read_text())
            for frame in data["frames"]:
                frame["source"] = "visdrone"
            manifest.write_text(json.dumps(data))
            with self.assertRaisesRegex(ValueError, "must include both"):
                load_and_audit_manifest(manifest, minimum_frames=4)

    def test_rejects_paths_outside_manifest_directory(self) -> None:
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            manifest = self._dataset(root)
            data = json.loads(manifest.read_text())
            data["frames"][0]["image"] = "../outside.png"
            manifest.write_text(json.dumps(data))
            with self.assertRaises((ValueError, FileNotFoundError)):
                load_and_audit_manifest(manifest, minimum_frames=4)

    def test_rejects_preprocessing_mismatch(self) -> None:
        with tempfile.TemporaryDirectory() as temporary:
            manifest = self._dataset(Path(temporary))
            data = json.loads(manifest.read_text())
            data["preprocessing"]["size"] = 960
            manifest.write_text(json.dumps(data))
            with self.assertRaisesRegex(ValueError, "preprocessing"):
                load_and_audit_manifest(manifest, minimum_frames=4)

    def test_rejects_insufficient_frames(self) -> None:
        with tempfile.TemporaryDirectory() as temporary:
            manifest = self._dataset(Path(temporary), count=2)
            with self.assertRaisesRegex(ValueError, "at least 3"):
                load_and_audit_manifest(manifest, minimum_frames=3)


if __name__ == "__main__":
    unittest.main()
