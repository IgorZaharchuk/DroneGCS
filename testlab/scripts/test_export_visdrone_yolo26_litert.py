import unittest

from export_visdrone_yolo26_litert import (
    expected_detection_candidates,
    validate_source_shapes,
)


class VisDroneLiteRTExportShapeTests(unittest.TestCase):
    def test_1024_square_input_has_21504_raw_candidates(self):
        self.assertEqual(expected_detection_candidates(1024), 21504)

    def test_1280_square_input_has_expected_three_scale_candidates(self):
        self.assertEqual(expected_detection_candidates(1280), 33600)

    def test_rejects_non_multiple_of_32_input(self):
        with self.assertRaises(ValueError):
            expected_detection_candidates(1023)

    def test_accepts_ten_class_raw_head_and_spatial_p3(self):
        validate_source_shapes(
            detection_shape=(1, 14, 21504),
            p3_shape=(1, 128, 128, 128),
            imgsz=1024,
        )

    def test_rejects_wrong_detection_attribute_count(self):
        with self.assertRaises(RuntimeError):
            validate_source_shapes(
                detection_shape=(1, 15, 21504),
                p3_shape=(1, 128, 128, 128),
                imgsz=1024,
            )

    def test_rejects_wrong_candidate_count(self):
        with self.assertRaises(RuntimeError):
            validate_source_shapes(
                detection_shape=(1, 14, 6400),
                p3_shape=(1, 128, 128, 128),
                imgsz=1024,
            )

    def test_rejects_pooled_or_wrong_stride_p3(self):
        with self.assertRaises(RuntimeError):
            validate_source_shapes(
                detection_shape=(1, 14, 21504),
                p3_shape=(1, 128, 1, 1),
                imgsz=1024,
            )


if __name__ == "__main__":
    unittest.main()
