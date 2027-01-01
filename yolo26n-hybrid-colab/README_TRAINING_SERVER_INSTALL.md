# 10-class training server installer

This installer provisions the Python/CUDA training environment only. It does
not install or change NVIDIA drivers, does not download/replace datasets, does
not stop or start training, and does not install Android SDK/Gradle or build APKs.

## Expected server profile

- Ubuntu 22.04/24.04, Python 3.10 or newer.
- NVIDIA driver already installed by the cloud provider.
- At least 14 GiB system RAM, 14 GiB GPU VRAM and 25 GiB free disk by default.
- The 10-class trainer accepts CUDA GPUs with at least 14 GiB VRAM. Default
  training profile is batch 4 / workers 4 for the budget 16-GiB VRAM tier.
- Recovery channel uses the existing SSH key at
  `~/.ssh/dronegcs_backup`; the installer never creates, prints, or replaces it.

Thresholds can be overridden with `DRONEGCS_MIN_RAM_GIB`,
`DRONEGCS_MIN_VRAM_MIB`, and `DRONEGCS_MIN_DISK_GIB`.

## Install

Fetch/check out `feature/yolo26n-10class-coco-training`, then run:

```bash
cd /home/ubuntu/DroneGCS
bash scripts/install_yolo26n_training_server.sh install
source /home/ubuntu/dronegcs-work/activate.sh
bash scripts/install_yolo26n_training_server.sh check
```

The installer reuses an existing venv and data tree. It only creates the venv
when absent. If PyTorch is absent it installs the pinned CUDA 12.6 wheel;
an existing PyTorch build is preserved and checked rather than silently
downgraded. If CUDA validation fails, stop and resolve driver/wheel compatibility
before training.

## Data and checkpoint safety

The installer does not run the dataset builder or touch checkpoints. The
10-class preparation script's `--data-only` mode can be run separately while
the existing training process is active:

```bash
python /home/ubuntu/DroneGCS/yolo26n-hybrid-colab/prepare_train_yolo26n_hybrid_10class_coco.py --data-only
```

Do not run checkpoint expansion or start the next training stage until the
current run has exited and its final `best.pt`/`last.pt` has been inspected
and backed up. Follow `README_10CLASS_COCO.md` for the stage transition and
resume commands. After the 60-epoch 10-class run completes, `--finetune` starts
a separate 20-epoch stage from that run's `best.pt`, with a fresh AdamW optimizer
and independent checkpoint/metrics/backup names. If interrupted, resume that
stage with `--resume --resume-run-name yolo26n_hybrid_10class_coco_finetune_01`.

## Explicit exclusions

No Android SDK, Gradle, APK build, phone installation, runtime model replacement,
NVIDIA driver installation, CUDA toolkit installation, dataset deletion, or
checkpoint cleanup.
