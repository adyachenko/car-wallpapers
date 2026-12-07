#!/usr/bin/env bash
# Installs the server part of this working copy into LXC 131: bootstrap of a new CT and manual installs. Runs on the
# laptop (ssh alias proxmox) and hands server/ and web/ to server/install.sh inside the CT. Once
# wallpapers-deploy.timer is on, the CT installs main from GitHub by itself and puts main back after this script.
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

COPYFILE_DISABLE=1 tar --no-xattrs --no-mac-metadata --exclude '__pycache__' --exclude '._*' -cf - server web |
    ssh proxmox "pct exec $CT -- bash -c 'd=\$(mktemp -d); tar -x -C \$d; bash \$d/server/install.sh \$d; rc=\$?; rm -rf \$d; exit \$rc'"
