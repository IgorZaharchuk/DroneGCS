#!/usr/bin/env python3
"""Export a YOLO26n Hybrid 10-class checkpoint as FP32 reference or calibrated W8A8 LiteRT.

The checkpoint is loaded with PyTorch's restricted weights-only unpickler.
No checkpoint code is executed through weights_only=False. The export returns:
  output0: raw one-to-one YOLO26 detections [1, 14, N] + 10 scores
  output1: spatial stride-8 P3 feature map [1, C, H/8, W/8]
W8A8 normalizes only the four box-coordinate channels to [0,1]; its sidecar
manifest makes this different output semantic explicit for the runtime adapter.

This is an offline exporter. It never uploads or copies model weights to GitHub.
Run in a trusted Linux x86_64 environment with Python 3.11–3.13, torch and the
pinned Ultralytics 8.4.90 / LiteRT exporter dependencies installed.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import sys
from datetime import datetime, timezone
from pathlib import Path
from typing import Any

EXPECTED_NAMES = [
    "person", "car", "bus", "truck", "two_three_wheeler",
    "airplane", "bird", "train", "boat", "animal",
]


def expected_detection_candidates(imgsz: int) -> int:
    if imgsz < 32 or imgsz % 32:
        raise ValueError("imgsz must be a positive multiple of 32")
    return sum((imgsz // stride) ** 2 for stride in (8, 16, 32))


def validate_source_shapes(detection_shape, p3_shape, imgsz: int) -> None:
    expected_candidates = expected_detection_candidates(imgsz)
    if tuple(detection_shape) != (1, 14, expected_candidates):
        raise RuntimeError(
            f"Unexpected raw detection shape {tuple(detection_shape)}; "
            f"expected [1,14,{expected_candidates}]"
        )
    if len(p3_shape) != 4 or tuple(p3_shape) != (1, 64, imgsz // 8, imgsz // 8):
        raise RuntimeError(
            f"YOLO26n Hybrid P3 contract mismatch: got {tuple(p3_shape)}, "
            f"expected (1,64,{imgsz // 8},{imgsz // 8})"
        )
    # This checkpoint is YOLO26n: P3 is natively 64 channels. Do not
    # silently accept another architecture or pad/truncate feature channels.
    if tuple(p3_shape[2:]) != (imgsz // 8, imgsz // 8):
        raise RuntimeError(
            f"Expected NCHW stride-8 P3 grid [1,C,{imgsz // 8},{imgsz // 8}], "
            f"got {tuple(p3_shape)}"
        )


def tensor_dtype_name(dtype: Any) -> str:
    """Return a stable NumPy dtype name for LiteRT tensor metadata."""
    return getattr(dtype, "__name__", str(dtype))


def sha256_file(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def restricted_checkpoint_globals() -> list[type[Any]]:
    """Return only the exact model/container classes observed in this checkpoint."""
    from collections import OrderedDict

    import torch
    from ultralytics.nn.modules.block import (
        Attention,
        Bottleneck,
        C2PSA,
        C3k,
        C3k2,
        PSABlock,
        SPPF,
    )
    from ultralytics.nn.modules.conv import Concat, Conv, DWConv
    from ultralytics.nn.modules.head import Detect
    from ultralytics.nn.tasks import DetectionModel
    from ultralytics.utils import IterableSimpleNamespace
    from ultralytics.utils.loss import BboxLoss, E2ELoss, v8DetectionLoss
    from ultralytics.utils.tal import TaskAlignedAssigner

    return [
        # Exact training-loss/config classes present in this project's checkpoint.
        torch.nn.BCEWithLogitsLoss,
        IterableSimpleNamespace,
        BboxLoss,
        E2ELoss,
        v8DetectionLoss,
        TaskAlignedAssigner,
        DetectionModel,
        set,
        OrderedDict,
        torch.nn.Sequential,
        Conv,
        torch.nn.Conv2d,
        torch.nn.BatchNorm2d,
        torch.nn.SiLU,
        torch.nn.ModuleList,
        Bottleneck,
        C3k,
        C3k2,
        SPPF,
        torch.nn.Identity,
        torch.nn.MaxPool2d,
        C2PSA,
        PSABlock,
        Attention,
        torch.nn.Upsample,
        Concat,
        Detect,
        DWConv,
    ]


def load_checkpoint(path: Path, expected_sha256: str):
    import torch
    from ultralytics.nn.tasks import DetectionModel

    actual_sha256 = sha256_file(path)
    if actual_sha256.lower() != expected_sha256.lower():
        raise RuntimeError(
            f"Checkpoint SHA-256 mismatch: expected {expected_sha256}, got {actual_sha256}"
        )

    # Reject unexpected pickle globals before deserialization. PyTorch's static
    # scanner is conservative; the explicit safe_globals list remains the gate.
    scanner = getattr(torch.serialization, "get_unsafe_globals_in_checkpoint", None)
    if scanner is not None:
        unsafe = scanner(str(path))
        allowed_names = {
            f"{item.__module__}.{item.__name__}" for item in restricted_checkpoint_globals()
        }
        unexpected = sorted(name for name in unsafe if name not in allowed_names)
        if unexpected:
            raise RuntimeError(
                "Checkpoint references globals outside the reviewed allowlist: "
                + ", ".join(unexpected)
            )

    with torch.serialization.safe_globals(restricted_checkpoint_globals()):
        checkpoint = torch.load(
            path,
            map_location="cpu",
            weights_only=True,
        )

    if not isinstance(checkpoint, dict):
        raise RuntimeError("Expected an Ultralytics checkpoint dictionary")
    model = checkpoint.get("ema")
    if model is None:
        model = checkpoint.get("model")
    if not isinstance(model, DetectionModel):
        raise RuntimeError("Checkpoint does not contain the expected DetectionModel")

    names = model.names
    ordered_names = [names[index] for index in range(len(names))]
    if ordered_names != EXPECTED_NAMES:
        raise RuntimeError(f"Unexpected custom class order: {ordered_names!r}")
    if len(ordered_names) != 10 or int(model.yaml.get("nc", -1)) != 10:
        raise RuntimeError("Expected the ten original custom 10-class source taxonomy")

    head = model.model[-1]
    if head.__class__.__name__ != "Detect" or not bool(getattr(head, "end2end", False)):
        raise RuntimeError("Expected an end2end YOLO26 Detect head")
    if int(getattr(head, "nc", -1)) != 10:
        raise RuntimeError("Detect head class count is not 10")

    model = model.float().eval()
    head.export = False
    head.dynamic = True
    head.shape = None
    return model, actual_sha256


def build_export_wrapper(base_model, *, imgsz: int, normalize_detection_coordinates: bool = False):
    import torch
    from torch import nn

    class _DetectionAndP3(nn.Module):
        def __init__(self, model):
            super().__init__()
            self.model = model
            self.imgsz = imgsz
            self.normalize_detection_coordinates = normalize_detection_coordinates

        def forward(self, image):
            result = self.model(image)
            if not isinstance(result, (tuple, list)) or len(result) != 2:
                raise RuntimeError(
                    "Ultralytics Detect must return (detections, head_predictions); "
                    "the expected raw-head export path was not reached"
                )
            _, predictions = result
            if not isinstance(predictions, dict) or "one2one" not in predictions:
                raise RuntimeError("YOLO26 one2one head predictions are unavailable")
            one2one = predictions["one2one"]
            if not isinstance(one2one, dict) or "feats" not in one2one:
                raise RuntimeError("YOLO26 one2one feature maps are unavailable")
            features = one2one["feats"]
            if not isinstance(features, (tuple, list)) or len(features) != 3:
                raise RuntimeError("Expected three YOLO26 detection feature levels")
            p3 = features[0]
            raw_detections = self.model.model[-1]._inference(one2one)
            if self.normalize_detection_coordinates:
                # A single INT8 activation scale must not let 0..1024 box values
                # erase the much smaller 0..1 class-score channels.
                coordinates = raw_detections[:, :4] / float(self.imgsz)
                raw_detections = torch.cat((coordinates, raw_detections[:, 4:]), dim=1)
            return raw_detections, p3

    return _DetectionAndP3(base_model).eval()



def load_w8a8_calibration_samples(manifest_path: Path, imgsz: int):
    """Load audited RGB images using the runtime's bottom-centred square crop."""
    import numpy as np
    import torch
    import torch.nn.functional as functional
    from PIL import Image

    manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
    if manifest.get("schema") != "dronegcs.custom-yolo26n-calibration.v1":
        raise RuntimeError("Unexpected custom calibration manifest schema")
    root = manifest_path.resolve().parent
    frames = manifest.get("frames", [])
    if len(frames) < 300:
        raise RuntimeError(f"Need at least 300 calibration frames; found {len(frames)}")
    samples = []
    for frame in frames:
        image_path = (root / frame["image"]).resolve(strict=True)
        if root not in image_path.parents:
            raise RuntimeError("Calibration image path escapes manifest directory")
        if sha256_file(image_path) != frame["sha256"]:
            raise RuntimeError(f"Calibration image SHA256 mismatch: {image_path}")
        with Image.open(image_path) as source:
            image = source.convert("RGB")
            width, height = image.size
            side = min(width, height)
            left = (width - side) // 2
            top = height - side
            square = image.crop((left, top, left + side, top + side))
            pixels = np.asarray(square, dtype=np.uint8).copy()
        chw = torch.from_numpy(pixels).permute(2, 0, 1).unsqueeze(0).float() / 255.0
        chw = functional.interpolate(chw, size=(imgsz, imgsz), mode="bilinear", align_corners=False, antialias=False)
        samples.append({"args_0": chw.cpu().numpy()})
    audit = {"manifest_sha256": sha256_file(manifest_path), "dataset_profile": manifest.get("dataset_profile"),
        "source_video_sha256": None, "calibration_segment": None, "held_out": None,
        "preprocessing": manifest.get("preprocessing"), "frame_count": len(frames),
        "source_counts": {"drive_video": len(frames)}, "frames": frames,
        "sequence_ids": [], "sequence_count": 0, "class_object_counts": {}}
    return samples, audit


def quantize_static_w8a8(source_model: Path, output_model: Path, calibration_samples) -> None:
    """Apply LiteRT's calibrated static INT8 weights + INT8 activations recipe."""
    try:
        from litert_quantizer import qtyping, quantizer, recipe
    except ImportError as error:
        raise RuntimeError(
            "W8A8 export requires the pinned litert-quantizer package; "
            "install testlab/scripts/requirements-visdrone-export.txt"
        ) from error

    qt = quantizer.Quantizer(str(source_model))
    qt.load_quantization_recipe(recipe.static_wi8_ai8())
    # Keep graph boundary tensors FP32: Vulkan preprocessing and the existing
    # FastRPC/P3 ABI currently exchange FP32 buffers. Internal graph ops are W8A8.
    for operation in (qtyping.TFLOperationName.INPUT, qtyping.TFLOperationName.OUTPUT):
        qt.update_quantization_recipe(
            regex=".*",
            operation_name=operation,
            algorithm_key=recipe.AlgorithmName.NO_QUANTIZE,
        )
    calibration_result = qt.calibrate({"serving_default": calibration_samples})
    qt.quantize(calibration_result=calibration_result).export_model(
        str(output_model), overwrite=True
    )

def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--checkpoint", required=True, type=Path)
    parser.add_argument("--expected-sha256", required=True)
    parser.add_argument("--output", required=True, type=Path)
    parser.add_argument("--imgsz", type=int, default=1024)
    parser.add_argument("--precision", choices=("fp32", "w8a8"), default="fp32")
    parser.add_argument("--calibration-manifest", type=Path)
    args = parser.parse_args()

    if args.imgsz < 32 or args.imgsz % 32:
        parser.error("--imgsz must be a positive multiple of 32")
    if args.precision == "w8a8" and args.imgsz != 1024:
        parser.error("The primary W8A8 profile is fixed at 1024x1024")
    if not args.checkpoint.is_file():
        parser.error(f"Checkpoint does not exist: {args.checkpoint}")
    if args.precision == "w8a8" and args.calibration_manifest is None:
        parser.error("--calibration-manifest is required for W8A8")
    if args.precision == "fp32" and args.calibration_manifest is not None:
        parser.error("--calibration-manifest is only valid with --precision w8a8")

    try:
        import torch
        import litert_torch
        import ultralytics
        from importlib.metadata import PackageNotFoundError, version
    except ImportError as exc:
        print(
            "Missing export dependency. Install the pinned Ultralytics 8.4.90 "
            "and LiteRT exporter requirements first.",
            file=sys.stderr,
        )
        raise exc

    def package_version(name: str) -> str | None:
        try:
            return version(name)
        except PackageNotFoundError:
            return None

    expected_toolchain = {
        "ultralytics": "8.4.90",
        "litert-torch": "0.12.0",
        "ai-edge-litert": "2.5.0",
        "Pillow": "12.1.0",
    }
    if args.precision == "w8a8":
        expected_toolchain["litert-quantizer"] = "0.13.0"
    for package, expected in expected_toolchain.items():
        actual = package_version(package)
        if actual != expected:
            raise RuntimeError(
                f"Export toolchain mismatch for {package}: expected {expected}, got {actual}"
            )
    if ultralytics.__version__ != expected_toolchain["ultralytics"]:
        raise RuntimeError(f"Ultralytics module version mismatch: {ultralytics.__version__}")

    base_model, checkpoint_sha256 = load_checkpoint(
        args.checkpoint.resolve(), args.expected_sha256
    )
    wrapper = build_export_wrapper(
        base_model,
        imgsz=args.imgsz,
        normalize_detection_coordinates=args.precision == "w8a8",
    )
    example = torch.zeros((1, 3, args.imgsz, args.imgsz), dtype=torch.float32)

    with torch.inference_mode():
        detections, p3 = wrapper(example)

    validate_source_shapes(tuple(detections.shape), tuple(p3.shape), args.imgsz)

    args.output.parent.mkdir(parents=True, exist_ok=True)
    edge_model = litert_torch.convert(wrapper, (example,))
    intermediate = args.output.with_name(args.output.stem + ".fp32-intermediate.tflite")
    edge_model.export(intermediate if args.precision == "w8a8" else args.output)
    calibration_audit = None
    if args.precision == "w8a8":
        calibration_samples, calibration_audit = load_w8a8_calibration_samples(
            args.calibration_manifest.resolve(), args.imgsz
        )
        try:
            quantize_static_w8a8(intermediate, args.output, calibration_samples)
        finally:
            intermediate.unlink(missing_ok=True)

    # Inspect the actual exported LiteRT graph rather than assuming output
    # names, dtypes, dimensions or quantization from the PyTorch wrapper.
    try:
        from ai_edge_litert.interpreter import Interpreter
    except ImportError as exc:
        raise RuntimeError(
            "LiteRT export completed, but ai-edge-litert interpreter is unavailable; "
            "install ai-edge-litert>=2.1.4 to verify the exported tensor contract"
        ) from exc

    interpreter = Interpreter(model_path=str(args.output))
    interpreter.allocate_tensors()
    input_details = interpreter.get_input_details()
    output_details = interpreter.get_output_details()
    if len(input_details) != 1 or len(output_details) != 2:
        raise RuntimeError(
            f"Expected one input and two outputs, got "
            f"{len(input_details)} inputs / {len(output_details)} outputs"
        )

    def describe(detail):
        quant = detail.get("quantization_parameters", {})
        return {
            "name": detail["name"],
            "index": int(detail["index"]),
            "shape": [int(value) for value in detail["shape"]],
            "shape_signature": [
                int(value) for value in detail.get("shape_signature", detail["shape"])
            ],
            "dtype": tensor_dtype_name(detail["dtype"]),
            "quantization": {
                "scales": [float(value) for value in quant.get("scales", [])],
                "zero_points": [
                    int(value) for value in quant.get("zero_points", [])
                ],
                "quantized_dimension": int(quant.get("quantized_dimension", 0)),
            },
        }

    inputs = [describe(item) for item in input_details]
    outputs = [describe(item) for item in output_details]
    if inputs[0]["dtype"] != "float32":
        raise RuntimeError(f"Expected FP32 graph input for the existing Vulkan/FastRPC ABI, got {inputs[0]['dtype']}")
    if any(item["dtype"] != "float32" for item in outputs):
        raise RuntimeError("Detection and P3 graph outputs must remain FP32 for the existing native ABI")
    tensor_details = interpreter.get_tensor_details()
    internal_int8_tensors = [
        describe(item) for item in tensor_details
        if tensor_dtype_name(item["dtype"]) == "int8"
    ]
    if args.precision == "w8a8" and not internal_int8_tensors:
        raise RuntimeError("W8A8 recipe produced no internal INT8 tensors; refusing false-positive export")
    detection_outputs = [
        item for item in outputs
        if len(item["shape"]) == 3 and item["shape"][0] == 1 and item["shape"][1] == 14
    ]
    p3_outputs = [
        item for item in outputs
        if len(item["shape"]) == 4 and item not in detection_outputs
    ]
    if len(detection_outputs) != 1 or len(p3_outputs) != 1:
        raise RuntimeError(
            "Exported outputs do not match the two-output contract: "
            + json.dumps(outputs, sort_keys=True)
        )

    p3_shape = p3_outputs[0]["shape"]
    expected_p3_shape = [int(value) for value in p3.shape]
    if p3_shape != expected_p3_shape or p3_shape != [1, 64, args.imgsz // 8, args.imgsz // 8]:
        raise RuntimeError(
            f"Exported P3 shape {p3_shape} differs from the YOLO26n source "
            f"contract {expected_p3_shape}; expected [1,64,{args.imgsz // 8},{args.imgsz // 8}]"
        )
    if detection_outputs[0]["shape"] != list(detections.shape):
        raise RuntimeError("Exported detection tensor shape differs from PyTorch source")

    manifest = {
        "format": "DroneGCS YOLO26n Hybrid 10-class detection+P3 LiteRT export",
        "profile": f"yolo26n-hybrid-10class-{args.imgsz}-w8a8" if args.precision == "w8a8" else f"yolo26n-hybrid-10class-{args.imgsz}-fp32-reference",
        "toolchain": {
            "python": sys.version.split()[0],
            "torch": torch.__version__,
            "ultralytics": package_version("ultralytics"),
            "litert_torch": package_version("litert-torch"),
            "ai_edge_litert": package_version("ai-edge-litert"),
            "litert_quantizer": package_version("litert-quantizer"),
        },
        "precision": args.precision,
        "quantization": {
            "scheme": "static_wi8_ai8" if args.precision == "w8a8" else "none",
            "graph_boundary_dtype": "float32",
            "internal_int8_tensor_count": len(internal_int8_tensors),
            "internal_int8_tensors": internal_int8_tensors,
            "calibration_manifest_sha256": calibration_audit["manifest_sha256"] if calibration_audit else None,
            "calibration_dataset_profile": calibration_audit["dataset_profile"] if calibration_audit else None,
            "calibration_source_video_sha256": calibration_audit["source_video_sha256"] if calibration_audit else None,
            "calibration_segment": calibration_audit["calibration_segment"] if calibration_audit else None,
            "held_out_manifest_sha256": (
                calibration_audit["held_out"]["manifest_sha256"]
                if calibration_audit and calibration_audit["held_out"] else None
            ),
            "held_out_frame_count": (
                calibration_audit["held_out"]["frame_count"]
                if calibration_audit and calibration_audit["held_out"] else 0
            ),
            "held_out_segment": (
                calibration_audit["held_out"]["segment"]
                if calibration_audit and calibration_audit["held_out"] else None
            ),
            "calibration_preprocessing": calibration_audit["preprocessing"] if calibration_audit else None,
            "calibration_frame_count": calibration_audit["frame_count"] if calibration_audit else 0,
            "calibration_source_counts": calibration_audit["source_counts"] if calibration_audit else {},
            # The v1 calibration manifest guarantees image + sha256, but optional
            # descriptive fields (id/source/session_id) vary between producers.
            "calibration_frame_ids": [
                str(frame.get("id") or frame.get("image") or index)
                for index, frame in enumerate(calibration_audit["frames"])
            ] if calibration_audit else [],
            "calibration_sessions": sorted({
                f"{frame['source']}:{frame['session_id']}"
                for frame in calibration_audit["frames"]
                if frame.get("source") is not None and frame.get("session_id") is not None
            }) if calibration_audit else [],
            "calibration_sequence_ids": calibration_audit["sequence_ids"] if calibration_audit else [],
            "calibration_sequence_count": calibration_audit["sequence_count"] if calibration_audit else 0,
            "calibration_class_object_counts": calibration_audit["class_object_counts"] if calibration_audit else {},
            "held_out_sequence_ids": calibration_audit["held_out"]["sequence_ids"] if calibration_audit and calibration_audit["held_out"] else [],
            "held_out_sequence_count": calibration_audit["held_out"]["sequence_count"] if calibration_audit and calibration_audit["held_out"] else 0,
            "held_out_class_object_counts": calibration_audit["held_out"]["class_object_counts"] if calibration_audit and calibration_audit["held_out"] else {},
        },
        "checkpoint_sha256": checkpoint_sha256,
        "exported_at_utc": datetime.now(timezone.utc).isoformat(),
        "ultralytics_version": "8.4.90",
        "input": inputs[0],
        "input_contract": {
            "layout": "NCHW",
            "channels": "RGB",
            "dtype": "float32",
            "range": [0.0, 1.0],
            "height": args.imgsz,
            "width": args.imgsz,
        },
        "preprocessing": {
            "source": "packed YUYV or RGB calibration frame",
            "color_conversion": "BT.601 limited-range YUYV to RGB at runtime; RGB calibration images are already RGB",
            "tensor_layout": "NCHW",
            "crop": "bottom-centred square, matching SourcePixelCrop.bottomCenteredSquare",
            "resize": "bilinear half-pixel to 1024x1024",
            "normalization": "RGB float32 [0,1]",
        },
        "outputs": {
            "detections": detection_outputs[0],
            "detections_contract": {
                "layout": "NCHW",
                "shape_semantics": "[1, 4+10, N]",
                "box_format": "xyxy",
                "box_units": "normalized_0_1" if args.precision == "w8a8" else "model_pixels",
                "scores": "sigmoid probabilities",
                "nms": "not applied",
                "branch": "one2one",
            },
            "p3": p3_outputs[0],
            "p3_contract": {
                "layout": "NCHW",
                "stride": 8,
                "channels": int(p3.shape[1]),
                "spatial": [args.imgsz // 8, args.imgsz // 8],
                "source": "one2one Detect input feature level 0",
            },
        },
        "model_sha256": sha256_file(args.output),
    }
    manifest_path = args.output.with_suffix(args.output.suffix + ".json")
    manifest_path.write_text(
        json.dumps(manifest, indent=2, sort_keys=True) + "\n",
        encoding="utf-8",
    )
    print(json.dumps(manifest, indent=2, sort_keys=True))
    print(f"Manifest: {manifest_path}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
