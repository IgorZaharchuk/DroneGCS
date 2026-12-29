# DroneGCS A10 training dashboard

Lightweight read-only Python standard-library web dashboard. No pip dependencies,
Docker, or public listening socket.

Install/start on A10:
    cd /home/ubuntu/DroneGCS
    git pull --ff-only origin feature/colab-training-auto-recovery
    bash install_training_dashboard.sh

It generates a random password once, stores it at
~/.config/dronegcs-training-dashboard/password (mode 0600), and binds only to
127.0.0.1:8765.

From your phone/computer, create an SSH tunnel (replace <A10_HOST>):
    ssh -N -L 8765:127.0.0.1:8765 ubuntu@<A10_HOST>
Open http://127.0.0.1:8765 and log in as trainer. Password is printed by the
installer or can be read on A10 with:
    cat ~/.config/dronegcs-training-dashboard/password

Basic authentication is used inside the SSH tunnel. The server refuses
non-loopback binds; do not expose plain HTTP directly to the Internet. For
access without SSH, configure a separate HTTPS reverse proxy with access control.

Commands:
    bash install_training_dashboard.sh status
    bash install_training_dashboard.sh start
    bash install_training_dashboard.sh stop

Refreshes every five seconds. Displays adaptive training process state, epoch
markers, latest results.csv metrics when found, GPU utilization/temperature/memory
via nvidia-smi, host load/RAM/disk, recent log tail, and latest local checkpoint.
It is read-only and cannot control training or modify checkpoints.
