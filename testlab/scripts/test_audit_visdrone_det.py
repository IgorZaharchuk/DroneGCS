from __future__ import annotations

import sys
import tempfile
import unittest
from pathlib import Path

from PIL import Image

sys.path.insert(0, str(Path(__file__).resolve().parent))
from audit_visdrone_det import audit_split, convert_to_yolo, parse_annotation


class VisDroneDetAuditTests(unittest.TestCase):
    def test_source_category_ids_and_ignored_rows(self) -> None:
        text = (
            "10,20,30,40,1,1,0,0\n"
            "20,30,10,20,1,10,1,2\n"
            "0,0,100,100,1,0,0,0\n"
            "1,2,3,4,1,11,0,0\n"
            "2,3,4,5,0,3,0,0\n"
        )
        rows = parse_annotation(text)
        self.assertEqual([row["category_id"] for row in rows], [1, 10, 0, 11, 3])
        labels = convert_to_yolo(text, 100, 100)
        self.assertEqual(labels.splitlines(), [
            "0 0.250000 0.400000 0.300000 0.400000",
            "9 0.250000 0.400000 0.100000 0.200000",
        ])

    def test_conversion_is_deterministic_and_does_not_merge_classes(self) -> None:
        text = "0,0,10,10,1,3,0,0\n0,0,10,10,1,10,0,0\n"
        first = convert_to_yolo(text, 20, 20)
        second = convert_to_yolo(text, 20, 20)
        self.assertEqual(first, second)
        self.assertEqual([line.split()[0] for line in first.splitlines()], ["2", "9"])


    def test_zero_area_boxes_are_audited_but_not_converted(self) -> None:
        text = (
            "10,20,0,40,1,1,0,0\n"
            "10,20,30,0,1,3,0,0\n"
            "10,20,30,40,1,4,0,0\n"
        )
        self.assertEqual(len(parse_annotation(text)), 3)
        labels = convert_to_yolo(text, 100, 100)
        self.assertEqual(labels.splitlines(), [
            "3 0.250000 0.400000 0.300000 0.400000",
        ])


    def test_test_dev_is_audit_only(self) -> None:
        with tempfile.TemporaryDirectory() as temporary:
            base = Path(temporary)
            split = base / "VisDrone2019-DET-test-dev"
            (split / "images").mkdir(parents=True)
            (split / "annotations").mkdir()
            Image.new("RGB", (20, 20)).save(split / "images" / "000001.jpg")
            (split / "annotations" / "000001.txt").write_text(
                "1,1,5,5,1,1,0,0\\n", encoding="utf-8"
            )
            with self.assertRaisesRegex(ValueError, "evaluation-only"):
                audit_split(split, [], base / "labels", split_name="test-dev")
            report = audit_split(split, [], None, split_name="test-dev")
            self.assertEqual(report["split_name"], "test-dev")
            self.assertFalse(report["conversion"]["performed"])

    def test_invalid_rows_fail_closed(self) -> None:
        for text in (
            "1,2,3,4,1,12,0,0",
            "1,2,-1,4,1,1,0,0",
            "1,2,3,4,2,1,0,0",
            "1,2,3,4,1,1,2,0",
            "1,2,3,4,1,1,0,3",
            "1,2,3,4,1,1,0",
        ):
            with self.subTest(text=text), self.assertRaises(ValueError):
                parse_annotation(text)

    def test_audit_pairs_images_and_annotations_and_writes_separate_labels(self) -> None:
        with tempfile.TemporaryDirectory() as temporary:
            base = Path(temporary)
            split = base / "VisDrone2019-DET-train"
            (split / "images").mkdir(parents=True)
            (split / "annotations").mkdir()
            Image.new("RGB", (100, 80)).save(split / "images" / "000001.jpg")
            (split / "annotations" / "000001.txt").write_text(
                "10,20,30,40,1,1,0,0\n0,0,10,10,1,0,0,0\n10,20,0,40,1,3,0,0\n",
                encoding="utf-8",
            )
            labels = base / "converted-labels"
            report = audit_split(split, [], labels, split_name="train")
            self.assertEqual(report["inventory"]["matched_pairs"], 1)
            self.assertEqual(report["annotations"]["valid_source_class_rows"], 1)
            self.assertEqual(report["annotations"]["ignored_region_rows"], 1)
            self.assertEqual(report["annotations"]["zero_area_box_rows"], 1)
            self.assertEqual((labels / "000001.txt").read_text(), "0 0.250000 0.500000 0.300000 0.500000\n")
            self.assertTrue((split / "annotations" / "000001.txt").is_file())


if __name__ == "__main__":
    unittest.main()
