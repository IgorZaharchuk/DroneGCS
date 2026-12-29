#!/usr/bin/env bash
set -Eeuo pipefail
WORK="/home/ubuntu/dronegcs-work"; REPO="/home/ubuntu/DroneGCS"; APP="$REPO/scripts/training_dashboard.py"
CONF="$HOME/.config/dronegcs-training-dashboard"; PASS="$CONF/password"
PID="$WORK/run/training-dashboard.pid"; LOG="$WORK/logs/training-dashboard.log"
HOST=127.0.0.1; PORT="$(printenv DRONEGCS_DASHBOARD_PORT || true)"; [[ -n "$PORT" ]] || PORT=8765
mkdir -p "$WORK/run" "$WORK/logs" "$CONF"; chmod 700 "$CONF"
action=install; if (( $# > 0 )); then action="$1"; fi
case "$action" in
 install|start)
  command -v python3 >/dev/null; test -f "$APP" || { echo "Missing $APP"; exit 1; }
  if [[ ! -s "$PASS" ]]; then python3 -c 'import secrets; print(secrets.token_urlsafe(32))' > "$PASS"; chmod 600 "$PASS"; echo "Generated random password."; fi
  if [[ -s "$PID" ]] && kill -0 "$(cat "$PID")" 2>/dev/null; then echo "Already running, PID $(cat "$PID")"
  else
   rm -f "$PID"; nohup python3 -u "$APP" --host "$HOST" --port "$PORT" --password-file "$PASS" >> "$LOG" 2>&1 </dev/null &
   echo "$!" > "$PID"; sleep 1
   if ! kill -0 "$(cat "$PID")" 2>/dev/null; then echo "Start failed:"; tail -n 40 "$LOG" || true; exit 1; fi
   echo "Dashboard started, PID $(cat "$PID")"
  fi
  echo "SSH tunnel: ssh -N -L $PORT:127.0.0.1:$PORT ubuntu@<A10_HOST>"
  echo "Open http://127.0.0.1:$PORT"; echo "Username: trainer"; echo "Password: $(cat "$PASS")"
  echo "Password file: $PASS (mode 600)"; echo "Log: $LOG"
  ;;
 stop)
  if [[ -s "$PID" ]]; then p="$(cat "$PID")"; if kill -0 "$p" 2>/dev/null; then kill "$p"; echo "Stopped PID $p"; else echo "Not running"; fi; rm -f "$PID"; else echo "Not running"; fi;;
 status)
  if [[ -s "$PID" ]] && kill -0 "$(cat "$PID")" 2>/dev/null; then echo "Running PID $(cat "$PID")"; else echo "Stopped"; exit 1; fi;;
 *) echo "Usage: $0 [install|start|stop|status]"; exit 2;;
esac
