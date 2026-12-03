#!/bin/bash
# Prints a 1-hour NPM API token for admin user 1, signed with NPM's own key (/data/keys.json in LXC 103).
# Works without the NPM password; needs ssh to proxmox.
set -euo pipefail
ssh proxmox "pct exec 103 -- bash -c 'cd /app && /root/.nvm/versions/node/v16.20.2/bin/node -e \"
const jwt = require(\\\"jsonwebtoken\\\");
const k = require(\\\"/data/keys.json\\\");
process.stdout.write(jwt.sign({iss: \\\"api\\\", attrs: {id: 1}, scope: [\\\"user\\\"]}, k.key, {algorithm: \\\"RS256\\\", expiresIn: \\\"1h\\\"}));
\"'"
