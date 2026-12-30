# DroneGCS A10 training panel

After syncing the feature branch on the A10 host:
```bash
cd /home/ubuntu/DroneGCS
git pull --ff-only origin feature/colab-training-auto-recovery
bash install_training_dashboard.sh
```
The installer asks for the server public IP, creates a self-signed TLS certificate with that IP in subjectAltName, generates a random dashboard password, and starts HTTPS on TCP 8443. Credentials and private key stay under `~/.config/dronegcs-training-dashboard` with restricted permissions. Login: `trainer`.

Open `https://PUBLIC_IP:8443`. The browser will warn because the certificate is self-signed. Verify its fingerprint out-of-band before trusting it. The installer does not alter UFW or provider firewall rules; allow TCP 8443 only from a trusted source IP if possible.

Controls:
- **Start / continue** launches the fixed A10 launcher in `DRONEGCS_MODE=resume`, only if the matching launcher is not already running. Installation itself never starts training.
- **Stop** sends SIGINT to the process group and waits up to 30 seconds. It never escalates to SIGKILL. A still-stopping response means do not press Start until status shows stopped.
- There is no Pause button.

The panel uses Python's standard library, HTTPS and HTTP Basic authentication. Mutating requests are POST-only and same-origin checked. There is no arbitrary shell endpoint. GPU/system telemetry and recent training log are displayed.

Source-level implementation only until installed and exercised on A10. Resume, graceful-stop checkpoint behavior, firewall reachability, browser certificate trust and live telemetry remain to be verified on that host. Do not treat Start as proof that optimizer restore is validated; inspect the training log and restore markers before a long run.


## Epoch progress and live log

The dashboard displays the current epoch's batch progress at the top. The launcher atomically publishes `/home/ubuntu/dronegcs-work/run/training-progress.json` during training (about 100 updates per epoch, plus epoch start/end). The progress snapshot is telemetry only and cannot interrupt training.

The log viewer normalizes terminal carriage-return progress updates and ANSI escapes, then suppresses adjacent duplicate lines. This keeps the latest state of a rewritten progress line instead of displaying stale copies.

The installer now uses TCP 8443 by default (override only with `DRONEGCS_DASHBOARD_PORT`). It attempts to stop a running legacy `scripts/training_panel_server.py` process before starting the new dashboard. The legacy implementation is retired; only `scripts/training_dashboard.py` serves the UI and API.\n\nAfter pulling this change on A10, restart the dashboard process so the updated page and API are loaded:

```bash
cd /home/ubuntu/DroneGCS
git pull --ff-only origin feature/colab-training-auto-recovery
bash install_training_dashboard.sh stop || true
sleep 1
bash install_training_dashboard.sh start
```
