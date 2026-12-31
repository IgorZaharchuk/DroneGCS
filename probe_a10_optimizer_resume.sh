#!/usr/bin/env bash
set -Eeuo pipefail
REPO="/home/ubuntu/DroneGCS"
WORK="/home/ubuntu/dronegcs-work"
ACTIVATE="$WORK/activate.sh"
LAUNCHER="$REPO/yolo26n-hybrid-colab/DroneGCS_YOLO26n_Hybrid_W8A8_1088_A10.py"
MODE="${1:-resume_optimizer_probe}"
case "$MODE" in resume_optimizer_probe|resume_optimizer_restore_probe) ;; *) echo "Unsupported probe mode: $MODE"; exit 2 ;; esac
STAMP="$(date -u +%Y%m%d-%H%M%S)"
LOG="$WORK/logs/dronegcs-optimizer-probe-$STAMP.log"

mkdir -p "$WORK/logs"
cd "$REPO"
if [[ "$(git branch --show-current)" != "feature/colab-training-auto-recovery" ]]; then
  git switch feature/colab-training-auto-recovery
fi
if ! git diff --quiet || ! git diff --cached --quiet; then
  echo "ERROR: dirty working tree; refusing to pull."
  git status --short
  exit 2
fi
if pgrep -af '[D]roneGCS_YOLO26n_Hybrid_W8A8_1088_A10.py' >/dev/null; then
  echo "ERROR: A10 launcher already running; refusing to interfere."
  pgrep -af '[D]roneGCS_YOLO26n_Hybrid_W8A8_1088_A10.py'
  exit 3
fi
git pull --ff-only origin feature/colab-training-auto-recovery
source "$ACTIVATE"
cd "$REPO"
echo "A10_OPTIMIZER_PROBE_LOG=$LOG"
DRONEGCS_MODE="$MODE" python -u "$LAUNCHER" >"$LOG" 2>&1
grep -E 'A10_OPTIMIZER_PROBE_START|A10_OPTIMIZER_GROUP_PROBE|A10_OPTIMIZER_STATE_RESTORE_PASS' "$LOG"
echo "A10_OPTIMIZER_PROBE_COMPLETE"
