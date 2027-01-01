# YOLO26n Hybrid 10-class + COCO transition

This is an isolated successor to the 5-class BDD + VisDrone A10 run. It does
not edit or overwrite the active 5-class launcher, its prepared dataset, run
directory, or checkpoint. It lives on
`feature/yolo26n-10class-coco-training`.

## Sources and class contract

Class IDs are fixed:

| ID | Class |
|---:|---|
| 0 | person |
| 1 | car |
| 2 | bus |
| 3 | truck |
| 4 | two_three_wheeler |
| 5 | airplane |
| 6 | bird |
| 7 | train |
| 8 | boat |
| 9 | animal |

The launcher reads existing prepared BDD and VisDrone data from
`/home/ubuntu/dronegcs-work/yolo26n_hybrid_1088/prepared` and the already
prepared COCO subset from
`/home/ubuntu/dronegcs-work/coco_obstacles/prepared`. It validates every
image/label pair and all YOLO rows. Images are not copied or reprocessed.

Training samples are balanced by source (one third each); only the smaller
sources are deterministically repeated to match the largest source. All
available validation images are retained, and final validation is reported
separately for BDD, VisDrone, and COCO.

**Partial-label handling:** the existing BDD/VisDrone prepared labels contain
only the original five classes. COCO supplies all ten classes. The custom
YOLO26 end-to-end loss applies a per-image class mask: for BDD/VisDrone it
suppresses classification loss for IDs 5–9, while retaining box and
classification losses for IDs 0–4. COCO contributes all ten classes with the
normal loss. This prevents unlabelled new classes in legacy-source images from
being treated as negative examples. Epoch-by-epoch validation uses the fully
annotated COCO validation set; final BDD/VisDrone validation is restricted to
IDs 0–4, and COCO validation covers all ten classes.

## Safe sequence

The local worktree currently contains unrelated staged/unstaged changes.
Fetch this branch without checking it out, and place the launcher outside the
repository so no local tracked or staged files are changed:

```bash
cd /home/ubuntu/DroneGCS
git fetch origin refs/heads/feature/yolo26n-10class-coco-training:refs/remotes/origin/feature/yolo26n-10class-coco-training
git show origin/feature/yolo26n-10class-coco-training:yolo26n-hybrid-colab/prepare_train_yolo26n_hybrid_10class_coco.py > /home/ubuntu/dronegcs-work/prepare_train_yolo26n_hybrid_10class_coco.py
source /home/ubuntu/dronegcs-work/activate.sh
```

While the old 5-class process is still running, only build/validate the new
manifests. This does not read or modify its checkpoint:

```bash
python /home/ubuntu/dronegcs-work/prepare_train_yolo26n_hybrid_10class_coco.py --data-only
```

After the 5-class training process has exited and its final `last.pt` is verified,
build the isolated 10-class initialization checkpoint (no training starts). The
script now defaults to that final `last.pt`; pass `--source-checkpoint` explicitly
if the reviewed checkpoint is stored elsewhere:

```bash
python /home/ubuntu/dronegcs-work/prepare_train_yolo26n_hybrid_10class_coco.py
```

Review `/home/ubuntu/dronegcs-work/yolo26n_hybrid_10class_coco/prepared/dataset_10class_report.json`
and the expanded checkpoint under `checkpoints/`. Then start the new 10-class CUDA run:

```bash
python /home/ubuntu/dronegcs-work/prepare_train_yolo26n_hybrid_10class_coco.py --train
```

If the new 10-class run is interrupted, resume that run (not the old 5-class
checkpoint) with:

```bash
python /home/ubuntu/dronegcs-work/prepare_train_yolo26n_hybrid_10class_coco.py --resume
```

## Checkpoint transition

The transition uses the source checkpoint's EMA weights. It constructs a
YOLO26n Detect head with `nc=10`, copies all same-shaped tensors, and copies
the original five class channels into the first five outputs of all six
classification projections: three `cv3` and three `one2one_cv3` layers.
The five new class channels retain the new head's initialization. The script
asserts that exactly 12 classifier tensors were expanded and reloads the
result through Ultralytics before accepting it.

The old AdamW optimizer state is intentionally not transferred because the
classification parameter shapes changed. The 10-class run starts a fresh
AdamW optimizer with the learned model weights; its own later resumes preserve
the new optimizer state normally.

Training is restricted to Ultralytics 8.4.90 and a CUDA GPU with at least
14 GiB VRAM. CPU training is disabled. The default budget profile is batch 4 /
workers 4; override with DRONEGCS_BATCH and DRONEGCS_WORKERS only after
measuring peak VRAM. Checkpoints are saved every epoch and stage-specific
latest/best files are backed up to the configured VDS recovery host. The launcher checks
`/proc` and refuses checkpoint expansion/training while another 5-class or
10-class training process is still alive. It never stops that process.

## Fine-tuning after the first 60-epoch stage

After the first 10-class run has exited, review its validation report and
`runs/yolo26n_hybrid_10class_coco/weights/best.pt`. Fine-tuning starts from
that best checkpoint, creates a new run directory, and uses a fresh AdamW
optimizer. It never overwrites the original 60-epoch run:

```bash
python prepare_train_yolo26n_hybrid_10class_coco.py --finetune \
  --finetune-source-checkpoint /home/ubuntu/dronegcs-work/yolo26n_hybrid_10class_coco/runs/yolo26n_hybrid_10class_coco/weights/best.pt \
  --finetune-epochs 20 \
  --finetune-run-name yolo26n_hybrid_10class_coco_finetune_01
```

If that fine-tune stage is interrupted, resume its own optimizer/checkpoint
state without touching the original stage:

```bash
python prepare_train_yolo26n_hybrid_10class_coco.py --resume \
  --resume-run-name yolo26n_hybrid_10class_coco_finetune_01
```

Each stage has a distinct local run directory, validation report and VDS backup
namespace. The default `--resume` target remains the original 10-class run.

## Verification status

- Implemented in this branch: isolated dataset-manifest builder, label validation,
  source-balanced sampling, 5-to-10-class EMA transfer, fresh-optimizer training,
  separate-source final validation, and 10-class resume mode.
- Static review performed: classifier state-dict key matching checked against the
  observed YOLO26 names (`cv3.0.2.weight`, `one2one_cv3.0.2.weight`, etc.); the
  partial-label mask follows the Ultralytics 8.4.90 E2E loss entry points.
- Not yet run on a live training GPU: Python compile, data-only preflight, actual checkpoint
  expansion/reload, training smoke test, CI, or full training.
- No training was started and no existing checkpoint was changed by this branch.
