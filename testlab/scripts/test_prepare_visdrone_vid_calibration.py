#!/usr/bin/env python3
"""Unit tests for official VisDrone-VID calibration preparation and audit."""
from __future__ import annotations

import json
import tempfile
import unittest
from pathlib import Path

from PIL import Image

from audit_visdrone_calibration import load_and_audit_manifest
from prepare_visdrone_vid_calibration import (
    PREPROCESSING, PROFILE, SCHEMA, build_split, choose_frames, find_layout,
)


class VisDroneVidPreparationTest(unittest.TestCase):
    def make_split(self, root: Path, sequence_names=("seq-a", "seq-b")) -> Path:
        sequence_root = root / "sequences"
        annotation_root = root / "annotations"
        for seq_index, name in enumerate(sequence_names):
            seq_dir = sequence_root / name
            seq_dir.mkdir(parents=True)
            rows = []
            for frame_index in range(1, 4):
                source_tag = sum(ord(char) for char in root.name) % 180
                Image.new("RGB", (48, 32), ((seq_index * 30 + source_tag) % 255, frame_index * 20, 10)).save(
                    seq_dir / f"{frame_index:07d}.jpg"
                )
                rows.append(f"{frame_index},1,2,3,10,12,1,{(seq_index % 10) + 1},0,0")
            annotation_root.mkdir(exist_ok=True)
            (annotation_root / f"{name}.txt").write_text("\n".join(rows) + "\n")
        return root

    def test_sampler_is_exact_and_covers_each_sequence(self):
        with tempfile.TemporaryDirectory() as temporary:
            sequences = find_layout(self.make_split(Path(temporary)))
            selected = choose_frames(sequences, 4, 2601)
            self.assertEqual(len(selected), 4)
            self.assertEqual({sequence["sequence_id"] for sequence, _ in selected},
                             {"seq-a", "seq-b"})

    def test_layout_parser_retains_original_visdrone_category(self):
        with tempfile.TemporaryDirectory() as temporary:
            sequences = find_layout(self.make_split(Path(temporary)))
            self.assertEqual(len(sequences), 2)
            self.assertEqual(sequences[0]["annotations"][1][0]["category_id"], 1)
            self.assertEqual(sequences[0]["annotations"][1][0]["category_name"], "pedestrian")

    def test_audit_accepts_disjoint_train_val_sequences(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            train_root = self.make_split(root / "train", ("train-a", "train-b"))
            val_root = self.make_split(root / "val", ("val-a",))
            train = find_layout(train_root)
            val = find_layout(val_root)
            bundle = root / "bundle"
            bundle.mkdir()
            train_frames, train_classes = build_split(train, 2, 1, "train", bundle)
            val_frames, val_classes = build_split(val, 1, 2, "val", bundle)
            common = {"schema": SCHEMA, "dataset_profile": PROFILE, "preprocessing": PREPROCESSING}
            heldout = {**common, "split": "val", "sequence_ids": ["val-a"],
                       "sequence_count": 1, "class_object_counts": val_classes,
                       "frames": val_frames}
            calibration = {**common, "split": "train", "sequence_ids": ["train-a", "train-b"],
                           "sequence_count": 2, "class_object_counts": train_classes,
                           "held_out": {"manifest": "held-out.json"}, "frames": train_frames}
            (bundle / "held-out.json").write_text(json.dumps(heldout))
            manifest = bundle / "calibration.json"
            manifest.write_text(json.dumps(calibration))
            report = load_and_audit_manifest(manifest, minimum_frames=1)
            self.assertEqual(report["dataset_profile"], PROFILE)
            self.assertEqual(report["held_out"]["sequence_ids"], ["val-a"])

    def test_audit_rejects_sequence_leakage(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            train_root = self.make_split(root / "train", ("same-seq",))
            val_root = self.make_split(root / "val", ("same-seq",))
            bundle = root / "bundle"
            bundle.mkdir()
            train_frames, train_classes = build_split(find_layout(train_root), 1, 1, "train", bundle)
            val_frames, val_classes = build_split(find_layout(val_root), 1, 2, "val", bundle)
            common = {"schema": SCHEMA, "dataset_profile": PROFILE, "preprocessing": PREPROCESSING}
            heldout = {**common, "split": "val", "sequence_ids": ["same-seq"],
                       "sequence_count": 1, "class_object_counts": val_classes, "frames": val_frames}
            calibration = {**common, "split": "train", "sequence_ids": ["same-seq"],
                           "sequence_count": 1, "class_object_counts": train_classes,
                           "held_out": {"manifest": "held-out.json"}, "frames": train_frames}
            (bundle / "held-out.json").write_text(json.dumps(heldout))
            manifest = bundle / "calibration.json"
            manifest.write_text(json.dumps(calibration))
            with self.assertRaisesRegex(ValueError, "sequence leakage"):
                load_and_audit_manifest(manifest, minimum_frames=1)


if __name__ == "__main__":
    unittest.main()
