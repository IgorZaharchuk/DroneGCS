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

- Work area: `~/dronegcs-t4-work`
- Virtual environment: `~/dronegcs-t4-work/.venv`
- Model/artifact staging: `~/dronegcs-t4-work/artifacts`
- Benchmark outputs: `~/dronegcs-t4-work/benchmark`
- Logs: `~/dronegcs-t4-work/logs`

Override paths with `DRONEGCS_WORK_DIR` and `DRONEGCS_VENV_DIR`. Override the interpreter with `PYTHON_BIN`.

## What it installs

- Detects the NVIDIA PCI device first. On Ubuntu, if the driver is absent or not loaded, installs the selected recommended NVIDIA driver package through privileged APT (the current T4 host selected `nvidia-driver-620-open`), then exits with code 10 and asks for a reboot. Run the same command again after reboot to continue.
- On Debian, it deliberately stops if the driver is absent: configure the official non-free driver repository for the installed kernel and install the matching `nvidia-driver` package manually, reboot, then rerun. It never edits APT sources or guesses a driver version.
- Ubuntu/Debian command-line prerequisites when needed: `pciutils`, git, ffmpeg, jq, build-essential and the matching `pythonX.Y-venv` package. The script checks `ensurepip` directly and installs the matching venv package when missing. An incomplete virtualenv from a failed attempt is preserved with an `.incomplete.<timestamp>` suffix before recreation.
- Python 3.10+ virtual environment.
- PyTorch 2.6.0 + torchvision 0.21.0 from the CUDA 12.4 wheel index.
- Ultralytics 8.4.90.
- ai-edge-litert 2.5.0 and Pillow 12.1.0.

The T4 is expected to report CUDA compute capability 7.5. The script checks `nvidia-smi`, PyTorch CUDA visibility and device capability, then writes `~/dronegcs-t4-work/logs/t4-setup-report.txt`.

## Safety and scope

- Does not format disks, change SSH/GPU/container configuration, clone or reset repositories, or modify existing model/data files. On Ubuntu only, it installs the distribution-recommended NVIDIA driver when missing; a reboot is required before Python/CUDA setup continues.
- Does not download datasets, checkpoints, videos or exported models.
- Does not claim the benchmark is ready merely because packages installed.
- If no NVIDIA PCI device is visible, the script stops before driver installation so VM/GPU passthrough can be fixed.
- If CUDA is unavailable after the driver stage, the script exits with code 2 and leaves the diagnostic report for troubleshooting.

After setup, inventory the transferred artifacts before downloading anything. The benchmark must use the exact same source frames/crop for each model and must report FP32 and W8A8 separately.
