#!/usr/bin/env bash
set -Eeuo pipefail

REPO="/home/ubuntu/DroneGCS"
BRANCH="feature/colab-training-auto-recovery"
ACTIVATE="/home/ubuntu/dronegcs-work/activate.sh"
LAUNCHER="yolo26n-hybrid-colab/DroneGCS_YOLO26n_Hybrid_W8A8_1088_A10.py"
WORK="/home/ubuntu/dronegcs-work"
LOG_DIR="$WORK/logs"
RUN_DIR="$WORK/run"
STAMP="$(date -u +%Y%m%d-%H%M%S)"
LOG="$LOG_DIR/dronegcs-adaptive-resume-$STAMP.log"
PIDFILE="$RUN_DIR/dronegcs-adaptive-resume.pid"

mkdir -p "$LOG_DIR" "$RUN_DIR"
cd "$REPO"

if [[ "$(git branch --show-current)" != "$BRANCH" ]]; then
  git switch "$BRANCH"
fi
if ! git diff --quiet || ! git diff --cached --quiet; then
  echo "ERROR: working tree has local modifications; refusing to overwrite them."
  git status --short
  exit 2
fi

# Stop only the previous instance of this exact training launcher.
mapfile -t OLD_PIDS < <(pgrep -f '[D]roneGCS_YOLO26n_Hybrid_W8A8_1088_A10.py' || true)
for pid in "${OLD_PIDS[@]}"; do
  [[ "$pid" =~ ^[0-9]+$ ]] || continue
  [[ "$pid" == "$$" ]] && continue
  echo "Stopping previous A10 training PID $pid"
  kill -TERM "$pid" 2>/dev/null || true
done
for pid in "${OLD_PIDS[@]}"; do
  [[ "$pid" =~ ^[0-9]+$ ]] || continue
  for _ in $(seq 1 30); do
    kill -0 "$pid" 2>/dev/null || break
    sleep 1
  done
  if kill -0 "$pid" 2>/dev/null; then
    echo "Previous PID $pid did not stop gracefully; sending SIGKILL"
    kill -KILL "$pid" 2>/dev/null || true
  fi
done

git pull --ff-only origin "$BRANCH"
git log -1 --oneline
test -f "$ACTIVATE"
test -f "$LAUNCHER"

# Start detached from this SSH session; stdout/stderr go to a persistent log.
nohup setsid bash -lc '
  set -Eeuo pipefail
  cd /home/ubuntu/DroneGCS
  source /home/ubuntu/dronegcs-work/activate.sh
  cd /home/ubuntu/DroneGCS
  export DRONEGCS_MODE=resume
  exec python -u /home/ubuntu/DroneGCS/yolo26n-hybrid-colab/DroneGCS_YOLO26n_Hybrid_W8A8_1088_A10.py
' >"$LOG" 2>&1 </dev/null &
NEW_PID=$!
echo "$NEW_PID" > "$PIDFILE"
sleep 8
if ! kill -0 "$NEW_PID" 2>/dev/null; then
  echo "ERROR: new training process exited during startup. Last log lines:"
  tail -n 100 "$LOG" || true
  rm -f "$PIDFILE"
  exit 3
fi

echo "A10_ADAPTIVE_TRAINING_STARTED"
echo "PID=$NEW_PID"
echo "PIDFILE=$PIDFILE"
echo "LOG=$LOG"
echo "FOLLOW: tail -f '$LOG'"
