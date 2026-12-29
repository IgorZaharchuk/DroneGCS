#!/usr/bin/env bash
set -Eeuo pipefail
REPO="/home/ubuntu/DroneGCS"; APP="$REPO/scripts/training_panel_server.py"
CONF="$HOME/.config/dronegcs-training-panel"; RUN="/home/ubuntu/dronegcs-work/run"; LOGS="/home/ubuntu/dronegcs-work/logs"
PORT="${DRONEGCS_PANEL_PORT:-8443}"; PID="$RUN/training-panel.pid"
mkdir -p "$CONF" "$RUN" "$LOGS"; chmod 700 "$CONF"
command -v python3 >/dev/null; command -v openssl >/dev/null
test -f "$APP" || { echo "Missing $APP; run git pull first."; exit 1; }
read -r -p "Public IP used in browser (certificate SAN): " PUBLIC_IP
python3 - "$PUBLIC_IP" <<'PY'
import ipaddress,sys
try: ipaddress.ip_address(sys.argv[1])
except ValueError: raise SystemExit("Enter a valid public IPv4/IPv6 address.")
PY
if [[ ! -s "$CONF/password" ]]; then python3 -c 'import secrets;print(secrets.token_urlsafe(36))' > "$CONF/password"; chmod 600 "$CONF/password"; fi
if [[ ! -s "$CONF/server.key" || ! -s "$CONF/server.crt" ]]; then
 openssl req -x509 -newkey rsa:3072 -sha256 -nodes -days 825 -keyout "$CONF/server.key" -out "$CONF/server.crt" -subj "/CN=$PUBLIC_IP" -addext "subjectAltName=IP:$PUBLIC_IP" >/dev/null 2>&1
 chmod 600 "$CONF/server.key"; chmod 644 "$CONF/server.crt"
fi
if [[ -s "$PID" ]] && kill -0 "$(cat "$PID")" 2>/dev/null && tr '\0' ' ' < "/proc/$(cat "$PID")/cmdline" | grep -Fq "$APP"; then
 echo "Panel already running, PID $(cat "$PID")"
else
 rm -f "$PID"
 nohup python3 -u "$APP" --port "$PORT" --password-file "$CONF/password" --cert "$CONF/server.crt" --key "$CONF/server.key" >> "$LOGS/training-panel.log" 2>&1 </dev/null &
 echo "$!" > "$PID"; sleep 2
 if ! kill -0 "$(cat "$PID")" 2>/dev/null; then echo "Panel failed:"; tail -n 60 "$LOGS/training-panel.log"; exit 1; fi
fi
echo
echo "HTTPS panel: https://$PUBLIC_IP:$PORT"
echo "Username: trainer"
echo "Password: $(cat "$CONF/password")"
echo "Certificate: $CONF/server.crt"
echo "Panel log: $LOGS/training-panel.log"
echo "Open TCP port $PORT in the provider firewall/security group before connecting."
echo "The installer does NOT start or stop training."
