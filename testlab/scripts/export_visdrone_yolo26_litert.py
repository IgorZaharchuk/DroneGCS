#!/usr/bin/env python3
"""Export a VisDrone YOLO26 checkpoint to a two-output LiteRT model.

The checkpoint is loaded with PyTorch's restricted weights-only unpickler.
No checkpoint code is executed through weights_only=False. The export returns:
  output0: raw one-to-one YOLO26 detections [1, 14, N] (xyxy pixels + 10 scores)
  output1: spatial stride-8 P3 feature map [1, C, H/8, W/8]

This is an offline exporter. It never uploads or copies model weights to GitHub.
Run in a trusted Linux x86_64 environment with Python 3.11/3.12, torch and the
pinned Ultralytics 8.4.90 / LiteRT exporter dependencies installed.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import sys
from pathlib import Path
from typing import Any

EXPECTED_NAMES = [
    "pedestrian",
    "people",
    "bicycle",
    "car",
    "van",
    "truck",
    "tricycle",
    "awning-tricycle",
    "bus",
    "motor",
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
    if len(p3_shape) != 4 or p3_shape[0] != 1 or p3_shape[1] <= 0:
        raise RuntimeError(f"Unexpected P3 rank/shape: {tuple(p3_shape)}")
    if tuple(p3_shape[2:]) != (imgsz // 8, imgsz // 8):
        raise RuntimeError(f"Expected NCHW stride-8 P3 grid, got {tuple(p3_shape)}")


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

    return [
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
        raise RuntimeError(f"Unexpected VisDrone class order: {ordered_names!r}")
    if len(ordered_names) != 10 or int(model.yaml.get("nc", -1)) != 10:
        raise RuntimeError("Expected the ten original VisDrone-DET source classes")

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


def build_export_wrapper(base_model):
    import torch
    from torch import nn

    class _DetectionAndP3(nn.Module):
        def __init__(self, model):
            super().__init__()
            self.model = model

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
            return raw_detections, p3

    return _DetectionAndP3(base_model).eval()


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--checkpoint", required=True, type=Path)
    parser.add_argument("--expected-sha256", required=True)
    parser.add_argument("--output", required=True, type=Path)
    parser.add_argument("--imgsz", type=int, default=1024)
    args = parser.parse_args()

    if args.imgsz < 32 or args.imgsz % 32:
        parser.error("--imgsz must be a positive multiple of 32")
    if not args.checkpoint.is_file():
        parser.error(f"Checkpoint does not exist: {args.checkpoint}")

    try:
        import torch
        import litert_torch
    except ImportError as exc:
        print(
            "Missing export dependency. Install the pinned Ultralytics 8.4.90 "
            "and LiteRT exporter requirements first.",
            file=sys.stderr,
        )
        raise exc

    base_model, checkpoint_sha256 = load_checkpoint(
        args.checkpoint.resolve(), args.expected_sha256
    )
    wrapper = build_export_wrapper(base_model)
    example = torch.zeros((1, 3, args.imgsz, args.imgsz), dtype=torch.float32)

    with torch.inference_mode():
        detections, p3 = wrapper(example)

    validate_source_shapes(tuple(detections.shape), tuple(p3.shape), args.imgsz)

    args.output.parent.mkdir(parents=True, exist_ok=True)
    edge_model = litert_torch.convert(wrapper, (example,))
    edge_model.export(args.output)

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
            "dtype": str(detail["dtype"]),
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
    if p3_shape != [1, int(p3.shape[1]), args.imgsz // 8, args.imgsz // 8]:
        raise RuntimeError(
            f"Exported P3 shape {p3_shape} differs from source NCHW shape "
            f"{list(p3.shape)}"
        )
    if detection_outputs[0]["shape"] != list(detections.shape):
        raise RuntimeError("Exported detection tensor shape differs from PyTorch source")

    manifest = {
        "format": "DroneGCS VisDrone YOLO26 detection+P3 LiteRT export",
        "checkpoint_sha256": checkpoint_sha256,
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
            "source": "packed YUYV",
            "color_conversion": "BT.601 limited-range YUYV to RGB",
            "tensor_layout": "NCHW",
            "resize": "bilinear half-pixel",
            "letterbox": "centered",
            "pad_value_default": 114.0 / 255.0,
        },
        "outputs": {
            "detections": detection_outputs[0],
            "detections_contract": {
                "layout": "NCHW",
                "shape_semantics": "[1, 4+10, N]",
                "box_format": "xyxy",
                "box_units": "model_pixels",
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
