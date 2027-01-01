#!/usr/bin/env bash
set -Eeuo pipefail

# DroneGCS YOLO26n 10-class training server bootstrap.
# Does NOT install NVIDIA drivers/CUDA toolkit, Android SDK, Gradle, or build APKs.
# Does NOT download datasets, start/stop training, or delete existing data/checkpoints.

REPO="${DRONEGCS_REPO:-/home/ubuntu/DroneGCS}"
WORK="${DRONEGCS_WORK:-/home/ubuntu/dronegcs-work}"
VENV="${DRONEGCS_VENV:-$WORK/.venv}"
PYTHON_BIN="${DRONEGCS_PYTHON:-python3}"
REQ="$REPO/yolo26n-hybrid-colab/requirements-training-server.txt"
PREP="$REPO/yolo26n-hybrid-colab/prepare_train_yolo26n_hybrid_10class_coco.py"
MIN_RAM_GIB="${DRONEGCS_MIN_RAM_GIB:-14}"
MIN_VRAM_MIB="${DRONEGCS_MIN_VRAM_MIB:-14336}"
MIN_DISK_GIB="${DRONEGCS_MIN_DISK_GIB:-25}"
TORCH_VERSION="${DRONEGCS_TORCH_VERSION:-2.6.0}"
TORCHVISION_VERSION="${DRONEGCS_TORCHVISION_VERSION:-0.21.0}"
TORCH_INDEX="${DRONEGCS_TORCH_INDEX_URL:-https://download.pytorch.org/whl/cu126}"
ACTION="${1:-install}"

log(){ printf '\n[%s] %s\n' "$(date -u +%FT%TZ)" "$*"; }
die(){ echo "ERROR: $*" >&2; exit 1; }
as_root(){ if [[ "$EUID" -eq 0 ]]; then "$@"; elif command -v sudo >/dev/null 2>&1; then sudo "$@"; else die "Need root or sudo for OS packages."; fi; }

case "$ACTION" in
  install|check) ;;
  *) echo "Usage: $0 [install|check]"; exit 2 ;;
esac

[[ -f "$PREP" ]] || die "10-class preparation script not found: $PREP. Fetch branch feature/yolo26n-10class-coco-training first."
[[ -f "$REQ" ]] || die "Training requirements file missing: $REQ"
command -v nvidia-smi >/dev/null 2>&1 || die "NVIDIA driver is not installed/visible. Install the provider's driver first; this script never installs or changes drivers."
command -v "$PYTHON_BIN" >/dev/null 2>&1 || die "Python not found: $PYTHON_BIN"

log "GPU/driver inventory"
nvidia-smi --query-gpu=name,driver_version,memory.total --format=csv,noheader || die "nvidia-smi failed"
log "RAM and disk preflight"
"$PYTHON_BIN" - "$WORK" "$MIN_RAM_GIB" "$MIN_DISK_GIB" <<'PY'
import os, shutil, sys
work, min_ram, min_disk = sys.argv[1], float(sys.argv[2]), float(sys.argv[3])
ram = os.sysconf("SC_PHYS_PAGES") * os.sysconf("SC_PAGE_SIZE") / 1024**3
disk_path = work if os.path.exists(work) else os.path.dirname(work)
free = shutil.disk_usage(disk_path).free / 1024**3
print(f"RAM_GIB={ram:.1f} FREE_DISK_GIB={free:.1f} PATH={disk_path}")
if ram < min_ram:
    raise SystemExit(f"Need at least {min_ram:.1f} GiB RAM; found {ram:.1f} GiB")
if free < min_disk:
    raise SystemExit(f"Need at least {min_disk:.1f} GiB free disk; found {free:.1f} GiB")
PY

if [[ "$ACTION" == "check" ]]; then
  [[ -x "$VENV/bin/python" ]] || die "Training venv not installed: $VENV"
  "$VENV/bin/python" - <<PY
import torch, ultralytics, yaml, tqdm, PIL, numpy
print("torch", torch.__version__, "torch_cuda", torch.version.cuda)
print("ultralytics", ultralytics.__version__)
print("cuda_available", torch.cuda.is_available())
if not torch.cuda.is_available(): raise SystemExit("CUDA is unavailable in this environment")
name = torch.cuda.get_device_name(0)
vram = torch.cuda.get_device_properties(0).total_memory / 1024**2
print("gpu", name, "vram_mib", round(vram))
if vram < $MIN_VRAM_MIB: raise SystemExit("GPU VRAM below configured minimum")
if ultralytics.__version__ != "8.4.90": raise SystemExit("Ultralytics version mismatch")
if "A10" not in name.upper(): print("WARNING: model training script currently enforces Tesla A10; GPU preflight alone does not override that restriction.")
PY
  exit 0
fi

log "Install OS utilities only (no NVIDIA driver/CUDA toolkit/Android/Gradle)"
as_root apt-get update
as_root env DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends \
  python3 python3-venv python3-dev build-essential git curl wget rsync openssh-client \
  unzip zip jq pciutils tmux libglib2.0-0 libgl1
mkdir -p "$WORK" "$WORK/run" "$WORK/logs" "$WORK/config"
chown -R "$(stat -c '%U' "$WORK" 2>/dev/null || echo ubuntu):$(stat -c '%G' "$WORK" 2>/dev/null || echo ubuntu)" "$WORK" 2>/dev/null || true

if [[ ! -x "$VENV/bin/python" ]]; then
  log "Create isolated Python environment at $VENV"
  "$PYTHON_BIN" -m venv "$VENV"
else
  log "Reuse existing Python environment; no environment/data deletion"
fi
"$VENV/bin/python" -m pip install --upgrade pip setuptools wheel

# Reuse a working CUDA-enabled PyTorch install. Install a known CUDA 12.6 wheel
# only when PyTorch is absent; never silently replace an existing torch build.
if ! "$VENV/bin/python" -c 'import torch' >/dev/null 2>&1; then
  log "Install pinned CUDA PyTorch $TORCH_VERSION (cu126)"
  "$VENV/bin/python" -m pip install "torch==$TORCH_VERSION" "torchvision==$TORCHVISION_VERSION" --index-url "$TORCH_INDEX"
else
  log "Existing PyTorch found; preserve its version and validate CUDA below"
fi

log "Install pinned 10-class training dependencies"
"$VENV/bin/python" -m pip install -r "$REQ"

log "Validate Python/CUDA/runtime contract"
"$VENV/bin/python" - "$MIN_VRAM_MIB" <<'PY'
import sys
import torch, ultralytics, yaml, tqdm, PIL, numpy, requests
minimum = int(sys.argv[1])
print("torch:", torch.__version__, "compiled_cuda:", torch.version.cuda)
print("ultralytics:", ultralytics.__version__)
print("numpy:", numpy.__version__)
if ultralytics.__version__ != "8.4.90":
    raise SystemExit("Expected ultralytics==8.4.90")
if not torch.cuda.is_available():
    raise SystemExit("CUDA unavailable. Check NVIDIA driver/PyTorch wheel compatibility.")
name = torch.cuda.get_device_name(0)
vram = torch.cuda.get_device_properties(0).total_memory / 1024**2
print("GPU:", name, "VRAM_MiB:", round(vram))
if vram < minimum:
    raise SystemExit(f"GPU VRAM too small: {vram:.0f} MiB < {minimum} MiB")
if "A10" not in name.upper():
    print("WARNING: current 10-class training code explicitly requires Tesla A10; installer does not remove that guard.")
PY

cat > "$WORK/activate.sh" <<EOF
#!/usr/bin/env bash
# DroneGCS training environment
source "$VENV/bin/activate"
export DRONEGCS_WORK="$WORK"
export PYTHONUNBUFFERED=1
EOF
chmod 755 "$WORK/activate.sh"

cat > "$WORK/config/training-server.env" <<EOF
DRONEGCS_REPO=$REPO
DRONEGCS_WORK=$WORK
DRONEGCS_VENV=$VENV
DRONEGCS_MIN_RAM_GIB=$MIN_RAM_GIB
DRONEGCS_MIN_VRAM_MIB=$MIN_VRAM_MIB
DRONEGCS_MIN_DISK_GIB=$MIN_DISK_GIB
EOF
chmod 600 "$WORK/config/training-server.env"

log "Install complete. No training was started."
echo "Activate: source $WORK/activate.sh"
echo "Readiness check: $0 check"
echo "10-class preparation: $VENV/bin/python $PREP --data-only"
echo "After the current training process has exited and its final checkpoint is verified, use the 10-class workflow documented in yolo26n-hybrid-colab/README_10CLASS_COCO.md."
echo "Persistent data preserved under: $WORK"
echo "VDS backup key is not created or replaced: $HOME/.ssh/dronegcs_backup"
