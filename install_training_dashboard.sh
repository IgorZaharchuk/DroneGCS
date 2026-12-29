#!/usr/bin/env bash
set -Eeuo pipefail
WORK="/home/ubuntu/dronegcs-work"; REPO="/home/ubuntu/DroneGCS"; APP="$REPO/scripts/training_dashboard.py"
CONF="$HOME/.config/dronegcs-training-dashboard"; PASS="$CONF/password"
PID="$WORK/run/training-dashboard.pid"; LOG="$WORK/logs/training-dashboard.log"
HOST=127.0.0.1; PORT="$(printenv DRONEGCS_DASHBOARD_PORT || true)"; [[ -n "$PORT" ]] || PORT=8765
mkdir -p "$WORK/run" "$WORK/logs" "$CONF"; chmod 700 "$CONF"
is_dashboard_pid() {
  local p="$1"
  [[ "$p" =~ ^[0-9]+$ && -r "/proc/$p/cmdline" ]] || return 1
  tr '\0' ' ' < "/proc/$p/cmdline" | grep -Fq "$APP"
}
action=install; if (( $# > 0 )); then action="$1"; fi
case "$action" in
 install|start)
  command -v python3 >/dev/null; command -v grep >/dev/null
  test -f "$APP" || { echo "Missing $APP"; exit 1; }
  if [[ ! -s "$PASS" ]]; then python3 -c 'import secrets; print(secrets.token_urlsafe(32))' > "$PASS"; chmod 600 "$PASS"; echo "Generated random password."; fi
  if [[ -s "$PID" ]] && is_dashboard_pid "$(cat "$PID")"; then echo "Already running, PID $(cat "$PID")"
  else
   rm -f "$PID"; nohup python3 -u "$APP" --host "$HOST" --port "$PORT" --password-file "$PASS" >> "$LOG" 2>&1 </dev/null &
   echo "$!" > "$PID"; sleep 1
   if ! is_dashboard_pid "$(cat "$PID")"; then echo "Start failed:"; tail -n 40 "$LOG" || true; exit 1; fi
   echo "Dashboard started, PID $(cat "$PID")"
  fi
  echo "SSH tunnel: ssh -N -L $PORT:127.0.0.1:$PORT ubuntu@<A10_HOST>"
  echo "Open http://127.0.0.1:$PORT"; echo "Username: trainer"; echo "Password: $(cat "$PASS")"
  echo "Password file: $PASS (mode 600)"; echo "Log: $LOG"
  ;;
 stop)
  if [[ -s "$PID" ]] && is_dashboard_pid "$(cat "$PID")"; then p="$(cat "$PID")"; kill "$p"; echo "Stopped PID $p"; rm -f "$PID"; else echo "Dashboard is not running"; rm -f "$PID"; fi;;
 status)
  if [[ -s "$PID" ]] && is_dashboard_pid "$(cat "$PID")"; then echo "Running PID $(cat "$PID")"; else echo "Stopped"; exit 1; fi;;
 *) echo "Usage: $0 [install|start|stop|status]"; exit 2;;
esac
