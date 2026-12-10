#!/bin/sh
# Run with sudo on the public server, from this folder:
#   sudo ./install-vps-socket.sh 100.64.0.10:8084
# Forwards public TCP 8084 to j2me.js (J2ME_HOST:J2ME_TCP_PORT) and opens 8084 in ufw (rate limited).
# Without it the app still works, it just falls back to one HTTP request per action.
set -e
[ "$(id -u)" = 0 ] || { echo "run with sudo"; exit 1; }
[ -n "$1" ] || { echo "usage: $0 <j2me-host>:<tcp-port>"; exit 1; }
case $1 in *:*) ;; *) echo "give host:port, e.g. 100.64.0.10:8084"; exit 1 ;; esac
cd "$(dirname "$0")"
install -m 644 signal-j2me-tcp.socket /etc/systemd/system/
sed "s|J2ME_TARGET|$1|g" signal-j2me-tcp.service > /etc/systemd/system/signal-j2me-tcp.service
chmod 644 /etc/systemd/system/signal-j2me-tcp.service
systemctl daemon-reload
systemctl enable --now signal-j2me-tcp.socket
if command -v ufw >/dev/null; then ufw limit 8084/tcp comment 'signal-j2me socket'; fi
ss -ltn | grep ':8084 '
