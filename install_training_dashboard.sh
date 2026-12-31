#!/usr/bin/env bash
set -Eeuo pipefail
REPO="/home/ubuntu/DroneGCS"; WORK="/home/ubuntu/dronegcs-work"; APP="$REPO/scripts/training_dashboard.py"
CONF="/home/ubuntu/.config/dronegcs-training-dashboard"; PASS="$CONF/password"; CERT="$CONF/server.crt"; KEY="$CONF/server.key"; IPFILE="$CONF/public_ip"
PID="$WORK/run/training-dashboard.pid"; LOG="$WORK/logs/training-dashboard.log"
HOST=0.0.0.0; PORT="${DRONEGCS_DASHBOARD_PORT:-8443}"; action="${1:-install}"
mkdir -p "$WORK/run" "$WORK/logs" "$CONF"; chmod 700 "$CONF"
stop_legacy_panel(){
 local p cmd i
 for proc in /proc/[0-9]*; do
  p="${proc##*/}"
  [[ "$p" == "$$" ]] && continue
  [[ -r "$proc/cmdline" ]] || continue
  cmd="$(tr '\0' ' ' < "$proc/cmdline" 2>/dev/null || true)"
  if [[ "$cmd" == *"scripts/training_panel_server.py"* ]]; then
   echo "Stopping legacy training panel PID $p"
   kill -TERM "$p" 2>/dev/null || true
   for i in {1..10}; do
    [[ -d "/proc/$p" ]] || break
    sleep 1
   done
   if [[ -d "/proc/$p" ]]; then
    echo "Legacy panel PID $p did not stop; refusing to start a second server."
    return 1
   fi
  fi
 done
}
is_dashboard_pid(){ local p="$1"; [[ "$p" =~ ^[0-9]+$ && -r "/proc/$p/cmdline" ]] || return 1; tr '\0' ' ' < "/proc/$p/cmdline" | grep -Fq "$APP"; }
case "$action" in
 install|start)
  command -v python3 >/dev/null; command -v openssl >/dev/null; command -v grep >/dev/null
  test -f "$APP" || { echo "Missing $APP; run git pull first."; exit 1; }
  stop_legacy_panel
  if [[ ! -s "$PASS" ]]; then python3 -c 'import secrets; print(secrets.token_urlsafe(28))' > "$PASS"; chmod 600 "$PASS"; fi
  if [[ ! -s "$CERT" || ! -s "$KEY" || ! -s "$IPFILE" ]]; then
   read -r -p "Публичный IP сервера обучения (для SAN сертификата): " PUBLIC_IP
   [[ "$PUBLIC_IP" =~ ^[0-9a-fA-F:.]+$ ]] || { echo "Некорректный IP"; exit 2; }
   printf '%s\n' "$PUBLIC_IP" > "$IPFILE"; chmod 600 "$IPFILE"
   openssl req -x509 -newkey rsa:3072 -sha256 -nodes -days 825 -keyout "$KEY" -out "$CERT" -subj "/CN=$PUBLIC_IP" -addext "subjectAltName=IP:$PUBLIC_IP" -addext "extendedKeyUsage=serverAuth"
   chmod 600 "$KEY"; chmod 644 "$CERT"
  fi
  PUBLIC_IP="$(cat "$IPFILE")"
  if [[ -s "$PID" ]] && is_dashboard_pid "$(cat "$PID")"; then
   old_pid="$(cat "$PID")"
   old_cmd="$(tr '\0' ' ' < "/proc/$old_pid/cmdline" 2>/dev/null || true)"
   if [[ "$old_cmd" != *"--port $PORT"* ]]; then
    echo "Restarting dashboard PID $old_pid on configured port $PORT"
    kill "$old_pid" 2>/dev/null || true
    for i in {1..10}; do [[ -d "/proc/$old_pid" ]] || break; sleep 1; done
    if [[ -d "/proc/$old_pid" ]]; then echo "Old dashboard did not stop; refusing to start another instance."; exit 1; fi
    rm -f "$PID"
   fi
  fi
  if [[ -s "$PID" ]] && is_dashboard_pid "$(cat "$PID")"; then echo "Dashboard already running, PID $(cat "$PID")"
  else
   rm -f "$PID"; nohup python3 -u "$APP" --host "$HOST" --port "$PORT" --password-file "$PASS" --cert "$CERT" --key "$KEY" >> "$LOG" 2>&1 </dev/null &
   echo "$!" > "$PID"; sleep 2
   if ! is_dashboard_pid "$(cat "$PID")"; then echo "Dashboard failed:"; tail -n 50 "$LOG" || true; exit 1; fi
   echo "Dashboard started, PID $(cat "$PID")"
  fi
  echo "URL: https://$PUBLIC_IP:$PORT"; echo "Username: trainer"; echo "Password file: $PASS (persistent; not regenerated when present)"
  echo "Certificate: $CERT (self-signed; browser warning until trusted)"
  echo "Firewall: allow inbound TCP $PORT only from your trusted source IP where possible. Installer does not change firewall rules."
  echo "Log: $LOG";;
 stop)
  if [[ -s "$PID" ]] && is_dashboard_pid "$(cat "$PID")"; then kill "$(cat "$PID")"; rm -f "$PID"; echo "Dashboard stopped"; else rm -f "$PID"; echo "Dashboard not running"; fi;;
 status)
  if [[ -s "$PID" ]] && is_dashboard_pid "$(cat "$PID")"; then echo "Running PID $(cat "$PID")"; else echo "Stopped"; exit 1; fi;;
 *) echo "Usage: $0 [install|start|stop|status]"; exit 2;;
esac
