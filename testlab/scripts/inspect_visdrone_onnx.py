#!/usr/bin/env python3
"""Download and inspect pinned EdgeFirst VisDrone YOLO26 ONNX artifacts.

Weights are kept in a temporary directory. Only the JSON inspection report is
intended to be retained by CI; no model is copied into the repository.
"""
from __future__ import annotations

import argparse
import hashlib
import json
import os
import tempfile
import urllib.error
import urllib.request
from pathlib import Path
from typing import Any

REPO = "EdgeFirst/visdrone-yolo26-det"
REVISION = "ed4f6e7"  # Immutable Hugging Face commit prefix from the model tree.
CANDIDATES = {
    "1280_full_frame": "1280/onnx/visdrone-yolo26n-det-fp16-1280.onnx",
    "1344x768_tiled_trained_full_frame": "1344x768/onnx/visdrone-yolo26n-det-fp16-1344x768.onnx",
}
EXPECTED_CLASSES = (
    "pedestrian", "people", "bicycle", "car", "van", "truck",
    "tricycle", "awning-tricycle", "bus", "motor",
)


def sha256_file(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def fetch_json(url: str) -> dict[str, Any]:
    request = urllib.request.Request(url, headers={"User-Agent": "DroneGCS-VisDrone-Inspector/1.0"})
    with urllib.request.urlopen(request, timeout=60) as response:
        return json.load(response)


def download(url: str, destination: Path) -> None:
    request = urllib.request.Request(url, headers={"User-Agent": "DroneGCS-VisDrone-Inspector/1.0"})
    with urllib.request.urlopen(request, timeout=180) as response, destination.open("wb") as output:
        while chunk := response.read(1024 * 1024):
            output.write(chunk)


def dim_value(dim: Any) -> int | str | None:
    if dim.dim_value:
        return int(dim.dim_value)
    if dim.dim_param:
        return str(dim.dim_param)
    return None


def value_info(info: Any, onnx: Any) -> dict[str, Any]:
    tensor = info.type.tensor_type
    shape = [dim_value(dim) for dim in tensor.shape.dim] if tensor.HasField("shape") else None
    dtype = onnx.TensorProto.DataType.Name(tensor.elem_type) if tensor.elem_type else "UNDEFINED"
    return {"name": info.name, "dtype": dtype, "shape": shape}


def metadata_dict(model: Any) -> dict[str, str]:
    return {entry.key: entry.value for entry in model.metadata_props}


def parse_labels(metadata: dict[str, str]) -> list[str] | None:
    for key in ("names", "labels", "class_names"):
        raw = metadata.get(key)
        if not raw:
            continue
        try:
            value = json.loads(raw)
        except (TypeError, json.JSONDecodeError):
            continue
        if isinstance(value, list) and all(isinstance(item, str) for item in value):
            return value
        if isinstance(value, dict):
            try:
                return [str(value[str(i)] if str(i) in value else value[i]) for i in range(len(value))]
            except (KeyError, TypeError):
                pass
    return None


def output_interpretation(outputs: list[dict[str, Any]]) -> list[dict[str, Any]]:
    interpretations = []
    for output in outputs:
        shape = output["shape"]
        kind = "unclassified"
        if isinstance(shape, list) and len(shape) == 3:
            numeric = [item for item in shape if isinstance(item, int)]
            if len(numeric) >= 2 and 14 in numeric:
                kind = "raw_yolo_candidate_4_box_channels_plus_10_classes"
            elif numeric and numeric[-1] == 6:
                kind = "end_to_end_detection_candidate_xyxy_score_class"
        elif isinstance(shape, list) and len(shape) == 4:
            kind = "spatial_feature_or_map_output"
        interpretations.append({"name": output["name"], "shape": shape, "interpretation": kind})
    return interpretations


def inspect_model(path: Path, onnx: Any) -> dict[str, Any]:
    model = onnx.load(str(path), load_external_data=False)
    onnx.checker.check_model(model)
    metadata = metadata_dict(model)
    inputs = [value_info(item, onnx) for item in model.graph.input]
    initializers = {item.name for item in model.graph.initializer}
    inputs = [item for item in inputs if item["name"] not in initializers]
    outputs = [value_info(item, onnx) for item in model.graph.output]
    labels = parse_labels(metadata)
    opsets = [{"domain": item.domain or "ai.onnx", "version": item.version} for item in model.opset_import]
    spatial_outputs = [item for item in outputs if isinstance(item["shape"], list) and len(item["shape"]) == 4]
    return {
        "file_size_bytes": path.stat().st_size,
        "sha256": sha256_file(path),
        "onnx_ir_version": model.ir_version,
        "opsets": opsets,
        "inputs": inputs,
        "outputs": outputs,
        "output_interpretations": output_interpretation(outputs),
        "metadata_props": metadata,
        "labels": labels,
        "label_count": len(labels) if labels is not None else None,
        "labels_match_expected_visdrone_10": labels == list(EXPECTED_CLASSES) if labels is not None else None,
        "externally_exposed_rank4_outputs": spatial_outputs,
        "p3_output_status": (
            "candidate_rank4_output_exposed_but_semantics_unproven"
            if spatial_outputs else "no_external_rank4_feature_output"
        ),
        "graph_node_count": len(model.graph.node),
        "graph_node_op_types": dict(sorted({
            op: sum(1 for node in model.graph.node if node.op_type == op)
            for op in {node.op_type for node in model.graph.node}
        }.items())),
    }


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", type=Path, default=Path("visdrone-onnx-inspection.json"))
    args = parser.parse_args()
    try:
        import onnx
    except ImportError as error:
        raise SystemExit("Install the pinned ONNX inspection dependency: pip install onnx==1.19.0") from error

    api_url = f"https://huggingface.co/api/models/{REPO}/revision/{REVISION}"
    repo_info = fetch_json(api_url)
    resolved_revision = repo_info.get("sha")
    if not resolved_revision:
        raise RuntimeError("Hugging Face API did not return the resolved immutable revision SHA")
    card_data = repo_info.get("cardData") or {}
    report: dict[str, Any] = {
        "dataset": "VisDrone2019-DET",
        "repository": REPO,
        "requested_revision": REVISION,
        "resolved_revision": resolved_revision,
        "model_card_license": card_data.get("license"),
        "model_card_license_fields": {
            key: card_data.get(key) for key in ("license", "license_name", "license_link")
            if card_data.get(key) is not None
        },
        "expected_source_classes": list(EXPECTED_CLASSES),
        "artifacts": {},
        "limitations": [
            "ONNX graph inspection is not an accuracy, latency, QNN, or device-compatibility test.",
            "Only graph outputs explicitly exposed by the ONNX model count as external outputs.",
            "A rank-4 output is not proof of a P3 feature contract; producer semantics and channel layout require separate validation.",
            "A missing labels property is reported as unknown, not silently inferred from the model card.",
            "The repository/model card has licensing metadata that must be reviewed separately before redistribution or integration.",
        ],
    }
    with tempfile.TemporaryDirectory(prefix="dronegcs-visdrone-onnx-") as temp_dir:
        root = Path(temp_dir)
        for name, relative_path in CANDIDATES.items():
            local_path = root / Path(relative_path).name
            url = f"https://huggingface.co/{REPO}/resolve/{resolved_revision}/{relative_path}"
            download(url, local_path)
            record = inspect_model(local_path, onnx)
            record["repository_path"] = relative_path
            record["download_url"] = url
            record["labels_status"] = (
                "exact_10_class_match" if record["labels_match_expected_visdrone_10"] is True
                else "mismatch" if record["labels_match_expected_visdrone_10"] is False
                else "not_embedded_or_unrecognized"
            )
            report["artifacts"][name] = record

    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print(json.dumps(report, ensure_ascii=False, indent=2))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
