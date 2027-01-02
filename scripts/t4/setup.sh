#!/usr/bin/env bash
# One-command bootstrap for the DroneGCS model-comparison workstation (NVIDIA T4).
# Safe to re-run. Does not download datasets/models or modify repository source.
set -Eeuo pipefail

ROOT_DIR="${DRONEGCS_WORK_DIR:-$HOME/dronegcs-t4-work}"
VENV_DIR="${DRONEGCS_VENV_DIR:-$ROOT_DIR/.venv}"
PYTHON_BIN="${PYTHON_BIN:-python3}"
TORCH_VERSION="2.6.0"
TORCHVISION_VERSION="0.21.0"
ULTRALYTICS_VERSION="8.4.90"
LITERT_VERSION="2.5.0"
PILLOW_VERSION="12.1.0"

log() { printf '[DroneGCS-T4] %s\n' "$*"; }
die() { log "ERROR: $*"; exit 1; }
have() { command -v "$1" >/dev/null 2>&1; }

log "Work directory: $ROOT_DIR"
log "Virtual environment: $VENV_DIR"

if [[ ! -f /etc/os-release ]]; then
  die "Cannot identify OS. This bootstrap supports Ubuntu/Debian."
fi
# shellcheck disable=SC1091
. /etc/os-release
case "${ID:-}" in
  ubuntu|debian) ;;
  *) die "Unsupported OS: ${PRETTY_NAME:-unknown}. Use Ubuntu or Debian." ;;
esac

if ! have "$PYTHON_BIN"; then
  die "$PYTHON_BIN not found. Install Python 3.10+ and retry (or set PYTHON_BIN)."
fi
PYTHON_VERSION="$("$PYTHON_BIN" -c 'import sys; print("%d.%d" % sys.version_info[:2])')"
PYTHON_MAJOR="${PYTHON_VERSION%.*}"
PYTHON_MINOR="${PYTHON_VERSION#*.}"
if (( PYTHON_MAJOR < 3 || (PYTHON_MAJOR == 3 && PYTHON_MINOR < 10) )); then
  die "Python 3.10+ required; found $PYTHON_VERSION."
fi

# Verify that the host exposes the NVIDIA PCI device before attempting driver installation.
if ! have lspci; then
  if have apt-get; then
    if [[ "$EUID" -eq 0 ]]; then APT=(apt-get); elif have sudo; then APT=(sudo apt-get); else
      die "pciutils/lspci is missing. Install pciutils, then rerun."
    fi
    "${APT[@]}" update
    DEBIAN_FRONTEND=noninteractive "${APT[@]}" install -y pciutils
  else
    die "lspci is missing; install pciutils and rerun."
  fi
fi
if ! lspci -nn | grep -qi '10de:'; then
  die "No NVIDIA PCI device (vendor 10de) is visible to this Linux host. Check VM GPU passthrough/instance assignment before installing a driver."
fi
log "NVIDIA PCI device detected:"
lspci -nn | grep -i '10de:' || true

# A bare Linux image has no NVIDIA kernel driver. On Ubuntu, install the
# distribution-recommended driver, then stop and require a reboot before
# installing CUDA-enabled Python packages. Do not guess a driver version.
if ! have nvidia-smi || ! nvidia-smi >/dev/null 2>&1; then
  case "${ID:-}" in
    ubuntu)
      log "NVIDIA driver is absent or not loaded. Installing Ubuntu's recommended driver..."
      if [[ "$EUID" -eq 0 ]]; then APT=(apt-get); elif have sudo; then APT=(sudo apt-get); else
        die "sudo/root is required to install the NVIDIA driver."
      fi
      "${APT[@]}" update
      DEBIAN_FRONTEND=noninteractive "${APT[@]}" install -y ubuntu-drivers-common
      if ! have ubuntu-drivers; then die "ubuntu-drivers command was not installed."; fi
      ubuntu-drivers devices || true
      # ubuntu-drivers install has failed its own root check on this host.
      # The current ubuntu-drivers output explicitly marks 620-open as recommended
      # for this T4, so install that package through the already privilege-aware APT array.
      DEBIAN_FRONTEND=noninteractive "${APT[@]}" install -y nvidia-driver-620-open
      log "Driver packages installed. REBOOT REQUIRED before continuing."
      log "Reboot the server, then run this same setup command again."
      exit 10
      ;;
    debian)
      die "NVIDIA driver is absent. Debian needs its non-free-firmware/non-free repository configured for the matching kernel; this script will not alter APT sources or guess a driver. Configure the official Debian NVIDIA driver repository, install nvidia-driver, reboot, then rerun."
      ;;
    *)
      die "NVIDIA driver is absent and automatic installation is supported only on Ubuntu. Install the vendor-recommended driver for this distribution, reboot, then rerun."
      ;;
  esac
fi

log "NVIDIA driver is loaded:"
nvidia-smi --query-gpu=name,memory.total,driver_version --format=csv,noheader

# Ubuntu's minimal/server images may have Python installed without ensurepip.
# Checking "python -m venv --help" is insufficient: it succeeds even when the
# pythonX.Y-venv package is absent. Install the matching venv package explicitly.
if ! "$PYTHON_BIN" -c 'import ensurepip' >/dev/null 2>&1; then
  log "Python ensurepip/venv support is missing; installing matching OS package..."
  if ! have apt-get; then die "Install python${PYTHON_VERSION}-venv and retry."; fi
  if [[ "$EUID" -eq 0 ]]; then APT=(apt-get); elif have sudo; then APT=(sudo apt-get); else
    die "sudo/root is required to install python${PYTHON_VERSION}-venv."
  fi
  "${APT[@]}" update
  DEBIAN_FRONTEND=noninteractive "${APT[@]}" install -y "python${PYTHON_VERSION}-venv" python3-venv python3-pip
fi

# Ensure common command-line tools exist; install only when apt is available.
missing=()
for cmd in git ffmpeg jq; do have "$cmd" || missing+=("$cmd"); done
if (("${#missing[@]}" > 0)) && have apt-get; then
  if [[ "$EUID" -eq 0 ]]; then APT=(apt-get); elif have sudo; then APT=(sudo apt-get); else
    log "WARNING: missing OS tools: ${missing[*]} (install with sudo apt-get install git ffmpeg jq)"
    APT=()
  fi
  if (("${#APT[@]}" > 0)); then
    "${APT[@]}" update
    DEBIAN_FRONTEND=noninteractive "${APT[@]}" install -y git ffmpeg jq build-essential
  fi
fi

mkdir -p "$ROOT_DIR"/{artifacts,benchmark,logs}

if [[ -x "$VENV_DIR/bin/python" ]] && "$VENV_DIR/bin/python" -m pip --version >/dev/null 2>&1; then
  log "Reusing existing virtual environment."
else
  if [[ -e "$VENV_DIR" ]]; then
    QUARANTINE="${VENV_DIR}.incomplete.$(date +%s)"
    log "Found an incomplete virtual environment; preserving it at $QUARANTINE"
    mv "$VENV_DIR" "$QUARANTINE"
  fi
  log "Creating Python virtual environment..."
  "$PYTHON_BIN" -m venv "$VENV_DIR"
fi
# shellcheck disable=SC1090
. "$VENV_DIR/bin/activate"

python -m pip install --upgrade pip setuptools wheel
log "Installing pinned PyTorch CUDA 12.4 wheels..."
python -m pip install --no-cache-dir \
  "torch==$TORCH_VERSION" "torchvision==$TORCHVISION_VERSION" \
  --index-url https://download.pytorch.org/whl/cu124

log "Installing pinned model and LiteRT tooling..."
python -m pip install --no-cache-dir \
  "ultralytics==$ULTRALYTICS_VERSION" \
  "ai-edge-litert==$LITERT_VERSION" \
  "Pillow==$PILLOW_VERSION" tqdm

python -m pip check

REPORT="$ROOT_DIR/logs/t4-setup-report.txt"
{
  echo "DroneGCS T4 setup report"
  date -Is
  echo "Host: $(hostname)"
  echo "OS: ${PRETTY_NAME:-unknown}"
  echo "Python: $(python --version 2>&1)"
  echo "Virtualenv: $VENV_DIR"
  echo
  echo "=== NVIDIA ==="
  if have nvidia-smi; then nvidia-smi; else echo "nvidia-smi unavailable"; fi
  echo
  echo "=== PyTorch / CUDA ==="
  python - <<'PY'
import torch
print("torch:", torch.__version__)
print("torch.version.cuda:", torch.version.cuda)
print("cuda_available:", torch.cuda.is_available())
if torch.cuda.is_available():
    print("device:", torch.cuda.get_device_name(0))
    print("capability:", torch.cuda.get_device_capability(0))
    print("total_memory_GiB:", round(torch.cuda.get_device_properties(0).total_memory / 1024**3, 2))
PY
  echo
  echo "=== Python packages ==="
  python -m pip show ultralytics ai-edge-litert Pillow
  echo
  echo "=== Disk ==="
  df -h "$ROOT_DIR"
} 2>&1 | tee "$REPORT"

CUDA_OK="$(python -c 'import torch; print("yes" if torch.cuda.is_available() else "no")')"
if [[ "$CUDA_OK" != "yes" ]]; then
  log "SETUP INCOMPLETE: packages installed, but PyTorch cannot see CUDA. Check NVIDIA driver/container GPU passthrough."
  log "Report: $REPORT"
  exit 2
fi

CAPABILITY="$(python -c 'import torch; print(".".join(map(str, torch.cuda.get_device_capability(0))))')"
if [[ "$CAPABILITY" != "7.5" ]]; then
  log "WARNING: expected T4 compute capability 7.5; detected $CAPABILITY."
fi

log "SUCCESS: environment installed and CUDA verified."
log "Activate with: source $VENV_DIR/bin/activate"
log "Report: $REPORT"
log "Models/videos were not downloaded or modified; next step is artifact inventory and benchmark preparation."
