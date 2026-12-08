"""NPM proxy host for the wallpaper catalog.

The domain: the host of WALLPAPERS_SITE or ~/.config/car-wallpapers/site (not kept in the repository).
Auth: env NPM_TOKEN (a JWT, see npm_token.sh) or NPM_USER/NPM_PASS (Vaultwarden `nginx.local`).
usage: NPM_TOKEN=$(server/npm_token.sh) python3 server/npm_host.py inspect | create
"""
import json
import os
import pathlib
import sys
import urllib.error
import urllib.parse
import urllib.request

BASE = "http://192.168.2.185:81/api"
UPSTREAM = "192.168.3.33"


def site():
    """The public address of the catalog, https://host: WALLPAPERS_SITE or ~/.config/car-wallpapers/site (not kept in
    the repository)."""
    s = os.environ.get("WALLPAPERS_SITE", "")
    f = pathlib.Path.home() / ".config/car-wallpapers/site"
    if not s and f.is_file():
        s = f.read_text().strip()
    if not s:
        sys.exit(f"no catalog address: set WALLPAPERS_SITE or write it to {f}")
    return s.rstrip("/")


DOMAIN = urllib.parse.urlparse(site()).hostname


def call(method, path, body=None, tok=None):
    req = urllib.request.Request(BASE + path, method=method)
    req.add_header("Content-Type", "application/json")
    if tok:
        req.add_header("Authorization", "Bearer " + tok)
    data = json.dumps(body).encode() if body is not None else None
    try:
        with urllib.request.urlopen(req, data, timeout=180) as r:
            return r.status, json.loads(r.read() or b"null")
    except urllib.error.HTTPError as e:
        return e.code, e.read().decode()[:500]


tok = os.environ.get("NPM_TOKEN")
if not tok:
    st, r = call("POST", "/tokens", {"identity": os.environ["NPM_USER"], "secret": os.environ["NPM_PASS"]})
    if st >= 300:
        sys.exit(f"login failed {st}")
    tok = r["token"]
st, hosts = call("GET", "/nginx/proxy-hosts", tok=tok)
mine = [h for h in hosts if DOMAIN in h["domain_names"]]

if sys.argv[1] == "inspect":
    keys = ["id", "domain_names", "forward_host", "forward_port", "certificate_id", "ssl_forced",
            "http2_support", "block_exploits", "access_list_id"]
    for h in mine:
        print(json.dumps({k: h.get(k) for k in keys}, ensure_ascii=False))
    print("total", len(hosts), "mine", len(mine))
    sys.exit()

if sys.argv[1] == "create":
    if mine:
        sys.exit("already exists")
    base = {
        "domain_names": [DOMAIN], "forward_scheme": "http", "forward_host": UPSTREAM,
        "forward_port": 80, "block_exploits": True, "caching_enabled": False,
        "allow_websocket_upgrade": False, "access_list_id": 0, "advanced_config": "",
        "meta": {"letsencrypt_agree": True, "dns_challenge": False}, "locations": [],
    }
    st, h = call("POST", "/nginx/proxy-hosts", {**base, "certificate_id": "new", "ssl_forced": True,
                                                 "http2_support": True, "hsts_enabled": False}, tok)
    print("create", st, h if st >= 300 else h["id"])
    if st >= 300:
        sys.exit(1)
    # NPM drops ssl_forced/http2 when the certificate is created in the same call
    st, h2 = call("PUT", f"/nginx/proxy-hosts/{h['id']}", {"ssl_forced": True, "http2_support": True,
                                                           "certificate_id": h["certificate_id"]}, tok)
    print("put ssl", st, h2 if st >= 300 else {k: h2[k] for k in ("id", "certificate_id", "ssl_forced")})
