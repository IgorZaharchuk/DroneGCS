#!/usr/bin/env bash
set -Eeuo pipefail

REPO="${DRONEGCS_REPO:-/home/ubuntu/DroneGCS}"
WORK="${DRONEGCS_WORK:-/home/ubuntu/dronegcs-work}"
VENV="${DRONEGCS_VENV:-$WORK/.venv}"
PREP="$REPO/yolo26n-hybrid-colab/prepare_train_yolo26n_hybrid_10class_coco.py"
SESSION="${DRONEGCS_TMUX_SESSION:-dronegcs-yolo26n-10class}"
LOG="$WORK/logs/yolo26n-10class.log"
RUNNER="$WORK/run/run_yolo26n_training_session.sh"
ACTION="${1:-}"

die(){ echo "ERROR: $*" >&2; exit 1; }

case "$ACTION" in
  start)
    shift
    [[ $# -ge 1 ]] || die "Usage: $0 start --train|--resume|--finetune [trainer options]"
    MODE="$1"
    case "$MODE" in
      --train|--resume|--finetune) ;;
      *) die "First trainer argument must be --train, --resume, or --finetune" ;;
    esac
    command -v tmux >/dev/null 2>&1 || die "tmux is missing; run the training server installer first"
    [[ -x "$VENV/bin/python" ]] || die "Training venv missing: $VENV"
    [[ -f "$PREP" ]] || die "10-class trainer missing: $PREP"
    tmux has-session -t "$SESSION" 2>/dev/null && die "Session $SESSION already exists; inspect it with '$0 status' or '$0 attach'"
    mkdir -p "$WORK/run" "$WORK/logs"
    cat > "$RUNNER" <<EOF
#!/usr/bin/env bash
set -Eeuo pipefail
source "$WORK/activate.sh"
exec "$VENV/bin/python" "$PREP" "\$@" >> "$LOG" 2>&1
EOF
    chmod 700 "$RUNNER"
    ARGS=("$MODE")
    shift
    ARGS+=("$@")
    printf -v CMD '%q ' "$RUNNER" "${ARGS[@]}"
    tmux new-session -d -s "$SESSION" "$CMD"
    sleep 1
    tmux has-session -t "$SESSION" 2>/dev/null || die "Training session exited immediately; inspect $LOG"
    echo "Started detached tmux session: $SESSION"
    echo "Log: $LOG"
    echo "Status: $0 status"
    echo "Attach: $0 attach"
    ;;
  status)
    if tmux has-session -t "$SESSION" 2>/dev/null; then
      echo "Session: running ($SESSION)"
    else
      echo "Session: not running"
    fi
    [[ -f "$LOG" ]] && tail -n 35 "$LOG" || true
    ;;
  attach)
    tmux has-session -t "$SESSION" 2>/dev/null || die "Session $SESSION is not running"
    exec tmux attach-session -t "$SESSION"
    ;;
  *)
    echo "Usage:"
    echo "  $0 start --train [trainer options]"
    echo "  $0 start --resume [--resume-run-name RUN]"
    echo "  $0 start --finetune [--finetune-epochs N --finetune-run-name RUN]"
    echo "  $0 status"
    echo "  $0 attach"
    exit 2
    ;;
esac
