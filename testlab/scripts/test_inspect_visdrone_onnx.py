import importlib.util
import unittest
from pathlib import Path

SCRIPT = Path(__file__).with_name("inspect_visdrone_onnx.py")
SPEC = importlib.util.spec_from_file_location("inspect_visdrone_onnx", SCRIPT)
MODULE = importlib.util.module_from_spec(SPEC)
assert SPEC.loader is not None
SPEC.loader.exec_module(MODULE)


class VisDroneOnnxInspectorTests(unittest.TestCase):
    def test_exact_ten_visdrone_labels(self):
        metadata = {"names": __import__("json").dumps(MODULE.EXPECTED_CLASSES)}
        self.assertEqual(MODULE.parse_labels(metadata), list(MODULE.EXPECTED_CLASSES))

    def test_dictionary_labels_are_sorted_by_numeric_class_id(self):
        metadata = {"names": '{"1":"people","0":"pedestrian"}'}
        self.assertEqual(MODULE.parse_labels(metadata), ["pedestrian", "people"])

    def test_unknown_labels_are_not_guessed(self):
        self.assertIsNone(MODULE.parse_labels({"task": "detect"}))

    def test_raw_yolo_output_candidate_is_distinguished(self):
        outputs = [{"name": "output0", "shape": [1, 14, 8400]}]
        self.assertEqual(
            MODULE.output_interpretation(outputs)[0]["interpretation"],
            "raw_yolo_candidate_4_box_channels_plus_10_classes",
        )

    def test_end_to_end_output_candidate_is_distinguished(self):
        outputs = [{"name": "detections", "shape": [1, 300, 6]}]
        self.assertEqual(
            MODULE.output_interpretation(outputs)[0]["interpretation"],
            "end_to_end_detection_candidate_xyxy_score_class",
        )

    def test_rank_four_output_is_not_claimed_to_be_p3(self):
        outputs = [{"name": "features", "shape": [1, 64, 160, 160]}]
        self.assertEqual(
            MODULE.output_interpretation(outputs)[0]["interpretation"],
            "spatial_feature_or_map_output",
        )


if __name__ == "__main__":
    unittest.main()
