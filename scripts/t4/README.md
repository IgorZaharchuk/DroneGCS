# NVIDIA T4 one-click setup

This prepares a clean, repeatable Python environment for comparing the old YOLO26s VisDrone and new YOLO26n Hybrid models on the replacement T4 server.

## One-command install

From the repository checkout:

```bash
bash scripts/t4/setup.sh
```

Or directly on the server (no repository clone required):

```bash
curl -fsSL https://raw.githubusercontent.com/IgorZaharchuk/DroneGCS/feature/t4-one-click-setup/scripts/t4/setup.sh | bash
```

The script is safe to rerun. Defaults:

- Work area: `~/dronegcs-work`
- Virtual environment: `~/dronegcs-work/.venv`
- Model/artifact staging: `~/dronegcs-work/artifacts`
- Benchmark outputs: `~/dronegcs-work/benchmark`
- Logs: `~/dronegcs-work/logs`
- Pip cache: `~/dronegcs-work/cache/pip`

Override paths with `DRONEGCS_WORK_DIR` and `DRONEGCS_VENV_DIR`. Override the interpreter with `PYTHON_BIN`.

## What it installs

- Ubuntu/Debian command-line prerequisites when needed: git, ffmpeg, jq, build-essential and Python venv support.
- Python 3.10+ virtual environment.
- PyTorch 2.6.0 + torchvision 0.21.0 from the CUDA 12.4 wheel index.
- Ultralytics 8.4.90.
- ai-edge-litert 2.5.0 and Pillow 12.1.0.

The T4 is expected to report CUDA compute capability 7.5. The script checks `nvidia-smi`, PyTorch CUDA visibility and device capability, then writes `~/dronegcs-work/logs/t4-setup-report.txt`.

## Safety and scope

- Does not format disks, change drivers, edit SSH/GPU/container configuration, clone or reset repositories, or modify existing model/data files.
- Does not download datasets, checkpoints, videos or exported models.
- Does not claim the benchmark is ready merely because packages installed.
- If CUDA is unavailable, the script exits with code 2 and leaves the diagnostic report for troubleshooting.

After setup, inventory the transferred artifacts before downloading anything. The benchmark must use the exact same source frames/crop for each model and must report FP32 and W8A8 separately.
