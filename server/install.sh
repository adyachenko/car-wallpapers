#!/usr/bin/env bash
# Runs inside LXC 131 as root: installs everything of the repository the server needs. $1 is the repository root
# (a commit tarball unpacked by server/autodeploy.py, or the subset server/deploy.sh sends). Repeatable.
#
#   /opt/wallpapers-api/        wallpapers-api and the moderation page (with web/crop.js)
#   /opt/wallpapers-deploy/     autodeploy.py (wallpapers-deploy.service, .timer; the timer is never enabled here)
#   /var/www/wallpapers/site/   the catalog page (web/)
#   /etc/nginx, /etc/systemd/system, /etc/nftables.d
# /var/www/wallpapers/app/ (tools/release.py) and /var/lib/wallpapers (the service's data) are not touched.
set -euo pipefail
root="$1"
src="$root/server"

exec 9>/run/wallpapers-install.lock
flock -w 600 9

# checks before anything changes
command -v ffmpeg >/dev/null && command -v ffprobe >/dev/null || { echo "ffmpeg is missing" >&2; exit 1; }
command -v htpasswd >/dev/null || { echo "apache2-utils (htpasswd) is missing" >&2; exit 1; }
python3 -I -c 'import sys
for f in sys.argv[1:]:
    compile(open(f, "rb").read(), f, "exec")' "$src/api/wallpapers_api.py" "$src/autodeploy.py"
for f in web/index.html web/crop.js; do
    [ -f "$root/$f" ] || { echo "$f is missing" >&2; exit 1; }
done

# nginx first: a config it refuses leaves the previous one in place and nothing else changed
site=/etc/nginx/sites-available/wallpapers
[ -f "$site" ] && cp -p "$site" "$site.prev"
install -m 644 "$src/nginx.conf" "$site"
ln -sfn ../sites-available/wallpapers /etc/nginx/sites-enabled/wallpapers
if ! nginx -t -q; then
    echo "nginx refuses the new config, keeping the previous one" >&2
    if [ -f "$site.prev" ]; then mv -f "$site.prev" "$site"; else rm -f "$site" /etc/nginx/sites-enabled/wallpapers; fi
    exit 1
fi
rm -f "$site.prev"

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

install -d -m 755 /opt/wallpapers-api /opt/wallpapers-api/admin /opt/wallpapers-deploy /var/www/wallpapers \
    /var/www/wallpapers/site
install -m 644 "$src/api/wallpapers_api.py" /opt/wallpapers-api/wallpapers_api.py
install -m 644 "$src/admin/index.html" /opt/wallpapers-api/admin/index.html
install -m 644 "$root/web/crop.js" /opt/wallpapers-api/admin/crop.js
install -m 644 "$src/autodeploy.py" /opt/wallpapers-deploy/autodeploy.py
for f in "$root"/web/*; do
    [ -f "$f" ] || continue
    name=$(basename "$f")
    install -m 644 "$f" "/var/www/wallpapers/site/.$name.new"
    mv -f "/var/www/wallpapers/site/.$name.new" "/var/www/wallpapers/site/$name"
done
for unit in wallpapers-api.service wallpapers-deploy.service wallpapers-deploy.timer; do
    install -m 644 "$src/$unit" "/etc/systemd/system/$unit"
done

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
systemctl reload nginx
# after a manual install the deployed commit is unknown: the next run of the timer installs main again
rm -f /var/lib/wallpapers-deploy/deployed
sleep 2
systemctl is-active wallpapers-api
