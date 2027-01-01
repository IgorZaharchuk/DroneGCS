# 10-class training server installer

This installer provisions the Python/CUDA training environment only. It does
not install or change NVIDIA drivers, does not download/replace datasets, does
not stop or start training, and does not install Android SDK/Gradle or build APKs.

## Expected server profile

- Ubuntu 22.04/24.04, Python 3.10 or newer.
- NVIDIA driver already installed by the cloud provider.
- At least 14 GiB system RAM, 14 GiB GPU VRAM and 25 GiB free disk by default. The disk threshold covers environment/bootstrap headroom only; dataset and checkpoint storage must be sized separately.
- The 10-class trainer accepts CUDA GPUs with at least 14 GiB VRAM. Default
  training profile is batch 4 / workers 4 for the budget 16-GiB VRAM tier.
- Recovery channel uses the existing SSH key at
  `~/.ssh/dronegcs_backup`; the installer never creates, prints, or replaces it.

Thresholds can be overridden with `DRONEGCS_MIN_RAM_GIB`,
`DRONEGCS_MIN_VRAM_MIB`, and `DRONEGCS_MIN_DISK_GIB`. Prepared datasets are not
downloaded or copied by the installer; they must already exist or be transferred
to the paths listed in `README_10CLASS_COCO.md`.

## Install

Fetch/check out `feature/yolo26n-10class-coco-training`, then run:

```bash
cd /home/ubuntu/DroneGCS
bash scripts/install_yolo26n_training_server.sh install
source /home/ubuntu/dronegcs-work/activate.sh
bash scripts/install_yolo26n_training_server.sh check
```

The installer reuses an existing venv and data tree. It only creates the venv
when absent. If PyTorch is absent, the installer selects the CUDA wheel channel from the
installed NVIDIA driver (cu130 for 580.65+, cu126 for 560.28+, cu124 for 550.54+)
and installs the matching torch/torchvision pair. An existing PyTorch build is
preserved and checked rather than silently downgraded. Exact resolved versions
are recorded in `dronegcs-work/config/python-environment.txt`. You can override
the wheel index or exact torch versions with `DRONEGCS_TORCH_INDEX_URL`,
`DRONEGCS_TORCH_VERSION`, and `DRONEGCS_TORCHVISION_VERSION`. If CUDA validation
fails, stop and resolve driver/wheel compatibility before training.

## Detached training sessions

The installer also installs `tmux`. Start a training stage only when the
corresponding checkpoint transition is safe:

```bash
bash scripts/run_yolo26n_10class_training.sh start --train
bash scripts/run_yolo26n_10class_training.sh status
bash scripts/run_yolo26n_10class_training.sh attach
```

The tmux session survives SSH disconnects. Logs are written to
`/home/ubuntu/dronegcs-work/logs/yolo26n-10class.log`. A server reboot still
requires a manual resume from the latest backed-up checkpoint.

For a completed first 10-class stage, start fine-tuning from its `best.pt`:

```bash
bash scripts/run_yolo26n_10class_training.sh start --finetune --finetune-epochs 20
```

If that stage is interrupted, resume its own optimizer state:

```bash
bash scripts/run_yolo26n_10class_training.sh start --resume --resume-run-name yolo26n_hybrid_10class_coco_finetune_01
```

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
