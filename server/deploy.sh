#!/usr/bin/env bash
# Deploys wallpapers-api, its systemd unit, nginx config and the moderation page to LXC 131.
# Runs on the laptop (ssh alias proxmox). Repeatable: the same files in, the service restarted.
#
#   server/deploy.sh               install / update everything
#   server/deploy.sh --password    also (re)write the moderation Basic Auth file from the keychain item
#                                  car-wallpapers-admin (account admin)
set -euo pipefail
cd "$(dirname "$0")/.."
CT=131

if [ "${1:-}" = "--password" ]; then
    security find-generic-password -a admin -s car-wallpapers-admin -w |
        ssh proxmox "pct exec $CT -- bash -c 'umask 027; htpasswd -iBc /etc/nginx/wallpapers-admin.htpasswd admin 2>/dev/null; chown root:www-data /etc/nginx/wallpapers-admin.htpasswd'"
    echo "moderation password written"
fi

COPYFILE_DISABLE=1 tar --no-xattrs --no-mac-metadata -cf - server/install.sh server/api/wallpapers_api.py server/admin/index.html \
        server/wallpapers-egress.nft \
        server/wallpapers-api.service server/nginx.conf |
    ssh proxmox "pct exec $CT -- bash -c 'd=\$(mktemp -d); tar -x -C \$d; bash \$d/server/install.sh \$d; rc=\$?; rm -rf \$d; exit \$rc'"
