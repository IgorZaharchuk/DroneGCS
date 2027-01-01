#!/usr/bin/env python3
"""Build and train the DroneGCS 10-class YOLO26n model from BDD + VisDrone + COCO.

This is an isolated successor to the active 5-class run. It never edits that
run's dataset, checkpoint, args.yaml, results.csv, or launcher.
Default mode builds manifests and an expanded initialization checkpoint.
Use --data-only while the old training process is still running.
Use --train only after the old process has exited and its last.pt is final.
"""
from __future__ import annotations

import argparse
import copy
import hashlib
import io
import json
import os
import random
import shutil
import subprocess
import sys
import time
from collections import Counter
from datetime import datetime, timezone
from pathlib import Path

import yaml
from tqdm.auto import tqdm

ROOT = Path("/home/ubuntu/dronegcs-work")
HYBRID_PREPARED = ROOT / "yolo26n_hybrid_1088" / "prepared"
COCO_PREPARED = ROOT / "coco_obstacles" / "prepared"
SOURCE_CHECKPOINT_DEFAULT = (
    ROOT / "yolo26n_hybrid_1088" / "runs" / "yolo26n_hybrid_1088"
    / "weights" / "last.pt"
)
WORK = ROOT / "yolo26n_hybrid_10class_coco"
PREPARED = WORK / "prepared"
CHECKPOINTS = WORK / "checkpoints"
RUNS = WORK / "runs"
METRICS = WORK / "metrics"

IMGSZ = 1088
SEED = 26026
BATCH = int(os.environ.get("DRONEGCS_BATCH", "4"))
WORKERS = int(os.environ.get("DRONEGCS_WORKERS", "4"))
EPOCHS = 60
OLD_CLASSES = [
    "person", "car", "bus", "truck", "two_three_wheeler"
]
CLASSES = [
    "person", "car", "bus", "truck", "two_three_wheeler",
    "airplane", "bird", "train", "boat", "animal"
]
CLASS_NAMES = {i: name for i, name in enumerate(CLASSES)}
SOURCES = {
    "bdd": {
        "train": HYBRID_PREPARED / "bdd" / "images" / "train",
        "val": HYBRID_PREPARED / "bdd" / "images" / "val",
        "max_class_id": 4,
    },
    "visdrone": {
        "train": HYBRID_PREPARED / "visdrone" / "images" / "train",
        "val": HYBRID_PREPARED / "visdrone" / "images" / "val",
        "max_class_id": 4,
    },
    "coco": {
        "train": COCO_PREPARED / "images" / "train2017",
        "val": COCO_PREPARED / "images" / "val2017",
        "max_class_id": 9,
    },
}
LEGACY_LAUNCHER_MARKER = "DroneGCS_YOLO26n_Hybrid_W8A8_1088_A10.py"

VDS_HOST = "185.153.181.90"
VDS_USER = "zip"
VDS_PREFIX = "YOLO26n_Hybrid_10class_Coco"
VDS_KEY = Path.home() / ".ssh" / "dronegcs_backup"


def now_utc() -> str:
    return datetime.now(timezone.utc).isoformat()


def atomic_text(path: Path, text: str) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    tmp = path.with_name(path.name + ".uploading")
    tmp.write_text(text)
    os.replace(tmp, path)


def label_path_for(image_path: Path) -> Path:
    parts = list(image_path.parts)
    positions = [i for i, part in enumerate(parts) if part == "images"]
    if not positions:
        raise RuntimeError(f"Image path has no /images/ component: {image_path}")
    parts[positions[-1]] = "labels"
    return Path(*parts).with_suffix(".txt")


def validate_label_file(path: Path, max_class_id: int) -> Counter:
    if not path.is_file():
        raise FileNotFoundError(f"Missing YOLO label file: {path}")
    counts = Counter()
    for line_no, line in enumerate(path.read_text().splitlines(), 1):
        row = line.split()
        if not row:
            continue
        if len(row) != 5:
            raise RuntimeError(f"Invalid YOLO row {path}:{line_no}: expected 5 columns")
        try:
            cid = int(float(row[0]))
            values = [float(x) for x in row[1:]]
        except Exception as exc:
            raise RuntimeError(f"Non-numeric YOLO row {path}:{line_no}") from exc
        if cid < 0 or cid > max_class_id:
            raise RuntimeError(
                f"Class id {cid} outside 0..{max_class_id} in {path}:{line_no}"
            )
        cx, cy, width, height = values
        if not all(0.0 <= x <= 1.0 for x in values):
            raise RuntimeError(f"Non-normalized YOLO row {path}:{line_no}")
        if width <= 0 or height <= 0 or cx - width / 2 < -0.001 or cx + width / 2 > 1.001:
            raise RuntimeError(f"Invalid box geometry {path}:{line_no}")
        if cy - height / 2 < -0.001 or cy + height / 2 > 1.001:
            raise RuntimeError(f"Invalid box geometry {path}:{line_no}")
        counts[cid] += 1
    return counts


def collect_split(source: str, split: str):
    spec = SOURCES[source]
    image_root = spec[split]
    if not image_root.is_dir():
        raise FileNotFoundError(f"Prepared {source}/{split} directory missing: {image_root}")
    images = sorted(
        p for p in image_root.rglob("*")
        if p.is_file() and p.suffix.lower() in (".jpg", ".jpeg", ".png")
    )
    if not images:
        raise RuntimeError(f"Prepared {source}/{split} contains no images")
    counts = Counter()
    for image in tqdm(images, desc=f"Validate {source} {split}", unit="image"):
        counts.update(validate_label_file(label_path_for(image), spec["max_class_id"]))
    return images, counts


def build_dataset():
    random.seed(SEED)
    rng = random.Random(SEED)
    train_by = {}
    val_by = {}
    train_counts = {}
    val_counts = {}

    for source in SOURCES:
        train_by[source], train_counts[source] = collect_split(source, "train")
        val_by[source], val_counts[source] = collect_split(source, "val")
        print(
            "SOURCE_READY",
            source,
            "train_images", len(train_by[source]),
            "train_instances", sum(train_counts[source].values()),
            "val_images", len(val_by[source]),
            "val_instances", sum(val_counts[source].values()),
        )

    all_train = [p.resolve() for rows in train_by.values() for p in rows]
    all_val = [p.resolve() for rows in val_by.values() for p in rows]
    if len(all_train) != len(set(all_train)):
        raise RuntimeError("The same training image occurs in more than one source")
    if len(all_val) != len(set(all_val)):
        raise RuntimeError("The same validation image occurs in more than one source")
    if set(all_train) & set(all_val):
        raise RuntimeError("Train/validation image leakage detected")

    # Equal source sampling: each source contributes exactly the largest
    # source's image count. Only the smaller sources receive deterministic repeats.
    target = max(len(rows) for rows in train_by.values())
    train_manifest = []
    train_sampling = {}
    for source, rows in train_by.items():
        selected = [str(p.resolve()) for p in rows]
        repeats = target - len(selected)
        if repeats:
            selected.extend(str(p.resolve()) for p in rng.choices(rows, k=repeats))
        train_sampling[source] = {
            "unique_images": len(rows),
            "samples_in_manifest": len(selected),
            "repeat_samples": repeats,
        }
        train_manifest.extend(selected)
    rng.shuffle(train_manifest)

    # Keep every validation image. Source-specific validation manifests are
    # also written so final metrics can be reported independently.
    val_all_manifest = [
        str(p.resolve()) for source in SOURCES for p in val_by[source]
    ]
    rng.shuffle(val_all_manifest)
    # Epoch fitness is measured on COCO only because it is the only validation
    # source with complete annotations for all ten classes. BDD/VisDrone
    # validation is evaluated separately with classes 0..4 only.
    val_manifest = [str(p.resolve()) for p in val_by["coco"]]

    PREPARED.mkdir(parents=True, exist_ok=True)
    train_txt = PREPARED / "train_10class_balanced.txt"
    val_txt = PREPARED / "val_10class_coco_full.txt"
    val_all_txt = PREPARED / "val_10class_all_sources_report_only.txt"
    atomic_text(train_txt, "\n".join(train_manifest) + "\n")
    atomic_text(val_txt, "\n".join(val_manifest) + "\n")
    atomic_text(val_all_txt, "\n".join(val_all_manifest) + "\n")

    def write_yaml(path: Path, val_path: Path):
        data = {
            "path": str(PREPARED),
            "train": str(train_txt),
            "val": str(val_path),
            "nc": len(CLASSES),
            "names": CLASS_NAMES,
        }
        atomic_text(path, yaml.safe_dump(data, sort_keys=False))

    data_yaml = PREPARED / "data_10class.yaml"
    write_yaml(data_yaml, val_txt)

    source_val_yaml = {}
    for source in SOURCES:
        source_txt = PREPARED / f"val_{source}_full.txt"
        atomic_text(
            source_txt,
            "\n".join(str(p.resolve()) for p in val_by[source]) + "\n",
        )
        source_yaml = PREPARED / f"data_{source}_10class.yaml"
        write_yaml(source_yaml, source_txt)
        source_val_yaml[source] = str(source_yaml)

    report = {
        "schema_version": 1,
        "created_utc": now_utc(),
        "imgsz": IMGSZ,
        "classes": CLASSES,
        "sources": {
            source: {
                "train_unique_images": len(train_by[source]),
                "train_manifest_samples": train_sampling[source]["samples_in_manifest"],
                "train_repeat_samples": train_sampling[source]["repeat_samples"],
                "train_instances_by_class": {
                    CLASSES[cid]: count for cid, count in sorted(train_counts[source].items())
                },
                "val_images": len(val_by[source]),
                "val_instances_by_class": {
                    CLASSES[cid]: count for cid, count in sorted(val_counts[source].items())
                },
            }
            for source in SOURCES
        },
        "train_sampling": train_sampling,
        "train_manifest_samples": len(train_manifest),
        "val_manifest_images": len(val_manifest),
        "all_source_validation_inventory_images": len(val_all_manifest),
        "epoch_validation_policy": (
            "Every epoch: COCO full 10-class validation plus BDD and VisDrone "
            "validation restricted to classes 0..4."
        ),
        "data_yaml": str(data_yaml),
        "source_validation_yaml": source_val_yaml,
        "label_policy": (
            "BDD and VisDrone prepared labels retain their original five classes "
            "(IDs 0..4); COCO contributes all ten classes (IDs 0..9)."
        ),
        "known_annotation_limit": (
            "New classes 5..9 receive positive supervision from COCO only. The "
            "custom E2E training loss masks classification gradients for classes "
            "5..9 on BDD/VisDrone images, so missing labels in those sources are "
            "not treated as negative examples. BDD/VisDrone still supervise IDs 0..4."
        ),
    }
    atomic_text(PREPARED / "dataset_10class_report.json", json.dumps(report, indent=2))
    print("DATASET_10CLASS_READY", json.dumps(report, sort_keys=True))
    return data_yaml, source_val_yaml, report


def active_legacy_training_pids():
    found = []
    proc_root = Path("/proc")
    if not proc_root.is_dir():
        return found
    for entry in proc_root.iterdir():
        if not entry.name.isdigit():
            continue
        pid = int(entry.name)
        if pid == os.getpid():
            continue
        try:
            executable = (entry / "exe").resolve().name.lower()
            if not executable.startswith("python"):
                continue
            cmdline = (entry / "cmdline").read_bytes().replace(b"\0", b" ").decode(
                "utf-8", "replace"
            )
        except (FileNotFoundError, PermissionError, ProcessLookupError):
            continue
        if LEGACY_LAUNCHER_MARKER in cmdline or Path(__file__).name in cmdline:
            found.append({"pid": pid, "cmdline": cmdline[:300]})
    return found


def assert_legacy_training_stopped():
    active = active_legacy_training_pids()
    if active:
        raise RuntimeError(
            "Training/checkpoint transition blocked: another training process "
            f"is still active: {active}. Do not stop it automatically."
        )


def classifier_output_key(key: str) -> bool:
    parts = key.split(".")
    # YOLO26 state-dict keys are rooted at "model.<layer>":
    # e.g. model.23.cv3.0.2.weight and
    # model.23.one2one_cv3.0.2.weight. The classifier family is an
    # interior path component, not parts[0].
    return (
        len(parts) >= 6
        and any(part in ("cv3", "one2one_cv3") for part in parts[:-2])
        and parts[-2] == "2"
        and parts[-1] in ("weight", "bias")
    )


def expand_checkpoint(source_checkpoint: Path, data_yaml: Path) -> Path:
    import torch
    import ultralytics
    from ultralytics.nn.tasks import DetectionModel

    assert_legacy_training_stopped()
    if not source_checkpoint.is_file():
        raise FileNotFoundError(f"Source checkpoint missing: {source_checkpoint}")

    raw = source_checkpoint.read_bytes()
    source_sha = hashlib.sha256(raw).hexdigest()
    checkpoint = torch.load(io.BytesIO(raw), map_location="cpu", weights_only=False)
    if not isinstance(checkpoint, dict):
        raise RuntimeError("Source checkpoint is not a dictionary")

    old_model = checkpoint.get("ema") or checkpoint.get("model")
    if old_model is None:
        raise RuntimeError("Source checkpoint contains neither EMA nor model weights")
    old_names = getattr(old_model, "names", None)
    if isinstance(old_names, dict):
        old_names = [old_names[i] for i in range(len(old_names))]
    if list(old_names or []) != OLD_CLASSES:
        raise RuntimeError(f"Source class contract mismatch: {old_names!r}")
    if int(getattr(old_model.model[-1], "nc", -1)) != len(OLD_CLASSES):
        raise RuntimeError("Source Detect head is not the expected five-class head")
    if not bool(getattr(old_model.model[-1], "end2end", False)):
        raise RuntimeError("Source Detect head is not YOLO26 end-to-end")

    new_model = DetectionModel(
        cfg=copy.deepcopy(old_model.yaml),
        ch=3,
        nc=len(CLASSES),
        verbose=False,
    )
    old_state = old_model.float().state_dict()
    new_state = new_model.state_dict()
    copied_same_shape = 0
    expanded_tensors = []

    for key, old_tensor in old_state.items():
        if key not in new_state:
            raise RuntimeError(f"New architecture is missing source tensor: {key}")
        target = new_state[key]
        if tuple(old_tensor.shape) == tuple(target.shape):
            target.copy_(old_tensor)
            copied_same_shape += 1
            continue
        if (
            classifier_output_key(key)
            and old_tensor.ndim in (1, 4)
            and target.ndim == old_tensor.ndim
            and old_tensor.shape[0] == len(OLD_CLASSES)
            and target.shape[0] == len(CLASSES)
            and tuple(old_tensor.shape[1:]) == tuple(target.shape[1:])
        ):
            target[:len(OLD_CLASSES)].copy_(old_tensor)
            expanded_tensors.append(key)
            continue
        raise RuntimeError(
            f"Unmapped tensor shape change for {key}: "
            f"{tuple(old_tensor.shape)} -> {tuple(target.shape)}"
        )

    expected_expanded = 12  # 6 classifiers x (weight + bias)
    if len(expanded_tensors) != expected_expanded:
        raise RuntimeError(
            f"Expected {expected_expanded} classifier tensors to expand, "
            f"found {len(expanded_tensors)}: {expanded_tensors}"
        )

    new_model.load_state_dict(new_state, strict=True)
    new_model.names = dict(CLASS_NAMES)
    new_model.yaml["nc"] = len(CLASSES)
    new_model.model[-1].nc = len(CLASSES)
    new_model.args = {}

    # Re-check the source file after deserialization. If it changed while being
    # read, discard this transition rather than using a moving checkpoint.
    if hashlib.sha256(source_checkpoint.read_bytes()).hexdigest() != source_sha:
        raise RuntimeError("Source checkpoint changed during expansion; retry after training ends")

    CHECKPOINTS.mkdir(parents=True, exist_ok=True)
    output = CHECKPOINTS / f"yolo26n_10class_from_{source_sha[:12]}.pt"
    if output.exists():
        from ultralytics import YOLO
        existing = YOLO(str(output))
        existing_names = list(existing.model.names.values())
        existing_transition = torch.load(
            output, map_location="cpu", weights_only=False
        ).get("dronegcs_transition", {})
        if (
            existing_names != CLASSES
            or int(existing.model.model[-1].nc) != len(CLASSES)
            or existing_transition.get("source_checkpoint_sha256") != source_sha
        ):
            raise RuntimeError("Existing expanded checkpoint failed provenance/class validation")
        print("EXPANDED_CHECKPOINT_ALREADY_VERIFIED", output)
        return output

    expanded_model = copy.deepcopy(new_model).cpu().float()
    expanded_ema = copy.deepcopy(new_model).cpu().float()
    payload = {
        "model": expanded_model,
        "ema": expanded_ema,
        "optimizer": None,
        "scaler": None,
        "epoch": -1,
        "best_fitness": None,
        "updates": 0,
        "version": ultralytics.__version__,
        "date": now_utc(),
        "train_args": {
            "task": "detect",
            "model": str(source_checkpoint),
            "data": str(data_yaml),
            "imgsz": IMGSZ,
            "nc": len(CLASSES),
            "names": CLASS_NAMES,
            "optimizer": "AdamW",
            "resume": False,
        },
        "dronegcs_transition": {
            "schema_version": 1,
            "source_checkpoint": str(source_checkpoint),
            "source_checkpoint_sha256": source_sha,
            "source_class_names": OLD_CLASSES,
            "target_class_names": CLASSES,
            "same_shape_tensors_copied": copied_same_shape,
            "expanded_classifier_tensors": expanded_tensors,
            "new_class_channels_initialized": [5, 6, 7, 8, 9],
            "optimizer_state_policy": "fresh AdamW; old optimizer state intentionally discarded",
            "created_utc": now_utc(),
        },
    }
    tmp = output.with_name(output.name + ".uploading")
    torch.save(payload, tmp)
    os.replace(tmp, output)

    # Reload through Ultralytics' public model loader and verify all six heads.
    from ultralytics import YOLO
    checked = YOLO(str(output))
    model = checked.model
    if list(model.names.values()) != CLASSES or model.model[-1].nc != len(CLASSES):
        raise RuntimeError("Expanded checkpoint failed Ultralytics reload verification")
    for branch in ("cv3", "one2one_cv3"):
        for level in range(3):
            layer = getattr(model.model[-1], branch)[level][2]
            if int(layer.out_channels) != len(CLASSES):
                raise RuntimeError(f"Classifier verification failed: {branch}[{level}]")
    print(
        "EXPANDED_CHECKPOINT_VERIFIED",
        json.dumps({
            "path": str(output),
            "source_sha256": source_sha,
            "copied_same_shape_tensors": copied_same_shape,
            "expanded_classifier_tensors": len(expanded_tensors),
            "classes": CLASS_NAMES,
            "optimizer_state": "fresh on next training run",
            "ultralytics_version": ultralytics.__version__,
        }, sort_keys=True),
    )
    return output


def sync_to_vds(path: Path):
    path = Path(path)
    if not path.is_file():
        raise FileNotFoundError(path)
    if shutil.which("rsync") is None:
        raise RuntimeError("rsync is required for durable VDS checkpoint backups")
    if not VDS_KEY.is_file():
        raise RuntimeError(f"VDS SSH key missing: {VDS_KEY}")
    try:
        relative_name = path.relative_to(WORK).as_posix()
    except ValueError:
        relative_name = path.name
    remote_name = VDS_PREFIX + "__" + relative_name.replace("/", "__")
    remote = f"{VDS_USER}@{VDS_HOST}:/{remote_name}"
    ssh_cmd = (
        f"ssh -i {VDS_KEY} -o IdentitiesOnly=yes -o BatchMode=yes "
        "-o StrictHostKeyChecking=yes"
    )
    subprocess.run(
        ["rsync", "-a", "--checksum", "--timeout=300", "-e", ssh_cmd, str(path), remote],
        check=True,
    )


def train_model(
    checkpoint_path: Path,
    data_yaml: Path,
    source_val_yaml: dict,
    resume: bool = False,
    run_name: str = "yolo26n_hybrid_10class_coco",
    epochs: int = EPOCHS,
):
    import torch
    import ultralytics
    from ultralytics import YOLO
    from ultralytics.models.yolo.detect import DetectionTrainer
    from ultralytics.utils.loss import E2ELoss, v8DetectionLoss
    from ultralytics.utils.torch_utils import unwrap_model

    class PartialLabelDetectionLoss(v8DetectionLoss):
        def get_assigned_targets_and_loss(self, preds, batch):
            class_mask = batch.get("class_loss_mask")
            if class_mask is None:
                return super().get_assigned_targets_and_loss(preds, batch)
            original_bce = self.bce

            def masked_bce(pred_scores, target_scores):
                loss = original_bce(pred_scores, target_scores)
                return loss * class_mask.to(device=loss.device, dtype=loss.dtype)

            self.bce = masked_bce
            try:
                return super().get_assigned_targets_and_loss(preds, batch)
            finally:
                self.bce = original_bce

    class PartialLabelE2ELoss(E2ELoss):
        def __init__(self, model):
            super().__init__(model, loss_fn=PartialLabelDetectionLoss)

    class PartialLabelTrainer(DetectionTrainer):
        def preprocess_batch(self, batch):
            batch = super().preprocess_batch(batch)
            image_files = batch.get("im_file")
            if not image_files or len(image_files) != int(batch["img"].shape[0]):
                raise RuntimeError("Cannot map training batch images to their annotation source")
            mask = torch.ones(
                (len(image_files), 1, len(CLASSES)),
                device=batch["img"].device,
                dtype=batch["img"].dtype,
            )
            for index, image_file in enumerate(image_files):
                image_path = str(image_file)
                if image_path.startswith(str(HYBRID_PREPARED)):
                    if "/bdd/images/" not in image_path and "/visdrone/images/" not in image_path:
                        raise RuntimeError("Unknown legacy training source: " + image_path)
                    # These two sources have exhaustive labels only for IDs 0..4.
                    # Suppress negative classification gradients for classes 5..9.
                    mask[index, :, len(OLD_CLASSES):] = 0
                elif image_path.startswith(str(COCO_PREPARED)):
                    # COCO preparation retained only images without non-target objects;
                    # all ten target classes have complete labels in this source.
                    pass
                else:
                    raise RuntimeError("Unrecognized training image source: " + image_path)
            batch["class_loss_mask"] = mask
            return batch

        def _setup_train(self):
            super()._setup_train()
            core_model = unwrap_model(self.model)
            core_model.criterion = PartialLabelE2ELoss(core_model)
            print(
                "PARTIAL_LABEL_LOSS_READY",
                json.dumps({
                    "legacy_sources_masked_classes": list(range(len(OLD_CLASSES), len(CLASSES))),
                    "fully_annotated_source": "coco",
                    "criterion": "YOLO26 E2ELoss with per-image class-loss mask",
                }, sort_keys=True),
            )

    if ultralytics.__version__ != "8.4.90":
        raise RuntimeError(
            f"Expected ultralytics==8.4.90, found {ultralytics.__version__}"
        )
    if not torch.cuda.is_available():
        raise RuntimeError("Training blocked: CUDA is required; CPU training is disabled")
    gpu_name = torch.cuda.get_device_name(0)
    gpu_vram_gib = torch.cuda.get_device_properties(0).total_memory / 1024**3
    if gpu_vram_gib < 14.0:
        raise RuntimeError(
            f"Training blocked: at least 14 GiB GPU VRAM is required; found {gpu_vram_gib:.1f} GiB"
        )
    if BATCH < 1 or BATCH > 8:
        raise RuntimeError(f"DRONEGCS_BATCH must be between 1 and 8; found {BATCH}")
    if WORKERS < 0 or WORKERS > 12:
        raise RuntimeError(f"DRONEGCS_WORKERS must be between 0 and 12; found {WORKERS}")
    if not VDS_KEY.is_file() or shutil.which("rsync") is None:
        raise RuntimeError("Training blocked: VDS recovery backup channel is unavailable")

    if not checkpoint_path.is_file():
        raise FileNotFoundError(f"Training checkpoint missing: {checkpoint_path}")
    if resume:
        model = YOLO(str(checkpoint_path))
    else:
        sync_to_vds(checkpoint_path)
        model = YOLO(str(checkpoint_path))
    if list(model.model.names.values()) != CLASSES:
        raise RuntimeError("10-class checkpoint has a class-name mismatch")
    if int(model.model.model[-1].nc) != len(CLASSES):
        raise RuntimeError("10-class checkpoint has an invalid Detect head")
    if Path(run_name).name != run_name or not run_name or run_name.startswith("."):
        raise RuntimeError(f"Invalid run name: {run_name!r}")
    if epochs < 1:
        raise RuntimeError(f"Epoch count must be positive; found {epochs}")

    epoch_validation_path = METRICS / f"{run_name}_epoch_source_validation.json"

    def metric_values(values):
        return {
            "map50": float(values.get("metrics/mAP50(B)", 0.0)),
            "map5095": float(values.get("metrics/mAP50-95(B)", 0.0)),
            "precision": float(values.get("metrics/precision(B)", 0.0)),
            "recall": float(values.get("metrics/recall(B)", 0.0)),
        }

    def backup_after_save(trainer):
        last_path = Path(trainer.last)
        if not last_path.is_file():
            raise RuntimeError("Epoch checkpoint last.pt is missing")
        sync_to_vds(last_path)
        best_path = Path(trainer.best)
        if best_path.is_file():
            sync_to_vds(best_path)

        # on_model_save runs after this epoch's checkpoint is written. Validate
        # that exact checkpoint on the two partially-labelled sources, while
        # the standard trainer validation above evaluates all 10 COCO classes.
        epoch_number = int(trainer.epoch) + 1
        from ultralytics import YOLO
        epoch_model = YOLO(str(last_path))
        epoch_result = {
            "epoch": epoch_number,
            "completed_utc": now_utc(),
            "sources": {"coco": metric_values(trainer.metrics)},
        }
        for source in ("bdd", "visdrone"):
            metrics = epoch_model.val(
                data=source_val_yaml[source],
                imgsz=IMGSZ,
                batch=BATCH,
                workers=WORKERS,
                device=0,
                classes=list(range(len(OLD_CLASSES))),
                plots=False,
                verbose=False,
                project=str(METRICS / "epoch_validation"),
                name=f"{run_name}_epoch_{epoch_number:03d}_{source}",
                exist_ok=True,
            )
            epoch_result["sources"][source] = metric_values(metrics.results_dict)

        history = []
        if epoch_validation_path.is_file():
            history = json.loads(epoch_validation_path.read_text())
            if not isinstance(history, list):
                raise RuntimeError("Epoch validation history is not a JSON list")
        history = [row for row in history if int(row.get("epoch", -1)) != epoch_number]
        history.append(epoch_result)
        history.sort(key=lambda row: int(row["epoch"]))
        atomic_text(epoch_validation_path, json.dumps(history, indent=2))
        sync_to_vds(epoch_validation_path)
        print("EPOCH_SOURCE_VALIDATION_COMPLETE", json.dumps(epoch_result, sort_keys=True))

    model.add_callback("on_model_save", backup_after_save)
    print(
        "TRAINING_10CLASS_START",
        json.dumps({
            "gpu": gpu_name,
            "gpu_vram_gib": round(gpu_vram_gib, 2),
            "checkpoint": str(checkpoint_path),
            "data": str(data_yaml),
            "classes": CLASS_NAMES,
            "sources": list(SOURCES),
            "epochs": epochs,
            "batch": BATCH,
            "workers": WORKERS,
            "imgsz": IMGSZ,
            "optimizer": "AdamW (fresh state)",
            "lr0": 0.0015,
            "resume": bool(resume),
            "epoch_validation": [
                "coco: all 10 classes",
                "bdd: classes 0..4",
                "visdrone: classes 0..4",
            ],
            "epoch_validation_history": str(epoch_validation_path),
        }, sort_keys=True),
    )
    model.train(
        data=str(data_yaml),
        imgsz=IMGSZ,
        epochs=epochs,
        batch=BATCH,
        workers=WORKERS,
        device=0,
        amp=True,
        cache=False,
        optimizer="AdamW",
        lr0=0.0015,
        lrf=0.01,
        warmup_epochs=3.0,
        cos_lr=True,
        close_mosaic=10,
        patience=15,
        val=True,
        save=True,
        save_period=1,
        plots=True,
        seed=SEED,
        deterministic=True,
        project=str(RUNS),
        name=run_name,
        exist_ok=bool(resume),
        pretrained=False,
        resume=bool(resume),
        trainer=PartialLabelTrainer,
        verbose=True,
    )

    # Ultralytics may append "-2", "-3", ... when the requested run name
    # already exists (exist_ok=False). Always use the actual trainer save_dir;
    # reconstructing RUNS/run_name can point at an older/incomplete run.
    trainer = getattr(model, "trainer", None)
    actual_save_dir = getattr(trainer, "save_dir", None)
    if actual_save_dir is None:
        raise RuntimeError(
            "Training returned without exposing trainer.save_dir; "
            "cannot safely identify the completed run directory."
        )
    run_dir = Path(actual_save_dir).resolve()
    best = run_dir / "weights" / "best.pt"
    last = run_dir / "weights" / "last.pt"

    def verified_checkpoint(path: Path):
        if not path.is_file() or path.stat().st_size == 0:
            return None
        try:
            candidate = YOLO(str(path))
            names = list(candidate.model.names.values())
            nc = int(candidate.model.model[-1].nc)
            if names != CLASSES or nc != len(CLASSES):
                raise RuntimeError(
                    f"class contract mismatch: names={names!r}, nc={nc}"
                )
            return candidate
        except Exception as exc:
            print("CHECKPOINT_REJECTED", str(path), repr(exc))
            return None

    selected = best
    final_model = verified_checkpoint(best)
    if final_model is None:
        selected = last
        final_model = verified_checkpoint(last)
    if final_model is None:
        raise RuntimeError(
            "Training finished, but neither checkpoint passed reload and "
            f"10-class validation: best={best} exists={best.is_file()}, "
            f"last={last} exists={last.is_file()}"
        )
    print(
        "TRAINING_CHECKPOINT_VERIFIED",
        json.dumps({
            "run_dir": str(run_dir),
            "selected": str(selected),
            "best_exists": best.is_file(),
            "last_exists": last.is_file(),
            "classes": CLASSES,
            "nc": len(CLASSES),
            "size_bytes": selected.stat().st_size,
            "sha256": hashlib.sha256(selected.read_bytes()).hexdigest(),
        }, sort_keys=True),
    )
    sync_to_vds(selected)

    results = {
        "schema_version": 1,
        "checkpoint": str(selected),
        "classes": CLASS_NAMES,
        "updated_utc": now_utc(),
        "sources": {},
    }
    for source, yaml_path in source_val_yaml.items():
        validation_classes = list(range(len(OLD_CLASSES))) if source in ("bdd", "visdrone") else None
        metrics = final_model.val(
            data=yaml_path,
            imgsz=IMGSZ,
            batch=BATCH,
            device=0,
            classes=validation_classes,
            plots=False,
            verbose=False,
        )
        values = metrics.results_dict
        results["sources"][source] = {
            "map50": float(values.get("metrics/mAP50(B)", 0.0)),
            "map5095": float(values.get("metrics/mAP50-95(B)", 0.0)),
            "precision": float(values.get("metrics/precision(B)", 0.0)),
            "recall": float(values.get("metrics/recall(B)", 0.0)),
        }
    METRICS.mkdir(parents=True, exist_ok=True)
    report_path = METRICS / f"final_source_validation_{run_name}.json"
    atomic_text(report_path, json.dumps(results, indent=2))
    sync_to_vds(report_path)
    print("TRAINING_10CLASS_COMPLETE", json.dumps(results, sort_keys=True))


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--source-checkpoint", type=Path, default=SOURCE_CHECKPOINT_DEFAULT)
    parser.add_argument("--data-only", action="store_true",
                        help="Build and validate manifests only; safe while training is active.")
    parser.add_argument("--train", action="store_true",
                        help="Expand the final 5-class checkpoint and start the first 10-class run.")
    parser.add_argument("--resume", action="store_true",
                        help="Resume a 10-class run from its own last.pt, preserving optimizer state.")
    parser.add_argument("--resume-run-name", default="yolo26n_hybrid_10class_coco",
                        help="Run directory to resume; use the fine-tune run name to resume that stage.")
    parser.add_argument("--finetune", action="store_true",
                        help="Start a separate fine-tuning stage from a completed 10-class best.pt.")
    parser.add_argument("--finetune-source-checkpoint", type=Path,
                        default=RUNS / "yolo26n_hybrid_10class_coco" / "weights" / "best.pt")
    parser.add_argument("--finetune-epochs", type=int, default=20)
    parser.add_argument("--finetune-run-name", default="yolo26n_hybrid_10class_coco_finetune_01")
    args = parser.parse_args()

    modes = (args.data_only, args.train, args.resume, args.finetune)
    if sum(modes) > 1:
        parser.error("Choose only one of --data-only, --train, --resume, or --finetune")
    if Path(args.resume_run_name).name != args.resume_run_name:
        parser.error("--resume-run-name must be a simple run directory name")
    if Path(args.finetune_run_name).name != args.finetune_run_name:
        parser.error("--finetune-run-name must be a simple run directory name")
    if args.finetune_epochs < 1:
        parser.error("--finetune-epochs must be positive")

    data_yaml, source_val_yaml, report = build_dataset()
    if args.data_only:
        print("DATA_ONLY_COMPLETE; no checkpoint read and no training started.")
        return

    assert_legacy_training_stopped()
    if args.resume:
        resume_run_dir = RUNS / args.resume_run_name
        resume_checkpoint = resume_run_dir / "weights" / "last.pt"
        if not resume_checkpoint.is_file():
            raise FileNotFoundError(f"10-class resume checkpoint missing: {resume_checkpoint}")
        resume_epochs = EPOCHS
        args_yaml = resume_run_dir / "args.yaml"
        if args_yaml.is_file():
            saved_args = yaml.safe_load(args_yaml.read_text()) or {}
            resume_epochs = int(saved_args.get("epochs", EPOCHS))
        print("RESUMING_10CLASS_RUN", args.resume_run_name, resume_checkpoint, "epochs", resume_epochs)
        train_model(
            resume_checkpoint, data_yaml, source_val_yaml,
            resume=True, run_name=args.resume_run_name, epochs=resume_epochs,
        )
        return

    if args.finetune:
        source_checkpoint = args.finetune_source_checkpoint
        if not source_checkpoint.is_file():
            raise FileNotFoundError(f"Fine-tune source best.pt missing: {source_checkpoint}")
        new_run_dir = RUNS / args.finetune_run_name
        if new_run_dir.exists():
            raise FileExistsError(
                f"Fine-tune run already exists: {new_run_dir}. Choose a new --finetune-run-name; "
                "use --resume --resume-run-name for an interrupted stage."
            )
        from ultralytics import YOLO
        source_model = YOLO(str(source_checkpoint))
        if list(source_model.model.names.values()) != CLASSES:
            raise RuntimeError("Fine-tune source checkpoint is not the expected 10-class model")
        if int(source_model.model.model[-1].nc) != len(CLASSES):
            raise RuntimeError("Fine-tune source checkpoint has an invalid Detect head")
        print(
            "FINETUNE_10CLASS_START",
            json.dumps({
                "source_checkpoint": str(source_checkpoint),
                "run_name": args.finetune_run_name,
                "epochs": args.finetune_epochs,
                "optimizer_policy": "fresh AdamW; source best.pt weights retained",
            }, sort_keys=True),
        )
        train_model(
            source_checkpoint, data_yaml, source_val_yaml,
            resume=False, run_name=args.finetune_run_name, epochs=args.finetune_epochs,
        )
        return

    checkpoint_path = expand_checkpoint(args.source_checkpoint, data_yaml)
    print("PREPARED_10CLASS_CHECKPOINT", checkpoint_path)
    if args.train:
        train_model(
            checkpoint_path, data_yaml, source_val_yaml,
            resume=False, run_name="yolo26n_hybrid_10class_coco", epochs=EPOCHS,
        )
    else:
        print("PREPARATION_COMPLETE; training was not started. Use --train after reviewing the report.")


if __name__ == "__main__":
    main()
