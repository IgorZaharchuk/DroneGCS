#!/usr/bin/env bash
set -Eeuo pipefail
REPO="/home/ubuntu/DroneGCS"; APP="$REPO/scripts/training_panel_server.py"
CONF="$HOME/.config/dronegcs-training-panel"; RUN="/home/ubuntu/dronegcs-work/run"
PORT="${DRONEGCS_PANEL_PORT:-8443}"
SERVICE="dronegcs-training-panel.service"
mkdir -p "$CONF" "$RUN" "/home/ubuntu/dronegcs-work/logs"; chmod 700 "$CONF"
command -v python3 >/dev/null; command -v openssl >/dev/null; command -v systemctl >/dev/null
test -f "$APP" || { echo "Missing $APP; run git pull first."; exit 1; }
[[ "$(id -un)" == "ubuntu" ]] || { echo "Run this installer as ubuntu (sudo is requested only for systemd installation)."; exit 1; }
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
TMP_UNIT="$(mktemp)"
trap 'rm -f "$TMP_UNIT"' EXIT
cat > "$TMP_UNIT" <<EOF
[Unit]
Description=DroneGCS A10 Training Control Panel
After=network.target

[Service]
Type=simple
User=ubuntu
Group=ubuntu
WorkingDirectory=$REPO
Environment=DRONEGCS_PANEL_ALLOW_START=1
ExecStart=/usr/bin/python3 -u $APP --port $PORT --password-file $CONF/password --cert $CONF/server.crt --key $CONF/server.key
Restart=on-failure
RestartSec=3
UMask=0077
NoNewPrivileges=true
ProtectSystem=full
ProtectKernelTunables=true
ProtectControlGroups=true
PrivateTmp=true
ReadWritePaths=/home/ubuntu/dronegcs-work/run /home/ubuntu/dronegcs-work/logs

[Install]
WantedBy=multi-user.target
EOF
echo "Installing systemd service (sudo may request your password)..."
sudo install -m 0644 "$TMP_UNIT" "/etc/systemd/system/$SERVICE"
sudo systemctl daemon-reload
if sudo ss -ltnp 2>/dev/null | grep -q ":$PORT "; then
 echo "Port $PORT is already occupied. Stop the old manually-started panel process, then run:"
 echo "sudo systemctl enable --now $SERVICE"
 exit 2
fi
sudo systemctl enable --now "$SERVICE"
sleep 2
if ! sudo systemctl is-active --quiet "$SERVICE"; then
 echo "Panel service failed:"
 sudo systemctl status "$SERVICE" --no-pager -l || true
 sudo journalctl -u "$SERVICE" -n 60 --no-pager || true
 exit 1
fi
echo
echo "HTTPS panel: https://$PUBLIC_IP:$PORT"
echo "Username: trainer"
echo "Password: $(cat "$CONF/password")"
echo "Service: $SERVICE (enabled at boot; restart on failure)"
echo "Start button: enabled; training is NOT started by installing/starting this service."
echo "Logs: sudo journalctl -u $SERVICE -f"
echo "Open TCP port $PORT in the provider firewall/security group before connecting."
