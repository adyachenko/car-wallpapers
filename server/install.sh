#!/usr/bin/env bash
# Runs inside LXC 131 as root (server/deploy.sh sends it there): installs wallpapers-api, its unit,
# the moderation page and the nginx config. $1 is the unpacked repository subset.
set -euo pipefail
src="$1/server"

command -v ffmpeg >/dev/null && command -v ffprobe >/dev/null || { echo "ffmpeg is missing" >&2; exit 1; }
command -v htpasswd >/dev/null || { echo "apache2-utils (htpasswd) is missing" >&2; exit 1; }

id wallpapers >/dev/null 2>&1 ||
    useradd --system --home-dir /var/lib/wallpapers --no-create-home --shell /usr/sbin/nologin wallpapers

# outgoing traffic of the wallpapers user: loopback only. The table lives in /etc/nftables.d, which
# /etc/nftables.conf includes, so nftables.service loads it at boot; reloading the whole file is idempotent.
install -d -m 755 /etc/nftables.d
install -m 644 "$src/wallpapers-egress.nft" /etc/nftables.d/wallpapers-egress.nft
inc='include "/etc/nftables.d/*.nft"'
grep -qxF "$inc" /etc/nftables.conf || echo "$inc" >> /etc/nftables.conf
systemctl enable --quiet nftables
nft -f /etc/nftables.conf

install -d -m 755 /opt/wallpapers-api /opt/wallpapers-api/admin /var/www/wallpapers
install -m 644 "$src/api/wallpapers_api.py" /opt/wallpapers-api/wallpapers_api.py
install -m 644 "$src/admin/index.html" /opt/wallpapers-api/admin/index.html
install -m 644 "$src/wallpapers-api.service" /etc/systemd/system/wallpapers-api.service
install -m 644 "$src/nginx.conf" /etc/nginx/sites-available/wallpapers
ln -sfn ../sites-available/wallpapers /etc/nginx/sites-enabled/wallpapers

pw=/etc/nginx/wallpapers-admin.htpasswd
if [ -f "$pw" ]; then
    chown root:www-data "$pw"
    chmod 640 "$pw"
else
    echo "warning: $pw is missing, the moderation page answers 500 until server/deploy.sh --password" >&2
fi

systemctl daemon-reload
systemctl enable --quiet wallpapers-api
systemctl restart wallpapers-api
nginx -t -q
systemctl reload nginx
sleep 2
systemctl is-active wallpapers-api
